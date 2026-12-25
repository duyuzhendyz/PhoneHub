"""
PC 端屏幕接收 + 录屏服务

本文件是从 `cs_apps/Screen_mirroring/pc/server.py` **原样搬进桌面端**的：
端口（5423，含 PHONEHUB_MIRROR_PORT 覆盖）、全部路由、录制逻辑、"自动弹手机屏幕窗口"
的行为都保持参考工程不变。仅在文件末尾追加了 start_server_thread() / stop_server() /
is_server_running() / open_live_window() 四个接口，供桌面 app 在自己进程里以线程方式启停；
直接用 `python mirror_server.py` 跑时行为与原来完全一致。

端口：5423（可用环境变量 PHONEHUB_MIRROR_PORT 覆盖，便于本机测第二个实例）
功能：接收手机 JPEG 帧，录制成固定帧率 mp4，直到手机调用 /stop 或长时间无帧

核心设计：录制端"节拍器"
  手机在画面静止时不会产帧（MediaProjection 只在画面变化时输出）。
  如果按"来一帧写一帧"的方式写 mp4，时间轴上就会出现空洞，播放时闪烁。
  所以这里开一个节拍器线程，按固定间隔（1/OUTPUT_FPS）把"当前最新一帧"
  写进视频，没有新帧就重复上一帧 —— 时间轴永远被填满，播放连续不闪。
  输出帧率固定 60fps（OUTPUT_FPS），与手机实际产帧速度解耦。

  实测输入帧率只作诊断用，显示在 /status 的 measured_fps 里。

录制结束条件：手机 POST /stop（点"停止投屏"）才收尾。
不限制时长 —— 长时间无帧（画面静止）或录很久都不会自动结束，
音频边收边写临时文件，不会把内存撑爆。

历史修复：
  1. 死锁：upload_frame 持锁后再调 _start_recording 会二次加锁，
     threading.Lock 不可重入 → 第一帧就卡死。改用 RLock + _xxx_locked 拆分。
  2. 文件名丢失：原来在 _video_writer 置 None 之后才读它的 fileName。
     改为单独保存 _out_path，release 之前取名字。
  3. 缺 /output/<file> 路由，首页下载链接 404。
  4. 空闲阈值曾是 5s，会在画面静止时把录制掐断 —— 画面静止本来就不产帧，
     已提到 60s。
"""

import json
import os
import subprocess
import sys
import tempfile
import time
import threading
import uuid
from collections import deque
from datetime import datetime
from io import BytesIO
import queue

from flask import Flask, request, jsonify, send_from_directory, Response

import cv2
import numpy as np
from PIL import Image

# 黑框修复：本进程（pythonw）里所有子进程都不许弹控制台窗口，见 nowin.py。
# 本文件既可能被桌面端当模块 import（那时补丁已经打过了，幂等），
# 也可能被 `python mirror_server.py` 直接跑，所以这里也要装一次。
try:
    import nowin
    nowin.install()
except Exception:
    pass

# ── 配置 ──────────────────────────────────────────────
PORT = int(os.environ.get("PHONEHUB_MIRROR_PORT", "5423"))

# 输出帧率：固定 60，与手机产帧速度解耦，静止时用重复帧铺满
OUTPUT_FPS = 60

# 画面静止时手机不产帧是正常现象，绝不能因此把录制停掉。
# 用户要求「录屏/录音都不限制时长」—— 这两个值都设为 0 表示关闭自动结束，
# 录制只在手机主动调用 /stop（点"停止投屏"）时才收尾。
# （若以后想恢复兜底，把下面改成正数即可，watchdog 仅在 >0 时生效。）
IDLE_STOP_SEC = 0.0
MAX_RECORD_SEC = 0.0

# 节拍器单次最多补写多少帧（600 帧 = 10 秒），只在极端落后时生效
MAX_CATCHUP_BURST = 600

# ★ P3 复审（audio-chain P1-1）：**一轮最多攒多少帧再一次性拿 `_writer_lock` 写盘**。
#   为什么不能再按 600：`cv2.VideoWriter.write()` 每帧 5~15ms，600 帧 = 3~9 秒握着小锁；
#   而 `_finish_recording_locked()` 是"持 `_lock` 再等 `_writer_lock`" →
#   `/stop` 与 `/upload` 会被堵同样久（用户点"停止录制"要等好几秒）。
#   60 帧 ≈ 1 秒视频，既摊薄了锁开销、又让收尾能在一秒内插进来。
PACER_WRITE_BATCH = 60

# 待写帧队列上限。手机是成串发帧的，如果只保留"最新一帧"，
# 一串里的中间帧会被整串丢掉，时间轴上的运动会变得一蹦一蹦。
# 这里按到达时间戳排队，逐个按真实时刻铺到时间轴上。
FRAME_QUEUE_MAX = 20

OUTPUT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "output")
os.makedirs(OUTPUT_DIR, exist_ok=True)

# ── Flask ─────────────────────────────────────────────
app = Flask(__name__)

# ── 鉴权 ──────────────────────────────────────────────
# 5423 原先**全路由零鉴权**：局域网内任何设备都能实时看手机屏幕（/stream）、
# 向手机注入点击/滑动（/remote_*）、下载录像（/output/）。
# 这里补上与主服务同一个 secret_token 的校验（读 desktop/settings.json，与
# connection_manager 同源，改一次令牌两端都生效）。
_AUTH_EXEMPT_PATHS = set()          # 预留：以后若有必须匿名访问的路由可加在这里
_TOKEN_CACHE = {"value": None, "mtime": 0.0}
DEFAULT_SECRET_TOKEN = "541881452418845"   # 与 connection_manager.DEFAULT_SECRET_TOKEN 一致


# ⚠️ HTTP/1.1 keep-alive（2026-10-22，帧率问题重点排查项）。
#    Werkzeug 开发服务器默认 protocol_version = "HTTP/1.0"，**每个响应后强制关连接** ——
#    手机端每发一帧都要新建一条 TCP（三次握手 + TIME_WAIT 堆积）。实测跑一会儿
#    `netstat` 就有**几千条** TIME_WAIT，帧率被连接建立开销拖死，客户端设的
#    `Connection: keep-alive` 完全无效（服务端先关了）。
#    提成 1.1 之后连接可复用，客户端的 HttpURLConnection 池才真正生效。
#    ⚠️ 两条启动路径（桌面 app 内的 make_server / 单独跑本文件的 app.run）都要用它。
from werkzeug.serving import WSGIRequestHandler as _WSGIRequestHandler


class KeepAliveHandler(_WSGIRequestHandler):
    protocol_version = "HTTP/1.1"


def get_secret_token():
    """读 desktop/settings.json 的 secret_token；仅在文件 mtime 变化时重读，避免每请求读盘。"""
    settings_file = os.path.join(os.path.dirname(os.path.abspath(__file__)), "settings.json")
    try:
        mtime = os.path.getmtime(settings_file)
    except OSError:
        mtime = 0.0
    # ⚠️ 必须加 `or _TOKEN_CACHE["value"] is None`（2026-10-22 实测踩到）：
    #    settings.json 不存在时 mtime = 0.0，而缓存初值也是 mtime=0.0、value=None，
    #    于是 `0.0 != 0.0` 为假 → **永远不初始化** → token 恒为 None → 所有请求 401。
    #    主项目里桌面目录有 settings.json 所以没暴露；独立跑（测试专用 server.py）必踩。
    if mtime != _TOKEN_CACHE["mtime"] or _TOKEN_CACHE["value"] is None:
        token = None
        if mtime:
            try:
                with open(settings_file, "r", encoding="utf-8") as f:
                    token = (json.load(f) or {}).get("secret_token")
            except Exception:
                token = None
        _TOKEN_CACHE["value"] = token or DEFAULT_SECRET_TOKEN
        _TOKEN_CACHE["mtime"] = mtime
    return _TOKEN_CACHE["value"]


def _supplied_token():
    """请求携带的令牌，三种来源（按优先级）：
    1. `Authorization: Bearer` —— 手机端与桌面端本地调用走这条；
    2. `?token=` —— 浏览器直接打开 / 状态页时走这条（<img>/<video>/fetch 无法自定义请求头）；
    3. `ph_mirror` Cookie —— 上面任一成功后种下的同源 Cookie，页面内部的
       /stream、/audio_stream、/output 等子请求会自动带上，**无需改页面 HTML**。"""
    auth = request.headers.get("Authorization", "")
    if auth.startswith("Bearer "):
        return auth[7:].strip()
    tok = (request.args.get("token") or "").strip()
    if tok:
        return tok
    return (request.cookies.get("ph_mirror") or "").strip()


@app.after_request
def _remember_token(resp):
    """带有效凭据访问过之后种一个同源 Cookie，让浏览器里的页面子请求自动带上凭据。"""
    tok = _supplied_token()
    if tok and tok == get_secret_token() and request.cookies.get("ph_mirror") != tok:
        resp.set_cookie("ph_mirror", tok, httponly=True, samesite="Lax")
    return resp


@app.before_request
def _require_token():
    if request.method == "OPTIONS" or request.path in _AUTH_EXEMPT_PATHS:
        return None
    if _supplied_token() == get_secret_token():
        return None
    print(f"[鉴权] 拒绝 {request.remote_addr} {request.method} {request.path}")
    if request.path == "/":
        # 落地状态页（/live 预览页已移除，这里只剩它一个 HTML 端点）
        return ("<h3>需要鉴权</h3>"
                "<p>请在地址后面加上 <code>?token=你的令牌</code> 再打开本页。</p>",
                401, {"Content-Type": "text/html; charset=utf-8"})
    return jsonify({"error": "unauthorized"}), 401


# ── 录制状态 ──────────────────────────────────────────
# 必须可重入：upload_frame 持锁后还要调 _start_recording_locked
_lock = threading.RLock()

# ★ 2026-10-25（#4）：只保护 `cv2.VideoWriter` 的 create/write/release。
#   为什么要单独一把锁：写盘（每帧 5~15ms）必须挪到 `_lock` **外面**，
#   否则录制时 `/upload` 被堵 → 手机端 RTT 升高 → ABR 误判拥塞降码率 → 越录越糊。
#   而"锁外写"又要求释放 writer 时不能和正在写的线程撞车，所以用这把小锁串行化。
_writer_lock = threading.Lock()

_recording = False
_recording_id = None
_video_writer = None
_out_path = None
_out_size = None           # (w, h)，后续帧尺寸不一致时统一缩放
_rec_start = 0.0           # 录制开始（monotonic）
_last_frame_ts = 0.0       # 最后一帧到达时间（monotonic）

_arrivals = deque(maxlen=120)    # 帧到达时间戳，仅用于诊断实测帧率
_frame_queue = deque()           # (时间轴时刻, bgr 帧)，按顺序等待铺进时间轴
_current_frame = None            # 时间轴上"当前这一时刻"应该显示的帧
_queue_dropped = 0               # 因队列满而丢掉的帧数（诊断用）
_popped_count = 0                # 已从队列取出并铺进时间轴的帧数（诊断用）
_ts_origin_phone = None          # 手机端 X-Capture-Ts 的基准（第一帧）
_ts_origin_pc = 0.0              # 上面那个基准对应的本机时刻
_last_enqueued_ts = -1.0         # 已入队帧的最大时间轴时刻，保证单调递增

_frame_count = 0           # 收到的帧数
_written_count = 0         # 实际写入视频的帧数
_measured_fps = 0.0        # 实测输入帧率（诊断用）
_active_client = None

_recorded_files = []
_size_change_count = 0     # 连续收到与当前 mp4 不同尺寸的帧数（手机端切画质档→分段重录）

# ══════════════════════════════════════════════════════════════════
# 【#22 修复，2026-10-25】这一段录制到底在录什么 + 计数器归零入口
# ──────────────────────────────────────────────────────────────────
#   None     = 没在录
#   "phone"  = 录手机上传的画面帧（原始投屏链路；cv2.VideoWriter + 60fps 节拍器）
#   "scrcpy" = 录 PC 端 scrcpy 那扇窗口（ffmpeg gdigrab）
#
# 为什么必须有显式状态：以前 `/record/start` 和 `/record/stop` **各自**再调一次
# `_discard_video()` 重新判断链路。链路在录制中途被手机改掉（原始 → scrcpy 热切换）
# 就会出现"开始录的是手机帧、停止却去停 scrcpy 进程"——scrcpy 进程留着、手机那段
# mp4 没写 moov（打不开）。现在开始/停止都读同一个 `_rec_mode`。
_rec_mode = None


def _reset_rec_stats_locked():
    """把"这一段录制"的所有计数器归零（调用方持 `_lock`）。

    ⚠️⚠️ #22 的真因（用户原话「只录 6s 却显示 3000+s」）：
       以前只有 `_start_recording_locked()` 里重置这些值，而**scrcpy 窗口录制分支
       根本不走它** —— 它只置 `_recording = True`。于是 `/status` 里
       `"elapsed": round(time.monotonic() - _rec_start, 1) if _recording else 0`
       读到的是**上一段原始投屏录制**留下的锚点：隔了几十分钟再点录制，
       第一次刷新就是 3000+s；`received/written/measured_fps` 同样是上一段的残留。
    所以：**两条录制分支（手机帧 / scrcpy 窗口）开始前都必须调这个函数。**
    """
    global _frame_count, _written_count, _measured_fps, _current_frame
    global _queue_dropped, _popped_count, _ts_origin_phone, _ts_origin_pc
    global _last_enqueued_ts, _rec_start, _last_frame_ts, _size_change_count
    global _input_rx_ts
    _frame_count = 0
    _written_count = 0
    _measured_fps = 0.0
    _current_frame = None
    _queue_dropped = 0
    _popped_count = 0
    _size_change_count = 0
    _ts_origin_phone = None
    _ts_origin_pc = 0.0
    _last_enqueued_ts = -1.0
    _arrivals.clear()
    _frame_queue.clear()
    _input_rx_ts = 0.0
    _rec_start = time.monotonic()
    _last_frame_ts = _rec_start


# 最近一次**真画面帧**被接收的时刻（monotonic，仅 /upload 的收帧分支写）。
# ⚠️ 为什么不复用 `_live_ts`：`_set_live_placeholder()`（仅音频占位图）也会写
#    `_live_ts`，用它判断"还有没有帧在来"会把一张静态占位图当成活画面；
#    也不复用 audio-chain 的 `_frame_rx_ts`（那是他们 #7 清帧的闸门，各管各的）。
_input_rx_ts = 0.0


def _effective_input_fps():
    """当前**真实**的输入帧率 —— 画面停了就必须是 0。

    ⚠️ #22「帧率没清空」：以前是 `("measured_fps": _measured_fps or _live_fps)`，
       而 `_live_fps` 是 1 秒窗口算出来的值，**画面停掉后永不复位**（
       `_update_live` 不再被调用，没有新样本去覆盖它）。所以"停掉投屏/切 scrcpy"
       之后 `/status` 永远显示最后那个帧率。现在按"最近有没有真帧进来"归零。
    """
    try:
        with _lock:
            ts = _input_rx_ts
            measured = _measured_fps
    except Exception:
        return 0.0
    if not ts or (time.monotonic() - ts) > 2.0:
        return 0.0
    return measured or 0.0


# ── 反向控制：PC→手机命令队列（搭 /upload、/audio 响应的顺风车下发，延迟≤一帧）──
_ctrl_lock = threading.Lock()
_remote_cmds = []          # 待下发命令
_remote_cmd_id = 0
_ctrl_ready = False        # 手机端无障碍+悬浮窗就绪（来自上传请求头 X-Ctrl）


def _drain_remote_cmds():
    global _remote_cmds
    with _ctrl_lock:
        cmds = _remote_cmds
        _remote_cmds = []
    return cmds

# ── 实时画面（给电脑上"看手机屏幕"用的）──────────────────
# 直接把收到的原始 JPEG 字节存下来推给浏览器：零解码、零重编码，
# 显示实时画面几乎不增加任何开销。
LIVE_FPS = 60             # /stream 检查新帧的频率上限（只是循环频率，没新帧不会真推）
_LIVE_POLL_SEC = 0.001     # /stream 事件驱动轮询粒度（1ms）。见 gen() 里 v3 的注释：
                         # Windows 上 cond.wait 不吃 timeBeginPeriod，只能短轮询。
MAX_LIVE_CLIENTS = 4      # 同时在看的浏览器上限，防止把 CPU 拖垮
# 超过这么久没有新帧就重发一次上一帧，防止流被中间层掐断。
# 2026-10-18 P0-1：3.0 → 1.0。事件驱动后"没新帧"的间隔本来就会被 wait(timeout)
# 兜住，1s 的重发既足够让中间层不断流，又不会在真的掉帧时把延迟拖到 3 秒。
LIVE_KEEPALIVE_SEC = 1.0


# ⚠️⚠️ 必须把 Windows 定时器精度提到 1ms（2026-10-18 找到的帧率杀手）
#
# 【症状】投屏只有 18~32fps，而服务端解码明明有 87fps、手机端产 60fps。
#
# 【根因】/stream 的循环靠 `time.sleep(1.0/LIVE_FPS)` 定节奏（1/60 = 16.67ms）。
#   Windows 默认定时器精度是 **15.6ms**，`sleep(16.67ms)` 会被**向上量化到 31.2ms**
#   —— 实测 2 秒只循环 65 次（32Hz），sleep 平均耗时 31.24ms。
#   于是 /stream 的输出被钉死在 ~32fps 以下，再叠加网络/解码耗时只剩 18fps。
#
# 【为什么窗口侧没这个问题、服务端却有】live_window.py 里早就调了
#   `winmm.timeBeginPeriod(1)`（它的注释也记着同一个坑），但**服务端这个进程
#   从来没调过** —— 两处各是一个进程，各要自己调一次。这就是"现在的帧率
#   低于最一开始"的直接原因：早期版本没引入这个 sleep 循环，后来加的。
#
# 【修法】进程启动时 timeBeginPeriod(1)，退出时 timeEndPeriod(1) 还回去
#   （不还会让整机定时器精度一直被我们占着，耗电、影响别的程序）。
_WINMM_TIMER_ON = False


def _raise_timer_resolution():
    """把本进程的定时器精度提到 1ms（Windows 专用，其它平台直接跳过）。"""
    global _WINMM_TIMER_ON
    if _WINMM_TIMER_ON or os.name != "nt":
        return
    try:
        import ctypes
        # 1 = 1ms 精度。返回 0 表示成功。
        if ctypes.windll.winmm.timeBeginPeriod(1) == 0:
            _WINMM_TIMER_ON = True
            print("[定时器] timeBeginPeriod(1) 生效（/stream 可跑满 60Hz）")
        else:
            print("[定时器] timeBeginPeriod(1) 调用被拒，帧率可能受限于 15.6ms 粒度")
    except Exception as e:
        print(f"[定时器] 提升精度失败: {e}")


def _restore_timer_resolution():
    """还回定时器精度（退出时调用，别影响系统其它程序）。"""
    global _WINMM_TIMER_ON
    if not _WINMM_TIMER_ON or os.name != "nt":
        return
    try:
        import ctypes
        ctypes.windll.winmm.timeEndPeriod(1)
        _WINMM_TIMER_ON = False
    except Exception:
        pass


# 投屏开始时自动弹出"手机屏幕"窗口（要关掉就设 PHONEHUB_LIVE_WINDOW=0）
LIVE_AUTO_OPEN = os.environ.get("PHONEHUB_LIVE_WINDOW", "1") != "0"
_live_window_proc = None

# 开窗的并发锁：画面帧/音频是**多线程**并发打进来的（Flask threaded=True），
# 而 subprocess.Popen 本身要几十毫秒；没有锁时一波并发请求会各开一个窗口。
_live_open_lock = threading.Lock()
# 「本次投屏会话是否已经自动弹过窗」。判据必须是**会话**，不能是"窗口进程是否还活着"：
# 窗口被用户关掉、或子进程意外退出时，按存活判断会导致每来一帧就再弹一个 → 疯狂重复开窗。
_auto_opened_session = False
_note_last_ts = 0.0
# 手机已经调过 /stop：在收到明确的"开始"信号之前，后面那些尾巴包一律不许再弹窗
_session_stopped = False
SESSION_IDLE_SEC = 5.0      # 超过这么久没有数据，视为上次会话已结束，下次可再自动开窗

# 最近一次上报的投屏模式：0=音视频 1=仅音频 2=仅画面（/start /mode /audio_start 时更新）。
# 「手机屏幕」窗口的键盘转发按它决定要不要启用 —— 仅音频模式下没有画面，
# 手机端通常也没有可聚焦的输入场景，转发按键没有意义（2026-10-05 加）。
_mirror_mode = "0"


def _kill_stale_live_windows():
    """收掉**不属于本进程**的孤儿「手机屏幕」窗口。

    ⚠️ 为什么必须有这个（2026-10-07 实测踩到）：
    窗口是独立进程，桌面 app 被强杀 / 崩溃 / 由外部工具拉起又结束时，
    它不会跟着退出，就成了孤儿。下次启动再开一个新窗口 → **两个窗口同时存在**，
    两个都从 5423 拉 `/audio_stream`、都往同一个声卡放同一路声音 ——
    两份音频错位叠加，听感正是用户报的「小块卡顿 + 刺啦刺啦」，
    而且很容易被误判成"音频优化改坏了"。

    用 psutil 按命令行特征扫（不要用 wmic，本机在黑名单里）。
    """
    try:
        import psutil
    except Exception:
        return 0
    me = os.getpid()
    killed = 0
    for p in psutil.process_iter(["pid", "cmdline"]):
        try:
            if p.pid == me:
                continue
            cl = p.info.get("cmdline") or []
            # ⚠️ 判据必须收紧成"某个参数**以** live_window.py 结尾"。
            # 只判 "包含这个子串" 会误伤：任何命令行里提到过这个文件名的进程
            # （比如 `python -c "…live_window.py…"` 的调试脚本）都会被 kill。
            # 这个函数是**真的会杀进程**的，宁可漏判也不能误杀。
            if any(str(a).replace("\\", "/").endswith("live_window.py") for a in cl):
                p.kill()
                killed += 1
        except Exception:
            pass          # 进程可能刚好退出 / 没权限看命令行
    if killed:
        print("[实时] 清掉了 %d 个孤儿「手机屏幕」窗口（避免多路音频叠加）" % killed)
    return killed


