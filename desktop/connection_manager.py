import os
import sys
import json
import time
import uuid
import socket
import base64
import shlex
import threading
import subprocess
import requests
import psutil
import logging
from PIL import ImageGrab
from flask import Flask, request, jsonify, send_file, Response

# 手机端每 30ms~1s 轮询 /api/frame、/api/audio，未取到数据时返回 204，
# werkzeug 会在控制台刷出海量访问日志——压到 ERROR 级别只保留异常输出。
logging.getLogger('werkzeug').setLevel(logging.ERROR)
from flask.logging import default_handler
from PyQt5.QtCore import QObject, pyqtSignal, QThread
from PyQt5.QtGui import QImage
from collections import deque

# 封面压缩+缓存（与 4599 音频网页链路共用同一份实现，见 desktop/media_cover.py）。
# 桌面端以 desktop/ 为工作目录运行，直接 import；被当作包导入时退回 desktop.media_cover。
try:
    from media_cover import cover_base64 as _cover_base64
except Exception:
    try:
        from desktop.media_cover import cover_base64 as _cover_base64
    except Exception:
        _cover_base64 = None

# 工程内自带的 adb（desktop/adb/adb.exe）——不再依赖系统 PATH。
# 这里只取一个字符串路径：本文件里所有 adb 调用点都拼在列表里用，
# 换成绝对路径后，「电脑上没装 adb / PATH 没配」就不再影响连接。
try:
    from toolpaths import ADB as _ADB_PATH
except Exception:
    try:
        from desktop.toolpaths import ADB as _ADB_PATH
    except Exception:
        _ADB_PATH = None

# toolpaths 找不到（也极少见，除非 desktop/adb 被删）时才退回裸 'adb'：
# 至少保留老行为，不会因为文件缺失让整个连接模块直接崩。
_ADB = _ADB_PATH or 'adb'

# 子进程一律不弹控制台窗口：本进程是 pythonw（无控制台），不指定这个标志的话，
# adb 每被调用一次就在屏幕上闪一个黑框。
# （nowin.py 已在进程入口统一打了补丁，这里对高频调用点再显式指定一次：
#   _check_adb 每 5 秒跑一次，是历史上最明显的那个"黑框"来源，不能被绕过。）
_CREATE_NO_WINDOW = 0x08000000 if os.name == 'nt' else 0


# ADB 命令的默认超时（秒）。`adb_command` 用它做默认值，
# `adb_pull` 显式传 0 表示不限时 —— 2026-10-07 之前 pull 也用 15s，
# 导致下载超过 15 秒的文件必然失败（几十上百 MB 的音视频是常态）。
_ADB_DEFAULT_TIMEOUT = 15

logger = logging.getLogger('phonehub')
logger.setLevel(logging.INFO)
logger.propagate = False

# 日志统一交给 applog（~/PhoneHub/PhoneHub.log，100MB 滚动 × 7 份、保留 7 天）。
# ⚠️ 这里**不要**再加自己的 FileHandler —— 以前就是各自加各自的，
#    结果同时写了 log.txt / log_desktop.txt 两个小文件，用户要翻 7 天得看三处。
log_format = logging.Formatter('%(asctime)s  %(message)s', datefmt='%H:%M:%S')

try:
    import applog
    applog.setup()
except Exception:
    # 兜底：applog 万一不可用，至少别把日志丢掉
    if not logger.handlers:
        _fallback = logging.StreamHandler(sys.__stderr__ if sys.__stderr__ else None)
        _fallback.setLevel(logging.INFO)
        _fallback.setFormatter(log_format)
        logger.addHandler(_fallback)


def _load_settings_from_file():
    """从配置文件加载设置，返回字典（desktop/settings.json，与 mirror_server 同源）"""
    settings_file = os.path.join(os.path.dirname(__file__), "settings.json")
    data = {}
    if os.path.exists(settings_file):
        try:
            with open(settings_file, "r", encoding="utf-8") as f:
                data = json.load(f) or {}
        except Exception:
            data = {}
    # 令牌只有一个（secret_token）；老的 paw_token 副本从没被读过，顺手清掉。
    # 注意：paw_url 是用户自己填的公网地址，不要在这里做任何改写/过滤。
    data.pop("paw_token", None)
    return data


def _save_settings_to_file(settings):
    """保存设置到配置文件"""
    settings_file = os.path.join(os.path.dirname(__file__), "settings.json")
    with open(settings_file, "w", encoding="utf-8") as f:
        json.dump(settings, f, indent=2, ensure_ascii=False)


# 通道优先级
CHANNEL_NONE = "none"
CHANNEL_ADB = "adb"
CHANNEL_WIFI = "wifi"
CHANNEL_CLOUDFLARE = "cloudflare"  # Cloudflare 隧道：手机通过公网地址直连电脑（本机回环转发）
CHANNEL_PRIORITY = {CHANNEL_ADB: 3, CHANNEL_WIFI: 2, CHANNEL_CLOUDFLARE: 1, CHANNEL_NONE: 0}