def _open_live_window(force=False):
    """弹出独立的"手机屏幕"窗口。

    自动路径（投屏开始时）每次会话只弹一次；force=True 是用户在桌面 app 里
    显式点「打开手机屏幕」时用的，忽略 PHONEHUB_LIVE_WINDOW 开关。
    """
    global _live_window_proc, _auto_opened_session
    with _live_open_lock:
        if _live_window_proc is not None and _live_window_proc.poll() is None:
            _auto_opened_session = True
            print("[实时] 窗口已开着（pid %s），跳过" % getattr(_live_window_proc, "pid", "?"))
            return                      # 窗口已经开着，不要重复弹
        if not LIVE_AUTO_OPEN and not force:
            print("[实时] 跳过开窗：LIVE_AUTO_OPEN=0 且不是用户手动打开")
            return
        # 2026-10-23：把"为什么没弹出来"说清楚。以前这里全是静默 return，
        # 用户只能看到"一直打不开"，日志里一个字都没有。
        print("[实时] 准备开窗（force=%s，上一个进程 poll=%s）"
              % (force, None if _live_window_proc is None else _live_window_proc.poll()))

        script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "live_window.py")
        if not os.path.exists(script):
            return

        # 要新开窗口了 → 先把上次遗留的孤儿窗口收掉（见 _kill_stale_live_windows 的说明）
        _kill_stale_live_windows()

        # 解释器统一从 toolpaths 取（pythonw 不闪黑框）。
        # 以前是就地改 sys.executable —— 效果一样，但现在有了统一入口，
        # 以后要换成内置便携 Python 只改 toolpaths 一处。
        try:
            from toolpaths import pythonw as _pythonw
            exe = _pythonw()
        except Exception:
            exe = sys.executable
            # 优先用 pythonw：不闪一个黑色控制台窗口
            if exe.lower().endswith("python.exe"):
                pw = exe[:-len("python.exe")] + "pythonw.exe"
                if os.path.exists(pw):
                    exe = pw

        # 把令牌直接递给子进程：窗口自己读 settings.json 有可能与当前进程拿到的
        # 令牌不是同一份（改过令牌但没落盘/缓存未刷新），那样窗口会一直显示
        # "PC 服务未连接"（其实是 /stream 被 401 拒了）。
        env = os.environ.copy()
        env["PHONEHUB_MIRROR_TOKEN"] = get_secret_token()
        env["PHONEHUB_MIRROR_PORT"] = str(PORT)
        # ★ 2026-10-23：子进程曾经因为「没有任何可用临时目录」
        #   （tempfile.gettempdir() 抛 FileNotFoundError）在启动 1 秒内就 exit code 1，
        #   表现就是「手机屏幕窗口一直打不开」。这里给子进程钉一个**确定存在且可写**的
        #   TEMP，父进程那条链上无论怎么变都影响不到它。
        try:
            # ⚠️ 必须放**工程内**：受限沙箱下用户目录不可写（WinError 5）。
            _t = os.path.join(os.path.dirname(os.path.abspath(__file__)), ".cache", "tmp")
            os.makedirs(_t, exist_ok=True)
            env["TEMP"] = _t
            env["TMP"] = _t
            env["TMPDIR"] = _t
        except Exception:
            pass

        # 中文路径下 Qt 按 ANSI 推不出插件目录 → pythonw 起 live_window 直接报
        # "no Qt platform plugin could be initialized"。这里在父进程就把插件路径递过去。
        try:
            import PyQt5 as _pyqt5
            _qroot = os.path.join(os.path.dirname(os.path.abspath(_pyqt5.__file__)),
                                  "Qt5", "plugins")
            _qplat = os.path.join(_qroot, "platforms")
            if os.path.isdir(_qplat):
                env["QT_QPA_PLATFORM_PLUGIN_PATH"] = _qplat
                env.setdefault("QT_PLUGIN_PATH", _qroot)
        except Exception:
            pass

        # scrcpy 由 live_window 拉起时靠 PATH / ADB 环境变量找 adb；把工程内 adb 递给它，
        # 避免「adb not found」导致 scrcpy 起不来。
        try:
            from toolpaths import ADB as _ADB
            if _ADB and os.path.exists(_ADB):
                env["ADB"] = _ADB
                _adir = os.path.dirname(_ADB)
                env["PATH"] = _adir + os.pathsep + env.get("PATH", "")
        except Exception:
            pass

        try:
            flags = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
            # 2026-10-23：子进程的 stderr 以前是直接丢掉的（pythonw 没有控制台），
            # 窗口一崩就完全没线索。现在落盘到 ~/PhoneHub/data/live_window.log。
            try:
                # ⚠️ 2026-10-23：并进**原有**的 ~/PhoneHub/live_window.log。
                #   那个文件从 2026-10-22 起就由 live_window._log() 在写（带分阶段打点
                #   「进程优先级 / 开始初始化 Qt / QApplication 就绪 / 窗口对象已创建」），
                #   我再另开 data/live_window.log 会把同一个故障拆成两半，查起来更费劲。
                _logdir = os.path.join(os.path.expanduser("~"), "PhoneHub")
                os.makedirs(_logdir, exist_ok=True)
                _lf = open(os.path.join(_logdir, "live_window.log"), "a",
                           encoding="utf-8", errors="replace")
            except Exception:
                _lf = subprocess.DEVNULL
            _live_window_proc = subprocess.Popen(
                [exe, script, str(PORT)], creationflags=flags, env=env,
                stdout=_lf, stderr=subprocess.STDOUT)
            _auto_opened_session = True
            print('[实时] 已自动打开"手机屏幕"窗口（pid %s, exe=%s）'
                  % (getattr(_live_window_proc, "pid", "?"), exe))

            # 起来 1.5 秒后回头看一眼：真崩了就把退出码打出来，别让人干等。
            def _check(proc=_live_window_proc):
                try:
                    time.sleep(1.5)
                    code = proc.poll()
                    if code is not None:
                        print("[实时] 窗口进程已退出（code=%s），详见 ~/PhoneHub/data/live_window.log"
                              % code)
                except Exception:
                    pass
            threading.Thread(target=_check, daemon=True).start()
        except Exception as e:
            print(f"[实时] 自动打开窗口失败: {e}")


def _note_client(ip=None, explicit_start=False):
    """标记"有手机正在推流"，并在**本次会话第一次**收到数据时自动弹出「手机屏幕」窗口。

    画面、音频、模式通知任意一路到达都算一次会话开始（"仅音频"模式没有画面帧，
    只靠 /upload 判断会既不弹窗、/status 也一直显示"投屏手机 无"）。

    本函数每帧、每块音频都会调用（每秒几十次），所以判断必须严格：
      · 同一会话内直接返回，绝不再开窗；
      · **手机点了停止之后**到达的"尾巴包"（最后一帧、最后一块音频、stop 之后才跑到的请求）
        绝不能开窗 —— 这就是"点了停止，投屏窗口又冒出来"的原因，靠 _session_stopped 挡住；
      · 只有「明确的开始信号」（/start、/mode、/audio_start，explicit_start=True）
        或「静默超过 SESSION_IDLE_SEC 之后又来数据」才算新会话，才允许再自动弹一次。

    explicit_start 不会在会话中途（例如改画质发 /mode）重复触发开窗：那种情况既不 idle
    也没有 stop 过，会被判成"同一会话"，直接返回。
    """
    global _active_client, _auto_opened_session, _note_last_ts, _session_stopped
    now = time.monotonic()
    idle = (now - _note_last_ts) > SESSION_IDLE_SEC
    _note_last_ts = now
    if ip:
        _active_client = ip

    if explicit_start and _session_stopped:
        new_session = True              # 停止之后手机又明确开始了一路 → 新会话
    elif idle and not _session_stopped:
        new_session = True              # 静默超时后又来数据（手机被杀没来得及 /stop）
    else:
        new_session = False             # 同一会话内 / 停止后的尾巴包 → 绝不开窗

    if not new_session:
        # ★ 2026-10-23 用户实测：「手机都点开始投屏了，电脑端窗口依然不弹」。
        # 真因：手机在**持续发帧**，_note_last_ts 每 30ms 被刷新 → idle 永远为假；
        # 而 _session_stopped 又是 False（上一次窗口是被手动关掉/进程退出的，没走 /stop），
        # 于是每次都被判成"同一会话"直接 return，窗口永远不弹。
        # 兜底：只要**没有活着的窗口进程**、且手机没说过"停止"，就补开一次。
        # _session_stopped 必须保留 —— 否则点了「停止投屏」之后飞来的尾巴包
        # 又会把窗口拉起来（这个 bug 以前报过）。
        # ⚠️ 每帧都会走到这里，必须限流：窗口要是自己起不来（比如 live_window.py 崩了），
        #    不能每 30ms 就 spawn 一次，否则进程风暴。用函数属性记时刻，5 秒最多试一次。
        # ⚠️ 只有**手机明确说"开始"**（/start、/mode、/audio_start，即 explicit_start）
        #    才允许补开窗口。普通画面帧 / 音频块一秒几十个，绝不能让它们触发 spawn——
        #    否则窗口万一起不来，就会变成"每 5 秒拉起一次、拉起又立刻退"的抖动，
        #    日志里刷满「已自动打开手机屏幕窗口」，scrcpy 也跟着反复重启（2026-10-23 实测）。
        if explicit_start and not _session_stopped:
            # ★ P1-2（审核确认）：注释里写"5 秒最多试一次"，代码里却没有限流 ——
            #   手机每次切清晰度/音质/模式/链路都会打 /mode，窗口一旦起不来
            #   （历史上多次）就会变成"每次 spawn 一个窗口进程 + 一遍 psutil 全进程扫描"
            #   的 spawn 风暴，日志刷屏、scrcpy 跟着反复重启。
            _now2 = time.monotonic()
            if _now2 - getattr(_note_client, "_last_spawn_try", 0.0) >= 5.0:
                try:
                    if _live_window_proc is None or _live_window_proc.poll() is not None:
                        _note_client._last_spawn_try = _now2
                        _open_live_window()
                except Exception:
                    pass
        return
    _session_stopped = False
    _auto_opened_session = False        # 新会话：允许再自动弹一次
    _open_live_window()

_live_lock = threading.Lock()
# ⛔ 2026-10-23（用户拍板）：画面全部交给电脑端的 scrcpy，自研视频链路停用。
#   True  → 手机端发来的任何画面帧一律丢弃（204），服务端不跑 H.264 解码、
#           不写 _live_jpeg、不合成瓦片；音频链路（/audio*、/record*）完全不受影响。
#   False → 恢复旧行为（自研 MJPEG/H.264 投屏），仅排障时用。
SCRCPY_ONLY = True
# ★ 2026-10-24（用户要求的两级回退）：默认画面走 scrcpy（丢弃手机画面帧）；
#   但当 live_window 探测到 **adb/scrcpy 实在连不上** 时，会 POST /fallback?on=1，
#   把这里切成 True —— 服务端恢复接收手机画面（H.264/JPEG → 解码 → _live_jpeg），
#   也就是**最开始那套自研投屏**。手机端同时被要求恢复画面采集（mirror_video）。
_selfbuilt_video = False


def set_selfbuilt_video(on):
    """切"自研视频回退"开关（True = 收手机画面帧，走老链路）。"""
    global _selfbuilt_video
    _selfbuilt_video = bool(on)
    print("[投屏] 自研视频回退 =", _selfbuilt_video)


# ★ 2026-10-24（用户要求）：手机当前走哪条**链路**，与"模式"正交。
#   True  = 原始投屏链路（手机采集画面 → /upload，PC 端不该起 scrcpy）
#   False = scrcpy 链路（画面由 PC 端 scrcpy 提供，手机只传音频）
_capture_video = False


def set_capture_video(on):
    global _capture_video
    _capture_video = bool(on)
    print("[投屏] 手机链路 =", "原始投屏(手机采集)" if _capture_video else "scrcpy(电脑采集)")


def is_capture_video():
    return _capture_video


def _discard_video():
    """要不要**丢弃**手机发来的画面帧。

    True  → 画面由 scrcpy 负责，帧直接 204（省 CPU/带宽）
    False → 正常工作：原始投屏链路 / 回退模式，都要真正接收并解码，/stream 才有画面
    """
    if _capture_video:
        return False                 # 原始投屏：手机在传画面，必须收
    return SCRCPY_ONLY and not _selfbuilt_video


# ══════════════════════════════════════════════════════════════════
# 【#21 修复，2026-10-25】链路自愈 ——「手机明明在传帧，却被 204 丢掉」
# ──────────────────────────────────────────────────────────────────
# 原来的判断链：`/upload` → `_discard_video()` → 只看手机上报的 `_capture_video`。
# 于是下面三种情况整场投屏**一帧都收不到**（表现为：录制永远 0 帧、`/stream`
# 只有 keepalive 空转、`/frame.jpg` 一直 204、"画面查看"跟着一起废）：
#   ① 会话开始的前 0.5~2 秒：手机 `notifyPcMode()` 还没到，`_capture_video` 还是
#      上一次 `/stop`（api_stop 里会 set False）留下的 False；
#   ② 手机端 / 老版本 APK 根本没上报链路；
#   ③ `/mode?...&video=1` 因隧道前缀拼错、401、超时失败。
#
# 判据很硬：**能收到非空画面帧，就说明手机确实在采集并上传**（scrcpy 链路下手机
# 不建虚拟屏、不产帧），所以"有帧到达"本身就是最可靠的链路证据。
#
# 但也不能看到 1 帧就翻——「原始 → scrcpy」热切换瞬间还会有在途帧到达。所以：
#   · 同一个 CHAIN_SELFHEAL_WINDOW 窗口内累计 CHAIN_SELFHEAL_FRAMES 帧才算数；
#   · 手机切链路时会立刻拆虚拟屏/编码器，泄漏的在途帧只有个位数，达不到阈值；
#   · 没帧到达时**行为完全不变**（scrcpy 链路依旧 204）。
CHAIN_SELFHEAL_FRAMES = 30
CHAIN_SELFHEAL_WINDOW = 1.5
_chain_probe_lock = threading.Lock()
_chain_probe = {"n": 0, "t0": 0.0}


def _chain_probe_reset():
    """清掉自愈计数（正常收到帧 / 手机明确上报链路时调）。"""
    try:
        with _chain_probe_lock:
            _chain_probe["n"] = 0
            _chain_probe["t0"] = 0.0
    except Exception:
        pass


def _note_video_frame_arrival():
    """一帧真画面到达。返回 True＝应继续按正常链路收帧（含"刚自愈"）。

    调用点只有 `/upload`：只在 `_discard_video()` 为真（即当前判为 scrcpy 链路）
    时才有意义，用来纠正"手机其实正在传画面"这种情况。

    ★ Round2 #1（2026-10-26）：**仅音频模式（mirror_mode=1）不参与自愈**。
      只有音频在被发送时本来就不该有画面；如果这时手机错误地继续发画面，
      我们**不能**因为"收到帧"就把链路判成原始投屏（那会让 live_window 收起 scrcpy、
      状态显示错，把 #1 的真因掩盖掉）。这种情况下按 204 丢弃并计入
      `rx.video_dropped_*`，让 `/status` 留下"手机还在发画面"的铁证。
      真正切回音视频时手机会重新上报 `/mode?video=1`，链路自然恢复。
    """
    global _capture_video
    if str(globals().get("_mirror_mode", "0")) == "1":
        # 仅音频：清掉自愈计数（避免残留到下一次音视频会话），且一律不翻链路
        with _chain_probe_lock:
            _chain_probe["n"] = 0
            _chain_probe["t0"] = 0.0
        return False
    now = time.monotonic()
    with _chain_probe_lock:
        if _chain_probe["n"] == 0 or now - _chain_probe["t0"] > CHAIN_SELFHEAL_WINDOW:
            _chain_probe["n"] = 0
            _chain_probe["t0"] = now
        _chain_probe["n"] += 1
        n = _chain_probe["n"]
    if n < CHAIN_SELFHEAL_FRAMES:
        return False
    with _chain_probe_lock:
        _chain_probe["n"] = 0
        _chain_probe["t0"] = 0.0
    _capture_video = True
    print("[投屏] 检测到手机正在上传画面帧（%.1fs 内 ≥%d 帧）→ 链路自愈为"
          "『原始投屏』（capture_video=True）；此前被 204 丢掉的首帧已开始接收"
          % (CHAIN_SELFHEAL_WINDOW, CHAIN_SELFHEAL_FRAMES))
    return True

_live_jpeg = None         # 最新一帧的原始 JPEG 字节（整帧路径）
_live_w = 0
_live_h = 0
_live_bytes = 0
_live_ts = 0.0
# ★ 2026-10-25（audio-chain / 问题#7）：**真实画面帧**最后一次到达的时刻。
#   与 `_live_ts` 分开记：`_set_live_placeholder()`（仅音频占位图）会写 `_live_ts`，
#   但那是我们自己的图，不是手机发来的帧。判断"手机还在不在发帧"必须用这个，
#   `/clear_frame` 的清帧前置条件就是它静默 ≥ min_silence（默认 0.3s）。
_frame_rx_ts = 0.0
_live_clients = 0
# ★ 2026-10-24：/stream 会话存活表（会话 id → 最近一次写入时刻）。
#   为什么不用"进入 +1 / 退出 -1"：客户端被 kill / 断网时生成器的 finally 不执行，
#   计数只增不减（实测开关几次窗口就永久卡在 4，之后所有新连接被拒）。
_live_sessions = {}
_live_session_seq = 0
#: 超过这么久没写过任何数据 → 判定死连接，从计数里剔除
LIVE_SESSION_TTL = 8.0


# ── 会话代次（P0-1，2026-10-25 审核确认）─────────────────────────
# 手机端的 /stop 与 /mode 是**两个独立线程**发的、没有先后保证；而 /stop 里的
# _finish_recording_locked() 是同步的 wav→mp3 转码（注释自己写 1~3 秒）。
# 于是"快速停止→立刻再启动"会出现：新会话已经写好 capture_video=True，
# 慢收尾醒来又把它冲成 False → 链路判断反了（手机在传画面、PC 却去起 scrcpy），
# 还顺手 kill_live_window() 把新开的窗口杀掉。
# 解决：每次"手机明确开始/停止"都给会话代次 +1，慢收尾据此判断自己是否已被取代。
_session_epoch = 0
_epoch_lock = threading.Lock()


def _bump_epoch():
    global _session_epoch
    try:
        with _epoch_lock:
            _session_epoch += 1
            return _session_epoch
    except Exception:
        return 0


def _epoch_now():
    try:
        with _epoch_lock:
            return _session_epoch
    except Exception:
        return 0


_live_sessions_lock = threading.Lock()


def _live_session_touch(sid):
    """注册 / 每轮心跳都用它（P0-2：缺心跳会让活连接 8 秒后被误判死亡）。"""
    try:
        with _live_sessions_lock:
            _live_sessions[sid] = time.monotonic()
    except Exception:
        pass


def _live_session_drop(sid):
    try:
        with _live_sessions_lock:
            _live_sessions.pop(sid, None)
    except Exception:
        pass


def _live_client_count():
    """当前真实存活的观看端数量（按最近写入时间判定，自动清理死连接）。"""
    now = time.monotonic()
    dead = [k for k, ts in list(_live_sessions.items()) if now - ts > LIVE_SESSION_TTL]
    for k in dead:
        _live_sessions.pop(k, None)
    return len(_live_sessions)
_live_recv_count = 0
_live_count_snapshot = 0
_live_seq = 0               # 每写一帧 +1（单调序号，/stream 的事件驱动靠它判断"来过新帧"）
_live_last_count_ts = 0.0
_live_fps = 0.0

_live_seq = 0                 # 帧序号（单调递增；写入方必须 global 声明）

# 抗抖动缓冲的深度范围（帧）。为什么 2~5：
#   · 最小 2：只垫一拍，延迟 +33ms，正好盖住实测 9.2ms 的抖动；
#   · 最大 5：延迟 +83ms，是"还能接受"的上限；再大就开始糊嘴形不同步了。
JITTER_MIN_FRAMES = 2
JITTER_MAX_FRAMES = 5
JITTER_LATE_STREAK = 3        # 连续这么多次见底就加深 1 帧
JITTER_STABLE_NEED = 40       # 连续这么多次按时吐就减 1 帧

# ── 方案 A：瓦片包**原样转推**，PC 端不合成、不重编码 ──────────────────
# 【为什么】以前瓦片路径每帧都要把合成后的整帧重新 imencode 一遍才能给 /stream 用。
#   实测（真实界面内容，i5-4210U）这笔重编码就是卡顿元凶：
#     540p  整帧仅解码 36ms(27.8fps) → 瓦片+全帧重编码 89ms(11.2fps)   慢 2.5×
#     720p  整帧仅解码 45ms(22.4fps) → 瓦片+全帧重编码 122ms( 8.2fps)   慢 2.7×
#     1080p 整帧仅解码 131ms(7.6fps) → 瓦片+全帧重编码 312ms( 3.2fps)   慢 2.4×
#   现在改为：把手机发来的**瓦片包原样**放进 _live_tiles，由「手机屏幕」窗口自己贴图。
#   → PC 端每帧只剩一次「拆包」（几百字节的头解析），没有解码也没有编码。
#
# 数据结构：一个"瓦片包"=
#   {"header": X-Tiles 原始头字符串, "body": bytes, "seq": n, "w": fw, "h": fh}
# 窗口侧拿到底图基线 + 后续增量包，自己维护帧缓冲（见 live_window.py）。
_live_tiles = None        # 最新一个瓦片包（dict），仅瓦片路径使用
_live_is_tiles = False    # 当前 _live_jpeg 是否为"含 X-Tiles 的包"标记（下游据此分流）

# 显示端主动请求整帧（方案 A 需要）。窗口的缩尺基线会因"窗口缩放/刚打开"而作废，
# 那时它贴不了瓦片，必须让手机重发一张整帧 —— 否则画面会永久卡住。
# 置位后，下一次瓦片上传返回 409（手机收到就会把 sentFullFrame 清掉、下一帧发整帧）。
_request_full = False