class ConnectionManager(QObject):
    # ==================== 类常量 ====================
    DEFAULT_SECRET_TOKEN = "541881452418845"
    DEFAULT_PORT = 58627
    CHUNK_SIZE = 524288  # 512KB，减少文件传输的HTTP请求数量，降低延迟
    LOG_DIR = os.path.join(os.path.expanduser("~"), "PhoneHub")
    LOG_FILE = os.path.join(LOG_DIR, "log.txt")
    UPGRADE_CONFIRM_COUNT = 3
    DOWNGRADE_FAIL_COUNT = 3
    RECONNECT_RETRY = 3
    PROBE_INTERVAL = 5
    FILE_TRANSFER_TIMEOUT = 300
    WATCHDOG_INTERVAL = 5
    MEDIA_MONITOR_INTERVAL = 1
    STATUS_MONITOR_IDLE_THRESHOLD = 15
    STATUS_PUSH_INTERVAL = 2.0      # 电脑状态推送给手机的间隔（秒）
    CLIPBOARD_MONITOR_INTERVAL = 1.5
    # 抓屏+JPEG 编码实测单帧约 95ms（降档后约 40ms），原先按 60fps 设的 0.016s
    # 纯属空转开销：线程实际只有 ~10fps，却一直占满一个核。改成 0.1s 真实节流。
    PC_STREAM_FPS_DELAY = 0.1
    VERIFY_SERVER_DELAY = 2
    VERIFY_SERVER_TIMEOUT = 2
    WAIT_FOR_CONNECTION_TIMEOUT = 10
    ADB_FORWARD_TIMEOUT = 2
    ADB_TCPID_TIMEOUT = 10
    ADB_COMMAND_TIMEOUT = 15
    RECONNECT_WAIT = 2
    PROBE_WAIT = 5
    MEDIA_KEY_DELAY = 0.05
    DELAYED_MEDIA_CHECK_DELAY = 0.6

    # 例行/高频请求：只写 DEBUG，不进控制台与日志文件（否则每秒数条把日志刷满）。
    # 保留在 INFO 的才是「关键操作」：文件传输、连接、截图、投屏、命令等。
    QUIET_PHONE_ACTIONS = {
        "获取电脑状态", "合并轮询(status+msg)", "获取消息", "ping",
        "获取电脑画面帧", "获取电脑摄像头帧",
        "获取电脑驱动器列表", "下载文件分块", "上传文件分块",
    }
    # 电脑→手机方向的高频消息同样降级
    QUIET_PC_ACTIONS = {"status", "ping", "media_info", "cpu"}

    # ==================== 信号定义 ====================
    connection_status_changed = pyqtSignal(bool, str)
    connection_message_changed = pyqtSignal(str)
    cpu_usage_received = pyqtSignal(float)
    phone_cpu_received = pyqtSignal(float)
    phone_status_received = pyqtSignal(dict)
    message_received = pyqtSignal(dict)
    command_received = pyqtSignal(dict)
    clipboard_received = pyqtSignal(str, str)  # text, source
    text_received = pyqtSignal(str, str)
    clipboard_favorite_received = pyqtSignal(str, bool)  # text, favorite (save.md 功能23 收藏同步)
    file_transfer_progress = pyqtSignal(str, int, int, float)
    file_transfer_complete = pyqtSignal(str, str)
    file_receive_started = pyqtSignal(str, int, str)
    # 收到的文件**需要用户点一下**才开始（自动接收关着时）。
    # 角标提示窗靠它把界面切成「接收 / 拒绝」；不开自动接收的用户得能看到入口。
    file_receive_waiting = pyqtSignal(str, str, int)   # file_id, file_name, file_size
    # 我们**开始发**一个文件（PC→手机）。file_transfer_progress 只有 file_id/大小，
    # 拿不到文件名，所以单独发一个事件给左下角的提示窗用。
    file_send_started = pyqtSignal(str, str, int)      # file_id, file_name, file_size
    file_transfer_cancelled = pyqtSignal(str)  # 对端取消传输
    file_transfer_paused = pyqtSignal(bool)  # 对端暂停/继续传输
    notification_received = pyqtSignal(dict)
    # 手机上报的「正在播放」（控制面板的播放器组件用）。
    # 注意：与 media_info 方向相反 —— media_info 是电脑把自己的媒体会话推给手机，
    # 这个是手机把自己在放什么告诉电脑。
    now_playing_received = pyqtSignal(dict)
    # 本机其它进程（「手机屏幕」窗口）请求主程序开某个界面，如 "open_control_panel"
    ui_command = pyqtSignal(str)
    location_received = pyqtSignal(list)
    power_action_received = pyqtSignal(str)
    file_sent = pyqtSignal(str)
    clipboard_sent = pyqtSignal()
    screenshot_received = pyqtSignal(str)
    app_list_received = pyqtSignal(list)
    file_list_received = pyqtSignal(str, list, bool)  # 文件列表（WiFi 通道）：path, files, need_storage_permission
    url_history_sync_received = pyqtSignal(list)  # URL 历史同步（list of {url, direction, timestamp}）
    phone_frame_received = pyqtSignal(bytes)  # 手机投屏画面帧 (JPEG bytes)
    camera_frame_received = pyqtSignal(bytes)  # 手机摄像头画面帧 (JPEG bytes)
    phone_audio_received = pyqtSignal(bytes)  # 手机端音频数据
    phone_volume_received = pyqtSignal(int)   # 手机端媒体音量变化
    phone_mute_received = pyqtSignal(bool)    # 手机静音状态变化
    clipboard_history_received = pyqtSignal(list)  # 手机端剪贴板历史同步（list of {content, source, timestamp, favorite}）

    def __init__(self):
        super().__init__()
        # 日志目录确保存在
        os.makedirs(self.LOG_DIR, exist_ok=True)

        # 预热本地曲库索引（封面来源，见 media_library 模块说明）。
        # 全量扫 351 个文件约 5 秒，**必须放后台线程** —— 放这儿同步做会拖慢启动 5 秒。
        # 没索引也不影响：media_library.cover_base64 内部会按需懒建。
        try:
            threading.Thread(target=self._warm_music_index, daemon=True).start()
        except Exception:
            pass
        
        # 缓存设置（避免每次读取文件）
        self._settings_cache = {}
        self._load_settings_cache()
        self.secret_token = self._settings_cache.get("secret_token", self.DEFAULT_SECRET_TOKEN)
        
        self.app = Flask(__name__)
        # 防止持有 token 的客户端用超大请求体打爆内存（帧/音频接口按 MB 计足够）
        self.app.config['MAX_CONTENT_LENGTH'] = 64 * 1024 * 1024
        self.app.logger.removeHandler(default_handler)
        werkzeug_logger = logging.getLogger('werkzeug')
        werkzeug_logger.removeHandler(default_handler)
        # werkzeug 的访问日志也进**同一个** PhoneHub.log：直接复用 phonehub 的 handler，
        # 不再单独开 log.txt（以前那个 5MB × 3 的小文件就是日志分散的元凶）。
        # 高频轮询/拉帧的 INFO 访问日志不记，只留 WARNING 以上，防止把 100MB 刷爆。
        werkzeug_logger.handlers = []
        werkzeug_logger.propagate = False
        werkzeug_logger.setLevel(logging.WARNING)
        for _h in logger.handlers:
            werkzeug_logger.addHandler(_h)
        self.server_thread = None
        self.is_running = False
        # 端口：以 settings.json 的 port 为准（设置页可改，改完需重启）。
        # ⚠️ 原来这里恒为 DEFAULT_PORT 且**从不落盘** —— 设置页改了端口、重启后
        #    又变回 58627，用户以为改过了。现在读回设置文件（写入见 _save_settings_cache）。
        #    外部进程（右键「发送到」脚本 send_to_phone.py）也靠这个值找主程序，
        #    所以必须持久化，不能只存在内存里。
        try:
            self.port = int(self._settings_cache.get("port") or self.DEFAULT_PORT)
        except (TypeError, ValueError):
            self.port = self.DEFAULT_PORT
        self.device_id = str(uuid.uuid4())
        self._last_power_cmd_time = 0.0  # 危险电源命令频率限制（30s 内一次）

        self.phone_connected = False
        self.current_channel = CHANNEL_NONE
        self.phone_ip = None
        self.cached_phone_ip = None
        self.adb_device_id = None

        self.last_phone_seen = 0
        self.last_pc_clipboard = ""
        self.clipboard_monitor_running = False
        self._last_remote_clipboard = ""
        self._last_remote_clipboard_time = 0.0

        self.file_transfer_active = False
        self.current_file_id = None
        self.last_transfer_progress_time = 0.0  # 最近一次进度信号时间（秒级时间戳）
        self._last_upload_emit_time = 0.0  # 上传进度信号 0.1s 节流
        self._last_download_emit_time = 0.0  # 下载进度信号 0.1s 节流
        self.file_transfer_cancel = False
        self._transfer_paused = False
        # PC→手机「下载」专用取消位：与全局 file_transfer_cancel 解耦，
        # 避免其它方向（上传/别的功能置位）把正在下载的流在第一块之后截断
        self._download_cancel = False
        # 「文件管理」页发起手机文件下载时置真：收到该次 send_file_head 后自动回 file_accept。
        # 原先必须切到「文件传输」页手动点接受，而浏览手机文件后点下载本身已是一次明确操作，
        # 再要求二次确认会让「下载」看起来毫无反应（手机端等 120s 后自行放弃）。
        # ── 「自动接收」开关（2026-10-20 按用户要求新增，文件传输页有勾选框）──
        # 语义：**管自己这一端"收"文件**，不管发。
        #   电脑端开 = 手机发来的文件直接接收，不用你在文件传输页点「接受」；
        #   关     = 等用户点「接受」才开始收（默认）。
        # 持久化在 desktop/settings.json（和 secret_token / port 同一处）。
        self.auto_accept_receive = bool(self._settings_cache.get("auto_accept_receive", False))
        # ⚠️ 这个 `_auto_accept_receive` 是**内部一次性标记**，不是用户设置：
        #    「远程文件管理」页发起的下载会临时置 True，用完立刻清掉。
        #    绝对不能把用户设置写进它 —— 会被那两处 `= False` 顺手清掉。
        self._auto_accept_receive = False
        # 一次性标记的打点时间：超过 _AUTO_ACCEPT_TTL 没被消费就作废（见 _auto_accept_incoming）
        self._auto_accept_receive_at = 0.0
        #: 一次性自动接收标记的有效期（秒）。文件管理页发起下载后手机若一直没回应，
        #:  30 秒后作废，否则开关会"永远自动接收"（2026-10-20 用户反馈）。
        self._AUTO_ACCEPT_TTL = 30.0
        # 「手机点名要文件」（远程文件管理的下载/下载并打开）的待发队列。
        # send_file 同时只允许一个传输，多选下载时后面的会被"忙"挡掉，
        # 所以排队，等当前这次传完再接着发（见 _flush_pc_file_queue）。
        # 元素是 (路径, 收完是否自动打开, auto_accept)：
        #   auto_accept 三态 —— True 强制自动接收 / None 跟随上面那个开关。
        #   ⚠️ 必须跟着排队一起存：右键发送(跟随开关) 和 手机点名下载(强制 True)
        #      可能同时排队，不能到出队时再用同一个默认值。
        self._pc_file_queue = []
        # save.md：接收文件统一存到 F:\desk\手机上传
        self.receive_dir = r"F:\desk\手机上传"
        try:
            os.makedirs(self.receive_dir, exist_ok=True)
        except Exception as e:
            logger.warning("默认接收目录不可用(%s)，回退到用户目录: %s", e, self.receive_dir)
            self.receive_dir = os.path.expanduser("~/PhoneHub/Received")
            try:
                os.makedirs(self.receive_dir, exist_ok=True)
            except Exception as e2:
                logger.warning("回退接收目录创建失败: %s", e2)

        self.cmd_queue = deque(maxlen=200)  # 历史兼容保留（无实际消费者）
        self.msg_queue = deque(maxlen=500)  # 上限防手机断连期间无限堆积
        self.queue_lock = threading.Lock()

        # 手机上报的亮/灭屏状态（None=从未上报过，视作未知）
        self.phone_screen_locked = None
        self.phone_screen_state_at = 0.0
        # 手机端媒体音量/静音缓存（供外部进程从 /api/status 读取）
        self.phone_volume = None
        self.phone_muted = None

        # save.md 功能7：电脑→手机推流（手机轮询拉取 JPEG 帧）
        self._pc_stream_running = False
        self._pc_stream_thread = None
        self._latest_frame = None  # bytes (JPEG)
        self._frame_lock = threading.Lock()

        # save.md 功能8：电脑摄像头→手机推流
        self._pc_camera_running = False
        self._pc_camera_thread = None
        self._latest_camera_frame = None  # bytes (JPEG)，给手机
        # 同一个采集帧的 QImage 版本，给「电脑摄像头预览」窗口本地显示。
        # 为什么要多存一份：解码一张 1280x720 JPEG 实测要 25ms，放在 UI 线程上 25fps
        # 就占满 63% 的界面线程 → 预览明显卡。这里在采集线程直接转好，UI 线程只做一次
        # QPixmap.fromImage（约 2ms，无解码）。
        self._latest_camera_qimage = None
        self._camera_frame_seq = 0   # 摄像头帧序号（配合 /api/camera_frame?since= 去重）
        self._camera_lock = threading.Lock()

        # 手机→电脑投屏与内录音频**不再走本服务**：那套已按原样搬进 desktop/mirror_server.py
        # （独立端口 5423，协议见 cs_apps/Screen_mirroring）。这里只保留摄像头预览帧。
        self._latest_phone_frame = None
        self._phone_frame_lock = threading.Lock()

        # 电脑→手机声音传输：电脑端捕获系统播放声音（WASAPI loopback，非麦克风）
        self._pc_audio_running = False
        self._pc_audio_thread = None
        self._pc_audio_queue = deque(maxlen=60)  # 有界队列，连续推流；封顶约 5s 防止断流后延迟累积
        self._pc_audio_lock = threading.Lock()
        self._pc_audio_source = "none"  # none / loopback

        self.outgoing_file_path = None
        self.outgoing_file_id = None
        self.outgoing_file_size = 0

        # 文件冲突等待处理（PC→手机方向的文件下载冲突）
        self._pending_conflict = {}
        # 2026-10-20 起：head 只登记文件信息、**真正确认时才启动接收**，
        # 防止「没点接受也把文件收进来」的 bug（用户实测）。
        self._pending_incoming = {}
        # 近期「PC→手机」发送记录：{file_id: (path, size)}，最多留 16 条。
        # 手机端可能发来**迟到/重复/乱序**的 /api/download_file 请求（文件夹多文件排队时
        # 必然出现：outgoing_file_id 已经指向下一个文件了，老请求就会被 404）。
        # 命中这里就直接照发，别再把 404 甩给用户。
        self._recent_outgoing = {}
        self._conflict_lock = threading.Lock()
        # 标志：是否正在等待UI处理冲突解析（用于避免重复弹窗）
        self._awaiting_conflict_resolution = False

        # 升降级计数器
        self.upgrade_confirm = {}  # channel -> count
        self.downgrade_fail = {}   # channel -> count
        # Cloudflare 隧道降级确认计数（从 ADB/WiFi 降到隧道需连续多次，见 _update_phone_connection）
        self._cf_confirm = 0
        self.transfer_in_progress = False  # 传输期间暂停通道切换

        # IP缓存文件
        self.ip_cache_file = os.path.join(os.path.expanduser("~"), ".phonehub_ip_cache")
        self._cached_cpu = 0.0  # 保留用于状态信息，不再在UI显示
        try:
            psutil.cpu_percent(interval=0.1)
        except Exception:
            pass

        self._setup_flask_routes()
        self._get_local_ip()
        self._load_cached_ip()

        # 媒体信息监测（主动推送，只比较歌曲名和作者）
        self._last_media_title = ""
        self._last_media_artist = ""
        self._media_monitor_running = False
        self._media_monitor_thread = None
        self._start_media_monitor()

    # ==================== 日志方法 ====================

    def _warm_music_index(self):
        """后台预热本地曲库索引（封面来源）。

        单独抽出来是为了能被 __init__ 用 daemon 线程调起 —— 扫 351 个文件
        要 5 秒，放启动关键路径上会明显拖慢开界面。
        """
        try:
            import media_library
            n = media_library.build_index()
            if n:
                self.log("[曲库] 索引就绪: %d 条（目录 %s）" % (n, media_library.DEFAULT_LIB_DIR))
            else:
                self.log("[曲库] 未找到可用曲库：%s（封面将回退用手机上报的）"
                         % media_library.DEFAULT_LIB_DIR)
        except Exception as e:
            self.log("[曲库] 索引失败: %s" % e)

    def log(self, msg):
        """统一的日志方法（关键信息/错误，INFO）"""
        logger.info(msg)

    def log_debug(self, msg):
        """细节/排查用（默认不显示在控制台，需要时把日志级别调到 DEBUG）"""
        logger.debug(msg)

    def log_phone_request(self, action, detail=""):
        """记录手机请求：例行轮询/取帧等高频动作只写 DEBUG，避免刷屏。"""
        msg = f"手机请求 {action}"
        if detail:
            msg += f" - {detail}"
        if action in self.QUIET_PHONE_ACTIONS:
            logger.debug(msg)
        else:
            logger.info(msg)

    def log_pc_send(self, action, detail=""):
        """记录电脑发送：高频内部消息只写 DEBUG。"""
        msg = f"电脑发送 {action}"
        if detail:
            msg += f" - {detail}"
        if action in self.QUIET_PC_ACTIONS:
            logger.debug(msg)
        else:
            logger.info(msg)

    # ==================== 设置缓存 ====================

    def _load_settings_cache(self):
        """加载并缓存设置文件"""
        self._settings_cache = _load_settings_from_file()

    def _save_settings_cache(self, secret_token=None, paw_url=None, port=None,
                             auto_accept_receive=None):
        """保存设置到缓存和文件（desktop/settings.json 为唯一权威来源）"""
        if secret_token is not None:
            self._settings_cache["secret_token"] = secret_token
        if paw_url is not None:
            self._settings_cache["paw_url"] = paw_url
        if port is not None:
            # 端口也要落盘：右键「发送到」脚本靠它找主程序（见 send_to_phone.py）
            self._settings_cache["port"] = int(port)
        if auto_accept_receive is not None:
            self._settings_cache["auto_accept_receive"] = bool(auto_accept_receive)
        _save_settings_to_file(self._settings_cache)

    def set_auto_accept_receive(self, on):
        """设置「自动接收」（文件传输页的勾选框）并落盘。"""
        self.auto_accept_receive = bool(on)
        try:
            self._save_settings_cache(auto_accept_receive=self.auto_accept_receive)
        except Exception as e:
            self.log(f"保存「自动接收」设置失败: {e}")

    def _auto_accept_incoming(self):
        """这一笔「手机发来的文件」是否应当自动确认接收。

        两个来源取或：用户设置（持久） + 内部一次性标记（文件管理页发起的下载）。

        ⚠️ 一次性标记**必须过期**（2026-10-20 用户反馈「自动接收开关开了没开一个样」）：
        文件管理页发起下载后，如果手机一直没回应（掉线/取消/手机没这个文件），
        标记会一直留在 True，导致**之后每一次**手机发文件都被自动接收，
        等于开关失灵。这里给它 30 秒有效期，过期即作废。
        """
        if self._auto_accept_receive:
            if time.time() - self._auto_accept_receive_at > self._AUTO_ACCEPT_TTL:
                self.log("[file] 一次性自动接收标记已过期（>%.0fs），作废" % self._AUTO_ACCEPT_TTL)
                self._auto_accept_receive = False
            else:
                return True
        return bool(self.auto_accept_receive)

    def get_tunnel_url(self):
        """当前记录的 Cloudflare 隧道地址（供手机端填写，不是本机监听地址）。"""
        return (self._settings_cache.get("paw_url") or "").strip()

    def set_tunnel_url(self, url):
        """记录 Cloudflare 隧道地址（桌面端自己不消费，只作为给用户/手机看的配置）。"""
        self._settings_cache["paw_url"] = (url or "").strip()
        _save_settings_to_file(self._settings_cache)

    def is_http_channel(self, channel=None):
        """当前通道是否走 HTTP 数据通道（WiFi 直连 或 Cloudflare 隧道）。

        WiFi 与 Cloudflare 隧道在协议上是**同一套**：手机轮询 /api/* 拉数据、POST 上传/下载。
        页面里凡是要判断「能不能做数据操作」的地方都应该用这个判断，别再写 `== "wifi"` ——
        接入 Cloudflare 通道后，那些分支会全部落到「未连接」，误报「请先连接手机」，
        甚至因为模态弹窗阻塞事件循环而让界面看起来卡死。
        """
        ch = self.current_channel if channel is None else channel
        return ch in (CHANNEL_WIFI, CHANNEL_CLOUDFLARE)

    def channel_display(self, channel=None):
        """通道的中文显示名（页面标签统一用它，别再各自拼字符串）。

        ⚠️ 2026-10-25（用户 #14）：通道显示里的旧文案「USB 线」→「adb通道」。
        用户要求「通道显示统一叫 adb通道」—— 这条通道现在既可能是 USB 插线，
        也可能是无线的 `adb tcpip`（WiFi ADB），沿用旧文案会误导（无线连着却显示 USB）。
        `channel_display()` 是**唯一**出口：改这一处，apk_install / app_manager /
        camera / file_manager / screen_mirror 等页面的「当前通道」标签一起生效。
        """
        ch = self.current_channel if channel is None else channel
        return {
            CHANNEL_ADB: "adb通道",
            CHANNEL_WIFI: "WiFi 直连",
            CHANNEL_CLOUDFLARE: "Cloudflare 隧道",
            CHANNEL_NONE: "未连接",
        }.get(ch, str(ch))

    def _get_local_ip(self):
        s = None
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.settimeout(1)
            # 使用公网 DNS 服务器检测本机局域网 IP，比 10.255.255.255 更可靠
            s.connect(("8.8.8.8", 80))
            self.local_ip = s.getsockname()[0]
        except Exception:
            # 回退：尝试绑定到所有接口获取非回环 IP
            try:
                hostname = socket.gethostname()
                ips = socket.gethostbyname_ex(hostname)[2]
                non_loopback = [ip for ip in ips if not ip.startswith("127.")]
                self.local_ip = non_loopback[0] if non_loopback else "127.0.0.1"
            except Exception:
                self.local_ip = "127.0.0.1"
        finally:
            if s:
                try:
                    s.close()
                except Exception:
                    pass

    def _load_cached_ip(self):
        try:
            if os.path.exists(self.ip_cache_file):
                with open(self.ip_cache_file, 'r') as f:
                    self.cached_phone_ip = f.read().strip()
        except Exception:
            pass

    def _save_cached_ip(self, ip):
        self.cached_phone_ip = ip
        try:
            with open(self.ip_cache_file, 'w') as f:
                f.write(ip)
        except Exception:
            pass

    def _setup_flask_routes(self):
        @self.app.before_request
        def check_auth():
            if request.path == '/favicon.ico':
                return None
            auth = request.headers.get('Authorization', '')
            if auth != f'Bearer {self.secret_token}':
                remote = request.remote_addr or 'unknown'
                # 记录认证失败详情（token 脱敏，避免完整 token 落入日志被本机进程窃取）
                def _mask(token):
                    t = token.replace('Bearer ', '')
                    return f"Bearer {t[:3]}***{t[-2:]}" if len(t) > 5 else "***"
                self.log(f"[AUTH FAIL] 来自 {remote} {request.method} {request.path} | 手机端发送='{_mask(auth)}' | 电脑端期望='{_mask('Bearer ' + self.secret_token)}'")
                return jsonify({'error': 'unauthorized'}), 403

        @self.app.errorhandler(Exception)
        def handle_exception(e):
            """全局异常处理：防止请求处理异常导致服务器崩溃"""
            self.log(f"Flask 请求处理异常: {e}")
            return jsonify({'error': str(e)}), 500

        def _update_phone_connection():
            """从请求来源更新手机 IP 和通道状态（复用逻辑）"""
            remote_ip = request.remote_addr
            if not remote_ip:
                return
            # Cloudflare 隧道：手机通过公网地址直连，经 cloudflared 本机转发后 remote_addr 为 127.0.0.1，
            # 用手机端上报的 X-Channel 头区分（与 ADB 的 127.0.0.1 不混淆）
            phone_channel = request.headers.get('X-Channel', '').lower()
            # 记一次通道判定依据（来源+手机自称的通道，变了才记）：
            # 排查「手机以为自己在哪个通道」最直接 —— 它若以为在 WiFi，就会去连
            # <电脑局域网IP>:4598，而手机在外网时那个请求永远到不了电脑。
            _key = (remote_ip, phone_channel)
            if _key != getattr(self, '_last_chan_key', None):
                self._last_chan_key = _key
                self.log(f"[通道] 请求来自 {remote_ip} · 手机自称 X-Channel={phone_channel or '（无）'}"
                         f" · 当前通道 {self.current_channel}")
            self.last_phone_seen = time.time()
            if phone_channel == CHANNEL_CLOUDFLARE:
                if not self.phone_connected or self.current_channel == CHANNEL_NONE:
                    # 首次连接：立即建立
                    self._cf_confirm = 0
                    self._set_channel(CHANNEL_CLOUDFLARE)
                elif self.current_channel == CHANNEL_CLOUDFLARE:
                    self._cf_confirm = 0
                else:
                    # 从更高优先级通道（ADB/WiFi）降到隧道：连续确认，避免一发带头的请求
                    # 就把已建立的直连通道顶掉（ADB 升级本来就要连续 3 次确认，降级同理）
                    self._cf_confirm = getattr(self, '_cf_confirm', 0) + 1
                    if self._cf_confirm >= self.UPGRADE_CONFIRM_COUNT:
                        self._cf_confirm = 0
                        self._set_channel(CHANNEL_CLOUDFLARE)
                return
            # 非隧道通道的请求：清掉隧道确认计数
            self._cf_confirm = 0
            if remote_ip != '127.0.0.1':
                if self.phone_ip != remote_ip:
                    self.phone_ip = remote_ip
                    self._save_cached_ip(remote_ip)
            if not self.phone_connected:
                if remote_ip == '127.0.0.1' and self.adb_device_id:
                    self._set_channel(CHANNEL_ADB)
                else:
                    self._set_channel(CHANNEL_WIFI)

        def _get_system_status():
            """获取电脑系统状态信息（复用逻辑）"""
            mem = psutil.virtual_memory()
            try:
                disk = psutil.disk_usage(os.path.expanduser('~'))
            except Exception:
                disk = psutil.disk_usage('C:\\')
            net = psutil.net_io_counters()
            return {
                'status': 'ok',
                'cpu': self._cached_cpu,
                'memory': mem.percent,
                'disk': disk.percent,
                'net_sent': net.bytes_sent,
                'net_recv': net.bytes_recv,
                'device_id': self.device_id,
                # 电脑画面推流是否在跑（手机端/「手机屏幕」窗口用来显示准确状态，不用猜）
                'pc_stream': bool(self._pc_stream_running),
                # 手机亮/灭屏：True=锁屏(灭屏) / False=正常(亮屏) / None=从未上报
                'phone_locked': self.phone_screen_locked,
                'phone_volume': self.phone_volume,
                'phone_muted': self.phone_muted,
            }

        @self.app.route('/api/status', methods=['GET'])
        def get_status():
            self.log_phone_request("获取电脑状态")
            _update_phone_connection()
            return jsonify(_get_system_status())

        @self.app.route('/api/local_cmd', methods=['POST'])
        def local_cmd():
            """本机其它进程（如独立的「手机屏幕」窗口）向手机下发快捷指令。

            与 /api/cmd（手机 → 电脑）方向相反：这条是 电脑 → 手机。
            走全局 before_request 的 Bearer 鉴权，外部进程拿不到令牌就用不了。
            """
            data = request.get_json(force=True, silent=True) or {}
            cmd = (data.get('cmd') or '').strip()
            if not cmd:
                return jsonify({'error': 'cmd required'}), 400
            extra = data.get('extra') if isinstance(data.get('extra'), dict) else None
            self.send_command(cmd, extra)
            return jsonify({'ok': True, 'cmd': cmd})

        @self.app.route('/api/local_send_file', methods=['POST'])
        def local_send_file():
            """本机其它进程把**本机文件**推给手机（资源管理器右键「发送到 → PhoneHub」）。

            与 /api/cmd（手机→电脑）方向相反；和 /api/local_cmd（电脑→手机下指令）
            也不同：这条是**电脑→手机传文件**，走已有的 PC→手机 文件传输通道 ——
            所以手机端能看到进度、进传输历史、支持断点续传。

            请求体：{"paths": ["D:\\a.pdf", ...], "open_after": false}
             · 多选时沿用 [_pc_file_queue] 排队（send_file 同一时刻只允许一个传输）。
             · auto_accept=True：用户已经明确"右键发送"了，不该再让他在手机上点一次确认。

            走全局 before_request 的 Bearer 鉴权（外部进程拿不到令牌就用不了）。

            ⚠️ 这里**不能**调 _update_phone_connection()：请求来自本机回环 127.0.0.1，
               那不是手机 —— 调了会把"手机 IP"污染成 127.0.0.1 并破坏通道判定。
            """
            data = request.get_json(force=True, silent=True) or {}
            raw_paths = data.get('paths')
            if isinstance(raw_paths, str):
                raw_paths = [raw_paths]
            if not isinstance(raw_paths, list) or not raw_paths:
                return jsonify({'ok': False, 'error': 'paths required'}), 400

            # 手机没连上就直接拒绝：否则文件只会静静堆在队列里，
            # 而调用方（右键脚本）会以为已经发出去了，用户白等。
            if not self.phone_connected or self.current_channel == CHANNEL_NONE:
                return jsonify({'ok': False, 'error': '手机未连接'}), 409

            open_after = bool(data.get('open_after', False))
            # 一次请求最多处理 50 个：防止异常调用把传输队列塞爆
            accepted, rejected = [], []
            started = queued = 0
            for raw in raw_paths[:50]:
                path = os.path.abspath(str(raw))
                if not os.path.isfile(path):
                    rejected.append(path)
                    continue
                accepted.append(path)
                # ⚠️ 2026-10-20 修：这里原先先判 `file_transfer_active` 就排队，
                # 于是**永远不给 send_file() 一次机会**去跑它自己的「卡死自动复位」
                # （send_file 内部：active 但没有 outgoing/current 或 15 秒无进度 → 复位）。
                # 状态一旦卡住，右键「发送到手机」就永远只进队列、什么都不发 ——
                # 表现就是「单文件能发（文件传输页直连 send_file），文件夹发不了」。
                # 现在一律先试 send_file()：它能发就发，真忙才排队。
                if self.send_file(path, auto_accept=False, open_after=open_after):
                    started += 1
                else:
                    # send_file 返回 False：要么真的忙，要么两个请求并发抢跑 → 排队等下一次机会
                    self._pc_file_queue.append((path, open_after, False))
                    queued += 1

            total = started + queued
            if total == 0:
                return jsonify({'ok': False, 'error': '没有可发送的文件'}), 400

            # ⚠️⚠️ 队列只会在「一次传输结束时」被推动（见 _flush_pc_file_queue 的调用点）。
            #    如果文件是被排进队列的，而此刻**又没有传输在跑**，队列就永远不会被推动
            #    —— 用户看到的是"点了发送什么也没发生"（2026-10-20 实测踩到）。
            #    这里主动推一次；推完还是起不来就如实报错，别假装成功。
            if queued and not self.file_transfer_active:
                try:
                    self._flush_pc_file_queue()
                except Exception as e:
                    self.log(f"[PC→手机] 推动发送队列失败: {e}")
            if started == 0 and not self.file_transfer_active:
                return jsonify({'ok': False,
                                'error': '当前无法开始文件传输（请检查手机是否已连接）'}), 409

            names = '、'.join(os.path.basename(p) for p in accepted[:3])
            if len(accepted) > 3:
                names += ' 等 %d 个' % len(accepted)
            self.log(f"[PC→手机] 右键发送 {total} 个文件（立即 {started} / 排队 {queued}）: {names}")
            # 主程序界面给个反馈（Flask 线程 emit → Qt 排队到主线程，安全）。
            # ⚠️ 用 getattr 取信号：legacy 副本没有 ui_command，别在这里抛 AttributeError。
            # ⚠️ 但主窗口可能藏在托盘里 → InfoBar 看不见，所以调用方（右键脚本）
            #    还会自己弹一个短提示，见 send_to_phone._toast。
            try:
                sig = getattr(self, 'ui_command', None)
                if sig is not None:
                    sig.emit("toast:已发送 %d 个文件到手机%s" % (
                        total, ("，%d 个排队中" % queued) if queued else ""))
            except Exception:
                pass
            return jsonify({'ok': True, 'started': started, 'queued': queued,
                            'rejected': rejected})

        @self.app.route('/api/local_ui', methods=['POST'])
        def local_ui():
            """本机其它进程请求主程序**开某个界面**（如控制面板）。

            和 /api/local_cmd 的区别：那条是"往手机下发指令"，这条是"让主程序动自己的 UI"。
            「手机屏幕」窗口是独立进程、又没法和主程序共用 Qt 对象，所以走这个口子。
            同样走全局 Bearer 鉴权。
            """
            data = request.get_json(force=True, silent=True) or {}
            action = (data.get('action') or '').strip()
            if not action:
                return jsonify({'error': 'action required'}), 400
            # 从 Flask 线程 emit → Qt 自动排队到主线程，安全
            self.ui_command.emit(action)
            return jsonify({'ok': True, 'action': action})

        @self.app.route('/api/now_playing', methods=['GET'])
        def api_now_playing():
            """供「手机屏幕」窗口的媒体面板取当前播放信息（2026-10-24）。

            与 /api/debug/now_playing 的区别：**不脱敏封面**（debug 那个会把 thumbnail
            换成 "<base64 N 字节>" 占位），面板要拿真 base64 才能画虚化背景。
            """
            return jsonify(getattr(self, 'last_now_playing', None) or {})

        @self.app.route('/api/debug/now_playing', methods=['GET'])
        def debug_now_playing():
            """诊断用：看电脑端**当前持有的**手机「正在播放」数据。

            为什么要这个口子（2026-10-07）：控制面板不显示曲目/封面时，要能区分
            「手机没上报」「上报了但电脑没收/没解析」「电脑收到了但面板没渲染」。
            有它就**不用 adb 拉手机日志**就能验证前两段 —— 面板排错快得多。
            封面 base64 只返回长度，避免刷屏。
            走全局 Bearer 鉴权，和别的接口一致。
            """
            d = dict(getattr(self, 'last_now_playing', None) or {})
            thumb = d.get('thumbnail') or ''
            if thumb:
                d['thumbnail'] = '<base64 %d 字节>' % len(thumb)
            return jsonify({
                'ok': True,
                'has_data': bool(getattr(self, 'last_now_playing', None)),
                'now_playing': d,
            })

        @self.app.route('/api/debug/request_now_playing', methods=['POST'])
        def debug_request_now_playing():
            """诊断用：让手机**立刻**重新上报一次「正在播放」（忽略去重）。

            手机只在曲目/播放态变化时上报，平时可能几十秒都没消息 ——
            排错时等不起，所以给一个主动拉取的口子。
            """
            self.send_command("get_now_playing")
            return jsonify({'ok': True})

        @self.app.route('/api/poll', methods=['GET'])
        def poll_all():
            """合并轮询端点：一次请求同时返回电脑状态和消息队列中的一条消息，减轻网络负担"""
            self.log_phone_request("合并轮询(status+msg)")
            _update_phone_connection()
            status_info = _get_system_status()
            # 消息：取所有待发消息（减少多次轮询延迟，快捷控制等场景）
            with self.queue_lock:
                if self.msg_queue:
                    msgs = list(self.msg_queue)
                    self.msg_queue.clear()
                    try:
                        for m in msgs:
                            _action = m.get('data', {}).get('action', '未知')
                            self.log_debug(f"[poll] 返回消息: action={_action}")
                    except Exception:
                        pass
                else:
                    msgs = []
            return jsonify({'status_info': status_info, 'msgs': msgs})

        @self.app.route('/api/cmd', methods=['POST'])
        def receive_cmd():
            data = request.get_json(force=True)
            source = data.get('source', 'phone')

            if 'action' in data:
                action = data.get('action', '')
                body = data.get('body', {}) if isinstance(data.get('body'), dict) else {}
            else:
                body = data.get('data', {})
                action = body.get('action', '')

            self.log_phone_request(action)

            # 更新手机 IP 和通道状态
            _update_phone_connection()

            def delete_pending_conflict(file_id):
                with self._conflict_lock:
                    if file_id in self._pending_conflict:
                        del self._pending_conflict[file_id]

            # cmd_queue 无消费者，仅为兼容保留（上限防内存无限增长）
            with self.queue_lock:
                self.cmd_queue.append(data)

            if action == 'cmd':
                self._handle_remote_command(body)
                self.command_received.emit(body)
            elif action == 'text_input':
                # 手机端「远程控制键盘」发来的整段文本：写剪贴板后 Ctrl+V 粘贴到电脑当前焦点窗口。
                # 走剪贴板是为了支持中文/emoji —— SendInput 只能发虚拟键码，表达不了非 ASCII。
                self._handle_text_input(body)
            elif action == 'pc_audio_listen':
                # 手机端「电脑声音实时收听」开/关上报。与投屏「试听手机声音」互斥：
                # 两者同开会形成 扬声器→拾音→扬声器 的反馈回路（啸叫），必须二选一。
                on = bool(body.get('on'))
                # 手机端会重复上报同一状态（页面加载、切页面、applyConfig 都会上报），
                # 只在真正变化时记一条日志，这样日志里每个收听会话就只剩一头一尾两条。
                if getattr(self, '_pc_audio_listen_on', None) != on:
                    self._pc_audio_listen_on = on
                    try:
                        from audio_web_player import log_listen
                        log_listen(on)
                    except Exception:
                        pass
                monitor_on = False
                try:
                    import requests as _rq
                    st = _rq.get('http://127.0.0.1:5423/status', timeout=1.5,
                                 headers={'Authorization': f'Bearer {self.secret_token}'}).json()
                    monitor_on = int(((st.get('audio') or {}).get('listeners')) or 0) > 0
                except Exception:
                    monitor_on = False   # 5423 没开 = 没在投屏，不存在冲突
                if on and monitor_on:
                    self.log('[互斥] 手机要收听电脑声音，但电脑端正在试听手机声音 → 否决（防啸叫）')
                    self._send_to_phone({"token": self.secret_token, "activate": "send",
                                         "source": "pc", "data": {"action": "pc_audio_conflict"}})
                else:
                    try:
                        import requests as _rq
                        _rq.post('http://127.0.0.1:5423/pc_audio_listen',
                                 params={'on': 1 if on else 0}, timeout=1.5,
                                 headers={'Authorization': f'Bearer {self.secret_token}'})
                    except Exception:
                        pass
            elif action in ('clipboard', 'clipboard_set'):
                text = body.get('txt', body.get('text', ''))
                # 内容对比：仅当远端剪贴板与本地不同时才覆盖本地
                # 不使用时间戳对比，避免时钟差异导致新内容被拒绝
                if text and text != self.last_pc_clipboard:
                    # 时间窗口抑制：记录远端推送内容与时间，剪贴板监控线程据此识别回环
                    self._last_remote_clipboard = text
                    self._last_remote_clipboard_time = time.time()
                    self.last_pc_clipboard = text
                    self.clipboard_received.emit(text, source)
            elif action == 'clipboard_favorite':
                text = body.get('content', '')
                favorite = body.get('favorite', False)
                if text:
                    self.clipboard_favorite_received.emit(text, favorite)
            elif action in ('txt', 'text', 'input_text'):
                text = body.get('txt', body.get('text', ''))
                filename = body.get('filename', '')
                self.text_received.emit(text, filename)
            elif action == 'request_pc_file':
                # 手机端「远程文件管理」页点名要电脑上的某个文件（下载 / 下载并打开）。
                # 走文件传输通道发出：手机端能看到进度、进传输历史、支持断点续传，
                # 并带 auto_accept 让手机自动接收，不必再手动确认一次。
                path = body.get('path', '') or ''
                open_after = bool(body.get('open_after', False))
                if not path or not os.path.exists(path):
                    self.log(f"[PC→手机] 手机请求的文件不存在，忽略: {path}")
                elif self.file_transfer_active:
                    # 已有传输在进行：排队（多选下载时否则只有第一个能成功）
                    # auto_accept=True：手机点名的下载，不排队保留会变成"要再点一次确认"
                    self._pc_file_queue.append((path, open_after, True))
                    self.log(f"[PC→手机] 已有传输在进行，排队等待: {os.path.basename(path)}"
                             f"（队列 {len(self._pc_file_queue)}）")
                else:
                    ok = self.send_file(path, auto_accept=True, open_after=open_after)
                    if ok:
                        self.log(f"[PC→手机] 手机请求文件: {path} → 已开始发送")
                    else:
                        # 可能是两个请求并发抢跑（手机端是多选循环发过来的）→ 排队等下一次机会
                        self._pc_file_queue.append((path, open_after, True))
                        self.log(f"[PC→手机] 发送未开始，排队等待: {os.path.basename(path)}"
                                 f"（队列 {len(self._pc_file_queue)}）")
            elif action in ('send_file_head', 'file_send_head'):
                file_name = body.get('file_name', body.get('fileName', ''))
                file_size = body.get('file_size', body.get('fileSize', 0))
                file_id = body.get('file_id', body.get('fileId', ''))
                self.log_phone_request("发送文件", f"name={file_name}, size={file_size}, id={file_id}")
                
                # Check for file conflict before starting receive
                conflict_target = os.path.join(self.receive_dir, os.path.basename(file_name))
                if os.path.exists(conflict_target) and self._auto_accept_incoming():
                    # 「文件管理」页发起的下载：重名自动加序号后直接接收。
                    # 不能走下面的冲突询问流程 —— 那条路要求用户切到文件传输页做决策，
                    # 而下载是文件管理页里一步到位的操作，卡在这里等于「下载没反应」。
                    _base, _ext = os.path.splitext(os.path.basename(file_name))
                    _i = 1
                    while os.path.exists(os.path.join(self.receive_dir, f"{_base}({_i}){_ext}")):
                        _i += 1
                    auto_name = f"{_base}({_i}){_ext}"
                    self.log(f"[file] 目标重名，自动改名为 {auto_name} 后接收")
                    self._start_file_receive(file_id, auto_name, file_size)
                    self.file_receive_started.emit(auto_name, file_size, file_id)
                    self._auto_accept_receive = False
                    self.send_file_accept(file_id, auto_name)
                elif os.path.exists(conflict_target):
                    # File exists - send conflict notification to phone instead of proceeding
                    self.log_phone_request("文件冲突", f"{file_name} 已存在，等待手机决策")
                    # Store conflict info temporarily
                    with self._conflict_lock:
                        self._pending_conflict[file_id] = {
                            'file_name': file_name,
                            'file_size': file_size,
                            'target_path': conflict_target,
                            'timestamp': time.time()
                        }
                    # Send conflict notification to phone
                    conflict_msg = {
                        "token": self.secret_token,
                        "activate": "send",
                        "source": "pc",
                        "data": {
                            "action": "file_conflict",
                            "file_id": file_id,
                            "file_name": file_name,
                            "file_size": file_size,
                            "existing_file": os.path.basename(conflict_target)
                        }
                    }
                    self._send_to_phone(conflict_msg)
                    # Do NOT emit file_receive_started yet; wait for phone's response
                else:
                    # 2026-10-20 用户实测：角标弹出、没点「接收」、文件还是进来了。
                    # 根因：原来这里**无条件**先 _start_file_receive()，把 current_file_id 置好，
                    # 而 /api/upload_file 只认 current_file_id —— 手机一旦开传块就会被照收。
                    # 现在改成：只登记文件信息，等真正确认时才启动接收。
                    self._pending_incoming[file_id] = (file_name, int(file_size or 0))
                    if self._auto_accept_incoming():
                        self._auto_accept_receive = False   # 只清一次性标记，不动用户设置
                        self.send_file_accept(file_id, os.path.basename(file_name))
                    else:
                        # 没开自动接收：手机在等我们确认。得让右下角提示窗显示
                        # 「接收 / 拒绝」—— 否则用户根本不知道有文件来了
                        # （主窗口平时藏在托盘里，文件传输页根本看不到）。
                        self.file_receive_waiting.emit(file_id, file_name, file_size)
            elif action == 'transfer_control':
                # 手机端发来的传输控制消息（暂停/继续/取消）
                ctrl = body.get('ctrl', '')
                self.log_phone_request("传输控制", f"ctrl={ctrl}")
                if ctrl == 'cancel':
                    self.file_transfer_cancel = True
                    self._download_cancel = True     # 手机取消：停掉 PC→手机下载流
                    self._transfer_paused = False
                    self.file_transfer_cancelled.emit(body.get('file_id', ''))
                elif ctrl == 'pause':
                    self.file_transfer_cancel = True
                    self._download_cancel = True     # 手机暂停：停掉 PC→手机下载流
                    self._transfer_paused = True
                    self.file_transfer_paused.emit(True)
                elif ctrl == 'resume':
                    self.file_transfer_cancel = False
                    self._download_cancel = False    # 手机恢复：允许重新续传下载
                    self._transfer_paused = False
                    self.file_transfer_paused.emit(False)
            elif action == 'chunk':
                pass
            elif action in ('file_complete', 'file_send_complete'):
                file_id = body.get('file_id', body.get('fileId', ''))
                if self.outgoing_file_id == file_id:
                    # 手机确认收到我们发出的文件（PC→Phone 传输完成）
                    sent_path = self.outgoing_file_path
                    self.file_sent.emit(file_id)
                    self.file_transfer_complete.emit(file_id, sent_path or "")
                    self.outgoing_file_path = None
                    self.outgoing_file_id = None
                    self.transfer_in_progress = False
                    self.file_transfer_active = False
                    # 这次传完了，接着发队列里排着的（多选下载）
                    self._flush_pc_file_queue()
                else:
                    self._complete_file_receive(file_id)
            elif action == 'ack':
                # ack 动作不应触发 file_sent（file_sent 由 file_complete 触发）。
                # 此分支保留仅为兼容性，不发射任何完成信号，避免误显示"完成"按钮。
                pass
            elif action == 'cpu':
                cpu_val = body.get('cpu', 0)
                self.phone_cpu_received.emit(float(cpu_val))
            elif action == 'phone_status':
                self.phone_status_received.emit(body)
            elif action in ('status', 'status_report'):
                cpu_val = body.get('cpu', body.get('memory_usage', 0))
                self.phone_cpu_received.emit(float(cpu_val))
                self.phone_status_received.emit(body)
                # 从状态报告中提取静音信息
                if 'muted' in body:
                    self.phone_mute_received.emit(bool(body['muted']))
            elif action == 'notification':
                self.notification_received.emit(body)
            elif action == 'now_playing':
                # 手机在放什么（曲名/歌手/封面 base64/播放中）。
                #
                # ⚠️ 手机上报的封面**不可靠**：实测 PowerAMP 给的只有 ~60px 缩略图
                # （base64 2744 字节），面板放大到 72px 必然糊；而电脑上的曲库
                # （media_library）有完整文件，100% 命中、主体 480x480。
                # 所以这里**拿曲库的图替换掉**手机那张，查不到才回退用手机的。
                # 必须在这里换（而不是面板里换）：面板拿到的就该是最终结果，
                # 否则 UI 层要关心"这图哪来的"，两条来源会混。
                #
                # ★ 2026-10-26（用户 #4"我歌曲封面呢？"）：
                #   两个真 bug 都在这段里：
                #   ① 原来用 `cover_base64(..., _orig)` —— 曲库查不到时它会**把手机那张
                #      原样返回**，于是"曲库到底有没有"这个事实被抹掉了，日志只能靠
                #      "长度变了没"去猜，猜不准（手机给 0 字节时恒等于"采用[手机]"）。
                #      现在改用 `library_cover()`：只报曲库结果，回退策略在本函数里显式决定。
                #   ② 日志里 `采用[手机] 0 字节` 其实是**一张图都没有**（手机没给封面、
                #      曲库也没匹配到），用户看到的"封面丢了"就是这个状态的误读。
                #      现在这种状态明确记成 `采用[无]`，并注明"曲库未命中"。
                _phone_len = -1                   # -1 = 曲库模块不可用
                _lib = ""
                try:
                    from media_library import library_cover as _lib_cover
                    body = dict(body or {})
                    _orig = body.get('thumbnail') or ''
                    _phone_len = len(_orig)
                    _lib = _lib_cover(body.get('title', ''), body.get('artist', ''),
                                      body.get('album', '')) or ""
                    # 曲库有图就用曲库的（更清晰）；没有就原样保留手机那张
                    body['thumbnail'] = _lib or _orig
                except Exception:
                    _phone_len = -1                # 曲库模块不可用

                # 存一份最近值：控制面板可能是后打开的，靠它回填（否则要等下一次上报）。
                self.last_now_playing = body
                # 落一条日志：面板不显示时，靠它区分「没收到」和「收到了没渲染」
                # （手机只在曲目/播放态变化时上报，所以这条不会刷屏）
                try:
                    if _lib:
                        _src = "曲库"
                    elif _phone_len > 0:
                        _src = "手机"
                    else:
                        _src = "无"
                    _final = len(body.get('thumbnail') or '')
                    _hint = ""
                    if _phone_len == -1:
                        _hint = "  ← 曲库模块不可用"
                    elif not _lib and _phone_len <= 0:
                        _hint = "  ← 曲库未匹配到，手机也没给封面"
                    self.log("[正在播放] 收到: %s / %s（手机 %d 字节 -> 采用[%s] %d 字节, playing=%s）%s" % (
                        body.get('title', ''), body.get('artist', ''),
                        _phone_len, _src, _final, body.get('playing'), _hint))
                except Exception:
                    pass
                self.now_playing_received.emit(body)
            elif action == 'location':
                point = {
                    'lat': body.get('lat', 0),
                    'lon': body.get('lon', 0),
                    'timestamp': body.get('timestamp', 0),
                    'speed': body.get('speed', 0),
                    'accuracy': body.get('accuracy', 0)
                }
                self.location_received.emit([point])
            elif action == 'location_batch':
                locations = body.get('points', body.get('locations', []))
                self.location_received.emit(locations)
            elif action in ('screenshot_request', 'pc_screenshot_request'):
                self._take_screenshot_and_send()
            elif action == 'run_as_admin':
                program = body.get('program', '')
                if program:
                    self._run_as_admin(program)
            elif action in ('power', 'power_command'):
                action_type = body.get('cmd') or body.get('type') or body.get('command', '')
                self._handle_power_action(action_type)
                self.power_action_received.emit(action_type)
            elif action == 'stop':
                self.file_transfer_cancel = True
            elif action == 'screenshot':
                screenshot_path = body.get('path', '')
                self.screenshot_received.emit(screenshot_path)
            elif action == 'app_list':
                apps = body.get('apps', [])
                self.app_list_received.emit(apps)
            elif action == 'kill_pc_process':
                pid = body.get('pid', 0)
                if pid:
                    self._kill_pc_process(pid)
            elif action == 'set_pc_process_priority':
                pid = body.get('pid', 0)
                adjustment = body.get('adjustment', 0)
                if pid:
                    self._set_pc_process_priority(pid, adjustment)
            elif action == 'file_list':
                files = body.get('files', [])
                resp_path = body.get('path', '')
                need_perm = bool(body.get('need_storage_permission', False))
                self.file_list_received.emit(resp_path, files, need_perm)
            elif action in ('open_url', 'url', 'url_push'):
                url = body.get('url', '')
                use_edge = body.get('use_edge', body.get('edge', body.get('via', True)))
                if url:
                    self._open_url_on_pc(url, use_edge)
                    # 发射信号让网页历史页面记录
                    self.command_received.emit(body)
            elif action == 'screen_click':
                norm_x = body.get('x', 0.5)
                norm_y = body.get('y', 0.5)
                op = body.get('op', 'click')
                # delta 只有滚轮用：正=上滚、负=下滚，单位「格」
                self._perform_pc_click(norm_x, norm_y, op, body.get('delta', 0))
            elif action == 'open_keyboard':
                # 手机端全屏按钮1：拉起电脑端的触摸键盘（tabtip）
                self._open_pc_touch_keyboard()
            elif action == 'phone_screen_state':
                # 手机上报亮/灭屏状态，供「手机屏幕」窗口标题显示（正常/锁屏）
                self.phone_screen_locked = bool(body.get('locked', False))
                self.phone_screen_state_at = time.time()
            elif action == 'pc_screenshot':
                # 截取电脑当前屏幕并发送给手机
                self._take_screenshot_and_send()
            elif action == 'camera_switch':
                # 手机端切换了摄像头，PC端无需额外操作
                pass
            elif action == 'volume_changed':
                # 手机端当前媒体音量（滑块同步 + 实时变化）
                try:
                    volume = int(body.get('volume', 0))
                    muted = body.get('muted')
                    # 缓存一份，供「手机屏幕」窗口等外部进程从 /api/status 读取
                    self.phone_volume = volume
                    self.phone_volume_received.emit(volume)
                    # 如果显式提供了 muted 状态，则更新静音状态
                    if muted is not None:
                        self.phone_muted = bool(muted)
                        self.phone_mute_received.emit(bool(muted))
                    elif volume == 0:
                        # 音量为 0 时视为静音（兼容旧版本）
                        self.phone_muted = True
                        self.phone_mute_received.emit(True)
                    else:
                        self.phone_muted = False
                except Exception:
                    pass
            elif action == 'url_history_sync':
                # 手机端发来 URL 历史用于同步
                history = body.get('history', [])
                if history:
                    self.url_history_sync_received.emit(history)
            elif action == 'clipboard_history':
                # 手机端发来剪贴板历史记录
                items = body.get('items', [])
                if items:
                    self.clipboard_history_received.emit(items)
            elif action == 'file_conflict_response':
                # 手机对文件冲突的响应：overwrite/rename/skip + 新文件名（如重命名）
                file_id = body.get('file_id', '')
                choice = body.get('choice', '')  # "overwrite", "rename", "skip"
                new_name = body.get('new_name', '')  # 仅当选择 rename 时有效
                
                self.log_phone_request("文件冲突响应", f"file_id={file_id}, choice={choice}, new_name={new_name}")
                
                with self._conflict_lock:
                    conflict_info = self._pending_conflict.get(file_id)
                if conflict_info is not None:
                    
                    if choice == "overwrite":
                        # 删除旧文件，继续接收
                        try:
                            os.remove(conflict_info['target_path'])
                        except Exception:
                            pass
                        # 使用原文件名
                        resolved_file_name = conflict_info['file_name']
                        # 设置标志告知UI已解决冲突，无需再次弹窗
                        self._awaiting_conflict_resolution = True
                        self._start_file_receive(file_id, resolved_file_name, conflict_info['file_size'])
                        self.file_receive_started.emit(resolved_file_name, conflict_info['file_size'], file_id)
                        # 清除标志（UI处理完后会自行恢复，但为保险起见在此重置）
                        self._awaiting_conflict_resolution = False
                        delete_pending_conflict(file_id)
                    elif choice == "rename":
                        # 使用新的文件名继续接收
                        if new_name and new_name != conflict_info['file_name']:
                            # 清洗路径穿越：手机上传的文件名只取 basename，防止 `../` 越权写盘
                            safe_new_name = os.path.basename(new_name) or conflict_info['file_name']
                            self._awaiting_conflict_resolution = True
                            self._start_file_receive(file_id, safe_new_name, conflict_info['file_size'])
                            self.file_receive_started.emit(safe_new_name, conflict_info['file_size'], file_id)
                            self._awaiting_conflict_resolution = False
                        else:
                            # 如果没有提供新文件名，自动添加序号
                            base, ext = os.path.splitext(conflict_info['file_name'])
                            i = 1
                            while True:
                                new_name = f"{base}({i}){ext}"
                                if not os.path.exists(os.path.join(self.receive_dir, new_name)):
                                    break
                                i += 1
                            self._awaiting_conflict_resolution = True
                            self._start_file_receive(file_id, new_name, conflict_info['file_size'])
                            self.file_receive_started.emit(new_name, conflict_info['file_size'], file_id)
                            self._awaiting_conflict_resolution = False
                        delete_pending_conflict(file_id)
                    elif choice == "skip":
                        # 取消传输，发送拒绝消息给手机
                        self.send_file_reject(file_id, "用户跳过")
                        self.cancel_transfer()
                        delete_pending_conflict(file_id)
                    else:
                        # 未知选择，跳过
                        self.send_file_reject(file_id, "无效的选择")
                        self.cancel_transfer()
                        delete_pending_conflict(file_id)
                else:
                    self.log_phone_request("文件冲突响应", f"找不到冲突记录 file_id={file_id}")

            return jsonify({'status': 'ok', 'cpu': self._cached_cpu})

        @self.app.route('/api/upload_file', methods=['POST'])
        def upload_file():
            """手机→PC：流式接收整个文件（支持断点续传）"""
            file_id = request.headers.get('X-File-Id', '')
            file_name = request.headers.get('X-File-Name', '')
            file_size = int(request.headers.get('X-File-Size', '0'))
            resume_offset = int(request.headers.get('X-Resume-Offset', '0'))
            self.log_phone_request("上传文件(流式)", f"file_id={file_id}, name={file_name}, size={file_size}, offset={resume_offset}")
            if not file_id or file_id != self.current_file_id:
                return jsonify({'error': 'invalid file_id'}), 400
            if self.file_transfer_cancel:
                return jsonify({'error': 'cancelled'}), 400
            # 流式写入文件
            try:
                recv_path = self.current_receive_file
                # 断点续传：如果指定了 offset，从该位置继续写入
                if resume_offset > 0 and os.path.exists(recv_path):
                    mode = 'r+b'
                    initial_written = resume_offset
                else:
                    mode = 'wb'
                    initial_written = 0
                written = initial_written
                with open(recv_path, mode) as f:
                    if resume_offset > 0:
                        f.seek(resume_offset)
                    while True:
                        if self.file_transfer_cancel:
                            break
                        chunk = request.stream.read(65536)
                        if not chunk:
                            break
                        f.write(chunk)
                        written += len(chunk)
                        self.current_receive_written = written
                        self.last_transfer_progress_time = time.time()
                        # 进度信号节流：最多每 0.1s 发一次，仅更新计数不中断接收
                        now = time.time()
                        if file_size > 0 and written >= file_size:
                            self.file_transfer_progress.emit(file_id, written, file_size, now)
                        elif now - self._last_upload_emit_time >= 0.1:
                            self._last_upload_emit_time = now
                            self.file_transfer_progress.emit(file_id, written, file_size, now)
                if self.file_transfer_cancel:
                    return jsonify({'status': 'cancelled', 'written': written}), 400
                # 接收完成
                self._complete_file_receive(file_id)
                return jsonify({'status': 'ok', 'written': written})
            except Exception as e:
                print(f"upload_file error: {e}")
                return jsonify({'error': str(e)}), 500

        @self.app.route('/api/download_file/<file_id>', methods=['GET'])
        def download_file(file_id):
            """PC→手机：流式发送整个文件（支持断点续传 Range 请求）"""
            self.log_phone_request("下载文件(流式)", f"file_id={file_id}")
            self.log(f"[download_file] 请求进入: file_id={file_id}, outgoing_file_id={self.outgoing_file_id}, outgoing_file_path={self.outgoing_file_path}, file_transfer_cancel={self.file_transfer_cancel}")
            file_path = self.outgoing_file_path
            file_size = self.outgoing_file_size
            if not file_path or self.outgoing_file_id != file_id:
                # 迟到/重复/乱序的下载请求 → 查近期发送记录再决定，别直接 404
                _recent = self._recent_outgoing.get(file_id)
                if _recent:
                    file_path, file_size = _recent
                    self.log(f"[download_file] 命中近期发送记录（迟到/重复请求）: file_id={file_id}, path={file_path}")
                else:
                    self.log(f"[download_file] 404: outgoing_file_path={self.outgoing_file_path}, outgoing_file_id={self.outgoing_file_id} != file_id={file_id}")
                    return jsonify({'error': 'not found'}), 404
            if not os.path.exists(file_path):
                self.log(f"[download_file] 404: 文件不存在 {file_path}")
                return jsonify({'error': 'file not found'}), 404

            # 解析 Range header 支持断点续传
            range_header = request.headers.get('Range', '')
            resume_offset = 0
            if range_header.startswith('bytes='):
                try:
                    resume_offset = int(range_header[6:].split('-')[0])
                except Exception:
                    resume_offset = 0
            if resume_offset >= file_size:
                resume_offset = 0

            def generate():
                """生成器流式读取文件并发送"""
                sent = resume_offset
                self.log(f"[download_file] generate() 开始: resume_offset={resume_offset}, file_size={file_size}, download_cancel={getattr(self, '_download_cancel', False)}")
                try:
                    with open(file_path, 'rb') as f:
                        if resume_offset > 0:
                            f.seek(resume_offset)
                        while True:
                            # 只认「下载专用取消位」：全局 file_transfer_cancel 会被上传/其它功能
                            # 顺手置位，用它当停止条件会导致下载在第一块（64KB）后就被截断
                            if getattr(self, '_download_cancel', False):
                                self.log(f"[download_file] 下载被取消, sent={sent}")
                                break
                            data = f.read(65536)
                            if not data:
                                break
                            yield data
                            sent += len(data)
                            self.last_transfer_progress_time = time.time()
                            # 进度信号节流：最多每 0.1s 发一次，完成那次必发（与上传方向对称）
                            now = time.time()
                            if sent >= file_size or now - self._last_download_emit_time >= 0.1:
                                self._last_download_emit_time = now
                                try:
                                    self.file_transfer_progress.emit(file_id, sent, file_size, now)
                                except Exception:
                                    pass
                except Exception as e:
                    # 生成器异常多半是「手机端提前断开」（例如接收端创建文件失败就掐了连接）
                    self.log(f"[download_file] 生成器异常: {type(e).__name__}: {e}")
                finally:
                    if sent < file_size:
                        self.log(f"[download_file] 提前结束: sent={sent}/{file_size} "
                                 f"(download_cancel={getattr(self, '_download_cancel', False)})")

            remaining = file_size - resume_offset
            resp = Response(generate(), mimetype='application/octet-stream', direct_passthrough=True)
            if resume_offset > 0:
                resp.status_code = 206
                resp.headers['Content-Range'] = f'bytes {resume_offset}-{file_size - 1}/{file_size}'
            resp.headers['Content-Length'] = str(remaining)
            resp.headers['X-File-Size'] = str(file_size)
            resp.headers['X-Resume-Offset'] = str(resume_offset)
            return resp

        @self.app.route('/api/upload_chunk/<file_id>/<int:part_num>', methods=['POST'])
        def upload_chunk(file_id, part_num):
            self.log_phone_request("上传文件分块", f"file_id={file_id}, part={part_num}")
            chunk_data = request.get_data()
            self._write_file_chunk(file_id, part_num, chunk_data)
            return jsonify({'status': 'ok'})

        @self.app.route('/api/download_chunk/<file_id>/<int:part_num>', methods=['GET'])
        def download_chunk(file_id, part_num):
            self.log_phone_request("下载文件分块", f"file_id={file_id}, part={part_num}")
            chunk_data = self._read_file_chunk(file_id, part_num)
            if chunk_data:
                file_size = self.outgoing_file_size
                if file_size > 0:
                    sent_bytes = min((part_num + 1) * self.CHUNK_SIZE, file_size)
                    self.last_transfer_progress_time = time.time()
                    self.file_transfer_progress.emit(file_id, sent_bytes, file_size, time.time())
                return Response(chunk_data, mimetype='application/octet-stream')
            return jsonify({'error': 'not found'}), 404

        @self.app.route('/api/msg', methods=['GET'])
        def get_msg():
            self.log_phone_request("获取消息")
            with self.queue_lock:
                if self.msg_queue:
                    msg = self.msg_queue.popleft()
                    return jsonify(msg)
            return jsonify({'activate': 'ping'})

        @self.app.route('/api/frame', methods=['GET'])
        def get_frame():
            self.log_phone_request("获取电脑画面帧")
            """save.md 功能7：手机轮询拉取电脑画面 JPEG 帧，附带鼠标归一化坐标"""
            # 记录拉取时间，PC 推流线程据此按需降频
            self._last_frame_pull_time = time.time()
            with self._frame_lock:
                frame = self._latest_frame
            if frame:
                from flask import Response
                resp = Response(frame, mimetype='image/jpeg')
                # 附带当前鼠标位置（归一化 0-1）- 使用 ctypes 避免 pyautogui 依赖
                try:
                    import ctypes
                    from ctypes import wintypes
                    user32 = ctypes.windll.user32
                    sw = user32.GetSystemMetrics(0)
                    sh = user32.GetSystemMetrics(1)
                    point = wintypes.POINT()
                    user32.GetCursorPos(ctypes.byref(point))
                    resp.headers['X-Cursor-X'] = f'{point.x / sw:.4f}' if sw > 0 else '0'
                    resp.headers['X-Cursor-Y'] = f'{point.y / sh:.4f}' if sh > 0 else '0'
                except Exception:
                    resp.headers['X-Cursor-X'] = '0'
                    resp.headers['X-Cursor-Y'] = '0'
                return resp
            return ('', 204)

        @self.app.route('/api/camera_frame', methods=['GET'])
        def get_camera_frame():
            self.log_phone_request("获取电脑摄像头帧")
            """save.md 功能8：手机轮询拉取电脑摄像头 JPEG 帧。

            支持 `?since=<seq>`：没有比它更新的帧就直接回 204。
            手机端因此可以高频轮询（新帧到得更及时、画面更顺），
            而不会把同一帧反复重传（原先固定 10fps 轮询且每轮都重发整帧，
            既卡又费流量）。
            """
            with self._camera_lock:
                frame = self._latest_camera_frame
                seq = self._camera_frame_seq
            if not frame:
                return ('', 204)
            try:
                since = request.args.get('since', type=int)
            except Exception:
                since = None
            if since is not None and since >= seq:
                return ('', 204)
            from flask import Response
            resp = Response(frame, mimetype='image/jpeg')
            resp.headers['X-Frame-Seq'] = str(seq)
            return resp

        @self.app.route('/api/pc_camera_command', methods=['POST'])
        def pc_camera_command():
            """S8b: 手机端请求启动/停止电脑摄像头推流"""
            data = request.get_json(force=True)
            action = data.get('action', '')
            self.log_phone_request("电脑摄像头控制", f"action={action}")
            if action == 'start':
                self.start_pc_camera()
            elif action == 'stop':
                self.stop_pc_camera()
            return jsonify({'ok': True})

        @self.app.route('/api/phone_frame', methods=['POST'])
        def receive_phone_frame():
            """手机画面帧（`?type=camera` = 摄像头预览帧）。

            注意：手机→电脑**投屏**不再走这里 —— 投屏画面/内录音频由
            `desktop/mirror_server.py` 在 5423 端口按参考工程协议（`/upload`、`/audio`）收发。
            """
            frame_data = request.get_data()
            frame_type = request.args.get('type', 'camera')
            if frame_data:
                with self._phone_frame_lock:
                    self._latest_phone_frame = frame_data
                if frame_type == 'camera':
                    self.camera_frame_received.emit(frame_data)
                else:
                    self.phone_frame_received.emit(frame_data)
            return jsonify({'status': 'ok'})

        # PC→手机声音传输已迁移到内嵌的「电脑声音」网页服务（HTTP 4598 / 音频 WS 4599，见 audio_web_player），主服务不再提供 /api/audio

        @self.app.route('/api/pc_drives', methods=['GET'])
        def get_pc_drives():
            self.log_phone_request("获取电脑驱动器列表")
            """返回电脑所有磁盘驱动器列表"""
            import string
            drives = []
            for letter in string.ascii_uppercase:
                drive = f"{letter}:\\"
                if os.path.exists(drive):
                    try:
                        usage = psutil.disk_usage(drive)
                        drives.append({
                            'name': drive,
                            'label': drive,
                            'is_dir': True,
                            'total': usage.total,
                            'used': usage.used,
                            'free': usage.free
                        })
                    except Exception:
                        drives.append({
                            'name': drive,
                            'label': drive,
                            'is_dir': True,
                            'total': 0,
                            'used': 0,
                            'free': 0
                        })
            return jsonify({'drives': drives})

        @self.app.route('/api/pc_files', methods=['POST'])
        def list_pc_files():
            self.log_phone_request("获取电脑文件列表")
            """列出电脑指定目录的文件"""
            data = request.get_json(force=True)
            path = data.get('path', 'C:\\')
            # 安全检查：防止路径遍历攻击
            if not path or not os.path.exists(path):
                # 回退到根目录
                path = 'C:\\'
            # 过滤系统隐藏文件（desktop.ini、Thumbs.db 等）
            SYSTEM_HIDDEN_FILES = {'desktop.ini', 'thumbs.db', '.ds_store', 'pagefile.sys', 'hiberfil.sys', 'swapfile.sys'}
            try:
                files = []
                for entry in os.listdir(path):
                    # 跳过系统隐藏文件和 Windows 受保护文件
                    if entry.lower() in SYSTEM_HIDDEN_FILES:
                        continue
                    if entry.lower().endswith('.ini') and entry.lower().startswith('desktop'):
                        continue
                    full_path = os.path.join(path, entry)
                    is_dir = os.path.isdir(full_path)
                    try:
                        stat = os.stat(full_path)
                        size = stat.st_size if not is_dir else 0
                        modified = stat.st_mtime
                    except (PermissionError, OSError):
                        # 跳过无权限访问的系统文件
                        continue
                    files.append({
                        'name': entry,
                        'is_dir': is_dir,
                        'size': size,
                        'modified': modified
                    })
                # 排序：目录在前，然后按名称
                files.sort(key=lambda f: (not f['is_dir'], f['name'].lower()))
                return jsonify({'path': path, 'files': files})
            except PermissionError:
                return jsonify({'error': 'permission_denied', 'path': path}), 403
            except Exception as e:
                return jsonify({'error': str(e), 'path': path}), 500

        @self.app.route('/api/pc_file_download', methods=['POST'])
        def download_pc_file():
            self.log_phone_request("下载电脑文件")
            """手机端下载电脑文件（仅限文件，不支持文件夹）"""
            data = request.get_json(force=True)
            file_path = data.get('path', '')
            if not file_path or not os.path.isfile(file_path):
                return jsonify({'error': 'not a file or not found'}), 404
            # 拒绝下载系统隐藏文件
            basename = os.path.basename(file_path).lower()
            if basename in ('desktop.ini', 'thumbs.db', '.ds_store'):
                return jsonify({'error': 'system file, not downloadable'}), 403
            try:
                return send_file(file_path, as_attachment=True, download_name=os.path.basename(file_path))
            except PermissionError:
                return jsonify({'error': 'permission denied, file may be locked by system'}), 403
            except Exception as e:
                return jsonify({'error': str(e)}), 500

        @self.app.route('/api/pc_file_info', methods=['POST'])
        def pc_file_info():
            """获取电脑文件/目录属性（大小、创建/修改时间、类型）"""
            self.log_phone_request("获取电脑文件属性")
            data = request.get_json(force=True)
            path = data.get('path', '')
            if not path or not os.path.exists(path):
                return jsonify({'error': 'not found'}), 404
            try:
                stat = os.stat(path)
                is_dir = os.path.isdir(path)
                size = 0 if is_dir else stat.st_size
                return jsonify({
                    'name': os.path.basename(path) or path,
                    'path': path,
                    'is_dir': is_dir,
                    'size': size,
                    'created': stat.st_ctime,
                    'modified': stat.st_mtime,
                    'ext': os.path.splitext(path)[1].lower().lstrip('.')
                })
            except PermissionError:
                return jsonify({'error': 'permission denied'}), 403
            except Exception as e:
                return jsonify({'error': str(e)}), 500

        @self.app.route('/api/pc_file_delete', methods=['POST'])
        def pc_file_delete():
            """删除电脑文件/目录（目录需递归删除）"""
            self.log_phone_request("删除电脑文件")
            data = request.get_json(force=True)
            path = data.get('path', '')
            if not path or not os.path.exists(path):
                return jsonify({'error': 'not found'}), 404
            # 删除保护：禁止删除驱动器根目录与系统关键目录，防止误删全盘
            norm = os.path.normcase(os.path.normpath(path))
            root = os.path.splitdrive(norm)[0] + os.sep
            if norm.rstrip('\\/') == root.rstrip('\\/') or norm == root.lower():
                return jsonify({'error': 'cannot delete drive root'}), 403
            system_dirs = [os.path.normcase(d) for d in (
                os.environ.get('WINDIR', r'C:\Windows'),
                os.environ.get('PROGRAMFILES', r'C:\Program Files'),
                os.environ.get('PROGRAMFILES(X86)', r'C:\Program Files (x86)'),
                os.environ.get('PROGRAMDATA', r'C:\ProgramData'),
            )]
            if any(norm == d or norm.startswith(d + os.sep) for d in system_dirs if d):
                return jsonify({'error': 'cannot delete system directory'}), 403
            basename = os.path.basename(path).lower()
            if basename in ('desktop.ini', 'thumbs.db', '.ds_store'):
                return jsonify({'error': 'system file, not deletable'}), 403
            try:
                if os.path.isdir(path):
                    import shutil
                    shutil.rmtree(path, ignore_errors=False)
                else:
                    os.remove(path)
                return jsonify({'ok': True})
            except PermissionError:
                return jsonify({'error': 'permission denied'}), 403
            except Exception as e:
                return jsonify({'error': str(e)}), 500

        @self.app.route('/api/pc_file_rename', methods=['POST'])
        def pc_file_rename():
            """重命名电脑文件/目录"""
            self.log_phone_request("重命名电脑文件")
            data = request.get_json(force=True)
            old_path = data.get('path', '')
            new_name = data.get('new_name', '')
            if not old_path or not os.path.exists(old_path) or not new_name:
                return jsonify({'error': 'not found or empty new_name'}), 404
            # 防止移动到其它目录
            if '/' in new_name or '\\' in new_name or ':' in new_name:
                return jsonify({'error': 'invalid name'}), 400
            parent = os.path.dirname(old_path)
            new_path = os.path.join(parent, new_name)
            if os.path.exists(new_path):
                return jsonify({'error': 'target exists'}), 409
            try:
                os.rename(old_path, new_path)
                return jsonify({'ok': True, 'path': new_path})
            except PermissionError:
                return jsonify({'error': 'permission denied'}), 403
            except Exception as e:
                return jsonify({'error': str(e)}), 500

        @self.app.route('/api/pc_file_copy', methods=['POST'])
        def pc_file_copy():
            """复制电脑文件/目录到目标目录"""
            self.log_phone_request("复制电脑文件")
            data = request.get_json(force=True)
            src = data.get('path', '')
            dest_dir = data.get('dest_dir', '')
            if not src or not os.path.exists(src) or not dest_dir or not os.path.isdir(dest_dir):
                return jsonify({'error': 'source or destination invalid'}), 404
            basename = os.path.basename(src).lower()
            if os.path.isfile(src) and basename in ('desktop.ini', 'thumbs.db', '.ds_store'):
                return jsonify({'error': 'system file, not copyable'}), 403
            try:
                import shutil
                target = os.path.join(dest_dir, os.path.basename(src))
                if os.path.exists(target):
                    base, ext = os.path.splitext(os.path.basename(src))
                    i = 1
                    while os.path.exists(target):
                        target = os.path.join(dest_dir, f"{base}_{i}{ext}")
                        i += 1
                if os.path.isdir(src):
                    shutil.copytree(src, target)
                else:
                    shutil.copy2(src, target)
                return jsonify({'ok': True, 'path': target})
            except PermissionError:
                return jsonify({'error': 'permission denied'}), 403
            except Exception as e:
                return jsonify({'error': str(e)}), 500

    # ==================== 通道管理 ====================

    def _set_channel(self, channel):
        """对外入口：套一层，只在「连接↔断开」真正切换时记一条关键日志。"""
        was_connected = self.phone_connected
        old_channel = self.current_channel
        self._apply_channel(channel)
        # 电脑声音走隧道时自动降到单声道 24kHz（1536 → 384 kbps）：
        # 手机流量经 Cloudflare 根本喂不动原始 PCM，不降就是一片卡顿。
        # 局域网/ADB 保持原始立体声 48kHz 不变。
        try:
            from audio_web_player import set_low_bandwidth, set_channel_hint
            set_low_bandwidth(self.current_channel == CHANNEL_CLOUDFLARE)
            set_channel_hint(self.current_channel)
        except Exception:
            pass
        if was_connected != self.phone_connected:
            # 用户 #14：通道显示一律「adb通道」（不再叫 USB 线，因为也可能是无线 adb）
            names = {CHANNEL_ADB: "adb通道", CHANNEL_WIFI: "WiFi直连",
                     CHANNEL_CLOUDFLARE: "Cloudflare隧道"}
            if self.phone_connected:
                self.log(f"手机已连接（{names.get(self.current_channel, self.current_channel)}）")
                # ★ 2026-10-24（用户要求）：一检测到手机连上，立刻试着 adb connect ip:5555，
                #   这样手机页「scrcpy 投屏」按钮才有 adb 可用（否则用户还得手动连一次）。
                #   放后台线程：adb connect 可能要几秒，不能卡住握手。
                try:
                    _pip = (self.cached_phone_ip or "").strip()
                    if _pip and not _pip.startswith("127."):
                        threading.Thread(target=self._adb_autoconnect,
                                         args=(_pip,), daemon=True).start()
                except Exception:
                    pass
            else:
                self.log(f"手机已断开（原通道 {names.get(old_channel, old_channel)}）")

    def _apply_channel(self, channel):
        old = self.current_channel
        # 从未连接变为已连接，直接设置，无需累积确认
        if old == CHANNEL_NONE and channel != CHANNEL_NONE:
            self.current_channel = channel
            self.phone_connected = True
            self.connection_status_changed.emit(True, channel)
            self.upgrade_confirm.clear()
            self.downgrade_fail.clear()
            return
        if CHANNEL_PRIORITY.get(channel, 0) > CHANNEL_PRIORITY.get(old, 0):
            self.upgrade_confirm[channel] = self.upgrade_confirm.get(channel, 0) + 1
            if self.upgrade_confirm[channel] >= self.UPGRADE_CONFIRM_COUNT:
                self.current_channel = channel
                self.phone_connected = True
                self.connection_status_changed.emit(True, channel)
                self.upgrade_confirm.clear()
        elif CHANNEL_PRIORITY.get(channel, 0) < CHANNEL_PRIORITY.get(old, 0):
            self.current_channel = channel
            self.phone_connected = (channel != CHANNEL_NONE)
            self.connection_status_changed.emit(self.phone_connected, channel)
            self.downgrade_fail.clear()
        else:
            self.current_channel = channel
            self.phone_connected = (channel != CHANNEL_NONE)
            self.connection_status_changed.emit(self.phone_connected, channel)

    def _check_adb(self):
        """检测ADB设备并设置端口转发"""
        try:
            result = subprocess.run([_ADB, 'devices'], capture_output=True, text=True, encoding='utf-8', errors='replace', timeout=3,
                                    creationflags=_CREATE_NO_WINDOW)
            lines = result.stdout.strip().split('\n')
            for line in lines[1:]:
                if 'device' in line and 'unauthorized' not in line:
                    device_id = line.split('\t')[0].strip()
                    # 只在设备ID变化时才设置端口转发（避免重复执行 adb tcpip 5555）
                    if self.adb_device_id != device_id:
                        self.adb_device_id = device_id
                        self._setup_adb_forwarding(device_id)
                    return True
        except Exception:
            pass
        self.adb_device_id = None
        return False

    def _setup_adb_forwarding(self, device_id):
        """设置 ADB 端口转发，让手机可以通过 127.0.0.1:58627 访问电脑"""
        try:
            # adb reverse：手机通过 127.0.0.1:58627 访问电脑 Flask 服务
            subprocess.run(
                [_ADB, '-s', device_id, 'reverse', 'tcp:58627', 'tcp:58627'],
                capture_output=True, timeout=2
            )
            # 电脑声音网页服务（4598 网页 / 4599 音频 WS）：ADB 通道下手机 WebView 经 127.0.0.1 访问
            subprocess.run(
                [_ADB, '-s', device_id, 'reverse', 'tcp:4598', 'tcp:4598'],
                capture_output=True, timeout=2
            )
            subprocess.run(
                [_ADB, '-s', device_id, 'reverse', 'tcp:4599', 'tcp:4599'],
                capture_output=True, timeout=2
            )
            # adb forward：电脑通过 127.0.0.1:58628 向手机发消息（如果手机有HTTP服务）
            subprocess.run(
                [_ADB, '-s', device_id, 'forward', 'tcp:58628', 'tcp:58627'],
                capture_output=True, timeout=2
            )
            # ADB 连接成功后，自动开启无线ADB模式（adb tcpip 5555）
            # 让后续投屏和声音可以走WiFi ADB，USB插拔无感切换
            subprocess.run(
                [_ADB, '-s', device_id, 'tcpip', '5555'],
                capture_output=True, timeout=10
            )
        except Exception:
            pass

    def _wait_for_connection(self):
        """启动时等待ADB连接10秒，超时后切换到WiFi等待模式"""
        start_time = time.time()
        elapsed = 0
        while elapsed < self.WAIT_FOR_CONNECTION_TIMEOUT and self.is_running:
            if self._check_adb():
                self.connection_message_changed.emit(f"ADB已连接 ({self.adb_device_id})，等待手机响应...")
                return
            elapsed = int(time.time() - start_time)
            self.connection_message_changed.emit(f"等待ADB连接... ({10 - elapsed}s)")
            time.sleep(1)
        if not self.phone_connected:
            self.connection_message_changed.emit("等待手机WiFi连接...")

    def _probe_channels(self):
        """探测线程：每5秒检测各通道可用性，自动升降级"""
        while self.is_running:
            if self.transfer_in_progress:
                time.sleep(self.PROBE_INTERVAL)
                continue

            # 持续检测ADB设备并设置端口转发（手机启动后可立即连接）
            adb_device_ok = self._check_adb()

            # 通道升级逻辑：已连接时，ADB可用则尝试升级到ADB
            if self.phone_connected and adb_device_ok and self.current_channel == CHANNEL_WIFI:
                self.upgrade_confirm[CHANNEL_ADB] = self.upgrade_confirm.get(CHANNEL_ADB, 0) + 1
                if self.upgrade_confirm[CHANNEL_ADB] >= self.UPGRADE_CONFIRM_COUNT:
                    self._set_channel(CHANNEL_ADB)
                    self.upgrade_confirm.clear()
            elif not adb_device_ok:
                self.upgrade_confirm.clear()

            # WiFi / Cloudflare 通道无需主动探测（通道由手机主动发起连接）

            time.sleep(self.PROBE_INTERVAL)

    def _reconnect(self):
        """手机长时间未向电脑发任何请求 → 判定为断开（手机端软件已关闭 / 掉线）。

        关键修复：不能再以「adb 设备仍在」为由保持连接。手机 App 关掉后，adb 设备
        照样在列表里（尤其无线 adb），旧的 `if channel == CHANNEL_ADB and self._check_adb(): return True`
        会让电脑端一直显示「已连接」。手机是否在线，唯一可靠信号是它有没有在发请求
        （last_phone_seen），所以这里统一按「无请求」判定断开。
        通道会在手机重新发起请求时由 _update_phone_connection 自动重建。
        """
        if not self.phone_connected:
            return False
        idle = int(time.time() - self.last_phone_seen)
        # 用户 #14：通道显示一律「adb通道」
        names = {CHANNEL_ADB: "adb通道", CHANNEL_WIFI: "WiFi直连",
                 CHANNEL_CLOUDFLARE: "Cloudflare隧道"}
        self.log(f"手机已断开（{names.get(self.current_channel, self.current_channel)} · {idle}s 无响应）")
        self._apply_channel(CHANNEL_NONE)
        return False

    # ==================== 启动 ====================

    def start_server(self):
        if self.is_running:
            return
        self.is_running = True
        self.server_thread = threading.Thread(target=self._run_server, daemon=True)
        self.server_thread.start()
        # 启动「电脑声音 → 手机」网页服务（HTTP 4598 / 音频 WS 4599），
        # 取代原先独立的 5435 AudioTrack 方案，手机端免点击自动收听。
        try:
            from audio_web_player import start_audio_web_player
            threading.Thread(target=start_audio_web_player, daemon=True).start()
        except Exception as e:
            self.log(f"[audio] 电脑声音网页服务启动失败: {e}")
        # 启动「移动路线图」服务（HTTP 5678）：手机轨迹落库 + 地图页自绘渲染
        try:
            from livemap.livemap_server import start_livemap_server
            threading.Thread(target=start_livemap_server, daemon=True).start()
        except Exception as e:
            self.log(f"[livemap] 移动路线图服务启动失败: {e}")
        # 「电脑画面推流」开机即启动：手机端投屏页本来也会发 pc_stream_start，
        # 但那要等手机进页面才生效；这里直接开，界面上的开关文案从一开始就是"关闭电脑画面推流"。
        # （采集线程是 daemon，内部自己 import mss/PIL，不会挡住主窗口出现。）
        try:
            self.start_pc_stream()
            self.log("[推流] 开机自动启动电脑画面推流：已开启")
        except Exception as e:
            self.log(f"[推流] 开机自动启动电脑画面推流失败: {e}")
        self._start_monitoring()
        # Cloudflare 隧道无需注册/轮询中继：手机通过公网地址直连本机 Flask
        # 先等待ADB连接（10秒），超时后切换到WiFi等待模式
        threading.Thread(target=self._wait_for_connection, daemon=True).start()
        threading.Thread(target=self._probe_channels, daemon=True).start()
        threading.Thread(target=self._verify_server, daemon=True).start()

    def _run_server(self):
        try:
            self.log(f"Flask 服务器启动中... 监听 0.0.0.0:{self.port}")
            # 生产用 waitress 取代 Flask 自带的开发服务器：dev server 是单请求串行、
            # 且会为每个请求打一堆日志，是界面卡顿的来源之一。waitress 不可用时
            # 必须回退到 app.run，不能直接崩。
            try:
                from waitress import serve as _waitress_serve
            except ImportError:
                self.log("waitress 未安装，回退 Flask 开发服务器（建议 pip install waitress==3.0.0）")
                self.app.run(host='0.0.0.0', port=self.port, debug=False,
                             use_reloader=False, threaded=True)
                return
            # threads：waitress 每个「正在处理的请求」占一个线程（keep-alive 空连接不占）。
            # 给 16 是因为部分接口会阻塞在 adb 上（ADB_COMMAND_TIMEOUT 最长 15s），
            # 原来的 dev server 是 threaded=True 不限线程，这里不能收得太紧。
            _waitress_serve(self.app, host='0.0.0.0', port=self.port,
                            threads=16, channel_timeout=120, ident="PhoneHub")
        except OSError as e:
            self.log(f"Flask 服务器启动失败（端口 {self.port} 可能被占用）: {e}")
            self.connection_message_changed.emit(f"服务器启动失败: 端口 {self.port} 被占用")
        except Exception as e:
            self.log(f"Flask 服务器异常: {e}")

    def _verify_server(self):
        """延迟验证服务器是否正常监听
        注意：不能用 HTTP 请求 /api/status 自检，否则会触发 _update_phone_connection
        把本机自检请求误识别为手机连接，导致 PC 启动后立即显示"已连接"。
        改用 socket 检测端口是否监听。
        """
        import socket
        time.sleep(self.VERIFY_SERVER_DELAY)
        if not self.is_running:
            return
        try:
            with socket.create_connection(("127.0.0.1", self.port), timeout=self.VERIFY_SERVER_TIMEOUT):
                pass
            self.log(f"Flask 服务器自检通过: 127.0.0.1:{self.port} 端口监听正常")
        except Exception as e:
            self.log(f"Flask 服务器自检失败: {e}")
            self.connection_message_changed.emit(f"服务器自检失败，请检查防火墙是否放行端口 {self.port}")

    def _start_monitoring(self):
        self.clipboard_monitor_running = True
        threading.Thread(target=self._clipboard_monitor, daemon=True).start()
        threading.Thread(target=self._status_monitor, daemon=True).start()

    def _clipboard_monitor(self):
        try:
            import pyperclip
            while self.clipboard_monitor_running:
                try:
                    current = pyperclip.paste()
                    if current and current != self.last_pc_clipboard and len(current) < 100000:
                        # 回环抑制：3 秒内收到过远端推送的相同内容视为回环（时间窗口，避免一次性标志被连续推送击穿）
                        now = time.time()
                        if current == getattr(self, '_last_remote_clipboard', '') and \
                                now - getattr(self, '_last_remote_clipboard_time', 0) < 3.0:
                            self.last_pc_clipboard = current
                        else:
                            self.last_pc_clipboard = current
                            self.send_clipboard(current)
                except Exception:
                    pass
                time.sleep(self.CLIPBOARD_MONITOR_INTERVAL)
        except ImportError:
            pass

    def _status_monitor(self):
        # 连接看护 + 周期性把电脑状态推给手机。
        # 关键修复：send_phone_status() 之前全项目没有任何调用点，
        # 所以手机端「电脑状态」四宫格永远是 "--"。这里挂上 2 秒一次的推送。
        last_status_push = 0.0
        while self.is_running:
            if self.phone_connected and time.time() - self.last_phone_seen > self.STATUS_MONITOR_IDLE_THRESHOLD:
                self._reconnect()

            now = time.time()
            if self.phone_connected and now - last_status_push >= self.STATUS_PUSH_INTERVAL:
                try:
                    try:
                        self._cached_cpu = psutil.cpu_percent(interval=None)
                    except Exception:
                        pass
                    self.send_phone_status()
                except Exception as e:
                    logger.debug("推送电脑状态失败: %s", e)
                last_status_push = now

            time.sleep(1)

    # def _report_to_paw(self):  # 【禁止删除】PAW IP 上报
    #     def report():
    #         while self.is_running:
    #             try:
    #                 requests.post(
    #                     f"{self.paw_url}/api/update_ip",
    #                     json={"ip": self.local_ip, "port": self.port},
    #                     headers={"Authorization": f"Bearer {self.secret_token}"},
    #                     timeout=5
    #                 )
    #                 self.paw_connected = True
    #             except Exception:
    #                 self.paw_connected = False
    #             time.sleep(60)
    #     threading.Thread(target=report, daemon=True).start()
    # ==================== 文件接收 ====================

    def _start_file_receive(self, file_id, file_name, file_size):
        self.transfer_in_progress = True
        self.file_transfer_active = True
        self.current_file_id = file_id
        self.file_transfer_cancel = False
        # 防路径遍历：文件名归一化为纯文件名，禁止目录穿越写出接收目录
        safe_name = os.path.basename(file_name.replace('\\', '/'))
        if not safe_name or safe_name in ('.', '..'):
            self.log(f"[file] 非法文件名，拒绝接收: {file_name!r}")
            self.file_transfer_active = False
            self.transfer_in_progress = False
            self.current_file_id = None
            return
        self.current_receive_file = os.path.join(self.receive_dir, safe_name)
        self.current_receive_size = file_size
        self.current_receive_written = 0
        self.current_receive_parts = {}
        if os.path.exists(self.current_receive_file + '.progress'):
            try:
                with open(self.current_receive_file + '.progress', 'r') as f:
                    self.current_receive_written = int(f.read().strip())
            except Exception:
                self.current_receive_written = 0

    def _write_file_chunk(self, file_id, part_num, data):
        # 放宽条件：即使 file_transfer_active 为 False，只要 file_id 匹配也尝试写入
        if file_id != self.current_file_id:
            print(f"[file] chunk 丢弃: file_id 不匹配 (recv={file_id}, current={self.current_file_id})")
            return
        if self.file_transfer_cancel:
            print(f"[file] chunk 丢弃: file_transfer_cancel=True")
            return
        # 使用seek定位写入，支持乱序到达
        try:
            with open(self.current_receive_file, 'r+b' if os.path.exists(self.current_receive_file) else 'wb') as f:
                f.seek(part_num * self.CHUNK_SIZE)
                f.write(data)
        except Exception as e:
            print(f"[file] 写入 chunk 失败: {e}")
            return
        now = time.time()
        # 进度按实际数据量累计（乱序分块时用块序号×块大小取 max，并对最后一块钳制到文件大小，避免进度显示 >100%）
        written_now = (part_num + 1) * self.CHUNK_SIZE
        if self.current_receive_size > 0:
            written_now = min(written_now, self.current_receive_size)
        self.current_receive_written = max(self.current_receive_written, written_now)
        self.last_transfer_progress_time = now
        # 进度文件节流写入（最多每2秒一次），减少大文件传输时的磁盘I/O
        if now - getattr(self, '_last_progress_write_time', 0) >= 2:
            self._last_progress_write_time = now
            try:
                with open(self.current_receive_file + '.progress', 'w') as f:
                    f.write(str(self.current_receive_written))
            except Exception:
                pass
        self.file_transfer_progress.emit(file_id, self.current_receive_written, self.current_receive_size, now)

    def _complete_file_receive(self, file_id):
        try:
            if os.path.exists(self.current_receive_file + '.progress'):
                os.remove(self.current_receive_file + '.progress')
        except Exception:
            pass
        # save.md 规则：两端对比文件大小（字节），一致=成功
        actual_size = 0
        try:
            actual_size = os.path.getsize(self.current_receive_file)
        except Exception:
            pass
        expected_size = getattr(self, 'current_receive_size', 0)
        size_match = (expected_size == 0) or (actual_size == expected_size)
        self.file_transfer_active = False
        self.current_file_id = None
        self.transfer_in_progress = False
        if size_match:
            self.file_transfer_complete.emit(file_id, self.current_receive_file)
            self._send_ack(file_id)
        else:
            # 大小不一致，校验失败：删除残文件，不发 ack（发送方会超时重发）
            try:
                os.remove(self.current_receive_file)
            except Exception:
                pass
            print(f"文件校验失败: 期望 {expected_size} 字节, 实际 {actual_size} 字节, file_id={file_id}")

    # def _start_paw_file_receive(self, file_id, file_name, file_size):  # 【禁止删除】PAW 文件接收
    #     self._start_file_receive(file_id, file_name, file_size)
    #     threading.Thread(target=self._download_paw_chunks, args=(file_id, file_size), daemon=True).start()
    #
    # def _download_paw_chunks(self, file_id, file_size):  # 【禁止删除】PAW 分块下载
    #     part_num = self.current_receive_written // CHUNK_SIZE
    #     total_parts = (file_size + CHUNK_SIZE - 1) // CHUNK_SIZE
    #     while not self.file_transfer_cancel and part_num < total_parts and self.is_running:
    #         try:
    #             resp = requests.get(
    #                 f"{self.paw_url}/api/download_chunk/{file_id}/{part_num}",
    #                 headers={"Authorization": f"Bearer {self.secret_token}"},
    #                 timeout=10
    #             )
    #             if resp.status_code == 200:
    #                 self._write_file_chunk(file_id, part_num, resp.content)
    #                 part_num += 1
    #             else:
    #                 time.sleep(0.5)
    #         except Exception:
    #             time.sleep(1)

    def _read_file_chunk(self, file_id, part_num):
        if not self.outgoing_file_path or self.outgoing_file_id != file_id:
            return None
        try:
            with open(self.outgoing_file_path, 'rb') as f:
                f.seek(part_num * self.CHUNK_SIZE)
                return f.read(self.CHUNK_SIZE)
        except Exception:
            return None

    def _send_ack(self, file_id):
        msg = {"token": self.secret_token, "activate": "send", "source": "pc",
               "data": {"action": "file_complete", "file_id": file_id}}
        self._send_to_phone(msg)

    def request_phone_file(self, path):
        """请求把手机上的指定文件传到电脑（「文件管理」页的下载用）。

        与直接 `send_action('send_file_request')` 的区别：会置 `_auto_accept_receive`，
        使本次接收自动回 file_accept（重名时自动加序号），用户不必再切到「文件传输」页
        手动点一次接受 —— 否则手机端会一直等确认，120 秒后自行放弃，看起来就是「下载无效」。
        """
        self._auto_accept_receive = True
        self._auto_accept_receive_at = time.time()   # 打点，_AUTO_ACCEPT_TTL 后自动作废
        self.send_action("send_file_request", {"path": path})
        self.log(f"[手机→电脑] 请求下载手机文件: {path}")

    def send_file_accept(self, file_id, resolved_name=""):
        """PC端确认接收文件（手机发送前等待此确认）

        2026-10-20 改：接收的真正启动放在这里，而不是 head 一进来就置 current_file_id。
        这样「没点接受」时手机即便开始传块，/api/upload_file 也会因 file_id 不匹配而丢弃。
        """
        pending = self._pending_incoming.get(file_id)
        if pending and self.current_file_id != file_id:
            _name, _size = pending
            self._start_file_receive(file_id, _name, _size)
            self.file_receive_started.emit(_name, _size, file_id)
            self._pending_incoming.pop(file_id, None)
        msg = {"token": self.secret_token, "activate": "send", "source": "pc",
               "data": {"action": "file_accept", "file_id": file_id, "resolved_name": resolved_name}}
        self._send_to_phone(msg)
        self.log(f"[PC→手机] 发送 file_accept: file_id={file_id}, resolved_name={resolved_name}")

    def send_file_reject(self, file_id, reason=""):
        """PC端拒绝接收文件（重名跳过等）"""
        msg = {"token": self.secret_token, "activate": "send", "source": "pc",
               "data": {"action": "file_reject", "file_id": file_id, "reason": reason}}
        self._send_to_phone(msg)
        self.log(f"[PC→手机] 发送 file_reject: file_id={file_id}, reason={reason}")

    def send_transfer_control(self, ctrl, file_id=""):
        """向对端发送传输控制消息（pause/resume/cancel）"""
        msg = {"token": self.secret_token, "activate": "send", "source": "pc",
               "data": {"action": "transfer_control", "ctrl": ctrl, "file_id": file_id}}
        self._send_to_phone(msg)
        self.log(f"[PC→手机] 发送传输控制: ctrl={ctrl}, file_id={file_id}")

    # ==================== 发送消息 ====================

    def _adb_autoconnect(self, ip):
        """后台把 adb 连到手机（2026-10-24）。连上了 adb_available() 才会变 True。"""
        try:
            from toolpaths import ADB as _adb
            import subprocess as _sp
            out = _sp.run([_adb, "devices"], capture_output=True, text=True, timeout=5).stdout
            if ":%d" % 5555 in (out or ""):
                return                      # 已经连着，别重复
            r = _sp.run([_adb, "connect", "%s:5555" % ip],
                        capture_output=True, text=True, timeout=10)
            self.log("[adb] 自动连接 %s:5555 → %s" % (ip, (r.stdout or "").strip() or "无输出"))
            # 连上后立刻刷新缓存，让下一次 pc_status 的 adb_ok 就变 True
            self._adb_ok_ts = 0.0
        except Exception as e:
            self.log("[adb] 自动连接失败: %s" % e)

    def adb_available(self):
        """本机 adb 上有没有在线设备（5 秒缓存，pc_status 每秒都会调）。

        2026-10-24：手机页「scrcpy 投屏」按钮靠它置灰 —— scrcpy 必须先有 adb。
        """
        import time as _t
        now = _t.monotonic()
        if now - getattr(self, "_adb_ok_ts", 0.0) < 5.0:
            return getattr(self, "_adb_ok", False)
        ok = False
        try:
            from toolpaths import ADB as _adb
            import subprocess as _sp
            out = _sp.run([_adb, "devices"], capture_output=True, text=True, timeout=5).stdout
            for line in (out or "").splitlines()[1:]:
                line = line.strip()
                if line.endswith("\tdevice") or line.endswith(" device"):
                    ok = True
                    break
        except Exception:
            ok = False
        self._adb_ok = ok
        self._adb_ok_ts = now
        return ok

    def _send_to_phone(self, msg):
        """统一发送方法：根据当前通道选择发送方式"""
        action = msg.get('data', {}).get('action', '未知')
        self.log_pc_send(action)

        # 所有通道（WiFi/ADB/Cloudflare）均为手机轮询 /api/poll 主动拉取，统一走内存队列
        with self.queue_lock:
            self.msg_queue.append(msg)
        return True

    def send_clipboard(self, text):
        if not text:
            return
        self.last_pc_clipboard = text
        ts = int(time.time() * 1000)
        msg = {"token": self.secret_token, "activate": "send", "source": "pc",
               "data": {"action": "clipboard", "txt": text, "timestamp": ts}}
        self._send_to_phone(msg)
        self.clipboard_sent.emit()

    def send_text(self, text, filename=None):
        if not filename:
            filename = f"text_{int(time.time())}.txt"
        msg = {"token": self.secret_token, "activate": "send", "source": "pc",
               "data": {"action": "txt", "txt": text, "filename": filename}}
        self._send_to_phone(msg)

    def send_command(self, cmd, extra=None):
        data = {"action": "cmd", "cmd": cmd}
        if extra:
            data.update(extra)
        msg = {"token": self.secret_token, "activate": "send", "source": "pc", "data": data}
        self._send_to_phone(msg)

    def send_action(self, action, extra=None):
        """发送独立action消息到手机（非cmd类型）"""
        data = {"action": action}
        if extra:
            data.update(extra)
        msg = {"token": self.secret_token, "activate": "send", "source": "pc", "data": data}
        self._send_to_phone(msg)

    def send_phone_status(self):
        """发送电脑状态到手机"""
        # 使用缓存的 CPU 值，避免 psutil.cpu_percent() 在短时间内重复调用返回不准确值
        cpu = self._cached_cpu
        mem = psutil.virtual_memory()
        try:
            disk = psutil.disk_usage(os.path.expanduser('~'))
        except Exception:
            disk = psutil.disk_usage('C:\\')
        net = psutil.net_io_counters()
        msg = {"token": self.secret_token, "activate": "send", "source": "pc",
               "data": {"action": "pc_status", "cpu": cpu, "memory": mem.percent,
                        "disk": disk.percent, "net_sent": net.bytes_sent,
                        "net_recv": net.bytes_recv,
                        # 2026-10-24：手机页「scrcpy 投屏」按钮靠它决定能不能点
                        "adb_ok": self.adb_available()}}
        self._send_to_phone(msg)

    def _flush_pc_file_queue(self):
        """PC→手机 传输结束后，把排队中的「手机点名要的文件」接着发出去。

        没有这个队列的话，远程文件管理里多选几个文件点「下载」只有第一个能成功 ——
        send_file 同时只允许一个传输，后面的请求会被"忙"挡掉。
        """
        while self._pc_file_queue and not self.file_transfer_active:
            path, open_after, auto_accept = self._pc_file_queue.pop(0)
            if not os.path.exists(path):
                self.log(f"[PC→手机] 排队中的文件已不存在，跳过: {path}")
                continue
            if self.send_file(path, auto_accept=auto_accept, open_after=open_after):
                self.log(f"[PC→手机] 从队列继续发送: {os.path.basename(path)}"
                         f"（剩余 {len(self._pc_file_queue)}）")
            else:
                self.log(f"[PC→手机] 队列发送失败（通道不可用），剩余 "
                         f"{len(self._pc_file_queue)} 个未发: {path}")
                break

    def send_file(self, file_path, auto_accept=False, open_after=False):
        # auto_accept：让手机端收到文件头后**直接开始接收**（不再弹「开始下载」确认）。
        #   ⚠️ 2026-10-20 用户要求：这里**默认 False**，不要替对方做决定 ——
        #      手机端有自己的「自动接收」开关，由它自己决定要不要点「开始下载」。
        #      只有「远程文件管理」里手机**点名要**的文件才传 True
        #      （那是用户主动点的下载，再让他切页点一次确认毫无意义）。
        #      右键「发送到手机」走默认（和文件传输页完全同一套规则）。
        # open_after：收完后手机端自动用系统默认应用打开（「下载并打开」）。
        # 自动重置卡死状态：如果 file_transfer_active 为 True 但没有实际传输，重置
        if self.file_transfer_active:
            if not self.outgoing_file_id and not self.current_file_id:
                print("[file] file_transfer_active 卡死但无实际传输，自动重置")
                self.file_transfer_active = False
                self.transfer_in_progress = False
            elif time.time() - self.last_transfer_progress_time > 15:
                print("[file] file_transfer_active 卡死且长时间无进度，自动重置")
                self.file_transfer_active = False
                self.transfer_in_progress = False
                self.outgoing_file_id = None
                self.outgoing_file_path = None
                self.current_file_id = None
            else:
                return False
        if not os.path.exists(file_path):
            return False
        # 先检查通道条件，不满足则直接返回，不设置传输状态
        if self.current_channel in (CHANNEL_WIFI, CHANNEL_CLOUDFLARE):
            # WiFi / Cloudflare 通道：手机通过 /api/download_file 轮询拉取
            pass
        elif self.current_channel == CHANNEL_ADB and self.adb_device_id:
            pass
        else:
            return False

        file_name = os.path.basename(file_path)
        file_size = os.path.getsize(file_path)
        file_id = str(uuid.uuid4())
        self.outgoing_file_path = file_path
        self.outgoing_file_id = file_id
        self.outgoing_file_size = file_size
        # 记进「近期发送记录」，供迟到的 /api/download_file 请求兜底（见 _recent_outgoing）
        try:
            self._recent_outgoing[file_id] = (file_path, file_size)
            while len(self._recent_outgoing) > 16:
                self._recent_outgoing.pop(next(iter(self._recent_outgoing)))
        except Exception:
            pass
        self.transfer_in_progress = True
        self.file_transfer_active = True
        self.file_transfer_cancel = False
        self._transfer_paused = False
        self._download_cancel = False          # 新一次发送：复位下载取消位
        # 立即发射初始进度（0%），让PC端UI立即显示进度条进入"发送中"状态
        try:
            self.file_transfer_progress.emit(file_id, 0, file_size, time.time())
        except Exception:
            pass
        # 左下角提示窗要文件名（progress 只有 file_id/大小），所以单独发一个"开始发"事件。
        # ⚠️ 只给**用户主动发起**的发送弹（右键「发送到手机」/ 文件传输页选文件）；
        #    手机点名要的下载不弹 —— 那是手机那边的操作，电脑这头没必要再冒一个窗。
        if not auto_accept:
            try:
                self.file_send_started.emit(file_id, file_name, file_size)
            except Exception:
                pass

        head_msg = {
            "token": self.secret_token, "activate": "send", "source": "pc",
            "data": {
                "action": "send_file_head",
                "file_name": file_name,
                "file_size": file_size,
                "file_id": file_id,
                # 手机端据此决定"直接接收"还是"弹确认"，以及收完是否自动打开
                "auto_accept": bool(auto_accept),
                "open_after": bool(open_after),
            }
        }

        if self.current_channel in (CHANNEL_WIFI, CHANNEL_CLOUDFLARE):
            threading.Thread(target=self._send_file_wifi, args=(file_id, file_path, file_size, head_msg), daemon=True).start()
            # 看门狗：30秒后如果传输仍未完成，强制重置状态
            threading.Thread(target=self._file_transfer_watchdog, args=(file_id,), daemon=True).start()
            return True
        elif self.current_channel == CHANNEL_ADB and self.adb_device_id:
            threading.Thread(target=self._send_file_adb, args=(file_id, file_path, file_size, head_msg), daemon=True).start()
            threading.Thread(target=self._file_transfer_watchdog, args=(file_id,), daemon=True).start()
            return True
        return False

    def _file_transfer_watchdog(self, file_id):
        """看门狗：若传输长时间无进度则强制重置状态（防止卡死）；暂停期间不计入超时"""
        no_progress_seconds = 0
        while self.outgoing_file_id == file_id and self.file_transfer_active:
            time.sleep(self.WATCHDOG_INTERVAL)
            if getattr(self, '_transfer_paused', False):
                no_progress_seconds = 0
                continue
            # last_transfer_progress_time == 0 表示手机尚未开始下载（用户还未点"开始下载"），
            # 等待用户确认期间不计入超时，否则用户稍后点击会因状态被清空而 404
            if self.last_transfer_progress_time > 0 and time.time() - self.last_transfer_progress_time > 5:
                no_progress_seconds += self.WATCHDOG_INTERVAL
            else:
                no_progress_seconds = 0
            if no_progress_seconds >= 60:
                print(f"[watchdog] 传输超过60秒无进度，强制重置: {file_id}")
                self.outgoing_file_path = None
                self.outgoing_file_id = None
                self.transfer_in_progress = False
                self.file_transfer_active = False
                break

    def _send_file_wifi(self, file_id, file_path, file_size, head_msg):
        """WiFi模式：发送文件头到msg_queue，手机主动通过/api/download_file下载"""
        try:
            # 设置出站文件信息（供 /api/download_file 路由读取）
            self.outgoing_file_path = file_path
            self.outgoing_file_id = file_id
            self.outgoing_file_size = file_size
            self.log(f"[PC→手机] 发送文件头到消息队列: file_id={file_id}, name={os.path.basename(file_path)}, size={file_size}")
            # 发送文件头到消息队列，手机轮询 /api/poll 获取后主动下载
            self._send_to_phone(head_msg)
            self.log(f"[PC→手机] 文件头已加入队列，等待手机下载...")
            # 手机下载完成后会发 file_complete，届时由 /api/cmd handler 清理状态
        except Exception as e:
            self.log(f"[PC→手机] 发送文件头失败: {e}")
            self.outgoing_file_path = None
            self.outgoing_file_id = None
            self.transfer_in_progress = False
            self.file_transfer_active = False

    # def _send_file_paw(self, file_id, file_path, file_size, head_msg):  # 【禁止删除】PAW 文件发送
    #     try:
    #         # 发送文件头
    #         requests.post(
    #             f"{self.paw_url}/api/send",
    #             json=head_msg,
    #             headers={"Authorization": f"Bearer {self.secret_token}"},
    #             timeout=10
    #         )
    #         # 上传分块（使用upload_chunk二进制接口）
    #         with open(file_path, 'rb') as f:
    #             part_num = 0
    #             while not self.file_transfer_cancel:
    #                 chunk = f.read(CHUNK_SIZE)
    #                 if not chunk:
    #                     break
    #                 resp = requests.post(
    #                     f"{self.paw_url}/api/upload_chunk",
    #                     data=chunk,
    #                     params={"file_id": file_id, "part_num": part_num},
    #                     headers={"Authorization": f"Bearer {self.secret_token}", "Content-Type": "application/octet-stream"},
    #                     timeout=15
    #                 )
    #                 sent = min((part_num + 1) * self.CHUNK_SIZE, file_size)
    #                 self.file_transfer_progress.emit(file_id, sent, file_size, time.time())
    #                 part_num += 1
    #         # 发送完成通知
    #         complete_msg = {"token": self.secret_token, "activate": "send", "data": {"action": "file_complete", "file_id": file_id, "total_parts": part_num}}
    #         requests.post(
    #             f"{self.paw_url}/api/send",
    #             json=complete_msg,
    #             headers={"Authorization": f"Bearer {self.secret_token}"},
    #             timeout=10
    #         )
    #     except Exception as e:
    #         print(f"PAW file send error: {e}")
    #     finally:
    #         self.transfer_in_progress = False

    def _send_file_adb(self, file_id, file_path, file_size, head_msg):
        """ADB模式：通过ADB端口转发走与WiFi相同的HTTP分块下载流程（手机连接 127.0.0.1:58627）"""
        try:
            # 设置出站文件信息（供 /api/download_chunk 路由读取）
            self.outgoing_file_path = file_path
            self.outgoing_file_id = file_id
            self.outgoing_file_size = file_size
            # 发送文件头到消息队列，手机轮询 /api/msg 获取后主动通过 ADB 端口转发下载分块
            self._send_to_phone(head_msg)
            # 手机下载完成后会发 file_complete，届时由 /api/cmd handler 清理状态
        except Exception as e:
            print(f"ADB file send error: {e}")
            self.outgoing_file_path = None
            self.outgoing_file_id = None
            self.transfer_in_progress = False
            self.file_transfer_active = False

    def cancel_transfer(self):
        """取消文件传输，并通知对端"""
        self.file_transfer_cancel = True
        self._download_cancel = True       # 同时停掉 PC→手机方向的下载流
        self._transfer_paused = False
        # 通知对端取消
        cancel_file_id = self.current_file_id or (self.outgoing_file_id or "")
        try:
            self.send_transfer_control("cancel", cancel_file_id)
        except Exception:
            pass
        if self.current_file_id:
            # 清理临时文件和.progress
            try:
                if hasattr(self, 'current_receive_file') and os.path.exists(self.current_receive_file + '.progress'):
                    os.remove(self.current_receive_file + '.progress')
                if hasattr(self, 'current_receive_file') and os.path.exists(self.current_receive_file):
                    os.remove(self.current_receive_file)
            except Exception:
                pass
        self.transfer_in_progress = False
        self.file_transfer_active = False
        self.current_file_id = None

    # ==================== ADB操作 ====================

    def adb_tcpip(self):
        """USB连接后自动开启无线ADB"""
        if self.adb_device_id:
            try:
                subprocess.run(
                    [_ADB, '-s', self.adb_device_id, 'tcpip', '5555'],
                    capture_output=True, timeout=10
                )
            except Exception:
                pass

    def adb_command(self, *args, callback=None, timeout=_ADB_DEFAULT_TIMEOUT):
        """执行ADB命令（异步，通过callback返回结果）

        `timeout`：秒。默认 `_ADB_DEFAULT_TIMEOUT`（15）；
        **显式传 0 表示不限时** —— 只给 pull 这类天然耗时长的操作用
        （不要用 None 表达"不限时"，会和"没传参数"混淆）。
        """
        if not self.adb_device_id:
            if callback:
                callback(None)
            return None
        def build_cmd():
            # adb shell 会把剩余参数拼成 shell 命令串，必须对每个参数做 shell 转义，
            # 否则文件名中的空格/`;`/`$()` 会造成远端命令注入
            if args and args[0] == 'shell' and len(args) > 1:
                return [_ADB, '-s', self.adb_device_id, 'shell'] + [shlex.quote(str(a)) for a in args[1:]]
            return [_ADB, '-s', self.adb_device_id] + list(args)
        def run_cmd():
            try:
                cmd = build_cmd()
                result = subprocess.run(cmd, capture_output=True, text=True,
                                        encoding='utf-8', errors='replace',
                                        timeout=(timeout or None))
                if callback:
                    callback(result.stdout)
            except Exception:
                if callback:
                    callback(None)
        if callback:
            threading.Thread(target=run_cmd, daemon=True).start()
            return None
        try:
            cmd = build_cmd()
            result = subprocess.run(cmd, capture_output=True, text=True,
                                    encoding='utf-8', errors='replace',
                                    timeout=(timeout or None))
            return result.stdout
        except Exception:
            return None

    def adb_push(self, local_path, remote_path):
        """ADB push 文件（**不限时**，2026-10-07 修）。

        ⚠️ 和 `adb_pull` 同两个毛病：默认 15s 超时（大文件必失败），
    以及 `subprocess.run` 同步阻塞（调用方放UI 线程会卡死整个界面）。
        这里放开超时；**调用方必须在后台线程调**（见 file_manager._upload）。
        """
        return self.adb_command('push', local_path, remote_path, timeout=0)

    def adb_pull(self, remote_path, local_path):
        """ADB pull 文件（**不限时**，2026-10-07 修）。

        ⚠️ 原来走 `adb_command` 的默认 `subprocess.run(timeout=15)`，
        **下载超过 15 秒的文件必然被判超时失败** —— 而列表里几十上百 MB 的
        音视频是常态。这里显式传 `timeout=0`（不限时）；其他 adb 命令
        仍保持 15s 上限（那些本来就该秒回）。

        ⚠️ 调用方**必须在后台线程调它**（`subprocess.run` 是同步阻塞的，
        放 UI 线程会卡死整个界面）—— 见 file_manager._adb_pull_worker。
        """
        return self.adb_command('pull', remote_path, local_path, timeout=0)

    def adb_install(self, apk_path):
        """ADB静默安装APK"""
        return self.adb_command('install', '-r', '-t', apk_path)

    def adb_uninstall(self, package):
        """ADB卸载应用"""
        return self.adb_command('uninstall', package)

    def adb_clear_data(self, package):
        """ADB清除应用数据"""
        return self.adb_command('shell', 'pm', 'clear', package)

    def adb_list_apps(self):
        """列出所有已安装应用"""
        output = self.adb_command('shell', 'pm', 'list', 'packages', '-3')
        if output:
            return [line.replace('package:', '').strip() for line in output.split('\n') if line.startswith('package:')]
        return []

    def adb_list_files(self, path='/sdcard/'):
        """列出手机目录"""
        output = self.adb_command('shell', 'ls', '-la', path)
        return output or ""

    def adb_screenshot(self, local_path):
        """ADB截图"""
        self.adb_command('shell', 'screencap', '-p', '/sdcard/screenshot.png')
        self.adb_pull('/sdcard/screenshot.png', local_path)

    def check_adb(self):
        """检查ADB连接"""
        return self._check_adb()

    def _run_as_admin(self, program):
        """以管理员权限启动程序（Windows）"""
        try:
            # 参数列表形式，避免 shell 解释导致命令注入；仅允许启动常规可执行程序
            uname = os.path.basename(program.strip().strip('"'))
            target = uname if uname and not program.strip().startswith('-') else program
            subprocess.Popen(['runas', '/user:administrator', target], shell=False)
            result = "started"
        except Exception as e:
            result = f"error: {e}"
        msg = {"token": self.secret_token, "activate": "send", "source": "pc",
               "data": {"action": "run_as_admin_result", "program": program, "result": result}}
        self._send_to_phone(msg)

    def _handle_remote_command(self, msg_data):
        """处理手机遥控指令（媒体键/音量/键盘/锁屏/截图，所有通道均可用）"""
        cmd = msg_data.get('cmd', '')
        try:
            if cmd == 'media_play_pause':
                self._send_media_key(0xB3)  # VK_MEDIA_PLAY_PAUSE
                self._delay_check_media_info()
            elif cmd == 'media_prev':
                self._send_media_key(0xB1)  # VK_MEDIA_PREV_TRACK
                self._delay_check_media_info()
            elif cmd == 'media_next':
                self._send_media_key(0xB0)  # VK_MEDIA_NEXT_TRACK
                self._delay_check_media_info()
            elif cmd == 'vol_up':
                self._send_media_key(0xAF)  # VK_VOLUME_UP
            elif cmd == 'vol_down':
                self._send_media_key(0xAE)  # VK_VOLUME_DOWN
            elif cmd == 'vol_mute':
                self._send_media_key(0xB2)  # VK_VOLUME_MUTE
            elif cmd == 'get_volume':
                volume = 7  # PC 音量无法跨端直接查询，默认居中；手机当前值会通过 status 上报同步回来
                msg = {"token": self.secret_token, "activate": "send", "source": "pc",
                       "data": {"action": "phone_volume_sync", "volume": volume}}
                self._send_to_phone(msg)
            elif cmd == 'lock':
                subprocess.Popen(['rundll32.exe', 'user32.dll,LockWorkStation'], shell=False)
            elif cmd == 'get_media_info':
                self._send_media_info()
            elif cmd == 'screenshot':
                self._take_screenshot_and_send()
            elif cmd.startswith('key_'):
                key_name = cmd[4:]
                self._send_keys(key_name)
            # ===== 手机端投屏/摄像头页面发起的请求（手机→电脑，单向）=====
            # 手机→电脑的投屏/内录已改走参考工程协议（手机直接 POST 本机 5423 的
            # /upload、/audio_start、/audio、/stop），不再经本服务的这些命令。
            elif cmd == 'mirror_start':
                self.log("[mirror] 手机端通知开始投屏（画面/声音走 5423，本服务无需处理）")
            elif cmd == 'mirror_stop':
                self.log("[mirror] 手机端通知停止投屏（画面/声音走 5423，本服务无需处理）")
            elif cmd == 'audio_start':
                # 同时启动电脑音频推流到手机
                self.start_pc_audio()
            elif cmd == 'audio_stop':
                self.stop_pc_audio()
            elif cmd == 'pc_stream_start':
                # 手机端请求电脑推流画面
                self.start_pc_stream()
            elif cmd == 'pc_stream_stop':
                self.stop_pc_stream()
            elif cmd == 'camera_switch':
                # 手机端切换了摄像头，PC端无需额外操作（帧数据会自动更新）
                pass
        except Exception as e:
            print(f"Remote command failed: {cmd} {e}")

    def _send_media_key(self, vk_code):
        """使用 SendInput 发送媒体虚拟键码（64位兼容结构体定义）"""
        try:
            import ctypes
            import time
            PUL = ctypes.POINTER(ctypes.c_ulong)
            class MouseInput(ctypes.Structure):
                _fields_ = [("dx", ctypes.c_long), ("dy", ctypes.c_long),
                            ("mouseData", ctypes.c_ulong), ("dwFlags", ctypes.c_ulong),
                            ("time", ctypes.c_ulong), ("dwExtraInfo", PUL)]
            class KeyBdInput(ctypes.Structure):
                _fields_ = [("wVk", ctypes.c_ushort), ("wScan", ctypes.c_ushort),
                            ("dwFlags", ctypes.c_ulong), ("time", ctypes.c_ulong),
                            ("dwExtraInfo", PUL)]
            class HardwareInput(ctypes.Structure):
                _fields_ = [("uMsg", ctypes.c_ulong), ("wParamL", ctypes.c_short),
                            ("wParamH", ctypes.c_ushort)]
            class InputI(ctypes.Union):
                _fields_ = [("mi", MouseInput), ("ki", KeyBdInput), ("hi", HardwareInput)]
            class Input(ctypes.Structure):
                _fields_ = [("type", ctypes.c_ulong), ("ii", InputI)]
            # 按下
            inp = Input(type=1)
            inp.ii.ki.wVk = vk_code
            inp.ii.ki.dwFlags = 0
            ret1 = ctypes.windll.user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(inp))
            if ret1 == 0:
                print(f"[media_key] SendInput down failed, vk=0x{vk_code:X}, err={ctypes.windll.kernel32.GetLastError()}")
            time.sleep(self.MEDIA_KEY_DELAY)
            # 释放
            inp2 = Input(type=1)
            inp2.ii.ki.wVk = vk_code
            inp2.ii.ki.dwFlags = 2  # KEYEVENTF_KEYUP
            ret2 = ctypes.windll.user32.SendInput(1, ctypes.byref(inp2), ctypes.sizeof(inp2))
            if ret2 == 0:
                print(f"[media_key] SendInput up failed, vk=0x{vk_code:X}, err={ctypes.windll.kernel32.GetLastError()}")
        except Exception as e:
            print(f"[media_key] Exception: {e}")

    def _handle_text_input(self, body):
        """把手机端发来的一整段文本粘贴到电脑当前焦点窗口。

        实现：写系统剪贴板 → 发 Ctrl+V。之所以不逐字符 SendInput，是因为 SendInput 只能发
        虚拟键码，表达不了中文/emoji；走剪贴板天然支持任意 Unicode，一次请求就能落一整段。

        两个必须做的收尾（否则会出问题）：
        1. **不能让剪贴板监视器把这段文本回传给手机** —— 它是为了粘贴临时写进去的，
           不是用户新复制的；不拦就会绕回手机，手机上多出一条自己刚发的剪贴板记录。
           做法：写入前登记成「来自手机的远端内容」，监视器据此跳过。
        2. **粘完立刻把剪贴板还原** —— 否则用户之后在电脑上 Ctrl+V 会粘出手机发来的文字，
           而且这段文字会一直躺在电脑剪贴板里。
        """
        try:
            text = body.get('text') or ''
            if not text:
                return

            # 先记下当前剪贴板，粘完还回去
            prev = ''
            try:
                import pyperclip
                prev = pyperclip.paste() or ''
            except Exception:
                pass

            # 登记为"来自手机的临时写入"：剪贴板监视器看到它不会回传手机（避免绕回）
            self._last_remote_clipboard = text
            self._last_remote_clipboard_time = time.time()

            try:
                import pyperclip
                pyperclip.copy(text)
            except Exception:
                self._set_clipboard_win(text)
            time.sleep(0.05)   # 等剪贴板落地，避免粘贴到上一次的内容
            self._send_keys('ctrl+v')
            preview = text if len(text) <= 30 else text[:30] + '…'
            self.log(f'[键盘] 已粘贴文本到电脑（{len(text)} 字）：{preview}')

            # 粘贴已经发生，立刻撤掉这次写入（还原成粘贴前的内容；原本为空则清空）
            time.sleep(0.2)    # 给目标窗口取走剪贴板内容的时间
            try:
                import pyperclip
                pyperclip.copy(prev)
            except Exception:
                try:
                    self._set_clipboard_win(prev)
                except Exception:
                    pass
            # 同步内部状态：还原动作本身也不该被当成一次新的本地剪贴板变化
            self.last_pc_clipboard = prev
            self._last_remote_clipboard = prev
            self._last_remote_clipboard_time = time.time()
        except Exception as e:
            print(f"[text_input] Exception: {e}")

    @staticmethod
    def _set_clipboard_win(text):
        """pyperclip 不可用时的兜底：直接调 Win32 剪贴板 API 写入 Unicode 文本。"""
        import ctypes
        CF_UNICODETEXT = 13
        GMEM_MOVEABLE = 0x0002
        u32 = ctypes.windll.user32
        k32 = ctypes.windll.kernel32
        if not u32.OpenClipboard(None):
            return
        try:
            u32.EmptyClipboard()
            data = text.encode('utf-16-le') + b'\x00\x00'
            h = k32.GlobalAlloc(GMEM_MOVEABLE, len(data))
            p = k32.GlobalLock(h)
            ctypes.memmove(p, data, len(data))
            k32.GlobalUnlock(h)
            u32.SetClipboardData(CF_UNICODETEXT, h)
        finally:
            u32.CloseClipboard()

    def _send_keys(self, key_name):
        """发送单个按键或组合键（如 ctrl+shift+esc），使用 SendInput（64位兼容）"""
        try:
            import ctypes
            import time
            # 简单映射
            special = {
                'esc': 0x1B, 'tab': 0x09, 'enter': 0x0D, 'backspace': 0x08,
                'space': 0x20, 'delete': 0x2E, 'home': 0x24, 'end': 0x23,
                'up': 0x26, 'down': 0x28, 'left': 0x25, 'right': 0x27,
                'ctrl': 0x11, 'shift': 0x10, 'alt': 0x12, 'win': 0x5B,
                'f1': 0x70, 'f2': 0x71, 'f3': 0x72, 'f4': 0x73,
                'f5': 0x74, 'f6': 0x75, 'f7': 0x76, 'f8': 0x77,
                'f9': 0x78, 'f10': 0x79, 'f11': 0x7A, 'f12': 0x7B,
            }
            parts = key_name.split('+')
            vk_codes = []
            for part in parts:
                p = part.strip().lower()
                if p in special:
                    vk_codes.append(special[p])
                elif len(p) == 1 and p.isalnum():
                    vk_codes.append(ord(p.upper()))
                else:
                    return
            # SendInput 结构定义（含 MouseInput 保证 64 位对齐）
            PUL = ctypes.POINTER(ctypes.c_ulong)
            class MouseInput(ctypes.Structure):
                _fields_ = [("dx", ctypes.c_long), ("dy", ctypes.c_long),
                            ("mouseData", ctypes.c_ulong), ("dwFlags", ctypes.c_ulong),
                            ("time", ctypes.c_ulong), ("dwExtraInfo", PUL)]
            class KeyBdInput(ctypes.Structure):
                _fields_ = [("wVk", ctypes.c_ushort), ("wScan", ctypes.c_ushort),
                            ("dwFlags", ctypes.c_ulong), ("time", ctypes.c_ulong),
                            ("dwExtraInfo", PUL)]
            class HardwareInput(ctypes.Structure):
                _fields_ = [("uMsg", ctypes.c_ulong), ("wParamL", ctypes.c_short),
                            ("wParamH", ctypes.c_ushort)]
            class InputI(ctypes.Union):
                _fields_ = [("mi", MouseInput), ("ki", KeyBdInput), ("hi", HardwareInput)]
            class Input(ctypes.Structure):
                _fields_ = [("type", ctypes.c_ulong), ("ii", InputI)]
            # 按下所有键（修饰键先按）
            for vk in vk_codes:
                inp = Input(type=1)
                inp.ii.ki.wVk = vk
                inp.ii.ki.dwFlags = 0
                ctypes.windll.user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(inp))
            time.sleep(self.MEDIA_KEY_DELAY)
            # 释放所有键（反序）
            for vk in reversed(vk_codes):
                inp = Input(type=1)
                inp.ii.ki.wVk = vk
                inp.ii.ki.dwFlags = 2  # KEYEVENTF_KEYUP
                ctypes.windll.user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(inp))
        except Exception as e:
            print(f"[send_keys] Exception: {e}")

    def _send_media_info(self):
        """手机端请求时立即推送当前媒体信息（含可靠读取的封面）。

        统一复用监控链路：旧实现用 stream.size 当可读长度，在部分系统上会读到
        0 字节，手机因此只收到曲名而没有封面；监控链路已改用
        unconsumed_buffer_length，并带压缩/缓存。
        """
        self._check_and_send_media_info(force=True)

    def _start_media_monitor(self):
        self._media_monitor_running = True
        self._media_monitor_thread = threading.Thread(target=self._media_monitor_loop, daemon=True)
        self._media_monitor_thread.start()

    def _stop_media_monitor(self):
        self._media_monitor_running = False

    def _media_monitor_loop(self):
        while self._media_monitor_running and self.is_running:
            try:
                self._check_and_send_media_info()
            except Exception as e:
                print(f"[media_monitor] error: {e}")
            time.sleep(self.MEDIA_MONITOR_INTERVAL)

    def _check_and_send_media_info(self, force=False):
        """获取当前媒体信息，仅在曲目变化（或强制刷新）时推送，避免每秒重复查询与编码封面"""
        try:
            import asyncio
            import winsdk.windows.media.control as wmc

            async def _get_info():
                sessions = await wmc.GlobalSystemMediaTransportControlsSessionManager.request_async()
                session = sessions.get_current_session()
                if not session:
                    return None
                props = await session.try_get_media_properties_async()
                thumbnail_b64 = ""
                if props.thumbnail:
                    try:
                        from winsdk.windows.storage.streams import DataReader
                        stream = await props.thumbnail.open_read_async()
                        if stream.size > 0:
                            reader = DataReader(stream)
                            await reader.load_async(stream.size)
                            # unconsumed_buffer_length 才是真实可读字节数，stream.size 会误报导致读空
                            data = bytearray(reader.unconsumed_buffer_length)
                            reader.read_bytes(data)
                            reader.detach_stream()
                            reader.close()
                            # 压缩 + 按曲目缓存：同一首歌不再每秒重编一次原图。
                            # 原先每次都对原图 base64，这是「封面加载慢」的主要来源。
                            if _cover_base64 is not None:
                                thumbnail_b64 = _cover_base64(
                                    bytes(data), props.title or "", props.artist or "",
                                    props.album_title or "")
                            if not thumbnail_b64:
                                thumbnail_b64 = base64.b64encode(bytes(data)).decode('ascii')
                        stream.close()
                    except Exception:
                        pass
                return {
                    'title': props.title or "",
                    'artist': props.artist or "",
                    'album': props.album_title or "",
                    'thumbnail': thumbnail_b64,
                    'status': 'playing' if session.get_playback_info().playback_status \
                        == wmc.GlobalSystemMediaTransportControlsSessionPlaybackStatus.PLAYING else 'paused',
                }

            info = asyncio.run(_get_info())
            if info is None:
                title, artist, album, thumbnail = "", "", "", ""
            else:
                title, artist = info['title'], info['artist']
                album = info.get('album', '') or ''
                thumbnail = info.get('thumbnail', '') or ''

            now = time.time()
            cur_status = info.get('status', 'playing') if info else 'stopped'
            changed = (title != self._last_media_title or artist != self._last_media_artist
                       or cur_status != getattr(self, '_last_media_status', ''))
            # 曲目/播放状态变化立即推送；未变化时每 30 秒兜底推送一次（保持封面/连接活性）
            if changed or force or now - getattr(self, '_last_media_send_time', 0) >= 30:
                self._last_media_title = title
                self._last_media_artist = artist
                self._last_media_status = cur_status
                self._last_media_send_time = now
                if info is None:
                    msg = {"token": self.secret_token, "activate": "send", "source": "pc",
                           "data": {"action": "media_info", "title": "未检测到媒体播放",
                                    "artist": "", "album": "", "thumbnail": "", "status": "stopped"}}
                else:
                    msg = {"token": self.secret_token, "activate": "send", "source": "pc",
                           "data": {"action": "media_info", "title": title,
                                    "artist": artist, "album": album, "thumbnail": thumbnail,
                                    "status": info.get('status', 'playing')}}
                self._send_to_phone(msg)
            else:
                self._last_media_title = title
                self._last_media_artist = artist
                self._last_media_status = cur_status
        except Exception as e:
            print(f"[check_media_info] error: {e}")

    def _delay_check_media_info(self):
        """按键后延迟检测并推送媒体信息（强制刷新，确保切歌后立即同步）"""
        def _delayed():
            time.sleep(self.DELAYED_MEDIA_CHECK_DELAY)
            self._check_and_send_media_info(force=True)
        threading.Thread(target=_delayed, daemon=True).start()

    def _take_screenshot_and_send(self):
        """截图并发送给手机"""
        try:
            from PIL import ImageGrab
            path = os.path.join(self.receive_dir, f"pc_screenshot_{int(time.time())}.png")
            ImageGrab.grab().save(path)
            self.send_file(path)
            # 通知手机截图成功（触发 Toast 提示）
            self._send_screenshot_saved("电脑截图已保存并发送")
        except Exception as e:
            print(f"Screenshot failed: {e}")
            self._send_screenshot_saved(f"电脑截图失败: {e}")

    def _send_screenshot_saved(self, message):
        """手机端截图通知防抖：同一条消息 3 秒内只发送一次，避免 Toast 闪烁。"""
        now = time.time()
        last = getattr(self, '_last_screenshot_saved_at', 0)
        last_msg = getattr(self, '_last_screenshot_saved_msg', '')
        if message == last_msg and now - last < 3.0:
            return
        self._last_screenshot_saved_at = now
        self._last_screenshot_saved_msg = message
        self.send_action("screenshot_saved", extra={"message": message})

    def _open_url_on_pc(self, url, use_edge=True):
        """在电脑端打开URL（use_edge=True用Edge，use_edge=False用默认浏览器）"""
        try:
            import subprocess
            import webbrowser
            from urllib.parse import quote
            if not url.startswith('http://') and not url.startswith('https://'):
                # 搜索词做 URL 编码，避免特殊字符注入
                url = 'https://www.bing.com/search?q=' + quote(url)
            if use_edge:
                # 直接调用 Edge 可执行文件，绕开 cmd 解析，消除命令注入面
                edge_paths = [
                    os.path.expandvars(r'%ProgramFiles(x86)%\Microsoft\Edge\Application\msedge.exe'),
                    os.path.expandvars(r'%ProgramFiles%\Microsoft\Edge\Application\msedge.exe'),
                ]
                opened = False
                for ep in edge_paths:
                    if os.path.exists(ep):
                        subprocess.Popen([ep, url], shell=False)
                        opened = True
                        break
                if not opened:
                    webbrowser.open(url)
            else:
                # 用默认浏览器打开
                webbrowser.open(url)
        except Exception as e:
            print(f"Open URL failed: {e}")

    def send_url_history(self, history):
        """发送 URL 历史给手机端同步"""
        msg = {"token": self.secret_token, "activate": "send", "source": "pc",
               "data": {"action": "url_history_sync", "history": history}}
        self._send_to_phone(msg)

    # ==================== 电脑→手机推流（save.md 功能7）====================

    def start_pc_stream(self):
        """启动电脑画面推流线程：截屏→JPEG→缓存，手机轮询拉取"""
        if self._pc_stream_running:
            return
        self._pc_stream_running = True
        self._pc_stream_thread = threading.Thread(target=self._pc_stream_loop, daemon=True)
        self._pc_stream_thread.start()

    def stop_pc_stream(self):
        """停止推流"""
        self._pc_stream_running = False
        with self._frame_lock:
            self._latest_frame = None

    def _pc_stream_loop(self):
        """截屏循环：按需推流（手机拉帧时才跑），宽度上限 960、JPEG 质量 60%
        推流整个电脑画面给手机；分辨率/质量下调是为了压低单帧耗时（原 1280/75 约 95ms）
        """
        try:
            import mss
            from PIL import Image
            import io
        except ImportError:
            print("推流需要 mss 和 Pillow: pip install mss Pillow")
            self._pc_stream_running = False
            return
        # 去掉 mss 的 CAPTUREBLT：它每次抓屏前会先隐藏鼠标光标、抓完再显示，
        # 60fps 连抓就是用户看到的"电脑屏幕里的鼠标一直在闪"。详见 screengrab.py
        try:
            import screengrab
            screengrab.patch_mss_no_captureblt()
        except Exception:
            pass
        sct = mss.mss()
        while self._pc_stream_running:
            try:
                # 按需降频：2 秒内无人拉取帧则进入低频待机，避免全速截屏+编码空转浪费 CPU
                if time.time() - getattr(self, '_last_frame_pull_time', 0) > 2.0:
                    time.sleep(0.5)
                    continue
                monitor = sct.monitors[1]
                shot = sct.grab(monitor)
                img = Image.frombytes("RGB", shot.size, shot.bgra, "raw", "BGRX")
                # 推流分辨率与质量。
                #
                # ⚠️ 2026-10-11 上调（用户报两次「画面很模糊」）：
                #    原来是 max_w=960 + quality 60。这台机器屏幕只有 1366x768，
                #    旧参数会把它**压到 960x540**（缩掉 30% 的像素），再叠一道 q60 压缩，
                #    两层损失就是"看什么都虚"。
                #    现在 max_w=1920（≥ 本机 1366，等于**按原生发、不再缩放**）+ quality 85：
                #      · 1920 是常见 1080p 屏的原生宽度，也是手机横屏 2340 宽视口的合理上限 ——
                #        给到 1920 就不会因为推流端缩小而在手机侧被强行放大；
                #      · quality 85 是 JPEG 的收益拐点，再高体积涨得快而肉眼几乎无差。
                #    用 BOX 而非 BILINEAR：降采样时 BOX 是面积平均，更快且细节保留更好。
                w, h = img.size
                max_w = 1920
                if w > max_w:
                    ratio = max_w / w
                    img = img.resize((max_w, int(h * ratio)), Image.BOX)
                buf = io.BytesIO()
                img.save(buf, format='JPEG', quality=85)
                frame_data = buf.getvalue()
                with self._frame_lock:
                    self._latest_frame = frame_data
            except Exception as e:
                print(f"PC stream frame failed: {e}")
            time.sleep(self.PC_STREAM_FPS_DELAY)  # 节流，目标 ~10fps
        sct.close()

    # ==================== 电脑摄像头推流（save.md 功能8）====================

    def start_pc_camera(self):
        """启动电脑摄像头采集线程，推送 JPEG 帧给手机"""
        if self._pc_camera_running:
            return
        self._pc_camera_running = True
        self._pc_camera_thread = threading.Thread(target=self._pc_camera_loop, daemon=True)
        self._pc_camera_thread.start()

    def stop_pc_camera(self):
        """停止摄像头采集"""
        self._pc_camera_running = False
        with self._camera_lock:
            self._latest_camera_frame = None
            self._latest_camera_qimage = None

    def _pc_camera_loop(self):
        """电脑摄像头采集循环：OpenCV 采集 → JPEG 编码，供「电脑摄像头预览」窗口与手机查看。

        修「本地看就很卡」的两个关键点：
        1. **必须把采集缓冲清到 1 帧**。OpenCV 默认后端会在驱动/后端里缓存好几帧，
           而摄像头是 30fps、我们只取 10~25fps → 缓冲越积越多 → 预览永远显示几百毫秒前的画面，
           看起来就是"很卡、很滞后"。Windows 上要用 CAP_DSHOW 打开，CAP_PROP_BUFFERSIZE 才生效。
        2. 节奏用「目标间隔 − 实际耗时」补睡，而不是固定 `sleep(0.1)`。
           固定值会把帧率压到 ~7fps（read 本身还要等摄像头出帧 + 编码耗时）。
        """
        try:
            import cv2
        except ImportError:
            print("摄像头推流需要 opencv-python: pip install opencv-python")
            self._pc_camera_running = False
            return
        cap = None
        # Windows 优先 DirectShow：CAP_PROP_BUFFERSIZE 在 DSHOW 下才可靠生效
        try:
            cap = cv2.VideoCapture(0, cv2.CAP_DSHOW)
            if not cap.isOpened():
                try:
                    cap.release()
                except Exception:
                    pass
                cap = None
        except Exception:
            cap = None
        if cap is None:
            cap = cv2.VideoCapture(0)
        if not cap.isOpened():
            print("无法打开电脑摄像头")
            self._pc_camera_running = False
            return
        try:
            cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)   # 只保留最新一帧，避免预览滞后
        except Exception:
            pass
        # 设置 16:9 分辨率（1280x720）
        cap.set(cv2.CAP_PROP_FRAME_WIDTH, 1280)
        cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 720)
        target_dt = 1.0 / 25.0
        while self._pc_camera_running:
            t0 = time.time()
            try:
                ret, frame = cap.read()
                if not ret:
                    time.sleep(0.05)
                    continue
                # 翻转画面（前置摄像头镜像效果）
                frame = cv2.flip(frame, 1)
                # 给手机的那份缩到 960x540 再编码：体积约为 720p 的 1/2.7，手机屏上看着够清晰；
                # 而且「先缩小再编码小图」实测比「直接编码 720p」还略快，等于白省带宽。
                try:
                    send_frame = cv2.resize(frame, (960, 540), interpolation=cv2.INTER_LINEAR)
                except Exception:
                    send_frame = frame
                _, buf = cv2.imencode('.jpg', send_frame, [cv2.IMWRITE_JPEG_QUALITY, 65])
                frame_data = buf.tobytes()
                # 同一帧直接转成 QImage（给本地预览窗口，仍是全分辨率），
                # 避免"编码成 JPEG 再解码回来"那一趟。BGR888 与 OpenCV 通道顺序一致，无需 cvtColor。
                qimg = None
                try:
                    fh, fw = frame.shape[:2]
                    bgr888 = getattr(QImage, 'Format_BGR888', None)
                    if bgr888 is not None:
                        qimg = QImage(frame.data, fw, fh, frame.strides[0], bgr888).copy()
                    else:
                        rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
                        qimg = QImage(rgb.data, fw, fh, rgb.strides[0],
                                      QImage.Format_RGB888).copy()
                except Exception:
                    qimg = None
                with self._camera_lock:
                    self._latest_camera_frame = frame_data
                    if qimg is not None:
                        self._latest_camera_qimage = qimg
                    # 帧序号：手机端带 ?since=<seq> 轮询，没有更新就直接 204，
                    # 这样它可以高频轮询拿新帧（画面更顺）而不会重传同一帧。
                    self._camera_frame_seq += 1
            except Exception as e:
                print(f"Camera frame failed: {e}")
            elapsed = time.time() - t0
            if elapsed < target_dt:
                time.sleep(target_dt - elapsed)
        cap.release()

    # 说明：手机→电脑的投屏画面/内录音频、PC 端录制、反控坐标校准，曾在这里实现；
    # 现已按用户要求"照原样重移"，整体搬到 desktop/mirror_server.py（端口 5423）
    # 与 desktop/live_window.py，相关方法与状态在本类中已移除。

    def start_pc_audio(self):
        """开始捕获电脑音频（系统播放声音）推流给手机"""
        if self._pc_audio_running:
            return
        self._pc_audio_running = True
        self._pc_audio_thread = threading.Thread(target=self._pc_audio_loop, daemon=True)
        self._pc_audio_thread.start()

    def stop_pc_audio(self):
        """停止电脑音频推流"""
        self._pc_audio_running = False
        with self._pc_audio_lock:
            self._pc_audio_queue.clear()

    def _pc_audio_loop(self):
        """电脑音频捕获：用 WASAPI loopback 抓取『系统正在播放的声音』（扬声器/耳机输出），而非麦克风。

        路径1（推荐，参照 1.py）：pyaudiowpatch.get_default_wasapi_loopback() 抓系统声，无需立体声混音。
        路径2：ctypes 直调 Core Audio（零第三方依赖回退）。
        路径3：pyaudio 的『立体声混音』回环输入设备（需在 Windows 启用立体声混音才走通）。
        三者都失败才置 _pc_audio_source='none' 提示，绝不静默回退麦克风。
        输出固定 立体声 48000Hz int16（参考手机→PC 最低音质档 48k 立体声），由 _to_stereo_48k 统一转换，
        直接喂给手机端 5435 端口的 AudioTrack，避免单声道下混与 48k→44.1k 抽点降采样导致的呲啦/爆音。"""
        self._pc_audio_source = "none"

        # ===== 路径1：pyaudiowpatch WASAPI loopback（参照 1.py，推荐）=====
        try:
            import pyaudiowpatch as pyaudio
            import array as _arr
            self.log("[audio] 尝试 pyaudiowpatch WASAPI loopback 捕获系统声音")
            self._pc_audio_source = "loopback"
            p = pyaudio.PyAudio()
            try:
                dev = p.get_default_wasapi_loopback()
            except Exception as e:
                self.log(f"[audio] 无默认 WASAPI 回环设备 ({e})，回退 ctypes Core Audio")
                self._pc_audio_source = "none"
                raise
            chunk = 4096
            # 优先按手机期望的 48k 立体声开流（共享模式下 Windows 音频引擎会干净地重采样）；
            # 若失败则退回设备原生格式，再交由 _to_stereo_48k 统一转成 48k 立体声。
            want_rate, want_ch = 48000, 2
            try:
                stream = p.open(format=pyaudio.paInt16, channels=want_ch, rate=want_rate,
                                input=True, input_device_index=dev["index"],
                                frames_per_buffer=chunk)
                cap_rate, cap_ch = want_rate, want_ch
            except Exception as e:
                self.log(f"[audio] 无法以 48k 立体声开流({e})，退回设备原生格式")
                cap_rate = int(dev["defaultSampleRate"])
                cap_ch = int(dev["maxInputChannels"])
                stream = p.open(format=pyaudio.paInt16, channels=cap_ch, rate=cap_rate,
                                input=True, input_device_index=dev["index"], frames_per_buffer=chunk)
            self.log(f"[audio] pyaudiowpatch loopback 已开启: {dev['name']} 采集 {cap_rate}Hz/{cap_ch}ch → 输出 48k 立体声")
            silent_streak = 0
            while self._pc_audio_running:
                try:
                    data = stream.read(chunk, exception_on_overflow=False)
                except Exception as e:
                    if any(k in str(e).lower() for k in ("stream", "device", "winerror", "portaudio")):
                        self.log(f"[audio] pyaudiowpatch 捕获中断: {e}")
                        break
                    time.sleep(0.01)
                    continue
                if not data:
                    time.sleep(0.005)
                    continue
                self._push_pc_audio_chunk(data, channels=cap_ch, rate=cap_rate)
                peak = max((abs(x) for x in _arr.array('h', data)), default=0)
                if peak < 50:
                    silent_streak += 1
                else:
                    silent_streak = 0
                if silent_streak >= 200:
                    self.log("[audio] 已连续约 9 秒接近静音，请确认电脑正在播放声音。")
                    silent_streak = 0
            try:
                stream.stop_stream()
                stream.close()
            except Exception:
                pass
            try:
                p.terminate()
            except Exception:
                pass
            return
        except Exception as e:
            self.log(f"[audio] pyaudiowpatch loopback 不可用 ({e})，回退 ctypes WASAPI loopback")
            self._pc_audio_source = "none"

        # ===== 路径2：ctypes WASAPI loopback（零依赖回退）=====
        try:
            import wasapi_loopback  # noqa: F401
            self.log("[audio] 尝试 WASAPI loopback 捕获系统声音 (ctypes Core Audio)")
            self._pc_audio_source = "loopback"
            wasapi_loopback.capture_system_audio(
                self._push_pc_audio_chunk,
                lambda: not self._pc_audio_running,
                logger=self.log,
            )
            return
        except Exception as e:
            self.log(f"[audio] ctypes WASAPI loopback 不可用 ({e})，回退 pyaudio 立体声混音")
            self._pc_audio_source = "none"

        # ===== 路径3：pyaudio 立体声混音回环输入设备（系统已存在时才走通）=====
        try:
            import pyaudio as _pa
            p = _pa.PyAudio()
            loopback_candidates = []
            for i in range(p.get_device_count()):
                try:
                    d = p.get_device_info_by_index(i)
                except Exception:
                    continue
                # 注意：pyaudio 返回的是驼峰键名（maxInputChannels），别用蛇形 max_input_channels
                if int(d.get('maxInputChannels', 0)) <= 0:
                    continue
                low = (d.get('name', '') or '').lower()
                if any(k in low for k in ('loopback', '循环', 'stereo mix',
                                          '立体声混音', 'what u hear', 'wave out')):
                    loopback_candidates.append(i)
            chosen = loopback_candidates[0] if loopback_candidates else None
            if chosen is None:
                self._pc_audio_source = "none"
                self.log("[audio] 本机无系统回环设备，无法捕获系统声音。"
                         "请开启 Windows『立体声混音』，或安装虚拟音频线(VB-Cable)后重试。")
                self._pc_audio_running = False
                try:
                    p.terminate()
                except Exception:
                    pass
                return
            dev = p.get_device_info_by_index(chosen)
            channels = int(dev.get('maxInputChannels', 1))
            rate = int(dev.get('defaultSampleRate', 44100))
            stream = p.open(format=_pa.paInt16, channels=channels, rate=rate,
                            input=True, input_device_index=chosen, frames_per_buffer=4096)
            self._pc_audio_source = "loopback"
            self.log(f"[audio] 使用 pyaudio 回环设备捕获系统声音: index={chosen}")
            silent_streak = 0
            while self._pc_audio_running:
                try:
                    data = stream.read(4096, exception_on_overflow=False)
                except Exception as e:
                    if any(k in str(e).lower() for k in ("stream", "device", "winerror", "portaudio")):
                        self.log(f"[audio] 捕获中断: {e}")
                        break
                    time.sleep(0.01)
                    continue
                if not data:
                    time.sleep(0.005)
                    continue
                self._push_pc_audio_chunk(data, channels=channels, rate=rate)
                peak = max((abs(x) for x in _arr.array('h', data)), default=0)
                if peak < 50:
                    silent_streak += 1
                else:
                    silent_streak = 0
                if silent_streak >= 200:
                    self.log("[audio] 已连续约 9 秒接近静音，请确认电脑正在播放声音。")
                    silent_streak = 0
            try:
                stream.stop_stream()
                stream.close()
            except Exception:
                pass
            try:
                p.terminate()
            except Exception:
                pass
        except ImportError:
            self._pc_audio_source = "none"
            self.log("[audio] 缺少音频库（pyaudiowpatch/pyaudio），无法捕获系统声音。"
                     "请 pip install pyaudiowpatch pyaudio")
            self._pc_audio_running = False
        except Exception as e:
            self._pc_audio_source = "none"
            self.log(f"[audio] 音频捕获异常: {e}")
            self._pc_audio_running = False

    def _start_pc_audio_http_server(self):
        """独立端口 5435：把电脑系统声音（立体声 48k int16）流式推给手机，与 58627 主服务解耦。

        手机端连接 http://<电脑IP>:5435/api/audio 轮询拉取 PCM 数据。"""
        from flask import Flask, Response
        audio_app = Flask('pc_audio_stream')
        parent = self

        @audio_app.before_request
        def check_audio_auth():
            """与 58627 主服务同一套 Bearer 校验，防止局域网任意设备拉取电脑系统声音。"""
            auth = request.headers.get('Authorization', '')
            if auth != f'Bearer {parent.secret_token}':
                remote = request.remote_addr or 'unknown'

                def _mask(t):
                    t2 = t.replace('Bearer ', '')
                    return f"Bearer {t2[:3]}***{t2[-2:]}" if len(t2) > 5 else "***"

                parent.log(f"[AUTH FAIL] 5435音频 来自 {remote} {request.method} {request.path} | "
                           f"发送='{_mask(auth)}' | 期望='{_mask('Bearer ' + parent.secret_token)}'")
                return jsonify({'error': 'unauthorized'}), 403

        @audio_app.route('/api/audio', methods=['GET'])
        def get_audio():
            with parent._pc_audio_lock:
                chunks = []
                total = 0
                while parent._pc_audio_queue and total < 65536:  # 单次最多回传 ~64KB
                    c = parent._pc_audio_queue.popleft()
                    chunks.append(c)
                    total += len(c)
                chunk = b''.join(chunks) if chunks else None
            if chunk:
                return Response(chunk, mimetype='application/octet-stream')
            return ('', 204)

        @audio_app.route('/ping', methods=['GET'])
        def ping():
            return ('ok', 200)

        try:
            self.log("电脑→手机音频服务启动中... 监听 0.0.0.0:5435")
            try:
                from waitress import serve as _waitress_serve
            except ImportError:
                audio_app.run(host='0.0.0.0', port=5435, debug=False,
                              use_reloader=False, threaded=True)
                return
            # 音频接口是「队列取空就返回」，很快；4 个线程够，但给 8 留点余量
            _waitress_serve(audio_app, host='0.0.0.0', port=5435,
                            threads=8, channel_timeout=120, ident="PhoneHub-audio")
        except OSError as e:
            self.log(f"[audio] 5435 音频服务启动失败（端口可能被占用）: {e}")
        except Exception as e:
            self.log(f"[audio] 5435 音频服务异常: {e}")

    def _to_stereo_48k(self, raw, channels, bits, rate):
        """任意格式原始交错 PCM → 立体声 48000Hz int16 字节（手机 AudioTrack 期望，参考手机→PC 最低档 48k 立体声）。"""
        try:
            import array as _arr
            if not raw:
                return b""
            if len(raw) % 2 != 0:
                raw = raw[:-1]
            if bits != 16:
                return b""  # 仅支持 16bit PCM
            s = _arr.array('h')
            s.frombytes(raw)
            n = len(s)
            if n == 0:
                return b""
            if channels <= 0:
                channels = 1
            frames = n // channels
            # 提取立体声（单声道则复制到右声道）
            L = [0] * frames
            R = [0] * frames
            for f in range(frames):
                base = f * channels
                L[f] = s[base]
                R[f] = s[base + 1] if channels >= 2 else s[base]
            if rate != 48000:
                L = self._resample_1ch(L, rate, 48000)
                R = self._resample_1ch(R, rate, 48000)
            out = _arr.array('h')
            for i in range(len(L)):
                out.append(L[i])
                out.append(R[i])
            return out.tobytes()
        except Exception:
            return b""

    def _resample_1ch(self, src, src_rate, dst_rate):
        """单声道线性插值重采样（src_rate → dst_rate）。平滑无抽点爆音，足够『最低质量』档使用。"""
        if not src:
            return []
        if src_rate == dst_rate:
            return list(src)
        ratio = dst_rate / float(src_rate)
        out_len = int(round(len(src) * ratio))
        out = [0] * out_len
        for i in range(out_len):
            pos = i / ratio
            i0 = int(pos)
            if i0 >= len(src) - 1:
                out[i] = src[-1]
            else:
                frac = pos - i0
                a = src[i0]
                b = src[i0 + 1]
                v = int(a + (b - a) * frac)
                if v > 32767:
                    v = 32767
                elif v < -32768:
                    v = -32768
                out[i] = v
        return out

    def _push_pc_audio_chunk(self, raw, channels=1, bits=16, rate=44100):
        """原始交错 PCM → 转立体声 48k int16 → 入队（供 5435 音频服务推流）。"""
        stereo = self._to_stereo_48k(raw, channels, bits, rate)
        if stereo:
            with self._pc_audio_lock:
                self._pc_audio_queue.append(stereo)

    def _kill_pc_process(self, pid):
        """结束电脑上的指定进程"""
        try:
            import subprocess
            subprocess.run(['taskkill', '/PID', str(pid), '/F'], capture_output=True, timeout=10)
            print(f"[process] killed PID {pid}")
        except Exception as e:
            print(f"[process] kill PID {pid} failed: {e}")


    def _set_pc_process_priority(self, pid, adjustment):
        """调整电脑进程优先级（adjustment>0 降低，<0 提高）"""
        try:
            import psutil
            proc = psutil.Process(pid)
            current = proc.nice()
            new_nice = max(-7, min(6, current + adjustment))
            proc.nice(new_nice)
            print(f"[process] PID {pid} priority: {current} -> {new_nice}")
        except psutil.AccessDenied:
            print(f"[process] PID {pid} priority change denied (need admin)")
        except psutil.NoSuchProcess:
            print(f"[process] PID {pid} not found")
        except Exception as e:
            print(f"[process] PID {pid} priority change failed: {e}")

    def _perform_pc_click(self, norm_x, norm_y, op='click', delta=0):
        """手机操控电脑：在电脑屏幕上执行点击/拖拽/右键/滚轮操作
        使用 ctypes SendInput 直接发送鼠标事件，避免 pyautogui 导致的光标闪烁
        """
        try:
            import ctypes
            from ctypes import wintypes

            # 获取屏幕尺寸
            user32 = ctypes.windll.user32
            screen_w = user32.GetSystemMetrics(0)
            screen_h = user32.GetSystemMetrics(1)
            x = int(norm_x * screen_w)
            y = int(norm_y * screen_h)

            # 鼠标事件常量
            MOUSEEVENTF_MOVE = 0x0001
            MOUSEEVENTF_LEFTDOWN = 0x0002
            MOUSEEVENTF_LEFTUP = 0x0004
            MOUSEEVENTF_RIGHTDOWN = 0x0008
            MOUSEEVENTF_RIGHTUP = 0x0010
            MOUSEEVENTF_WHEEL = 0x0800
            MOUSEEVENTF_ABSOLUTE = 0x8000

            # 归一化绝对坐标 (0-65535)
            abs_x = int(norm_x * 65535)
            abs_y = int(norm_y * 65535)

            # 定义 INPUT 结构
            class MOUSEINPUT(ctypes.Structure):
                _fields_ = [
                    ("dx", wintypes.LONG),
                    ("dy", wintypes.LONG),
                    ("mouseData", wintypes.DWORD),
                    ("dwFlags", wintypes.DWORD),
                    ("time", wintypes.DWORD),
                    ("dwExtraInfo", ctypes.POINTER(wintypes.ULONG)),
                ]

            class INPUT(ctypes.Structure):
                class _INPUT(ctypes.Union):
                    _fields_ = [("mi", MOUSEINPUT)]
                _anonymous_ = ("_input",)
                _fields_ = [("type", wintypes.DWORD), ("_input", _INPUT)]

            def send_mouse(flags, dx=abs_x, dy=abs_y, wheel=0):
                inp = INPUT()
                inp.type = 0  # INPUT_MOUSE
                # mouseData 对滚轮是「格数 × WHEEL_DELTA(120)」的有符号 32 位值，
                # 按位与成无符号再存进 DWORD（否则负值会溢出错位）。
                inp.mi = MOUSEINPUT(dx=dx, dy=dy, mouseData=wheel & 0xFFFFFFFF,
                                    dwFlags=flags, time=0,
                                    dwExtraInfo=ctypes.pointer(wintypes.ULONG(0)))
                user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(INPUT))

            if op == 'down':
                send_mouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_LEFTDOWN)
            elif op == 'up':
                send_mouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_LEFTUP)
            elif op == 'rightdown':
                # 手机端「右键」按钮按住：只按下不抬起，松手时才发 rightup（支持右键拖拽）
                send_mouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_RIGHTDOWN)
            elif op == 'rightup':
                send_mouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_RIGHTUP)
            elif op == 'click':
                send_mouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_LEFTDOWN)
                send_mouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_LEFTUP)
            elif op == 'move':
                send_mouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE)
            elif op == 'right':
                send_mouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_RIGHTDOWN)
                send_mouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_RIGHTUP)
            elif op == 'wheel':
                # 手机端双指上下滑 → 滚轮。delta 单位「格」，1 格 = WHEEL_DELTA(120)；
                # 正=上滚、负=下滚（跟着手指方向）。位置用请求里的 x/y（不移动光标）。
                try:
                    notches = int(delta or 0)
                except Exception:
                    notches = 0
                notches = max(-20, min(20, notches))
                if notches:
                    send_mouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_WHEEL,
                               wheel=notches * 120)
            else:
                send_mouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_LEFTDOWN)
                send_mouse(MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_LEFTUP)
        except Exception as e:
            print(f"PC click failed: {e}")

    def _open_pc_touch_keyboard(self):
        """拉起电脑端触摸键盘（TabTip）。

        TabTip 在「桌面模式」下默认不会自动弹出，需要先置
        HKCU\\Software\\Microsoft\\TabletTip\\1.7\\EnableDesktopModeAutoInvoke=1 再启动它。
        TabTip.exe 不存在（精简版/旧系统）时退回经典屏幕键盘 osk.exe。
        """
        TABTIP = r"C:\Program Files\Common Files\microsoft shared\ink\TabTip.exe"
        try:
            import winreg
            with winreg.CreateKeyEx(
                    winreg.HKEY_CURRENT_USER,
                    r"Software\Microsoft\TabletTip\1.7",
                    0, winreg.KEY_SET_VALUE) as k:
                winreg.SetValueEx(k, "EnableDesktopModeAutoInvoke", 0, winreg.REG_DWORD, 1)
        except Exception as e:
            self.log(f"[键盘] 写入 EnableDesktopModeAutoInvoke 失败（忽略）: {e}")

        if os.path.exists(TABTIP):
            try:
                subprocess.Popen([TABTIP], shell=False)
                self.log("[键盘] 已拉起触摸键盘 TabTip")
                return
            except Exception as e:
                self.log(f"[键盘] 启动 TabTip 失败: {e}")
        # 退回经典屏幕键盘
        try:
            subprocess.Popen(["osk.exe"], shell=False)
            self.log("[键盘] TabTip 不可用，已退回屏幕键盘 osk.exe")
        except Exception as e:
            self.log(f"[键盘] 启动 osk.exe 也失败: {e}")

    # 反向控制（点击/拖拽/两点滑动/坐标校准）已随投屏一起搬到参考工程那套：
    # 窗口直接 POST 5423 的 /remote_tap、/remote_swipe，手机端 MirrorService 自己执行。
    # 原来这里经 58627 下发 screen_touch / screen_swipe2 的实现已移除。

    def _handle_power_action(self, action_type):
        """执行电脑电源管理指令（所有通道均可用）"""
        try:
            # 危险操作（关机/重启/休眠/睡眠）加 30s 频率限制，防误触/滥用
            destructive = ('shutdown', 'reboot', 'sleep', 'hibernate')
            if action_type in destructive:
                now = time.time()
                if now - self._last_power_cmd_time < 30:
                    self.log(f"[power] 拒绝执行 {action_type}：30 秒内已触发过电源操作")
                    return
                self._last_power_cmd_time = now
            if action_type == 'lock':
                subprocess.Popen(['rundll32.exe', 'user32.dll,LockWorkStation'], shell=False)
            elif action_type in ('sleep', 'hibernate'):
                subprocess.Popen(['shutdown', '/h'], shell=False)
            elif action_type == 'shutdown':
                subprocess.Popen(['shutdown', '/s', '/t', '30', '/c', 'PhoneHub远程关机'], shell=False)
            elif action_type == 'reboot':
                subprocess.Popen(['shutdown', '/r', '/t', '30', '/c', 'PhoneHub远程重启'], shell=False)
            elif action_type == 'cancel':
                subprocess.Popen(['shutdown', '/a'], shell=False)
        except Exception as e:
            print(f"Power action failed: {e}")

    def stop(self):
        self.is_running = False
        # self.paw_running = False  # 【禁止删除】PAW 停止标志
        self.clipboard_monitor_running = False
        self._media_monitor_running = False
        # 停止「移动路线图」服务（端口 5678 一并关闭）
        try:
            from livemap.livemap_server import stop_livemap_server
            stop_livemap_server()
        except Exception:
            pass
        # 清理 ADB 端口转发
        if self.adb_device_id:
            try:
                subprocess.run([_ADB, '-s', self.adb_device_id, 'forward', '--remove', 'tcp:58628'], capture_output=True, timeout=2)
                subprocess.run([_ADB, '-s', self.adb_device_id, 'reverse', '--remove', 'tcp:58627'], capture_output=True, timeout=2)
            except Exception:
                pass