def _set_live_placeholder(text="仅音频模式 · 无画面"):
    """把实时画面替换成一张提示图。

    用于「仅音频」模式：手机端不再发送画面，这里把上一次停止时的残留帧换掉，
    电脑端窗口就不会一直显示早就停止的旧画面了。
    """
    global _live_jpeg, _live_bytes, _live_ts, _live_w, _live_h
    try:
        from PIL import ImageDraw, ImageFont
        with _live_lock:
            w, h = _live_w, _live_h
        if w <= 0 or h <= 0:
            w, h = 720, 1280
        img = Image.new("RGB", (w, h), (16, 18, 22))
        d = ImageDraw.Draw(img)
        size = max(int(h * 0.05), 18)
        font = None
        for p in ("C:/Windows/Fonts/msyh.ttc", "C:/Windows/Fonts/simhei.ttf", "arial.ttf"):
            try:
                font = ImageFont.truetype(p, size)
                break
            except Exception:
                font = None
        if font is None:
            font = ImageFont.load_default()
        try:
            box = d.textbbox((0, 0), text, font=font)
            tw, th = box[2] - box[0], box[3] - box[1]
        except Exception:
            tw, th = 0, 0
        d.text(((w - tw) // 2, (h - th) // 2), text, fill=(150, 155, 165), font=font)
        buf = BytesIO()
        img.save(buf, format="JPEG", quality=80)
        jpg = buf.getvalue()
        with _live_lock:
            _live_jpeg = jpg
            _live_w, _live_h = w, h
            _live_bytes = len(jpg)
            _live_ts = time.monotonic()
        print(f"[实时] 已切换为占位画面（{text}） {w}x{h}")
    except Exception as e:
        print(f"[实时] 生成占位画面失败: {e}")
        # 如果生成占位图失败，至少设置一个默认尺寸避免窗口无法连接
        with _live_lock:
            if _live_w <= 0 or _live_h <= 0:
                _live_w, _live_h = 720, 1280


# ══════════════════════════════════════════════════════════════════
# 【Round2 #1 · 2026-10-26】按流分类的**接收**速率（给"仅音频时手机还在发画面"取证）
# ──────────────────────────────────────────────────────────────────
# 用户怀疑：切到「仅音频」后手机仍在采集/上传画面，导致上传网速过大。
# 之前 PC 端没有任何"到底收了多少画面字节"的量化指标 —— 只能靠猜。
#
# 这里在 `/upload` 与 `/audio` 的**最入口**记账（**在 204 丢弃判断之前**！）：
# 被丢弃的帧也要算进去，否则"手机确实在发、只是被我们丢了"这种情况永远看不到证据。
#
# 接口（只加新字段，不动任何既有字段）：
#   /status.rx = {
#     "window_s": 统计窗口秒数,
#     "video_bytes_per_s": 窗口内画面字节/秒,
#     "audio_bytes_per_s": 窗口内音频字节/秒,
#     "video_frames": 窗口内画面批次数,        # H.264 一批 = 一次 POST（含多帧 NAL）
#     "video_frames_total": 进程累计画面请求数,
#     "video_bytes_total": 进程累计画面字节,
#     "audio_bytes_total": 进程累计音频字节,
#     "video_codec": "h264"|"tiles"|"jpeg"|"none"（窗口内最后一帧的类型）,
#     "video_dropped_bytes_per_s": 其中被 204 丢掉的部分,
#     "last_video_age": 距最后一帧画面多少秒（没有帧则 null）,
#     # ── #2（2026-10-26）：desktop/rx_monitor.py 需要的"当前这一帧" ──
#     "last_frame_bytes": 最近一次 /upload 请求体字节数,
#     "last_frame_w"/"last_frame_h": 手机头 X-Frame-W/H 报的编码尺寸,
#     "last_frame_kind": "h264"|"tiles"|"jpeg",
#     "last_frame_age": 距最近一次 /upload 多少秒,
#     "avg_frame_bytes": 进程累计 平均每次上传字节,
#     "last_audio_bytes"/"last_audio_age": 最近一块 PCM 的字节/距今,
#     "video_frames_per_s"/"audio_chunks_per_s": 窗口内每秒批次数,
#     "total_bytes_per_s": 画面+音频 合计速率,
#   }
# 判据（#1）：**仅音频时 video_bytes_per_s 必须是 0**；不为 0 就是 bug 的铁证。
RX_WINDOW_S = 2.0
_rx_lock = threading.Lock()
_rx_video = deque()          # (ts, nbytes, kind)
_rx_audio = deque()          # (ts, nbytes)
_rx_dropped = deque()        # (ts, nbytes)  画面帧但被 204 丢弃的那部分
_rx_tot = {
    "video_frames": 0, "video_bytes": 0,
    "audio_chunks": 0, "audio_bytes": 0,
    "dropped_frames": 0, "dropped_bytes": 0,
    "last_kind": "none", "last_video_ts": 0.0, "first_video_ts": 0.0,
    # ★ 2026-10-26（用户 #2，配套 desktop/rx_monitor.py）：
    #   "当前这一帧有多大"必须由服务端给 —— 客户端从 `/status` 只拿得到速率。
    #   `last_frame_bytes` 是**最近一次 `/upload` 请求体**的字节数（H.264 路径下
    #   一次 POST 可能含多帧 NAL，所以它是"一批"的大小，也是手机真实发出的量）；
    #   `last_frame_w/h` 来自手机头 `X-Frame-W/H`（编码器实际输出尺寸）。
    "last_frame_bytes": 0, "last_frame_w": 0, "last_frame_h": 0,
    "last_frame_kind": "none", "last_frame_ts": 0.0,
    "last_audio_bytes": 0, "last_audio_ts": 0.0,
}


def _rx_note_video(nbytes, kind, w=0, h=0):
    """记一次 `/upload`（画面批次）。**必须在收不收的判断之前调用**。"""
    global _rx_tot
    now = time.monotonic()
    n = int(nbytes or 0)
    with _rx_lock:
        _rx_video.append((now, n, kind))
        _rx_tot["video_frames"] += 1
        _rx_tot["video_bytes"] += n
        _rx_tot["last_kind"] = kind
        _rx_tot["last_video_ts"] = now
        _rx_tot["last_frame_bytes"] = n
        _rx_tot["last_frame_kind"] = kind
        _rx_tot["last_frame_ts"] = now
        try:
            if int(w or 0) > 0 and int(h or 0) > 0:
                _rx_tot["last_frame_w"] = int(w)
                _rx_tot["last_frame_h"] = int(h)
        except Exception:
            pass
        if not _rx_tot["first_video_ts"]:
            _rx_tot["first_video_ts"] = now


def _rx_note_video_dropped(nbytes):
    """这一帧画面被 204 丢掉了（scrcpy 链路）→ 单独记一笔。"""
    global _rx_tot
    now = time.monotonic()
    n = int(nbytes or 0)
    with _rx_lock:
        _rx_dropped.append((now, n))
        _rx_tot["dropped_frames"] += 1
        _rx_tot["dropped_bytes"] += n


def _rx_note_audio(nbytes):
    """记一块 `/audio` PCM。"""
    global _rx_tot
    now = time.monotonic()
    n = int(nbytes or 0)
    with _rx_lock:
        _rx_audio.append((now, n))
        _rx_tot["audio_chunks"] += 1
        _rx_tot["audio_bytes"] += n
        _rx_tot["last_audio_bytes"] = n
        _rx_tot["last_audio_ts"] = now


def _rx_snapshot():
    """最近 `RX_WINDOW_S` 秒的接收速率（只读；不写任何业务状态）。"""
    now = time.monotonic()
    horizon = now - RX_WINDOW_S
    try:
        with _rx_lock:
            for dq in (_rx_video, _rx_audio, _rx_dropped):
                while dq and dq[0][0] < horizon:
                    dq.popleft()
            v_bytes = sum(e[1] for e in _rx_video)
            v_frames = len(_rx_video)
            v_kind = _rx_video[-1][2] if _rx_video else "none"
            a_bytes = sum(e[1] for e in _rx_audio)
            a_chunks = len(_rx_audio)
            d_bytes = sum(e[1] for e in _rx_dropped)
            d_frames = len(_rx_dropped)
            tot = dict(_rx_tot)
        last_ts = tot.get("last_video_ts") or 0.0
        last_a_ts = tot.get("last_audio_ts") or 0.0
        return {
            "window_s": RX_WINDOW_S,
            "video_bytes_per_s": round(v_bytes / RX_WINDOW_S, 1),
            "audio_bytes_per_s": round(a_bytes / RX_WINDOW_S, 1),
            "video_frames": v_frames,
            "video_frames_per_s": round(v_frames / RX_WINDOW_S, 2),
            "audio_chunks": a_chunks,
            "audio_chunks_per_s": round(a_chunks / RX_WINDOW_S, 2),
            "video_frames_total": tot["video_frames"],
            "video_bytes_total": tot["video_bytes"],
            "audio_chunks_total": tot["audio_chunks"],
            "audio_bytes_total": tot["audio_bytes"],
            "video_codec": v_kind,
            "video_dropped_bytes_per_s": round(d_bytes / RX_WINDOW_S, 1),
            "video_dropped_frames": d_frames,
            "video_dropped_frames_total": tot["dropped_frames"],
            "last_video_age": (round(now - last_ts, 2) if last_ts else None),
            # ★ #2（2026-10-26）：给 desktop/rx_monitor.py 用的"当前这一帧"信息
            "last_frame_bytes": tot.get("last_frame_bytes", 0),
            "last_frame_kind": tot.get("last_frame_kind", "none"),
            "last_frame_w": tot.get("last_frame_w", 0),
            "last_frame_h": tot.get("last_frame_h", 0),
            "last_frame_age": (round(now - (tot.get("last_frame_ts") or 0), 2)
                               if tot.get("last_frame_ts") else None),
            "avg_frame_bytes": (int(tot["video_bytes"] / tot["video_frames"])
                                if tot["video_frames"] else 0),
            "last_audio_bytes": tot.get("last_audio_bytes", 0),
            "last_audio_age": (round(now - last_a_ts, 2) if last_a_ts else None),
            "total_bytes_per_s": round((v_bytes + a_bytes) / RX_WINDOW_S, 1),
        }
    except Exception as e:
        return {"error": str(e)}


def _update_live(jpeg_bytes, size):
    """记下最新一帧，供 /stream 和 /frame.jpg 使用（零解码）"""
    global _live_jpeg, _live_w, _live_h, _live_bytes, _live_ts, _live_is_tiles
    global _live_recv_count, _live_count_snapshot, _live_last_count_ts, _live_fps
    global _live_seq, _frame_rx_ts

    now = time.monotonic()
    with _live_lock:
        _live_jpeg = jpeg_bytes
        _live_is_tiles = False          # 这是完整 JPEG
        _live_seq += 1                  # /stream 的事件驱动轮询靠它判断"来过新帧"
        _live_w, _live_h = size
        _live_bytes = len(jpeg_bytes)
        _live_ts = now
        # ★ 2026-10-25（audio-chain / 问题#7）：**真实画面帧**到达时刻。
        #   与 `_live_ts` 的区别：`_set_live_placeholder()`（仅音频占位图）也会写
        #   `_live_ts`，那不是手机发来的帧。"手机还在不在发帧"只能用这个时间戳判，
        #   `/clear_frame` 的前置条件就是它静默 ≥ min_silence。
        _frame_rx_ts = now
        _live_recv_count += 1
        dt = now - _live_last_count_ts
        if dt >= 1.0:
            _live_fps = round((_live_recv_count - _live_count_snapshot) / dt, 1)
            _live_count_snapshot = _live_recv_count
            _live_last_count_ts = now


def _update_live_tiles(header, body, fw, fh):
    """记下最新一个**瓦片包**（方案 A：PC 端不合成、不重编码）。

    与 _update_live 的区别：这里存的是"未拆的增量包"，拆包与贴图都交给
    「手机屏幕」窗口自己做（见 live_window.py 的 _TileAssembler）。
    这样 PC 端每帧没有 imdecode/imencode，卡顿元凶被彻底移除。
    """
    global _live_tiles, _live_is_tiles, _live_w, _live_h, _live_bytes, _live_ts
    global _live_recv_count, _live_count_snapshot, _live_last_count_ts, _live_fps
    global _live_seq, _frame_rx_ts

    now = time.monotonic()
    with _live_lock:
        _live_tiles = {
            "header": header,
            "body": body,
            "seq": _live_recv_count + 1,
            "w": fw,
            "h": fh,
        }
        _live_is_tiles = True
        _live_seq += 1              # 同 _update_live：/stream 轮询的判据
        _live_w, _live_h = fw, fh
        _live_bytes = len(body)
        _live_ts = now
        _frame_rx_ts = now              # 真实帧到达时刻（见 _update_live 的说明）
        _live_recv_count += 1
        dt = now - _live_last_count_ts
        if dt >= 1.0:
            _live_fps = round((_live_recv_count - _live_count_snapshot) / dt, 1)
            _live_count_snapshot = _live_recv_count
            _live_last_count_ts = now


# ── 内部：均需调用方持锁 ────────────────────────────────
def _start_recording_locked(client_ip: str):
    global _recording, _recording_id, _video_writer, _out_path, _out_size
    global _active_client, _rec_mode

    if _video_writer is not None:
        _finish_recording_locked()

    _recording = True
    _recording_id = str(uuid.uuid4())[:8]
    _active_client = client_ip
    _video_writer = None
    _out_path = None
    _out_size = None
    # ★ #22：所有计数器归零 + `_rec_start` 锚点重置统一收口到这里（见函数说明）。
    _reset_rec_stats_locked()
    _rec_mode = "phone"

    print(f"[录制] 开始 #{_recording_id}  ← 客户端 {client_ip}（等 /stop 结束）")

    # 投屏一开始就把"手机屏幕"窗口弹出来（每个服务进程只弹一次）
    _note_client(client_ip)


def _create_writer_locked(frame):
    """第一帧到达时按固定 OUTPUT_FPS 建 VideoWriter（调用方持锁）"""
    global _video_writer, _out_path, _out_size

    if _video_writer is not None:
        return

    h, w = frame.shape[:2]
    _out_size = (w, h)

    ts = datetime.now().strftime("%Y%m%d_%H%M%S")
    out_path = os.path.join(OUTPUT_DIR, f"mirror_{ts}.mp4")
    # ★ 建 writer 也放进 _writer_lock：节拍器现在在 _lock 外写盘，
    #   建/写/释放三者必须由同一把锁串行化，否则会往刚被换掉的 writer 上写。
    with _writer_lock:
        writer = cv2.VideoWriter(
            out_path,
            cv2.VideoWriter_fourcc(*"mp4v"),
            OUTPUT_FPS,
            (w, h)
        )
        if not writer.isOpened():
            print("[录制] VideoWriter 打开失败")
            return

        _video_writer = writer
        _out_path = out_path
    print(f"[录制] #{_recording_id} → {out_path}  {w}x{h}@{OUTPUT_FPS}fps（定帧率输出）")


def _finish_recording_locked():
    """收尾并落盘（调用方持锁）。
    【顺序极重要】必须先毫秒级释放视频，再做音频收尾（wav+ffmpeg 转 mp3 约 1~3 秒）。
    若先做音频收尾，节拍器会被 _lock 挡住写不出槽位，视频比真实墙钟时长短 →
    播放快放 → 音画渐进不同步（实测一次丢 2.15s）。
    音频收尾仍同步做（保证「先停视频再收音频」的顺序、避免分段/新一轮录音抢用
    _audio_active），但最耗时的 **mp4 合音轨（ffmpeg 可能跑数百秒）丢到后台线程**，
    绝不持 _lock 阻塞节拍器 / 通路上传。"""
    global _recording, _recording_id, _video_writer, _out_path, _out_size
    global _frame_count, _written_count, _current_frame, _audio_last_wav
    global _rec_mode

    if not _recording and _video_writer is None:
        return

    # 1) 先停视频（毫秒级）：节拍器看到 _recording=False 就收工，
    #    之后耗时的音频收尾/合并不会再丢视频槽位。
    _recording = False
    _rec_mode = None            # ★ #22：录制状态与"录的是哪一路"一起收干净
    _current_frame = None
    _frame_queue.clear()
    rec_start = _rec_start
    real_dur = time.monotonic() - rec_start   # 必须在音频收尾前取，否则被 ffmpeg 耗时污染
    dur = real_dur

    # 2) 音频收尾（同步，顺序关键）：取出 wav 文件名与音频锚点后立即清零，
    #    避免泄漏到下一次录制；audio_active 在此被复位，新一段录音的
    #    _open_audio_segment_locked 才能安全地重新打开文件。
    awav = None
    audio_start_ts = 0.0
    with _audio_lock:
        _finish_audio_locked()
        awav = _audio_last_wav
        audio_start_ts = _audio_start_ts
        _audio_last_wav = None

    if _video_writer is None:
        # 一帧都没收到就结束，不留垃圾文件（音频已单独保存为 mp3）
        _recording_id = None
        _out_path = None
        _out_size = None
        return

    # 3) 先取名再释放，顺序反了就永远拿不到文件名
    out_path = _out_path
    filename = os.path.basename(out_path) if out_path else "unknown.mp4"
    frames = _written_count
    got = _frame_count

    # ★ 释放也要进 _writer_lock：节拍器在 _lock 外写盘，release 与 write 撞车
    #   会得到"写已释放的 writer"（崩溃或坏文件）。
    with _writer_lock:
        try:
            _video_writer.release()
        except Exception:
            pass
        _video_writer = None
    _out_path = None
    _out_size = None
    _recording_id = None

    # 4) 元数据入库（快）
    _recorded_files.insert(0, {
        "filename": filename,
        "time": datetime.now().isoformat(),
        "frames": frames,
        "received": got,
        "duration": round(dur, 1),
        "fps": OUTPUT_FPS,
        "measured_fps": (_measured_fps or _live_fps),   # H.264 路径不更新 _arrivals，回落到真实 live fps
        "popped": _popped_count,
        "qdrop": _queue_dropped,
    })
    print(f"[录制] 结束 {filename}：写入 {frames} 帧 / 收到 {got} 帧 / "
          f"铺进时间轴 {_popped_count} 帧 / 队列丢弃 {_queue_dropped} 帧 / "
          f"时长 {dur:.1f}s / {OUTPUT_FPS}fps")

    # 5) 耗时的 mp4 合音轨放后台线程执行，立即释放 _lock。
    #    记录线程引用供 stop_server 退出时收尾。
    if awav:
        t = threading.Thread(target=_merge_audio_into_video,
                             args=(out_path, filename, awav, audio_start_ts, rec_start),
                             daemon=True, name="mirror-finalize")
        t.start()
        _finalizers.append(t)


def _merge_audio_into_video(out_path, filename, awav, audio_start_ts, rec_start):
    """后台线程：把内部录音合并进 mp4，视频流直接 copy、音频转 aac。
    这样最终 mp4 既能看画面、也能听到手机内部声音（另一份纯 mp3 已单独保存）。
    不持 _lock，只读写与本次录制对应的产物文件，互不影响后面的新段。"""
    awav_full = os.path.join(OUTPUT_DIR, awav)
    if not os.path.exists(awav_full):
        return
    v_only = out_path[:-4] + "_v.mp4"

    # 音画对齐（关键）。视频时间轴锚点 = 首帧到达时刻 rec_start；
    # 音频时间轴锚点 = /audio_start 到达时刻 audio_start_ts。
    # 手机先建音频再出首帧，两者相差一个"首帧+音频启动"延迟。
    # ffmpeg 默认把两条流都对齐到 0，这段差就成了音频整体滞后。
    # 按错位方向修正：音频开始得早 → 裁掉音频开头；开始得晚 → 整体推迟音频。
    av_off = audio_start_ts - rec_start
    if av_off < -0.03:
        audio_in = ["-ss", f"{-av_off:.3f}", "-i", awav_full]      # 裁头对齐
    elif av_off > 0.03:
        audio_in = ["-itsoffset", f"{av_off:.3f}", "-i", awav_full]  # 推迟对齐
    else:
        audio_in = ["-i", awav_full]

    try:
        os.replace(out_path, v_only)
        r = subprocess.run(
            [FFMPEG, "-y", "-loglevel", "error",
             "-i", v_only] + audio_in + [
             "-c:v", "copy", "-c:a", "aac", "-b:a", "192k", out_path],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=600)
        if r.returncode == 0 and os.path.exists(out_path):
            try:
                os.remove(v_only)
            except Exception:
                pass
            print(f"[录制] 已把内部录音合并进 {filename}"
                  f"（音画错位校正 {av_off:+.3f}s）")
        else:
            # 合并失败则回退成纯视频，不丢画面
            try:
                os.replace(v_only, out_path)
            except Exception:
                pass
            print(f"[录制] 音轨合并失败，保留纯视频: "
                  f"{r.stderr.decode('utf-8', 'ignore')[:300]}")
    except Exception as e:
        print(f"[录制] 音轨合并异常: {e}")


def _start_recording(client_ip: str):
    with _lock:
        _start_recording_locked(client_ip)


def _finish_recording():
    with _lock:
        _finish_recording_locked()


def _update_measured_fps_locked():
    """用最近 1 秒的到达时间戳算实测输入帧率（仅诊断）"""
    global _measured_fps
    if len(_arrivals) < 2:
        return
    now = time.monotonic()
    recent = [t for t in _arrivals if now - t <= 1.0]
    if len(recent) >= 2:
        _measured_fps = round(len(recent) / (recent[-1] - recent[0]) if recent[-1] > recent[0] else 0.0, 1)


def _pacer():
    """
    节拍器：把每一帧铺到它**真实到达的时刻**上，两帧之间用上一帧重复填满。

    两个要点：

    1. 时间轴用**墙钟锚定**：目标写入帧数 = (now - 录制起点) × OUTPUT_FPS。
       落后了就一次性把欠的帧补齐，**绝不跳帧**。
       （早期版本"落后超过 0.25s 就把时间基准对齐到当前"，等于把欠的帧丢掉，
       录得越久丢得越多，视频时长比真实录制时间短 → 播放时明显快放。）

    2. 帧按**到达时间戳排队**消费，而不是只取"最新一帧"。
       手机是成串发帧的，只取最新会把一串里的中间帧整串丢掉，
       时间轴上的运动就变得一蹦一蹦（卡顿）。
    """
    global _written_count, _current_frame, _popped_count

    while True:
        # 未录制时 50ms 慢轮询省 CPU（原为 1ms 死循环，未录制也每秒约 1000 次抢锁）；
        # 录制中精确睡到下一槽位，时间轴精度不受影响。
        wait = 0.05
        pending = None          # 本轮要写盘的帧（**锁外**写，见下面的说明）
        writer = None
        try:
            with _lock:
                if not _recording or _video_writer is None or _out_size is None:
                    pass            # 保持 50ms 慢轮询
                else:
                    writer = _video_writer
                    pending = []
                    now = time.monotonic()
                    # 逐帧槽推进：第 k 帧代表时刻 _rec_start + k/OUTPUT_FPS。
                    while True:
                        slot_time = _rec_start + _written_count / OUTPUT_FPS
                        if slot_time > now:
                            break

                        # 【关键】每个时间槽最多消费**一帧**，且只在帧"已经到达"时消费。
                        # 之前这里写的是 while 循环，把"所有已到达的帧"一次全吸进来、
                        # 只留最后一帧 —— 于是成串到达的帧会被折叠成一张，中间帧全丢
                        # （实测 88 帧只活了 58 帧）。改成一次一帧后，
                        # 每一帧都能轮到属于自己的槽位，一帧都不会少。
                        # 注意：判据用"帧到达时刻 <= 当前真实时间 now"，而不是 <= slot_time。
                        # 否则当首帧时间戳比 _rec_start 略晚时，帧永远不满足
                        # frame_time <= slot_time（slot_time 卡在 0 不前进），
                        # 导致 _current_frame 始终为 None、一帧都写不出（0 帧死锁）。
                        if _frame_queue and _frame_queue[0][0] <= now:
                            _current_frame = _frame_queue.popleft()[1]
                            _popped_count += 1

                        if _current_frame is None:
                            break

                        frame = _current_frame
                        if (frame.shape[1], frame.shape[0]) != _out_size:
                            frame = cv2.resize(frame, _out_size, interpolation=cv2.INTER_AREA)
                            _current_frame = frame   # 只缩一次，后面复用

                        pending.append(frame)
                        _written_count += 1

                        # ★ P3 复审（audio-chain P1-1）：**一轮最多攒 PACER_WRITE_BATCH 帧**。
                        #   原来只按 MAX_CATCHUP_BURST(600) 断，落后时一轮就要写 600 帧 × 5~15ms
                        #   = 3~9 秒；写盘期间 `_finish_recording_locked()` 是"持 _lock 再等
                        #   _writer_lock"，于是 `/stop`、`/upload` 会被拖住同样久。
                        #   现在每 60 帧（≈1 秒视频）就放一次手，让收尾/上传能插进来。
                        if len(pending) >= PACER_WRITE_BATCH:
                            break
                        if _written_count > 0 and (_written_count % MAX_CATCHUP_BURST) == 0:
                            break   # 极端落后时让出锁，下一轮继续补

                    # 睡到下一槽位；已落后（下一槽已到期）时只让出 1ms，别饿死上传线程
                    next_slot = _rec_start + (_written_count + 1) / OUTPUT_FPS
                    wait = max(0.0, min(next_slot - now, 0.05))
                    if wait <= 0.0:
                        wait = 0.001
            # ══════════════════════════════════════════════════════════════
            # ★★ 2026-10-25（#4 修复）：**写盘必须在 `_lock` 外**。
            #   `cv2.VideoWriter.write()` 每帧 5~15ms（540×1170 mp4v，1080p 更贵），
            #   一轮追赶最多 MAX_CATCHUP_BURST(600) 帧 —— 持锁写就等于把 `/upload`
            #   堵住几百毫秒到几秒。而手机端 `measureRtt()` 量的是**整个 POST 往返**：
            #   RTT EWMA 越过 45ms 阈值 → `maybeAdaptBitrate()` 判"拥塞" → 码率 ×0.8
            #   连降 → 画面越来越糊（"最高画质也糊"的一条真因，实测 60 帧上传耗时
            #   17.5 秒、实测输入帧率只有 4.7fps，全是被录制写盘堵住的）。
            #   现在：锁内只做"取帧 + 计数 + 缩放到输出尺寸"（纯内存操作），
            #   锁外再串行写盘。`_written_count` 已按时间槽推进，时间轴精度不变。
            #   ⚠️ 因此写盘期间帧**已经被计入** written；写失败只记日志不回收计数
            #      （语义：这个时间槽有帧，但落盘丢了 —— 和"落后时补帧"不冲突）。
            if pending:
                with _writer_lock:
                    # ★ P3 复审（audio-chain P2-1）：锁内再确认一次"还是不是那个 writer"。
                    #   `writer` 是锁外拿的局部引用；收尾线程可能在两轮之间已经
                    #   `release()` 并换掉 `_video_writer` —— 这时再 write 就是往
                    #   已释放的 cv2.VideoWriter 上写（崩溃或写坏文件，而 `_written_count`
                    #   已经加过了，表现为"这一段少帧"）。判据用"引用是不是同一个"。
                    if _video_writer is not writer or not _recording:
                        pending = None
                    else:
                        for f in pending:
                            try:
                                writer.write(f)
                            except Exception as e:
                                print(f"[节拍器] 写帧失败（跳过剩余）: {e}")
                                break
            time.sleep(wait)
        except Exception as e:
            print(f"[节拍器] 异常: {e}")


def _watchdog():
    """收尾守卫：长时间无帧 / 超过上限时兜底结束"""
    while True:
        time.sleep(0.5)
        try:
            with _lock:
                if not _recording:
                    continue
                now = time.monotonic()
                if IDLE_STOP_SEC > 0 and now - _last_frame_ts >= IDLE_STOP_SEC:
                    print(f"[录制] {IDLE_STOP_SEC}s 无新帧，自动结束")
                    _finish_recording_locked()
                elif MAX_RECORD_SEC > 0 and now - _rec_start >= MAX_RECORD_SEC:
                    print(f"[录制] 达到上限 {MAX_RECORD_SEC}s，自动结束")
                    _finish_recording_locked()
        except Exception as e:
            print(f"[守卫] 异常: {e}")


_started = False

# 后台「合音轨」线程引用：退服务时 join 等它们落盘，避免退出即泄漏、产物缺 moov。
_finalizers = []


def _drain_finalizers(timeout=15.0):
    """等待所有进行中的 mp4 合音轨线程结束（stop_server / closeEvent 时调用）。"""
    deadline = time.monotonic() + timeout
    while _finalizers:
        t = _finalizers.pop(0)
        t.join(max(0.05, deadline - time.monotonic()))


def _ensure_threads():
    global _started
    if _started:
        return
    _started = True
    # ★ #22：服务启动时清一次产物目录里的裸 .pcm（历史残留，用户明确要求删掉；
    #   产物只留 mp4/wav/mp3）。每次开新音频段前还会再清一次（有 3s 节流，见函数说明）。
    _purge_pcm_artifacts(force=True)
    threading.Thread(target=_pacer, daemon=True).start()
    threading.Thread(target=_watchdog, daemon=True).start()


# ── 内部录音状态 ────────────────────────────────────
# 手机端用 AudioPlaybackCapture 采 PCM 直传，这里**边收边写临时 .pcm 文件**，
# 收尾时再包 wav 头 + ffmpeg 转 mp3。
# 改成落盘而不是攒内存：录很久（用户要求不限时长）也不会把 RAM 撑爆。
# 直传 PCM 而不是 AAC：避免 ADTS 头处理的坑，且无损，最利于验证"声音对不对"。
_audio_lock = threading.Lock()
_audio_f = None              # 打开中的临时 PCM 文件句柄（边收边写）
_audio_pcm_path = ""         # 临时 PCM 文件路径
_audio_active = False
_audio_rate = 48000
_audio_ch = 2
_audio_bits = 16
_audio_chunks = 0
_audio_bytes = 0
_audio_start_ts = 0.0
_audio_files = []
_audio_last_wav = None       # 本次录音落盘的 wav 文件名（供合并进 mp4 用）
_audio_arrivals = []         # (到达时刻, 字节数) 账本：收尾时按时间轴补静音对齐音画

# 实时试听：收到的 PCM 也往这个有界队列里放一份，/audio_stream 边收边推给浏览器。
#
# ⚠️ 2026-10-25（audio-chain / 问题#1）容量 8 → 64 块：
#   8 块×60ms = 480ms，PC 端只要被 H.264 解码/录制抢一下就会满，满的时候
#   `api_audio_chunk` 会**静默丢最旧的一块** —— 丢块 = 波形少一段，客户端听感
#   就是"咔 / 爆破音"（环形缓冲一直是满的，"欠载淡变"那条路救不了它）。
#   64 块×60ms ≈ 3.8s：PC 的一次卡顿变成"晚到"而不是"丢内容"，
#   客户端环形缓冲（3s 容量 + 1.2s 重对齐）完全吃得住。
#   内存代价 64×11520 字节 ≈ 0.7MB，可忽略；真丢了也不再静默（见下面的计数器）。
_audio_stream_q = queue.Queue(maxsize=64)
_audio_stream_dropped = 0    # 队列满时丢掉的最旧块数（>0 说明 PC 端跟不上，诊断用）
_audio_stream_clients = 0    # 正在挂着的试听连接数（上限 4，防线程堆积）
_pc_audio_listening = False  # 手机端正在「收听电脑声音」（与试听互斥，防扬声器啸叫）

# ★ 2026-10-25（audio-chain / 问题#10）**音频源代次**：手机每发一次 /audio_start
#   （= AudioRecord 重建，例如它切模式时重启了采集）就 +1。客户端
#   （live_window.AudioMonitor）轮询 /status 看到它变了就 reprime：清本地缓冲、
#   重新预填充、淡入 —— 避免把"旧尾巴 + 新源的头"拼一起爆音。
#   ⚠️ 只是通知，**绝不因此拆 /audio_stream 连接**（#10 的硬要求是音频通道不重建）。
_audio_gen = 0

#: /audio_stream 消费端的**延迟上界**（块）：队列积压超过这么多块就丢最旧的。
#: 12 块 × 60ms ≈ 0.72s —— 视频是实时的，音频晚超过约 0.7s 就明显音画不同步；
#: 而客户端环形缓冲本身还有 350ms 预填充 + 1.2s 重对齐余量，够用。
AUDIO_STREAM_MAX_LAG = 12

# ffmpeg 查找：**只认工程内自带的这份**（desktop/ffmpeg/bin/ffmpeg.exe，随工程走）。
# 2026-10-10：原来这里还查 PATH 和本机绝对路径 —— 用户换台电脑就得自己装 ffmpeg
# 并配好环境变量，否则 mp3/mp4 静默失败。现在程序已复制进工程，统一走 toolpaths。
_HERE = os.path.dirname(os.path.abspath(__file__))

try:
    from toolpaths import FFMPEG as _FFMPEG_PATH
except Exception:
    try:
        from desktop.toolpaths import FFMPEG as _FFMPEG_PATH
    except Exception:
        _FFMPEG_PATH = None

# toolpaths 找不到时才退回裸 'ffmpeg'（老行为兜底，不至于直接崩）
FFMPEG = _FFMPEG_PATH or "ffmpeg"


def _finish_audio_locked():
    """把临时 PCM 文件包成 wav，再用 ffmpeg 转 mp3（调用方持 _audio_lock）。
    同时把本次 wav 文件名记到 _audio_last_wav，供录制收尾合并进 mp4。"""
    global _audio_active, _audio_bytes, _audio_chunks
    global _audio_f, _audio_pcm_path, _audio_last_wav
    # 【搬过来时修的一个参考工程缺陷】下面要把 _audio_arrivals 置空，
    # 但它没在 global 里声明过 → 整函数里它被当局部变量，第 585 行一读就
    # "local variable referenced before assignment"，导致收尾永远走 except、
    # wav/mp3 都不产出、mp4 也没音轨。补上声明即恢复「音频独立备份 + 合音轨」。
    global _audio_arrivals

    if not _audio_active:
        return
    _audio_active = False

    # 关掉写入中的临时文件
    if _audio_f is not None:
        try:
            _audio_f.close()
        except Exception:
            pass
        _audio_f = None

    pcm = _audio_pcm_path
    _audio_pcm_path = ""
    if not pcm or not os.path.exists(pcm) or _audio_bytes == 0:
        print("[录音] 没有收到任何音频数据，跳过")
        # ★ #22：这条早退路径以前**不删文件** —— 实测产物目录里 4 个 0 字节 .pcm
        #   全是这么来的（开段就建文件，一帧音频都没收到就 stop）。
        _safe_remove_file(pcm)
        return

    bytes_per_sec = _audio_rate * _audio_ch * (_audio_bits // 8)

    ts = datetime.now().strftime("%Y%m%d_%H%M%S")
    wav_path = os.path.join(OUTPUT_DIR, f"audio_{ts}.wav")
    mp3_path = os.path.join(OUTPUT_DIR, f"audio_{ts}.mp3")

    # 1) 临时 PCM → wav（流式；按块到达时间轴补静音）
    #    "仅画面"等模式会暂停发送音频，这里把暂停段按墙钟补成静音，
    #    使音频时间轴与视频一致——切模式前后音画仍然对齐。
    #    每块在墙钟上的位置 ≈ 到达时刻 - 自身时长（块是填满即发，近似实时）。
    dur = 0.0
    try:
        import wave
        arrivals = list(_audio_arrivals)
        _audio_arrivals = []
        if arrivals:
            t0 = arrivals[0][0] - arrivals[0][1] / float(bytes_per_sec)
            last_end = 0.0
            silence_written = 0.0
            with open(pcm, "rb") as fin, wave.open(wav_path, "wb") as w:
                w.setnchannels(_audio_ch)
                w.setsampwidth(_audio_bits // 8)
                w.setframerate(_audio_rate)
                for arrival, nbytes in arrivals:
                    data = fin.read(nbytes)
                    if not data:
                        break
                    start = (arrival - nbytes / float(bytes_per_sec)) - t0
                    if start > last_end + 0.25:
                        # 时间轴缺口（切模式/暂停发送）：按墙钟补静音
                        gap = min(start - last_end, 3600.0)
                        pad = int(gap * bytes_per_sec) // 2 * 2   # 对齐 2 字节样本
                        w.writeframes(b"\x00" * pad)
                        last_end += pad / float(bytes_per_sec)
                        silence_written += gap
                    if start < last_end:
                        start = last_end                        # 网络抖动重叠：顺延拼接
                    w.writeframes(data)
                    last_end = start + nbytes / float(bytes_per_sec)
            dur = last_end
            if silence_written > 0.5:
                print(f"[录音] 检测到发送暂停，已补静音 {silence_written:.1f}s（音画时间轴对齐）")
        else:
            # 无账本（异常情况）：退回流式直拷
            with open(pcm, "rb") as fin, wave.open(wav_path, "wb") as w:
                w.setnchannels(_audio_ch)
                w.setsampwidth(_audio_bits // 8)
                w.setframerate(_audio_rate)
                while True:
                    buf = fin.read(1 << 20)
                    if not buf:
                        break
                    w.writeframes(buf)
            dur = _audio_bytes / float(bytes_per_sec)
    except Exception as e:
        print(f"[录音] 写 wav 失败: {e}")
        # ★ #22：写 wav 抛异常也不能把裸 pcm 留在磁盘上
        _safe_remove_file(pcm)
        return

    # 2) 客观判断"有没有声音"：流式算 RMS 和峰值（同样低内存）
    try:
        rms2, n, peak = 0.0, 0, 0.0
        with open(pcm, "rb") as fin:
            while True:
                buf = fin.read(1 << 20)
                if not buf:
                    break
                arr = np.frombuffer(buf, dtype="<i2").astype(np.float32) / 32768.0
                if arr.size:
                    rms2 += float(np.sum(arr * arr))
                    m = float(np.max(np.abs(arr)))
                    if m > peak:
                        peak = m
                    n += arr.size
        rms = float(np.sqrt(rms2 / n)) if n else 0.0
    except Exception:
        rms, peak = -1.0, -1.0
    verdict = "有声 ✓" if rms > 0.001 else "疑似静音 ✗"

    # 3) wav → mp3（独立保存一份）
    mp3_ok = False
    try:
        r = subprocess.run(
            [FFMPEG, "-y", "-loglevel", "error", "-i", wav_path,
             "-codec:a", "libmp3lame", "-b:a", "192k", mp3_path],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=300,
        )
        mp3_ok = (r.returncode == 0) and os.path.exists(mp3_path)
        if not mp3_ok:
            print(f"[录音] ffmpeg 转 mp3 失败: {r.stderr.decode('utf-8', 'ignore')[:300]}")
    except Exception as e:
        print(f"[录音] 调用 ffmpeg 失败: {e}")

    # 临时 pcm 已转成 wav，删掉（产物目录只留 mp4/wav/mp3 — #22 用户明确要求）
    _safe_remove_file(pcm)

    _audio_last_wav = os.path.basename(wav_path)

    info = {
        "wav": os.path.basename(wav_path),
        "mp3": os.path.basename(mp3_path) if mp3_ok else None,
        "time": datetime.now().isoformat(),
        "duration": round(dur, 2),
        "chunks": _audio_chunks,
        "bytes": _audio_bytes,
        "rms": round(rms, 5),
        "peak": round(peak, 5),
        "verdict": verdict,
    }
    _audio_files.insert(0, info)

    print(f"[录音] 结束 audio_{ts}.wav：时长 {dur:.2f}s / {_audio_rate}Hz "
          f"{_audio_ch}ch / {_audio_bytes} 字节 / {_audio_chunks} 块")
    print(f"[录音] 音量检测：RMS={rms:.5f}  峰值={peak:.5f}  → {verdict}")
    print(f"[录音] mp3: {info['mp3'] or '(转换失败，保留 wav)'}"
          + (f"  {os.path.getsize(mp3_path)} 字节" if mp3_ok else ""))


def _safe_remove_file(path):
    """静默删文件（不存在/占用都不报错）。#22：裸 PCM 一律走这里删。"""
    if not path:
        return
    try:
        os.remove(path)
    except Exception:
        pass


def _audio_tmp_dir():
    """裸 PCM 的临时目录：**优先系统 TEMP**，不可写时回退产物目录。

    ⚠️ #22（2026-10-25，用户原话「为什么还存在 .pcm 这样的文件？删了」）：
       裸 PCM 只是 wav 的中间件，**不该出现在 `desktop/output/` 里**。
       放到 `%TEMP%\\PhoneHub_audio\\` 后，即使进程被强杀，脏文件也不在产物目录、
       用户看不见；而受限沙箱（工作区外不可写）下会自动回退产物目录，
       两条路径都由 `_finish_audio_locked()` 的 finally 保证删除。
    """
    try:
        d = os.path.join(tempfile.gettempdir(), "PhoneHub_audio")
        os.makedirs(d, exist_ok=True)
        probe = os.path.join(d, ".ph_write_probe")
        with open(probe, "wb"):
            pass
        os.remove(probe)
        return d
    except Exception:
        return OUTPUT_DIR


_last_pcm_purge = 0.0


def _purge_pcm_artifacts(force=False):
    """清掉产物目录里所有裸 `.pcm`（历史残留 / 异常退出没删掉的）。

    什么时候调：服务启动时（`_ensure_threads`，force=True）与每次开新音频段前。
    为什么要有它：`_finish_audio_locked()` 只管自己那一段；进程被 kill、
    磁盘满、写 wav 抛异常等情况下会留下孤儿 pcm，靠这里兜底。

    ★ P3 复审（audio-chain P2-2）：开新段时是在**持 `_audio_lock`** 的状态下调用它的，
      而这里是 `listdir + remove`（磁盘 I/O）→ 会短暂顶住 `/audio`。
      所以加一个 3 秒节流：真正需要兜底的是"上一次异常退出留下的孤儿"，
      开段时几乎永远没有文件可删，节流后连 I/O 都省了；启动那次用 force=True 必扫。
    """
    global _last_pcm_purge
    now = time.monotonic()
    if not force and (now - _last_pcm_purge) < 3.0:
        return 0
    _last_pcm_purge = now
    removed = 0
    # ★ Lead 审核（2026-10-26 发现并修）：裸 PCM 现在写到 `_audio_tmp_dir()`
    #   （= %TEMP%\PhoneHub_audio），而这里原来**只扫 OUTPUT_DIR** →
    #   搬到临时目录后的孤儿 .pcm 永远不会被清（实测
    #   `%TEMP%\PhoneHub_audio\audio_20261025_214339.pcm` 0 字节，活过 4 次重启）。
    #   现在两个目录都扫（同一路径只扫一次）。
    try:
        _dirs = []
        for _d in (OUTPUT_DIR, _audio_tmp_dir()):
            try:
                if _d and os.path.isdir(_d) and _d not in _dirs:
                    _dirs.append(_d)
            except Exception:
                pass
        for _d in _dirs:
            for fn in os.listdir(_d):
                if fn.lower().endswith(".pcm"):
                    full = os.path.join(_d, fn)
                    try:
                        os.remove(full)
                        removed += 1
                    except Exception:
                        pass
    except Exception:
        pass
    if removed:
        print("[录音] 已清理 %d 个历史 .pcm 残留（产物只留 mp4/wav/mp3）" % removed)
    return removed


def _open_audio_segment_locked():
    """（调用方持 _audio_lock）开启一段新音频：录音开始 / mp4 分段重录时用。
    锚点 = 现在，与新的视频段时间轴对齐。"""
    global _audio_f, _audio_pcm_path, _audio_active
    global _audio_chunks, _audio_bytes, _audio_start_ts
    global _audio_arrivals, _audio_last_wav
    if _audio_f is not None:
        try:
            _audio_f.close()
        except Exception:
            pass
        _audio_f = None
    # 开新段前先把残留清掉（含上一段异常没删的，以及历史版本留在产物目录的）
    _purge_pcm_artifacts()
    ts = datetime.now().strftime("%Y%m%d_%H%M%S")
    _audio_pcm_path = os.path.join(_audio_tmp_dir(), f"audio_{ts}.pcm")
    try:
        _audio_f = open(_audio_pcm_path, "wb")
    except Exception as e:
        print(f"[录音] 打开临时文件失败: {e}")
        _audio_f = None
    _audio_chunks = 0
    _audio_bytes = 0
    _audio_active = True
    _audio_start_ts = time.monotonic()   # 必须与视频 _rec_start 同钟，才能算音画错位
    _audio_arrivals = []
    _audio_last_wav = None


# ── 路由 ──────────────────────────────────────────────
@app.route("/start", methods=["POST"])
def api_start():
    """手机主动触发录制开始（也可以不发，首帧到达会自动开始）"""
    global _mirror_mode
    _ensure_threads()
    _mirror_mode = str(request.args.get("mode", "0"))
    # 新会话开始：丢掉上一次的底图。否则手机端换分辨率/旋转后，
    # 头几帧瓦片会贴到尺寸不符的旧底图上（虽然 _compose_tiles 会拒绝并回 409，
    # 但主动清掉能让第一次贴图就成功，少一轮往返）。
    _set_base_frame(None)
    _note_client(request.remote_addr, explicit_start=True)
    _start_recording(request.remote_addr)
    return jsonify({"status": "started", "recording_id": _recording_id})


@app.route("/stop", methods=["POST"])
def api_stop():
    """手机点击"停止投屏"时调用（会话结束）。

    注意：这里**不能**把 _note_last_ts 清零或把 _auto_opened_session 置回 False ——
    手机调完 /stop 之后还会有几个在途的请求（最后一帧 /upload、最后一块 /audio）到达，
    那样会被当成"新会话"从而把「手机屏幕」窗口又弹出来（用户明确报过这个问题）。
    改成置 _session_stopped，后续尾巴包一律不开窗，等手机下一次明确的开始信号或静默超时。
    """
    global _active_client, _session_stopped
    _ensure_threads()
    # ★ P0-1：先把"会话已结束"的状态与链路复位做掉（毫秒级），
    #   再去做 1~3 秒的录音收尾 —— 否则收尾期间的新会话会被这里写反。
    my_epoch = _bump_epoch()
    _active_client = None
    _session_stopped = True
    try:
        set_capture_video(False)
    except Exception:
        pass
    try:
        # scrcpy 链路下留着 True 会白烧 CPU 解码画面，
        # 而且 /record/start 会走错分支录出空文件（审核 P1-3）。
        set_selfbuilt_video(False)
    except Exception:
        pass
    with _lock:
        was = _recording
        _finish_recording_locked()
    # 会话结束：释放底图（一张 1080p 底图约 7.5MB，挂着纯浪费），
    # 下次会话必然从整帧重新建底图。
    _set_base_frame(None)
    # 手机点了「停止投屏给电脑」→ 电脑端那块「手机屏幕」预览窗口也应该跟着关掉，
    # 不要留一个停在最后一帧的窗口在那儿（用户明确要求）。
    # 关窗后桌面投屏页的每秒轮询会发现窗口没了并复位自己的按钮状态。
    # ★ P0-1：只有"我仍是最后一个会话"才允许关 scrcpy / 关窗口 ——
    #   否则会杀掉收尾期间新会话刚拉起来的「手机屏幕」窗口（窗口闪一下就没了）。
    if _epoch_now() == my_epoch:
        # 2026-10-24（用户要求）：手机停止投屏 → 电脑端 scrcpy 窗口也要停
        try:
            _close_scrcpy_window()
        except Exception:
            pass
        try:
            kill_live_window()
        except Exception:
            pass
    return jsonify({"stopped": was})


@app.route("/capture", methods=["POST"])
def api_capture():
    """手机上报当前**链路**（2026-10-24，用户要求两条链路正交）。

      on=1 → 原始投屏（手机采集画面上传，PC 端不要起 scrcpy）
      on=0 → scrcpy 链路（画面由 PC 端 scrcpy 提供，手机只传音频）
    """
    on = request.args.get("on", "1") in ("1", "true", "yes", "on")
    set_capture_video(on)
    return jsonify({"ok": True, "capture_video": _capture_video})


@app.route("/live_target", methods=["POST"])
def api_live_target():
    """显示端上报自己的画布尺寸 → 解码输出按这个尺寸缩（2026-10-28）。

    为什么要有它：解码端是 ffmpeg **一次完成「H.264 解码 + MJPEG 编码」**，瓶颈在
    JPEG 编码的像素量；而「手机屏幕」窗口平时只有 ~420×500，全分辨率 JPEG 编完还要在
    窗口里缩掉。实测 888×1920 全分辨率重编码 54.8fps，缩到 720 高后 102.8fps。

    传 0 / 不传 = 恢复全分辨率输出。
    """
    w = request.args.get("w", "0")
    h = request.args.get("h", "0")
    restarted = _apply_live_target(w, h)
    return jsonify({"ok": True, "restarted": bool(restarted),
                    "target": [_live_target_w, _live_target_h],
                    "out": [_live_out_w, _live_out_h]})


@app.route("/fallback", methods=["POST"])
def api_fallback():
    """切换"自研视频回退"开关（2026-10-24）。

    live_window 在 adb/scrcpy 连不上时调用 /fallback?on=1，
    把画面链路切回最开始那套自研投屏；恢复 scrcpy 时再 /fallback?on=0。
    """
    on = request.args.get("on", "1") in ("1", "true", "yes", "on")
    set_selfbuilt_video(on)
    return jsonify({"ok": True, "selfbuilt": _selfbuilt_video})


@app.route("/mode", methods=["POST"])
def api_mode():
    """手机运行中切换投屏模式时调用（0=音视频 1=仅音频 2=仅画面）。

    切到"仅音频"时，手机不再发画面，这里把窗口里残留的旧帧换成"仅音频"占位图，
    不再让电脑端一直显示上一次停止时的画面。
    """
    # P2-1（审核）：取值归一化。下游 live_window 全是 `== "1"` / `in ("0","2")` 的
    # 字符串比较，一个不认识的值会让"媒体面板 / 键盘转发 / 是否起 scrcpy"同时判错，
    # 而且没有任何报错 —— 这里统一收口。
    mode = str(request.args.get("mode", "0")).strip().lower()
    if mode in ("audio_only", "audio"):
        mode = "1"
    elif mode in ("video_only", "video"):
        mode = "2"
    elif mode not in ("0", "1", "2"):
        mode = "0"
    global _mirror_mode
    _mirror_mode = mode
    # P0-1：手机明确的"开始一路数据" → 抢一次会话代次（慢收尾据此知道自己已被取代）
    _bump_epoch()
    # 可选：同时上报链路（video=1 原始投屏 / 0 scrcpy）
    _v = request.args.get("video")
    if _v in ("0", "1"):
        set_capture_video(_v == "1")
    if mode in ("1", "audio_only"):
        _set_live_placeholder()
    # 不管哪种模式都算"投屏已开始"：仅音频模式没有画面帧，
    # 以前只有 mode=1 才开窗，实际经常不弹（且 /status 一直显示"投屏手机 无"）
    # explicit_start：这是手机明确的"开始一路数据"，停止之后再来就能重新开窗；
    # 而会话中途改画质也会发 /mode，那种情况前面既不 idle 也没 stop 过，不会重复弹窗。
    _note_client(request.remote_addr, explicit_start=True)
    return jsonify({"ok": True})


@app.route("/pc_audio_listen", methods=["POST"])
def api_pc_audio_listen():
    """手机端正在「收听电脑声音」的开/关上报。

    与试听（/audio_stream）互斥：两者同开会形成 扬声器→拾音→扬声器 的反馈回路。
    手机开始收听时置 1；此后 PC 端再想开试听会被 /audio_stream 以 409 拒绝。
    """
    global _pc_audio_listening
    _pc_audio_listening = request.args.get("on", "0") in ("1", "true")
    print(f"[互斥] 手机端电脑声音收听 = {_pc_audio_listening}")
    return jsonify({"ok": True})


@app.route("/audio_start", methods=["POST"])
def api_audio_start():
    """手机通知：内部录音开始，并告知采样参数"""
    global _audio_rate, _audio_ch, _audio_bits, _audio_active
    global _audio_chunks, _audio_bytes, _audio_start_ts
    global _audio_f, _audio_pcm_path, _audio_last_wav, _audio_arrivals
    global _audio_gen
    rate = int(request.args.get("rate", 48000))
    ch = int(request.args.get("ch", 2))
    bits = int(request.args.get("bits", 16))
    mode = str(request.args.get("mode", "0"))     # 0=音视频 1=仅音频 2=仅画面
    global _mirror_mode
    _mirror_mode = mode
    # 【默认不落盘】只有 PC 端点了「● 开始录制」（_recording 为 True）时才开文件写 PCM；
    # 否则手机推上来的音频只用于实时试听（/audio_stream），不写进 OUTPUT_DIR，
    # 也就不会产生 audio_*.wav/mp3。PC 中途点录制时，由 /record/start 里的
    # _open_audio_segment_locked() 按当前采样参数开一段；会话中途手机改档再发
    # /audio_start 时，若正在录制则按新参数重开一段（与原来行为一致）。
    with _audio_lock:
        _audio_rate, _audio_ch, _audio_bits = rate, ch, bits
        if _recording:
            _open_audio_segment_locked()
            _audio_arrivals = []
        else:
            # 不录制：丢掉上一段可能残留的临时文件状态，仅保留采样参数供 PC 开录时使用
            if _audio_f is not None:
                try:
                    _audio_f.close()
                except Exception:
                    pass
                _audio_f = None
            _audio_pcm_path = ""
            _audio_active = False
            _audio_chunks = 0
            _audio_bytes = 0
            _audio_arrivals = []
            _audio_last_wav = None
    # 仅音频模式：手机不发画面，换成「仅音频」占位图，避免窗口一直显示上一次停止时的旧帧
    if mode in ("1", "audio_only"):
        _set_live_placeholder()
    # 标记会话开始 + 自动开窗（仅音频时 /upload 永远不来，只能靠这里）
    _note_client(request.remote_addr, explicit_start=True)
    # 丢弃上一轮的残留试听数据，避免新一次录音开头播到旧声音
    while not _audio_stream_q.empty():
        try:
            _audio_stream_q.get_nowait()
        except Exception:
            break
    # ★ 2026-10-25（audio-chain / 问题#10）：代次 +1。客户端轮询 /status 看到
    #   `audio.gen` 变了就会 reprime（清本地环形缓冲重预填充 + 淡入），
    #   避免把上面刚清掉的旧尾巴和下面新源的头拼成爆音。
    #   ⚠️ 注意这里是**通知**，不是"重建通道"：/audio_stream 的连接完全不动。
    _audio_gen += 1
    print(f"[录音] 开始 {rate}Hz {ch}ch {bits}bit（AudioPlaybackCapture）"
          f"mode={mode} gen={_audio_gen}")
    return jsonify({"ok": True, "gen": _audio_gen})


@app.route("/audio", methods=["POST"])
def api_audio_chunk():
    """接收一块 PCM（16bit 交错）"""
    global _audio_chunks, _audio_bytes, _audio_f, _audio_arrivals
    data = request.get_data()
    if not data:
        return jsonify({"error": "empty"}), 400
    # ★ Round2 #1（2026-10-26）：音频侧接收速率也要记 —— 和 `rx.video_bytes_per_s`
    #   并排看才能判断"仅音频时是不是只剩音频在跑"。
    _rx_note_audio(len(data))
    # 音频流到达也算会话开始（仅音频模式唯一的心跳）
    _note_client(request.remote_addr)
    with _audio_lock:
        if _audio_active and _audio_f is not None:
            _audio_f.write(data)
            _audio_chunks += 1
            _audio_bytes += len(data)
            _audio_arrivals.append((time.monotonic(), len(data)))
            if _audio_chunks % 25 == 0:
                try:
                    _audio_f.flush()
                except Exception:
                    pass
    # 实时试听：往有界队列放一份。队列满就丢"最旧"的一块、保最新
    # （不影响保存到文件的那份）。容量 64 块见 `_audio_stream_q` 的说明：
    # 从 8 提到 64 之后，PC 端的短促卡顿只会让音频"晚到"而不再"丢内容"。
    # 真丢了也**计数**，不再静默 —— 丢块就是客户端听感上的"咔/爆破音"。
    global _audio_stream_dropped
    try:
        _audio_stream_q.put_nowait(data)
    except queue.Full:
        _audio_stream_dropped += 1
        try:
            _audio_stream_q.get_nowait()
        except Exception:
            pass
        try:
            _audio_stream_q.put_nowait(data)
        except Exception:
            pass
    d = {"ok": True, "bytes": len(data)}
    cmds = _drain_remote_cmds()
    if cmds:
        d["cmds"] = cmds
    return jsonify(d)


@app.route("/audio_stop", methods=["POST"])
def api_audio_stop():
    """单独收尾音频（不等视频停止）"""
    with _audio_lock:
        _finish_audio_locked()
    return jsonify({"ok": True})


@app.route("/audio_stream", methods=["GET"])
def audio_stream():
    """
    实时试听流：把收到的 PCM 边收边推给浏览器。
    直接转发原始 16bit 交错 PCM（48k/立体声），不做任何编码。
    （原本由 /live 预览页用 Web Audio 播放；该页面已移除，本端点仍供
      网页版音频试听与排障使用。）
    【绝不中途补静音】—— 静音字节会插进连续波形里，就是"刺啦"爆音的来源；
    没数据时安静等待（连接保持），录停了也不主动断，下一次录音无缝续上。
    """
    global _audio_stream_clients
    # 互斥：手机端正在收听电脑声音时禁止开试听（两者同开 = 扬声器啸叫）
    if _pc_audio_listening:
        return Response("conflict: 手机端正在收听电脑声音，已禁止开启试听（防啸叫）", status=409)
    with _audio_lock:
        if _audio_stream_clients >= 4:
            return Response("too many listeners", status=503)
        _audio_stream_clients += 1

    def gen():
        global _audio_stream_clients, _audio_stream_dropped
        try:
            while True:
                # ★ 2026-10-25（audio-chain）：**延迟上界**。
                #   队列容量从 8 提到 64 块是为了抗 PC 端短促卡顿（丢块=爆音），
                #   但"只进不出"会让客户端一慢就攒到 3.8s —— 视频是实时的，
                #   音频晚 3.8s 就是音画严重不同步。所以超过 AUDIO_STREAM_MAX_LAG
                #   块（默认 12 块 ≈0.72s）就丢最旧的，并计入 `_audio_stream_dropped`
                #   （/status.audio.stream_dropped 能看到，客户端那侧还有 1.2s 重对齐）。
                try:
                    while _audio_stream_q.qsize() > AUDIO_STREAM_MAX_LAG:
                        _audio_stream_q.get_nowait()
                        _audio_stream_dropped += 1
                except Exception:
                    pass
                try:
                    chunk = _audio_stream_q.get(timeout=5)
                except queue.Empty:
                    continue            # 安静等待，绝不掺静音字节
                except Exception:
                    return
                try:
                    yield chunk
                except Exception:
                    return              # 客户端断开（停止试听/关页面）
        finally:
            with _audio_lock:
                _audio_stream_clients -= 1

    return Response(gen(), mimetype="application/octet-stream")


@app.route("/remote_tap", methods=["POST"])
def remote_tap():
    """PC 预览上的鼠标点击（归一化坐标）→ 排队，随下一次上传/音频响应下发"""
    global _remote_cmd_id
    try:
        fx = float(request.args.get("fx", -1))
        fy = float(request.args.get("fy", -1))
        offx = int(float(request.args.get("offx", 0)))
        offy = int(float(request.args.get("offy", 0)))
    except (TypeError, ValueError):
        return jsonify({"error": "bad fx/fy"}), 400
    if not (0.0 <= fx <= 1.0 and 0.0 <= fy <= 1.0):
        return jsonify({"error": "out of range"}), 400
    with _ctrl_lock:
        _remote_cmd_id += 1
        _remote_cmds.append({"id": _remote_cmd_id, "type": "tap",
                             "fx": fx, "fy": fy, "offx": offx, "offy": offy})
        if len(_remote_cmds) > 50:
            del _remote_cmds[:-50]
    return jsonify({"ok": True})


@app.route("/remote_swipe", methods=["POST"])
def remote_swipe():
    """PC 预览上的鼠标拖动 → 滑动手势（起点/终点归一化坐标 + 时长 ms）"""
    global _remote_cmd_id
    try:
        fx1 = float(request.args.get("fx1", -1))
        fy1 = float(request.args.get("fy1", -1))
        fx2 = float(request.args.get("fx2", -1))
        fy2 = float(request.args.get("fy2", -1))
        ms = int(float(request.args.get("ms", 300)))
        offx = int(float(request.args.get("offx", 0)))
        offy = int(float(request.args.get("offy", 0)))
    except (TypeError, ValueError):
        return jsonify({"error": "bad params"}), 400
    if not all(0.0 <= p <= 1.0 for p in (fx1, fy1, fx2, fy2)):
        return jsonify({"error": "out of range"}), 400
    ms = max(150, min(3000, ms))
    with _ctrl_lock:
        _remote_cmd_id += 1
        _remote_cmds.append({"id": _remote_cmd_id, "type": "swipe",
                             "fx1": fx1, "fy1": fy1, "fx2": fx2, "fy2": fy2,
                             "ms": ms, "offx": offx, "offy": offy})
        if len(_remote_cmds) > 50:
            del _remote_cmds[:-50]
    return jsonify({"ok": True})


# ══════════════════════════════════════════════════════════════════
# 【scrcpy 窗口录制，2026-10-23】
# 画面改由电脑端的 scrcpy 负责之后，手机不再往上发帧（/upload 直接 204），
# 老那套 cv2.VideoWriter + 节拍器也就没有输入了 —— 这就是"点开始录制啥也录不上"的原因。
# 现在改成：直接让 ffmpeg 用 gdigrab 抓 scrcpy 那扇窗口。
#   · gdigrab 的 `title=` 只认窗口标题，所以 scrcpy 启动时必须带
#     `--window-title=PhoneHubScrcpy`（live_window.py 里已经是这个值）。
#   · 窗口**必须可见**：最小化时 gdigrab 抓到的是黑屏。
#   · 音频仍走原来的 /audio 链路，单独存成 wav/mp3（这一段没动）。
# ══════════════════════════════════════════════════════════════════
SCRCPY_WINDOW_TITLE = "PhoneHubScrcpy"
_scr_rec_proc = None
_scr_rec_path = None
_scr_rec_start_ts = 0.0


def _scrcpy_record_start():
    """开始录 scrcpy 窗口，返回文件名；失败返回 None。"""
    global _scr_rec_proc, _scr_rec_path, _scr_rec_start_ts
    if _scr_rec_proc is not None:
        return None
    import subprocess as _sp
    # ⚠️ 2026-10-23 实测：scrcpy 窗口**最小化**时是 0x0，gdigrab 会
    #    "Found window ..., capturing 0x0x32" → Invalid properties → 录出 0 字节文件。
    #    所以先问一下窗口尺寸，太小就直接报错，别生成垃圾文件。
    try:
        import ctypes
        from ctypes import wintypes
        _u = ctypes.windll.user32
        _u.FindWindowW.restype = wintypes.HWND
        _h = _u.FindWindowW(None, SCRCPY_WINDOW_TITLE)
        if _h:
            _r = wintypes.RECT()
            _u.GetClientRect(_h, ctypes.byref(_r))
            if (_r.right - _r.left) < 16 or (_r.bottom - _r.top) < 16:
                print("[录制] scrcpy 窗口被最小化（尺寸 %dx%d），请先还原窗口再录"
                      % (_r.right - _r.left, _r.bottom - _r.top))
                return None
        else:
            print("[录制] 没找到 scrcpy 窗口（标题 %s），先启动投屏B" % SCRCPY_WINDOW_TITLE)
            return None
    except Exception:
        pass
    try:
        os.makedirs(OUTPUT_DIR, exist_ok=True)
    except Exception:
        pass
    fn = "mirror_%s.mp4" % datetime.now().strftime("%Y%m%d_%H%M%S")
    path = os.path.join(OUTPUT_DIR, fn)
    cmd = [FFMPEG, "-y", "-loglevel", "error",
           "-f", "gdigrab", "-framerate", "30",
           "-i", "title=%s" % SCRCPY_WINDOW_TITLE,
           "-c:v", "libx264", "-preset", "veryfast", "-crf", "20",
           "-pix_fmt", "yuv420p", path]
    try:
        _scr_rec_proc = _sp.Popen(cmd, stdin=_sp.PIPE,
                                  stdout=_sp.DEVNULL, stderr=_sp.DEVNULL,
                                  creationflags=getattr(_sp, "CREATE_NO_WINDOW", 0))
    except Exception as e:
        print("[录制] 启动 scrcpy 窗口录制失败:", e)
        _scr_rec_proc = None
        return None
    _scr_rec_path = path
    _scr_rec_start_ts = time.monotonic()
    print("[录制] 开始录 scrcpy 窗口 ->", fn)
    return fn


def _scrcpy_record_stop():
    """停止录制，返回 (文件名, 时长)；没有在录返回 (None, 0)。"""
    global _scr_rec_proc, _scr_rec_path, _scr_rec_start_ts
    proc = _scr_rec_proc
    if proc is None:
        return None, 0.0
    _scr_rec_proc = None
    dur = round(time.monotonic() - _scr_rec_start_ts, 1) if _scr_rec_start_ts else 0.0
    # 先往 stdin 发 q 让它把 moov 写完再退 —— 直接 terminate/kill 是
    # TerminateProcess，ffmpeg 来不及写 trailer，得到的就是「无法播放的 mp4」。
    try:
        if getattr(proc, "stdin", None) is not None:
            proc.stdin.write(b"q")
            proc.stdin.flush()
    except Exception:
        pass
    try:
        proc.wait(timeout=15)
    except Exception:
        try:
            proc.terminate()
            proc.wait(timeout=5)
        except Exception:
            try:
                proc.kill()
            except Exception:
                pass
    path = _scr_rec_path
    _scr_rec_path = None
    fn = os.path.basename(path) if path else None
    if fn:
        print("[录制] 结束 %s（%.1fs）" % (fn, dur))
        _recorded_files.insert(0, {
            "filename": fn,
            "time": datetime.now().isoformat(),
            "frames": 0,
            "received": 0,
            "duration": dur,
            "fps": 30,
            "measured_fps": (_measured_fps or _live_fps),
            "popped": 0,
            "qdrop": 0,
        })
    return fn, dur


def _record_start_phone():
    """开始录**手机上传的画面帧**（原始投屏链路的唯一录制方式）。

    调用方：① 明确是原始投屏链路；② 判为 scrcpy 链路但 scrcpy 窗口录不起来时的回落。
    """
    with _lock:
        global _recording
        if _recording and _rec_mode == "phone":
            return jsonify({"ok": True, "already": True, "record_mode": "phone"})
        _start_recording_locked(request.remote_addr)   # 内部已 _reset_rec_stats_locked()
    with _audio_lock:
        _open_audio_segment_locked()   # 锚点=现在，与视频段对齐
    print("[录制] 由 PC 预览窗口开始录制（手机画面帧 → mp4 + mp3）")
    return jsonify({"ok": True, "record_mode": "phone"})


@app.route("/record/start", methods=["POST"])
def record_start():
    """PC 预览窗口的「开始录制」：开始一段新录制（音频同时开新段）。

    ★ 2026-10-25（#21 修复）——原来的二选一是硬伤：
        `if _discard_video(): 只去录 scrcpy 窗口；录不到就 409 返回`
      原始投屏链路下**根本没有 scrcpy 窗口**（画面是手机传上来的），所以用户点
      「开始录制」永远拿到 409「scrcpy 窗口没找到」—— 这就是「原始投屏的录制根本没用」。
      现在：先按链路选，scrcpy 窗口录不起来就**回落**录手机帧（不再 409），
      并且把「这一段到底在录哪一路」记到 `_rec_mode`，停止时按它收尾，
      避免链路中途被改导致"开始录 A、停止却停 B"。
    """
    global _recording, _rec_mode

    # ① 原始投屏链路 / 自研回退：录手机帧（这是 #21 的主路径）
    if not _discard_video():
        return _record_start_phone()

    # ② scrcpy 链路：录那扇 scrcpy 窗口（gdigrab）
    # ★ P1（P3 预审 media-panel 提的边界，2026-10-25）：**已在录制就别重开**。
    #   场景：正在录手机帧（phone 分支）时，手机中途切到 scrcpy 链路、用户又点一次
    #   「开始录制」——若不判，会 `_reset_rec_stats_locked()` + 改 `_rec_mode="scrcpy"`，
    #   而旧的 phone writer 没 release → 旧段裸奔、新段元数据错位，甚至两路都停不下来。
    #   `_record_start_phone()` 里本来就有这个保护，这里补上对称的一条。
    with _lock:
        if _recording:
            return jsonify({"ok": True, "already": True, "record_mode": _rec_mode})
    fn = _scrcpy_record_start()
    if fn:
        with _audio_lock:
            _open_audio_segment_locked()
        with _lock:
            # ★ #22：scrcpy 分支以前只置 _recording，不重置计数器 →
            #   /status 的 elapsed 读到上一段原始投屏录制的锚点（3000+s）。
            _reset_rec_stats_locked()
            _recording = True
            _rec_mode = "scrcpy"
        print("[录制] 开始录 scrcpy 窗口（PC 采集 → mp4 + mp3）")
        return jsonify({"ok": True, "recording_id": fn, "record_mode": "scrcpy"})

    # ③ 窗口不在 / 被最小化：回落录手机帧（手机若在传帧就能录到）
    print("[录制] scrcpy 窗口录不起来 → 回落录手机画面帧（record_mode=phone）")
    return _record_start_phone()


@app.route("/record/stop", methods=["POST"])
def record_stop():
    """PC 预览窗口的「停止录制」：收尾当前录制（独立 mp3 + 音轨合并进 mp4）。

    ★ 2026-10-25（#21）：按 `_rec_mode`（开始时的实际选择）收尾，不再重新判断链路。
    """
    global _recording, _rec_mode

    with _lock:
        mode = _rec_mode
        # 兼容没走新 record_start 的调用方（老客户端直接调 /record/start 之外的路径，
        # 或本进程刚启动时 _rec_mode 还没建立）：按"哪个还在跑"兜底。
        if mode is None:
            if _scr_rec_proc is not None:
                mode = "scrcpy"
            elif _recording or _video_writer is not None:
                mode = "phone"

    if mode == "scrcpy":
        fn, dur = _scrcpy_record_stop()
        with _audio_lock:
            _finish_audio_locked()
        with _lock:
            _recording = False
            _rec_mode = None
        if not fn:
            return jsonify({"ok": True, "already": True,
                            "note": "没有进行中的录制", "record_mode": "scrcpy"})
        return jsonify({"ok": True, "filename": fn, "duration": dur,
                        "record_mode": "scrcpy"})

    if mode == "phone":
        with _lock:
            if not _recording and _video_writer is None:
                _rec_mode = None
                return jsonify({"ok": True, "already": True,
                                "note": "没有进行中的录制", "record_mode": "phone"})
            _finish_recording_locked()      # 内部会把 _rec_mode 清成 None
        print("[录制] 由 PC 预览窗口停止录制（手机画面帧）")
        return jsonify({"ok": True, "record_mode": "phone"})

    return jsonify({"ok": True, "already": True, "note": "没有进行中的录制"})


# ─────────────────── 增量传输：常驻帧缓冲 ───────────────────
#
# 手机端只发变化的瓦片，这里维护一张完整的 BGR 底图，收到瓦片就贴上去。
# 底图用于**录制**（写 mp4 需要真实 BGR 像素）；实时显示走「原始瓦片包转推」
# 路径，不经过这里 —— 见 _update_live_tiles 与 /stream 的说明。
_base_lock = threading.Lock()
_base_frame = None          # np.ndarray (H, W, 3) BGR，最近一次合成结果

# 增量帧回给 /stream 的 JPEG 质量。手机端已经压过一道，这里是二次编码，
# 用接近采集的质量，避免"手机上看着清楚、电脑上又糊了"。
#
# ★ 2026-10-25（#4 修复）：80 → 92。
#   这条只影响**瓦片路径**（手机端 use_h264=false）与 Miracast 路径：它们要在
#   PC 端把 BGR 重编码成 JPEG 再推给窗口，是一次实打实的**二级有损压缩**。
#   按 JPEG 的经验曲线，q80 在文字/细边缘上已经有可见的蚊虫脚与 8×8 块边界，
#   q92 每帧体积约 +35%（瓦片路径整帧 60~70KB → 80~95KB），局域网完全不成问题，
#   换来的是"最高画质"档不再被 PC 端二次压糊。
#   ⚠️ H.264 路径**不走这里**（ffmpeg 直接吐 -q:v 2 的 MJPEG，约等于 q95）。
_LIVE_JPEG_QUALITY = 92


class _TileError(Exception):
    """瓦片包格式错误（头解析失败 / body 长度对不上）。"""


def _set_base_frame(bgr):
    """用一张完整帧重置底图。"""
    global _base_frame
    with _base_lock:
        _base_frame = bgr


def _compose_tiles(header, body):
    """把瓦片包贴到常驻底图上，返回合成后的完整帧（BGR）。

    返回 None 表示**没有可用底图**（首次连接、或底图和这包对不上）——
    调用方会回 409 让手机端重发一张整帧。

    头格式：`fw,fh,tw,th;[x,y,len];[x,y,len];...`
    body：各瓦片 JPEG 按顺序首尾相接，len 是每张的字节数。

    开销说明（方案 A 后）：这里只解码**变化的瓦片**（小图，几 ms），
    不再有整帧重编码 —— 后者才是卡顿元凶。贴图必须做：底图要保持最新，
    否则录制开始时拿到的是缺帧的旧底图。
    """
    global _base_frame
    try:
        head, *parts = header.split(";")
        fw, fh, tw, th = (int(v) for v in head.split(","))
    except Exception as e:
        raise _TileError(f"bad header: {e}")

    if fw <= 0 or fh <= 0 or len(body) == 0:
        raise _TileError("bad dimensions")

    with _base_lock:
        base = _base_frame
        # 底图没有 / 尺寸不符 → 让手机端发整帧
        if base is None or base.shape[1] != fw or base.shape[0] != fh:
            return None

        off = 0
        for p in parts:
            try:
                x, y, ln = (int(v) for v in p.split(","))
            except Exception as e:
                raise _TileError(f"bad tile meta: {e}")
            if ln <= 0 or off + ln > len(body):
                raise _TileError("tile length overflow")
            chunk = body[off:off + ln]
            off += ln
            try:
                tile = cv2.imdecode(np.frombuffer(chunk, np.uint8), cv2.IMREAD_COLOR)
            except Exception:
                tile = None
            if tile is None:
                # 单块坏掉不该毁掉整帧：跳过它，这块保持上一帧内容
                continue
            bh, bw = tile.shape[:2]
            # 边界瓦片可能比 TILE_SIZE 小，按实际尺寸贴（并与底图求交，防越界）
            x2 = min(x + bw, fw)
            y2 = min(y + bh, fh)
            if x >= fw or y >= fh or x2 <= x or y2 <= y:
                continue
            base[y:y2, x:x2] = tile[:y2 - y, :x2 - x]

        # ⚠️ 必须 copy：下面入队（录制写盘）发生在别的线程，共享同一块内存会在
        #    写下一帧时被就地改掉，导致录制出现撕裂。整帧 memcpy 约 1ms，可忽略。
        return base.copy()


# ───────────────── H.264 硬件编码流解码（2026-10-18）─────────────────
#
# 手机端用 MediaCodec 硬件编码器直接产出 H.264 Annex-B 裸流，PC 端用常驻的
# ffmpeg 子进程解码成 rawvideo(bgr24) 再读回来。这样：
#   · 手机端不再做软件 JPEG 编码（原来每帧 60~90ms，是卡顿元凶）
#   · H.264 有帧间压缩，码率远低于逐帧 JPEG（实测系统投屏 <1MB/s）
#   · 解码放在 PC 上，实测目标机（i5-13500H）负载仅 5%，完全吃得下
#
# 为什么用子进程 ffmpeg 而不是 PyAV/OpenCV：
#   本工程已经自带 ffmpeg（desktop/ffmpeg/bin/ffmpeg.exe），零新依赖；
#   PyAV 要额外编译，OpenCV 的 VideoCapture 读管道在 Windows 上不可靠。
_h264_lock = threading.Lock()
_h264_proc = None            # ffmpeg 子进程（stdin 收裸流、stdout 出 bgr24）
_h264_w = 0                  # 当前流的分辨率（变化时重建进程）
_h264_h = 0
_h264_frame_bytes = 0        # 单帧 bgr24 字节数 = w*h*3
_h264_last_frame = None      # 最近解出的一帧（P 帧还没出图时复用）
_h264_frames_decoded = 0
_h264_broken = False         # 启动失败就停用，避免每帧重开
# ★ 2026-10-28：显示端（「手机屏幕」窗口）上报的画布尺寸。0 = 不缩放，按源分辨率输出。
#   见 `_eff_live_size()`：解码输出先缩到这个尺寸再编 MJPEG，省下 2~4 倍的重编码算力。
_live_target_w = 0
_live_target_h = 0
_live_out_w = 0              # 解码器当前实际输出尺寸（/status 回显）
_live_out_h = 0
_h264_reader = None          # 读解码结果的线程
_h264_reader_run = False
_h264_last_jpg = None           # 最近一帧 JPEG（供录制/元信息用，不参与显示链路）
# ★ #4 自检用：把**真正启动的** ffmpeg 命令行留一份，/status 的 pipeline 里回显。
#   只是让人一眼看到"解码端到底是什么参数"（-q:v 2 / mjpeg / 没有 nobuffer），
#   不做任何逻辑判断；**别拿它去动态改命令**（PITFALLS §T2 那个坑踩过一次了）。
_h264_cmd = []

# ══════════════════════════════════════════════════════════════════
# 【手机→PC 流控与自救，2026-10-28】借鉴 LinkOS 的 video_feedback / video_keyframe
# ------------------------------------------------------------------
# 为什么加：我们的 ABR 原来**只看 RTT**。但 RTT 小 ≠ 对端吃得下 ——
#   PC 端 ffmpeg 解码慢、/stream 抢不到 GIL、窗口渲染卡的时候，
#   POST 往返依然很快，而解码在悄悄积压。这正是「28fps 目标但只到 23~28」里
#   跨不过去的那一类：链路好、对端吃不下。
#
# 三个东西（都在每个 /upload 响应的头上回给手机）：
#   ① X-Queued-Bytes     积压代理量 = 自上次解出帧以来喂进管道的字节数
#   ② X-Receiver-Age-Ms  接收端延迟 = 距上次解出帧的毫秒数（解码断供会一直涨）
#   ③ X-Need-Key         需要手机**立刻**编一个 IDR（1=要）
# 手机端据此换 ABR 判据（core/mirror/AbrPolicy.decide(flow=...)），
# 而不是继续拿 RTT 猜对端状态。
#
# 另外手机端批次带了 X-Gen（流纪元）/ X-Seq（批次序号）/ X-Ts-Us（单调微秒）：
#   · 纪元比当前小 → 旧纪元的在途批次，**直接丢弃**（切清晰度重建后的旧帧，
#     以前会被当成新流的一帧贴上去）
#   · 序号跳变 → 有批次没到（TCP 下意味着连接重建/超时），要一个 IDR 兜底
#   · X-Ts-Us 用「最小偏移法」估单向延迟（两台机器的单调时钟不同源，
#     只能取 min(PC-PHONE) 当基准，相对值有意义、绝对值没有）
# ══════════════════════════════════════════════════════════════════
_flow_lock = threading.Lock()
_h264_inflight_bytes = 0      # 自上次解出帧以来喂进管道的字节数
_h264_last_decode_ts = 0.0    # 最近一次解出帧的 monotonic 时间
_h264_need_key = False        # 待下发的 IDR 请求
_h264_need_key_ts = 0.0       # 上次下发时刻（限流用）
_phone_gen = -1               # 手机端当前流纪元（X-Gen，单调递增）
_phone_seq = -1               # 最近一批次的序号（X-Seq）
_flow_seq_gaps = 0            # 序号跳变次数（/status 诊断）
_flow_stale_gen = 0           # 旧纪元批次被丢弃的次数
_flow_need_key_count = 0      # 累计请求 IDR 次数
_ts_min_offset_ms = None      # 单向延迟基准：min(PC 单调 ms − 手机单调 ms)
_ts_last_offset_ms = None     # 最近一次观测到的同式偏移（用来算"相对于最快路径"的延迟）


def _flow_mark_decoded():
    """解码线程解出一帧后调用：清积压 + 刷新解码时间戳。"""
    global _h264_inflight_bytes, _h264_last_decode_ts
    with _flow_lock:
        _h264_inflight_bytes = 0
        _h264_last_decode_ts = time.monotonic()


def _flow_note_push(nbytes):
    """成功把一段裸流写进解码器管道后调用。"""
    global _h264_inflight_bytes
    with _flow_lock:
        _h264_inflight_bytes += int(nbytes)


def _flow_request_key(reason=""):
    """要求手机立刻编一个 IDR。

    ⚠️ 必须限流：IDR 帧比 P 帧大 2~3 倍，请求太频会把"恢复"本身变成拥塞源。
       这里 2 秒内最多一次。
    """
    global _h264_need_key, _h264_need_key_ts, _flow_need_key_count
    now = time.monotonic()
    with _flow_lock:
        if _h264_need_key_ts > 0 and (now - _h264_need_key_ts) < 2.0:
            return False
        _h264_need_key = True
        _h264_need_key_ts = now
        _flow_need_key_count += 1
    if reason:
        print(f"[流控] 请求关键帧：{reason}")
    return True


def _flow_snapshot(consume_key=False):
    """返回 (queued_bytes, receiver_age_ms, need_key)；consume_key=True 时清标志。"""
    global _h264_need_key
    now = time.monotonic()
    with _flow_lock:
        queued = _h264_inflight_bytes
        age = 0 if _h264_last_decode_ts <= 0 else \
            int(max(0.0, now - _h264_last_decode_ts) * 1000)
        need = _h264_need_key
        if consume_key:
            _h264_need_key = False
    return queued, age, need


def _flow_note_seq(gen, seq):
    """校验手机端的流纪元/批次序号。

    返回 (是否接受, 需要 IDR 的原因)。

    ⚠️ 纪元只允许**单调前进**：手机端切清晰度重建时 +1。若我们见到的纪元比当前小，
       说明这是重建前那一刻还在路上的旧帧 —— 直接丢弃（以前会贴在底图上）。
    """
    global _phone_gen, _phone_seq, _flow_seq_gaps, _flow_stale_gen
    if gen is None and seq is None:
        return True, None                      # 老 APK：不校验，行为完全不变
    with _flow_lock:
        if gen is not None:
            if _phone_gen < 0:
                _phone_gen = gen
                _phone_seq = -1
                return True, "首个纪元"          # 首帧必须是 IDR
            if gen < _phone_gen:
                _flow_stale_gen += 1
                return False, None               # 旧纪元在途批次：丢弃
            if gen > _phone_gen:
                _phone_gen = gen
                _phone_seq = -1
                return True, f"纪元 {gen}（重建）"
        if seq is None:
            return True, None
        prev = _phone_seq
        _phone_seq = seq
        if prev >= 0 and seq != prev + 1:
            # ⚠️ 2026-10-28 修正：这里**只统计，不再要关键帧**。
            #   原因：`X-Seq` 是**帧序号**，而一个 POST 批次通常含多帧
            #   （实测 55~65 帧/秒、每批 1~3 帧），所以"相邻批次序号不连续"是
            #   正常现象，不是丢包。第一版把它当丢包 → 每 3 秒要一次 IDR，
            #   IDR 比 P 帧大 2~3 倍，反而把链路压糊（用户报"更卡 + 每帧花屏"）。
            #   真正的丢包判定只能靠 generation 变化或解码断供。
            _flow_seq_gaps += 1
            return True, None
    return True, None


def _flow_attach(resp):
    """给 /upload 响应挂上流控头（手机端由此获得积压水位与 IDR 请求）。"""
    q, age, need = _flow_snapshot(consume_key=True)
    resp.headers["X-Queued-Bytes"] = str(q)
    resp.headers["X-Receiver-Age-Ms"] = str(age)
    resp.headers["X-Need-Key"] = "1" if need else "0"
    return resp


def _flow_note_phone_ts(raw_us):
    """用手机端单调微秒更新单向延迟基准（最小偏移法）。"""
    global _ts_min_offset_ms, _ts_last_offset_ms
    if not raw_us:
        return
    try:
        phone_ms = int(raw_us) / 1000.0
    except (TypeError, ValueError):
        return
    off = time.monotonic() * 1000.0 - phone_ms
    with _flow_lock:
        if _ts_min_offset_ms is None or off < _ts_min_offset_ms:
            _ts_min_offset_ms = off
        _ts_last_offset_ms = off


def _flow_one_way_ms():
    """相对单向延迟 = 本次偏移 − 观测到的最小偏移。

    ⚠️ 两台机器的单调时钟**不同源**（手机是 elapsedRealtime，PC 是开机后
       QPC），绝对值毫无意义。取"最快见过的一次"当零基准，得到的是
       **相对于最优路径多花了多少毫秒** —— 这个量能反映排队/积压变化，
       正是自适应码率需要的。
    """
    with _flow_lock:
        if _ts_min_offset_ms is None or _ts_last_offset_ms is None:
            return None
        return round(_ts_last_offset_ms - _ts_min_offset_ms, 1)


# ══════════════════════════════════════════════════════════════════
# Miracast 接收入口（2026-10-18）
# ------------------------------------------------------------------
# 手机用**系统投屏**（华为投屏 / 设置里的「无线显示器」）投过来时，
# 画面由 Windows 的 Receiver.exe 显示，不经过 PhoneHub。
# cast_receive.py 把 Receiver 的画面抓成 BGR，从这里喂进来，
# 走和 H.264 解码路径**完全相同**的出口 → /stream、/frame.jpg 立刻有画面。
#
# 为什么不单独做一条显示通道：live_window 已经是认 /stream 的成熟客户端，
# 复用它就不用在窗口进程里再写一套解码/显示逻辑。
# ══════════════════════════════════════════════════════════════════
def _ingest_cast_bgr(bgr):
    """把 Miracast 抓来的 BGR 帧送进显示链路（live_window 无需改动）。

    显示源是 **_live_jpeg**（/stream 每 tick 取它推出），和 H.264 解码路径一致：
    帧经 `_update_live` 覆盖进 `_live_jpeg`，窗口进程读到的是最新画面。
    """
    try:
        import cv2
        ok, enc = cv2.imencode(".jpg", bgr,
                               [int(cv2.IMWRITE_JPEG_QUALITY), _LIVE_JPEG_QUALITY])
        if not ok:
            return
        jpg = enc.tobytes()
        # 尺寸从 JPEG 里读真实值（不靠调用方传，免得又是 1170/1168 那种错位）
        _update_live(jpg, _jpeg_size(jpg) or (bgr.shape[1], bgr.shape[0]))
    except Exception as e:
        print(f"[Miracast] 帧入队失败: {e}")


def _push_cast_pcm(pcm):
    """把 Miracast 环录到的 PCM 字节送进音频链路（live_window 直接能听）。

    PCM 格式与手机端上传的一致：16-bit 小端交错、48kHz 双声道。
    ⚠️ 与 `/audio` 路由保持一致：丢「最旧」块保「最新」，这样读得慢也不会
       让试听延迟越积越大（这是 /audio 里既有的策略，别在这里另发明一套）。
    ⚠️ 不写 _audio_f：用户明确说「录屏先放一边」，Miracast 路径**不落盘**，
       否则会绕开「PC 点开始录制才落盘」的约定，产生一堆没人要的 pcm/wav。
    """
    import numpy as np  # noqa: F401  （仅为保持与音频栈一致类型，实际不需要）
    try:
        # 会话心跳：没有它，投屏页会判「无客户端」并把按钮状态复位
        _note_client("miracast")
    except Exception:
        pass
    try:
        _audio_stream_q.put_nowait(pcm)
    except queue.Full:
        try:
            _audio_stream_q.get_nowait()
        except Exception:
            pass
        try:
            _audio_stream_q.put_nowait(pcm)
        except Exception:
            pass


def _jpeg_size(jpg):
    """从 JPEG 字节流里直接读真实宽高（SOF 段），读失败返回 None。

    ⚠️ 为什么不直接用请求头里的 X-Frame-W/H（2026-10-18）：
       手机端 H.264 编码器要求宽高 **4 对齐**，实际编的是 540x1168，
       而它在头里报的是采集尺寸 540x1170 —— 差 2 行。ffmpeg 解码时是
       自己从码流里取真实尺寸的（So 显示对的），但如果把头上那个数原样当
       画面尺寸用，/status 和窗口缩放就会拿到偏大的值。
       这里花几十字节扫一下 SOF 段，比"事后再整帧解码一次"便宜得多。
    """
    try:
        i, n = 2, len(jpg)
        while i + 9 < n:
            if jpg[i] != 0xFF:
                i += 1
                continue
            m = jpg[i + 1]
            # SOF0~SOF15，排除 DHT(C4)/JPG(C8)/DAC(CC)
            if 0xC0 <= m <= 0xCF and m not in (0xC4, 0xC8, 0xCC):
                h = (jpg[i + 5] << 8) | jpg[i + 6]
                w = (jpg[i + 7] << 8) | jpg[i + 8]
                return (w, h) if w and h else None
            if m in (0xD8, 0x01) or 0xD0 <= m <= 0xD7:
                i += 2
                continue
            seg = (jpg[i + 2] << 8) | jpg[i + 3]
            if seg < 2:
                break
            i += 2 + seg
    except Exception:
        pass
    return None


def _eff_live_size(w, h):
    """解码输出尺寸 = 源尺寸按「显示端上报的画布大小」等比缩下来（只缩不放）。

    ★ 2026-10-28（最大熵压测暴露的上限）：PC 端这一段是 **ffmpeg 一次完成
      「H.264 解码 + MJPEG 编码」**，瓶颈全在 JPEG 编码的像素量上。
      实测（888×1920 噪声码流，90 帧，i5-4210U）：
        · 全分辨率 `-q:v 2`  → **54.8 fps**，106 KB/帧；
        · 仅解码不编码       → 193 fps（⇒ 解码不是瓶颈）；
        · 缩到 720 高再编    → **102.8 fps**（像素少 4 倍，JPEG 也小 4 倍）。
      而「手机屏幕」窗口平时只有 ~420×500，**全分辨率 JPEG 编出来还要在窗口里缩掉**——
      这部分算力纯属白烧。所以：窗口把自己的画布尺寸报上来（`POST /live_target`），
      解码端先 scale 到这个尺寸再编 MJPEG。

    只缩不放：窗口比视频还大时仍按源尺寸（放大没有分辨率收益，只能靠窗口自己拉伸）。
    """
    try:
        tw_req = int(_live_target_w or 0)
        th_req = int(_live_target_h or 0)
    except Exception:
        tw_req = th_req = 0
    if w <= 0 or h <= 0 or (tw_req <= 0 and th_req <= 0):
        return (int(w), int(h))
    fx = (float(w) / tw_req) if tw_req > 0 else 0.0
    fy = (float(h) / th_req) if th_req > 0 else 0.0
    # 「装进画布」语义：取**较大**的缩放比，画面才能整幅落在画布里（用 min 就变成
    # 「铺满画布」，高度会超出画布、多出 1.8 倍白烧的像素 —— 2026-10-28 实测踩到）。
    scale = max(fx, fy)
    if scale <= 1.01:
        return (int(w), int(h))
    ow = int(round(w / scale))
    oh = int(round(h / scale))
    ow = max(2, ow - ow % 2)          # yuvj420p 要求偶数
    oh = max(2, oh - oh % 2)
    if ow >= w or oh >= h:
        return (int(w), int(h))
    # ⚠️ 缩得太少就别缩（2026-10-28 实测教训）：**纯噪声**内容下缩小画面后 JPEG 反而更大
    #   （缩小引入混叠 → 高频更多：eco 540×1168@q2 是 45KB/帧，缩到 238×516 变 58~62KB）。
    #   但真实内容（视频/界面）没有这个问题，而"按显示尺寸输出"本来就是对的。
    #   门槛定太高会挡住真实收益：真机 1920×884 投到 818×375 的窗口，收益 5.5 倍，
    #   卡在 6 倍门槛上就完全不缩了 —— 实测那一整场都只有 23fps。
    #   现在取 **3 倍**：真实内容一律受益；噪声内容最多掉几帧（噪声不是产品场景）。
    if (float(w) * h) / float(ow * oh) < 3.0:
        return (int(w), int(h))
    return (ow, oh)


def _apply_live_target(w, h):
    """设置「显示端画布尺寸」，必要时按新尺寸重启解码器（会换输出分辨率）。

    小变化（<32px）不折腾：窗口缩放时每帧都来一次重启会把画面打成幻灯片。
    返回是否真的重启了解码器。
    """
    global _live_target_w, _live_target_h
    try:
        w = int(w or 0)
        h = int(h or 0)
    except (TypeError, ValueError):
        return False
    src_w, src_h = int(_h264_w or 0), int(_h264_h or 0)
    old = _eff_live_size(src_w, src_h) if (src_w and src_h) else (0, 0)
    _live_target_w, _live_target_h = w, h
    if not (src_w and src_h) or _h264_proc is None:
        return False
    new = _eff_live_size(src_w, src_h)
    if new == old:
        return False
    if abs(new[0] - old[0]) < 32 and abs(new[1] - old[1]) < 32:
        return False
    try:
        with _h264_lock:
            _h264_start_locked(src_w, src_h)
        print("[H264] 显示端画布 %dx%d → 解码输出改为 %dx%d（重启解码器）"
              % (w, h, new[0], new[1]))
        return True
    except Exception as e:
        print(f"[H264] 按新画布重启解码器失败: {e}")
        return False


def _h264_kill_locked():
    """杀掉解码进程 + 停掉读取线程（调用方持 _h264_lock 或用默认值）。"""
    global _h264_proc, _h264_reader_run
    _h264_reader_run = False
    p = _h264_proc
    _h264_proc = None
    if p is None:
        return
    try:
        p.stdin.close()
    except Exception:
        pass
    try:
        p.kill()
    except Exception:
        pass
    try:
        p.wait(timeout=2)
    except Exception:
        pass


def _h264_start_locked(w, h):
    """按给定分辨率启动 ffmpeg 解码器 + 读取线程（调用方持 _h264_lock）。"""
    global _h264_proc, _h264_w, _h264_h, _h264_frame_bytes, _h264_broken
    global _h264_reader, _h264_reader_run, _live_out_w, _live_out_h
    _h264_kill_locked()
    if _h264_broken:
        return False
    # ★ 2026-10-28：**先缩到显示尺寸再编 MJPEG**（见 `_eff_live_size` 的说明）。
    out_w, out_h = _eff_live_size(w, h)
    _scale_vf = []
    if (int(out_w), int(out_h)) != (int(w), int(h)):
        _scale_vf = ["-vf", "scale=%d:%d:flags=bilinear,format=yuvj420p"
                     % (int(out_w), int(out_h))]
    cmd = [
        FFMPEG, "-hide_banner", "-loglevel", "error",
        # ⚠️ 实测排除出来的两条硬经验（2026-10-18，都踩过）：
        #   1. **不能加 `-fflags nobuffer`** —— 加了之后管道解码**一帧都出不来**
        #      （文件解码正常，管道解码全废，极具误导性）。
        #   2. **必须给足 probesize** —— 用 `-probesize 32 -analyzeduration 0`
        #      时 ffmpeg 还没认出流格式就把数据吃掉了，同样 0 帧。
        #   实测组合：`-probesize 200000 -analyzeduration 200000`（无 nobuffer）
        #   → 30 帧测试流解出 23 帧（首帧前的探测期会丢几帧，正常）。
        "-probesize", "200000", "-analyzeduration", "200000",
        "-f", "h264", "-i", "pipe:0",
        # ⚠️ 必须 `-vsync passthrough`（2026-10-18）：
        #  裸 H.264 走管道**没有时间戳**，ffmpeg 只能猜帧率（默认 25fps）。
        #  用默认 `-vsync auto` 时它会为了凑那个帧率而**复制/缓存帧**——
        #  这就是"明明 60fps 进来却只出 25~30fps、还越积越多"的根源之一。
        #  passthrough 表示"来一帧出一帧，不增不删"。
        "-vsync", "passthrough",
    ] + _scale_vf + [
        # ⚠️⚠️ **输出 MJPEG（JPEG 帧流）而不是 rawvideo**（2026-10-18 关键修正）：
        #  rawvideo(bgr24) 每帧 540×1168×3 = 1.9MB，60fps 就是 **113MB/s** 经过管道，
        #  Python 侧还要为每帧做 3 次 1.9MB 拷贝 —— 实测解码线程根本追不上，
        #  显示帧率被钉死在"请求数/秒"（8.6fps）。
        #  改输出 mjpeg：ffmpeg 一次完成「H.264 解码 + JPEG 编码」，每帧仅 ~30KB，
        #  管道流量降到 1.8MB/s，而且 PC 侧连 cv2.imencode 都省了。
        #
        # ⚠️⚠️ 质量参数 **-q:v 2**（不是 5，2026-10-18 修正，"糊成屎"的根源）：
        #  ffmpeg 的 mjpeg `-q:v` 是 **qscale 语义**：2 = 最高质量，31 = 最差。
        #  我原来写成 5，看着像"5 级里偏高的"，实际已经明显有块噪/蚊虫脚；
        #  而 H.264 解出来的是干净的原始帧，这一压就把画质全毁了，
        #  窗口再放大 → 用户看到的就是"糊成屎"。
        #  q=2 每帧约 60~70KB（比 q=5 大 ~50%），但显示质量接近无损；
        #  代价只是 /stream 的带宽，实测对 fps 无影响（解码仍 100+fps）。
        "-f", "mjpeg", "-q:v", "2",
        "-huffman", "optimal",          # 最优哈夫曼表：同质量下体积更小
        "-flush_packets", "1",          # 每出一帧立即冲刷管道，别攒着（否则又是一种延迟）
        "pipe:1",
    ]
    try:
        flags = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
        p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                             stderr=subprocess.DEVNULL, creationflags=flags)
    except Exception as e:
        print(f"[H264] 启动 ffmpeg 解码器失败: {e}")
        _h264_broken = True
        return False
    _h264_proc = p
    # ★ #4：留一份真实命令行给 /status 的 pipeline 自检（只读展示，不参与逻辑）
    try:
        _h264_cmd.clear()
        _h264_cmd.extend(cmd)
    except Exception:
        pass
    _h264_w, _h264_h = w, h
    _h264_frame_bytes = w * h * 3   # 仅用于参考（MJPEG 输出下不再按它切帧）
    _live_out_w, _live_out_h = int(out_w), int(out_h)
    _h264_reader_run = True
    _h264_reader = threading.Thread(target=_h264_reader_loop, args=(p, w, h),
                                    daemon=True, name="h264-decode-reader")
    _h264_reader.start()
    print(f"[H264] 解码器就绪 {w}x{h}（输出 MJPEG，按 JPEG 边界切帧）")
    return True


def _h264_reader_loop(p, w, h):
    """独立线程：**阻塞**读 ffmpeg stdout，凑满一帧就更新 _h264_last_frame。

    为什么必须放线程里：Windows 管道没有可用的非阻塞读/select，
    在请求线程里 read 会把整个 /upload 卡死（实测过，真的卡住）。

    ⚠️ 读取方式很关键：必须用 `read1(n)` 而不是 `read(n)`。
       `read(n)` 会**一直等到读满 n 字节**才返回 —— 而 ffmpeg 是流式输出，
       小包陆续到达，read 会长时间阻塞、表现为"解不出帧"（踩过）。
       `read1(n)` 只要有一次底层读取就返回，适合流式管道。

    ⚠️ 输出格式是 **MJPEG**（每帧独立 JPEG，SOI=FFD8 开头、EOI=FFD9 结尾），
       所以这里按 JPEG 边界切帧，而不是按固定字节数（详见 _h264_start_locked）。
       MJPEG 每帧 ~30KB，管道流量比 rawvideo(bgr24, 1.9MB/帧) 低 60 倍，
       解码线程才追得上 60fps。
    """
    # ⚠️ `_h264_last_jpg` 必须写进 global 列表（2026-10-18 修）：
    #    漏写时下面的赋值只会创建一个**局部变量**，模块级的 _h264_last_jpg 永远是 None，
    #    于是 /upload 的 H.264 分支拿到 last=None → 既不算 decoded、也不更新 _live_jpeg，
    #    表现为「帧解出来了但画面一直停在第一帧」。
    global _h264_frames_decoded, _h264_last_jpg, _live_seq
    buf = bytearray()
    out = p.stdout
    read = getattr(out, "read1", None) or out.read
    while _h264_reader_run and out is not None:
        try:
            chunk = read(65536)
        except Exception:
            break
        if not chunk:
            break
        buf += chunk
        # 按 JPEG 边界切帧：找 SOI(FFD8) … EOI(FFD9)
        while True:
            s = buf.find(b"\xff\xd8")
            if s < 0:
                # 没有帧头，只留尾部少量字节防止误丢
                if len(buf) > 65536:
                    del buf[:-4096]
                break
            if s > 0:
                del buf[:s]              # 丢掉帧头之前的数据
            e = buf.find(b"\xff\xd9", 2)
            if e < 0:
                break                    # EOI 还没到，等下一块
            jpg = bytes(buf[:e + 2])
            del buf[:e + 2]
            # ⚠️ 锁顺序：先放掉 _h264_lock，再调 _update_live（内部自己加 _live_lock）。
            #    绝不要嵌套两把锁（否则与其它路径的加锁顺序相反就会死锁）。
            # 显示源是 _live_jpeg（/stream 每 tick 取它推出）。
            with _h264_lock:
                _h264_frames_decoded += 1
                _h264_last_jpg = jpg
            # 记账 + 覆盖最新帧（内部自己加 _live_lock，别在持锁时调）。
            # 尺寸用 JPEG 里的**真实**宽高，而不是请求头上的值（见 _jpeg_size 说明）。
            _update_live(jpg, _jpeg_size(jpg) or (w, h))
            # ★ 2026-10-28：解出一帧 = 解码器跟上了 → 清积压、刷新"最后一次解出"时间戳。
            #   /upload 响应里的 X-Queued-Bytes / X-Receiver-Age-Ms 就靠这两个值。
            _flow_mark_decoded()


def _h264_push(data):
    """把一段 H.264 裸流喂给解码器，并**消费已解出的所有帧**。

    返回 (成功?, 帧列表或错误信息)。

    ⚠️⚠️ **绝不能在持 _h264_lock 的情况下写管道**（2026-10-18 踩的死锁）：
       _h264_push 持锁 → p.stdin.write()
         → ffmpeg 若因 stdout 管道满而阻塞（读线程没排空），它就不再读 stdin
           → stdin 管道也满 → write() 永久阻塞，**而它仍持着 _h264_lock**
         → 读取线程要更新计数需同一把锁 → 双方永久等待 = 死锁，
           表现为：ffmpeg 进程在但 CPU 空闲、received=0、画面不动。
       现在改成：锁只保护"读/写这几个引用"，真正的 stdin.write 在锁外做。

    另：解码结果由 [_h264_reader_loop] 直接调 `_update_live()` 覆盖进
    `_live_jpeg` / `_live_seq`（/stream 的权威写端），这里只负责把裸流喂进管道。
    """
    w = int(request.headers.get("X-Frame-W") or 0)
    h = int(request.headers.get("X-Frame-H") or 0)

    with _h264_lock:
        if _h264_broken:
            return True, []
        if _h264_proc is None or (w and h and (w != _h264_w or h != _h264_h)):
            if not (w and h):
                return True, []      # 没有分辨率信息，先跳过
            if not _h264_start_locked(w, h):
                return True, []
        p = _h264_proc
    if p is None or p.stdin is None:
        return True, []
    # ⚠️ 锁外写管道（见上面的死锁说明）
    try:
        p.stdin.write(data)
        p.stdin.flush()
    except Exception as e:
        print(f"[H264] 写入解码器失败（重建）: {e}")
        with _h264_lock:
            _h264_kill_locked()
        return True, []
    # ★ 2026-10-28：写入成功才计积压（写失败那段没进管道，不该算）
    _flow_note_push(len(data))
    return True, []


def _note_h264_frame():
    """H.264 帧到达 → 计入 fps 统计（与 JPEG 路径共用 _update_live 的计数）。"""
    # 计数已在 _update_live 里做；这里只留钩子，方便以后加统计
    pass


def _record_phone_frame(ip, t_recv, bgr, phone_ts=None):
    """把一帧手机画面（BGR）铺进录制时间轴。**不碰 Flask request**，可在任意线程调。

    ★ 2026-10-25（#4 修复，从 `_upload_tail_h264` 抽出来的）：
      原来这段（含最贵的 `cv2.imdecode`）是**在 /upload 请求线程里**跑完才返回响应的。
      1080×2340 解码一次 25~35ms，手机端 `measureRtt()` 量的是整个 POST 往返 →
      RTT EWMA 被顶到 45ms 阈值以上 → `maybeAdaptBitrate()` 判「拥塞」→ 码率 ×0.8
      连降，一路降到 800kbps（1080×2340@60 只有 0.017 bit/px/帧）→ **画面糊成一坨**。
      现在解码搬到 `_rec_h264_worker()`（独立线程，cv2 期间会释放 GIL），
      请求线程只做 `_h264_push()` + jsonify。
    """
    global _last_frame_ts, _frame_count
    global _ts_origin_phone, _ts_origin_pc, _last_enqueued_ts, _queue_dropped
    global _size_change_count

    with _lock:
        now = time.monotonic()
        _last_frame_ts = now
        _frame_count += 1
        _arrivals.append(now)
        _update_measured_fps_locked()

        if _recording and bgr is not None:
            if _video_writer is None:
                _create_writer_locked(bgr)
                _size_change_count = 0
            elif (bgr.shape[1], bgr.shape[0]) != _out_size:
                _size_change_count += 1
                if _size_change_count >= 5:
                    _finish_recording_locked()
                    _start_recording_locked(ip)
                    with _audio_lock:
                        _open_audio_segment_locked()
                    _create_writer_locked(bgr)
                    _size_change_count = 0
                    print("[录制] 画质/分辨率变化，已分段重开录制文件")
            else:
                _size_change_count = 0

            if phone_ts is not None:
                if _ts_origin_phone is None:
                    _ts_origin_phone = phone_ts
                    _ts_origin_pc = _rec_start
                frame_time = _ts_origin_pc + (phone_ts - _ts_origin_phone)
            else:
                frame_time = t_recv
            if frame_time < _last_enqueued_ts:
                frame_time = _last_enqueued_ts
            _last_enqueued_ts = frame_time

            if len(_frame_queue) >= FRAME_QUEUE_MAX:
                _frame_queue.popleft()
                _queue_dropped += 1
            _frame_queue.append((frame_time, bgr))

        return _frame_count


# ── H.264 录制：单槽异步解码（#4 的关键修复）─────────────────────────
# 【为什么是"单槽覆盖"而不是队列】录制只需要"最新的那一帧"：节拍器本来就会把
#   缺失的时间槽用上一帧重复填满，丢帧不影响时长/音画同步；而队列会在录得慢时
#   无限积压、越积越老。单槽 = 永远只处理最新一帧，内存恒定，绝不反压请求线程。
_rec_h264_lock = threading.Lock()
_rec_h264_slot = None        # (t_recv, phone_ts) 或 None
_rec_h264_dropped = 0        # 因上一帧还没处理完而被覆盖掉的次数（诊断用）
_rec_h264_thread = None


def _rec_h264_submit(t_recv, phone_ts=None):
    """请求线程调用：登记"该录一帧"，立刻返回（不再在请求线程里 imdecode）。"""
    global _rec_h264_slot, _rec_h264_dropped
    with _rec_h264_lock:
        if _rec_h264_slot is not None:
            _rec_h264_dropped += 1
        _rec_h264_slot = (t_recv, phone_ts)


def _rec_h264_worker():
    """独立线程：把最新解出的 JPEG 解成 BGR 并铺进录制时间轴。

    ⚠️ 只在 `_rec_mode == "phone"` 时工作 —— scrcpy 链路的录制走 gdigrab，
       跟这里无关；不录制时这个线程只做 2ms 轮询，CPU 可忽略。
    """
    global _rec_h264_slot, _rec_h264_thread
    while True:
        with _rec_h264_lock:
            item = _rec_h264_slot
            _rec_h264_slot = None
        if item is None:
            time.sleep(0.002)
            continue
        try:
            with _lock:
                active = bool(_recording) and _rec_mode == "phone"
                ip = _active_client or "phone(h264)"
            if not active:
                continue
            with _h264_lock:
                jpg = _h264_last_jpg
            if not jpg:
                continue
            bgr = cv2.imdecode(np.frombuffer(jpg, np.uint8), cv2.IMREAD_COLOR)
            if bgr is None:
                continue
            _set_base_frame(bgr)
            _record_phone_frame(ip, item[0], bgr, item[1])
        except Exception as e:
            print(f"[录制] H.264 录制线程异常: {e}")
            time.sleep(0.05)


def _ensure_rec_h264_worker():
    """惰性启动录制解码线程（进程内只起一次）。"""
    global _rec_h264_thread
    if _rec_h264_thread is not None and _rec_h264_thread.is_alive():
        return
    _rec_h264_thread = threading.Thread(target=_rec_h264_worker, daemon=True,
                                        name="rec-h264")
    _rec_h264_thread.start()


@app.route("/upload", methods=["POST"])
def upload_frame():
    """接收 JPEG 帧（整帧或**瓦片包**）。

    增量传输（2026-10-11，向日葵式）：手机端只发变化的瓦片。

    ⚠️ 2026-10-17（方案 A）：瓦片包**不再在服务端合成整帧后重编码**——
    那次整帧 imencode 实测就是投屏卡顿的元凶（540p 89ms/11fps、720p 122ms/8fps）。
    现在贴图只更新底图（录制用），实时显示改为把原始增量包原样转推给窗口。
    老客户端不带 X-Tiles 头，走整帧路径，行为完全不变。
    """
    global _last_frame_ts, _frame_count, _input_rx_ts
    global _ts_origin_phone, _ts_origin_pc, _last_enqueued_ts, _queue_dropped
    global _size_change_count, _ctrl_ready

    # ★ Round2 #1（2026-10-26）：**先记账，再决定收不收**。
    #   用户怀疑「切到仅音频时手机还在发画面」。这种情况下帧会被下面那句 204 丢掉，
    #   若只在"收下的帧"上计数就永远拿不到证据。所以这里在**丢弃判断之前**就把
    #   `/upload` 的字节数按流类型记进 rx 统计（被丢的那部分另记 `video_dropped_*`），
    #   `/status.rx` 才能回答"此刻手机到底还在不在传画面、传了多少"。
    data = request.get_data()
    _rx_kind = ("h264" if request.headers.get("X-H264") == "1"
                else "tiles" if request.headers.get("X-Tiles") else "jpeg")
    if data:
        # ★ #2（2026-10-26）：头部带的是**编码器实际输出尺寸**（已 4/8 对齐），
        #   给 rx_monitor 显示"当前这一帧 664x1440"用；老 APK 没有这两个头 → 0，显示成未知。
        try:
            _fw = int(request.headers.get("X-Frame-W") or 0)
            _fh = int(request.headers.get("X-Frame-H") or 0)
        except (TypeError, ValueError):
            _fw = _fh = 0
        _rx_note_video(len(data), _rx_kind, _fw, _fh)

    # ⛔ 2026-10-23：scrcpy 链路下画面由 PC 端 scrcpy 提供，手机不传帧；
    #   这一层是给"手机还在传帧"的情况兜底的 —— 别让服务端白跑 ffmpeg 解码。
    #
    # ★ 2026-10-25（#21 修复）：但**不能一见 `_discard_video()` 就 204**。
    #   原来的写法只看手机上报的 `capture_video`，于是会话前 0.5~2 秒（手机
    #   `notifyPcMode()` 还没到）、老 APK 不报链路、`/mode` 请求失败这三种情况下，
    #   整场投屏的帧**全被丢掉** → `/stream` 没画面、`/frame.jpg` 204、
    #   录制永远 0 帧 = 用户说的「录制根本没用，连带画面查看一起炸」。
    #   现在：真帧到达就记账，累计够阈值（见 _note_video_frame_arrival）说明手机
    #   确实在采集 → 自动把链路纠正回"原始投屏"并开始收帧。
    #   **没有任何帧到达时行为完全不变**（scrcpy 链路依旧 204，省 CPU/带宽）。
    if _discard_video():
        if not _note_video_frame_arrival():
            _note_client(request.remote_addr)
            if data:
                _rx_note_video_dropped(len(data))     # ★ #1：被丢的也要留证据
            return ("", 204)
    else:
        _chain_probe_reset()

    _ensure_threads()
    _ensure_rec_h264_worker()
    ip = request.remote_addr
    t_recv = time.monotonic()

    if not data:
        return jsonify({"error": "empty"}), 400

    # 画面帧到达也算会话开始：手机端不调用 /start、PC 端也没点录制时，
    # 以前这里不标记 active_client，导致「只投画面」既不弹窗、/status 也显示"投屏手机 无"。
    _note_client(ip)

    _ctrl_ready = (request.headers.get("X-Ctrl") == "1")

    # ══════════════════════════════════════════════════════════════════
    # 【H.264 硬件编码路径，2026-10-18】
    # 手机端用 MediaCodec 硬件编码器直接编 H.264（不经过 Bitmap/JPEG），
    # 这里把裸流片段喂给常驻的 ffmpeg 子进程解码成 BGR，再复用原有下游
    # （/stream 显示、录制、/frame.jpg）。
    #
    # 为什么这么分工：手机端软件 JPEG 每帧 60~90ms（麒麟810），只能 11~20fps；
    # 而硬编码走专用芯片，能到 60fps 且码率远低于逐帧 JPEG。
    # 解码的活交给 PC —— 实测目标机 i5-13500H 负载才 5%，完全吃得下。
    # ══════════════════════════════════════════════════════════════════
    if request.headers.get("X-H264") == "1":
        # ── 流纪元 / 批次序号校验（2026-10-28，借鉴 LinkOS 的 generation+sequence）──
        # 老 APK 不带这两个头 → gen/seq 为 None → 走原路径，行为完全不变。
        try:
            _gen = int(request.headers.get("X-Gen") or -1)
            if _gen < 0:
                _gen = None
        except (TypeError, ValueError):
            _gen = None
        try:
            _seq = int(request.headers.get("X-Seq") or -1)
            if _seq < 0:
                _seq = None
        except (TypeError, ValueError):
            _seq = None
        accepted, key_reason = _flow_note_seq(_gen, _seq)
        _flow_note_phone_ts(request.headers.get("X-Ts-Us"))
        if not accepted:
            # 旧纪元的在途批次：**丢弃但不报错**（手机端不该把它当失败，
            # 否则统计里一片红，而它本来就是重建前发出的正常数据）。
            _note_client(ip)
            return _flow_attach(jsonify({"ok": True, "h264": True,
                                         "dropped": "stale_gen",
                                         "gen": _phone_gen}))
        if key_reason:
            _flow_request_key(key_reason)

        ok, err = _h264_push(data)
        if not ok:
            return jsonify({"error": err}), 400
        # ★ 2026-10-25（#4 / #22）：真帧已到达 → 记账（这是"还有没有帧在来"的唯一依据）。
        with _lock:
            _input_rx_ts = t_recv
        # 解码线程已直接调用 _update_live 写入 _live_jpeg/_live_seq（权威写端）。
        # 录制要的是真实 BGR 像素，但**绝不能在请求线程里 imdecode**（1080p 25~35ms，
        # 会把手机端测到的 RTT 顶过 ABR 阈值 → 误降码率 → 越录越糊）。
        # 现在只把"该录一帧了"登记到单槽，由 _rec_h264_worker 后台解码（见其说明）。
        with _lock:
            need_bgr = bool(_recording) and _rec_mode == "phone"
        if need_bgr:
            phone_ts = None
            raw_ts = request.headers.get("X-Capture-Ts")
            if raw_ts:
                try:
                    phone_ts = int(raw_ts) / 1000.0
                except (TypeError, ValueError):
                    phone_ts = None
            _rec_h264_submit(t_recv, phone_ts)
        _note_h264_frame()
        # ── 解码断供检测（2026-10-28）──
        # 判据只看**积压量**，不看时间：
        #   · 手机屏幕静止时 MediaProjection 本来就不产帧，`age` 会一路涨到几秒；
        #     第一版用 age 判定 → 静止画面下每 3 秒白要一次 IDR（实测 keyreq 涨到 288），
        #     IDR 比 P 帧大 2~3 倍，反而把画面压糊（用户报"更卡 + 每帧花屏"）。
        #   · 真卡住时队列会迅速堆起来：3Mbps 下 400KB ≈ 0.13 秒就能攒到。
        _q, _age, _ = _flow_snapshot()
        if _q >= 400_000:
            _flow_request_key(f"解码断供（积压 {_q}B，已 {_age}ms 没解出帧）")
        d = {"ok": True, "h264": True, "decoded": _h264_frames_decoded,
             "received": _frame_count, "gen": _phone_gen, "seq": _phone_seq}
        cmds = _drain_remote_cmds()
        if cmds:
            d["cmds"] = cmds
        return _flow_attach(jsonify(d))

    tiles_hdr = request.headers.get("X-Tiles")
    if tiles_hdr:
        # ── 方案 A（2026-10-17）：**去掉整帧重编码**，瓦片包原样转推 ──
        #
        # 以前这里是三段：_compose_tiles() 贴到底图 → cv2.imencode() 把**整帧**
        # 重新编码成 JPEG → _update_live() 存给 /stream。
        # 实测那次"整帧重编码"就是卡顿元凶（真实界面内容，i5-4210U）：
        #   540p   仅解码 36ms(27.8fps) → 加重编码 89ms(11.2fps)   慢 2.5×
        #   720p   仅解码 45ms(22.4fps) → 加重编码 122ms( 8.2fps)  慢 2.7×
        #   1080p  仅解码 131ms(7.6fps) → 加重编码 312ms( 3.2fps)  慢 2.4×
        # 现在：仍然贴图（小图解码，开销很小，且必须做——底图要一直保持最新，
        # 否则录制时开到一半会拿到缺帧的旧底图），但**不再重编码整帧**；
        # 改为把手机发来的瓦片包原样放进 _live_tiles，由「手机屏幕」窗口自己贴图。
        #
        # 代价：浏览器预览页（/live）看不懂瓦片包 —— 该页面本轮已按要求删除。
        try:
            bgr = _compose_tiles(tiles_hdr, data)
        except _TileError as e:
            return jsonify({"error": f"bad tiles: {e}"}), 400
        if bgr is None:
            # 没有底图可贴（刚起来 / 尺寸对不上）：回 409 让手机端重发整帧。
            return jsonify({"error": "no base frame", "need_full": True}), 409
        # 显示端主动请求整帧（例如窗口刚缩放、缩尺基线作废）→ 也回 409。
        # 手机端收到 409 会把 sentFullFrame 清零，下一帧就发整帧。
        global _request_full
        with _live_lock:
            if _request_full:
                _request_full = False
                print("[实时] 显示端请求整帧 → 回 409 让手机重发")
                return jsonify({"error": "need full frame", "need_full": True}), 409
        # 原始增量包直接转推（零解码、零编码）
        _update_live_tiles(tiles_hdr, data, bgr.shape[1], bgr.shape[0])
    else:
        # 解码放在锁外面做：单步 cv2.imdecode 直接得 BGR，省掉「PIL 解码 → numpy 中转 →
        # RGB2BGR」两段拷贝，高分辨率每帧省一半 CPU，且与节拍器/音频线程竞争更少。
        # cv2.imdecode 解码失败时返回 None（不一定抛异常），必须判空。
        try:
            bgr = cv2.imdecode(np.frombuffer(data, np.uint8), cv2.IMREAD_COLOR)
        except Exception as e:
            return jsonify({"error": f"bad image: {e}"}), 400
        if bgr is None:
            return jsonify({"error": "bad image: decode failed"}), 400

        # 实时画面：原样存下 JPEG 字节，不解码也不重编码，显示开销几乎为零
        _update_live(data, (bgr.shape[1], bgr.shape[0]))
        # 整帧同时作为后续瓦片的底图
        _set_base_frame(bgr)

    # 手机带上来的采集时刻（相对投屏起点的毫秒数）。用它来铺时间轴，
    # 这样网络抖动、两个发送线程的乱序都不会让画面变得忽快忽慢。
    phone_ts = None
    raw_ts = request.headers.get("X-Capture-Ts")
    if raw_ts:
        try:
            phone_ts = int(raw_ts) / 1000.0
        except (TypeError, ValueError):
            phone_ts = None

    with _lock:
        global _size_change_count
        now = time.monotonic()
        _last_frame_ts = now
        _input_rx_ts = now          # ★ #22：真帧到达时刻（/status 的 measured_fps 靠它判活）
        _frame_count += 1
        _arrivals.append(now)
        _update_measured_fps_locked()

        # 默认【不录制】：只有 PC 端点了「● 开始录制」才写文件。
        # 未录制时只更新实时画面（上面 _update_live 已做），帧不入队——
        # 否则开录瞬间队列里的旧帧会混进新录制的时间轴。
        if _recording:
            # 第一帧就把 writer 建起来，之后全部交给节拍器
            if _video_writer is None:
                _create_writer_locked(bgr)
                _size_change_count = 0
            elif (bgr.shape[1], bgr.shape[0]) != _out_size:
                # 手机端切画质档会重建虚拟屏，帧尺寸随之变化。连续 5 帧（剔除
                # 队列里的旧尺寸残帧）确认后：把当前 mp4 **分段落盘**（含音轨
                # 合并），再按新尺寸重开一段——否则 mp4 永远停留在首帧尺寸，
                # 切了画质也看不见效果。
                _size_change_count += 1
                if _size_change_count >= 5:
                    _finish_recording_locked()      # 上一段收尾（含音轨合并）
                    _start_recording_locked(ip)     # 新段视频状态
                    with _audio_lock:
                        _open_audio_segment_locked()  # 新段音频（锚点=现在，与新段视频对齐）
                    _create_writer_locked(bgr)      # 按新尺寸建 writer
                    _size_change_count = 0
                    print("[录制] 画质/分辨率变化，已分段重开录制文件")
            else:
                _size_change_count = 0

            # 换算成"本机时间轴上的时刻"
            if phone_ts is not None:
                if _ts_origin_phone is None:
                    _ts_origin_phone = phone_ts
                    _ts_origin_pc = _rec_start
                frame_time = _ts_origin_pc + (phone_ts - _ts_origin_phone)
            else:
                frame_time = t_recv

            # 两个发送线程可能让帧乱序到达；这里保证时间轴时刻单调不减
            if frame_time < _last_enqueued_ts:
                frame_time = _last_enqueued_ts
            _last_enqueued_ts = frame_time

            # 队列满就丢最旧的（同时计数，方便诊断到底丢了多少）
            if len(_frame_queue) >= FRAME_QUEUE_MAX:
                _frame_queue.popleft()
                _queue_dropped += 1
            _frame_queue.append((frame_time, bgr))

    d = {
        "received": _frame_count,
        "written": _written_count,
        "out_fps": OUTPUT_FPS,
        # ★ #22：没有真帧在来就报 0，不要回退到永不复位的 _live_fps
        "measured_fps": _effective_input_fps(),
    }
    cmds = _drain_remote_cmds()
    if cmds:
        d["cmds"] = cmds
    return jsonify(d)


def _pipeline_info(rx=None):
    """画质链路自检（#4）：把每一级的**尺寸/参数**摊开，一眼看出是哪一级劣化。

    为什么放进 `/status`：用户报「最高画质依旧糊」时，光看现象分不清是
      ① 手机码率被 ABR 打到底；② 手机编码器降级到小尺寸；③ PC 解码/JPEG 二次编码；
      ④ 窗口缩放插值。这四个数都在这里，直接 curl /status 就能判断。
    """
    try:
        with _live_lock:
            lw, lh = _live_w, _live_h
            lb = _live_bytes
            tiles = _live_is_tiles
            ts = _live_ts
        with _h264_lock:
            dw, dh = _h264_w, _h264_h
            decoded = _h264_frames_decoded
            running = _h264_proc is not None
            cmd = list(_h264_cmd)
        fps = _effective_input_fps()
        # ★ Round2 #1：`rx` 由 api_status 统一算一次再传进来（省一次快照，两处数字一致）
        if rx is None:
            rx = _rx_snapshot()
        return {
            # 上游：手机编码器实际输出尺寸（4 对齐）＋ ffmpeg 解码是否在跑
            "source": "h264" if running else ("tiles" if tiles else "jpeg"),
            "h264_decoder": bool(running),
            "decoder_size": [dw, dh],
            # ★ 2026-10-28：显示端上报的画布尺寸 / 解码器实际输出尺寸
            "live_target": [_live_target_w, _live_target_h],
            "decoder_out": [_live_out_w, _live_out_h],
            "decoded_frames": decoded,
            # 解码端参数（定死的，只读展示；⛔ 别按这个去"优化" -q:v，见 PITFALLS §T2）
            "decoder_argv": cmd,
            # 中间：/stream 正在推出的那一帧
            "live_size": [lw, lh],
            "live_bytes": lb,
            "live_is_tiles": bool(tiles),
            "live_jpeg_quality": _LIVE_JPEG_QUALITY,   # 瓦片/Miracast 路径二次编码质量
            "live_age": (round(time.monotonic() - ts, 2) if ts else None),
            # 端到端：真帧输入帧率（0 = 没有帧在来）
            "input_fps": fps,
            # 录制：这一段在录哪一路 + 被覆盖掉的待解码帧数（诊断用）
            "record_mode": _rec_mode,
            "rec_h264_dropped": _rec_h264_dropped,
            # ★ Round2 #1：**此刻实际在收哪一路**（按收到的帧类型判断，不看开关状态）
            #   仅音频时应该是 "none" / 0.0；不为 0 就是"手机还在发画面"的铁证。
            "rx_path": (rx.get("video_codec") or "none"),
            "rx_video_bytes_per_s": rx.get("video_bytes_per_s", 0.0),
            "rx_audio_bytes_per_s": rx.get("audio_bytes_per_s", 0.0),
        }
    except Exception as e:
        return {"error": str(e)}


@app.route("/status", methods=["GET"])
def api_status():
    # 先在外面读实时数据：两把锁不嵌套，避免锁序颠倒
    with _live_lock:
        live = {
            "w": _live_w,
            # ★ 2026-10-25（audio-chain / 问题#7）：**真实画面帧**静默秒数。
            #   `age`（下面那个）用的是 `_live_ts` —— 占位图 `_set_live_placeholder()`
            #   也会刷新它，所以不能用它判断"手机还发不发帧"。`rx_age` 只由
            #   `_frame_rx_ts` 得出（只有手机真帧才写），是 /clear_frame 的前置条件。
            #   None = 本会话还没收到过真帧。
            "rx_age": (round(time.monotonic() - _frame_rx_ts, 3)
                       if _frame_rx_ts else None),
            "h": _live_h,
            # ★ #22：画面停掉后 _live_fps 会永远停在最后一个计数值 →
            #   距上一帧超过 2 秒就报 0（"帧率没清空"就是这个）。
            "fps": (_live_fps if (_live_ts and time.monotonic() - _live_ts <= 2.0) else 0.0),
            "bytes": _live_bytes,
            "clients": _live_client_count(),
            "ctrl": _ctrl_ready,
            "age": (round(time.monotonic() - _live_ts, 1) if _live_ts else None),
        }

    # ⚠️ 顺序：先在**不持 _lock** 的时候算 pipeline（它自己会拿 _live_lock/_h264_lock），
    #    再进 _lock 组装响应 —— 避免持 _lock 时去抢另外两把锁（锁序颠倒的风险）。
    # ★ Round2 #1：rx 快照也只在这里算一次，pipeline 复用它（同一个数字口径）。
    rx = _rx_snapshot()
    pipe = _pipeline_info(rx=rx)
    # ★ 2026-10-28：流控/自救快照（同样在不持 _lock 时算，_flow_lock 只护自己那几个计数）
    _fq, _fage, _fneed = _flow_snapshot()
    xfer = {
        "gen": _phone_gen,              # 手机端当前流纪元（重建时 +1）
        "seq": _phone_seq,              # 最近收到的批次序号
        "seq_gaps": _flow_seq_gaps,     # 序号跳变次数（>0 说明有批次没到）
        "stale_gen": _flow_stale_gen,   # 旧纪元在途批次被丢弃的数量
        "queued_bytes": _fq,            # 积压代理量（喂进解码器但还没解出）
        "receiver_age_ms": _fage,       # 距上次解出帧的毫秒数
        "need_key_pending": _fneed,     # 是否还有待下发的 IDR 请求
        "need_key_count": _flow_need_key_count,
        "one_way_ms": _flow_one_way_ms(),   # 相对单向延迟（最小偏移法，绝对值无意义）
    }

    with _lock:
        return jsonify({
            "recording": _recording,
            "recording_id": _recording_id,
            "received": _frame_count if _recording else 0,
            "written": _written_count if _recording else 0,
            "out_fps": OUTPUT_FPS,
            # ★ #22：没有真帧在来就是 0（不再回退到陈旧的 _live_fps）
            "measured_fps": _effective_input_fps(),
            "elapsed": round(time.monotonic() - _rec_start, 1) if _recording else 0,
            # ★ #22/#21：这一段到底在录哪一路（"phone" / "scrcpy" / None）
            "record_mode": _rec_mode,
            "active_client": _active_client,
            # 最近一次上报的投屏模式（0=音视频 1=仅音频 2=仅画面），
            # 「手机屏幕」窗口据此决定是否启用键盘转发
            "mirror_mode": _mirror_mode,
        # 2026-10-24：手机走哪条链路（true=原始投屏/手机采集，false=scrcpy）
        # live_window 据此决定要不要起 scrcpy、以及显示 view 还是等 scrcpy 画面
        "capture_video": _capture_video,
            # "有手机正在推流"（画面或音频任一到达即为真）。仅音频模式没有帧，
            # 桌面页以前只看 active_client，导致仅音频既不弹窗也显示"投屏手机 无"。
            "session": _active_client is not None,
            "queue": len(_frame_queue),
            "queue_dropped": _queue_dropped,
            "queue_popped": _popped_count,
            "live": live,
            "pipeline": pipe,          # ★ #4：画质链路逐级自检（尺寸/帧率/解码参数）
            # ★ Round2 #1（2026-10-26）：按流分类的**接收速率**。
            #   判据：仅音频时 video_bytes_per_s 必须是 0；不为 0 = 手机还在发画面。
            #   含被 204 丢掉的部分（video_dropped_*），否则"发了但被丢"看不见。
            "rx": rx,
            # ★ 2026-10-28：流控与自救（画质自适应现在靠它，不再只看 RTT）
            "xfer": xfer,
            "last_files": _recorded_files[:5],
            "audio": {
                "recording": _audio_active,
                "listeners": _audio_stream_clients,   # 试听连接数（手机端用它判断互斥）
                "rate": _audio_rate,
                "ch": _audio_ch,
                "chunks": _audio_chunks,
                "bytes": _audio_bytes,
                # ★ 2026-10-25（audio-chain / 问题#10）：音频源代次 —— 客户端
                #   （AudioMonitor）看到它变了就 reprime（清本地缓冲重预填充 + 淡入），
                #   避免换源后"旧尾巴 + 新头"拼接爆音。
                "gen": _audio_gen,
                # ★ 问题#1：#_audio_stream_q 满而丢掉的最旧块数。>0 说明 PC 端
                #   跟不上手机发送速率（会表现为"咔 / 爆破音"），排障用。
                "stream_dropped": _audio_stream_dropped,
                # ★ 问题#1 诊断：试听队列当前积压块数（≈ 延迟/60ms）。
                #   和 stream_dropped 一起看就能区分"积压"还是"真丢块"。
                "qdepth": _audio_stream_q.qsize(),
                "seconds": round(
                    _audio_bytes / float(_audio_rate * _audio_ch * (_audio_bits // 8)), 2
                ) if _audio_active else 0,
                "last_files": _audio_files[:5],
            },
        })


@app.route("/output/<path:filename>", methods=["GET"])
def api_output(filename):
    return send_from_directory(OUTPUT_DIR, filename, as_attachment=False)


@app.route("/stream", methods=["GET"])
def stream():
    """
    实时流：把手机传来的画面推给「手机屏幕」窗口。

    ── 方案 A（2026-10-17）：两种帧都原样转推，服务端**零编解码** ──
    · 整帧路径：手机发来完整 JPEG → 直接塞进 MJPEG part（Content-Type: image/jpeg）。
    · 瓦片路径：手机发来增量包（X-Tiles 头 + 拼接的瓦片 JPEG）→ **原样**塞进
      MJPEG part，但 Content-Type 用自定义的 `application/x-ph-tiles`，
      并在头里带上 `X-Tiles`、`X-Frame-W`、`X-Frame-H`、`X-Seq`。
      窗口收到后自己解码变化的瓦片并贴到自己的帧缓冲上（见 live_window.py）。

    为什么这么改：以前瓦片路径要在服务端 cv2.imencode() 把整帧重新编码一遍，
    实测就是卡顿元凶（540p 89ms/11fps、720p 122ms/8fps、1080p 312ms/3fps）。
    现在服务端每帧只做一次 dict 取值 + socket 转发。
    """
    def gen():
        global _live_clients

        global _live_session_seq
        if _live_client_count() >= MAX_LIVE_CLIENTS:
            print(f"[实时] 已有 {_live_client_count()} 个观看端，拒绝新连接")
            return
        with _live_sessions_lock:
            _live_session_seq += 1
            _sid = _live_session_seq
            _live_sessions[_sid] = time.monotonic()
        print(f"[实时] 观看端接入，当前 {_live_client_count()} 个")

        try:
            last = None
            last_send = 0.0
            # ══════════════════════════════════════════════════════════
            # 抗抖动 + 延迟上限（2026-10-18 重写，目标 2）
            # ──────────────────────────────────────────────────────────
            # 【为什么推翻原来的"节拍器"方案】
            # 第一版用 next_due 节拍器按 1/60s 吐帧，实测**灾难性**：
            #   · 手机端一个 /upload 含 8~9 帧，解码 45~50fps；
            #   · 节拍器只吐 15~20fps → 队列瞬间堆满 64 帧；
            #   · 队列满后 popleft 静默丢帧，可 /stream 还在按老节奏吐
            #   → 用户看到"最低画质延迟 3~4 秒 + 撕裂"，比不缓冲还糟。
            # 根因：节拍器的输出速率**低于**输入速率，任何缓冲都会积压。
            #
            # 【新方案：不节拍，只限延迟】
            #   核心认识：/stream 是 MJPEG over HTTP，客户端本来就是"收到就显示"。
            #   我们唯一该做的是**保证队列里没有陈旧帧**，而不是重新发明播放时钟。
            #   所以：
            #     1. 队列长度超过 maxq 时，**丢掉最旧的**（不是中间、不是最新）——
            #        丢最旧=只保留最新画面，延迟自然被压到 maxq 帧；
            #     2. 有帧就立刻 yield，不 sleep、不算 next_due；
            #     3. maxq 按"目标延迟"换算：maxq 帧 ≈ maxq * 16.7ms 延迟。
            #   这样输出速率 = 解码速率（因为从不主动限速），
            #   延迟上限 = maxq * 帧间隔，是**硬保证**，不会随网络恶化而膨胀。
            # ──────────────────────────────────────────────────────────
            # ── 输出模型：/stream 按 60Hz 取「最新一帧」并推出 ──
            #
            # 为什么回到 `_live_jpeg` 覆盖模型而不是自建队列：
            #   · 队列模型在**多消费者**下必然互相偷帧（一队一取，谁也拿不全），
            #     而「手机屏幕」窗口 + 浏览器/自检可能同时连着；
            #   · 覆盖模型下大家读同一个 `_live_jpeg` 槽位，互不干扰、永不积压；
            #   · 投屏要的是"此刻最新画面"，旧帧本就该丢 —— 覆盖正是干这个的。
            # 帧的新鲜度由**上游生产者**（解码线程 _update_live）保证：
            #   它每解出一帧就覆盖 `_live_jpeg`，所以这里永远拿到最新的。
            while True:
                # ★ P0-2：每轮刷一次心跳。TTL 清理靠的就是这个时间戳 ——
                #   以前只在注册时写一次，于是任何连接 8 秒后都被当成死连接删掉，
                #   live.clients 在**正常观看时恒为 0**（MAX_LIVE_CLIENTS 保护也跟着失效）。
                _live_session_touch(_sid)
                with _live_lock:
                    tiles = _live_tiles
                    jpg = _live_jpeg
                    is_tiles = _live_is_tiles
                now = time.monotonic()

                if is_tiles and tiles is not None:
                    # 增量包：原样转推（除了头部信息，不做任何处理）
                    payload = tiles["body"]
                    marker = (tiles["seq"], tiles["header"])
                    if marker is not last or now - last_send >= LIVE_KEEPALIVE_SEC:
                        last = marker
                        last_send = now
                        yield (b"--frame\r\n"
                               b"Content-Type: application/x-ph-tiles\r\n"
                               b"X-Tiles: " + tiles["header"].encode("ascii", "replace") + b"\r\n"
                               b"X-Frame-W: " + str(tiles["w"]).encode() + b"\r\n"
                               b"X-Frame-H: " + str(tiles["h"]).encode() + b"\r\n"
                               b"X-Seq: " + str(tiles["seq"]).encode() + b"\r\n"
                               b"Content-Length: " + str(len(payload)).encode() + b"\r\n\r\n"
                               + payload + b"\r\n")
                elif jpg is not None:
                    # 整帧（含 H.264 解出的 JPEG）：原始 JPEG 直接转推。
                    # `jpg is not last` 是去重——同一帧不重复发；
                    # 生产者覆盖 _live_jpeg 后这里立刻拿到新帧。
                    if jpg is not last or now - last_send >= LIVE_KEEPALIVE_SEC:
                        last = jpg
                        last_send = now
                        yield (b"--frame\r\n"
                               b"Content-Type: image/jpeg\r\n"
                               b"Content-Length: " + str(len(jpg)).encode() + b"\r\n\r\n"
                               + jpg + b"\r\n")
                # ── 等待下一帧（2026-10-18 P0-1：事件驱动）──────────────────
                #
                # 【演进过程，别再走回头路】
                #   v1  time.sleep(1.0/LIVE_FPS) 固定睡 16.67ms
                #       → 与写端 95Hz 覆盖被 GIL 抖动耦合，读端节奏被拉到 31ms 级。
                #   v2  with _live_cond: _live_cond.wait(timeout=1.0/LIVE_FPS)
                #       → 实测**反而更慢**：本机 cond.wait(16.7ms) 中位数 31.3ms，
                #          而同进程 time.sleep(16.7ms) 只要 17.5ms。
                #          ⚠️ 根因：Windows 上 threading.Condition.wait() / Event.wait()
                #            走的是锁+CVP 路径，**不吃 timeBeginPeriod(1)**，
                #            照样被 15.6ms 粗定时器量化；而 Sleep() 吃。
                #            实测对照（python38, timeBeginPeriod(1) 生效后）：
                #              cond.wait   31.3ms   Event.wait 31.4ms
                #              time.sleep   17.5ms   ctypes Sleep(17) 17.7ms
                #   v3  现在这个：短轮询 + 序号跳变检测（下面）
                #
                # 【v3 做法】以 1ms 粒度轮询"帧序号是否变过"，最多等到一帧时间：
                #   · 有新帧 → 立刻醒（实测 min 0.01ms），不等满 16.67ms；
                #   · 没新帧 → 最多睡到 1.0/LIVE_FPS，行为与 v1 的上限一致。
                #   既不引入队列/节拍器（2026-10-18 实测延迟 3~4 秒，已废弃），
                #   也不动覆盖模型与 `jpg is not last` 去重。
                #
                # ⚠️ 为什么用 _live_seq 而不是 _live_ts 判断"来过新帧"：
                #   单调计数器不会漏判；_live_ts 相同时间戳的两帧会被当成没更新。
                with _live_lock:
                    seq0 = _live_seq
                deadline = time.monotonic() + 1.0 / LIVE_FPS
                while True:
                    with _live_lock:
                        if _live_seq != seq0:
                            break
                    if time.monotonic() >= deadline:
                        break
                    time.sleep(_LIVE_POLL_SEC)
        finally:
            _live_session_drop(_sid)
            print(f"[实时] 观看端断开，剩余 {_live_client_count()} 个")

    # ⚠️⚠️ `direct_passthrough = True` 是 /stream 能跑满 60fps 的关键
    #      （2026-10-18 实测：不加它 28fps，加了 56fps）
    #
    # 【为什么】werkzeug 的 Response 默认会把生成器吐出的每一块送进
    #   `_iter_encoded()` / 缓冲层做"编码 + 聚拢"，我们吐的本来就已经是
    #   完整的 bytes，这层纯属白做一遍；而且它会把小块**攒起来再发**
    #   （凑够一定大小才 flush），于是 16.7ms 一帧的节奏被打乱、
    #   实测只剩 28 次/秒。加上 direct_passthrough 后 werkzeug 直接
    #   把生成器的 bytes 写进 WSGI 输出，不再改内容、不再攒块。
    resp = Response(gen(), mimetype="multipart/x-mixed-replace; boundary=frame")
    resp.direct_passthrough = True
    # 关掉中间层缓存/缓冲，长连接流不需要靠它
    resp.headers["Cache-Control"] = "no-store, no-cache, must-revalidate"
    resp.headers["X-Accel-Buffering"] = "no"      # 万一被 nginx 之类代理，别攒
    return resp


@app.route("/frame.jpg", methods=["GET"])
def frame_jpg():
    """最新一帧（单张 JPEG）。低带宽/排障用。

    ⚠️ 方案 A 后瓦片路径下这里返回的是**最后一次整帧**（瓦片包无法当单张图用）；
    要么是首帧，要么是最近一次退回整帧的那张。窗口不用它，仅自检/排障。

    ★ 2026-10-25（#21 修复）：**不再**先看 `_discard_video()` 就 204。
      原来那句早退让"画面查看"在原始投屏链路上也跟着一起废（手机在传帧、
      但 `capture_video` 还没上报时，连排障拿一帧都做不到）。
      现在判据只有一条：**手里有没有画面**。scrcpy 链路本来就没有帧
      （手机不采集），所以依旧 204，行为不变。
    """
    with _live_lock:
        jpg = _live_jpeg
    if jpg is None:
        return Response(status=204)
    resp = Response(jpg, mimetype="image/jpeg")
    resp.headers["Cache-Control"] = "no-store, no-cache, must-revalidate"
    return resp


#: /clear_frame 的默认"静默门槛"（秒）。手机真帧停发超过这么久才允许清残帧。
#: 0.3s 的依据：原始投屏链路上手机是 20~60fps 连续发帧，任何 300ms 的真空
#: 都只可能是"它已经停了"。取太大会让用户看到残帧多留一会儿，取太小则可能在
#: 帧间隔抖动（H.264 关键帧那一拍 PC 端解码慢）时误判 —— 0.3s 有 6~18 帧的余量。
CLEAR_FRAME_MIN_SILENCE = 0.3


@app.route("/clear_frame", methods=["POST"])
def api_clear_frame():
    """把「最后一帧」从**服务端**清掉（问题#7：原始投屏 → scrcpy 热切换残帧）。

    ## 为什么必须有这个接口
    scrcpy 链路下 `/upload` 直接 204，没有任何生产者再写画面；但上一帧一直躺在
    `_live_jpeg` / `_live_tiles` 里，而 `/stream` 是**覆盖模型 + 1s 保活复读**
    （`jpg is not last or now - last_send >= LIVE_KEEPALIVE_SEC`）——
    于是「手机屏幕」窗口每秒都会收到同一张旧帧并重画一遍。
    **只在窗口侧清没用，1 秒后又"复活"**，所以必须服务端把槽位清空。

    ## 什么时候允许清（绝不误清活画面）
    唯一判据：**真实画面帧**静默 ≥ `min_silence` 秒。
    `_frame_rx_ts` 只由 `_update_live()` / `_update_live_tiles()` 写（= 手机真帧），
    `_set_live_placeholder()` 那张占位图**不算**。手机还在原始链路上发帧时这个
    时间戳一直在刷新 → 恒 409，调用方（live_window）会重试到手机真的停下来为止。

    参数：`min_silence`（秒，默认 0.3，夹到 0.05~10）
    返回：200 `{"cleared":true,"had_frame":bool,"quiet":0.42}`
          409 `{"cleared":false,"reason":"still_receiving","quiet":0.05}`
    """
    global _live_jpeg, _live_tiles, _live_w, _live_h, _live_bytes, _live_ts
    global _live_is_tiles, _live_seq
    try:
        min_sil = float(request.args.get("min_silence", CLEAR_FRAME_MIN_SILENCE))
    except (TypeError, ValueError):
        min_sil = CLEAR_FRAME_MIN_SILENCE
    min_sil = max(0.05, min(10.0, min_sil))
    with _live_lock:
        quiet = (time.monotonic() - _frame_rx_ts) if _frame_rx_ts else None
        # 从没收到过真帧 → 静默时间视作"足够久"（没有活画面可误清）
        if quiet is not None and quiet < min_sil:
            return jsonify({"cleared": False, "reason": "still_receiving",
                            "quiet": round(quiet, 3)}), 409
        had = (_live_jpeg is not None) or (_live_tiles is not None)
        _live_jpeg = None
        _live_tiles = None
        _live_is_tiles = False
        _live_w = 0
        _live_h = 0
        _live_bytes = 0
        _live_ts = 0.0
        _live_seq += 1          # 唤醒 /stream 的等待循环（槽位变了）
        print("[实时] 已清空最后一帧（真实帧静默 %s ≥ %.2fs，原有帧=%s）"
              % ("%.2fs" % quiet if quiet is not None else "无真帧", min_sil, had))
        return jsonify({"cleared": True, "had_frame": bool(had),
                        "quiet": round(quiet, 3) if quiet is not None else None})


@app.route("/request_full", methods=["POST"])
def request_full():
    """显示端请求一张整帧（方案 A 的配套接口）。

    什么时候需要：窗口刚打开、或窗口被缩放导致**缩尺基线作废**时，窗口贴不了
    增量包，而手机在增量模式下没有理由主动发整帧 —— 没有这个接口画面会永久卡住。
    置位后，手机**下一次**瓦片上传会收到 409，它据此清掉 sentFullFrame，
    再下一帧就发整帧回来。
    """
    global _request_full
    with _live_lock:
        _request_full = True
    return jsonify({"ok": True})


@app.route("/", methods=["GET"])
def index():
    banner = "端口 5423 &nbsp;|&nbsp; 不限时（手机点停止才停）&nbsp;|&nbsp; 固定 60fps &nbsp;|&nbsp; 画面+内部声音"
    return """<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>投屏录屏 PC 端</title>
<style>body{font-family:monospace;background:#111;color:#0f0;padding:40px}
h1{color:#0f0}.ok{color:#0f0}.err{color:#f55}</style>
</head><body>
<h1>PhoneHub 投屏录屏 - PC 端</h1>
<p>""" + banner + """</p>
<p style="color:#aaa">（画面请用桌面端的「打开手机屏幕窗口」查看；浏览器预览页已移除）</p>
<pre id="log"></pre>
<script>
function refresh(){
  fetch('/status').then(r=>r.json()).then(function(d){
    var el=document.getElementById('log');
    var status=(d.recording)?('<span class="ok">[REC] 录制中 #'+d.recording_id+'</span>')
                            :('<span class="err">o 待机</span>');
    el.innerHTML='状态：'+status
      +'<br>收到帧：'+d.received+'  写入帧：'+d.written
      +'<br>输出帧率：'+d.out_fps+' fps（固定）  实测输入：'+(d.measured_fps||'-')+' fps'
      +'<br>已录制：'+d.elapsed+'s  客户端：'+(d.active_client||'-');
    if(d.last_files.length){
      var list='<br><br>最近录制:<br>';
      d.last_files.forEach(function(f){
        list+='<a href="/output/'+f.filename+'" target="_blank" style="color:#0ff">'
              +f.filename+'</a> ('+f.frames+'帧, '+f.duration+'s, '+f.fps+'fps)<br>';
      });
      el.innerHTML+=list;
    }
  });
}
refresh();
setInterval(refresh, 1000);
</script></body></html>"""


# ── 嵌入式启停接口（桌面 app 使用）────────────────────────────────
# 参考工程是"命令行起一个进程"，这里多给一组函数让桌面 app 能在自己进程里以线程方式
# 启停同一套服务。命令行运行（__main__ 分支）依旧走 app.run，行为不变。
_run_lock = threading.Lock()
_http_server = None
_server_thread = None


def start_server_thread(port=None, host="0.0.0.0"):
    """在后台线程里起 HTTP 服务；返回 True 表示已启动（或本来就在跑）。"""
    global _http_server, _server_thread, PORT
    if port:
        PORT = int(port)
    with _run_lock:
        if _server_thread is not None and _server_thread.is_alive():
            return True
        # ⚠️ 必须在服务起来之前调：/stream 的 60Hz 循环靠它才不会被
        #    Windows 的 15.6ms 粗定时器量化成 31ms（帧率会掉到 32fps）。
        _raise_timer_resolution()
        try:
            # ⚠️ 用 waitress，不用 Werkzeug 开发服务器（2026-10-22 实测结论）。
            #    Werkzeug 2.2 的 dev server **强制 `Connection: close`** —— 即使按文档把
            #    `WSGIRequestHandler.protocol_version` 提成 "HTTP/1.1"，响应头照样是 close、
            #    socket 每帧重建（实测 http.client 两次请求都拿到新 socket）。
            #    后果：手机每发一帧就新建一条 TCP，跑一会儿 netstat 几千条 TIME_WAIT，
            #    帧率被连接建立开销拖死。waitress 原生支持 HTTP/1.1 keep-alive，
            #    主服务 58627 本来就在用它（requirements 已钉 waitress==3.0.0）。
            from waitress import create_server
            _http_server = create_server(app, host=host, port=PORT, threads=8,
                                         channel_timeout=120, connection_limit=200)
        except Exception as e:
            print(f"[投屏服务] 启动失败: {e}")
            return False
        # 服务刚起来时，本进程还没有自己的窗口 → 此时存在的 live_window 都是上次遗留的孤儿
        _kill_stale_live_windows()
        _ensure_threads()
        _server_thread = threading.Thread(target=_http_server.run,
                                          daemon=True, name="mirror-http")
        _server_thread.start()
        print("=" * 50)
        print("  PhoneHub 投屏录屏 PC 端（内嵌于桌面 app）")
        print(f"  监听端口: {PORT}")
        print(f"  录制时长: 不限时，直到手机调用 /stop（点「停止投屏」）")
        print(f"  输出帧率: 固定 {OUTPUT_FPS} fps")
        print(f"  输出目录: {os.path.abspath(OUTPUT_DIR)}")
        print("=" * 50)
        return True


def stop_server():
    """停掉 HTTP 服务。

    参考工程设计是"手机点停止投屏才收尾"，但桌面 app 退出时必须把进行中的录制
    收尾落盘：否则 .pcm 句柄、cv2.VideoWriter 不释放，正在录的文件缺 moov 无法播放。
    这里：(1) 若仍在录制则收尾（分段/合音轨走后台线程，不卡）；(2) join 等后台
    合音轨线程落盘（限时）；(3) 再关掉 HTTP server。
    """
    global _http_server, _server_thread
    server = _http_server
    _http_server = None
    _server_thread = None

    # 0) 关掉 H.264 解码子进程（否则 ffmpeg.exe 会一直挂在后台占着管道）
    try:
        with _h264_lock:
            _h264_kill_locked()
    except Exception:
        pass

    # 1) 收尾活动录制（内部已异步合音轨，只做毫秒级 + 几秒音频收尾）
    try:
        with _lock:
            _finish_recording_locked()
    except Exception as e:
        print(f"[投屏服务] 退出前收尾录制出错: {e}")

    # 2) 限时等后台合音轨线程落盘（max 15s，避免退出即泄漏缺 moov）
    _drain_finalizers()

    # 3) 关掉「手机屏幕」子窗口进程（否则桌面 app 退出后它仍留在任务栏）
    kill_live_window()

    # 4) 关掉 HTTP server
    if server is None:
        return
    try:
        # waitress 用 close() 停服务（Werkzeug 的 Server 才是 shutdown()）
        try:
            server.close()
        except Exception:
            server.shutdown()
        # waitress 的 server 只有 close()，没有 WSGI 那套 server_close()。
        # 以前这里直接调 server_close → 每次退出都打印 "停止出错: 'TcpWSGIServer'
        # object has no attribute 'server_close'"（2026-10-23 修）。
        if hasattr(server, "server_close"):
            server.server_close()
        elif hasattr(server, "close"):
            server.close()
        print("[投屏服务] 已停止")
    except Exception as e:
        print(f"[投屏服务] 停止出错: {e}")
    finally:
        # 还回定时器精度：一直占着会让整机（含别的程序）保持 1ms tick，耗电。
        _restore_timer_resolution()


def is_server_running():
    return _server_thread is not None and _server_thread.is_alive()


def open_live_window():
    """"打开手机屏幕"窗口（桌面 app 的按钮用，忽略 PHONEHUB_LIVE_WINDOW 开关）。"""
    _open_live_window(force=True)


def is_live_window_open():
    """「手机屏幕」窗口进程是否还活着（用于桌面页检测"关窗口自动停止投屏"）。"""
    global _live_window_proc
    return _live_window_proc is not None and _live_window_proc.poll() is None


def _close_scrcpy_window():
    """给 scrcpy 窗口发 WM_CLOSE，让它自己正常退出（比 taskkill 干净）。

    2026-10-24（用户要求）：手机端点「停止投屏」时，电脑端那扇 scrcpy 窗口也必须关掉，
    否则会留一个停住的画面窗口在那儿。
    """
    try:
        import ctypes
        from ctypes import wintypes
        u = ctypes.windll.user32
        u.FindWindowW.restype = wintypes.HWND
        hwnd = u.FindWindowW(None, SCRCPY_WINDOW_TITLE)
        if hwnd:
            WM_CLOSE = 0x0010
            u.PostMessageW(int(hwnd), WM_CLOSE, 0, 0)
            print("[投屏] 已请求关闭 scrcpy 窗口")
    except Exception as e:
        print("[投屏] 关闭 scrcpy 窗口失败:", e)


def kill_live_window():
    """关掉「手机屏幕」子窗口进程。

    它是独立进程，桌面 app 退出不会连带结束它；不处理的话退出后它会作为孤儿窗口
    留在任务栏，看起来就像"程序没关掉"。桌面 app 退出时调用本函数一并收掉。
    """
    global _live_window_proc
    proc = _live_window_proc
    _live_window_proc = None
    if proc is None:
        return
    try:
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=2)
            except Exception:
                proc.kill()
    except Exception:
        pass


if __name__ == "__main__":
    _ensure_threads()
    print("=" * 50)
    print("  PhoneHub 投屏录屏 PC 端")
    print(f"  监听端口: {PORT}")
    print(f"  录制时长: 不限时，直到手机调用 /stop（点「停止投屏」）")
    print(f"  输出帧率: 固定 {OUTPUT_FPS} fps")
    print(f"  输出目录: {os.path.abspath(OUTPUT_DIR)}")
    print("=" * 50)
    # 单独跑本文件时也走 waitress（和桌面 app 内嵌路径一致），
    # 否则这一条仍会落在 Werkzeug dev server 上、没有 keep-alive。
    from waitress import serve as _wserve
    _wserve(app, host="0.0.0.0", port=PORT, threads=8,
            channel_timeout=120, connection_limit=200)
