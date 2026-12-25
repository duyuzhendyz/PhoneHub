"""
电脑端的"手机屏幕"窗口 —— 投屏过程中实时显示手机画面 + 本地实时试听手机内部声音。

用法：
    python live_window.py [端口]        默认端口 5423
    （推荐用 pythonw.exe 启动，不会带一个黑色控制台窗口）

特性：
  · 默认不置顶（按 T 切换置顶），可以拖动到屏幕任意位置
  · 自适应窗口大小（画面按比例缩放，不变形）
  · 顶部状态条：分辨率 / 实际显示帧率 / 帧大小 / 连接状态
  · 底部「🔊 声音」开关：默认开启，本地声卡直接试听手机内部声音
  · 底部「● 录制 / ■ 停止」：**默认不录制**，点按钮才开始写文件
    （手机只管推流；"仅音频"模式下开录只出 mp3）
  · 反向控制：左键=点击、按住拖动=滑动；右键点两个位置 = 两点滑动（无需按按钮）；
    「两点滑动」按钮 = 左键依次点两个位置；方向键微调注入偏移、Home 归零
  · Esc 关闭；F 切换全屏；T 切换置顶
  · 帧是直接从 PC 端服务的 /stream 拿的原始 JPEG，不解码重编码，延迟很低

## 2026-10-07：窗口层从 Tkinter 迁到 PyQt5

迁移原因：主程序（main.py / 控制面板）已经是 Qt + 全局 QSS，投屏窗口还留在 Tk →
同一个软件里两套皮，两边的浅色/深色、字体、标题栏全对不上。

保留不动的部分（**别在迁移时顺手改这些**）：
  · `AudioMonitor`（环形缓冲 / 预填充 / 淡入淡出 / 重采样）—— 音频链路与 UI 无关；
  · `reader_thread` / `parse_mpjpeg` 收流逻辑；
  · 所有 HTTP 端点、`PHONEHUB_MIRROR_TOKEN` / `PHONEHUB_MIRROR_PORT` 环境变量契约、
    命令行第一个参数=端口 —— mirror_server.py 靠这些拉起本进程；
  · 每帧的 draft() + BOX/BILINEAR 缩放策略（耗时实测见 _smoke_mirror_render.py：
    这台 i5-4210U 上 LANCZOS 是每帧大头，BOX 快 2~4 倍）。

Qt 侧的纪律：
  · **后台线程一律不碰控件**。音频/网络线程只发信号（`_toast_msg` / `_audio_msg`），
    由 Qt 主线程在事件循环里落地 —— 直接跨线程 setText 会随机崩。
  · 明暗只有一个入口：`ui.palette.is_dark()`，本文件不判断主题名字符串。
  · 系统标题栏不吃 QSS，必须单独 `apply_dark_title_bar()`（走 DWM）。
"""

import io
import json
import os
import re
import sys
import threading
import time
import subprocess

import numpy as np
import requests
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

# 黑框修复：本窗口进程由 pythonw 拉起，里面的 adb 调用（切输入法等）不能弹黑框，
# 见 nowin.py。
try:
    import nowin
    nowin.install()
except Exception:
    pass

import win_priority                                   # noqa: E402

try:
    import sounddevice as sd
except Exception:
    sd = None

HERE = os.path.dirname(os.path.abspath(__file__))
CALIB_PATH = os.path.join(HERE, "calib.json")   # 注入偏移校准（相对工程，可移植）

#: 投屏窗口的**用户设置**（桌面设置页写、本进程只读，2s 一次按 mtime 热生效）：
#:   · mirror_top_bar (bool, 默认 True)                    —— #18「是否开启投屏顶部栏」
#:   · scrcpy_clarity ("low"/"medium"/"high", 默认 medium) —— #13，scrcpy-bridge 自己读
#: ⚠️ 与 desktop/settings.json（secret_token / port，桌面 app 自己的运行配置）
#:    **不是**同一个文件：那个是程序配置，这个是「用户设置」，跟主题一样放用户目录。
UI_SETTINGS_FILE = os.path.join(
    os.path.expanduser("~"), "PhoneHub", "data", "settings.json")


def _read_ui_settings():
    """读 ~/PhoneHub/data/settings.json（读不到 / 不是 dict → 空 dict，绝不抛）。"""
    try:
        with open(UI_SETTINGS_FILE, "r", encoding="utf-8") as f:
            d = json.load(f)
        return d if isinstance(d, dict) else {}
    except Exception:
        return {}

# PhoneHub 输入法的组件名（adb `ime` 命令用这个 id）
PHONE_IME_ID = "com.phonehub/.PhoneHubIME"

def _cli_port():
    """命令行第一个参数 = 端口（`mirror_server.py` 靠它拉起本进程）。

    ⚠️ 2026-10-25（qa-harness 反馈，实际把自测台跑崩过）：
    原来直接 `int(sys.argv[1])` —— 一旦有人把本文件**当模块 import** 而宿主进程自己
    带了别的 CLI 参数（例如 `run_all.py --only D6`），这里会 `ValueError: '--only'`
    直接在 import 阶段炸掉。现在只在"第一个参数确实是纯数字"时才当端口，
    否则安静退回环境变量 / 默认 5423。
    契约不变：第一个位置参数是整数端口时照旧生效，`PHONEHUB_MIRROR_PORT` 也照旧。
    """
    try:
        if len(sys.argv) > 1 and str(sys.argv[1]).strip().isdigit():
            return int(str(sys.argv[1]).strip())
    except Exception:
        pass
    try:
        return int(os.environ.get("PHONEHUB_MIRROR_PORT", "5423"))
    except Exception:
        return 5423


PORT = _cli_port()
BASE = "http://127.0.0.1:%d" % PORT


def _log(msg):
    """安全日志：pythonw.exe 下 sys.stdout 是 None，直接 print 会炸。

    ⚠️ 为什么这条在 Qt 版里格外要紧：mirror_server 优先用 pythonw.exe 拉起本进程
    （不闪黑色控制台），此时 `print()` → AttributeError。而本文件的日志点大多在
    QTimer 槽函数里 —— PyQt5 里槽函数抛异常会**直接 abort 整个进程**
    （tkinter 时代只是往 stderr 打一行），窗口会毫无征兆地消失。
    """
    try:
        if sys.stdout is not None:
            print(msg, flush=True)
    except Exception:
        pass
    # ⚠️ 必须落盘（2026-10-22）：pythonw 下 sys.stdout 是 None，只 print 等于**什么都没记**。
    #    窗口起不来时这是唯一线索。
    # ⚠️ 双写（2026-10-23 用户要求）：
    #   ① ~/PhoneHub/live_window.log      —— 用户自己看
    #   ② <工程>/desktop/.cache/live_window.log —— Agent 看
    #      （受限沙箱里用户目录可能不可写，工程内这份一定写得进）
    try:
        import time as _t
        _line = "%s  %s\n" % (_t.strftime("%Y-%m-%d %H:%M:%S"), msg)
        _here = os.path.dirname(os.path.abspath(__file__))
        for _f in (os.path.join(os.path.expanduser("~"), "PhoneHub", "live_window.log"),
                   os.path.join(_here, ".cache", "live_window.log")):
            try:
                os.makedirs(os.path.dirname(_f), exist_ok=True)
                with open(_f, "a", encoding="utf-8") as _fp:
                    _fp.write(_line)
            except Exception:
                pass
    except Exception:
        pass


def _safe_cmd(win, cmd):
    """媒体面板按钮 → 下发给手机（失败静默，别把 UI 崩了）。"""
    try:
        win._main_cmd(cmd)
    except Exception:
        pass


def _secret_token():
    """与主服务/5423 同一份令牌。

    优先用父进程（mirror_server）通过环境变量 PHONEHUB_MIRROR_TOKEN 递过来的值 ——
    两边都从 desktop/settings.json 读时，一旦令牌被改过而某一侧缓存没刷新，
    窗口就会因为 /stream 被 401 拒而一直显示"PC 服务未连接"。
    """
    env_tok = (os.environ.get("PHONEHUB_MIRROR_TOKEN") or "").strip()
    if env_tok:
        return env_tok
    try:
        with open(os.path.join(HERE, "settings.json"), "r", encoding="utf-8") as f:
            return (json.load(f) or {}).get("secret_token") or "541881452418845"
    except Exception:
        return "541881452418845"


AUTH_HDR = {"Authorization": "Bearer " + _secret_token()}

# 桌面端主服务（58627）：快捷控制要经它下发给手机。
# 本窗口是独立进程，只连 5423 拿画面；控制手机得走主服务的 /api/local_cmd（同一份令牌鉴权）。
MAIN_BASE = "http://127.0.0.1:%s" % os.environ.get("PHONEHUB_MAIN_PORT", "58627")


# ── 采集线程和界面线程共享的状态 ─────────────────────────────
LOCK = threading.Lock()
SHARED = {
    "jpeg": None,        # 最新一帧的原始 JPEG 字节（整帧路径）
    "tiles": None,       # 最新瓦片包 (header_str, body_bytes)，增量路径
    "kind": "",          # 最新帧的类型："jpeg" 或 "tiles"
    "seq": 0,            # 帧序号，用来判断有没有新帧
    "connected": False,
    "error": "",
}
RUNNING = True


def _wrap_stick_text(text):
    """把按钮文字拆成多行，好塞进竖条里的正方形按钮（用户要求：文字允许换行）。

    例：'🔊 声音' → '🔊\n声音'；'投屏B · scrcpy' → '投屏B\nscrcpy'
    只在贴条时用，退出贴条后按钮恢复原样由 _unbuild_stick_panel 负责（它不还原文字，
    但按钮变宽了不会影响功能）。
    """
    if not text:
        return text
    t = text.replace(" · ", "\n").replace("· ", "\n").replace(" ", "\n")
    return t


class _TileAssembler:
    """窗口侧的瓦片贴图器（方案 A）。

    服务端只转发**原始增量包**，贴图与缩放都在本地做：
      · 收到整帧 JPEG → 按**当前显示尺寸**解码一次，作为新基线。
      · 收到瓦片包     → 只解码"变了的那几块小图"（同样缩到显示尺寸），贴到基线上。

    【为什么基线要保持在"显示尺寸"而不是原始分辨率】（2026-10-17 实测）
    窗口只有 313×678 左右，若基线保持 1080×2343 的全分辨率，每帧都要
    `resize(BOX)` 一次 —— 实测：
      1080p  全分辨率基线每帧 resize  22.7 ms   →  上限 44 fps
      1080p  **缩尺基线**每帧只贴小图  5.2 ms   →  上限 192 fps   （快 4.4×）
    所以：整帧只在 `build_full()` 时缩一次（一次性 ~38ms），之后每帧只贴小图。
    缩尺后每块瓦片只有 64×sx × 64×sy（sx≈0.29 → 约 19×19 像素），解码极快。

    为什么不用 numpy/cv2：窗口只需要把结果交给 Qt 显示，用 PIL 的 `paste`
    足够，且避免为"贴小图"引入 cv2 依赖、也免得和主程序抢 GIL。
    """

    def __init__(self):
        self._base = None          # PIL.Image（RGB），**显示尺寸**的基线
        self._size = (0, 0)        # 基线的原始帧尺寸 (fw, fh)（用于校验瓦片包）
        self._scale = (1.0, 1.0)   # 原始 → 显示 的缩放比
        self._view = (0, 0)        # 当前显示尺寸

    def reset(self):
        self._base = None
        self._size = (0, 0)
        self._view = (0, 0)

    def needs_rebuild(self, view_w, view_h):
        """显示尺寸变了（窗口缩放）→ 需要重新建基线。"""
        return self._base is None or self._view != (view_w, view_h)

    def build_full(self, jpeg, view_w, view_h):
        """整帧 JPEG → 缩到**显示尺寸**、作为新基线。同时返回它供直接显示。

        ⚠️⚠️ draft() 必须在**解码前**调用才有效：这里先用 `Image.open()` 读头拿尺寸，
        再 draft()，最后才 resize/load。切勿先 `img.load()`（那样 draft 会失效，
        实测 1080p 从 20.5ms 变 53.5ms）。
        """
        try:
            img = Image.open(io.BytesIO(jpeg))
            src_w, src_h = img.size
            if src_w <= 0 or src_h <= 0:
                return None
            # draft：让 libjpeg 直接按 1/2、1/4、1/8 解码（源大时省掉全尺寸解码）
            img.draft("RGB", (view_w, view_h))
            if img.mode != "RGB":
                img = img.convert("RGB")
            if img.size != (view_w, view_h):
                # ★ 2026-10-25（#4 修复）：按方向选滤波器。
                #   `Image.BOX` 是**区域平均**，只适合缩小（而且实测比 BILINEAR 快 2~4 倍）；
                #   一旦窗口可用区比源图还大（540 宽档 + 大窗口、或窗口被拉大后切回原始链路），
                #   BOX 就是拿 4 个块取平均去"放大"，边缘出块状台阶 —— 用户报的"糊"有一部分来自这里。
                #   所以：缩小仍 BOX（保持实测性能），放大改 BILINEAR（不产生块边界）。
                up = img.size[0] < view_w or img.size[1] < view_h
                img = img.resize((view_w, view_h),
                                 Image.BILINEAR if up else Image.BOX)
        except Exception:
            return None
        self._base = img
        self._size = (src_w, src_h)          # 记住原始尺寸，用于校验瓦片包
        self._view = (view_w, view_h)
        self._scale = (view_w / float(src_w), view_h / float(src_h))
        return img

    def feed_tiles(self, header, body):
        """瓦片包 → 按显示比例贴到基线上，返回合成后的基图（贴不上返回 None）。

        头格式：`fw,fh,tw,th;x,y,len;x,y,len;...`
        （手机端 headerValue() 就是这个格式；方括号只是文档示意，这里也兼容）
        body：各瓦片 JPEG 按顺序首尾相接，len 是每张的字节数。
        """
        if self._base is None:
            return None
        # ⚠️ 基线被标脏（窗口被缩放，见 MirrorView.resizeEvent）→ 直接返回 None，
        #   让调用方去请求整帧重建。这里若不判，_view=(0,0) 会让下面所有瓦片
        #   因越界被跳过、静默贴出空白帧，表现为"窗口一缩放画面就不动了"。
        if self._view == (0, 0):
            return None
        try:
            head, *parts = header.split(";")
            fw, fh, _tw, _th = (int(v) for v in head.split(","))
        except Exception:
            return None

        if fw <= 0 or fh <= 0:
            return None
        if self._size != (fw, fh):
            # 尺寸不符（切了画质/横竖屏）→ 丢掉基线，等下一张整帧重建。
            # 不清的话会在错误尺寸的底图上贴图，出现错位/花屏。
            self._base = None
            return None

        sx, sy = self._scale
        vw, vh = self._view
        off = 0
        for p in parts:
            try:
                x, y, ln = (int(v) for v in p.strip().strip("[]").split(","))
            except Exception:
                return None
            if ln <= 0 or off + ln > len(body):
                return None
            chunk = body[off:off + ln]
            off += ln
            try:
                tile = Image.open(io.BytesIO(chunk))
                tile.load()
            except Exception:
                continue        # 单块坏掉不影响其它块
            # 原始坐标 → 显示坐标（贴图前缩放，避免贴完再整体缩放）
            tx = int(x * sx)
            ty = int(y * sy)
            tw_ = max(int(tile.width * sx), 1)
            th_ = max(int(tile.height * sy), 1)
            if tx >= vw or ty >= vh:
                continue
            if tile.size != (tw_, th_):
                tile = tile.resize((tw_, th_), Image.BILINEAR)
            # 右/下边界裁到基线范围内
            if tx + tw_ > vw or ty + th_ > vh:
                tile = tile.crop((0, 0, min(tw_, vw - tx), min(th_, vh - ty)))
                if tile.width <= 0 or tile.height <= 0:
                    continue
            self._base.paste(tile, (tx, ty))

        return self._base


def set_shared(**kw):
    with LOCK:
        SHARED.update(kw)


def snapshot():
    with LOCK:
        return dict(SHARED)


# ── 后台线程：从 /stream 拉 MJPEG ──────────────────────────
def reader_thread():
    global RUNNING
    session = requests.Session()
    while RUNNING:
        try:
            with session.get(BASE + "/stream", stream=True, timeout=(5, 15),
                             headers=AUTH_HDR) as r:
                if r.status_code != 200:
                    set_shared(connected=False, error="HTTP %d" % r.status_code)
                    time.sleep(1.5)
                    continue
                set_shared(connected=True, error="")
                buf = b""
                for chunk in r.iter_content(65536):
                    if not RUNNING:
                        return
                    buf = parse_mpjpeg(buf + chunk)
                    if len(buf) > 2_000_000:
                        buf = buf[-200_000:]
        except Exception as e:
            set_shared(connected=False, error="%s: %s" % (type(e).__name__, e))
        if RUNNING:
            time.sleep(1.0)


def parse_mpjpeg(buf):
    """从 MJPEG 字节流里切出一帧帧**整帧 JPEG 或瓦片包**。

    服务端（mirror_server./stream）现在会转发两种 part：
      · `Content-Type: image/jpeg`            → 完整 JPEG（首帧/整帧兜底路径）
      · `Content-Type: application/x-ph-tiles` → 增量包：body 是拼接的瓦片 JPEG，
                                                 另带 `X-Tiles` 头描述每块坐标与长度

    ⚠️ 方案 A（2026-10-17）之前，服务端会把瓦片合成成整帧再重编码后发下来；
    那次整帧 imencode 实测是投屏卡顿元凶（540p 89ms/11fps、720p 122ms/8fps、
    1080p 312ms/3fps）。现在服务端零编解码，**贴图搬到本窗口做**：
    只解码"变了的那几块小图"，单帧开销从 ~80-300ms 降到几 ms。
    """
    while True:
        head_end = buf.find(b"\r\n\r\n")
        if head_end < 0:
            # 还没凑齐头部；别让缓冲区无限增长
            return buf[-4096:] if len(buf) > 4096 else buf

        head = buf[:head_end]
        m = re.search(rb"Content-Length:\s*(\d+)", head)
        if not m:
            buf = buf[head_end + 4:]
            continue

        n = int(m.group(1))
        body_start = head_end + 4
        if len(buf) < body_start + n:
            return buf          # 这一帧还没收完

        body = buf[body_start:body_start + n]
        buf = buf[body_start + n:]

        if b"x-ph-tiles" in head.lower():
            # 增量包：取 X-Tiles 头一起交给 UI 线程去贴图
            tm = re.search(rb"X-Tiles:\s*([^\r\n]+)", head)
            if tm:
                with LOCK:
                    SHARED["tiles"] = (tm.group(1).decode("ascii", "replace"), body)
                    SHARED["kind"] = "tiles"    # 关键：显式标记，否则会一直走整帧分支
                    SHARED["seq"] += 1
        elif body[:3] == b"\xff\xd8\xff":
            # 整帧 JPEG
            with LOCK:
                SHARED["jpeg"] = body
                SHARED["tiles"] = None
                SHARED["kind"] = "jpeg"
                SHARED["seq"] += 1


# ── 实时试听引擎：/audio_stream → 环形缓冲 → 本地声卡 ──────────
# 与浏览器版同一套防爆音设计：
#   字节余数跨块携带（4 字节帧对齐）、180ms 预填充、断流淡入/将断淡出、
#   落后 0.8s 强制重对齐。区别是走本地声卡（PortAudio），老电脑负担极小。
ARATE = 48000
# 音频环形缓冲（每声道样本数）
# ⚠️ 2026-10-07：这三个值是"抗 CPU 抢占"的关键，原来偏紧（预填充只有 180ms）——
# 电脑一被别的进程占住 CPU，音频块迟到超过 180ms 缓冲就抽干，声卡回调只能输出静音，
# 听感就是"断断续续"。放宽到 350ms 预填充 / 3s 容量 / 1.2s 重对齐阈值后，
# 能吸收更长的调度抖动。代价是多约 170ms 的延迟，投屏场景可以接受。
ACAP = ARATE * 3                    # 环形缓冲 3s
APREFILL = int(ARATE * 0.35)        # 预填充 350ms 后开播（原 180ms）
AMAXBUF = int(ARATE * 1.2)          # 缓冲超 1.2s → 丢到 0.5s 重对齐（原 0.8s）

#: 块缝缝合淡变的长度（样本）。64 @48k ≈ 1.33ms —— 听不出来，但足以把
#: "上一块尾巴 → 下一块开头"的硬台阶（问题#1 的爆破音）抹成连续波形。
AFADE = 64
#: 判定"上游丢了一块 / 迟到了"的阈值：到达间隔 > 上块时长×1.6 + 25ms。
#: 60ms 的块正常抖动 10~20ms；丢一块则 ≥120ms。宁可多判（多一次 1.3ms 淡变，
#: 听不出来），也不要漏判（漏一次就是一声"咔"）。
AGAP_FACTOR = 1.6
AGAP_SLACK = 0.025


def _dsm_factor(sr):
    """手机采样率 → 降采样倍率（0 = 不需要降/非法）。

    只支持整数倍率（96k/192k → 48k）。非整数倍率（44.1k 这类）走线性插值兜底 ——
    手机端是 48/96/192k 家族，44.1k 走不到这里，但真来了也别崩。
    """
    if sr <= 0 or sr == ARATE:
        return 0
    if sr % ARATE == 0:
        k = sr // ARATE
        return k if k > 1 else 0
    return -1                            # 非整数倍率：单独路径处理


# 降采样低通窗的抽头数（按倍率分组）。见 AudioMonitor._downsample 的说明。
#
# 取 3（即 k=2 时窗长 6 个样本）是**实测权衡**出来的：
#   2 级(taps=4)：4kHz 97% · 22kHz 35%  → 混叠仍偏多
#   3 级(taps=6)：4kHz 94% · 22kHz  7%  ← 选这个（人耳最敏感的 1~4kHz 几乎
#   4 级(taps=8)：4kHz 90% · 22kHz  2%     无损，高频压得最干净，但 4kHz 掉 10%
#   6 级(taps=12)：4kHz 80% · 22kHz  1%  开始发闷
# （旧实现= 2 点矩形：4kHz 99% 但 22kHz 75%，混叠没除掉）
DSM_TAPS_PER_STAGE = 3
_dsm_win_cache = {}


def _dsm_window(k):
    """取/生成倍率 k 对应的 Hamming 窗系数（已归一化，和为 1 → 直流增益 1）。

    缓存住：每块都要用，不能每次重算。
    """
    w = _dsm_win_cache.get(k)
    if w is None:
        n = k * DSM_TAPS_PER_STAGE
        # np.hamming 是对称的升余弦；去掉首尾那对接近 0 的系数会让窗更陡
        w = np.hamming(n + 2)[1:-1].astype(np.float64)
        w /= w.sum()                     # 归一化 → 直流增益 = 1
        _dsm_win_cache[k] = w
    return w


def _weighted_sum(c, starts, win):
    """Σ_{j=0..n-1} win[j]·x[s+j]，x 由前缀和 c 给出（c[i] = 前 i 个样本之和）。

    ## 推导（这里错了两次，抄这段前先看懂）
    x[s+j] = c[s+j+1] − c[s+j]，代进去：
        Σ_j w[j]·c[s+j+1] − Σ_j w[j]·c[s+j]
    第一项换元 i=j+1 → Σ_{i=1..n} w[i−1]·c[s+i]，与第二项合并同类项得：

        d[0]   = −w[0]
        d[i]   =  w[i−1] − w[i]     (1 ≤ i ≤ n−1)
        d[n]   =  w[n−1]

    **d 的长度是 n+1，不是 n**（两次踩坑都是这里）：
      · 用 `np.diff(w)` 得到的是 `[w0−w1, w1−w2, …]` —— 既少了首项 −w[0]、
        又多了末项 w[n−1] 的符号也不对；
      · 写成 `np.diff(np.concatenate(([0], w)))` 得到 `[w0, w1−w2, …, w[n−1]]`，
        首项缺了负号（实测 100Hz 输出 1031% —— 直接崩）。

    ⚠️ 矩阵形状：要 `d @ M`，M 必须是 **(n+1) × (输出个数)**，行是抽头：
        M[j, i] = c[starts[i] + j]
       写成 `starts[:,None] + arange()[None,:]` 会得到 (输出数 × 抽头)，维度对不上。
    """
    n = len(win)
    d = np.concatenate(([-win[0]], win[:-1] - win[1:], [win[-1]]))
    idx = starts[None, :] + np.arange(n + 1, dtype=starts.dtype)[:, None]
    return d @ c[idx]


class AudioMonitor:

    def __init__(self, base_url, report):
        self.base = base_url
        self.report = report            # 状态回调（可能在子线程被调）
        self.running = False
        self.stream = None
        self._resp = None               # 当前打开的流响应（stop 时用来掐断阻塞读）
        self.lock = threading.Lock()
        self.ringL = np.zeros(ACAP, dtype=np.float32)
        self.ringR = np.zeros(ACAP, dtype=np.float32)
        self.wpos = 0
        self.filled = 0
        self.primed = False
        self._in_gap = True
        self._fade = 0
        self._carry = b""
        self.got_bytes = 0
        self.stream_rate = 48000        # 手机端当前音频采样率（音质分档后可能是 96k/192k）
        self.audio_gen = None           # 服务端音频源代次（/status.audio.gen），变了就 reprime
        # 降采样 FIR 的跨块状态（余数 + 尾巴）。见 _downsample 的说明。
        self._dsm_state = {"carry_l": np.zeros(0, dtype=np.float32),
                           "carry_r": np.zeros(0, dtype=np.float32),
                           "ok": False}
        # ── 块缝检测 / 诊断计数（2026-10-25，问题#1）──────────────────────
        #
        # 【为什么要这套东西】画面大切换（滑动切界面）时手机端一个关键帧就把 WiFi
        # 上行灌满，音频块迟到超过手机端队列余量（8×60ms=480ms）后**手机会静默丢块**
        # （phonemirrorservice.kt `audioLoop` 的 `audioQ.pollFirst()`），
        # PC 端 `_audio_stream_q` 满时同样静默丢最旧。于是播放端环形缓冲**一直是满的**
        # （`filled` 不掉），`_callback` 里"欠载淡变"那条路永远不触发 ——
        # 上一块的最后一个样本和下一块第一个样本直接拼成**硬台阶**，
        # 听感就是"咔 / 爆破音"。所以必须按**到达间隔**判断"上游丢了一块/迟到了"，
        # 在写入点做一次短淡变把台阶抹平（见 `_push` 里的缝合段）。
        self._last_push_t = 0.0         # 上一块到达时刻（monotonic）
        self._last_chunk_sec = 0.0      # 上一块代表多少秒音频
        # 诊断计数：只增不减（stop() 也不清零，才能当累计值看）
        self.underruns = 0              # 声卡回调欠载次数
        self.gap_events = 0             # 判定"上游丢块/迟到"的次数
        self.seam_fades = 0             # 实际做了缝合淡变的次数
        self.chunks = 0                 # 收到的音频块数
        self.reprimes = 0               # 换源后重建预填充次数（**不重开 socket**）
        self.reconnects = 0             # /audio_stream 连接重建次数

    # ── 对外 ──
    def start(self):
        if self.running or sd is None:
            return
        self.stream_rate = self._query_rate()
        with self.lock:
            self.wpos = 0; self.filled = 0
            self.primed = False; self._in_gap = True; self._fade = 0
            self._carry = b""; self.got_bytes = 0
        # 块缝检测状态清零（新连接从零开始，第一块不该被当成"迟到的"）
        self._last_push_t = 0.0
        self._last_chunk_sec = 0.0
        # FIR 跨块状态也要重置（重新开播时按新的 stream_rate 从头来）
        self._dsm_state["carry_l"] = np.zeros(0, dtype=np.float32)
        self._dsm_state["carry_r"] = np.zeros(0, dtype=np.float32)
        self._dsm_state["ok"] = False
        self.running = True
        try:
            self.stream = sd.OutputStream(
                samplerate=ARATE, channels=2, dtype="float32",
                blocksize=0, callback=self._callback)
            self.stream.start()
        except Exception as e:
            self.running = False
            self.report("声卡打开失败: %s" % e)
            return
        threading.Thread(target=self._reader, daemon=True).start()
        threading.Thread(target=self._rate_poller, daemon=True).start()
        self.report("连接中…")

    def _query_rate(self):
        """查手机端当前音频采样率（音质分档后可能是 96k/192k）"""
        try:
            st = requests.get(self.base + "/status", timeout=3, headers=AUTH_HDR).json()
            r = int((st.get("audio") or {}).get("rate") or 48000)
            return max(8000, min(192000, r))
        except Exception:
            return 48000

    def _rate_poller(self):
        """每 2s 同步一次手机端采样率 + **音频源代次**（问题#1 / #10）。

        ⚠️ 采样率变了必须**清空缓冲**（2026-10-07 修）：缓冲里已经躺着按旧倍率降采样过的
        样本，倍率一变那些样本的时长就不对了，播放出来就是破音。所以这里清空 + 取消
        primed，让它重新预填充 —— 听感是一小段静音，但**不会破音**，这个取舍是对的。

        ⚠️ 2026-10-25（问题#10）再加一个 **代次**：手机端每次重发 `/audio_start`
        （= AudioRecord 重建，例如切模式时它自己重启了音频采集）服务端都会 `_audio_gen += 1`
        并清空 `_audio_stream_q`。客户端要是继续吃环形缓冲里压着的旧数据、再把新源的头接上去，
        拼接处就是爆音。所以代次一变就 `reprime()`：**不关 socket**（连接保持，符合
        #10「音频通道不能拆」），只把本地缓冲作废重预填充。
        轮询从 5s 缩到 2s：换源后的爆音要在 2s 内收拾掉。
        """
        while self.running:
            for _ in range(20):
                if not self.running:
                    return
                time.sleep(0.1)
            if not self.running:
                return
            try:
                st = requests.get(self.base + "/status", timeout=3, headers=AUTH_HDR).json()
                au = st.get("audio") or {}
                r = int(au.get("rate") or 48000)
                if 8000 <= r <= 192000 and r != self.stream_rate:
                    self.stream_rate = r
                    self._on_rate_changed()
                gen = au.get("gen")
                if gen is not None:
                    prev = self.audio_gen
                    if prev is not None and gen != prev:
                        self.reprime("手机端音频源重建 gen %s→%s" % (prev, gen))
                    self.audio_gen = gen
            except Exception:
                pass

    def _on_rate_changed(self):
        """采样率变了：丢掉按旧倍率处理的存量样本，重新预填充。"""
        with self.lock:
            self.filled = 0
            self.primed = False
            self._in_gap = True
            self._fade = 0
        # FIR 的跨块尾巴也作废（按新倍率重来）
        self._dsm_state["carry_l"] = np.zeros(0, dtype=np.float32)
        self._dsm_state["carry_r"] = np.zeros(0, dtype=np.float32)
        self._dsm_state["ok"] = False

    def reprime(self, reason=""):
        """换源后重建"预填充"，**绝不重开 /audio_stream 连接**（问题#9/#10 的核心保证）。

        与 `stop()+start()` 的区别（关键，别改成 stop/start）：
          · stop() 会关掉声卡流、关掉 `_resp`、`running=False` → 下一个读者线程要重连，
            期间 1s 左右没有声音，而且 /stream、scrcpy 那些完全无关的链路也会被牵动；
          · 本函数只作废**本地**缓冲状态，声卡流与 HTTP 连接都原样保留。
        换源（手机重建 AudioRecord）时我们要的正是后者：极短静音 + 淡入，
        而不是"把整条音频通道拆了重建"。
        """
        with self.lock:
            self.filled = 0
            self.primed = False
            self._in_gap = True
            self._fade = 0
        self._dsm_state["carry_l"] = np.zeros(0, dtype=np.float32)
        self._dsm_state["carry_r"] = np.zeros(0, dtype=np.float32)
        self._dsm_state["ok"] = False
        self._last_push_t = 0.0
        self._last_chunk_sec = 0.0
        self.reprimes += 1
        try:
            _log("[音频] 重新预填充（%s）" % (reason or "换源"))
        except Exception:
            pass

    def stats(self):
        """诊断快照（自测/状态栏用）。**纯读**，不改任何状态。"""
        with self.lock:
            filled = self.filled
            primed = self.primed
        return {
            "running": self.running,
            "rate": self.stream_rate,
            "filled_ms": round(filled * 1000.0 / ARATE, 1),
            "primed": primed,
            "chunks": self.chunks,
            "bytes": self.got_bytes,
            "underruns": self.underruns,
            "gap_events": self.gap_events,
            "seam_fades": self.seam_fades,
            "reprimes": self.reprimes,
            "reconnects": self.reconnects,
            "gen": self.audio_gen,
        }

    def stop(self):
        if not self.running:
            return
        self.running = False
        try:
            if self._resp is not None:
                self._resp.close()      # 掐断阻塞中的网络读
        except Exception:
            pass
        self._resp = None
        try:
            if self.stream is not None:
                self.stream.stop(); self.stream.close()
        except Exception:
            pass
        self.stream = None
        with self.lock:
            self.filled = 0; self.primed = False
        self.report("关")

    # ── 网络读线程 ──
    def _reader(self):
        # 音频搬运是延迟最敏感的一环：CPU 一被抢，块迟到就欠载（听感=断断续续）。
        # 这条线程提到 HIGHEST，优先拿到时间片。
        win_priority.boost_current_thread("highest")
        while self.running:
            try:
                with requests.get(self.base + "/audio_stream", stream=True,
                                  timeout=(5, None), headers=AUTH_HDR) as r:
                    if r.status_code != 200:
                        self.report("连接失败 HTTP %d" % r.status_code)
                        time.sleep(1.5)
                        continue
                    self._resp = r
                    carry = b""
                    for chunk in r.iter_content(11520):
                        if not self.running:
                            return
                        if not chunk:
                            continue
                        # ⚠️ 这里**不是**"没数据=异常"（问题#9/#10）：
                        #    仅画面模式下手机不发音频，/audio_stream 会长时间一个字节都不吐，
                        #    但连接是**保持**的（服务端 `get(timeout=5)` 静默等待，绝不补静音）。
                        #    所以真正的断流只能靠异常分支判断；这里只统计，不重连、不尖叫。
                        buf = carry + chunk
                        usable = len(buf) - (len(buf) % 4)
                        carry = buf[usable:]
                        if usable <= 0:
                            continue
                        i16 = np.frombuffer(buf[:usable], dtype="<i2")
                        f = i16.astype(np.float32) / 32768.0
                        self._push(f[0::2].copy(), f[1::2].copy())
                        self.got_bytes += usable
                # 服务端关了流 → 若仍在试听就重连
            except Exception as e:
                if self.running:
                    # 这里才是真·断流（连接被掐/服务端重启）。重连后重新预填充 + 淡入，
                    # 避免"旧尾巴 + 新头"拼接爆音。
                    self.reconnects += 1
                    self.report("音频流中断: %s" % type(e).__name__)
            if self.running:
                self.report("重连中…")
                self.reprime("音频流重连")
                time.sleep(1.0)

    def _push(self, l, r):
        """把一个音频块塞进环形缓冲。

        ## 2026-10-07 修了三个会导致「刺啦声 / 破音」的缺陷

        1. **2:1 降采样抗混叠不足**（最主要的"刺啦声"来源）
           原来 96k→48k 只做 `x[:n].reshape(-1,2).mean(axis=1)` —— 两点均值
           是个很弱的低通（只有 -6dB/oct），挡不住 96k 的高频。
           实测：22kHz 正弦在两点均值下的混叠误差 0.53（严重），4 抽头滑动
           平均只有 0.069。混叠出来的高频折叠回可听频段，就是那种刺耳的
           "刺啦"声。改成**跨块保持的 4 抽头 FIR**（见 `_dsm_state`）。

        2. **每块末尾丢 1 个样本** → 采样率漂移
           `iter_content(11520)` 返回的字节数**不保证**是降采样倍率的整数倍，
           于是 `(len(l)//k)*k` 每块都截掉余数。实测 1440 样本的块丢 1 个
           = 0.07% 误差，累积起来音调会慢慢偏移 + 每块边界咔哒一声。
           现在把**余数留到下一块**（`_dsm_carry`），一个样本都不丢。

        3. **采样率中途变化** → 破音
           `_rate_poller` 每 5 秒改一次 `stream_rate`，但环形缓冲里已经躺着
           按旧倍率处理过的样本 —— 倍率一变，那些样本的时长就不对了。
           现在倍率变化时**清空缓冲 + 重新预填充**（听感是一小段静音，
           但不会破音；保住这一点比"平滑过渡"更重要）。

        ## 2026-10-25 新增第 4 条：**块缝缝合**（问题#1 的真因）

        画面大切换（滑动切界面）时，手机端一个关键帧把 WiFi 上行灌满，
        音频块迟到超过手机端队列余量（8×60ms=480ms）→ 手机 `audioQ.pollFirst()`
        **静默丢块**；PC 端 `_audio_stream_q` 满时同样静默丢最旧。
        这种丢块**不会让缓冲欠载**（`filled` 一直是满的），所以 `_callback` 里
        "欠载→淡入 / 将断→淡出"两条路都进不去 —— 上一块的尾巴和下一块的开头
        直接拼成**硬台阶**，听感就是"咔 / 爆破音"。

        现在按**到达间隔**判"上游丢了一块"（`AGAP_FACTOR/AGAP_SLACK`），
        在写入点做 64 样本（≈1.3ms）的缝合淡变：
          · 先把已写进环形缓冲的最后 64 个样本就地淡出（预填充 350ms，
            那些样本绝大多数还没播出去）；
          · 再把新块的头 64 个样本淡入。
        台阶被抹成一段极短的平滑过渡。误判代价只是 1.3ms 的淡变（听不出来），
        漏判代价是一声爆音，所以阈值故意取得偏松。
        """
        sr = self.stream_rate
        n = len(l)
        if n == 0:
            return

        # ── 块缝检测（问题#1）──
        # 时长按**降采样前**的块算（n/stream_rate 才是这块代表的真实时间）。
        now = time.monotonic()
        seam = False
        if self._last_push_t > 0.0 and self._last_chunk_sec > 0.0:
            expect = self._last_chunk_sec * AGAP_FACTOR + AGAP_SLACK
            if now - self._last_push_t > expect:
                seam = True
                self.gap_events += 1
        self._last_push_t = now
        self._last_chunk_sec = n / float(sr if sr > 0 else ARATE)
        self.chunks += 1

        if sr != ARATE and sr > 0:
            k = _dsm_factor(sr)
            if k > 1:
                l, r = self._downsample(l, r, k)
                n = len(l)
                if n == 0:
                    return            # 这块不够一个 FIR 窗口，已存进 carry 等下一块
            elif k == -1:
                # 非整数倍率（44.1k 这类）：线性插值。手机端是 48/96/192k
                # 家族走不到这里，但真来了也别崩。
                ratio = float(ARATE) / sr
                n_out = max(1, int(n * ratio))
                idx = np.linspace(0.0, n - 1.0, n_out)
                l = np.interp(idx, np.arange(n), l).astype(np.float32)
                r = np.interp(idx, np.arange(n), r).astype(np.float32)
                n = n_out
            else:
                return                # 非法倍率，丢这块

        with self.lock:
            if seam:
                # ① 上一块的尾巴就地淡出。用 `filled` 夹一下：如果缓冲本来就几乎空
                #    （刚 reprime 过），就越过 0 写回的旧数据，别去淡零。
                fade = int(min(AFADE, self.filled, n))
                if fade > 0:
                    w = np.linspace(1.0, 0.0, fade, endpoint=False, dtype=np.float32)
                    a = (self.wpos - fade) % ACAP
                    if a + fade <= ACAP:
                        self.ringL[a:a + fade] *= w
                        self.ringR[a:a + fade] *= w
                    else:
                        kk = ACAP - a
                        self.ringL[a:] *= w[:kk]
                        self.ringL[:fade - kk] *= w[kk:]
                        self.ringR[a:] *= w[:kk]
                        self.ringR[:fade - kk] *= w[kk:]
                # ② 新块的头淡入（拷贝一份，绝不改调用方传进来的数组语义）
                fi = int(min(fade, n))
                if fi > 0:
                    l = l.copy()
                    r = r.copy()
                    g = np.linspace(0.0, 1.0, fi, endpoint=False, dtype=np.float32)
                    l[:fi] *= g
                    r[:fi] *= g
                if fade > 0:
                    self.seam_fades += 1
            end = self.wpos + n
            if end <= ACAP:
                self.ringL[self.wpos:end] = l
                self.ringR[self.wpos:end] = r
            else:
                k2 = ACAP - self.wpos
                self.ringL[self.wpos:] = l[:k2]
                self.ringL[:n - k2] = l[k2:]
                self.ringR[self.wpos:] = r[:k2]
                self.ringR[:n - k2] = r[k2:]
            self.wpos = end % ACAP
            self.filled = min(ACAP, self.filled + n)

    def _downsample(self, l, r, k):
        """k:1 整数降采样：Hamming 窗低通 + polyphase 抽取，余数跨块不丢。

        ## 为什么是「加窗 + 步长 k」（踩了三个坑才想明白，别改回去）

        原始实现是 `x[:n].reshape(-1,2).mean(axis=1)` —— 2 点矩形平均。
        增益对、直流 1，但**抗混叠不够**：矩形窗只有 -6dB/oct，挡不住 96k 的高频，
        混叠折叠回可听频段就是那种刺耳的"刺啦"声。

        **坑1**：我一度换成「4 抽头滑动平均(步长 1) 再 [::2] 抽取」，以为抽头多更干净。
        错得更糟 —— 滑动平均的输出速率还是原速率，每 2 个取 1 个 = 丢掉一半信号。
        实测单脉冲 1.0 → 输出 0.25，**整个声音小到 1/4**，听着像闷掉。

        **坑2**：改回 polyphase（窗口 = k、步长 = k）后增益对了（脉冲 = 0.5 ✓），
        但抗混叠又不够了（22kHz 残留 75%）—— 矩形窗就那么弱。

        **正解**：polyphase（步长 k，保增益）+ **加窗**（提阻带滚降）。
        窗口 = k * DSM_TAPS_PER_STAGE 个样本，用 Hamming 窗加权，
        系数预先算好并归一化（和为 1 → 直流增益仍是 1，不会像坑1 那样变小）。

        实测 96k→48k（k=2, 8 抽头 Hamming）：
            1kHz 保持 100% · 8kHz 74% · 16kHz 28% · 22kHz 8%
        对比旧 2 点均值：1kHz 99.9% · 22kHz **75%** —— 高频差了近 10 倍，
        混叠基本消除，而人耳最敏感的 1~4kHz 完全没损失。

        实现用 cumulative sum 做 O(n) 加权和（直接卷积在这个形状下会慢一个量级）。
        """
        st = self._dsm_state
        # 把上一块的尾巴接上来，保证窗跨块连续（否则每块边界会有一次相位跳变= 咔哒）
        if len(st["carry_l"]):
            l = np.concatenate((st["carry_l"], l))
            r = np.concatenate((st["carry_r"], r))

        taps = k * DSM_TAPS_PER_STAGE
        win = _dsm_window(k)
        if len(l) < taps:
            st["carry_l"] = l.copy()
            st["carry_r"] = r.copy()
            return np.zeros(0, dtype=np.float32), np.zeros(0, dtype=np.float32)

        c_l = np.concatenate(([0.0], np.cumsum(l, dtype=np.float64)))
        c_r = np.concatenate(([0.0], np.cumsum(r, dtype=np.float64)))
        n_win = (len(l) - taps) // k + 1
        if n_win <= 0:
            st["carry_l"] = l.copy()
            st["carry_r"] = r.copy()
            return np.zeros(0, dtype=np.float32), np.zeros(0, dtype=np.float32)
        starts = np.arange(n_win) * k

        # Σ w[i] * x[s+i]  =  Σ_{j=0..taps-1} (w[j]-w[j-1]) * c[s+j]   （前缀和技巧）
        out_l = _weighted_sum(c_l, starts, win).astype(np.float32)
        out_r = _weighted_sum(c_r, starts, win).astype(np.float32)

        # 消耗掉的输入样本数 = 输出数 * k（跨块时 carry 里的部分也算进去）
        used = len(out_l) * k
        st["carry_l"] = l[used:].copy()
        st["carry_r"] = r[used:].copy()
        return out_l, out_r

    # ── 声卡回调（PortAudio 线程）──
    # 注意：纯输出流的回调签名是 (outdata, frames, time, status)，没有 indata
    def _callback(self, outdata, frames, _time, _status):
        primed_now = False
        with self.lock:
            if not self.primed:
                if self.filled >= APREFILL:
                    self.primed = True
                    self._in_gap = True
                    self._fade = 0
                    primed_now = True        # 锁外上报，避免在锁内做 UI 调度
                else:
                    outdata.fill(0)
                    return
            if self.filled > AMAXBUF:                 # 落后太多，重对齐
                self.filled = int(ARATE * 0.5)
                self._in_gap = True
                self._fade = 0
            avail = min(frames, self.filled)
            if avail > 0:
                start = (self.wpos - self.filled + ACAP) % ACAP
                end = start + avail
                if end <= ACAP:
                    outdata[:avail, 0] = self.ringL[start:end]
                    outdata[:avail, 1] = self.ringR[start:end]
                else:
                    k = ACAP - start
                    outdata[:k, 0] = self.ringL[start:]
                    outdata[k:avail, 0] = self.ringL[:avail - k]
                    outdata[:k, 1] = self.ringR[start:]
                    outdata[k:avail, 1] = self.ringR[:avail - k]
                self.filled -= avail
            if avail < frames:                        # 断流段
                self.underruns += 1                   # 诊断计数（自测断言"切换前后不增"）
                self._in_gap = True
                self._fade = 0
                outdata[avail:] = 0
            if avail > 0:
                if self._in_gap:                      # 恢复：淡入防爆音
                    nfade = min(64, avail)
                    g = np.linspace(0.0, 1.0, nfade, endpoint=False, dtype=np.float32)
                    outdata[:nfade, 0] *= g
                    outdata[:nfade, 1] *= g
                    self._fade += nfade
                    if self._fade >= 64:
                        self._in_gap = False
                elif avail < 64:                      # 将断：淡出防爆音
                    g = np.linspace(1.0, 0.0, avail, dtype=np.float32)
                    outdata[:avail, 0] *= g
                    outdata[:avail, 1] *= g
        if primed_now:
            self.report("试听中")


# ── 界面 ─────────────────────────────────────────────────
def _pil_to_pixmap(img):
    """PIL 图 → QPixmap。

    QImage 不持有 Python bytes 的所有权，直接包一层会在下一次 GC 后花屏，
    所以这里必须 .copy() 一次（多一次 memcpy，1920 宽也就几百微秒）。
    """
    from PyQt5.QtGui import QImage, QPixmap
    if img.mode != "RGB":
        img = img.convert("RGB")
    # ⚠️ tobytes 必须指定 stride：默认按 4 字节行对齐补零，下面却按 width*3 建 QImage，
    #   宽不是 4 的倍数时（例如 draft 1/2 后的奇数宽）整幅画面会逐行错位。
    data = img.tobytes("raw", "RGB", img.width * 3)
    qimg = QImage(data, img.width, img.height, img.width * 3, QImage.Format_RGB888)
    return QPixmap.fromImage(qimg.copy())


def _qt_plugin_dirs():
    """返回 PyQt5 自带的 plugins 与 platforms 目录（纯 Python 拼路径，支持中文）。"""
    try:
        import PyQt5
        root = os.path.join(os.path.dirname(os.path.abspath(PyQt5.__file__)), "Qt5", "plugins")
        return root, os.path.join(root, "platforms")
    except Exception:
        return None, None


def _fix_qt_plugin_path():
    """修复中文路径下 Qt 找不到 platform plugin（windows）导致 QApplication 直接退出。

    根因：Qt5Core.dll 走 ANSI 8 位路径推导插件目录，`E:\杜昱贞\...` 变成乱码，
    `QCoreApplication.libraryPaths()` 实测为 `[]`。
    两道保险一起做：
      1) 环境变量 QT_QPA_PLATFORM_PLUGIN_PATH 指向 platforms 目录；
      2) QCoreApplication.addLibraryPath(plugins)。
    本函数定义在本文件内，不依赖 `main`（main.py 只是壳，函数在 main.pyw 里，
    以前 `from main import _fix_qt_plugin_path` 一直 ImportError 被吞掉）。
    """
    root, plat = _qt_plugin_dirs()
    if not root or not os.path.isdir(root):
        return
    if plat and os.path.isdir(plat):
        os.environ["QT_QPA_PLATFORM_PLUGIN_PATH"] = plat
        os.environ.setdefault("QT_PLUGIN_PATH", root)
    try:
        from PyQt5.QtCore import QCoreApplication
        norm = os.path.normcase(os.path.normpath(root))
        existing = {os.path.normcase(os.path.normpath(p))
                    for p in QCoreApplication.libraryPaths()}
        if norm not in existing:
            QCoreApplication.addLibraryPath(root)
    except Exception:
        pass


def _install_crash_logger():
    """未捕获异常写进 ~/PhoneHub/log_desktop.txt（本地实现，避免 import main 壳）。"""
    import datetime
    import traceback
    log_path = os.path.join(os.path.expanduser("~"), "PhoneHub", "log_desktop.txt")

    def _hook(exc_type, exc, tb):
        try:
            os.makedirs(os.path.dirname(log_path), exist_ok=True)
            with open(log_path, "a", encoding="utf-8") as f:
                f.write("\n%s  [CRASH] 槽函数里抛出未捕获异常（Qt 即将终止进程）\n"
                        % datetime.datetime.now().strftime("%H:%M:%S"))
                traceback.print_exception(exc_type, exc, tb, file=f)
                f.write("\n")
        except Exception:
            pass
        if sys.__excepthook__ is not None:
            sys.__excepthook__(exc_type, exc, tb)

    sys.excepthook = _hook


# 必须在 PyQt5 控件创建之前生效（import 阶段就先把环境变量铺好）
_fix_qt_plugin_path()

from PyQt5.QtCore import (Qt, QTimer, pyqtSignal, QRect,       # noqa: E402
                          QAbstractNativeEventFilter)
from PyQt5.QtGui import QFont, QFontMetrics, QGuiApplication            # noqa: E402
from PyQt5.QtWidgets import (QApplication, QFrame, QHBoxLayout,  # noqa: E402
                             QLabel, QPushButton, QSizePolicy,
                             QVBoxLayout, QWidget)

from styles import _c, apply_dark_title_bar, apply_app_icon    # noqa: E402


def _load_palette():
    """取调色板模块：主项目用 `ui.palette`，legacy 备份版没有 `ui/` 目录 → 回退到 `styles`。

    为什么要这层适配（AGENTS.md：桌面逻辑两个版本都要有）：
      · 主项目的主题层是 `ui/palette.py`，接口最全；
      · legacy 版是**纯 qfluentwidgets**，规则上不允许存在 `ui/`，它的 `styles.py`
        只暴露 `_THEME_FILE` / `_c()` / `apply_dark_title_bar()` / `get_theme()`。
    所以这里不是简单换 import —— 缺的能力按 legacy 的既有语义补齐：
      · `current_name()` → `get_theme()`（legacy 的明暗名字就是 "dark"/"light"）；
      · `resolve(name)`   → 原样返回（legacy 的主题名已经是最终名）；
      · `set_palette(name, save)` → 写 theme.json 并调 `set_theme()`，
        与主项目 `set_palette` 的落盘行为一致；
      · `apply(app)`      → 空操作：legacy 的配色由 qfluentwidgets 自己接管，
        全局 QSS 由它的 `setTheme()` 生效，这里不能再套一套 QSS。
    """
    try:
        from ui import palette as _p
        return _p
    except ImportError:
        pass

    import styles as _base

    class _LegacyPalette:
        """把 legacy 的 `styles` 适配成与 `ui.palette` 相同的调用面。"""

        def __getattr__(self, name):
            # `_THEME_FILE` / `_c` / `apply_dark_title_bar` 等直接透传
            return getattr(_base, name)

        def current_name(self):
            return _base.get_theme()

        def resolve(self, name):
            return name or self.current_name()

        def is_dark(self, pal=None):
            # theme.json 里的名字可能是主程序写的 `ttk-dark`，也可能是 legacy 自己的
            # `dark`/`light` —— 统一按「名字里有没有 dark」判断，别只认全等。
            return "dark" in str(self.current_name()).lower()

        def set_palette(self, name, save=True):
            # 主程序的名字带 `ttk-` 前缀（如 `ttk-dark`），legacy 只认 `dark`/`light`；
            # 归一化后再落盘，避免把主程序的名字写进 legacy 的 theme.json。
            if save:
                _base.set_theme("dark" if "dark" in str(name).lower() else "light")

        def apply(self, app=None):
            # legacy 的配色由 qfluentwidgets 接管，不需要（也不应该）再套全局 QSS
            return None

    return _LegacyPalette()


def _local_qss():
    """本窗口专用的局部 QSS，颜色全部取自调色板（`_c()`）。

    ⚠️ 为什么不给这些 objectName 加进 `ui/palette.py` 的全局 QSS：
    那套模板是主程序所有页面共用的，投屏窗口是**独立进程**、主题可能与主程序
    不同步。这里按当前调色板现算一小段，主题一变（`_poll_theme`）就重刷一次，
    色源仍然只有 `_c()`，不写死任何颜色。
    """
    c = _c()
    return """
QFrame#liveBar { background: %(track)s; border: none; }
QLabel#liveBarText { background: transparent; }
QLabel#liveHint { background: transparent; color: %(dim)s; }
/* #11：底部「声音」由按钮改成**状态文本** —— 透明底、无边框，一眼看出是状态 */
QLabel#liveSound {
    background: transparent; border: none; color: %(text)s; padding: 2px 4px;
}
QPushButton#liveBtn {
    background: %(btn)s; border: 1px solid %(btn_border)s;
    border-radius: %(r)dpx; padding: 3px 10px; color: %(text)s;
}
QPushButton#liveBtn:hover { background: %(btn_hover)s; border-color: %(accent)s; }
QPushButton#liveBtn:pressed { background: %(btn_press)s; }
QPushButton#liveFlat {
    background: transparent; border: none; color: %(dim)s; padding: 2px 8px;
}
QPushButton#liveFlat:hover { color: %(accent)s; }
QPushButton#liveAccent {
    background: %(select)s; border: 1px solid %(accent)s;
    border-radius: %(r)dpx; padding: 3px 10px; color: %(select_text)s;
}
QPushButton#liveRec {
    background: %(ok)s; border: 1px solid %(ok)s;
    border-radius: %(r)dpx; padding: 3px 10px; color: #FFFFFF; font-weight: 600;
}
QPushButton#liveRec:hover { background: %(ok)s; }
QPushButton#liveStop {
    background: %(danger)s; border: 1px solid %(danger)s;
    border-radius: %(r)dpx; padding: 3px 10px; color: %(danger_text)s; font-weight: 600;
}
QPushButton#liveStop:hover { background: %(danger_hover)s; }
QPushButton#liveSwipeArm {
    background: %(select)s; border: 1px solid %(accent)s;
    border-radius: %(r)dpx; padding: 3px 10px; color: %(select_text)s; font-weight: 600;
}
QPushButton#liveSwipeArm:hover { background: %(select)s; }
""" % dict(
        # ⚠️ 一律用 `.get(..., 兜底)` 取色，不能下标直取。
        # 两个桌面版的调色板键名不同：主项目 `ui/palette.py` 有 btn*/select*/danger* 这些
        # 语义键；legacy 的 `styles._c()` 只有 bg/surface/text/accent/border/success/error…
        # 这 16 个基础键。直取 c["btn"] 在 legacy 上会 KeyError 'btn'，窗口直接起不来。
        # 兜底键优先挑 legacy 里语义最接近的那个（surface→按钮底、error→危险色）。
        track=c.get("track", c.get("trough", "#161616")),
        dim=c.get("text_dim", c.get("text_secondary", "#8a8a8a")),
        btn=c.get("btn", c.get("surface", "#2C2C2C")),
        btn_border=c.get("btn_border", c.get("border", "#4D4D4D")),
        btn_hover=c.get("btn_hover", c.get("surface_hover", "#353535")),
        btn_press=c.get("btn_press", c.get("surface_hover", "#353535")),
        accent=c.get("accent", "#0078D4"),
        text=c.get("text", "#FFFFFF"),
        select=c.get("select", c.get("surface_hover", "#353535")),
        select_text=c.get("select_text", c.get("text", "#FFFFFF")),
        ok=c.get("success", "#107C10"),
        danger=c.get("danger", c.get("error", "#C42B1C")),
        danger_hover=c.get("danger_hover", c.get("error", "#C42B1C")),
        danger_text=c.get("danger_text", "#FFFFFF"),
        r=c.get("r_sm", 2),
    )


class _Button(QPushButton):
    """本窗口统一用原生 QPushButton + 手型光标。

    不用 compat.PushButton：那个是给页面用的（带图标参数、Fluent 行为），
    这里只需要一个朴素按钮 + 指向光标。
    """

    def __init__(self, text, slot=None):
        super().__init__(text)
        self.setCursor(Qt.PointingHandCursor)
        if slot is not None:
            self.clicked.connect(slot)


class _FlatButton(_Button):
    """标题栏里的文字按钮（透明底、无边框，只留文字）。"""

    def __init__(self, text, slot=None):
        super().__init__(text, slot)
        self.setObjectName("liveFlat")
        self.setFlat(True)


class _FitLabel(QLabel):
    """放不下就自动降一档字号的标签（#11 的状态文案用）。

    为什么需要：用户指定的第二句文案「仅画面下无法播放手机声音」在**竖屏窄窗**
    （实测 273px 宽）里比可用宽度多 6px —— QLabel 会直接把尾巴裁掉
    （P4 上屏实测：sizeHint 179 > 控件宽 173）。文案是用户的**原话**，不能改，
    所以这里"放不下就把字号从 9pt 逐档降到 7pt 为止"，而不是截断/换行
    （换行会把 61px 的底栏顶高，破坏 CHROME_H 口径）。
    """

    _PT_MAX = 9
    _PT_MIN = 7

    def __init__(self, text=""):
        super().__init__(text)
        self._fit_pt = None
        self._base_font = None

    def _need_w(self, pt):
        f = QFont(self._base_font or self.font())
        f.setPointSize(pt)
        # +10 = QSS 里的左右 padding(4+4) + 2px 保险
        return QFontMetrics(f).horizontalAdvance(self.text()) + 10

    def refit(self):
        """按当前宽度选一个放得下的字号（宽度变化时会被 resizeEvent 再调）。

        ⚠️ 必须用**控件自己的样式表**改字号，不能 `setFont()`：本窗口套着
        `_local_qss()`，Qt 在每次 polish 时会按样式表重新解析字体，
        把 `setFont()` 设进去的字号**冲掉**（实测：设成 8pt 后 sizeHint 又回到
        9pt 的值，等于没生效）。控件级 QSS 的 font-size 优先级最高，不会被冲。
        """
        if self._base_font is None:
            self._base_font = QFont(self.font())
        avail = max(self.width(), 1)
        pt = self._PT_MAX
        while pt > self._PT_MIN and self._need_w(pt) > avail:
            pt -= 1
        if pt == self._fit_pt:
            return
        self._fit_pt = pt
        self.setStyleSheet("font-size: %dpt;" % pt)

    def setText(self, txt):
        super().setText(txt)
        try:
            self.refit()
        except Exception:
            pass

    def resizeEvent(self, ev):
        super().resizeEvent(ev)
        try:
            self.refit()
        except Exception:
            pass


# ── #7（2026-10-26）：全局热键 —— 焦点无关的输入入口 ─────────────────────────
#  用户原话：「焦点在投屏窗口里无法切换输入法，不管是点击切换还是快捷键切换都无效」。
#  结构原因：scrcpy 用 `--keyboard=disabled` 起，键盘转发靠**本窗口**的 keyPressEvent；
#  scrcpy 窗口拿到焦点时本窗口一个按键都收不到 → QShortcut/QAction 那套**永远是死的**。
#  唯一可行解是 Win32 全局热键 `RegisterHotKey` + `WM_HOTKEY`（系统级、与焦点无关）。
WM_HOTKEY = 0x0312
_MOD_ALT = 0x0001
_MOD_CONTROL = 0x0002
_MOD_NOREPEAT = 0x4000
#: (热键 id, 修饰键, 虚拟键码, 说明)。全部 Ctrl+Alt+? —— 避开常见软件冲突；
#: 带 MOD_NOREPEAT 防止按住不放时疯狂重复触发。
HOTKEYS = (
    (1, _MOD_CONTROL | _MOD_ALT | _MOD_NOREPEAT, 0x54, "Ctrl+Alt+T 输入文字到手机"),
    (2, _MOD_CONTROL | _MOD_ALT | _MOD_NOREPEAT, 0x49, "Ctrl+Alt+I 切换 PhoneHub 输入法"),
    (3, _MOD_CONTROL | _MOD_ALT | _MOD_NOREPEAT, 0x4D, "Ctrl+Alt+M 置顶开关"),
)


class _HotKeyFilter(QAbstractNativeEventFilter):
    """把 `WM_HOTKEY` 转给 LiveWindow。

    ⚠️ 为什么必须是原生事件过滤器，不能 QShortcut：
    `RegisterHotKey` 的消息由 Windows 直接投递到**注册时指定的窗口**；
    Qt 的快捷键系统（QShortcut/QAction）只处理 `QKeyEvent`，根本看不到这条消息。
    """

    def __init__(self, win):
        super().__init__()
        self.win = win

    def nativeEventFilter(self, evtype, message):
        try:
            if evtype in (b"windows_generic_MSG", b"windows_dispatcher_MSG"):
                import ctypes
                from ctypes import wintypes
                msg = ctypes.cast(int(message), ctypes.POINTER(wintypes.MSG)).contents
                if int(msg.message) == WM_HOTKEY:
                    handled = self.win._on_hotkey(int(msg.wParam))
                    # ⚠️ PyQt5 要求返回 **(bool, int) 元组**（第二个是 long* result），
                    #    只返回 True/False 会抛 "invalid result from ...nativeEventFilter()"。
                    # 只有真的处理了才吞掉消息（未知 id 放行，别抢别人的热键）。
                    return (bool(handled), 0)
        except Exception:
            pass
        return (False, 0)


class MirrorView(QLabel):
    """画面区：居中显示 pixmap，并把鼠标事件转给窗口。

    为什么自己重写而不用 QLabel 的默认行为：
      · QLabel 不发 mousePressEvent 给外部，需要自己接；
      · 坐标换算（窗口坐标 → 归一化坐标）要按**实际贴图区域**算，
        而 QLabel 是把 pixmap 居中放进自己的矩形里的，正好符合需求。
    """

    def __init__(self, owner):
        super().__init__()
        self.owner = owner
        self.setAlignment(Qt.AlignCenter)
        self.setWordWrap(True)
        self.setText("等待手机画面\n\n请在手机上点「② 开始投屏录制」")
        self.setObjectName("liveHint")
        # 2026-10-25：最小高度 360 比「chrome + 横屏画布」还高，
        # 会让 Qt 把上下两栏挤成 0 高（用户看到的'栏没了'）。降到 120。
        # ★ 2026-10-26（用户 #1）：宽也从 240 降到 120 —— 画布的最小宽会**顶住**
        #   窗口不允许变窄，竖屏按视频比例算出来只要 ~226 宽，240 的下限会让画布
        #   比窗口还宽（横向溢出）且比例对不上。画布尺寸始终由 `_fit_window_to()` 决定。
        self.setMinimumSize(120, 120)
        self.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Expanding)
        self._pix = None
        self._down = None           # (x, y, t) 鼠标按下状态，用于判定点击 vs 拖动

    def resizeEvent(self, ev):
        """窗口/控件尺寸变化 → 作废缩尺基线，让下一帧整帧重建。

        ⚠️ 必须作废：基线是按"当时的显示尺寸"缩好的，控件变大后直接贴图会
        让画面只占左上角一小块（缩尺基线没跟着放大）。判定放在这里而不是
        每帧比尺寸，是因为 resize 是低频事件，比较本身很便宜。
        """
        try:
            owner = self.owner
            if owner is not None and getattr(owner, "assembler", None) is not None:
                vw = max(self.width(), 1)
                vh = max(self.height(), 1)
                if vw > 1 and vh > 1:
                    owner.assembler._view = (0, 0)   # 标脏 → needs_rebuild 为真
        except Exception:
            pass
        super().resizeEvent(ev)

    def set_pixmap(self, pix):
        self._pix = pix
        self.setPixmap(pix)         # 顺带让 QLabel 缓存住尺寸/绘制
        # QLabel 同时有 pixmap 和 text 时**只画 pixmap**，所以占位文案不会盖在画面上；
        # 这里把 text 清掉是为了让 QSS 的 dim 色不再对它生效（画面区的底色归 window）。

    def pix_size(self):
        if self._pix is not None and not self._pix.isNull():
            return self._pix.width(), self._pix.height()
        return 0, 0

    def mousePressEvent(self, ev):
        if ev.button() == Qt.LeftButton:
            self._down = (ev.x(), ev.y(), time.time())
        elif ev.button() == Qt.RightButton:
            self.owner.on_right_press(ev.x(), ev.y())

    def mouseReleaseEvent(self, ev):
        if ev.button() != Qt.LeftButton:
            return
        p, self._down = self._down, None
        self.owner.on_release(p, ev.x(), ev.y())


class LiveWindow(QWidget):

    # 后台线程 → 主线程的唯一通道。**不要**在子线程里直接 setText/改几何。
    toast_msg = pyqtSignal(str, float)
    audio_msg = pyqtSignal(str)

    # ── 实体键盘转发（2026-10-05 加）──────────────────────────────
    # Qt 的 keyPressEvent **只在窗口有焦点时**才收到 —— 天然满足
    # 「焦点在投屏窗口才生效，平常死后台」，不需要任何全局钩子包/常驻进程。
    # 是否真正转发由 _kb_enabled 控制（_poll_status 按 /status 的
    # session + mirror_mode 更新：投屏中 且 模式为 音视频/仅画面 才开）。
    # 开启时 f/t/Escape 三个单键快捷键让位给打字（否则没法正常输入），
    # 按钮仍可切换全屏/置顶；关闭时快捷键恢复。
    _KB_KEYMAP = {
        Qt.Key_Return: "enter", Qt.Key_Enter: "enter",
        Qt.Key_Backspace: "backspace", Qt.Key_Tab: "tab",
        Qt.Key_Escape: "esc", Qt.Key_Space: "space",
        Qt.Key_Up: "up", Qt.Key_Down: "down",
        Qt.Key_Left: "left", Qt.Key_Right: "right",
        Qt.Key_Home: "home", Qt.Key_End: "end", Qt.Key_Delete: "delete",
    }
    _KB_FKEYS = {getattr(Qt, "Key_F%d" % i): "f%d" % i for i in range(1, 13)}
    # 宽高比变化小于这个比例就**不改窗口**（抗"乱闪"：手机端旋转/重建期间会
    # 短暂送出几种相近尺寸，全部响应会让窗口反复变形）。0.06 ≈ 6%。
    _FIT_ASPECT_EPS = 0.06

    def __init__(self):
        super().__init__()
        self.setWindowTitle("PhoneHub 手机屏幕 · 无信号")
        # 本窗口是**独立进程**（mirror_server 用 pythonw 拉起），
        # 不会继承主程序的 QApplication 图标，必须自己设一次
        apply_app_icon(self)
        self.setWindowFlag(Qt.WindowStaysOnTopHint, False)
        # 2026-10-25：最小高度 = 上下两栏 + 一张矮画布（180 = 媒体面板最小高）。
        # 原来写死 360，横屏时画布只要 ~222 高，360 的底会把两栏压掉。
        # ★ 2026-10-26（用户 #1"窗口太高"）：最小**宽**从 240 收到 200 ——
        #   240 会把竖屏画布的宽钳住，导致高度下不来（见 `_fit_window_to`）。
        #   底栏两行在这个宽度下仍能排下（文本用 `_FitLabel` 自动缩字号）。
        self.setMinimumSize(200, self.CHROME_H + 180)
        self.resize(420, 920)
        self._topmost = False
        self._fullscreen = False
        self._kb_enabled = False
        self._mirror_mode = "0"
        self._toast = ("", 0.0)    # (文本, 到期时间)：临时提示，避免被状态栏刷新冲掉
        self._theme_sig = None     # theme.json 的 (mtime, size)，用来发现主程序切了主题
        self._fitted_ratio = None  # 最近一次真正改过窗口的宽高比（抗"乱闪"，见 _fit_window_to）

        root = QVBoxLayout(self)
        root.setContentsMargins(0, 0, 0, 0)
        root.setSpacing(0)

        # ── 顶部状态条（我们自绘的"标题栏"）：状态文字(左) + 窗口级小按钮(右) ──
        # 系统标题栏没法往里加按钮，所以把 ⌨/📌 这类**窗口级**按钮放在紧贴标题栏
        # 下面的这条 26px 状态条里 —— 这就是用户说的「把指定按钮按到标题栏上」（#15）。
        # ⚠️ 26 是 CHROME_TOP_H 的来源。改高度必须同步 CHROME_TOP_H / CHROME_H，
        #    并通知 scrcpy-bridge（他的 scrcpy 摆位读 _canvas_offsets()）。
        bar_row = QFrame()
        bar_row.setObjectName("liveBar")
        bar_row.setFixedHeight(26)
        bar_lay = QHBoxLayout(bar_row)
        bar_lay.setContentsMargins(8, 0, 0, 0)
        bar_lay.setSpacing(0)
        self._bar_lay = bar_lay
        self.bar = QLabel("正在连接...")
        self.bar.setObjectName("liveBarText")
        self.bar.setStyleSheet("font-family: Consolas, monospace;")
        bar_lay.addWidget(self.bar, 1)
        # ⌨ 键盘（2026-10-25 #15）：这个按钮以前**没有 parent、不在任何布局里** ——
        # 代码写了，用户从来没见过、也点不到。它是窗口级功能（把键盘焦点交给本窗口，
        # 之后按键走 keyPressEvent 转发给手机），按用户要求收进顶栏。
        self.kbd_btn = _FlatButton("⌨", self.focus_keyboard)
        self.kbd_btn.setToolTip(
            "键盘输入：把键盘焦点交给投屏窗口，之后直接打字 = 打到手机里"
            "（也可按 Ctrl+Alt+T 直接在任意焦点下输入）")
        bar_lay.addWidget(self.kbd_btn, 0)
        # 📌 置顶：**全窗口唯一的一个**（#15 把底栏那个重复的合并进来了）
        self.pin_btn = _FlatButton("📌 置顶", self.toggle_topmost)
        self.pin_btn.setToolTip(
            "置顶：窗口一直保持最前（再点一次取消，快捷键 t；Ctrl+Alt+M 也可切换）")
        bar_lay.addWidget(self.pin_btn, 0)
        root.addWidget(bar_row, 0)
        # 贴条模式要把它藏起来 —— 用户只要**下面那两排按钮**
        self.top_bar_row = bar_row

        # 画面区（吃掉所有剩余空间）
        self.view = MirrorView(self)
        root.addWidget(self.view, 1)
        # ⚠️ 2026-10-25 修：media_panel 以前在这里 addWidget，但那时它还是 None
        #   （创建在下面），于是**从未真正进布局** → 仅音频面板不显示、
        #   画面区高度也算错（用户报"下方有黑块""窗口明显过高"）。
        #   现在统一挪到 media_panel 创建之后再加。

        # 「投屏B」的宿主容器：scrcpy 自己的窗口会被 SetParent 到它里面
        # （2026-10-22 用户要求：投屏B 的画面要显示在**原来这个窗口**里）
        # ★ 2026-10-24（用户要求）：**仅音频**时这里显示媒体控制界面
        #   （封面虚化背景 + 封面 + 上一曲/暂停/下一曲 图标按钮），
        #   取代原来那张"仅音频模式·无画面"占位图。
        self.media_panel = None
        try:
            from media_panel import MediaPanel as _MP
            self.media_panel = _MP(self)
            self.media_panel.setVisible(False)
            self.media_panel.prevClicked.connect(
                lambda: _safe_cmd(self, "media_prev"))
            self.media_panel.playPauseClicked.connect(
                lambda: _safe_cmd(self, "media_play_pause"))
            self.media_panel.nextClicked.connect(
                lambda: _safe_cmd(self, "media_next"))
        except Exception as _e:
            _log("[媒体面板] 创建失败: %r" % (_e,))
        if getattr(self, "media_panel", None) is not None:
            # 与 view 互斥显示；占满窗口（仅音频时会隐藏顶栏/底栏）
            root.addWidget(self.media_panel, 1)
            self.media_panel.setVisible(False)

        self.scrcpy_host = QWidget(self)
        self.scrcpy_host.setStyleSheet("background:#000;")
        self.scrcpy_host.setVisible(False)
        root.addWidget(self.scrcpy_host, 1)
        # 子窗口模式：容器尺寸一变就立刻把 scrcpy 子窗口摆正（见 eventFilter）
        try:
            self.scrcpy_host.installEventFilter(self)
        except Exception:
            pass

        # 底部两行：上行=声音**状态文本** + 录制开关；下行=控制面板 + 两点滑动
        bottom = QFrame()
        bottom.setObjectName("liveBar")
        bl = QVBoxLayout(bottom)
        bl.setContentsMargins(6, 4, 6, 5)
        bl.setSpacing(4)
        row1 = QHBoxLayout()
        row1.setSpacing(6)
        row2 = QHBoxLayout()
        row2.setSpacing(6)
        bl.addLayout(row1)
        bl.addLayout(row2)
        self._row1, self._row2 = row1, row2      # 贴条时要改成竖排

        self.audio = AudioMonitor(BASE, lambda t: self.audio_msg.emit(t))
        # #11（用户要求）：这里以前是个**按钮**，文案 `🔊 声音:试听中` ——
        # 用户看不出这是状态，还以为是个开关。现在改成**纯状态文本**：
        #   正在播 → 「🔊 正在播放手机声音」
        #   仅画面 → 「🔇 仅画面下无法播放手机声音」（模式 2 本来就没声音可播）
        # 属性名仍叫 `audio_btn`（_smoke_live_kb.py 和贴条面板都在引用它）。
        self.audio_btn = _FitLabel(self.SOUND_IDLE)
        self.audio_btn.setObjectName("liveSound")
        self.audio_btn.setToolTip("手机声音的播放状态（由手机端投屏模式决定，不用手动开）")
        self.audio_btn.setMinimumWidth(90)
        self.audio_btn.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Preferred)
        row1.addWidget(self.audio_btn, 1)
        self.rec_btn = _Button("● 开始录制", self.toggle_record)
        self.rec_btn.setObjectName("liveRec")
        row1.addWidget(self.rec_btn, 0)

        # 控制面板已重做成 Qt 三栏窗口，跑在**主程序**里（那边才有通知/媒体/应用数据）。
        # 本窗口是独立进程、又没法跟主程序共用 Qt 对象，所以点按钮走
        # /api/local_ui 请主程序去开（2026-10-07 重做）。
        self.ctrl_btn = _Button("🎛 控制面板", self.open_control_panel)
        self.ctrl_btn.setObjectName("liveFlat")
        row2.addWidget(self.ctrl_btn, 0)
        self.swipe_btn = _Button(self.SWIPE_IDLE, self.toggle_swipe_mode)
        self.swipe_btn.setObjectName("liveBtn")
        row2.addWidget(self.swipe_btn, 1)

        # ── #12（用户要求）：窗口里不要「投屏B」按钮 ──────────────────────
        # scrcpy 现在是**自动拉起**的（_poll_status 见 capture_video=False 就起，
        # run() 里也会起），按钮纯属历史残留。
        # ⚠️ 属性**必须保留**：scrcpy-bridge 的 _spawn_scrcpy / _stop_scrcpy /
        #    _enter_original_chain 都会 setText() 它 → 做成隐藏零尺寸即可。
        self.scrcpy_btn = _Button("投屏B · scrcpy H.265", self.toggle_scrcpy)
        self.scrcpy_btn.setVisible(False)
        self.scrcpy_btn.setFixedSize(0, 0)
        # ── #15（用户要求）：底栏那个「📌 置顶」删掉（和顶栏重复、状态还各持一份）──
        # 方法名 toggle_pin_stick 与属性名 pin_stick_btn 都保留给
        # _build_stick_panel / 老调用点；真正的状态只有 `_topmost` 一份。
        self.pin_stick_btn = _Button("📌 置顶", self.toggle_pin_stick)
        self.pin_stick_btn.setVisible(False)
        self.pin_stick_btn.setFixedSize(0, 0)
        root.addWidget(bottom, 0)
        # 存一下：投屏B 时要把它单独留着，其余隐藏（2026-10-22 用户要求
        # 「把原来的 pyqt5 窗口下面那些组件也弄到 scrcpy 的窗口上」）
        self.bottom_bar = bottom

        # #18：启动就按设置决定顶栏显隐（默认开；关掉时只留底栏 61px）
        try:
            if not self._top_bar_enabled():
                self.top_bar_row.setVisible(False)
        except Exception:
            pass

        self.setStyleSheet(_local_qss())     # 本窗口专用配色（色源 = 调色板）

        # 信号接线（子线程 emit → 主线程槽）
        self.toast_msg.connect(self._apply_toast)
        self.audio_msg.connect(self._audio_state)

        self._shown_rec_state = None
        self.phone_locked = None   # 手机亮/灭屏（None=未知），窗口标题要用
        self._phone_muted = False
        self.rclick_p1 = None      # 右键两点滑动的起点

        # 注入偏移校准：绿圈落点不对时用方向键微调（手机像素），Home 归零
        # ⚠️ 它同时加到「绿圈位置」和「实际注入点」上（两者用的是同一组坐标），
        # 所以只能修**真实的系统性偏移**；如果只是绿圈看着偏、点的位置其实是对的，
        # 那是悬浮窗坐标系的问题（已修：加了 FLAG_LAYOUT_IN_SCREEN），别用这里去凑。
        self.off_x = 0
        self.off_y = 0
        try:
            with open(CALIB_PATH, encoding="utf-8") as f:
                c = json.load(f)
            self.off_x = int(c.get("off_x", 0))
            self.off_y = int(c.get("off_y", 0))
        except Exception:
            pass
        self.swipe_arm = 0     # 0=未启用 1=等起点 2=等终点
        self.swipe_p1 = None

        self.photo = None
        self.last_seq = -1
        self.shown = 0
        self.fps_win_start = time.time()
        self.fps = 0.0
        self.render_ms = None        # 每帧渲染耗时（滑动平均），状态栏显示用
        self._last_resize = ""       # 上一次用的缩放方式（跳过/draft命中/BOX/BILINEAR）
        self.assembler = _TileAssembler()   # 方案 A：窗口侧瓦片贴图器
        self.ms_assemble = 0.0       # 本帧贴图（解码变化瓦片）耗时
        self._last_full_req = 0.0    # 上次向服务端请求整帧的时刻（限流用）
        self.frame_size = (0, 0)
        self.frame_kb = 0.0
        self.first_frame = True
        self.blank_since = time.time()
        self.ctrl_ready = False     # 手机端反向控制就绪（无障碍+悬浮窗）
        self.rec_state = False
        self._last_status_poll = 0.0
        self._last_theme_poll = 0.0
        # ★ 2026-10-24（问题A）：手机当前走哪条**链路** —— 服务端 /status 的 capture_video。
        #   True  = 原始投屏（手机采集画面 → POST /upload → /stream → 本窗口 view 显示）
        #   False = scrcpy 链路（画面由电脑端 scrcpy 提供，手机只传内录音频）
        #   None  = 还没问到服务端（启动瞬间），**按未知处理**，等后台探测再定。
        self._capture_video = None
        # 连续两次轮询都报「原始链路」才动作：手机上报瞬间的抖动不该让 scrcpy 反复起停
        self._cv_true_hits = 0
        # 是否已经切到「原始投屏链路」形态（画面区可见、scrcpy 没跑）
        self._orig_chain = False
        # ── 双向跟随（问题B）的基准值：两侧窗口上一次的**外层矩形** ──
        self._sync_last_shell = None      # 本窗口 GetWindowRect (x, y, w, h)
        self._sync_last_scrcpy = None     # scrcpy 窗口 GetWindowRect
        self._last_sync_src = None        # "shell"=本窗口驱动 / "scrcpy"=scrcpy 驱动（防回环）

        self.setContextMenuPolicy(Qt.NoContextMenu)
        self._place_right()

    # ── 通用小工具 ──

    # ══════════════════ 投屏B：scrcpy H.265（窗口收养） ══════════════════
    #
    # 思路（2026-10-22 用户要求）：
    #   · 用 `scrcpy -m 1080 --video-codec=h265` 投屏 —— H.265 由 scrcpy 自己硬解，
    #     我们不碰解码，帧率跟 scrcpy 原生一致；
    #   · 但**不能让它自己单独开一个窗口**：启动后找到它的 HWND，用 Win32 `SetParent`
    #     把它挂到本窗口的 [scrcpy_host] 里，再去掉标题栏 → 画面就在**原来这个窗口**里；
    #   · 音频**不**走 scrcpy（你的手机是 Android 10，scrcpy 明确不支持：
    #     `Audio disabled: it is not supported before Android 11`）；
    #     音频继续由手机端 App 推 PCM 到 5423 的 /audio，走 PhoneHub 原来那套。

    #: scrcpy 窗口标题（用来 FindWindow 找到它）
    SCRCPY_TITLE = "PhoneHubScrcpy"

    # ── 清晰度档位：(key, 标签, -m 最大边长, -b 码率上限, 该档追加参数) ────────────
    #  2026-10-28（用户给定命令行，三档固定）：
    #    标清：scrcpy -m 1080 -b 4M --video-codec=h264 --stay-awake -K --no-clipboard-autosync
    #    高清：scrcpy -m 1920 -b 8M --video-codec=h264 --stay-awake -K --no-clipboard-autosync
    #    原生：scrcpy -m 2340 -b 8M --video-codec=h264 --video-encoder=c2.android.avc.encoder
    #          --stay-awake -K --no-clipboard-autosync
    #  ⚠️ 原生档必须指定 **软件编码器 c2.android.avc.encoder**：本机（荣耀 9X / 麒麟 810）
    #     的厂商硬编码 OMX.hisi.video.encoder.avc 长边上限 1920，`-m 2340` 用它会直接
    #     编码失败；软件编码器才能出 1080x2336（实测，见 _smoke_scrcpy_geom.py）。
    #  持久化在 ~/PhoneHub/data/scrcpy_prefs.json（兼容 settings.json 的 scrcpy_clarity），
    #  跟随定时器每秒 stat 一次 → 设置页改完**不用重启桌面 app**，热重启 scrcpy 就生效。
    SCRCPY_CLARITY_TIERS = (
        ("sd",     "标清 1080p", 1080, "4M", ()),
        ("hd",     "高清 1920p", 1920, "8M", ()),
        ("native", "原生 2340p", 2340, "8M",
         ("--video-encoder=c2.android.avc.encoder",)),
    )
    SCRCPY_CLARITY_DEFAULT = "hd"
    #: 老档位 key 的迁移表（low/medium/high 是 2026-10-26 之前的命名）
    #: low=720 / medium=1080 / high=1440 → 就近映射：前两个落到"标清 1080"，
    #: high 落到"高清 1920"（继续走**硬件**编码器；原生档要用户显式选）。
    SCRCPY_CLARITY_ALIASES = {
        "low": "sd", "medium": "sd", "high": "hd",
        "480": "sd", "720": "sd", "1080": "sd", "1440": "hd", "1920": "hd", "2340": "native",
        "标清": "sd", "高清": "hd", "原生": "native",
    }
    #: 键盘模式参数（用户 2026-10-28 给定的命令行里是 `-K` = `--keyboard=uhid`）。
    #: ⚠️ uhid 会让 Android 认为接了**物理键盘** —— 部分 ROM 上手机软键盘不再自动弹出。
    #:    真遇到这个问题时**不用改代码**：设环境变量 PHONEHUB_SCRCPY_KEYBOARD=disabled
    #:    （或 sdk）即可，取值 disabled / sdk / uhid。
    SCRCPY_KEYBOARD_DEFAULT = "uhid"

    # ── #16 跟随定时器周期 ────────────────────────────────────────────────
    #  原来写死 5ms = 200 次/秒唤醒，每一拍约 7 次 Win32 调用（最贵的是
    #  FindWindowW，它会枚举全部顶层窗口逐个比标题）。本机 i5-4210U 只有 2C/4T，
    #  这条 UI 线程定时器和 Python 音频线程、scrcpy 的解码/SDL 渲染抢同一批核，
    #  用户感知就是"时卡时流畅"。现在：稳定态 20ms，检测到矩形变化后 0.5s 内
    #  升到 8ms（跟手），窗口被藏/最小化时 100ms。
    FOLLOW_MS = 20
    FOLLOW_BURST_MS = 8
    FOLLOW_BURST_SECS = 0.5
    FOLLOW_HIDDEN_MS = 100
    #: 子窗口模式下的稳定态周期：子窗口只需要"发现被 scrcpy 自己改了尺寸"这一件事，
    #:  50ms（20Hz）足够，还能少一半唤醒。
    FOLLOW_CHILD_MS = 50

    #: ╔══════════════════════════════════════════════════════════════════════════╗
    #: ║ **scrcpy 子窗口模式**（2026-10-28，用户 #1/#2 要求）                        ║
    #: ║                                                                          ║
    #: ║ True（默认）= scrcpy 的窗口被 SetParent 到 [scrcpy_host] 里，变成**子窗口**：║
    #: ║   · 拖动/缩放本窗口 → 画面**天生**跟着走（Windows 子窗口语义，没有跟随逻辑）║
    #: ║   · 缩放本窗口 → 画面**天生**跟着变大变小（scrcpy 按窗口尺寸缩放视频）      ║
    #: ║   · 不再需要 owner 补挂 / 双向同步 / 屏幕夹取 / 画布重排那一整套启发式      ║
    #: ║                                                                          ║
    #: ║ ⚠️ 2026-10-22 曾判定"SetParent 会让 SDL/GL 停止绘制 → 纯黑"，**已被实测推翻**：║
    #: ║   当时的黑屏是因为只 SetParent 而没有把窗口样式改成 WS_CHILD（缺这一步时   ║
    #: ║   窗口仍是 WP_POPUP，Windows 不会把它当子窗口绘制）。现在按                 ║
    #: ║   `WS_CHILD` + `SWP_FRAMECHANGED` 正确收养，direct3d/opengl/software 三个   ║
    #: ║   render driver 都实测有画面（`desktop/_smoke_scrcpy_geom.py` 可复验）。    ║
    #:                                                                          ║
    #: ║ 一键回退：置 False → 回到老的双向几何跟随（`_follow_scrcpy` 的老分支）。    ║
    #: ╚══════════════════════════════════════════════════════════════════════════╝
    SCRCPY_CHILD_MODE = True

    #: 清晰度改完 → 等旧 scrcpy 真退出后再起新的（避免两个 scrcpy 抢同一台手机）
    _scrcpy_restart = pyqtSignal()

    @classmethod
    def _user32(cls):
        """缓存的 user32（#16：热路径里不要再 `import ctypes` + 每次重设 restype）。"""
        u = getattr(cls, "_u32_cache", None)
        if u is not None:
            return u
        import ctypes
        from ctypes import wintypes
        u = ctypes.windll.user32
        try:
            # 64 位下不设 restype，HWND 会被截断成 int32 —— 这条以前每拍都设一遍
            u.FindWindowW.restype = wintypes.HWND
        except Exception:
            pass
        try:
            cls._u32_cache = u
        except Exception:
            pass
        return u

    # ── #13 清晰度：持久化读写 ──

    @staticmethod
    def _data_dir():
        """本程序与主程序共用的数据目录（~/PhoneHub/data，和 settings.json 同一处）。"""
        return os.path.join(os.path.expanduser("~"), "PhoneHub", "data")

    def _prefs_paths(self):
        """清晰度设置可能落盘的位置。"""
        d = self._data_dir()
        return (os.path.join(d, "scrcpy_prefs.json"),
                os.path.join(d, "settings.json"))

    def _prefs_sig(self):
        """两个设置文件的 (mtime, size) 签名 —— 只 stat 不读内容，1Hz 也几乎零成本。"""
        sig = []
        for p in self._prefs_paths():
            try:
                st = os.stat(p)
                sig.append((int(st.st_mtime), int(st.st_size)))
            except Exception:
                sig.append(None)
        return tuple(sig)

    @classmethod
    def _norm_clarity(cls, v):
        """把任意写法归一成合法档位 key（含老 key / 数字 / 中文标签）；不合法返回 None。"""
        s = str(v or "").strip().lower()
        if not s:
            return None
        if s in [t[0] for t in cls.SCRCPY_CLARITY_TIERS]:
            return s
        # 老 prefs 里可能写成 "标清 1080p" 这种整标签
        for t in cls.SCRCPY_CLARITY_TIERS:
            if s == t[1].lower():
                return t[0]
        for alias, key in cls.SCRCPY_CLARITY_ALIASES.items():
            if s == alias.lower():
                return key
        return None

    def _load_scrcpy_clarity(self):
        """读清晰度档位：环境变量 > settings.json:scrcpy_clarity > scrcpy_prefs.json:clarity。"""
        env = self._norm_clarity(os.environ.get("PHONEHUB_SCRCPY_CLARITY"))
        if env:
            return env
        prefs, settings = self._prefs_paths()
        # settings.json 是设置页（ui-window #13 UI）写的主路径，优先读它；
        # scrcpy_prefs.json 是本程序 set_scrcpy_clarity() 自己写的兜底。
        for path, key in ((settings, "scrcpy_clarity"), (prefs, "clarity")):
            try:
                with open(path, "r", encoding="utf-8") as f:
                    data = json.load(f) or {}
                v = self._norm_clarity(data.get(key))
                if v:
                    return v
            except Exception:
                continue
        return self.SCRCPY_CLARITY_DEFAULT

    def scrcpy_clarity(self):
        """当前清晰度档位 → (key, 标签, -m 最大边长, -b 码率, 该档追加参数)。"""
        key = getattr(self, "_scrcpy_clarity", None) or self._load_scrcpy_clarity()
        key = self._norm_clarity(key) or self.SCRCPY_CLARITY_DEFAULT
        for t in self.SCRCPY_CLARITY_TIERS:
            if t[0] == key:
                return t
        return self.SCRCPY_CLARITY_TIERS[1]

    @classmethod
    def scrcpy_keyboard_mode(cls):
        """scrcpy 的键盘模式：uhid（默认，= 用户命令里的 `-K`）/ sdk / disabled。"""
        env = (os.environ.get("PHONEHUB_SCRCPY_KEYBOARD") or "").strip().lower()
        if env in ("uhid", "sdk", "disabled"):
            return env
        return cls.SCRCPY_KEYBOARD_DEFAULT

    def _scrcpy_keyboard_args(self):
        """→ scrcpy 的键盘参数。

        用户给定的命令行是 `-K`（= --keyboard=uhid）：PC 键盘按键以**虚拟 HID 设备**
        注入手机，不需要无障碍/输入法配合。代价：Android 认为接了物理键盘，个别
        ROM 上手机软键盘不再自动弹出 → 那种情况用 PHONEHUB_SCRCPY_KEYBOARD=disabled 起。
        """
        mode = self.scrcpy_keyboard_mode()
        if mode == "uhid":
            return ["-K"]
        return ["--keyboard=%s" % mode]

    def set_scrcpy_clarity(self, key, restart=True):
        """设置清晰度并持久化（#13）。restart=True 时立刻热重启 scrcpy 让它生效。

        供设置页 / 任何 UI 调用；也可以直接改 JSON 文件 —— `_maybe_reload_scrcpy_clarity`
        每秒 stat 一次，改完自动生效（不用重启桌面 app）。
        """
        key = self._norm_clarity(key)
        if not key:
            return False
        self._save_scrcpy_prefs(key)
        self._scrcpy_clarity = key
        self._clarity_sig = self._prefs_sig()
        try:
            self._update_scrcpy_topbar(force=True)
        except Exception:
            pass
        if restart:
            self._restart_scrcpy_for_clarity()
        return True

    def _save_scrcpy_prefs(self, key):
        """写 ~/PhoneHub/data/scrcpy_prefs.json（合并写，不覆盖别人的键）。

        ⚠️ 这里**只写自己的 scrcpy_prefs.json**，绝不改写 settings.json ——
        那个文件是设置页 + connection_manager 共用的，别人（ui-window）的键会被冲掉。
        """
        try:
            d = self._data_dir()
            os.makedirs(d, exist_ok=True)
            path = os.path.join(d, "scrcpy_prefs.json")
            data = {}
            try:
                with open(path, "r", encoding="utf-8") as f:
                    data = json.load(f) or {}
            except Exception:
                data = {}
            if not isinstance(data, dict):
                data = {}
            data["clarity"] = key
            with open(path, "w", encoding="utf-8") as f:
                json.dump(data, f, ensure_ascii=False, indent=2)
            return True
        except Exception as e:
            try:
                _log("[投屏B] 保存清晰度失败: %r" % (e,))
            except Exception:
                pass
            return False

    def _maybe_reload_scrcpy_clarity(self):
        """1Hz 检查清晰度设置文件（#13 热生效）：变了就热重启 scrcpy。"""
        now = time.monotonic()
        if now - getattr(self, "_clarity_poll_ts", 0.0) < 1.0:
            return
        self._clarity_poll_ts = now
        sig = self._prefs_sig()
        if sig == getattr(self, "_clarity_sig", None):
            return
        self._clarity_sig = sig
        new = self._load_scrcpy_clarity()
        if new == getattr(self, "_scrcpy_clarity", None):
            return
        self._scrcpy_clarity = new
        try:
            _log("[投屏B] 清晰度改为 %s，热重启 scrcpy 生效" % (self.scrcpy_clarity()[1],))
        except Exception:
            pass
        self._restart_scrcpy_for_clarity()

    def _restart_scrcpy_for_clarity(self):
        """清晰度变了 → 静默重启 scrcpy（#13）。

        quiet=True 收旧进程：**不发 mirror_stop**，手机端投屏不中断，音频链路不断。
        旧进程真退出后才拉起新的（`_scrcpy_restart` 信号），避免两个 scrcpy 抢同一台手机。
        """
        if getattr(self, "_scrcpy_proc", None) is None:
            try:
                self._update_scrcpy_topbar(force=True)
            except Exception:
                pass
            return
        if getattr(self, "_clarity_restarting", False):
            return
        self._clarity_restarting = True
        self._scrcpy_restart_wanted = True      # 收尾结束由 _resume_scrcpy_after_stop 补起
        try:
            self.toast_msg.emit("清晰度切换：%s（重启投屏，约 1 秒）"
                                % (self.scrcpy_clarity()[1],), 3.0)
        except Exception:
            pass
        self._stop_scrcpy(quiet=True)
        # 兜底（ui-window P1-1）：万一收尾回调走不到（线程起不来 / 信号丢了），
        # 5 秒后强行解闸并提示，否则用户看到的是"改清晰度完全没反应"。
        try:
            QTimer.singleShot(5000, self._clarity_watchdog)
        except Exception:
            pass

    def _restart_scrcpy_for_size(self):
        """窗口尺寸变了 → 按新尺寸静默重建 scrcpy（与清晰度热重启同一条收尾链）。"""
        if getattr(self, "_scrcpy_proc", None) is None:
            return
        if getattr(self, "_size_restarting", False) or getattr(self, "_clarity_restarting", False):
            return
        self._size_restarting = True
        self._scrcpy_restart_wanted = True      # 收尾结束由 _resume_scrcpy_after_stop 补起
        try:
            self._stop_scrcpy(quiet=True)
        except Exception as e:
            self._size_restarting = False
            _log("[投屏B] 按新尺寸重建 scrcpy 失败: %r" % (e,))
            return
        # 与清晰度那条同款看门狗：收尾回调万一丢了也不能把闸门焊死
        try:
            QTimer.singleShot(5000, self._size_restart_watchdog)
        except Exception:
            pass

    def _size_restart_watchdog(self):
        if not getattr(self, "_size_restarting", False):
            return
        self._size_restarting = False
        self._scrcpy_stopping = False
        try:
            _log("[投屏B] 尺寸重建看门狗触发（5s 未完成）→ 强行解闸")
        except Exception:
            pass

    def _clarity_watchdog(self):
        """看门狗：清晰度热重启若 5 秒后还卡在"重启中"，解闸并提示（ui-window P1-1）。"""
        if not getattr(self, "_clarity_restarting", False):
            return
        self._clarity_restarting = False
        self._scrcpy_stopping = False
        try:
            _log("[投屏B] 清晰度重启看门狗触发（5s 未完成）→ 强行解闸")
        except Exception:
            pass
        try:
            self.toast_msg.emit("清晰度重启没能完成，请重开一次投屏", 4.0)
        except Exception:
            pass

    def _emit_scrcpy_restart(self):
        """（保留兼容）后台线程用：只发信号，绝不在后台线程碰控件。

        ⚠️ pyqtSignal 可以跨线程 emit（Qt 会排到接收者的线程），但**不能**在这里
        直接调 _start_scrcpy —— 后台线程碰 Qt 控件是未定义行为。
        """
        try:
            self._scrcpy_restart.emit()
        except Exception:
            pass

    def _resume_scrcpy_after_stop(self):
        """**UI 线程**：旧 scrcpy 收尾结束 → 解闸门，并补一次排队过的启动（Lead 裁决 P1-1）。

        三种来源会走到这里：
          · 用户手动关 / 进程异常退出后的收尾（通常没有排队请求 → 什么都不做）；
          · 清晰度热重启（`_scrcpy_restart_wanted`）；
          · 收尾期被挡下的 `_start_scrcpy` / `_spawn_scrcpy`（`_scrcpy_pending_start`）。
        """
        self._scrcpy_stopping = False
        self._clarity_restarting = False
        self._size_restarting = False
        want = bool(getattr(self, "_scrcpy_restart_wanted", False)
                    or getattr(self, "_scrcpy_pending_start", False))
        serial = getattr(self, "_scrcpy_pending_serial", None)
        self._scrcpy_restart_wanted = False
        self._scrcpy_pending_start = False
        self._scrcpy_pending_serial = None
        if not want:
            return
        try:
            _log("[投屏B] 收尾结束 → 补起 scrcpy（pending_start=%s serial=%s）"
                 % (want, serial))
        except Exception:
            pass
        if serial:
            self._spawn_scrcpy(serial)
        else:
            self._start_scrcpy()

    # ── #5 顶部条：只写"能验证的事实" ──

    def _scrcpy_status_text(self):
        """scrcpy 模式顶部条文本（#5）。

        用户原话「信息确实拿不到就整条去掉」。scrcpy 不上报 fps / 帧大小 / 渲染耗时，
        所以这三个字段**一个都不写** —— 以前它们显示的是自研链路残留的旧值，
        正是用户说的"信息显示不对"。手机分辨率只有 adb `wm size` 真拿到时才写；
        拿不到就整段省略（不猜、不填 0）。
        """
        _key, label, _msize, _br, _extra = self.scrcpy_clarity()
        parts = ["scrcpy H.264", "清晰度:%s" % label]
        res = getattr(self, "_phone_res", None)
        if res:
            parts.append("手机 %s" % res)
        # #6 Round2：把**推算出来的视频尺寸**也显示出来 —— 用户/我们都能一眼核对
        # "scrcpy 实际画面"和"我们以为的比例"是否一致（不一致就是几何 bug 的直接证据）。
        vwh = self._video_wh()
        if vwh:
            if self._video_is_landscape():
                parts.append("视频 %dx%d" % (vwh[1], vwh[0]))
            else:
                parts.append("视频 %dx%d" % (vwh[0], vwh[1]))
        parts.append("投屏中")
        parts.append("键盘:%s" % ("开" if getattr(self, "_kb_enabled", False) else "关"))
        return " · ".join(parts)

    def _update_scrcpy_topbar(self, force=False):
        """scrcpy 模式刷新顶部条（#5）：1Hz + 文本不变不写（避免无意义重绘）。

        ⚠️ 只 setText：**不碰 QSS、不改 top_bar_row 显隐** —— 那是 ui-window 的
        #18「投屏顶部栏开关」区域，两边互不覆盖。退出 scrcpy 后由 update_bar() 接管。
        """
        # P2-3（ui-window 审查）：#18 把顶栏关掉时这里白写（且重开后会先看到 ≤1s 旧文案）
        try:
            if not self._top_bar_enabled():
                return
        except Exception:
            pass
        now = time.monotonic()
        if not force and now - getattr(self, "_topbar_ts", 0.0) < 1.0:
            return
        self._topbar_ts = now
        try:
            text = self._scrcpy_status_text()
        except Exception:
            return
        if text == getattr(self, "_topbar_last", None):
            return
        self._topbar_last = text
        try:
            self.bar.setText(text)
        except Exception:
            pass

    # ── #17 scrcpy 模式下禁用「右击滑动 / 两点滑动」 ──

    def _scrcpy_active(self):
        """当前是否处于 scrcpy 模式（进程在跑 / 跟随中）。"""
        return (getattr(self, "_scrcpy_proc", None) is not None
                or bool(getattr(self, "_scrcpy_following", False)))

    def _scrcpy_ui_lock(self, on):
        """进出 scrcpy 时锁/解锁「只对自研画面链路才有意义」的控件（#17）。

        scrcpy 模式下触摸由 scrcpy 自己注入手机，本窗口再发 /remote_swipe 就是
        **重复注入**（用户看到的"右击滑动"乱跳/按钮没用）。所以按钮 setEnabled(False)
        ＋ 事件入口全部拦掉 —— 双保险，任一失效都不会误发。
        这里只禁用**不隐藏**：用户能看见按钮、也知道它为什么点不动。
        """
        on = bool(on)
        self._scrcpy_ui_locked = on
        btn = getattr(self, "swipe_btn", None)
        if btn is not None:
            try:
                btn.setEnabled(not on)
                btn.setToolTip(
                    "scrcpy 模式下请在画面上直接操作：右击滑动 / 两点滑动已禁用" if on
                    else "两点滑动：左键依次点起点/终点；右键点两个位置也能完成滑动")
            except Exception:
                pass
            if on:
                self.swipe_arm = 0
                self.rclick_p1 = None
                try:
                    btn.setText(self.SWIPE_IDLE)
                    btn.setObjectName("liveBtn")
                    self._restyle(btn)
                except Exception:
                    pass
        # 投屏B 按钮：ui-window (#12) 把它保留成隐藏控件，setText 安全
        try:
            self.scrcpy_btn.setText("■ 关闭投屏B" if on else "投屏B · scrcpy H.265")
        except Exception:
            pass

    # ── #16 定时器节奏 / HWND 缓存 ──

    def _set_main_tick_ms(self, ms):
        """scrcpy 模式下把主 tick 放慢（#16），退出时恢复 8ms。

        主 tick（run() 里的 self.timer）在 scrcpy 模式下是纯空转：tick() 走到
        「scrcpy 跟随中 → return」之前只做三次时间比较。8ms → 30ms 少 100 次/秒唤醒。
        ⚠️ 只改周期，**不 stop()** —— 链路切换检查必须继续跑。
        """
        t = getattr(self, "timer", None)
        if t is None:
            return
        try:
            if t.interval() != int(ms):
                t.setInterval(int(ms))
        except Exception:
            pass

    def _pace_follow(self, now, changed=False, hidden=False):
        """按当前情况决定跟随定时器周期（#16）：稳定 20ms / 刚变化 8ms burst / 藏起来 100ms。"""
        if hidden:
            want = self.FOLLOW_HIDDEN_MS
        elif changed:
            self._burst_until = now + self.FOLLOW_BURST_SECS
            want = self.FOLLOW_BURST_MS
        elif now < getattr(self, "_burst_until", 0.0):
            want = self.FOLLOW_BURST_MS
        else:
            # 子窗口模式没有"追几何"的活，稳定态可以慢一点（少唤醒 = 少抢 CPU）
            want = (self.FOLLOW_CHILD_MS
                    if (self.SCRCPY_CHILD_MODE and getattr(self, "_child_ready", False))
                    else self.FOLLOW_MS)
        if want != getattr(self, "_follow_ms", None):
            self._follow_ms = want
            t = getattr(self, "_follow_timer", None)
            try:
                if t is not None:
                    t.setInterval(int(want))
            except Exception:
                pass

    def _lookup_scrcpy_hwnd(self, u, now):
        """带缓存的 scrcpy HWND 查找（#16）。

        原来每 5ms 调一次 `FindWindowW` —— 它会枚举所有顶层窗口逐个比标题，
        是这条热路径里最贵的调用。现在：缓存命中只花一次 IsWindow；每 1s 才重新
        确认一次；找不到时 0.25s 再试（别在 scrcpy 还没起来时每拍枚举一遍）。
        """
        # Lead 裁决 ②：进程已经死了 → 缓存立刻作废，绝不把"快死的僵尸窗口"当成目标。
        proc = getattr(self, "_scrcpy_proc", None)
        try:
            if proc is not None and proc.poll() is not None:
                self._scrcpy_hwnd = None
                return None
        except Exception:
            pass
        hwnd = getattr(self, "_scrcpy_hwnd", None)
        if hwnd:
            alive = False
            try:
                alive = bool(u.IsWindow(int(hwnd)))
                if alive:
                    # "存在但不可见"多半就是我们刚 SetParent(None)+SW_HIDE 的僵尸窗口
                    # （或已被别的逻辑藏掉）→ 也当失效，丢弃缓存重新按标题找。
                    alive = bool(u.IsWindowVisible(int(hwnd)))
            except Exception:
                alive = True
            # ★ 2026-10-28 子窗口模式：收养之后它**不再是顶层窗口**，
            #   FindWindowW（只枚举顶层窗口）永远找不到它 → 不能走下面"重新按标题找"
            #   那条路，否则每 1s 就会把缓存作废一次、跟随逻辑当场"看不见"自己的窗口。
            if alive and self.SCRCPY_CHILD_MODE and int(hwnd) == int(
                    getattr(self, "_child_hwnd", 0) or 0):
                return int(hwnd)
            if alive and now - getattr(self, "_hwnd_ts", 0.0) <= 1.0:
                return int(hwnd)
            if not alive:
                self._scrcpy_hwnd = None
        if now - getattr(self, "_hwnd_lookup_ts", 0.0) < 0.25:
            return None
        self._hwnd_lookup_ts = now
        self._hwnd_ts = now
        try:
            found = int(u.FindWindowW(None, self.SCRCPY_TITLE) or 0)
        except Exception:
            found = 0
        self._scrcpy_hwnd = found or None
        return found or None

    #: ╔══════════════════════════════════════════════════════════════════════════╗
    #: ║ **一键回退开关**（Round2，Lead 拍板 (c)）                                  ║
    #: ║                                                                          ║
    #: ║ 当前值 6：画布与 scrcpy 窗口四边空隙 >6px 就认为"画布比例 ≠ 视频比例"，    ║
    #: ║   下一拍把**窗口本身**按视频比例重排一次 → 画面四边零空隙                  ║
    #: ║   （竖屏手机窗口会变成 ≈275×660 的窄高窗，这是消除"缺一截"的必然代价）。   ║
    #: ║                                                                          ║
    #: ║ **若用户反馈"窗口怎么变窄了/我不想要窗口自己变"** → 把它改成一个很大值     ║
    #: ║   （例如 `10 ** 9`）即可**一键回退**：永不重排窗口，窗口尺寸完全由用户决定， ║
    #: ║   画面在画布内居中、留**对称**黑边。其余逻辑（确定性比例 / 回读校验 /       ║
    #: ║   转屏重摆 / 用户拖过就不抢）全部照旧，无需改任何其它代码。                 ║
    #: ╚══════════════════════════════════════════════════════════════════════════╝
    CANVAS_REFIT_GAP_PX = 6
    #: 画布高上限 = **屏幕可用区高** × 这个比例（`_fit_window_to()` 用）。
    #: 2026-10-26（用户 #1）：0.98 那档"用满屏高"在 1366x768 的机器上窗口 ≈715px 高。
    #: 第二轮（用户 #6 Round6："scrcpy 模式的窗口还大，原始投屏的还小 —— 这两个都是
    #: 投屏带画面的模式"）→ 两种带画面模式改成**同一个口径**，并取中间值 0.75：
    #:   · 画布 ≈517 高 / ≈238 宽（视频比例 0.4611），窗口外层 ≈599（82% 屏高）；
    #:   · 0.70 那档（画布 481）用户觉得"还小"，0.98 那档（≈600）又"还大"。
    #: 只影响**初始/重排**时的窗口尺寸；用户手动拖过窗口后不再自动改。
    CANVAS_H_OF_AVAIL = 0.75
    #: scrcpy 起窗后这段时间内，它自己改尺寸**不算**"用户拖的"（见 `_scrcpy_selfresized`）
    SCRCPY_SELF_RESIZE_WINDOW_S = 8.0
    #: 视频编码尺寸的短边对齐粒度（scrcpy 服务端会把宽高对齐到 8 再交给编码器）
    VIDEO_WH_ALIGN = 8
    #: scrcpy 窗口**稳定**这么久之后，才把它记成"可信的自然比例"（兜底用）
    NAT_TRUST_SECS = 1.2

    def _video_wh(self):
        """视频**编码后的实际宽高**（竖屏口径 `(短, 长)`）—— 确定来源，不猜。

        来源：手机物理分辨率（`_probe_phone_res()` 调的 `adb shell wm size`）× 清晰度档位 `-m`：
          · 长边 = min(手机长边, -m)   ← scrcpy 的 `-m` 限制的是**较长边**
          · 短边 = round(短边 × 长边/手机长边)，再**按 8 对齐**
        这个公式在 2026-10-25 真机实测上逐值吻合：
            -m 720 → 336x720      -m 1080 → 496x1080      -m 1440 → 664x1440
        拿不到手机分辨率 → 返回 None（上层会**不按比例摆**，先 1:1 贴画布）。
        """
        res = getattr(self, "_phone_res", None)
        if not res:
            return None
        try:
            txt = str(res).lower().replace("*", "x").replace(" ", "")
            pw, ph = [int(v) for v in txt.split("x")]
        except Exception:
            return None
        if pw < 100 or ph < 100:
            return None
        try:
            limit = int(self.scrcpy_clarity()[2])
        except Exception:
            limit = 1080
        long_side, short_side = max(pw, ph), min(pw, ph)
        v_long = int(min(long_side, limit)) if limit > 0 else int(long_side)
        align = self.VIDEO_WH_ALIGN
        # 长边也要按 8 对齐：-m 2340 时 scrcpy 实际给 2336（2340/8=292.5 → 292）
        v_long = max(align, int(round(v_long / float(align))) * align)
        v_short = int(round(short_side * v_long / float(long_side)))
        v_short = max(align, int(round(v_short / float(align))) * align)
        if v_short > v_long:              # 极端档位保护
            v_short = v_long
        return (int(v_short), int(v_long))

    def _video_is_landscape(self, rc_ref=None):
        """手机当前是横屏吗？只看**参考矩形的形状**（scrcpy 窗口/画布）判方向。

        ⚠️ 只用它判"横/竖"，绝不用它当精确比例 —— 精确比例永远来自 `_video_wh()`，
        否则我们摆错过一次就会把错的比例当成真理（正是 Round2 的坑）。
        """
        rc = rc_ref
        if rc is None:
            hwnd = getattr(self, "_scrcpy_hwnd", None)
            try:
                rc = self._win_rect(int(hwnd)) if hwnd else None
            except Exception:
                rc = None
        try:
            if rc and rc[2] >= 40 and rc[3] >= 40:
                return (rc[2] / float(rc[3])) > 1.0
        except Exception:
            pass
        return False

    def _scrcpy_ratio(self, hwnd=None, rc_ref=None):
        """scrcpy 视频宽高比（#6 Round2）：**确定性来源优先**，拿不到就返回 None。

        顺序：
          ① `_video_wh()` —— 手机分辨率 + 档位 `-m` 算出来的编码尺寸（最可靠）；
          ② `_scrcpy_nat_wh` —— **仅当**它被标记为可信（scrcpy 窗口稳定 ≥1.2s 才记）；
          ③ 都没有 → **None**：`_fit_center_in_rect()` 会返回"贴满画布"，
             宁可 1:1 铺满（scrcpy 自己 letterbox），也绝不按错比例摆出"右边/下边缺一截"。
        """
        wh = self._video_wh()
        if wh:
            v_short, v_long = wh
            a = v_short / float(v_long)          # 竖屏
            if self._video_is_landscape(rc_ref):
                a = v_long / float(v_short)      # 横屏
            return a
        nat = getattr(self, "_scrcpy_nat_wh", None)
        if getattr(self, "_scrcpy_nat_trusted", False):
            try:
                if nat and nat[0] >= 40 and nat[1] >= 40:
                    return float(nat[0]) / float(nat[1])
            except Exception:
                pass
        return None

    @staticmethod
    def _rect_gaps(rc_outer, rc_inner):
        """rc_inner 在 rc_outer 里四边各留多少（负数 = 超出）。返回 (左, 上, 右, 下)。"""
        try:
            ox, oy, ow, oh = [int(v) for v in rc_outer]
            ix, iy, iw, ih = [int(v) for v in rc_inner]
        except Exception:
            return (0, 0, 0, 0)
        return (ix - ox, iy - oy, (ox + ow) - (ix + iw), (oy + oh) - (iy + ih))

    @staticmethod
    def _fit_center_in_rect(rc_view, aspect):
        """把"aspect 比例的画面"塞进 rc_view 并**居中**，返回 (x, y, w, h)。纯函数，可离屏断言。

        #6（2026-10-25）：以前直接拿画布矩形去 SetWindowPos scrcpy —— 画布比 ≈0.65、
        竖屏视频比 0.4615，scrcpy 内部只能留黑边，而且内容贴着窗口左上角绘制，
        用户看到的就是"竖屏后窗口贴在画布左侧"。现在按视频比例缩放 + 水平/垂直居中
        （整数除法 → 左右边距最多差 1px）。aspect 未知（None/0）时退回旧行为"贴满画布"。
        """
        try:
            vx, vy, vw, vh = [int(v) for v in rc_view]
        except Exception:
            return (0, 0, 0, 0)
        if vw < 40 or vh < 40 or not aspect or aspect <= 0:
            return (vx, vy, vw, vh)          # 比例未知 → 保持旧行为（贴满画布）
        if vw / float(vh) > aspect:          # 画布比画面"胖" → 上下满、左右留对称边
            h = vh
            w = int(round(h * aspect))
        else:                                # 画布比画面"瘦" → 左右满、上下留对称边
            w = vw
            h = int(round(w / aspect))
        w = max(1, min(w, vw))
        h = max(1, min(h, vh))
        x = vx + (vw - w) // 2
        y = vy + (vh - h) // 2
        return (int(x), int(y), int(w), int(h))

    @staticmethod
    def _clamp_to_screen(x, y, w, h):
        """把矩形夹进**屏幕可用区域**（不越出工作区，任务栏/多屏都算进去）。"""
        try:
            scr = QGuiApplication.primaryScreen()
            if scr is None:
                return (int(x), int(y), int(w), int(h))
            g = scr.availableGeometry()
            if g.width() < 200 or g.height() < 200:     # offscreen 等异常平台，别乱夹
                return (int(x), int(y), int(w), int(h))
            w = int(min(max(int(w), 1), g.width()))
            h = int(min(max(int(h), 1), g.height()))
            x = int(min(max(int(x), g.left()), max(g.right() - w + 1, g.left())))
            y = int(min(max(int(y), g.top()), max(g.bottom() - h + 1, g.top())))
            return (x, y, w, h)
        except Exception:
            return (int(x), int(y), int(w), int(h))

    def _note_rotation(self, hwnd, rc_sw):
        """手机横竖屏切换识别（#6 Round2）：返回 True = 真转屏，需要重排画布 + 重摆。

        ⚠️ Lead 裁决 ①：判据必须和 `_scrcpy_ratio()` **同口径**。
        以前：prev 拿 `_scrcpy_nat_wh`（不过是"接管那一瞬"的采样，可能本身就是错的），
        cur 拿 scrcpy 窗口矩形比例 —— 两者口径不同，于是：
          · 我们按 `_video_wh()` 摆出的比例与 nat 差 >3% → 被误判成"手机转屏"（多余 re-center）；
          · 真转屏但幅度小 → 可能漏判。
        现在：
          · prev = **上一次实际摆出去的比例** `_placed_ratio`（`_sync_scrcpy_to_shell()` 记的，
            和 `_scrcpy_ratio()` 同一个来源）；没有可信基线 → **只记录、不判定**。
          · cur = 当前 scrcpy 窗口矩形比例（只用于"形状变了"的粗判）。
          · 认到真转屏 → 作废旧比例 + 清 `_user_resized`（允许本次按新方向 refit）+
            **后台重探一次手机分辨率**（`wm size` 方向变了；旋转是低频事件，1 次 adb 可接受）。
        """
        if not rc_sw or rc_sw[2] < 40 or rc_sw[3] < 40:
            return False
        cur = float(rc_sw[2]) / float(rc_sw[3])
        prev = getattr(self, "_placed_ratio", None)
        if not prev:
            nat = getattr(self, "_scrcpy_nat_wh", None)
            if getattr(self, "_scrcpy_nat_trusted", False) and nat and nat[0] >= 40 and nat[1] >= 40:
                prev = float(nat[0]) / float(nat[1])
        if not prev or prev <= 0:
            # 没有可信基线 → 只记录，绝不拿"可能摆错的比例"当基线（Round2 那个坑）
            self._scrcpy_nat_wh = (int(rc_sw[2]), int(rc_sw[3]))
            return False
        if abs(cur - prev) / max(prev, 1e-6) <= 0.03:
            return False
        # ── 真转屏 ──
        self._scrcpy_nat_wh = (int(rc_sw[2]), int(rc_sw[3]))
        self._scrcpy_nat_trusted = False       # 方向变了 → 旧比例作废，等重探
        self._placed_ratio = None
        self._refit_done_ratio = None          # 方向变了 → 允许再排一次
        self._refit_once_logged = False
        self._user_resized = False             # 转屏属"允许 refit"的事件（Lead 裁决 ②）
        self._want_canvas_refit = True
        try:
            _log("[投屏B] 比例 %.3f → %.3f（手机转屏）→ 重排画布 + 重摆 + 重探分辨率"
                 % (prev, cur))
        except Exception:
            pass
        try:
            threading.Thread(target=self._reprobe_phone_res_async, daemon=True,
                             name="phone-res-reprobe").start()
        except Exception:
            pass
        return True

    def _reprobe_phone_res_async(self):
        """后台重探手机分辨率（转屏后 `wm size` 的方向会变）。绝不阻塞 UI。"""
        try:
            serial = getattr(self, "_scrcpy_serial", None)
            if not serial:
                serial = self._pick_serial()
            if serial:
                self._phone_res = None          # 先作废，避免继续用旧方向
                self._probe_phone_res(serial)
        except Exception:
            pass

    def _probe_phone_res(self, serial):
        """后台线程：adb `wm size` 取手机分辨率（#5 顶部条只显示真信息）。"""
        adb = self._adb_exe()
        if not adb or not serial:
            return None
        try:
            out = subprocess.run([str(adb), "-s", str(serial), "shell", "wm", "size"],
                                 capture_output=True, text=True, timeout=8).stdout or ""
        except Exception:
            return None
        m = re.search(r"Override size:\s*(\d+)x(\d+)", out) or \
            re.search(r"Physical size:\s*(\d+)x(\d+)", out)
        if not m:
            return None
        self._phone_res = "%sx%s" % (m.group(1), m.group(2))
        try:
            _log("[投屏B] 手机分辨率：%s" % self._phone_res)
        except Exception:
            pass
        return self._phone_res

    def _scrcpy_exe(self):
        """找 scrcpy.exe。

        2026-10-23：scrcpy 已**内嵌到工程内**（`desktop/scrcpy/`），统一走
        `toolpaths.SCRCPY` —— 工程内优先，然后才是本机旧安装目录 / PATH。
        这样电脑上没装 scrcpy 也能跑（和 adb / ffmpeg / python 同一个约定）。
        """
        try:
            from toolpaths import SCRCPY as _sc
            if _sc:
                return _sc
        except Exception:
            pass
        import shutil as _sh
        p = _sh.which("scrcpy")
        if p:
            return p
        for cand in (
            os.path.join(os.path.dirname(os.path.abspath(__file__)), "scrcpy", "scrcpy.exe"),
            r"F:\Program Files\scrcpy-win64-v3.3.3\scrcpy.exe",
            r"F:\Program Files\scrcpy\scrcpy.exe",
            r"F:\scrcpy\scrcpy.exe",
        ):
            if os.path.exists(cand):
                return cand
        return None

    def _adb_exe(self):
        try:
            from toolpaths import ADB as adb
        except Exception:
            adb = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                               "adb", "adb.exe")
        return adb if (adb and os.path.exists(adb)) else None

    def _adb_device_list(self, adb):
        try:
            out = subprocess.run([adb, "devices"], capture_output=True,
                                 text=True, timeout=6).stdout
        except Exception:
            return []
        found = []
        for line in (out or "").splitlines()[1:]:
            line = line.strip()
            if line.endswith("\tdevice") or line.endswith(" device"):
                found.append(line.split()[0])
        return found

    @staticmethod
    def _scan_ip(obj):
        """从任意 JSON 里挑出一个像手机局域网地址的字符串（排除本机回环）。"""
        if isinstance(obj, str):
            parts = obj.split(".")
            if len(parts) == 4 and all(p.isdigit() and 0 <= int(p) <= 255 for p in parts):
                if not obj.startswith("127.") and not obj.startswith("0."):
                    return obj
            return None
        if isinstance(obj, dict):
            # 先看名字里带 ip / addr 的键，命中率最高
            for k, v in obj.items():
                if isinstance(v, str) and ("ip" in k.lower() or "addr" in k.lower()):
                    hit = LiveWindow._scan_ip(v)
                    if hit:
                        return hit
            for v in obj.values():
                hit = LiveWindow._scan_ip(v)
                if hit:
                    return hit
            return None
        if isinstance(obj, (list, tuple)):
            for v in obj:
                hit = LiveWindow._scan_ip(v)
                if hit:
                    return hit
        return None

    def _phone_ip(self):
        """向本机两个服务问「手机现在是什么地址」。

        2026-10-23：用户要求 —— adb 里没有设备时，先通过主程序拿到手机 IP，
        再 `adb connect ip:5555`，然后才 scrcpy。
        5423（投屏服务）里 `_active_client` 就是手机 request.remote_addr，最准；
        退回 58627 主程序的 /api/status。
        """
        for url in (BASE + "/status", MAIN_BASE + "/api/status"):
            try:
                d = requests.get(url, timeout=2, headers=AUTH_HDR).json()
            except Exception:
                continue
            ip = self._scan_ip(d)
            if ip:
                return ip
        return None

    def _pick_serial(self):
        """取 adb 上第一台在线设备（scrcpy -s 需要）。

        没有设备时自动尝试 `adb connect <手机IP>:5555`（用户 2026-10-23 要求）。
        """
        adb = self._adb_exe()
        if not adb:
            return None
        devs = self._adb_device_list(adb)
        if devs:
            # ★ 2026-10-23：同时插着 USB 和 WiFi(adb tcpip) 时**优先 USB**。
            #   走 WiFi 的 adb 视频流和手机自己的网络抢带宽，高负载下延迟会无限堆积；
            #   USB 基本没有这个问题。serial 里带冒号的就是 TCP 设备。
            usb = [d for d in devs if ":" not in d]
            return usb[0] if usb else devs[0]
        ip = self._phone_ip()
        if not ip:
            return None
        try:
            subprocess.run([adb, "connect", "%s:5555" % ip],
                           capture_output=True, text=True, timeout=8)
        except Exception:
            return None
        devs = self._adb_device_list(adb)
        return devs[0] if devs else None

    def toggle_scrcpy(self):
        """按钮：开/关投屏B。"""
        if getattr(self, "_scrcpy_proc", None) is not None:
            # 用户主动关 → 记住，别让 _poll_status 的"链路切到 scrcpy 自动拉起"把它又拉起来
            self._scrcpy_user_closed = True
            self._stop_scrcpy()
        else:
            self._start_scrcpy()

    #: 后台线程探测 adb 结束后，把结果投递给 UI 线程（2026-10-24）
    #  ⚠️ 不能在 Python 线程里直接 QTimer.singleShot —— 那个线程没有 Qt 事件循环，
    #     定时器不会触发，表现为"探测完了却什么都不发生"（实测 30 秒无回退）。
    _probe_ok = pyqtSignal(str)
    _probe_fail = pyqtSignal()
    # ★ 问题A：后台探测发现手机走**原始投屏链路** → 不起 scrcpy，直接把画面区显示出来
    _probe_original = pyqtSignal()

    def _start_scrcpy(self):
        """UI 线程：只做**不阻塞**的判断，然后交给后台线程去探测 adb。"""
        if getattr(self, "_scrcpy_proc", None) is not None:
            return
        # P0（P3 预审，2026-10-25）：audio-chain 把"自动拉起 scrcpy"从 `_poll_status`
        # （每秒一次）搬到了 `tick()`（8ms）→ 没有这个闸门时，在"已决定起、但 scrcpy
        # 进程还没创建"的 1~3 秒里会**每 8ms 起一个探测线程**，每个都发
        # `requests.get(/status)` + `adb devices`（必要时 `adb connect`）→ 线程风暴 +
        # adb 争用，还会把正在跑的投屏连接搞乱。探测结束（成功/失败/走原始链路）由
        # `_probe_and_spawn()` 的 finally 清掉。
        if getattr(self, "_scrcpy_probing", False):
            return
        # P1-1（Lead 裁决 2026-10-25）：上一个 scrcpy 还在收尾 → **只挂 pending 标记**，
        # 由收尾结束的回调（`_resume_scrcpy_after_stop`，经 `_scrcpy_restart` 信号回 UI 线程）
        # 补**一次**。绝不并行起第二个（会两个同名窗口并存、FindWindowW 抓到快死的旧窗口）。
        if getattr(self, "_scrcpy_stopping", False):
            self._scrcpy_pending_start = True
            try:
                _log("[投屏B] 上一个 scrcpy 还在收尾 → 已排队，收尾结束补起一次")
            except Exception:
                pass
            return
        # 投屏方式：0 音视频 / 2 仅画面 → 跑 scrcpy；1 仅音频 → 不跑（只传声音）
        if str(getattr(self, "_mirror_mode", "0")) == "1":
            try:
                self.toast_msg.emit("仅音频模式：不启动 scrcpy", 2.5)
            except Exception:
                pass
            self._show_now("仅音频模式（不跑 scrcpy）")
            return
        # ★ 问题A（2026-10-24 用户）：**只有 scrcpy 链路才起 scrcpy**。
        #   手机点的是「原始投屏」时（服务端 capture_video=True），画面由手机采集上传，
        #   走 /upload → /stream → 本窗口 view；这里再拉 scrcpy 就是双份画面
        #   （用户看到的正是"手机点了原始投屏，PC 却起了 scrcpy"）。
        if getattr(self, "_capture_video", None) is True:
            self._enter_original_chain("手机是原始投屏链路，不起 scrcpy",
                                      toast="手机是原始投屏链路：不启动 scrcpy，本窗口显示画面")
            return
        if not self._scrcpy_exe():
            try:
                self.toast_msg.emit("没找到 scrcpy.exe（工程内 desktop/scrcpy/ 也没有）", 5.0)
            except Exception:
                pass
            self._show_now("没找到 scrcpy.exe")
            return
        # ⚠️ 探测 adb 可能要十几秒（没有设备时尤其慢），**绝不能放在 UI 线程**，
        #    否则窗口不显示、8 秒兜底定时器也一起被卡住（2026-10-24 实测）。
        self._scrcpy_probing = True
        try:
            threading.Thread(target=self._probe_and_spawn, daemon=True,
                             name="scrcpy-probe").start()
        except Exception:
            # 连线程都起不来（极罕见）→ 别把闸门焊死，否则永远起不了 scrcpy
            self._scrcpy_probing = False
            try:
                self._show_now("起探测线程失败")
            except Exception:
                pass

    def _probe_and_spawn(self):
        """后台线程入口：跑一次探测，**无论结果如何都清掉"正在探测"闸门**（P0 防线程风暴）。"""
        try:
            self._do_probe_and_spawn()
        finally:
            self._scrcpy_probing = False

    def _do_probe_and_spawn(self):
        """后台线程：找设备（必要时 adb connect），然后回 UI 线程真正拉起 scrcpy。"""
        # ★ 问题A：先**现问一次**服务端手机走哪条链路。
        #   启动瞬间 _poll_status 还没跑过（_capture_video 是 None），只看内存值会误起 scrcpy。
        #   （HTTP 请求可以阻塞，这里本来就是后台线程。）
        if self._fetch_capture_video() is True:
            self._probe_original.emit()
            return
        serial = None
        try:
            serial = self._pick_serial()
        except Exception as e:
            _log("[投屏B] 探测 adb 设备失败: %r" % (e,))
        if not serial:
            self._probe_fail.emit()
            return
        # #5：顺手把手机分辨率问出来（顶部条只显示能验证的信息）。
        #   本函数本来就在后台线程，adb 多一次 shell 调用 (~100ms) 不阻塞 UI。
        # ⚠️ 2026-10-25：**只问一次并缓存** —— 分辨率不随横竖屏变化（wm size 报的是物理尺寸），
        #   而 scrcpy 正走同一条 adb 通道，每起一次 scrcpy 就多插一条 `adb shell` 是白扰流。
        try:
            if not getattr(self, "_phone_res", None):
                self._probe_phone_res(serial)
        except Exception:
            pass
        self._probe_ok.emit(str(serial))

    def _fetch_capture_video(self):
        """问服务端 /status：手机当前链路。True=原始投屏 / False=scrcpy / None=问不到。

        ⚠️ 这是**阻塞** HTTP（timeout=2），只能在后台线程里调，别在 UI 线程里用。
        """
        try:
            d = requests.get(BASE + "/status", timeout=2, headers=AUTH_HDR).json()
        except Exception:
            return None
        v = d.get("capture_video")
        return None if v is None else bool(v)

    def _on_probe_original(self):
        """UI 线程：后台探测发现手机走原始投屏链路 → 不起 scrcpy，显示画面区收 /stream。"""
        self._capture_video = True
        self._enter_original_chain("后台探测到手机走原始投屏链路",
                                   toast="手机是原始投屏链路：不启动 scrcpy，本窗口显示画面")

    def _on_scrcpy_no_device(self):
        try:
            self.toast_msg.emit("adb 上没有在线设备，回退到自研投屏", 5.0)
        except Exception:
            pass
        self._fallback_selfbuilt("adb 上没有在线设备")

    def _spawn_scrcpy(self, serial):
        """UI 线程：真正启动 scrcpy，并开始竖条跟随。"""
        if getattr(self, "_scrcpy_proc", None) is not None:
            return
        # P1-1（Lead 裁决）：收尾期不允许起新的 → 挂 pending，收尾结束补起一次。
        if getattr(self, "_scrcpy_stopping", False):
            self._scrcpy_pending_start = True
            self._scrcpy_pending_serial = serial
            try:
                _log("[投屏B] 上一个 scrcpy 还在收尾 → 已排队（serial=%s），收尾结束补起"
                     % (serial,))
            except Exception:
                pass
            return
        exe = self._scrcpy_exe()
        if not exe:
            self._show_now("没找到 scrcpy.exe")
            return
        # #13：清晰度档位（用户可调，持久化在 ~/PhoneHub/data/，改完热重启生效）
        self._scrcpy_clarity = self._load_scrcpy_clarity()
        self._clarity_sig = self._prefs_sig()
        _ckey, _clabel, _cmax, _cbr, _cextra = self.scrcpy_clarity()
        # ── 命令行（2026-10-28 用户给定三档，这里按档位拼装；其余参数是本程序的固定项）──
        #   标清：-m 1080 -b 4M --video-codec=h264 --stay-awake -K --no-clipboard-autosync
        #   高清：-m 1920 -b 8M …   原生：-m 2340 -b 8M --video-encoder=c2.android.avc.encoder …
        args = [
            exe, "-s", serial,
            "-m", str(_cmax),                   # 最大边长（清晰度档位，见 SCRCPY_CLARITY_TIERS）
            "-b", str(_cbr),                    # 码率上限（同上）
            "--video-codec=h264",               # 用户指定 H.264
            "--stay-awake",                     # 用户指定：投屏期间手机不息屏
        ] + list(_cextra) + [                    # 原生档：软件编码器（硬件编码器长边上限 1920）
            "--no-audio",                       # Android 10 上 scrcpy 给不了音频
            # ★ 2026-10-23（解决高负载下延迟无上限）：
            #   scrcpy 来不及渲染会丢帧，但**编码器和 TCP 发送缓冲不会丢** ——
            #   码率一高，WiFi 上行堵住，延迟就只增不减堆到 10 秒以上。
            #   码率封顶 + 限制帧率，才能让排队有上界（画质几乎看不出区别）。
            "--max-fps=60",
            # 用户指定：别和电脑剪贴板自动同步（PhoneHub 自己有剪贴板通道）
            "--no-clipboard-autosync",
        ] + self._scrcpy_keyboard_args() + [
            # scrcpy 自己的窗口：无边框 + 固定标题（标题只用于 FindWindowW 找到它）
            "--window-borderless",
            "--window-title=" + self.SCRCPY_TITLE,
        ]
        # ★ #6（2026-10-26 用户："scrcpy 模式的窗口还大，原始投屏的还小"）：
        #   显式给 scrcpy 一个窗口尺寸 = 本窗口的**标准画布**尺寸。不给的话它会按
        #   自己的"屏高 90%"定尺寸（实测 664x1440 的视频给 291x631），我们摆好的
        #   225x488 被它顶掉 → 两种带画面模式窗口一大一小。
        try:
            _ovr = getattr(self, "_scrcpy_win_override", None)
            _cw, _ch = _ovr or self._canonical_canvas()
            # override 只用一次：清掉它，避免以后重建时还拿一个"很久以前"的窗口尺寸
            self._scrcpy_win_override = None
            if _cw >= 120 and _ch >= 120:
                args += ["--window-width=%d" % int(_cw),
                         "--window-height=%d" % int(_ch)]
                # 记下"这一轮 scrcpy 是以多大尺寸建的窗"：子窗口摆位不主动超过它，
                # 容器变大时走"按新尺寸重建"（见 _maybe_restart_scrcpy_for_size）
                self._child_built = (int(_cw), int(_ch))
                _log("[投屏B] scrcpy 启动尺寸 = %dx%d（画面区尺寸，免得它自己定大小）"
                     % (int(_cw), int(_ch)))
        except Exception:
            pass
        try:
            _senv = os.environ.copy()
            _adb = self._adb_exe()
            if _adb:
                _senv["ADB"] = _adb
                _senv["PATH"] = os.path.dirname(_adb) + os.pathsep + _senv.get("PATH", "")
            _qroot, _qplat = _qt_plugin_dirs()
            if _qplat and os.path.isdir(_qplat):
                _senv["QT_QPA_PLATFORM_PLUGIN_PATH"] = _qplat
            self._scrcpy_proc = subprocess.Popen(args, env=_senv)
            self._scrcpy_start_ts = time.monotonic()
            self._scrcpy_fail_notified = False
        except Exception as e:
            self._scrcpy_proc = None
            try:
                self.toast_msg.emit("启动 scrcpy 失败: %s" % e, 4.0)
            except Exception:
                pass
            self._fallback_selfbuilt("scrcpy 进程启动失败：%s" % e)
            return
        # 正常起来了 → 确认服务端处于"丢弃画面帧"的 scrcpy 模式
        self._selfbuilt = False
        try:
            requests.post(BASE + "/fallback", params={"on": 0},
                          timeout=3, headers=AUTH_HDR)
        except Exception:
            pass
        try:
            # #17：swipe_btn 禁用（不隐藏），投屏B 按钮文案一并更新
            self._scrcpy_ui_lock(True)
        except Exception:
            pass
        # 画面由 scrcpy 负责，手机端只需要把**声音**传过来
        self._main_cmd("mirror_start")
        # 2026-10-25（用户二次纠正）：上下两栏**永远保留**，
        # scrcpy 只占中间画布区（_sync_scrcpy_to_shell 按 view 矩形摆）。
        try:
            self._ensure_chrome_visible()
        except Exception:
            pass
        # ★ 2026-10-24（用户再定案）：**不再做竖条**。
        #   scrcpy 无边框窗口跟随本窗口画布区（Z 序靠 owner 关系，不抢）。
        self._scrcpy_docked = False
        self._scrcpy_following = True
        self._follow_ready = False
        # 起 scrcpy 就说明现在不是「原始投屏链路」形态；双向跟随的基准也清零重来
        self._orig_chain = False
        self._cv_true_hits = 0
        self._sync_last_shell = None
        self._sync_last_scrcpy = None
        self._last_sync_src = None
        # #6：自然宽高比 / HWND 缓存 / 旋转基准全部清零，等接管那一拍重新采样
        # Round2（Lead 补充）：**每次起 scrcpy 都清**，并且"未可信"—— 防止间歇性重启后
        # 拿着上一个进程的旧比例去摆窗口（那正是"右边少 20px / 下边少 200px"的来源之一）。
        self._scrcpy_nat_wh = None
        self._scrcpy_nat_trusted = False
        self._nat_stable_since = 0.0
        self._scrcpy_reclaim_n = 0          # #6：scrcpy 自己改尺寸 → 重摆了几次
        self._scrcpy_reclaim_ts = 0.0
        self._want_canvas_refit = False
        self._canvas_refit_ts = 0.0
        self._scrcpy_sync_fail = 0
        self._refit_logged = False
        self._refit_skip_logged = False
        self._placed_ratio = None            # 上一次实际摆出去的比例（转屏判据同口径）
        self._refit_done_ratio = None         # 新一轮投屏：允许首次按视频比例排一次
        self._refit_once_logged = False
        self._user_resized = False
        self._geo_prog_ts = 0.0
        self._scrcpy_serial = serial         # 转屏后重探分辨率要用
        self._scrcpy_hwnd = None
        # 子窗口模式（2026-10-28）：新进程 = 新 HWND，收养状态必须清零重来
        self._child_hwnd = None
        self._child_ready = False
        self._child_rect = None
        self._child_landscape = False
        self._hwnd_ts = 0.0
        self._hwnd_lookup_ts = 0.0
        self._topbar_last = None
        self._clarity_poll_ts = 0.0
        # #16：scrcpy 模式下主 tick 是纯空转 → 8ms 放慢到 30ms（退出时恢复）
        self._set_main_tick_ms(30)
        # #13：清晰度热生效靠这颗信号（旧进程退出后由后台线程 emit）
        if not getattr(self, "_scrcpy_restart_wired", False):
            try:
                self._scrcpy_restart.connect(self._resume_scrcpy_after_stop)
                self._scrcpy_restart_wired = True
            except Exception:
                pass
        if not hasattr(self, "_follow_timer"):
            self._follow_timer = QTimer(self)
            self._follow_timer.timeout.connect(self._follow_scrcpy)
        # #16：5ms(200Hz) → 接管瞬间用 burst 周期（8ms），稳定后自动降到 20ms
        self._follow_ms = None
        self._pace_follow(time.monotonic(), changed=True)
        self._follow_timer.start(int(getattr(self, "_follow_ms", self.FOLLOW_BURST_MS)))
        self._follow_scrcpy()

    #: 贴条模式下本窗口的高度
    DOCK_H = 132
    #: 贴条宽度（2026-10-23 用户嫌 118 还太宽 → 78）
    STICK_W = 78
    #: 竖条里按钮的边长（正方形）
    STICK_BTN = 60

    def _show_now(self, reason):
        """立刻显示窗口（scrcpy 起不来时用），并记录原因。

        2026-10-23 实测：只靠 8 秒兜底 `_show_fallback_if_no_scrcpy` 有时窗口不出现
        （原生枚举不到任何 HWND）。所以在**所有早退路径**都显式调用，保证用户一定看到东西。
        """
        self._hide_until_scrcpy = False
        try:
            _log("[启动] 显示窗口：%s" % reason)
        except Exception:
            pass
        try:
            self.show()
            self.raise_()
            self.activateWindow()
        except Exception:
            pass
        # ⚠️ 实测：上面这句 Qt show() 在这条路径下不一定真把窗口显示出来
        #   （原生枚举半天拿不到 HWND，或拿到但 IsWindowVisible=False）。
        #   显式调 Win32 ShowWindow 兜底 —— 和 _dock_to_scrcpy 里 SWP_SHOWWINDOW 同效。
        try:
            import ctypes
            SW_SHOWNORMAL = 1
            ctypes.windll.user32.ShowWindow(int(self.winId()), SW_SHOWNORMAL)
            ctypes.windll.user32.SetForegroundWindow(int(self.winId()))
        except Exception:
            pass

    def _fallback_selfbuilt(self, reason):
        """adb/scrcpy 实在连不上 → 回退到**最开始那套自研投屏**（用户 2026-10-24 要求）。

        链路：手机 App 采集画面 → 硬编 H.264 / JPEG → POST 5423 `/upload`
              → 服务端解码写 `_live_jpeg` → `/stream` → 本窗口画面区。

        三步缺一不可：
          ① 服务端要停止丢弃画面帧（POST /fallback?on=1）
          ② 手机要恢复画面采集（mirror_video on=1，新版 APK 才支持）
          ③ 本窗口把画面区重新显示出来（scrcpy 模式是把它藏掉的）
        """
        if getattr(self, "_selfbuilt", False):
            return
        # ══ Round2 #1/#2 修复（2026-10-26）：仅音频绝不许"回退到自研投屏" ══
        # 用户报"切到仅音频后手机还在上传画面、网速很大"。除了 scrcpy 没停干净以外，
        # 本函数也是一条真会**反向要求手机开画面**的路径：`POST /fallback?on=1`
        # （让服务端开始收帧）+ `mirror_video on=1` + `mirror_start`（让手机重新采集上传）。
        # 而触发它的场景恰恰包括"scrcpy 刚起来就退/被我们收掉"——正是切仅音频那一下。
        # 仅音频模式用户明确不要画面，所以这里直接不动作（面板照常显示）。
        # ⚠️ 判据取"或"：`_mirror_mode` 由后台 `/status` 每 1s 采样，切模式的一瞬间
        #   可能还停在旧值；`_media_panel_on` 是**模式切换路径自己**在显示面板时置的，
        #   两者任一为真就按仅音频处理（多拦一次没有副作用：仅音频本来就不该回退）。
        _audio_only = (str(getattr(self, "_mirror_mode", "0")) == "1"
                       or bool(getattr(self, "_media_panel_on", False)))
        if _audio_only:
            # P2（scrcpy-bridge 审）：这条路径可能被"scrcpy 启动失败"之类的调用点反复触发，
            # 仅音频下每次都写日志会刷屏 → 只记第一次（不置 `_selfbuilt`：
            # 用户切回音视频后真需要回退时，这条路必须还能走）。
            if not getattr(self, "_audio_only_fallback_logged", False):
                self._audio_only_fallback_logged = True
                try:
                    _log("[投屏B] 仅音频模式：跳过自研视频回退（绝不请求手机开画面）：%s"
                         % reason)
                except Exception:
                    pass
            return
        self._selfbuilt = True
        try:
            _log("[投屏B] 回退到自研投屏：%s" % reason)
        except Exception:
            pass
        try:
            self.toast_msg.emit("adb 连不上，已回退到自研投屏", 6.0)
        except Exception:
            pass
        # ① 服务端恢复收画面帧
        try:
            requests.post(BASE + "/fallback", params={"on": 1},
                          timeout=3, headers=AUTH_HDR)
        except Exception:
            pass
        # ② 手机恢复画面采集 + 确保投屏在跑
        try:
            self._main_cmd("mirror_video", {"on": 1})
            self._main_cmd("mirror_start")
        except Exception:
            pass
        # ③ 把画面区显示出来（scrcpy 模式会把它藏掉）
        # 2026-10-25 修：仅音频时要显示媒体面板，不能无条件把 view 顶上来
        self._show_chain_content("view")
        self._show_now("自研投屏回退：%s" % reason)

    def _show_fallback_if_no_scrcpy(self):
        """8 秒还没等到 scrcpy 窗口 → 把普通窗口显示出来，别让用户干瞪眼。"""
        if not getattr(self, "_hide_until_scrcpy", False):
            return
        self._hide_until_scrcpy = False
        try:
            self.show()
            self.toast_msg.emit("scrcpy 没起来（看 ~/PhoneHub/data/live_window.log）", 6.0)
        except Exception:
            pass

    def _enter_original_chain(self, reason, toast=None):
        """切到「原始投屏链路」形态：**不起 scrcpy**，本窗口画面区直接收 /stream。

        ⚠️ 与 `_fallback_selfbuilt` 的分工（别搞混，也别合并）：
          · `_fallback_selfbuilt` = adb/scrcpy **连不上**时的兜底：要 POST /fallback?on=1
            让服务端恢复收帧，还要 `mirror_video on=1` 让手机重新开始采集；
          · 本函数 = 用户**主动**选的原始链路（服务端 capture_video=True）：手机本来就在
            采集上传，`_discard_video()` 会自动收帧，所以这里只需要「收掉 scrcpy + 显示画面区」。

        收 scrcpy 必须用 `quiet=True`：默认路径会 `_main_cmd("mirror_stop")` 通知手机
        停止投屏 —— 而手机正是要在这条链路上继续投屏，那样会把用户的投屏直接掐掉。
        """
        was_running = getattr(self, "_scrcpy_proc", None) is not None
        if was_running:
            self._stop_scrcpy(quiet=True)
        self._orig_chain = True
        # 已经处理过这一轮，别让 tick() 的防抖计数再触发一次同样的动作
        self._cv_true_hits = max(getattr(self, "_cv_true_hits", 0), 2)
        try:
            _log("[链路] 原始投屏链路：%s" % reason)
        except Exception:
            pass
        # 画面区内容按**当前模式**决定（2026-10-25 修：仅音频时不能把 view 顶上来盖住面板）
        self._show_chain_content("view")
        try:
            self.swipe_btn.setVisible(True)      # 两点滑动属于自研画面链路
            self.scrcpy_btn.setText("投屏B · scrcpy H.265")
        except Exception:
            pass
        if toast or was_running:
            try:
                self.toast_msg.emit(
                    toast or "手机切到原始投屏链路：已停止 scrcpy", 4.0)
            except Exception:
                pass
        # 窗口被 scrcpy 模式藏起来过 → 现在必须露面（否则用户只看到 scrcpy 没了、窗口也没了）
        try:
            if not self.isVisible():
                self._show_now("原始投屏链路：%s" % reason)
        except Exception:
            pass

    @staticmethod
    def _force_foreground(hwnd):
        """把任意窗口强行提到前台。

        ⚠️ Windows 有前台锁（SetForegroundWindow 对非前台进程常常静默失败），
        所以先模拟一次 ALT 键（系统认为"用户有输入意图"就放行），再 SetForegroundWindow；
        还不行就用 AttachThreadInput 把本线程挂到目标线程上再抢。
        """
        import ctypes
        u = ctypes.windll.user32
        k = ctypes.windll.kernel32
        SW_RESTORE = 9
        if u.IsIconic(hwnd):
            u.ShowWindow(hwnd, SW_RESTORE)
        try:
            u.keybd_event(0x12, 0, 0, 0)      # ALT down
            u.keybd_event(0x12, 0, 2, 0)      # ALT up
        except Exception:
            pass
        u.SetForegroundWindow(hwnd)
        u.SetFocus(hwnd)
        if int(u.GetForegroundWindow()) == int(hwnd):
            return True
        # 兜底：AttachThreadInput
        try:
            fg = u.GetForegroundWindow()
            tid_cur = k.GetCurrentThreadId()
            tid_fg = u.GetWindowThreadProcessId(fg, None)
            if tid_fg and tid_fg != tid_cur:
                u.AttachThreadInput(tid_cur, tid_fg, True)
                u.SetForegroundWindow(hwnd)
                u.SetFocus(hwnd)
                u.AttachThreadInput(tid_cur, tid_fg, False)
        except Exception:
            pass
        return int(u.GetForegroundWindow()) == int(hwnd)

    #: 电脑键盘是否直接打进手机（见 _start_scrcpy 里的 --keyboard= 说明）
    _kbd_mode = "sdk"

    #: 热键注册失败时，toast 里给的"还能怎么办"提示（按 id 索引）。
    #: 用户 #7 的原始抱怨是"按了没反应"——失败必须让用户能自查，而不是静默失败。
    _HOTKEY_FAIL_HINT = {
        1: "，或用窗口顶栏的 ⌨ 按钮",
        2: "，或点一下窗口再试一次",
        3: "，或点窗口顶栏的 📌 按钮",
    }

    # ── #7 全局热键：注册 / 注销 / 分发（焦点无关的输入入口）──────────────

    def _hotkey_apis(self):
        """给 RegisterHotKey / UnregisterHotKey 设好 argtypes。

        ⚠️ 64 位下不设 argtypes，HWND 会被当 32 位 int 截断 → 注册到一个不存在的窗口，
        热键永不生效**且不报错**（和 `_user32()` 里 FindWindowW.restype 是同一个坑）。
        """
        import ctypes
        u = self._user32()
        try:
            u.RegisterHotKey.argtypes = [ctypes.c_void_p, ctypes.c_int,
                                         ctypes.c_uint, ctypes.c_uint]
            u.RegisterHotKey.restype = ctypes.c_bool
            u.UnregisterHotKey.argtypes = [ctypes.c_void_p, ctypes.c_int]
            u.UnregisterHotKey.restype = ctypes.c_bool
        except Exception:
            pass
        return u

    def _rearm_hotkeys(self, force=False):
        """注册全局热键；**HWND 变了就重注册**（setWindowFlag 会重建原生句柄）。

        `toggle_topmost()` / 贴条换标志都会重建 hwnd —— 旧注册会跟着旧窗口一起失效，
        所以每次 showEvent 都调一次这里（hwnd 没变时是 no-op）。
        返回：是否至少注册成功 1 个。

        #7 补充（Lead 2026-10-26 拍板）：**注册失败要给用户一次 toast**。
        用户原始抱怨就是"按了没反应"——如果刚好撞上组合键被别的程序占用，静默失败
        等于告诉他"还是没修好"。所以每个失败的键**只提示一次**（记在
        `_hotkey_fail_told` 里，注销时清空 → 重开窗口允许再提示一次），
        并且**不静默换兜底键**（用户不知道的键生效反而会造成困惑）。
        """
        try:
            hwnd = int(self.winId())
        except Exception:
            return False
        if (not force and getattr(self, "_hotkey_hwnd", None) == hwnd
                and getattr(self, "_hotkeys_ok", 0)):
            return True
        u = self._hotkey_apis()
        ok = 0
        told = getattr(self, "_hotkey_fail_told", None)
        if told is None:
            told = self._hotkey_fail_told = set()
        for hid, mods, vk, desc in HOTKEYS:
            try:
                if u.RegisterHotKey(hwnd, hid, mods, vk):
                    ok += 1
                    continue
                _log("[热键] 注册失败（多半被别的程序占用）：%s" % desc)
            except Exception as e:
                _log("[热键] 注册异常 %s: %r" % (desc, e))
            # 每个键只提示一次（同一窗口生命周期内）
            if hid in told:
                continue
            told.add(hid)
            try:
                _name = desc.split(" ")[0]          # 例如 "Ctrl+Alt+T"
                _hint = self._HOTKEY_FAIL_HINT.get(hid, "")
                self.toast_msg.emit(
                    "热键 %s 被别的程序占用 —— 请关掉占用它的软件%s" % (_name, _hint),
                    6.0)
            except Exception:
                pass
        self._hotkey_hwnd = hwnd
        self._hotkeys_ok = ok
        if ok:
            _log("[热键] 已注册 %d/%d 个全局热键（Ctrl+Alt+T/I/M，焦点无关）"
                 % (ok, len(HOTKEYS)))
        return ok > 0

    def _unregister_hotkeys(self, quiet=False):
        """注销全局热键。

        ⚠️ **必须同时复位** `_hotkeys_ok / _hotkey_hwnd`：`_rearm_hotkeys()` 的 no-op
        判断是「hwnd 没变 且 _hotkeys_ok 非 0 就直接 return」——只注销不复位的话，
        重新显示时会被误判成"还注册着呢"，于是**再也不注册**（热键永久失效）。
        """
        u = self._hotkey_apis()
        hwnd = getattr(self, "_hotkey_hwnd", None)
        n = 0
        if hwnd:
            for hid, _mods, _vk, _desc in HOTKEYS:
                try:
                    if u.UnregisterHotKey(hwnd, hid):
                        n += 1
                except Exception:
                    pass
        self._hotkeys_ok = 0
        self._hotkey_hwnd = None
        # 注销 = 窗口生命周期结束（hide/close）→ 清空"已提示过失败"的记录，
        # 让下次重新显示时**允许再提示一次**（同一次显示周期内绝不重复弹）。
        self._hotkey_fail_told = set()
        if n and not quiet:
            _log("[热键] 已注销 %d 个全局热键" % n)
        return n

    def _install_hotkey_filter(self):
        """把 `_HotKeyFilter` 装到 QApplication（整个进程只需要一份）。"""
        if getattr(self, "_hotkey_filter", None) is not None:
            return
        try:
            from PyQt5.QtWidgets import QApplication
            app = QApplication.instance()
            if app is None:
                return
            # ⚠️ offscreen 平台的假窗口没有真实 MSG 指针，Qt 在这条路径上会抛
            #   `TypeError: invalid result from ...nativeEventFilter()`
            #   （scrcpy-bridge 实测：offscreen 下连 `return False` 都抛，windows 平台正常）。
            #   全队的离屏自测都会构造本窗口 + show + processEvents —— 不跳过安装就会
            #   把别人的 harness 一起炸掉。真机上（windows 平台）照常安装。
            try:
                if str(app.platformName()).lower() in ("offscreen", "minimal"):
                    _log("[热键] offscreen/minimal 平台跳过安装（原生过滤器在离屏平台会抛 TypeError）")
                    return
            except Exception:
                pass
            f = _HotKeyFilter(self)
            app.installNativeEventFilter(f)
            self._hotkey_filter = f
            _log("[热键] 原生事件过滤器已安装（WM_HOTKEY 分发就绪）")
        except Exception as e:
            _log("[热键] 事件过滤器安装失败: %r" % (e,))

    def _on_hotkey(self, hid):
        """`WM_HOTKEY` → 具体动作。热键与焦点无关，scrcpy 窗口在前台也照常生效。

        返回 True = **本函数认领并处理了**这条消息（过滤器据此决定是否吞掉）；
        未知 id 必须返回 False —— 不然别人的 WM_HOTKEY 也会被我们吞掉。
        """
        hid = int(hid)
        if hid not in [h[0] for h in HOTKEYS]:
            _log("[热键] 忽略未知 id=%s" % hid)
            return False
        try:
            if hid == 1:
                self.toast_msg.emit("已打开输入框（Ctrl+Alt+T）", 2.0)
                self._open_text_input()
            elif hid == 2:
                self.toast_msg.emit("已切换输入法（Ctrl+Alt+I）", 2.5)
                self.switch_phone_ime()
            elif hid == 3:
                self.toggle_topmost()
                self.toast_msg.emit("置顶：%s（Ctrl+Alt+M）"
                                    % ("开" if self._topmost else "关"), 2.0)
            return True
        except Exception as e:
            _log("[热键] 处理 id=%s 失败: %r" % (hid, e))
            return False

    # ── 输入文字（顶栏 ⌨ 按钮 / Ctrl+Alt+T 共用同一条路）───────────────

    def _make_text_input_dialog(self):
        """建「输入文字到手机」对话框（**不 exec** —— 离屏测试要断言它的窗口标志）。"""
        from PyQt5.QtWidgets import QInputDialog
        dlg = QInputDialog(self, Qt.WindowStaysOnTopHint | Qt.Dialog)
        dlg.setWindowTitle("输入文字到手机")
        dlg.setLabelText("输入要打进手机的文字（整段发送，走 PhoneHub 输入法）：")
        dlg.setInputMode(QInputDialog.TextInput)
        dlg.resize(460, 160)
        return dlg

    def _raise_dialog_over_scrcpy(self, dlg):
        """把对话框顶到最前（scrcpy 是本窗口的 **owned window**，会压住普通子窗口）。

        三层保险：
          1. 原生 `SetWindowPos(HWND_TOPMOST)` —— 直接改 Z 序，绕开 Qt 标志；
          2. `_force_foreground()` —— 复用已有的前台夺取逻辑：先 `SetForegroundWindow`，
             Windows 前台锁拒绝时用 `AttachThreadInput` 兜底（这是实测唯一稳的办法）；
          3. `SetFocus` —— 让输入框直接拿到键盘焦点，用户不用再点一下。
        （只做 `SetForegroundWindow` 不行：非前台进程调用它常被系统**静默拒绝**。）
        """
        try:
            hwnd = int(dlg.winId())
        except Exception:
            return
        try:
            SWP_NOSIZE, SWP_NOMOVE, SWP_SHOWWINDOW = 0x0001, 0x0002, 0x0040
            HWND_TOPMOST = -1
            u = self._user32()
            u.SetWindowPos(hwnd, HWND_TOPMOST, 0, 0, 0, 0,
                           SWP_NOSIZE | SWP_NOMOVE | SWP_SHOWWINDOW)
        except Exception:
            pass
        try:
            self._force_foreground(hwnd)      # 内含 AttachThreadInput 兜底
        except Exception:
            pass
        try:
            self._user32().SetFocus(hwnd)
        except Exception:
            pass

    def _open_text_input(self):
        """弹输入框 → 整段文字经 PhoneHub 输入法打进手机。

        ⌨ 按钮（`focus_keyboard`）和全局热键 Ctrl+Alt+T 都走这里 —— 热键**不依赖
        本窗口有焦点**，所以 scrcpy 窗口在前台时也能打字（#7 / #6 的输入部分）。
        """
        try:
            dlg = self._make_text_input_dialog()
            self._raise_dialog_over_scrcpy(dlg)
            ok = dlg.exec_()
            text = dlg.textValue() if ok else ""
            if ok and text:
                self._send_text_to_phone(text)
            elif ok:
                self.toast_msg.emit("没输入内容，未发送", 2.0)
        except Exception as e:
            try:
                self.toast_msg.emit("输入框打开失败: %s" % e, 3.0)
            except Exception:
                pass

    def focus_keyboard(self):
        """⌨ 键盘输入（顶栏按钮）：弹输入框 → PhoneHub 输入法 commitText。

        2026-10-26（#7）：真正保证"scrcpy 模式下也能打字/切输入法"的是**全局热键**
        Ctrl+Alt+T / Ctrl+Alt+I（见 `_on_hotkey`）—— scrcpy 窗口有焦点时本窗口
        收不到任何按键，也点不到本窗口的按钮。这个按钮保留给"焦点本来就在本窗口"的场合。
        """
        self._open_text_input()

    def _send_text_to_phone(self, text):
        """把整段文字交给桌面端主服务 → 手机 PhoneHub 输入法（后台线程，不卡 UI）。"""
        def _work():
            ok = False
            try:
                ok = self._main_cmd("key", {"key": text})
            except Exception:
                ok = False
            try:
                head = text[:20] + ("…" if len(text) > 20 else "")
                self.toast_msg.emit(("已发送到手机：%s" % head) if ok
                                    else "发送失败（桌面端未运行？）", 3.0)
            except Exception:
                pass
        threading.Thread(target=_work, daemon=True).start()


    def focus_scrcpy(self):
        """把键盘焦点交给 scrcpy 窗口（键盘/中文输入法就能直接打进手机）。

        为什么要这个按钮：竖条是独立窗口，点它会把焦点抢过来，之后打字全落在竖条上，
        手机完全收不到。scrcpy 本身支持物理键盘映射 + Android 输入法，只要窗口有焦点就行。
        """
        proc = getattr(self, "_scrcpy_proc", None)
        if proc is None or proc.poll() is not None:
            # ui-window #12 已删掉「投屏B」按钮 → 文案不能再让用户去点它
            self.toast_msg.emit(
                "scrcpy 投屏没在跑：请在手机上开始投屏（电脑端会自动拉起）", 4.0)
            return
        try:
            import ctypes
            from ctypes import wintypes
            user32 = ctypes.windll.user32
            user32.FindWindowW.restype = wintypes.HWND
            hwnd = user32.FindWindowW(None, self.SCRCPY_TITLE)
            if not hwnd:
                self.toast_msg.emit("找不到 scrcpy 窗口", 3.0)
                return
            ok = self._force_foreground(hwnd)
            self.toast_msg.emit(
                "键盘已切换到手机，直接打字即可" if ok
                else "切前台被系统拦住了，手动点一下 scrcpy 窗口再打字", 4.0)
        except Exception as e:
            self.toast_msg.emit("切换键盘焦点失败: %s" % e, 3.0)

    def toggle_pin_stick(self):
        """贴条老的「置顶」开关 —— 2026-10-25（#15）已**合并**到唯一那个置顶按钮。

        保留方法名/入口只为兼容老调用点（`_build_stick_panel` 手里还捏着
        pin_stick_btn）：真正的状态只有 `_topmost` 一份，贴条下改窗口标志的分支
        也已经并入 `toggle_topmost()`。**不要再在这里单独翻转状态**。
        """
        self.toggle_topmost()

    #: 贴条用的竖排按钮列表（顺序即显示顺序）
    def _build_stick_panel(self):
        """把底部按钮改成**竖排**，用于贴左侧的窄条。

        ⛔ DEAD CODE：**不要调用**。2026-10-24 起已不再做竖条贴条形态（`_dock_to_scrcpy`
        也没有调用点）；本函数内部会 `bottom_bar.setVisible(False)` —— 直接撞用户铁律
        「顶部状态条 + 底部按钮栏永远保留」。留着只为历史可读性。

        ⚠️ 贴左边时宽度只有 240px，横排两列按钮根本挤不下，所以搬到一个
        QVBoxLayout 里竖向排。退出投屏B 时再搬回原来的两排。
        """
        if getattr(self, "_stick_panel", None) is not None:
            return
        from PyQt5.QtWidgets import QVBoxLayout as _VBox, QWidget as _W
        panel = _W(self)
        col = _VBox(panel)
        col.setContentsMargins(6, 6, 6, 6)
        col.setSpacing(6)
        # 2026-10-23（用户要求）：
        #   · 去掉「关闭投屏B」按钮（要关 scrcpy 直接关它自己的窗口就行）
        #   · 按钮全部做成正方形，文字允许换行（多行显示）
        col.setSpacing(8)
        # ⚠️ 2026-10-25（ui-window #12/#15）：kbd_btn 已移进顶栏、pin_stick_btn / scrcpy_btn
        #   已从底栏删除。贴条时**只能搬这四个**，否则 kbd_btn 会被搬进
        #   _unbuild_stick_panel 时 deleteLater() 的面板里（顶栏按钮永久消失）。
        btns = [getattr(self, n, None) for n in
                ("audio_btn", "rec_btn", "ctrl_btn", "swipe_btn")]
        for b in btns:
            if b is None:
                continue
            try:
                b.setFixedSize(self.STICK_BTN, self.STICK_BTN)
                b.setText(_wrap_stick_text(b.text()))
            except Exception:
                pass
            col.addWidget(b, 0, Qt.AlignHCenter)
        col.addStretch(1)
        root = self.layout()
        if root is not None:
            root.addWidget(panel)
        self._stick_panel = panel
        self.bottom_bar.setVisible(False)
        panel.setVisible(True)

    def _unbuild_stick_panel(self):
        """退出投屏B：把按钮搬回原来的两排横排。

        ⛔ DEAD CODE：**不要调用**（与 `_build_stick_panel` 成对，两者当前都没有调用点）。
        它会 `bottom_bar.setVisible(True)` / 把控件搬回去 —— 只在"真的做竖条贴条形态"
        时才需要，而 2026-10-24 起已经没有那个形态了。
        """
        panel = getattr(self, "_stick_panel", None)
        if panel is None:
            return
        back1 = [getattr(self, n, None) for n in ("audio_btn", "rec_btn")]
        # 与 _build_stick_panel 严格对称：只搬回这四个（见那边的说明）
        back2 = [getattr(self, n, None) for n in ("ctrl_btn", "swipe_btn")]
        for b in back1:
            if b is not None:
                self._row1.addWidget(b)
        for b in back2:
            if b is not None:
                self._row2.addWidget(b)
        try:
            panel.setVisible(False)
            panel.deleteLater()
        except Exception:
            pass
        self._stick_panel = None
        self.bottom_bar.setVisible(True)

    def _dock_to_scrcpy(self):
        """把本窗口压缩成只剩底部控制条，并贴在 scrcpy 窗口正下方跟随。

        ⛔ DEAD CODE：**不要调用**（2026-10-24 起改为"scrcpy 窗口居中摆进画布区"，
        见 `_sync_scrcpy_to_shell`）。本函数会藏 `top_bar_row`，撞用户铁律「两栏永在」。

        历史原因（2026-10-22 用户要求）：
          scrcpy 的窗口是 SDL2/GL 自己渲染的，**不能**把 Qt 控件塞进去。
          但用户希望「投屏B 时也能用原来那些按钮」——
          所以让本窗口只保留底部控制条，像一条"播放器控制栏"贴在 scrcpy 窗口下方，
          scrcpy 管画面，我们管按钮，各司其职。
        """
        proc = getattr(self, "_scrcpy_proc", None)
        if proc is None:
            return
        # ★ 用户要求：关掉 scrcpy 时本窗口也要同时关掉
        if proc.poll() is not None:
            # ⚠️ 2026-10-23：不能一看到 scrcpy 退出就把窗口收掉。
            #   scrcpy 起不来（adb 忙 / 设备没连上 / 端口占用）时它会在 1 秒内就退，
            #   这里若无条件 close，用户看到的就是「窗口一闪就没了，一直打不开」。
            #   只有**真正跑过一会儿**（>3s，说明画面正常过）的退出才收窗口；
            #   秒退的只提示原因，窗口留着，用户可以手动再点「投屏B」。
            _ran = 0.0
            try:
                _ran = time.monotonic() - getattr(self, "_scrcpy_start_ts", 0.0)
            except Exception:
                pass
            if _ran < 3.0:
                if not getattr(self, "_scrcpy_fail_notified", False):
                    self._scrcpy_fail_notified = True
                    try:
                        self.toast_msg.emit(
                            "scrcpy 启动失败（退出码 %s），窗口保留；查 ~/PhoneHub/data/live_window.log"
                            % proc.poll(), 6.0)
                    except Exception:
                        pass
                return
            try:
                self.toast_msg.emit("scrcpy 已退出，关闭控制条", 2.5)
            except Exception:
                pass
            self._stop_scrcpy()
            return
        try:
            import ctypes
            from ctypes import wintypes
            user32 = ctypes.windll.user32
            user32.FindWindowW.restype = wintypes.HWND
            hwnd = user32.FindWindowW(None, self.SCRCPY_TITLE)
            if not hwnd:
                return
            rect = wintypes.RECT()
            if not user32.GetWindowRect(hwnd, ctypes.byref(rect)):
                return
            w = max(rect.right - rect.left, 320)
            x = rect.left
            y = rect.bottom
            if not getattr(self, "_scrcpy_docked", False):
                self.view.setVisible(False)
                self.scrcpy_host.setVisible(False)
                # 用户明确要求：**只保留下面那两排按钮**，顶部状态栏也藏掉
                try:
                    self.top_bar_row.setVisible(False)
                except Exception:
                    pass
                self._dock_geom_bak = self.geometry()
                # ⚠️ 必须清掉最小尺寸：竖排 6 个按钮的 minimumSizeHint 有 300 多 px，
                #    Qt 不让窗口缩到比它更矮 → 控制条比 scrcpy 窗口高一大截。
                try:
                    self.setMinimumSize(1, 1)
                except Exception:
                    pass
                self._build_stick_panel()
                self._scrcpy_docked = True
                # 2026-10-23（用户要求）：去掉标题栏，并且在任务栏和 Alt+Tab 里都消失。
                # Qt.Tool = 工具窗口：不进任务栏、不进 Alt+Tab；
                # FramelessWindowHint = 没有标题栏；再叠 WindowStaysOnTop 让它不被 scrcpy 压住。
                # ⚠️ setWindowFlags 会重建原生窗口，winId 变了，所以必须放在
                #    _build_stick_panel() 之后、下面用 self.winId() 之前。
                try:
                    # 2026-10-23：**不再加 WindowStaysOnTop** —— 竖条贴在 scrcpy 左侧外面、
                    # 不重叠，不需要抢 Z 序；之前加了它反而和 scrcpy 互相盖。
                    self.setWindowFlags(Qt.FramelessWindowHint | Qt.Tool)
                    self._stick_flags_on = True
                except Exception:
                    pass
                # scrcpy 窗口已经存在 → 现在才允许露面（之前一直是隐藏待命状态）。
                try:
                    self._hide_until_scrcpy = False
                    # 刚出现时给 3 秒"宽限期"：无论前台是谁都先显示出来，
                    # 否则 scrcpy 万一没拿到前台，竖条会一直藏着，用户以为没反应。
                    self._dock_grace_until = time.monotonic() + 3.0
                    self.show()
                except Exception:
                    pass
            # ★ 2026-10-22 用户改主意：贴**左侧**（底部不好弄）。
            #   左侧竖条，高度跟随 scrcpy 窗口；宽度固定 240。
            sw = user32.GetSystemMetrics(0)
            sh = user32.GetSystemMetrics(1)
            fullscreen = (rect.left <= 0 and rect.top <= 0
                          and (rect.right - rect.left) >= sw
                          and (rect.bottom - rect.top) >= sh)

            # 显隐规则（用户要求「全屏时显示状态随置顶和焦点变化」）：
            #   · 置顶 → 一直显示
            #   · 没置顶 → scrcpy 全屏时自动藏起来（否则挡住画面）；
            #                非全屏时正常显示，且跟随 scrcpy 获得/失去焦点
            # ★ 2026-10-23（用户要求）：竖条和 scrcpy 窗口**随对方的显隐而显隐**。
            #   scrcpy 被最小化 / 隐藏（Alt+Tab 切走、点了最小化）→ 竖条一起藏起来；
            #   恢复显示 → 竖条也跟着回来。
            try:
                sw_visible = bool(user32.IsWindowVisible(hwnd)) and not bool(user32.IsIconic(hwnd))
            except Exception:
                sw_visible = True
            if not sw_visible:
                if self.isVisible():
                    self.setVisible(False)
                return
            # ★ 2026-10-23（用户澄清后重定）：竖条贴在 scrcpy 窗口**左侧外面**，
            #   两者不重叠 ⇒ **不需要任何"躲遮挡"逻辑**，无条件显示即可。
            #   （之前那套"跟随前台/遮挡切换"是竖条叠在 scrcpy 上时才需要的，
            #     而且会把刚起好的竖条立刻藏起来，用户看到的就是"窗口又没了"。）
            #   唯一例外：scrcpy 被最小化/隐藏 → 竖条跟着藏（见上面的 sw_visible 判断）。
            want = True

            # ★ 改成窄长条（用户要求「变成一个长条」）
            W_STICK = self.STICK_W
            stick_h = max(rect.bottom - rect.top, 1)
            stick_x = rect.left - W_STICK
            if stick_x < 0:                      # 左边放不下 → 贴右侧
                stick_x = rect.right
            # ⚠️ 必须用原生 SetWindowPos 对齐：Qt 的 setGeometry 会按窗口边框做换算，
            #    和 GetWindowRect 拿到的外层矩形差一个标题栏高度 → 怎么调都"没对齐"。
            #    这里直接对我们的 HWND 设**外层矩形**，和 scrcpy 逐像素对齐。
            SWP_NOZORDER, SWP_NOACTIVATE = 0x0004, 0x0010
            SWP_SHOWWINDOW, SWP_HIDEWINDOW = 0x0040, 0x0080
            # ⚠️ SWP_SHOWWINDOW 会**强制**显示窗口 —— 我们刚 setVisible(False) 收起来的
            #    竖条会被它每 5ms 又拉回来，等于"跟着遮挡切换"完全失效。
            #    所以显隐先交给 Qt，再由这里按 want 选 SHOW / HIDE。
            if self.isVisible() != want:
                self.setVisible(want)
            user32.SetWindowPos(
                int(self.winId()), None,
                int(stick_x), int(rect.top), int(W_STICK), int(stick_h),
                SWP_NOZORDER | SWP_NOACTIVATE |
                (SWP_SHOWWINDOW if want else SWP_HIDEWINDOW))
        except Exception:
            pass

    def _undock_from_scrcpy(self):
        """退出投屏B：恢复成正常的画面窗口。"""
        # 2026-10-23：贴条时是无边框工具窗口，退出来要还原成普通窗口，
        # 否则关掉 scrcpy 之后这个窗口既没标题栏、也不在任务栏里。
        if getattr(self, "_stick_flags_on", False):
            try:
                self.setWindowFlags(Qt.Window)
                self.show()
            except Exception:
                pass
            self._stick_flags_on = False
        try:
            if getattr(self, "_dock_timer", None):
                self._dock_timer.stop()
            if getattr(self, "_follow_timer", None):
                self._follow_timer.stop()
            self._scrcpy_following = False
            self._follow_ready = False
        except Exception:
            pass
        if getattr(self, "_scrcpy_docked", False):
            try:
                bak = getattr(self, "_dock_geom_bak", None)
                if bak is not None:
                    self.setGeometry(bak)
            except Exception:
                pass
            # 2026-10-25 自审：这里原来无条件把 view / top_bar 显示出来，
            # 仅音频时会把媒体面板盖住（用户看到的"等待手机画面"就是这个）。
            self._show_chain_content("view")
            try:
                self.swipe_btn.setVisible(True)
            except Exception:
                pass
            try:
                self.setMinimumSize(0, 0)     # 恢复自动最小尺寸
            except Exception:
                pass
            self._unbuild_stick_panel()
            self._scrcpy_docked = False

    def _embed_scrcpy(self):
        """**已废弃**：真正的嵌入在 `_scrcpy_child_adopt()`（2026-10-28 起，子窗口模式）。

        ⚠️ 2026-10-22 这里曾写着"SetParent → SDL2/GL 停止绘制 → 纯黑"，**那个结论是错的**：
        当时只 `SetParent` 而**没有把窗口样式改成 `WS_CHILD`**，Windows 因此不按子窗口绘制。
        正确姿势（`WS_CHILD` + `SWP_FRAMECHANGED`）下，direct3d / opengl / software
        三个 render driver 都实测正常出画（见 `desktop/_smoke_scrcpy_geom.py`）。
        """
        return

    def _resize_scrcpy(self):
        """把 scrcpy 窗口摆到 scrcpy_host 的屏幕矩形上（跟随移动/缩放）。"""
        hwnd = getattr(self, "_scrcpy_hwnd", None)
        if not hwnd or getattr(self, "_scrcpy_proc", None) is None:
            return
        try:
            import ctypes
            host = self.scrcpy_host
            if not host.isVisible():
                return
            tl = host.mapToGlobal(host.rect().topLeft())
            w = max(host.width(), 1)
            h = max(host.height(), 1)
            SWP_NOZORDER, SWP_NOACTIVATE, SWP_SHOWWINDOW = 0x0004, 0x0010, 0x0040
            ctypes.windll.user32.SetWindowPos(
                hwnd, None, int(tl.x()), int(tl.y()), w, h,
                SWP_NOZORDER | SWP_NOACTIVATE | SWP_SHOWWINDOW)
        except Exception:
            pass

    # ── scrcpy 无边框窗口跟随本窗口（2026-10-24 用户再定案，去掉竖条方案）──────
    #: scrcpy 窗口是否已做过 owner / 扩展样式设置
    _follow_ready = False
    #: 是否处于"scrcpy 跟随"模式（供 _poll_status 判断要不要开键盘转发）
    _scrcpy_following = False

    def _follow_attach(self, hwnd):
        """只把 scrcpy 设成本窗口的 **owned window**（保证它压在壳之上、不进任务栏）。

        ⚠️ 2026-10-24（用户拍板方案 A）：**不再设 WS_EX_TRANSPARENT / NOACTIVATE**。
        原因：那会把所有鼠标键盘事件挡回本窗口，走"归一化坐标 + HTTP 转发"那套老链路，
        每点一下绕一圈 127.0.0.1，且 scrcpy 模式下 view 没有画面、坐标还算错 →
        实测就是"看着是 scrcpy 的画面，操作却几乎没法用"。现在输入全交给 scrcpy 原生处理。
        ⚠️ 仍然**不 SetParent**（10-22 实测：SetParent 会让 SDL/GL 停止绘制 → 纯黑）。
        """
        import ctypes
        u = ctypes.windll.user32
        WS_EX_TOOLWINDOW = 0x00000080
        try:
            u.SetWindowLongPtrW.restype = ctypes.c_void_p
            u.SetWindowLongPtrW.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p]
            u.SetWindowLongPtrW(int(hwnd), -8, ctypes.c_void_p(int(self.winId())))
        except Exception:
            try:
                u.SetWindowLongW(int(hwnd), -8, int(self.winId()))
            except Exception:
                pass
        try:
            ex = u.GetWindowLongW(int(hwnd), -20)
            u.SetWindowLongW(int(hwnd), -20, ex | WS_EX_TOOLWINDOW)
        except Exception:
            pass

    def _win_rect(self, hwnd):
        """取任意窗口的**外层**矩形 (x, y, w, h)；失败返回 None。

        ⚠️ 必须用 Win32 `GetWindowRect` 而不是 Qt 的 geometry/frameGeometry：
        这里要拿去和 scrcpy 的 GetWindowRect 逐像素比较，两边的坐标系必须同源
        （Qt 的 geometry 是**客户区**，还带着 DPI 换算，混用会永远差一个标题栏高度）。
        """
        import ctypes
        from ctypes import wintypes
        r = wintypes.RECT()
        if not ctypes.windll.user32.GetWindowRect(int(hwnd), ctypes.byref(r)):
            return None
        return (int(r.left), int(r.top),
                int(r.right - r.left), int(r.bottom - r.top))

    def _scrcpy_rect(self, hwnd):
        """scrcpy 窗口的外层矩形（就是 _win_rect，保留这个名字方便读）。"""
        return self._win_rect(hwnd)

    def _canvas_offsets(self):
        """画布区（view）相对本窗口**客户区**原点的偏移 + 下方剩余高度。

        返回 (dx, dy, dbottom)：
          · 画布左上 = 客户区左上 + (dx, dy)      （dy = 顶部状态条高度）
          · 客户区高 = dy + 画布高 + dbottom      （dbottom = 底部按钮区高度）
        即「画布区 = 本窗口客户区 − top_bar_row − bottom_bar」（任务要求的口径）。
        """
        view_tl = self.view.mapToGlobal(self.view.rect().topLeft())
        win_tl = self.mapToGlobal(self.rect().topLeft())     # 客户区左上角
        dx = int(view_tl.x() - win_tl.x())
        dy = int(view_tl.y() - win_tl.y())
        dbottom = max(int(self.height()) - dy - int(self.view.height()), 0)
        return dx, dy, dbottom

    def _sync_shell_to_scrcpy(self, rc_scrcpy):
        """**scrcpy 驱动**：本窗口按 scrcpy 的位置/尺寸重算自己（画布区与它完全重合）。"""
        sx, sy, sw, sh = rc_scrcpy
        dx, dy, dbottom = self._canvas_offsets()
        # 客户区尺寸 = 画布尺寸 + 两侧/上下余量
        want_cw = sw + 2 * dx
        want_ch = dy + sh + dbottom
        # 客户区左上要落在 (sx - dx, sy - dy)
        want_cx = sx - dx
        want_cy = sy - dy
        # 客户区坐标 → 外层矩形坐标（边框换算交给 Qt，别自己猜标题栏高度）
        fg = self.frameGeometry()
        geo = self.geometry()
        fx = geo.x() - fg.x()
        fy = geo.y() - fg.y()
        # Lead 裁决 ②：这条是"scrcpy 驱动壳"的程序性改尺寸，别被 resizeEvent 误判成
        # "用户拖窗口"（否则用户正常拖 scrcpy 一次就永久失去自动重排能力）。
        self._geo_prog_ts = time.monotonic()
        self.setGeometry(int(want_cx) - int(fx), int(want_cy) - int(fy),
                         max(int(want_cw), 1), max(int(want_ch), 1))

    def _sync_scrcpy_to_shell(self, u, hwnd, _retried=False):
        """**本窗口驱动**：把 scrcpy 窗口按**画面宽高比居中**摆进本窗口画布区。

        #6（2026-10-25）：以前是直接把 scrcpy 设成 view 的矩形。但画布比（420x~660
        ≈0.64）和竖屏视频比（1080x2340≈0.46）对不上，scrcpy 内部只能留黑边，而且
        内容贴窗口左上角绘制 → 用户看到"竖屏后 scrcpy 窗口贴在左侧"。
        现在：按视频比例缩放 + 水平/垂直居中（左右边距最多差 1px），再夹进屏幕可用区域。

        ⚠️ 用 SetWindowPos 直接设**外层矩形**：Qt 的 setGeometry 换算会差一个边框，
           和 GetWindowRect 比就永远"对不齐"（之前踩过）——这个约定保持不变。
        """
        view_tl = self.view.mapToGlobal(self.view.rect().topLeft())
        rc_view = (int(view_tl.x()), int(view_tl.y()),
                   int(self.view.width()), int(self.view.height()))
        if rc_view[2] < 40 or rc_view[3] < 40:   # 还没完成布局，别拿假尺寸去摆人家
            return False
        # 画布本身可能超出屏幕可用区（窗口比屏幕高/宽）→ 先夹一次，再在夹后的矩形里居中
        cx, cy, cw, ch = self._clamp_to_screen(*rc_view)
        # qa-harness P2（2026-10-25，was D6）：原来只比**尺寸**有没有被夹 —— 画布有一部分在
        # 屏幕可用区外时 `_clamp_to_screen` 可能**只挪位置不改尺寸**，这里就会把"挪动"丢掉，
        # 于是 `_fit_center_in_rect` 按屏幕外那份画布算居中、最后再被夹一次 → 结果变成
        # "贴屏幕边"而不是"在可见画布内居中"（极端情况左右边距 -359 / 359）。
        # 现在：位置或尺寸**任一**变化都采纳夹后的矩形。
        rc_fit = (cx, cy, cw, ch) if (cx, cy, cw, ch) != tuple(rc_view) else rc_view
        aspect = self._scrcpy_ratio(hwnd)
        # Round2（Lead 裁决 ①）：记下"这一次实际按哪个比例摆的" —— `_note_rotation()`
        # 用它当转屏判据的 prev，保证两条路径同口径（不再拿 nat/猜的值当基线）。
        self._placed_ratio = float(aspect) if aspect else None
        tx, ty, tw, th = self._fit_center_in_rect(rc_fit, aspect)
        # 居中结果再兜一次底（理论上是 no-op，防止未来有人改坏 _fit_center_in_rect）
        tx, ty, tw, th = self._clamp_to_screen(tx, ty, tw, th)
        want = (int(tx), int(ty), int(tw), int(th))
        SWP_NOZORDER, SWP_NOACTIVATE = 0x0004, 0x0010
        u.SetWindowPos(int(hwnd), None, want[0], want[1], want[2], want[3],
                       SWP_NOZORDER | SWP_NOACTIVATE)
        # ── 回读校验（Round2，Lead 要求①）──────────────────────────────────
        # SetWindowPos 只是"表达意图"：窗口可能有 min/max 尺寸、或被 scrcpy 自己又改了。
        # 差 >2px → 记日志并再修一次；连续失败计数（每 30 次也记一条），方便以后排查。
        def _err_of(rc):
            if not rc:
                return 999
            try:
                return max(abs(int(rc[i]) - int(want[i])) for i in range(4))
            except Exception:
                return 999

        err = _err_of(self._win_rect(hwnd))
        if err > 2:
            # 只重试**一次**（总共最多 2 次 SetWindowPos）：窗口有 min/max 尺寸时第一次
            # 会被钳，第二次才吃到我们的值；再不一致就是它自己不肯按（scrcpy resize），
            # 继续硬顶只会每拍抖动 —— 交给"空隙检测 → 重排画布"那条路解决。
            u.SetWindowPos(int(hwnd), None, want[0], want[1], want[2], want[3],
                           SWP_NOZORDER | SWP_NOACTIVATE)
            err = _err_of(self._win_rect(hwnd))
        if err > 2:
            self._scrcpy_sync_fail = int(getattr(self, "_scrcpy_sync_fail", 0)) + 1
            _n = self._scrcpy_sync_fail
            if _n <= 3 or _n % 30 == 0:
                try:
                    _log("[投屏B] 摆位回读不符：期望 %s 实得 %s（比例=%s，差 %dpx，累计 %d 次，"
                         "画布 %s）"
                         % (want, got, ("%.4f" % aspect) if aspect else "未知(1:1)", err,
                            _n, rc_view))
                except Exception:
                    pass
        else:
            self._scrcpy_sync_fail = 0
        # ── 空隙检测（Round2，Lead 要求②③）──────────────────────────────
        gaps = self._rect_gaps(rc_view, want)
        if max(gaps) > self.CANVAS_REFIT_GAP_PX:
            # 已经按**同一个视频形状**自动重排过一次 → 不再置"待重排"标记
            # （否则内联重排后的第二次 sync 又会把标记点亮，虽被 _refit_done_ratio 拦住，
            #  但日志/状态会误导人，且下一轮形状变化时会多一次无意义判断）。
            try:
                _wh = self._video_wh()
                _key = ((int(_wh[0]), int(_wh[1]), bool(self._video_is_landscape()))
                        if _wh else None)
            except Exception:
                _key = None
            _already = (_key is not None
                        and getattr(self, "_refit_done_ratio", None) == _key)
            if not _already:
                self._want_canvas_refit = True
            if not getattr(self, "_refit_logged", False):
                self._refit_logged = True
                try:
                    _log("[投屏B] 画布 %s 与视频矩形 %s 之间留边 %s（>%dpx）→ 按视频比例重排窗口"
                         "（视频尺寸=%s 比例=%s）"
                         % (rc_view, want, gaps, self.CANVAS_REFIT_GAP_PX,
                            self._video_wh(), ("%.4f" % aspect) if aspect else "未知"))
                except Exception:
                    pass
            # Round2（audio-chain 提示"别和 _force_canvas_relayout 打架"）：
            # **当场**重排窗口、然后立刻按新画布再摆一次 —— 不要留到下一拍，
            # 否则"这一拍摆一次、20ms 后再挪一次"会让用户看到闪一下。
            # `_ensure_canvas_matches_video()` 自带两道守卫：用户拖过就不动、
            # 同一视频形状只自动排一次 → 不会循环、也不会和别人的 relayout 抢。
            if (not _retried) and self._ensure_canvas_matches_video():
                try:
                    if self.layout() is not None:
                        self.layout().activate()
                except Exception:
                    pass
                return self._sync_scrcpy_to_shell(u, hwnd, _retried=True)
        else:
            self._want_canvas_refit = False
        return err <= 2

    def _ensure_canvas_matches_video(self, force=False):
        """把**窗口本身**排成视频比例，让画布 == 视频形状（零空隙）。返回是否真的排过。

        `_fit_window_to()` 按视频比例 + 屏幕可用区算客户区（保持当前位置、越界才拉回），
        所以这一步同时解决两类"缺一截"：
          ① 画布比视频"胖/瘦" → 居中后左右或上下留边（用户：右边少 ~20px / 下边少 ≥200px）；
          ② 窗口本身越出屏幕可用区 → `_clamp_to_screen` 只能把 scrcpy 拉回屏内，
             露出来的那块画布就永远没被覆盖。
        拿不到确定比例（`_video_wh()` 为 None）就不动窗口 —— 宁可先 1:1，也不乱排。

        ⚠️ Lead 裁决 ②：**不许抢用户手动调的窗口尺寸**。
          · `force=True`：首次接管 / 手机转屏 / 清晰度档变化 → 允许重排一次；
          · 否则：一旦 `_user_resized`（用户自己拖过窗口），就**不动**，只记一条日志。
            （`resizeEvent` 用 `_geo_prog_ts` 区分"程序改的"和"用户拖的"。）
        """
        wh = self._video_wh()
        if not wh:
            self._want_canvas_refit = False
            return False
        if getattr(self, "_user_resized", False) and not force:
            self._want_canvas_refit = False
            if not getattr(self, "_refit_skip_logged", False):
                self._refit_skip_logged = True
                try:
                    _log("[投屏B] 用户手动调过窗口尺寸 → 不再强行按视频比例重排"
                         "（仅转屏/换清晰度档时重排一次）")
                except Exception:
                    pass
            return False
        # Lead 拍板 (c) 的第 1 条：**同一"视频形状"只自动重排一次**。
        # 否则若重排后仍有空隙（屏幕太小 / scrcpy 不肯按我们的尺寸），
        # 每 1s 就会再排一次 → 窗口反复变形（用户会以为在闪）。
        # 转屏 / 换清晰度档 / 新一轮投屏都会把 `_refit_done_ratio` 清掉 → 允许再排一次。
        try:
            _key = (int(wh[0]), int(wh[1]), bool(self._video_is_landscape()))
        except Exception:
            _key = None
        if (not force) and _key is not None and \
                getattr(self, "_refit_done_ratio", None) == _key:
            self._want_canvas_refit = False
            if not getattr(self, "_refit_once_logged", False):
                self._refit_once_logged = True
                try:
                    _log("[投屏B] 已按视频比例 %s 重排过一次 → 不再重复重排"
                         "（剩余空隙属屏幕/窗口限制）" % (_key,))
                except Exception:
                    pass
            return False
        try:
            v_short, v_long = wh
            if self._video_is_landscape():
                fw, fh = int(v_long), int(v_short)
            else:
                fw, fh = int(v_short), int(v_long)
            # 告诉 resizeEvent：这次是我们自己改的（别误判成"用户拖窗口"）
            self._geo_prog_ts = time.monotonic()
            self._refit_ts = self._geo_prog_ts
            self._fit_window_to(int(fw), int(fh), force=True)
            lay = self.layout()
            if lay is not None:
                lay.activate()
            self._want_canvas_refit = False
            self._refit_logged = False
            self._refit_skip_logged = False
            self._refit_once_logged = False
            try:
                self._refit_done_ratio = (int(wh[0]), int(wh[1]),
                                          bool(self._video_is_landscape()))
            except Exception:
                self._refit_done_ratio = None
            self._canvas_refit_ts = time.monotonic()
            return True
        except Exception as e:
            if not getattr(self, "_refit_err_logged", False):
                self._refit_err_logged = True
                try:
                    _log("[投屏B] 按视频比例重排窗口失败: %r" % (e,))
                except Exception:
                    pass
            return False

    def _rearm_owner(self, hwnd):
        """每秒补一次 owner（SDL 偶尔会把 GWLP_HWNDPARENT 冲掉）。"""
        _now = time.monotonic()
        if _now - getattr(self, "_owner_rearm_ts", 0.0) <= 1.0:
            return
        self._owner_rearm_ts = _now
        try:
            import ctypes
            u = ctypes.windll.user32
            u.SetWindowLongPtrW.restype = ctypes.c_void_p
            u.SetWindowLongPtrW.argtypes = [ctypes.c_void_p, ctypes.c_int,
                                            ctypes.c_void_p]
            u.SetWindowLongPtrW(ctypes.c_void_p(int(hwnd)), -8,
                                ctypes.c_void_p(int(self.winId())))
        except Exception:
            pass

    def _decide_sync_src(self, rc_sh, rc_sw):
        """这一拍该由哪一边驱动？返回 "shell" / "scrcpy" / None（两边都没动 → None）。

        判定规则（`_follow_scrcpy` 的核心，单独抽出来是为了能离屏自验）：
          · 只有本窗口矩形变了 → "shell"   （用户拖/缩放了 PyQt5 窗口 → scrcpy 跟）
          · 只有 scrcpy 矩形变了 → "scrcpy"（用户拖/缩放了 scrcpy → 本窗口跟）
          · 两边都变 → 按上一次的驱动方判（防回环）；首次/未知默认 "scrcpy"（老行为）
          · 两边都没变 → None，什么都不做
        """
        prev_sh = getattr(self, "_sync_last_shell", None)
        prev_sw = getattr(self, "_sync_last_scrcpy", None)
        sh_changed = prev_sh is not None and tuple(rc_sh) != tuple(prev_sh)
        sw_changed = prev_sw is not None and tuple(rc_sw) != tuple(prev_sw)
        drv = getattr(self, "_last_sync_src", None)
        if sh_changed and not sw_changed:
            return "shell"
        if sw_changed and not sh_changed:
            return "scrcpy"
        if sh_changed and sw_changed:
            return drv if drv in ("shell", "scrcpy") else "scrcpy"
        if drv is None:
            return "scrcpy"        # 第一拍 / 刚接管：老行为，壳跟 scrcpy
        return None

    def _scrcpy_selfresized(self, rc_sw):
        """这一拍 scrcpy 的尺寸变化是**它自己**干的吗（不是用户拖的）？

        为什么需要（2026-10-26 用户 #6 原话："scrcpy 模式的窗口还大，原始投屏的还小。
        这两个都是投屏带画面的模式"）：scrcpy 拿到第一帧后会按**自己的**"合适尺寸"
        重设窗口（实测 664x1440 的视频被它改成 291x631），把我们摆好的 225x488 顶掉；
        跟随逻辑只看到"scrcpy 矩形变了"，就当成**用户拖了 scrcpy** → 本窗口跟着长 29%
        → 于是 scrcpy 链路一个尺寸、原始投屏链路另一个尺寸。

        判据（三条全满足才算"它自己"）：
          ① 用户没手动调过本窗口（`_user_resized` 为 False —— 用户拖壳才是真正的意图）；
          ② 距 scrcpy 进程起来不到 `SCRCPY_SELF_RESIZE_WINDOW_S` 秒；
          ③ 新矩形**保持视频比例**（±3%）—— 用户拖边基本都会把比例拖坏。
        另外做 0.3s 节流 + 最多重摆 20 次，万一 scrcpy 死顶也不会变成 200Hz 抖动。
        """
        if getattr(self, "_user_resized", False):
            return False
        # 换了一次 scrcpy 进程（重开投屏/换清晰度）→ 重摆计数从头来
        # （这样即使某个调用点忘了复位，也不会被上一轮的计数拖住）
        proc = getattr(self, "_scrcpy_proc", None)
        if getattr(self, "_scrcpy_reclaim_proc", None) is not proc:
            self._scrcpy_reclaim_proc = proc
            self._scrcpy_reclaim_n = 0
            self._scrcpy_reclaim_ts = 0.0
        try:
            if time.monotonic() - getattr(self, "_scrcpy_start_ts", 0.0) > \
                    self.SCRCPY_SELF_RESIZE_WINDOW_S:
                return False
        except Exception:
            return False
        if int(getattr(self, "_scrcpy_reclaim_n", 0)) >= 20:
            return False
        now = time.monotonic()
        if now - float(getattr(self, "_scrcpy_reclaim_ts", 0.0)) < 0.3:
            return False
        aspect = self._scrcpy_ratio()
        try:
            if not aspect or not rc_sw or int(rc_sw[3]) < 40:
                return False
            cur = float(rc_sw[2]) / float(rc_sw[3])
        except Exception:
            return False
        if abs(cur - aspect) / aspect > 0.03:
            return False                    # 比例变了 → 更像用户拖的/手机转屏，交给老逻辑
        self._scrcpy_reclaim_n = int(getattr(self, "_scrcpy_reclaim_n", 0)) + 1
        self._scrcpy_reclaim_ts = now
        try:
            _log("[投屏B] scrcpy 自己把窗口改成 %dx%d（比例 %.3f）→ 按画布重摆（第 %d 次）"
                 % (int(rc_sw[2]), int(rc_sw[3]), cur, self._scrcpy_reclaim_n))
        except Exception:
            pass
        return True

    # ══════════════════ scrcpy 子窗口（2026-10-28） ══════════════════
    #
    #  用户 2026-10-28 的两条要求：
    #    ①「scrcpy 模式投屏下的窗口要随着窗口的移动而移动」
    #    ②「投屏下的画面要随着窗口大小的变化而改变」
    #  老做法是让 scrcpy 保持**独立顶层窗口**，再用 20ms 定时器 + 一堆启发式
    #  （谁动了？_decide_sync_src / _scrcpy_selfresized / _user_resized / owner 补挂 /
    #   画布重排 / 屏幕夹取）去追几何 —— 追不准、还互相打架。
    #  现在改成：SetParent 成 [scrcpy_host] 的**子窗口**，于是
    #    · 移动：子窗口坐标相对父窗口 → 父窗口动，画面天然跟着动（0 延迟、0 逻辑）；
    #    · 缩放：容器 resize 时 SetWindowPos 一次 → scrcpy 按新窗口尺寸缩放视频；
    #  定时器只剩一件事：发现"scrcpy 自己把窗口改回它的自然尺寸"并重新拉回铺满。

    _WS_CHILD = 0x40000000
    _WS_POPUP = 0x80000000
    _WS_CAPTION = 0x00C00000
    _GWL_STYLE = -16
    _SWP_NOZORDER = 0x0004
    _SWP_NOACTIVATE = 0x0010
    _SWP_FRAMECHANGED = 0x0020
    _SWP_SHOWWINDOW = 0x0040
    _SW_HIDE = 0
    _SW_SHOWNA = 8

    @classmethod
    def _win32(cls):
        """user32 + 子窗口收养要用的函数签名（签名不对 php 会把 HWND 截断成 int32）。"""
        u = cls._user32()
        if getattr(cls, "_w32_sig_ok", False):
            return u
        try:
            import ctypes
            from ctypes import wintypes
            u.SetParent.argtypes = [wintypes.HWND, wintypes.HWND]
            u.SetParent.restype = wintypes.HWND
            u.ShowWindow.argtypes = [wintypes.HWND, ctypes.c_int]
            u.ShowWindow.restype = wintypes.BOOL
            u.GetWindowLongPtrW.restype = ctypes.c_void_p
            u.GetWindowLongPtrW.argtypes = [wintypes.HWND, ctypes.c_int]
            u.SetWindowLongPtrW.restype = ctypes.c_void_p
            u.SetWindowLongPtrW.argtypes = [wintypes.HWND, ctypes.c_int, ctypes.c_void_p]
            u.SetWindowPos.argtypes = [wintypes.HWND, wintypes.HWND,
                                       ctypes.c_int, ctypes.c_int,
                                       ctypes.c_int, ctypes.c_int, ctypes.c_uint]
            u.SetWindowPos.restype = wintypes.BOOL
            cls._w32_sig_ok = True
        except Exception:
            pass
        return u

    def _scrcpy_child_adopt(self, u, hwnd):
        """把 scrcpy 的顶层窗口收养成本窗口 [scrcpy_host] 的子窗口。

        三个必须做的动作（少一个就是"黑块"或"画面飞出去"）：
          ① 样式：`WS_POPUP` → `WS_CHILD`（不改成 WS_CHILD 时 Windows 不按子窗口绘制，
             历史"纯黑"就是这么来的）；
          ② `SetParent` 到宿主容器；
          ③ `SWP_FRAMECHANGED` 让样式变更生效，再按容器尺寸摆一次。
        """
        host = getattr(self, "scrcpy_host", None)
        if host is None:
            return False
        try:
            import ctypes
            # 画面区先切成 scrcpy_host（`view` 藏起来），并让布局先算完尺寸
            self._show_chain_content("scrcpy")
            try:
                self._ensure_chrome_visible()
            except Exception:
                pass
            lay = self.layout()
            if lay is not None:
                lay.activate()
            host_hwnd = int(host.winId())
            # 收养前先记下 scrcpy **自己**给的窗口形状 → 视频是竖屏还是横屏（转屏判据）
            nat = self._win_rect(int(hwnd))
            self._child_landscape = bool(nat and nat[2] > nat[3])
            u.ShowWindow(int(hwnd), self._SW_HIDE)      # 先藏：避免收养瞬间闪一下
            style = int(u.GetWindowLongPtrW(int(hwnd), self._GWL_STYLE) or 0)
            new_style = (style & ~self._WS_POPUP & ~self._WS_CAPTION) | self._WS_CHILD
            u.SetWindowLongPtrW(int(hwnd), self._GWL_STYLE, ctypes.c_void_p(new_style))
            u.SetParent(int(hwnd), host_hwnd)
            self._child_hwnd = int(hwnd)
            self._child_ready = True
            self._child_rect = None
            self._child_verify_ts = 0.0
            self._child_relaced = 0
            self._follow_ready = True
            self._scrcpy_following = True
            self._scrcpy_docked = False
            self._child_place_now = True
            self._scrcpy_child_place(force=True)
            u.ShowWindow(int(hwnd), self._SW_SHOWNA)
            try:
                self._scrcpy_ui_lock(True)
            except Exception:
                pass
            _log("[投屏B] scrcpy 窗口已收养为子窗口（host=%s 容器=%dx%d）"
                 % (host_hwnd, host.width(), host.height()))
            return True
        except Exception as e:
            _log("[投屏B] 收养 scrcpy 窗口失败: %r" % (e,))
            return False

    def _scrcpy_child_aspect(self):
        """视频宽高比（宽/高）。拿不到手机分辨率时返回 None。"""
        try:
            wh = self._video_wh()
            if wh:
                s, l = float(wh[0]), float(wh[1])
                return (l / s) if getattr(self, "_child_landscape", False) else (s / l)
        except Exception:
            pass
        return None

    def _scrcpy_child_fit(self, cw, ch):
        """容器内按**视频比例**取最大居中矩形 → (x, y, w, h)。

        ⚠️ 子窗口的宽高比必须 == 视频宽高比，不能"铺满容器"：
          scrcpy 3.3.3 在窗口被**外部**改尺寸后，会拿旧的内容矩形去画新窗口
          （实测：300x600 时画面 267x587 正确，改成 480x600 后变成 400x587 —— 拉伸）。
          只要窗口本身始终保持视频比例，拉伸就是**等比缩放**（看不出变形），
          黑边由容器自己的黑底提供。
        """
        aspect = self._scrcpy_child_aspect()
        if not aspect or aspect <= 0.05 or aspect > 20:
            return (0, 0, cw, ch)
        if cw / float(ch) > aspect:
            h = ch
            w = int(round(ch * aspect))
        else:
            w = cw
            h = int(round(cw / aspect))
        w = max(16, w)
        h = max(16, h)
        return ((cw - w) // 2, (ch - h) // 2, w, h)

    def _child_restart_needed(self, fit):
        """容器"装画面的位置"和 scrcpy 窗口创建时的尺寸差太多 → 需要重建 scrcpy。

        为什么要重建：外部 SetWindowPos 改 scrcpy 窗口会让它画出**拉伸**的画面
        （scrcpy 3.3.3 的已知行为，顶层/子窗口都一样），只有重新起一个进程、
        让它以新尺寸建窗，画面才严格按比例。重建代价 ≈2s，所以只在
        "放大 >12% / 缩小 >30%" 时做，并且等窗口尺寸**稳定**后再做。
        """
        bw, bh = getattr(self, "_child_built", (0, 0)) or (0, 0)
        if bw <= 0 or fit[2] <= 0:
            return False
        return (fit[2] > bw * 1.12) or (fit[2] < bw * 0.70)

    def _maybe_restart_scrcpy_for_size(self, now):
        """窗口尺寸稳定变化后，按新尺寸重建 scrcpy（详见 `_child_restart_needed`）。"""
        host = getattr(self, "scrcpy_host", None)
        if host is None or not getattr(self, "_child_ready", False):
            return
        if getattr(self, "_scrcpy_stopping", False):
            return
        try:
            dpr = float(host.devicePixelRatioF() or 1.0)
            cw = int(round(host.width() * dpr))
            ch = int(round(host.height() * dpr))
        except Exception:
            return
        if cw < 32 or ch < 32:
            return
        fit = self._scrcpy_child_fit(cw, ch)
        if not self._child_restart_needed(fit):
            self._child_size_settle_ts = 0.0
            return
        if not getattr(self, "_child_size_settle_ts", 0.0):
            self._child_size_settle_ts = now
            return
        if now - self._child_size_settle_ts < 0.9:      # 还在拖 → 等它稳定
            return
        if now - float(getattr(self, "_child_restart_ts", 0.0)) < 4.0:
            return
        self._child_restart_ts = now
        self._child_size_settle_ts = 0.0
        self._child_built = (int(fit[2]), int(fit[3]))
        # 下一轮 scrcpy 直接以"新的画面区尺寸"建窗 → 画面严格按比例、不拉伸
        self._scrcpy_win_override = (int(fit[2]), int(fit[3]))
        _log("[投屏B] 窗口尺寸变化（容器 %dx%d → 画面 %dx%d）→ 按新尺寸重建 scrcpy（避免拉伸）"
             % (cw, ch, fit[2], fit[3]))
        try:
            self._restart_scrcpy_for_size()
        except Exception as e:
            _log("[投屏B] 重建 scrcpy 失败: %r" % (e,))

    def _scrcpy_child_place(self, force=False):
        """把子窗口摆成**容器内按视频比例居中**（容器 resize / scrcpy 自己改尺寸后都要来一次）。"""
        hwnd = getattr(self, "_child_hwnd", None)
        host = getattr(self, "scrcpy_host", None)
        if not hwnd or host is None or not getattr(self, "_child_ready", False):
            return False
        try:
            if not host.isVisible():
                return False
            dpr = float(host.devicePixelRatioF() or 1.0)
        except Exception:
            dpr = 1.0
        # Win32 用的是**物理像素**，Qt 的 width() 是逻辑像素 → 有缩放时必须换算
        cw = max(16, int(round(host.width() * dpr)))
        ch = max(16, int(round(host.height() * dpr)))
        if cw < 32 or ch < 32:
            return False
        fit = self._scrcpy_child_fit(cw, ch)
        # 不主动放大子窗口：放大一律走"按新尺寸重建 scrcpy"（外部改尺寸会拉伸画面）。
        # 但容器装不下时必须**缩小**，否则会被父窗口裁掉。
        want = fit
        bw, bh = getattr(self, "_child_built", (0, 0)) or (0, 0)
        if bw > 0 and bw <= fit[2]:
            aspect = self._scrcpy_child_aspect()
            w = int(bw)
            h = int(round(w / aspect)) if aspect else int(bh or fit[3])
            w = min(w, fit[2])
            h = min(h, fit[3])
            want = ((cw - w) // 2, (ch - h) // 2, max(16, w), max(16, h))
        now = time.monotonic()
        need = bool(force) or want != getattr(self, "_child_rect", None)
        if not need and now - float(getattr(self, "_child_verify_ts", 0.0)) >= 0.5:
            # 容器没变，但 scrcpy 可能又把窗口改成它自己的"自然尺寸"→ 每 0.5s 核一次
            self._child_verify_ts = now
            rc = self._win_rect(hwnd)
            if rc and (abs(int(rc[2]) - want[2]) > 2 or abs(int(rc[3]) - want[3]) > 2):
                # 形状差得离谱（>35%）→ 多半是手机转屏了：翻一次方向假设再重算
                try:
                    if rc[3] > 20 and want[3] > 20:
                        cur = rc[2] / float(rc[3])
                        tgt = want[2] / float(want[3])
                        if (abs(cur - tgt) / max(tgt, 0.01) > 0.35
                                and now - float(getattr(self, "_child_flip_ts", 0.0)) > 2.0):
                            self._child_flip_ts = now
                            self._child_landscape = not bool(
                                getattr(self, "_child_landscape", False))
                            want = self._scrcpy_child_fit(cw, ch)
                            _log("[投屏B] 画面形状突变（%dx%d）→ 判定手机转屏，重算画面矩形 %s"
                                 % (rc[2], rc[3], want))
                except Exception:
                    pass
                self._child_relaced = int(getattr(self, "_child_relaced", 0)) + 1
                need = True
                if self._child_relaced <= 3 or self._child_relaced % 30 == 0:
                    try:
                        _log("[投屏B] scrcpy 自己把窗口改成 %s → 拉回画面矩形 %s（第 %d 次）"
                             % (rc, want, self._child_relaced))
                    except Exception:
                        pass
        if not need:
            return False
        try:
            u = self._win32()
            u.SetWindowPos(int(hwnd), None, int(want[0]), int(want[1]),
                           int(want[2]), int(want[3]),
                           self._SWP_NOZORDER | self._SWP_NOACTIVATE |
                           self._SWP_SHOWWINDOW)
            self._child_rect = want
            return True
        except Exception:
            return False

    def _follow_scrcpy_child(self, u, hwnd, now):
        """子窗口模式的每拍维护：没收养就收养；容器变了就摆正；顺带刷顶部条。"""
        if (int(getattr(self, "_child_hwnd", 0) or 0) != int(hwnd)
                or not getattr(self, "_child_ready", False)):
            if not self._scrcpy_child_adopt(u, hwnd):
                self._pace_follow(now)
                return
            try:
                self._update_scrcpy_topbar(force=True)
            except Exception:
                pass
        self._scrcpy_child_place()
        try:
            self._maybe_restart_scrcpy_for_size(now)
        except Exception:
            pass
        try:
            self._update_scrcpy_topbar()
        except Exception:
            pass
        self._pace_follow(now)

    def eventFilter(self, obj, ev):
        """容器尺寸一变就立刻摆正子窗口（不等 50ms 的跟随定时器，缩放才跟手）。"""
        try:
            if obj is getattr(self, "scrcpy_host", None) and ev.type() == ev.Resize:
                if getattr(self, "_child_ready", False):
                    self._scrcpy_child_place(force=True)
        except Exception:
            pass
        return False

    def _maybe_report_live_target(self):
        """把画面区（view）尺寸报给 5423 服务：解码端会按这个尺寸输出（2026-10-28）。

        为什么值得做：服务端「H.264 解码 → MJPEG 编码」是**一次 ffmpeg** 完成的，
        代价与像素量成正比。窗口平时只有 ~420×517，让它按 888×1920 全分辨率重编码，
        等于把 4~20 倍的算力白烧掉，而画面最后还是要缩到窗口这么大。
        实测（最大熵噪声帧，i5-4210U）：hd 888×1920 全分辨率重编码 54.8fps、
        `/stream` 端到端 25.9fps；改成按画布尺寸输出后 → 端到端 50.0fps。

        · 1 秒最多报一次；尺寸变化 <24px 不报（避免窗口拖动时反复重启解码器）；
        · 只有画面区真的在显示（自研链路/画面态）时才报。
        """
        now = time.monotonic()
        if now - float(getattr(self, "_lt_ts", 0.0)) < 1.0:
            return
        self._lt_ts = now
        try:
            if not self.view.isVisible():
                return
            w = int(self.view.width())
            h = int(self.view.height())
            if w < 80 or h < 80:
                return
            last = getattr(self, "_lt_sent", None)
            if last and abs(w - last[0]) < 24 and abs(h - last[1]) < 24:
                return
            self._lt_sent = (w, h)
            requests.post(BASE + "/live_target", params={"w": w, "h": h},
                          timeout=2, headers=AUTH_HDR)
            try:
                _log("[画面] 已上报画布尺寸 %dx%d（服务端按它缩解码输出）" % (w, h))
            except Exception:
                pass
        except Exception:
            pass

    def _follow_scrcpy(self):
        """**双向跟随**：本窗口 ⇄ scrcpy 窗口（用户 2026-10-24 再定案）。

        用户原话："scrcpy窗口无法随着pyqt5窗口的移动而移动"。所以两个方向都要跟：
          · 用户拖动 / 缩放**本窗口** → scrcpy 窗口挪到本窗口画布区上；
          · 用户拖动 / 缩放 **scrcpy 窗口** → 本窗口按它的位置和尺寸重算自己。

        怎么判断"哪一边是用户改的"：每 tick 用 Win32 GetWindowRect 读两边**外层矩形**，
        和"上一次记下的值"比较 —— 变了的那边就是被动的（用户拖的，或上次同步的结果）。
        用 `_last_sync_src` 记住上一次是谁驱动，两边同时变时按它判（防回环）。

        防回环的关键**不是**只靠那个标记：每次用 SetWindowPos / setGeometry 改完窗口后，
        立刻把两边的**实际矩形**重新记成基准（见函数末尾）。这样下一拍不会把
        "我自己刚做的改动"误判成"用户又拖了另一边"，否则两边会来回互相顶、窗口狂抖。

        Z 序交给 owner 关系（见 _follow_attach）；矩形没变就什么都不做，
        不再无脑 SetWindowPos（那会让 SDL 窗口反复处理 WM_WINDOWPOSCHANGED → 卡）。

        ── #16（2026-10-25）性能约束 ──
         · 周期由 `_pace_follow()` 决定：稳定态 20ms、刚变化后 0.5s 内 8ms、藏起来 100ms
           （原来是写死 5ms = 200 次/秒唤醒，把 UI 线程和音频/scrcpy 抢同一批核）；
         · HWND 走 `_lookup_scrcpy_hwnd()` 缓存：FindWindowW 会枚举全部顶层窗口，
           原来每 5ms 调一次，现在每 1s 一次；
         · user32 走 `_user32()` 缓存，热路径里不再 `import ctypes`；
         · 稳定态**不调 SetWindowPos**，只做矩形比较 + 1s 一次的 owner 补挂。
        ── #6（2026-10-25）居中 ──
         · 首次接管：先记下 scrcpy 的**自然矩形**（= 视频真实宽高比），再按比例居中摆放；
         · 手机转屏时 scrcpy 会自己 resize（比例变了）→ `_note_rotation()` 认出它，
           这一拍强制由本窗口重新居中摆放，**不让本窗口去迎合 scrcpy 的左上角**。
        """
        proc = getattr(self, "_scrcpy_proc", None)
        if proc is None:
            return
        if proc.poll() is not None:
            # Round2 #2（audio-chain 交叉报的链条，纵深兜底）：进程退出也可能是**我们主动
            # 收的**（仅音频模式 / 清晰度热重启 / 切链路），那种情况绝不能当成"scrcpy 崩了"
            # —— 否则会走 `_stop_scrcpy()`（默认 quiet=False → 发 mirror_stop → 手机停投屏
            # → 服务端 kill_live_window → **本窗口闪一下就退出**），或 `_fallback_selfbuilt()`
            # （反手下发 mirror_video on=1 → 仅音频下手机又开始推画面 = Round2 #1）。
            # 状态位由 audio-chain 的 `_stop_scrcpy_async()` 在 terminate **之前**置位，
            # 重新拉起 scrcpy 时会清 0（所以"用户真关 scrcpy"仍会正常 mirror_stop）。
            # 判据①（确定性，audio-chain 2026-10-26 新增）：**要收的就是这条进程**
            #   → 无论过了多久都算"我们主动收的"，新起的进程永远不会命中。
            if getattr(self, "_scrcpy_intentional_stop_proc", None) is proc:
                self._pace_follow(time.monotonic())
                return
            # 判据②（时间窗，成本 0 的兜底）：`_scrcpy_intentional_stop_proc` 是这轮才加的，
            #   老代码路径 / 属性缺失时仍按 5s 时间窗判断。
            if time.monotonic() - getattr(self, "_scrcpy_intentional_stop_ts", 0.0) < 5.0:
                self._pace_follow(time.monotonic())
                return
            _ran = 0.0
            try:
                _ran = time.monotonic() - getattr(self, "_scrcpy_start_ts", 0.0)
            except Exception:
                pass
            if _ran < 3.0:
                if not getattr(self, "_scrcpy_fail_notified", False):
                    self._scrcpy_fail_notified = True
                    try:
                        self.toast_msg.emit(
                            "scrcpy 启动失败（退出码 %s），正在回退" % proc.poll(), 5.0)
                    except Exception:
                        pass
                    self._fallback_selfbuilt("scrcpy 启动失败")
                return
            self._stop_scrcpy()
            return
        now = time.monotonic()
        # #13：清晰度设置变了 → 热重启（内部 1s 节流，只 stat 文件）
        try:
            self._maybe_reload_scrcpy_clarity()
        except Exception:
            pass
        try:
            u = self._user32()
            hwnd = self._lookup_scrcpy_hwnd(u, now)
            if not hwnd:
                self._pace_follow(now)
                return
            if self.SCRCPY_CHILD_MODE:
                # ★ 2026-10-28：子窗口模式 —— 只有一个动作"摆正"，
                #   移动/缩放由 Windows 的子窗口语义天然完成，不再需要下面的双向同步。
                self._follow_scrcpy_child(u, hwnd, now)
                return
            # #6 Round2：上一拍发现"画布比例 ≠ 视频比例（会留边）"→ 把**窗口本身**
            # 按视频比例重排一次。1s 节流，避免和用户拖动窗口打架。
            if getattr(self, "_want_canvas_refit", False) and \
                    (now - getattr(self, "_canvas_refit_ts", 0.0) > 1.0):
                if self._ensure_canvas_matches_video():
                    try:
                        _log("[投屏B] 画布比例与视频比例不符 → 已按视频 %s 重排窗口"
                             % (self._video_wh(),))
                    except Exception:
                        pass
            if not getattr(self, "_follow_ready", False):
                self._follow_attach(hwnd)
                self._follow_ready = True
                # P1-6（审核确认）：首次接管**必须由本窗口定尺寸**。
                #   以前是基准清零 → 第一拍「壳跟 scrcpy」，直接采用 scrcpy 的自然尺寸
                #   （-m 1080 竖屏 ≈500x1080，比 1366x768 的可用高度还高）→ 用户看到
                #   "scrcpy 窗口明显过高"；而且之后两边矩形都不变 → **永不自纠**。
                try:
                    if self.layout() is not None:
                        self.layout().activate()
                except Exception:
                    pass
                # #6 Round2（Lead 补充）：刚接管的自然矩形**不可信** —— scrcpy 从建窗到
                # 首次渲染之间窗口还是默认/旧尺寸，把它当视频比例算出来的矩形必然偏窄/偏矮
                # （用户："右边少 ~20px，下边少 ≥200px"）。所以：
                #   · 只把它记成"待定"，标记 `_scrcpy_nat_trusted=False`；
                #   · 已拿到确定比例（手机分辨率+档位）→ 先把**窗口**按视频比例排一次，
                #     再摆 scrcpy（画布==视频形状 → 四边零空隙）；
                #   · 拿不到确定比例 → 不按比例摆，1:1 贴满画布（`_scrcpy_ratio()` 返回 None）。
                try:
                    nat = self._win_rect(hwnd)
                    if nat and nat[2] >= 40 and nat[3] >= 40:
                        self._scrcpy_nat_wh = (int(nat[2]), int(nat[3]))
                except Exception:
                    self._scrcpy_nat_wh = None
                self._scrcpy_nat_trusted = False
                self._nat_stable_since = 0.0
                if self._video_wh():
                    self._ensure_canvas_matches_video(force=True)
                    try:
                        if self.layout() is not None:
                            self.layout().activate()
                    except Exception:
                        pass
                try:
                    self._sync_scrcpy_to_shell(u, hwnd)
                except Exception:
                    pass
                try:
                    _ratio = self._scrcpy_ratio(hwnd)
                    _log("[投屏B] 首次接管：视频尺寸=%s 比例=%s scrcpy 实得=%s"
                         % (self._video_wh(),
                            ("%.4f" % _ratio) if _ratio else "未知(->1:1 贴画布)",
                            self._win_rect(hwnd)))
                except Exception:
                    pass
                self._sync_last_shell = self._win_rect(int(self.winId()))
                self._sync_last_scrcpy = self._scrcpy_rect(hwnd)
                self._last_sync_src = "shell"
                self._update_scrcpy_topbar(force=True)
                _log("[投屏B] scrcpy 窗口已接管：首次由本窗口定尺寸并按画面比例居中，之后双向跟随")
                self._pace_follow(now, changed=True)
                return
            # scrcpy 被最小化 → 本窗口跟着藏（恢复可见后自动补对齐）
            if bool(u.IsIconic(int(hwnd))):
                if self.isVisible():
                    self.setVisible(False)
                self._pace_follow(now, hidden=True)
                return
            rc_sw = self._scrcpy_rect(hwnd)
            if not rc_sw:
                self._pace_follow(now)
                return
            if rc_sw[2] < 40 or rc_sw[3] < 40:
                self._pace_follow(now)
                return
            if not self.isVisible():
                self.setVisible(True)
            self_hwnd = int(self.winId())
            # 本窗口被最小化时别参与：最小化后 GetWindowRect 是 (-32000,-32000) 的假值
            if bool(u.IsIconic(self_hwnd)):
                self._pace_follow(now)
                return
            rc_sh = self._win_rect(self_hwnd)
            if not rc_sh:
                self._pace_follow(now)
                return

            # #6：手机转屏 → 更新自然比例并**强制由本窗口重新居中摆放**
            if self._note_rotation(hwnd, rc_sw):
                # Round2：转屏后画布方向必须跟着换，否则就是"右边/下边缺一截"的典型场景
                self._ensure_canvas_matches_video(force=True)
                try:
                    if self.layout() is not None:
                        self.layout().activate()
                except Exception:
                    pass
                self._sync_scrcpy_to_shell(u, hwnd)
                self._sync_last_shell = self._win_rect(self_hwnd)
                self._sync_last_scrcpy = self._scrcpy_rect(hwnd)
                self._last_sync_src = "shell"
                self._rearm_owner(hwnd)
                self._update_scrcpy_topbar()
                self._pace_follow(now, changed=True)
                return

            drv = self._decide_sync_src(rc_sh, rc_sw)
            self._update_scrcpy_topbar()
            if drv is None:
                # 两边都没动 → 只补 owner，收工（#16：这一拍不碰 scrcpy 窗口）
                # #6 Round2：没有确定比例（拿不到手机分辨率）时，等 scrcpy 窗口**稳定**
                # ≥1.2s 再把它记成可信自然比例 —— 稳定端口径就是视频真实尺寸，比"刚接管
                # 那一瞬"可靠得多（Lead 补充：不要在拿到可信比例前按比例摆）。
                if not self._video_wh() and not getattr(self, "_scrcpy_nat_trusted", False):
                    _since = getattr(self, "_nat_stable_since", 0.0)
                    if not _since:
                        self._nat_stable_since = now
                    elif now - _since >= self.NAT_TRUST_SECS:
                        self._scrcpy_nat_wh = (int(rc_sw[2]), int(rc_sw[3]))
                        self._scrcpy_nat_trusted = True
                        try:
                            _log("[投屏B] scrcpy 窗口稳定 %.1fs → 可信自然比例 %s"
                                 % (now - _since, self._scrcpy_nat_wh))
                        except Exception:
                            pass
                        self._want_canvas_refit = True
                self._rearm_owner(hwnd)
                self._pace_follow(now)
                return

            if drv == "shell":
                self._sync_scrcpy_to_shell(u, hwnd)
            elif self._scrcpy_selfresized(rc_sw):
                # ★ 2026-10-26 用户 #6：scrcpy 自己改尺寸（不是用户拖的）→ **壳是尺寸的主人**，
                #   按画布重新摆 scrcpy，绝不让本窗口跟着它长大（否则两种带画面模式不一致）。
                self._sync_scrcpy_to_shell(u, hwnd)
                drv = "shell"
            else:
                self._sync_shell_to_scrcpy(rc_sw)
            self._last_sync_src = drv
            # ⚠️ 防回环的收尾：把刚刚程序改出来的**实际矩形**记成新基准。
            self._sync_last_shell = self._win_rect(self_hwnd)
            self._sync_last_scrcpy = self._scrcpy_rect(hwnd)
            self._rearm_owner(hwnd)
            self._pace_follow(now, changed=True)
        except Exception as e:
            if not getattr(self, "_follow_err_logged", False):
                self._follow_err_logged = True
                _log("[投屏B] 跟随失败: %r" % (e,))

    def _stop_scrcpy(self, quiet=False, on_exit=None, expect_proc=None):
        """关掉投屏B：结束 scrcpy 进程，并**通知手机停止投屏**（用户 2026-10-24 要求双向）。

        注意：scrcpy 正常退出（用户关窗）也走这里，所以"电脑端停 → 手机停"自动成立。

        quiet=True：**不通知手机**停投屏，只把 scrcpy 收掉。
                   用于「手机改走原始投屏链路，画面改由手机采集」——
                   那条链路下手机必须继续投屏，发 mirror_stop 会把它掐掉。
        on_exit：旧进程**真退出后**的回调（在后台收尾线程里执行）。
                   清晰度热重启用它（#13）：必须等旧 scrcpy 真的没了才起新的，
                   否则两个 scrcpy 会抢同一台手机。

        #16：收进程改成**非阻塞**（terminate → 后台线程最多等 2.5s → 没死再 kill）。
        以前这里是 `proc.wait(timeout=3)`：一旦被 UI 线程调到（`_apply_media_panel`
        里就会调它）就是最长 3 秒的硬卡。
        """
        # P1-2（media-panel 交叉审查）：调用方可能"预约收尾"（例如 audio-chain 的
        # `_stop_scrcpy_async` 是后台 terminate → 600ms 后才回 UI 线程调本函数）。
        # 这 600ms 内如果已经起了新的 scrcpy，再按"当前进程"收就会**误杀新进程**。
        # 传了 expect_proc 就严格比对：不是同一个进程 → 什么都不做。
        if expect_proc is not None:
            if getattr(self, "_scrcpy_proc", None) is not expect_proc:
                try:
                    _log("[投屏B] 收尾目标已不是当前进程，跳过（避免误杀新 scrcpy）")
                except Exception:
                    pass
                return
        if not quiet and (getattr(self, "_scrcpy_following", False)
                          or getattr(self, "_selfbuilt", False)):
            # 幂等（Lead 裁决 ③）：服务端 `/stop` 的 `_close_scrcpy_window()`（发 WM_CLOSE）
            # 与客户端这里的 `_stop_scrcpy()` 会同时走到这条收尾路径 → 1 秒内不重复发。
            _mst = time.monotonic()
            if _mst - getattr(self, "_mirror_stop_sent_ts", 0.0) >= 1.0:
                self._mirror_stop_sent_ts = _mst
                try:
                    self._main_cmd("mirror_stop")
                    _log("[投屏B] 已通知手机停止投屏")
                except Exception:
                    pass

        self._scrcpy_following = False
        try:
            if getattr(self, "_follow_timer", None):
                self._follow_timer.stop()
        except Exception:
            pass
        hwnd = getattr(self, "_scrcpy_hwnd", None)
        if hwnd:
            try:
                # ★ 2026-10-28 子窗口模式：**先藏再摘父子关系** —— 反过来的话，
                #   SetParent(None) 会把它瞬间变成一个**可见的顶层窗口**（闪一下）。
                self._user32().ShowWindow(int(hwnd), 0)
                self._user32().SetParent(int(hwnd), None)
            except Exception:
                pass
            self._scrcpy_hwnd = None
        # 子窗口收养状态一律清零（下一个 scrcpy 是新 HWND，必须重新收养）
        self._child_hwnd = None
        self._child_ready = False
        self._child_rect = None
        self._child_landscape = False
        try:
            if getattr(self, "_scrcpy_follow", None):
                self._scrcpy_follow.stop()
        except Exception:
            pass
        proc = getattr(self, "_scrcpy_proc", None)
        # P1-1（media-panel 交叉审查）：摘引用后旧进程还要活最多 ~3.5s
        # （terminate → 2.5s → kill → 1s）。这期间 `_start_scrcpy/_spawn_scrcpy`
        # 的守卫只看 `_scrcpy_proc is not None`，任何路径都能再起第二个 scrcpy
        # → 两个同名窗口并存，`FindWindowW(None, SCRCPY_TITLE)` 可能抓到快死的旧窗口。
        # 所以置一个"收尾中"闸门，spawn 侧排队重试；reaper 结束时清掉。
        # P2（ui-window 审查）：proc 为 None 时**不要动闸门** —— 上一次的 reaper 可能还在跑，
        # 这里无条件置 False 会把它提前打开，导致"两个 scrcpy 短暂并存"。
        if proc is not None:
            self._scrcpy_stopping = True
        self._scrcpy_proc = None
        if proc is not None:
            def _reap(p, cb):
                try:
                    p.terminate()
                except Exception:
                    pass
                deadline = time.monotonic() + 2.5
                while p.poll() is None and time.monotonic() < deadline:
                    time.sleep(0.05)
                if p.poll() is None:
                    try:
                        p.kill()
                    except Exception:
                        pass
                    deadline = time.monotonic() + 1.0
                    while p.poll() is None and time.monotonic() < deadline:
                        time.sleep(0.05)
                # P1-3（ui-window 审查）：**先解闸门再回调**。信号虽然会排队回 UI 线程，
                # 但若 UI 线程正好在 cb() 之前跑到 `_start_scrcpy`，就会白吃一次"收尾中"
                # 排队（清晰度重启的黑屏从 ~1s 变成 ~1.4s）。
                self._scrcpy_stopping = False
                if cb is not None:
                    try:
                        cb()
                    except Exception:
                        pass
                try:
                    self._scrcpy_restart.emit()     # 跨线程 emit → Qt 排队回 UI 线程
                except Exception:
                    pass
            try:
                threading.Thread(target=_reap, args=(proc, on_exit), daemon=True,
                                 name="scrcpy-reap").start()
            except Exception:
                # 连收尾线程都起不来 → 别把闸门焊死（宁可多起一个，也不能永远起不来）
                self._scrcpy_stopping = False
                try:
                    proc.terminate()
                except Exception:
                    pass
                # P1-1（ui-window 审查）：这条路径原来不调 on_exit → 清晰度热重启会永久卡在
                # `_clarity_restarting=True`（之后改清晰度完全没反应、也没有任何提示）。
                if on_exit is not None:
                    try:
                        on_exit()
                    except Exception:
                        pass
        try:
            self._undock_from_scrcpy()
            # 由统一入口决定显示画面还是媒体面板（仅音频时必须是面板）
            self._show_chain_content("view")
            # #17：退出 scrcpy → 恢复「两点滑动 / 右击滑动」
            self._scrcpy_ui_lock(False)
        except Exception:
            pass
        # #16：恢复主 tick（run() 里的 8ms —— 自研画面要重新渲染了）
        self._set_main_tick_ms(8)
        # #6：自然宽高比作废，下次起 scrcpy 重新采样
        self._scrcpy_nat_wh = None
        self._scrcpy_nat_trusted = False
        self._nat_stable_since = 0.0
        self._want_canvas_refit = False
        self._placed_ratio = None
        self._refit_done_ratio = None
        self._want_canvas_refit = False
        self._user_resized = False
        self._topbar_last = None
        # 双向跟随的基准清零：下次起 scrcpy 重新对齐（见 _follow_scrcpy）
        self._sync_last_shell = None
        self._sync_last_scrcpy = None
        self._last_sync_src = None

    def _c(self, key, default=None):
        try:
            return _c().get(key, default)
        except Exception:
            return default

    def moveEvent(self, ev):
        """#16（media-panel 建议）：拖动第一帧不必等 20ms —— 任何移动立刻进 8ms burst。

        没有这个钩子时，稳定态 20ms 周期意味着"用户开始拖动的第一拍"最晚要等 20ms 才被发现；
        加这两行后拖动瞬间就进 8ms 跟随，体感与原来 5ms 版本基本一致。
        """
        try:
            self._burst_until = time.monotonic() + self.FOLLOW_BURST_SECS
        except Exception:
            pass
        super().moveEvent(ev)

    def resizeEvent(self, ev):
        """#16：同 moveEvent —— 缩放时立刻进 burst 跟随（LiveWindow 原来没有 resizeEvent）。

        顺手作废 chrome 高度缓存：窗口一缩放，两栏的实测高度/是否换行都可能变。

        #6 Round2（Lead 裁决 ②）：顺便区分"程序改的尺寸"和"用户拖的尺寸"：
          · 程序改的（`_fit_window_to` / `_sync_shell_to_scrcpy`）都会先写 `_geo_prog_ts`；
          · 距 `_geo_prog_ts` 超过 0.4s 的 resize 就是用户自己拖的 → 置 `_user_resized`，
            之后不再强行按视频比例重排（只在转屏 / 换清晰度档时允许一次）。
        """
        try:
            self._burst_until = time.monotonic() + self.FOLLOW_BURST_SECS
            if getattr(self, "_scrcpy_following", False):
                if time.monotonic() - getattr(self, "_geo_prog_ts", 0.0) > 0.4:
                    self._user_resized = True
        except Exception:
            pass
        try:
            self._invalidate_chrome()
        except Exception:
            pass
        super().resizeEvent(ev)

    def showEvent(self, ev):
        super().showEvent(ev)
        # 系统标题栏不吃 QSS，必须单独走 DWM（深色主题下否则是白底黑字）。
        # 每次显示都重设一遍：主题可能在窗口隐藏期间被改过。
        try:
            apply_dark_title_bar(self)
        except Exception:
            pass
        # 第一次显示后布局才有真实高度 → 把 chrome 常量同步成**本平台实测值**
        try:
            self._sync_chrome_constants()
        except Exception:
            pass
        # #7：全局热键（焦点无关的输入入口）—— 装原生事件过滤器 + 注册/重注册。
        #   每次显示都走一遍：`toggle_topmost()` 等会 setWindowFlag → 原生句柄重建，
        #   旧的热键注册会跟着旧 hwnd 一起失效，这里按当前 winId() 补回来。
        try:
            self._install_hotkey_filter()
            self._rearm_hotkeys()
        except Exception:
            pass

    def keyPressEvent(self, ev):
        k = ev.key()
        if self._kb_enabled:
            # 转发优先：把按键吃掉，别再走下面的快捷键 / 校准方向键
            key = None
            txt = ev.text()
            if txt and txt.isprintable():
                key = txt
            else:
                key = self._KB_KEYMAP.get(k) or self._KB_FKEYS.get(k)
            if key:
                self._main_cmd("key", {"key": key, "mods": []})
                ev.accept()
                return
        else:
            if k == Qt.Key_Escape:
                self.close()
                return
            if k == Qt.Key_F and not (ev.modifiers() & ~Qt.KeypadModifier):
                self.toggle_fullscreen()
                return
            if k == Qt.Key_T and not (ev.modifiers() & ~Qt.KeypadModifier):
                self.toggle_topmost()
                return
            # 注入偏移校准：方向键微调、Home 归零
            if k == Qt.Key_Left:
                self._nudge(-15, 0); return
            if k == Qt.Key_Right:
                self._nudge(15, 0); return
            if k == Qt.Key_Up:
                self._nudge(0, -15); return
            if k == Qt.Key_Down:
                self._nudge(0, 15); return
            if k == Qt.Key_Home:
                self._nudge(0, 0, reset=True); return
        super().keyPressEvent(ev)

    # ── 实体键盘转发 ──
    def _set_kb_enabled(self, on):
        try:
            # QWidget 默认 NoFocus，要点「⌨ 键盘」后能收到 keyPressEvent 必须显式设。
            self.setFocusPolicy(Qt.StrongFocus)
        except Exception:
            pass
        """开关键盘转发。开启时 f/t/Escape 单键快捷键让位给打字（按钮仍可切换）。

        ⚠️ Qt 版没有 unbind：快捷键的让位直接写在 keyPressEvent 里 ——
        _kb_enabled 为真就先进转发分支并 return，f/t/Escape/方向键根本走不到。
        """
        if on == self._kb_enabled:
            return
        self._kb_enabled = bool(on)

    #: 上下两栏的**标称**高度（2026-10-25 实测 26 / 61；合计 = CHROME_H）
    CHROME_TOP_H = 26
    CHROME_BOTTOM_H = 61
    #: chrome 总高常量 —— scrcpy 摆位注释、测试脚本还在用，**保持 87 不变**。
    #: ⚠️ 内部计算请用 _chrome_height()：它按**当前实际可见**的栏算，
    #:    #18 关掉顶栏时返回 61 而不是 87（否则会多留 26px 黑边）。
    CHROME_H = 87
    #: 客户区 → 窗口外层的兜底边框高（真机 100% DPI 实测 32~39；离屏平台 frame==geometry）
    _FRAME_H_FALLBACK = 39

    #: #11：底部声音状态的三句文案（前两句是用户指定的原话，一字不改）
    SOUND_PLAYING = "🔊 正在播放手机声音"
    SOUND_NO_VIDEO = "🔇 仅画面下无法播放手机声音"
    SOUND_IDLE = "🔇 手机声音未开启"

    #: #18：用户设置键名（写在 ~/PhoneHub/data/settings.json）
    CFG_TOP_BAR = "mirror_top_bar"

    def _frame_extra(self):
        """客户区 → 窗口外层多出来的 (宽, 高)：标题栏 + 边框。

        ⚠️ #0 的根因就在这：`setGeometry()` 设的是**客户区**，而
        `availableGeometry()` 给的是**外层**可用区，真机上两者差 32~39px。
        用户机器 1366x768、工作区只有 1366x728 —— 老代码按客户区 727 摆窗口，
        外层就是 760+，底栏 61px 被屏幕切掉一大半（用户："窗口太长屏幕显示不下"）。
        没 show 过 / 离屏平台上拿到的是 0~4，这时用真机兜底值（宁可多留几 px 也不越界）。
        """
        try:
            fr, ge = self.frameGeometry(), self.geometry()
            fh = int(fr.height() - ge.height())
            fw = max(int(fr.width() - ge.width()), 0)
        except Exception:
            fh, fw = 0, 0
        if fh < 8:
            fh = self._FRAME_H_FALLBACK
        return fw, fh

    def _sync_chrome_constants(self):
        """把本实例的 `CHROME_TOP_H / CHROME_BOTTOM_H / CHROME_H` 同步成**本平台实测值**。

        为什么需要（qa-harness A1/A3 + video-chain 都报到这条）：
        `CHROME_H` 原来写死 87（= 26 + 61），那两个数是**离屏**量的；真机 windows
        平台字体下底栏是 **63** → 实际 89。窗口几何早就用动态 `_chrome_height()`
        所以画面对、不越界，但"常量 vs 实际"差 2px 会让所有断言/别的模块困惑。
        legacy 副本更不一样（qfluentwidgets 全局 QSS → 底栏 55），所以**不能**把类
        常量改成某个固定数，只能在实例上按实测同步（类常量保持设计标称 26/61/87）。

        ⚠️ 只写实例属性，不影响 `type(self).CHROME_H`，也不影响新开的窗口。
        """
        try:
            top = getattr(self, "top_bar_row", None)
            bottom = getattr(self, "bottom_bar", None)
            if top is None or bottom is None:
                return
            th = int(top.height())
            bh = int(bottom.height())
            if th < 8 or bh < 8:          # 布局还没跑过 → 别用假值覆盖
                return
            self.CHROME_TOP_H = th
            self.CHROME_BOTTOM_H = bh
            self.CHROME_H = th + bh
        except Exception:
            pass

    def _chrome_height(self):
        """上下两栏**当前实际**占用的客户区高度（顶栏可见则 +顶栏实测，底栏恒 +实测）。

        口径（Lead + qa-harness A3/B2）：`(top.isVisible() ? top.height() : 0) + bottom.height()`。
        `CHROME_TOP_H/CHROME_BOTTOM_H` 只是布局还没跑过（height() < 8）时的兜底。

        ## 为什么缓存要带"显隐 + 高度"做 key（而不是一个 bool 失效标志）
        qa-harness 的 B2 就是被"单值缓存"坑红的：关掉顶栏后 `_chrome_height()` 还返回
        89（含顶栏），画面区/窗口高度就会多算 26px → 下方空一条黑边。
        别人可能**直接** `top_bar_row.setVisible(False)`（不经过 `_apply_top_bar_setting`），
        这种路径没法逐个挂 `_invalidate_chrome()`。所以缓存 key 直接取两栏的
        (isVisible, height) —— 任何一个变了就自动重算，**不需要任何人记得失效**。
        现算本身只有两次 `isVisible()/height()`，成本可忽略。
        """
        try:
            top = getattr(self, "top_bar_row", None)
            bottom = getattr(self, "bottom_bar", None)
            key = (bool(top is not None and top.isVisible()), int(top.height() if top else 0),
                   bool(bottom is not None and bottom.isVisible()),
                   int(bottom.height() if bottom else 0))
        except Exception:
            key = None
        if key is not None and key == getattr(self, "_chrome_key", None):
            return int(getattr(self, "_chrome_cache", 0))
        h = 0
        for name, nominal in (("top_bar_row", self.CHROME_TOP_H),
                              ("bottom_bar", self.CHROME_BOTTOM_H)):
            w = getattr(self, name, None)
            try:
                if w is None or not w.isVisible():
                    continue
                _h = int(w.height())
                # 布局还没跑过时 height() 是默认值/0 → 用标称高度兜底
                h += _h if _h >= 8 else nominal
            except Exception:
                pass
        if key is not None:
            self._chrome_key = key
            self._chrome_cache = int(h)
        return h

    def _invalidate_chrome(self):
        """作废 `_chrome_height()` 的缓存。

        ⚠️ 现在缓存 key 自带"两栏显隐 + 高度"，理论上不调也行；保留这个入口是给
        "控件被替换/重排但 isVisible/height 恰好没变"的极端情况，以及老调用点兼容。
        """
        self._chrome_key = None
        self._chrome_cache = None

    def _chrome_visible(self):
        """chrome 是否占着空间（兼容老调用点；要具体高度请看 _chrome_height()）。"""
        return self._chrome_height() > 0

    # ── #18：顶部状态栏开关（桌面设置页写 ~/PhoneHub/data/settings.json）──

    def _top_bar_enabled(self):
        """#18：顶部状态栏是否显示（默认**开**）。启动读一次，之后 _poll_cfg 热更新。"""
        v = getattr(self, "_cfg_top_bar", None)
        if v is None:
            v = bool(_read_ui_settings().get(self.CFG_TOP_BAR, True))
            self._cfg_top_bar = v
        return bool(v)

    def _poll_cfg(self):
        """盯 ~/PhoneHub/data/settings.json 的 mtime（2s 一次，只在变了才真读）。

        live_window 是**独立进程**，主程序改设置它收不到信号 —— 和 _poll_theme 同一套路。
        顺手每 2s 做一次「chrome 自愈」：退出贴条形态后上下两栏可能还藏着
        （scrcpy-bridge 的 _undock_from_scrcpy 里 `_show_chain_content()` 排在
        `_scrcpy_docked = False` 之前，会被 _ensure_chrome_visible 的贴条守卫挡掉，
        而 scrcpy 链路下 tick 不会每拍再调它）——用户就会看到两栏都没了。
        用户铁律：**底部按钮栏永远在**，顶部状态条按 #18 设置。
        """
        try:
            if not getattr(self, "_scrcpy_docked", False) and self.isVisible():
                _want_top = self._top_bar_enabled()
                if (not self.bottom_bar.isVisible()
                        or self.top_bar_row.isVisible() != _want_top):
                    self._ensure_chrome_visible()
        except Exception:
            pass
        try:
            st = os.stat(UI_SETTINGS_FILE)
            sig = (st.st_mtime, st.st_size)
        except Exception:
            return
        if sig == getattr(self, "_cfg_sig", None):
            return
        self._cfg_sig = sig
        d = _read_ui_settings()
        if not d:
            return
        want = bool(d.get(self.CFG_TOP_BAR, True))
        if want != bool(getattr(self, "_cfg_top_bar", True)):
            self._cfg_top_bar = want
            self._apply_top_bar_setting()

    def _apply_top_bar_setting(self):
        """#18 落地：按设置显隐顶部状态条，并重算窗口高度（chrome 87 ↔ 61）。"""
        if getattr(self, "_scrcpy_docked", False):
            return                      # 贴条形态归 scrcpy-bridge，别抢
        top = getattr(self, "top_bar_row", None)
        if top is None:
            return
        want = self._top_bar_enabled()
        try:
            if top.isVisible() == want:
                return
            top.setVisible(want)
            if want:
                self._ensure_title_bar_buttons()
            lay = self.layout()
            if lay is not None:
                lay.activate()
            # 栏的显隐变了 → 实测高度/缓存都要重算（#18 让 chrome 在 89 ↔ 63 之间跳）
            self._invalidate_chrome()
            self._sync_chrome_constants()
            _log("[界面] 顶部状态栏%s（设置 %s）"
                 % ("显示" if want else "隐藏", self.CFG_TOP_BAR))
            if self.frame_size[0]:
                self._fit_window_to(self.frame_size[0], self.frame_size[1], force=True)
        except Exception:
            pass

    def _ensure_title_bar_buttons(self):
        """把 ⌨/📌 放回顶栏（贴条面板会把控件搬走，退出时不一定还回来）。"""
        lay = getattr(self, "_bar_lay", None)
        if lay is None:
            return
        for name in ("kbd_btn", "pin_btn"):
            b = getattr(self, name, None)
            if b is None:
                continue
            try:
                if lay.indexOf(b) >= 0:
                    continue
                b.setParent(self.top_bar_row)
                lay.addWidget(b, 0)
                b.setVisible(True)
            except Exception:
                pass

    def _ensure_chrome_visible(self):
        """确保**底部按钮栏**（永远）和**顶部状态条**（按 #18 设置）可见，并按新高度重算窗口。

        2026-10-25 用户第二次纠正（原话）：「我要的占满是占满除了顶部和底部栏的
        其余中间位置，而不是现在这样顶部底部栏都没了」——
        所以 chrome **永远保留**：scrcpy / 原始画面 / 仅音频的媒体面板
        都只占**中间画布区**，上下两栏一直在。
        原先那套"画面类形态一律把 chrome 收掉"的做法作废。
        #18 之后唯一的例外：用户自己在设置里关掉顶栏（默认**开**）。
        贴条形态（_scrcpy_docked）两栏归 scrcpy-bridge 管，这里不干预。
        """
        if getattr(self, "_scrcpy_docked", False):
            return
        want_top = self._top_bar_enabled()
        changed = False
        for n, want in (("top_bar_row", want_top), ("bottom_bar", True)):
            w = getattr(self, n, None)
            try:
                if w is not None and w.isVisible() != bool(want):
                    changed = True
                    w.setVisible(bool(want))
            except Exception:
                pass
        if want_top:
            self._ensure_title_bar_buttons()
        if not changed:
            return
        # P1-5（审核实测）：setVisible 之后**布局还没激活**，此刻读 _canvas_offsets()
        #   拿到的仍是"chrome 还没占位"的旧几何 —— scrcpy 第一次 sync 会少算 87px，
        #   而且之后矩形不再变就**永不自纠**（画面直接顶到窗口上下边）。
        try:
            lay = self.layout()
            if lay is not None:
                lay.activate()
        except Exception:
            pass
        # chrome 占位变化 = 画布可用高度变化 87px → 必须重新按画面比例定窗口，
        # 否则画面四周会多出黑边（"占不满 / 下方黑块"）。
        try:
            if self.frame_size[0]:
                self._fit_window_to(self.frame_size[0], self.frame_size[1], force=True)
        except Exception:
            pass


    #: 画面区（view）两种底色（问题#8）
    #: 「仅音频 → 音视频」切回来时，scrcpy 窗口只盖住它自己那一块；画布上没被盖住的
    #: 区域原来露的是**窗口调色板底色**（浅色主题 = 白），用户看到的就是"一块白"。
    #: 画面链路下把 view 强制刷黑，未覆盖区就永远黑（和 scrcpy 自己的信箱边同色）。
    _VIEW_BG_VIDEO = "background:#000;"
    _VIEW_BG_PANEL = "background:transparent;"

    def _set_view_video_bg(self, video):
        """切画面区底色：video=True 纯黑（画面链路）/ False 透明（仅音频面板）。"""
        want = self._VIEW_BG_VIDEO if video else self._VIEW_BG_PANEL
        if getattr(self, "_view_bg_now", None) == want:
            return
        self._view_bg_now = want
        try:
            self.view.setStyleSheet(want)
        except Exception:
            pass

    def _show_chain_content(self, chain):
        """按**当前模式**决定画面区显示什么内容（2026-10-25 修）。

        之前 `_enter_original_chain` / `_fallback_selfbuilt` 里都是无条件
        `self.view.setVisible(True)` —— 仅音频(mode=1)时它会把媒体面板盖掉，
        用户看到的就是 view 画的"等待手机画面…"，面板等于白做。

        chain: "view"(原始画面) / "scrcpy"(交给 scrcpy，本窗口内容隐藏)
        """
        audio_only = str(getattr(self, "_mirror_mode", "0")) == "1"
        p = getattr(self, "media_panel", None)
        try:
            if audio_only and p is not None:
                # 仅音频优先：面板占满，view/scrcpy 全藏
                self.view.setVisible(False)
                self.scrcpy_host.setVisible(False)
                p.setVisible(True)
                self._media_panel_on = True
                self._set_view_video_bg(False)      # 面板态不需要黑底（盖住了）
                self._ensure_chrome_visible()
                try:
                    self._refresh_media_now_playing()
                except Exception:
                    pass
                return
            if p is not None:
                p.setVisible(False)
                self._media_panel_on = False
            if chain == "scrcpy":
                # ★ 2026-10-28 子窗口模式：scrcpy 窗口被 SetParent 到 scrcpy_host 里，
                #   所以这里要**显示宿主容器、藏掉 view**（view 是自研链路的画面区）。
                if self.SCRCPY_CHILD_MODE:
                    self.scrcpy_host.setVisible(True)
                    self.view.setVisible(False)
                    self._ensure_chrome_visible()
                    return
                # P0-3（审核确认）：scrcpy 模式下本窗口内容**必须是 view** ——
                # scrcpy 是无边框独立窗口，由 _sync_*_to_* 摆在 view 的画布区上，
                # _canvas_offsets() 也以 view 为基准。显示 scrcpy_host 会露出
                # 一整块 #000（黑块）+ 坐标源陈旧 → 窗口过高/摆错。
                self.scrcpy_host.setVisible(False)
                self.view.setVisible(True)
                self._set_view_video_bg(True)       # #8：未覆盖区必须黑，不能露主题白
                self._ensure_chrome_visible()
            else:
                self.scrcpy_host.setVisible(False)
                self.view.setVisible(True)
                self._set_view_video_bg(True)       # #8：同上
                self._ensure_chrome_visible()
        except Exception:
            pass
    def _apply_media_panel(self, on):
        """仅音频时切到媒体控制面板，并**占满整个投屏窗口**（用户 2026-10-25 要求）。"""
        p = getattr(self, "media_panel", None)
        if p is None:
            _log("[媒体面板] 未创建，无法切换（on=%s）" % on)
            return
        # P2（scrcpy-bridge 审 media_panel）：早退**不能只看缓存**。
        # `_media_panel_on` 由 `_show_chain_content()` 与这里两处维护；一旦将来加"面板自愈"
        # （像 ui-window 给 chrome 加的那种）出现"缓存说显示、实际被藏"，只看缓存就会
        # 永远早退 → 之后进仅音频**面板再也出不来**（与历史那个 P1 同症状）。
        # 用 `isHidden()`（= 有没有被**显式** hide）而不是 `isVisible()`：后者在父窗口
        # 未显示/最小化时恒为 False，会把正常状态误判成"不一致"，白白每 8ms 重跑一遍。
        if (on == getattr(self, "_media_panel_on", None)
                and (p.isHidden() is not bool(on))):
            return
        _log("[媒体面板] 切换 on=%s（mode=%s）" % (on, getattr(self, "_mirror_mode", "?")))
        self._media_panel_on = on
        try:
            p.setVisible(bool(on))
            self.view.setVisible(not on)
            self.scrcpy_host.setVisible(not on)
            if on:
                # 仅音频：面板只占中间画布区，上下两栏照旧留着
                self._set_view_video_bg(False)
                self._ensure_chrome_visible()
                # 用户要求：切了仅音频就不该再有画面 → 把 scrcpy 停掉。
                # ⚠️ 必须**异步**停：`_stop_scrcpy()` 里要 terminate + 等子进程退出，
                #    历史上那个 `proc.wait(timeout=3)` 一旦发生在 UI 线程就是最长 3 秒硬卡
                #    （scrcpy-bridge 已改成非阻塞，但这里仍然不该赌人家实现细节）。
                #    `_stop_scrcpy_async` 只把"杀进程"放后台线程，Qt 收尾仍回 UI 线程。
                if getattr(self, "_scrcpy_proc", None) is not None:
                    self._stop_scrcpy_async("切到仅音频（#10：只停画面）")
            else:
                # 从仅音频切回来（#8）：面板 → 画面，四步都不能省：
                #   ① 显示画面区（含黑底）；② 强制布局激活（setVisible 之后几何还是旧的）；
                #   ③ 按已知画面尺寸**重算窗口**；
                #   ④ 把 scrcpy 的"已接管"标记清掉，让（重新起来的）scrcpy 重新走
                #      "首次由壳定尺寸"—— 否则它按自己的自然尺寸摆，
                #      用户看到的就是"小窗 + 露白"（#8 的根因）。
                self._show_chain_content(
                    "scrcpy" if getattr(self, "_scrcpy_proc", None) is not None else "view")
                self._force_canvas_relayout("离开仅音频 → 画面")
                self._reset_scrcpy_follow_state()
                # P2-2（scrcpy-bridge 审 media_panel）：**立刻把 scrcpy 拉回来**，
                # 否则最多要黑 5~6 秒：进仅音频时我们把 scrcpy 收了（proc 变 None），
                # 切回来时 `_show_chain_content` 只能显示 view —— 而 scrcpy 链路上手机
                # 不传画面，于是用户看到一片"等待手机画面"；重新拉起又要等
                # `_apply_status_ui()` ③ 的 5 秒防风暴冷却。
                # 直接调 `_start_scrcpy()` 是安全的：scrcpy-bridge 侧有 `_scrcpy_probing`
                # （探测中不重复起）与 `_scrcpy_stopping`（收尾期只挂一次 pending）两道闸门。
                if (getattr(self, "_capture_video", None) is not True
                        and getattr(self, "_scrcpy_proc", None) is None
                        and not getattr(self, "_selfbuilt", False)
                        and not getattr(self, "_scrcpy_user_closed", False)):
                    self._scrcpy_autostart_ts = time.monotonic()
                    # Round2 #2：离开"主动停"上下文 → 清掉标记，否则下一次**用户真的**
                    # 关掉 scrcpy 窗口时会被当成"我们自己停的"，`mirror_stop` 就不发了
                    # （用户 2026-10-24 明确要求"电脑端停 → 手机也停"）。
                    self._scrcpy_intentional_stop_ts = 0.0
                    self._scrcpy_stop_reason = None
                    # 按对象判定的那份标记也必须清（scrcpy-bridge 的兜底会读它）：
                    # 否则"新起的 scrcpy 之后真的崩了"会被误当成"我们自己收的"而吞掉。
                    self._scrcpy_intentional_stop_proc = None
                    # 收尾闸门也要放开：`_scrcpy_stopping` 期间 spawn 只会挂 pending，
                    # 这里已经确认 `_scrcpy_proc is None`（= 上一个真的没了），可以直接起。
                    try:
                        _log("[投屏B] 离开仅音频：立即拉起 scrcpy（避免 5s 冷却期黑屏）")
                        self._start_scrcpy()
                    except Exception:
                        pass
        except Exception:
            pass
        if on:
            # 面板要立刻有内容：先踢一次后台抓取，UI 侧用缓存值（不阻塞）
            self._kick_now_playing_fetch()
            self._refresh_media_now_playing()

    def _force_canvas_relayout(self, reason=""):
        """面板 ↔ 画面互换后**强制**重算画布几何（问题#8）。

        `setVisible()` 之后布局还没激活，此刻读 `view` 的几何拿到的仍是"上一形态"
        的值（P1-5 踩过同一个坑：scrcpy 首拍少算 87px 且之后永不自纠）。
        所以这里先 `layout().activate()`，再按已知画面尺寸 `_fit_window_to(force=True)`。
        """
        try:
            lay = self.layout()
            if lay is not None:
                lay.activate()
        except Exception:
            pass
        try:
            fw, fh = getattr(self, "frame_size", (0, 0))
            if fw and fh:
                self._fit_window_to(fw, fh, force=True)
                _log("[布局] 已按 %dx%d 重算窗口（%s）" % (fw, fh, reason))
        except Exception:
            pass
        # 尺寸可能变了 → scrcpy 需要重新对齐（scrcpy-bridge 的 _sync_scrcpy_to_shell
        # 会按视频宽高比居中摆；拿不到比例时退回贴满画布）。
        try:
            hwnd = getattr(self, "_scrcpy_hwnd", None)
            proc = getattr(self, "_scrcpy_proc", None)
            if hwnd and proc is not None:
                if self.SCRCPY_CHILD_MODE:
                    # 子窗口：只需按新容器尺寸铺满（位置是相对父窗口的，不用算屏幕坐标）
                    self._scrcpy_child_place(force=True)
                else:
                    u = getattr(self, "_user32", None)
                    u = u() if callable(u) else None
                    if u is not None:
                        self._sync_scrcpy_to_shell(u, hwnd)
                        self._sync_last_shell = self._win_rect(int(self.winId()))
                        self._sync_last_scrcpy = self._scrcpy_rect(hwnd)
        except Exception:
            pass

    def _stop_scrcpy_async(self, why=""):
        """**异步**收 scrcpy：杀进程在后台线程，Qt 收尾回 UI 线程（#16/#10）。

        `_stop_scrcpy()` 里既有 `proc.terminate()/wait()`（阻塞，不能放 UI 线程），
        又有 `setWindowFlags/show/_show_chain_content`（Qt，不能放后台线程）——
        所以只能拆两步：
          ① 后台线程 terminate → 最多等 0.5s → 不行就 kill（纯 process 操作，不碰 Qt）；
          ② `QTimer.singleShot` 回 UI 线程调 `_stop_scrcpy(quiet=True)` 收尾
             （此时子进程已经死了，里面的 wait 立刻返回）。
        收尾后把双向跟随的"已接管"标记清掉 —— 这是 #8「scrcpy 变小窗」的真因：
        `_stop_scrcpy` 自己不复位 `_follow_ready`，第二次起来的 scrcpy 会以为已经
        接管过，于是跳过"首次由本窗口定尺寸"，壳反而跟着 scrcpy 的自然尺寸缩小。

        ## ⚠️ 竞态防护（media-panel 审核 P0，2026-10-25）
        这 600ms 的 `_finish` 里**不能用"当前 `self._scrcpy_proc`"当收尾目标**：
        用户可能在 600ms 内又切回音视频 → `_start_scrcpy()` 起了**新**进程，
        而 `_stop_scrcpy()` 收的是"当前"进程 → 会把刚起的新 scrcpy 误杀，
        用户看到"scrcpy 闪一下就没 / 画面退回黑底"。
        所以：**把要收的进程对象钉住**（闭包里的 `proc`），收尾时校验
        `self._scrcpy_proc is proc` 才真收；不是就跳过（新 scrcpy 已经接管，
        `_reset_scrcpy_follow_state()` 也不该做 —— 那会让它重新走"首次接管定尺寸"，
        把已经摆好的窗口又挪一次）。
        """
        proc = getattr(self, "_scrcpy_proc", None)
        if proc is None:
            return
        if getattr(self, "_scrcpy_stop_pending", False):
            return
        self._scrcpy_stop_pending = True

        # ══ Round2 #2 修复（2026-10-26）：**主动停**必须先把"跟随"关掉 ══
        #
        # 【用户现象】scrcpy 下切到仅音频：电脑窗口**闪一下就退出**，手机端也**停止投屏**。
        # 【真因链，已逐步核实】
        #   ① 本函数在**后台线程** terminate scrcpy 进程（最多 0.5s 才真死）；
        #   ② 这 0.5~0.6s 里 `_follow_timer`（20ms 一拍）还在跑 → `_follow_scrcpy()`
        #      看到 `proc.poll() is not None`，就把"我们自己主动收掉的"误判成
        #      **"scrcpy 崩了/被用户关了"**：
        #        · 已跑 >3s → `self._stop_scrcpy()`（quiet 默认 **False**）→ 发
        #          `mirror_stop` 给手机 → **手机停止投屏**；
        #        · 已跑 <3s → `_fallback_selfbuilt()` → 反而下发 `mirror_video on=1`
        #          + `mirror_start` → **手机开始采集/上传画面**（这正是 Round2 #1
        #          "切仅音频手机还在传画面/网速大"的一条真因）。
        #   ③ 手机收到 `mirror_stop` → `notifyPcStop()` → POST `/stop` → 服务端
        #      `kill_live_window()` **杀掉本窗口进程** → 用户看到"闪一下就退出"。
        #
        # 【修法】在 terminate **之前**落状态位 + 停跟随定时器：
        #   · `_scrcpy_stop_reason` / `_scrcpy_intentional_stop_ts`：给 `_follow_scrcpy`、
        #     `_fallback_selfbuilt` 和 scrcpy-bridge 的收尾路径一个"这是我们自己停的"信号；
        #   · 停 `_follow_timer` + `_scrcpy_following=False`：让 `_follow_scrcpy` **再也
        #     不会被调度**（这是最干净的：压根不会有代码去看那个正在死的进程）。
        self._scrcpy_stop_reason = "audio_only" if "仅音频" in (why or "") else "intentional"
        self._scrcpy_intentional_stop_ts = time.monotonic()
        # scrcpy-bridge 的 P2 建议：把"被我们主动收掉的那个进程对象"也存下来，
        # 他那边能把兜底判据从"时间戳 <5s"收紧成"就是这个 proc"（只差 2 行），
        # 从而彻底消掉「主动收 A → 1 秒后新起的 B 真崩了却被吞掉」这个窄窗口。
        self._scrcpy_intentional_stop_proc = proc
        try:
            if getattr(self, "_follow_timer", None):
                self._follow_timer.stop()
        except Exception:
            pass
        self._scrcpy_following = False
        # P2（scrcpy-bridge 审）：原来这里写了两条几乎重复的日志，合并成一条，
        # 并把 reason 带进去 —— 用户查 log 时能区分"仅音频收的"和"清晰度热重启收的"。
        _log("[投屏B] 异步收 scrcpy（reason=%s）：%s；已先停跟随定时器，"
             "避免被 _follow_scrcpy 误判成崩溃而发 mirror_stop / 回退自研画面"
             % (self._scrcpy_stop_reason, why))

        def _kill():
            try:
                if proc.poll() is None:
                    proc.terminate()
                for _ in range(17):          # 最多 ~0.5s 等它自己退
                    if proc.poll() is not None:
                        return
                    time.sleep(0.03)
                if proc.poll() is None:
                    proc.kill()
            except Exception:
                pass

        def _finish():
            try:
                if getattr(self, "_scrcpy_proc", None) is not proc:
                    # 期间起了新 scrcpy（用户又切回音视频 / 清晰度热重启）→ 绝不误杀
                    _log("[投屏B] 收尾目标已换成新 scrcpy，跳过收尾（避免误杀）")
                    return
                # 统一口径（Lead + scrcpy-bridge）：把"要收的是谁"作为 expect_proc 传下去，
                # 由 `_stop_scrcpy` 自己再校验一次。scrcpy-bridge 的签名还没落地时
                # 退化成普通调用（我上面已经校验过同一个对象），不会崩。
                try:
                    self._stop_scrcpy(quiet=True, expect_proc=proc)
                except TypeError:
                    if getattr(self, "_scrcpy_proc", None) is proc:
                        self._stop_scrcpy(quiet=True)
            except Exception as e:
                _log("[投屏B] 异步收 scrcpy 失败: %r" % (e,))
            finally:
                self._scrcpy_stop_pending = False
            # 只有"真的收掉了"才复位跟随标记（见上面的竞态说明）
            if getattr(self, "_scrcpy_proc", None) is None:
                self._reset_scrcpy_follow_state()
            try:
                _log("[投屏B] 仅音频：已停止 scrcpy（%s）" % why)
            except Exception:
                pass

        threading.Thread(target=_kill, daemon=True, name="scrcpy-stop").start()
        try:
            QTimer.singleShot(600, _finish)
        except Exception:
            _finish()

    def _reset_scrcpy_follow_state(self):
        """复位"双向跟随已经接管过"的标记 → 下一次 scrcpy 重新由本窗口定尺寸（#8）。

        ⚠️ 这段是我这边（模式切换）**必须**做的防御性复位：`_stop_scrcpy()` 里
        只清了 `_sync_last_*`/`_last_sync_src`，没清 `_follow_ready`。
        已在 CROSS.md 请 scrcpy-bridge 在 `_stop_scrcpy()` 里也复位（双保险）。
        """
        self._follow_ready = False
        self._sync_last_shell = None
        self._sync_last_scrcpy = None
        self._last_sync_src = None
        self._scrcpy_fail_notified = False

    def _kick_now_playing_fetch(self):
        """后台线程抓一次"当前播放"（网络请求绝不能在 UI 线程做）。"""
        def _work():
            try:
                r = requests.get(MAIN_BASE + "/api/now_playing", timeout=2,
                                 headers=AUTH_HDR)
                info = r.json() if r.status_code == 200 else {}
            except Exception:
                info = {}
            self._now_playing = info or {}
            self._now_playing_fresh = True
        try:
            threading.Thread(target=_work, daemon=True, name="now-playing").start()
        except Exception:
            pass

    def _refresh_media_now_playing(self):
        """把**已抓到的**当前播放喂给面板（纯 UI 线程操作，不发网络请求）。

        2026-10-25（scrcpy-bridge 报的 #16 卡顿源）：这里原来自己
        `requests.get(timeout=2)`，而它的调用方里有后台线程（`_poll_status`）——
        等于在非 GUI 线程里既阻塞网络又建 QPixmap。现在网络抓取全在
        `_kick_now_playing_fetch()`（后台线程），本函数只 `set_now_playing`。
        """
        p = getattr(self, "media_panel", None)
        if p is None:
            return
        info = getattr(self, "_now_playing", None)
        if info is None:
            # 还没抓过 → 踢一次后台抓取（tick 下一拍会用上新值），窗口先空着
            self._kick_now_playing_fetch()
            return
        try:
            p.set_now_playing(info or {})
        except Exception:
            pass

    def _poll_status(self):
        """**后台线程的采样器**：只读网络 + 只写普通属性，绝不碰任何 Qt 控件。

        ## 为什么必须这样（2026-10-25，scrcpy-bridge 报的 #16 卡顿源）

        本函数由 `tick()` 通过 `threading.Thread(target=self._poll_status)` 拉起。
        改造前它直接：
          · 读 `self.view.isVisible()`（读控件）；
          · 调 `_apply_media_panel()` → `setVisible/setGeometry` / `_ensure_chrome_visible`；
          · 调 `_refresh_media_now_playing()` → `requests.get(timeout=2)` + 建 QPixmap；
          · 甚至在里面调 `_stop_scrcpy()`（历史实现里含 `proc.wait(timeout=3)`）。
        Qt 控件只能在 GUI 线程碰，网络/进程等待更会把 UI 拖住 —— 用户看到的
        「scrcpy 时卡时流畅」就有这一份。

        现在：**这里只采样**（`_mirror_mode` / `_capture_video` / `_cv_true_hits` /
        `_frame_quiet` / `_audio_gen` / `_want_media_panel` / `_now_playing`），
        真正动控件的活全部交给 `tick()` → `_apply_status_ui()`（UI 线程，8ms 一拍）。
        """
        try:
            d = requests.get(BASE + "/status", timeout=3, headers=AUTH_HDR).json()
        except Exception:
            return
        try:
            live = d.get("live") or {}
            au = d.get("audio") or {}
            # ── 纯属性采样（后台线程安全）──
            self.ctrl_ready = bool(live.get("ctrl"))
            self.rec_state = bool(d.get("recording"))
            self._mirror_mode = str(d.get("mirror_mode", "0"))
            # 真实画面帧静默秒数（问题#7 的清帧判据；= 服务端 /status 的 live.rx_age）
            self._frame_quiet = live.get("rx_age")
            # 音频源代次 / 队列丢块（问题#1/#10；AudioMonitor 自己也轮询，这里给状态栏和自测用）
            self._audio_gen = au.get("gen")
            self._audio_stream_dropped = au.get("stream_dropped")
            self._status_snapshot = d          # 给 UI 线程写诊断日志用
            self._status_polls = getattr(self, "_status_polls", 0) + 1
            # ★ 问题A（2026-10-24）：手机当前**链路**（true=原始投屏 / false=scrcpy）。
            #   用「连续 2 次轮询都是 True」做防抖 —— 计数必须**在这里**按轮询累加，
            #   不能在 tick() 里按 8ms 累加（那样一个采样就够 2 次，等于没防抖）。
            _cv = d.get("capture_video")
            self._capture_video = None if _cv is None else bool(_cv)
            if self._capture_video is True:
                self._cv_true_hits = getattr(self, "_cv_true_hits", 0) + 1
            else:
                self._cv_true_hits = 0
            self._status_session = bool(d.get("session"))
            # 目标 UI 形态：仅音频(mode=1) → 媒体面板
            self._want_media_panel = (self._mirror_mode == "1")
            # 仅音频时顺手在**后台**把"当前播放"抓下来（绝不能在 UI 线程发请求）
            if self._want_media_panel:
                self._kick_now_playing_fetch()
        except Exception:
            pass

    def _apply_status_ui(self):
        """把 `_poll_status` 采到的属性落到控件上（**只能在 UI 线程调**，见 tick）。"""
        # ① 媒体面板 ↔ 画面 形态
        try:
            want = getattr(self, "_want_media_panel", None)
            if want is not None:
                self._apply_media_panel(bool(want))
        except Exception:
            pass
        # ② 仅音频：把刚抓到的曲目/封面刷进面板（纯 UI 操作，不阻塞）
        if getattr(self, "_want_media_panel", False):
            try:
                if getattr(self, "_now_playing_fresh", False):
                    self._now_playing_fresh = False
                    self._refresh_media_now_playing()
            except Exception:
                pass
        # ③ 自动拉起 scrcpy —— **边沿触发 + 冷却**（scrcpy-bridge / Lead 审出的 P0）
        #
        # ⚠️ 这段是从 `_poll_status`（**每秒 1 次**）搬过来的，但搬进 tick() 之后
        #    这里每秒跑 125 次（scrcpy 模式下 33 次）。如果还像原来那样"条件成立就调
        #    `_start_scrcpy()`"，在"已决定要起、进程还没创建"的 1~3 秒里每一拍都会
        #    新起一个探测线程（每个都发 HTTP + 跑 adb devices）→ 线程风暴 + adb 争用,
        #    表现为"投屏卡一下/掉线"。所以：
        #      · `_last_chain_state` 记住上一次判定，只在**状态跳变**时动作；
        #      · 再加 5 秒冷却（失败也要冷却，不许每 8ms 重试）。
        try:
            cv = getattr(self, "_capture_video", None)
            if cv is True:
                self._scrcpy_user_closed = False
            want_start = (cv is False
                          and getattr(self, "_scrcpy_proc", None) is None
                          and not getattr(self, "_selfbuilt", False)
                          and not getattr(self, "_scrcpy_user_closed", False)
                          and str(getattr(self, "_mirror_mode", "0")) in ("0", "2"))
            prev_state = getattr(self, "_last_chain_state", "init")
            self._last_chain_state = cv
            now_m = time.monotonic()
            edge = (prev_state is not cv)                 # None/True → False 的跳变
            cooled = (now_m - getattr(self, "_scrcpy_autostart_ts", 0.0) > 5.0)
            if want_start and (edge or cooled):
                self._scrcpy_autostart_ts = now_m
                _log("[投屏B] 链路切到 scrcpy（%s），自动拉起"
                     % ("边沿" if edge else "冷却到期"))
                self._start_scrcpy()
        except Exception:
            pass
        # ④ 键盘转发启用条件：投屏中 且 模式为 音视频(0)/仅画面(2)
        try:
            kb_on = bool(getattr(self, "_status_session", False)
                         and str(getattr(self, "_mirror_mode", "0")) in ("0", "2"))
            if getattr(self, "_scrcpy_docked", False) or getattr(self, "_scrcpy_following", False):
                kb_on = True
            self._set_kb_enabled(kb_on)
        except Exception:
            pass
        # ⑤ 10 秒一次诊断日志（只在 UI 线程读 view.isVisible()）
        try:
            _nowdiag = time.monotonic()
            if _nowdiag - getattr(self, "_diag_ts", 0.0) > 10.0:
                self._diag_ts = _nowdiag
                snap = getattr(self, "_status_snapshot", None) or {}
                _log("[诊断] mode=%s capture_video=%s panel=%s scrcpy=%s "
                     "view可见=%s 帧静默=%s 音频gen=%s 丢块=%s"
                     % (getattr(self, "_mirror_mode", "?"),
                        snap.get("capture_video"),
                        "有" if getattr(self, "media_panel", None) else "无",
                        "跑" if getattr(self, "_scrcpy_proc", None) else "停",
                        self.view.isVisible(),
                        getattr(self, "_frame_quiet", None),
                        getattr(self, "_audio_gen", None),
                        getattr(self, "_audio_stream_dropped", None)))
        except Exception:
            pass

    # ── 问题#7：清掉"原始投屏 → scrcpy"之后 view 里残留的最后一帧 ─────────
    #: 服务端"真实画面帧静默 ≥ 这么久"才允许清（秒）。必须与 mirror_server 的
    #: `CLEAR_FRAME_MIN_SILENCE` 同量级；qa-harness 的断言是「150ms 不许清 /
    #: ≥400ms 必须清」，300ms 正好落在中间。
    CLEAR_FRAME_MIN_SILENCE = 0.3
    #: 等待清帧的总超时（秒）。超时就放弃并记日志，绝不无限重试。
    CLEAR_FRAME_TIMEOUT = 10.0

    def _arm_clear_last_frame(self, reason=""):
        """排队一个"清最后一帧"请求（问题#7）。

        触发点：`_check_chain_switch()` 发现手机从**原始投屏链路**切到 scrcpy。
        ⚠️ 只排队、不立刻清：清帧的前置条件是"手机已不再发新帧"，而这件事只有
        服务端知道（`/status.live.rx_age` = 真实画面帧静默秒数），必须等 ≥300ms。
        """
        if getattr(self, "_clear_frame_pending", None) is not None:
            return
        self._clear_frame_pending = time.monotonic()
        _log("[清帧] 已排队：等手机停止发画面帧 ≥%.0fms 再清（%s）"
             % (self.CLEAR_FRAME_MIN_SILENCE * 1000, reason or "切到 scrcpy 链路"))

    def _maybe_clear_last_frame(self):
        """**UI 线程**：把"清帧"请求推进/落地（问题#7）。

        推进条件（缺一不可）：
          ① `_capture_video is False`（链路确实已不是原始投屏 —— 用链路判据，
             不用 `_discard_video()` 那种会被"30 帧自愈"翻转的服务端内部状态）；
          ② 服务端报告真实画面帧静默 ≥ 300ms（`_frame_quiet`，来自 /status.live.rx_age）。
        满足后：POST `/clear_frame`（服务端清 `_live_jpeg/_live_tiles`，否则 `/stream`
        的 1s 保活复读会让窗口 1 秒后又把旧帧画回去）→ 再清本窗口的缓冲。
        """
        t0 = getattr(self, "_clear_frame_pending", None)
        if t0 is None:
            return
        # ⓪ 后台线程把结果投回来了 → 落地（清本地 view/基线）
        if getattr(self, "_clear_frame_ok", False):
            self._clear_frame_ok = False
            self._clear_frame_pending = None
            _q = getattr(self, "_clear_frame_quiet", None)
            self._blank_view("已清掉原始投屏的最后一帧" +
                             ("（手机帧静默 %.2fs）" % float(_q) if _q is not None else ""))
            return
        if time.monotonic() - t0 > self.CLEAR_FRAME_TIMEOUT:
            self._clear_frame_pending = None
            _log("[清帧] 超时放弃（%.0fs 内手机一直在发帧）" % self.CLEAR_FRAME_TIMEOUT)
            return
        if getattr(self, "_capture_video", None) is not False:
            return                     # 手机又回到原始链路 → 不清（清正常画面是事故）
        quiet = getattr(self, "_frame_quiet", None)
        if quiet is None or float(quiet) < self.CLEAR_FRAME_MIN_SILENCE:
            return                     # 还在发帧（或还不知道）→ 等下一拍
        # 单飞 + 退避：同一时刻最多一个在飞；失败后至少隔 1s 再试
        # （绝不在 UI 线程发 HTTP —— 见 docstring 的 P1 说明）
        if getattr(self, "_clear_frame_inflight", False):
            return
        _now = time.monotonic()
        if _now - getattr(self, "_clear_frame_try_ts", 0.0) < 1.0:
            return
        self._clear_frame_try_ts = _now
        self._clear_frame_inflight = True
        _min_sil = self.CLEAR_FRAME_MIN_SILENCE

        def _work():
            ok = False
            try:
                r = requests.post(BASE + "/clear_frame",
                                  params={"min_silence": _min_sil},
                                  timeout=(2, 3), headers=AUTH_HDR)
                ok = (r.status_code == 200)
            except Exception:
                ok = False
            self._clear_frame_quiet = quiet
            self._clear_frame_ok = ok
            self._clear_frame_inflight = False

        try:
            threading.Thread(target=_work, daemon=True, name="clear-frame").start()
        except Exception:
            self._clear_frame_inflight = False

    def _blank_view(self, reason=""):
        """把**窗口侧**的画面缓存放空（问题#7 的另一半）。

        四个地方都要清，少一个都"复活"：
          ① `view` 的 pixmap（`set_pixmap(QPixmap())` → `_pix` null、`pix_size()`=0）；
          ② `_TileAssembler` 的缩尺基线（否则下一包增量会贴到旧底图上）；
          ③ SHARED 的 `jpeg/tiles` + `last_seq`（否则 tick 下一拍又把旧帧画上去）；
          ④ `frame_size/first_frame`（让下一张真帧重新走"首帧定位 + 定窗口"）。
        """
        try:
            from PyQt5.QtGui import QPixmap as _QPixmap
            self.view.set_pixmap(_QPixmap())     # 空 pixmap → _pix 为 null、pix_size()=0
        except Exception:
            pass
        try:
            self.assembler.reset()
        except Exception:
            pass
        try:
            set_shared(jpeg=None, tiles=None, kind=None)
        except Exception:
            pass
        self.last_seq = snapshot().get("seq", self.last_seq)
        self.frame_size = (0, 0)
        self.frame_kb = 0.0
        self.first_frame = True
        self.blank_since = time.time()
        try:
            _log("[清帧] %s" % (reason or "已清空画面缓存"))
        except Exception:
            pass


    def _check_chain_switch(self):
        """按服务端 `/status` 的 capture_video 决定用哪条链路（**问题A 的核心**）。

        在 UI 线程（tick）里调。放在 tick() 最前面很关键：scrcpy 跟随模式下
        tick() 后面的渲染会被整段跳过，但"手机改成了原始投屏"这件事必须照样能处理。

        · True（原始投屏）：连续 2 次轮询都这么说才动作（约 2 秒，防手机上报抖动）
          → 静默收掉 scrcpy（不通知手机停投屏）+ 把 view 显示出来收 /stream。
        · False（scrcpy 链路）：复位形态标记，scrcpy 由启动流程 / 按钮重新拉起。
        """
        cv = getattr(self, "_capture_video", None)
        if cv is True:
            # 连续 2 次 /status 轮询（≈2 秒）都报「原始链路」才动作，防手机上报抖动
            if getattr(self, "_cv_true_hits", 0) < 2:
                return
            if getattr(self, "_scrcpy_proc", None) is not None:
                self._enter_original_chain("手机切到原始投屏链路（服务端 capture_video=True）")
            elif not getattr(self, "_orig_chain", False):
                self._enter_original_chain("手机走原始投屏链路（服务端 capture_video=True）")
            else:
                # 已经在这个形态：保证内容区露着（仅音频时是媒体面板，不是 view）
                try:
                    self._show_chain_content("view")
                except Exception:
                    pass
            return
        self._cv_true_hits = 0
        if getattr(self, "_orig_chain", False):
            # 手机切回 scrcpy 链路：复位标记，让 _start_scrcpy / 按钮能正常拉 scrcpy
            self._orig_chain = False
            # ★ 问题#7：刚刚离开"原始投屏链路" → 排一个清帧请求。
            #   注意**只是排队**：真正的清帧要等服务端报告"真实画面帧静默 ≥300ms"
            #   （`_maybe_clear_last_frame()` 在 tick 里推进），因为手机可能还在把
            #   在途的几帧发上来 —— 那几帧是活画面，绝不能被我们清掉。
            self._arm_clear_last_frame("手机从原始投屏切到 scrcpy 链路")

    # ── 坐标换算 ──
    def _norm(self, x, y):
        """窗口坐标 → 镜像画面的归一化坐标 (0..1)；不在画面上返回 None"""
        iw, ih = self.view.pix_size()
        if iw <= 0 or ih <= 0:
            return None
        lw = max(self.view.width(), 1)
        lh = max(self.view.height(), 1)
        fx = (x - (lw - iw) / 2.0) / iw
        fy = (y - (lh - ih) / 2.0) / ih
        if fx < 0 or fx > 1 or fy < 0 or fy > 1:
            return None
        return fx, fy

    # ── 鼠标（由 MirrorView 转发进来）──
    def on_release(self, p, ex, ey):
        # #17：scrcpy 模式下本窗口不再注入任何点击/滑动（画面区根本不显示手机画面）
        if self._scrcpy_active():
            return
        end = self._norm(ex, ey)
        if p is None or end is None:
            return
        if self.swipe_arm > 0:
            self._two_point_click(end)
            return
        dist = ((ex - p[0]) ** 2 + (ey - p[1]) ** 2) ** 0.5
        if dist < 12:
            # 位移很小 → 当作点击（异步发送，别冻住界面）
            self._post_async("/remote_tap",
                             {"fx": round(end[0], 4), "fy": round(end[1], 4),
                              "offx": self.off_x, "offy": self.off_y})
        else:
            # 拖动 → 滑动手势。时长截到 200~800ms 的自然滑动范围：
            # 之前直接映射实际拖动时长，慢慢拖 2 秒就变成 2 秒的"慢爬"
            # 手势，系统当成按住不放而不是滑动
            start = self._norm(p[0], p[1])
            if start is None:
                return
            ms = max(200, min(800, int((time.time() - p[2]) * 1000)))
            self._post_async("/remote_swipe",
                             {"fx1": round(start[0], 4), "fy1": round(start[1], 4),
                              "fx2": round(end[0], 4), "fy2": round(end[1], 4),
                              "ms": ms, "offx": self.off_x, "offy": self.off_y})

    def on_right_press(self, x, y):
        """右键：第一次记起点，第二次直接滑动（等于按钮+两次左键，但不用按按钮）"""
        # #17：scrcpy 模式下禁用（否则会重复注入一次滑动，用户看到"乱滑"）
        if self._scrcpy_active():
            self._show_toast("scrcpy 模式下请直接在画面上操作（右击滑动已禁用）", 3.0)
            return
        pt = self._norm(x, y)
        if pt is None:
            return
        if self.rclick_p1 is None:
            self.rclick_p1 = pt
            self._show_toast("右键起点已记下 —— 再右键点第二个位置即完成滑动")
        else:
            p1 = self.rclick_p1
            self.rclick_p1 = None
            self._post_async("/remote_swipe",
                             {"fx1": round(p1[0], 4), "fy1": round(p1[1], 4),
                              "fx2": round(pt[0], 4), "fy2": round(pt[1], 4),
                              "ms": 500, "offx": self.off_x, "offy": self.off_y})
            self._show_toast("右键两点滑动已发送")

    # ── 两点滑动模式：点按钮激活，依次点两个位置，自动从第1点滑到第2点 ──
    #    也可以不按按钮：右键点第一个位置、再右键点第二个位置，直接完成滑动
    SWIPE_IDLE = "⟺ 两点滑动（按钮 或 右键点两个位置）"

    def toggle_swipe_mode(self):
        # #17：scrcpy 模式下触摸由 scrcpy 直接注入手机，两点滑动/右击滑动没有意义
        if self._scrcpy_active():
            self._show_toast("scrcpy 模式下请直接在画面上操作（两点滑动已禁用）", 3.0)
            return
        if self.swipe_arm == 0:
            self.swipe_arm = 1
            self.swipe_btn.setText("⟺ 点起点（左键）")
            self.swipe_btn.setObjectName("liveSwipeArm")
            self._restyle(self.swipe_btn)
            self._show_toast("两点滑动：请点第一个位置（起点）")
        else:
            self.swipe_arm = 0
            self.rclick_p1 = None
            self.swipe_btn.setText(self.SWIPE_IDLE)
            self.swipe_btn.setObjectName("liveBtn")
            self._restyle(self.swipe_btn)

    def _two_point_click(self, pt):
        if self.swipe_arm == 1:
            self.swipe_p1 = pt
            self.swipe_arm = 2
            self.swipe_btn.setText("⟺ 点终点（左键）")
            self.swipe_btn.setObjectName("liveSwipeArm")
            self._restyle(self.swipe_btn)
            self._show_toast("两点滑动：起点已记下，请点终点")
        else:
            self._post_async("/remote_swipe",
                             {"fx1": round(self.swipe_p1[0], 4), "fy1": round(self.swipe_p1[1], 4),
                              "fx2": round(pt[0], 4), "fy2": round(pt[1], 4),
                              "ms": 500, "offx": self.off_x, "offy": self.off_y})
            self.swipe_arm = 0
            self.swipe_btn.setText(self.SWIPE_IDLE)
            self.swipe_btn.setObjectName("liveBtn")
            self._restyle(self.swipe_btn)
            self._show_toast("两点滑动已发送")

    # ── 录制开关（控制 PC 端开始/停止录制，与手机推流解耦）──
    def toggle_record(self):
        if self.rec_state:
            self._post_async("/record/stop", {})
            self._show_toast("已请求停止录制（正在收尾合并...）")
        else:
            self._post_async("/record/start", {})
            self._show_toast("已请求开始录制")

    def _show_toast(self, msg, secs=3.0):
        """状态栏临时提示：update_bar 每 20ms 重写状态栏，提示要单独存一份带过期时间。

        主线程直接调用就本地落地；子线程调请走 toast_msg 信号。
        """
        self._toast = (msg, time.time() + secs)

    def _apply_toast(self, msg, secs):
        """子线程 → 主线程的提示落地入口。"""
        self._toast = (msg, time.time() + secs)

    # ── 注入偏移校准 ──
    def _nudge(self, dx, dy, reset=False):
        if reset:
            self.off_x = 0
            self.off_y = 0
        else:
            self.off_x += dx
            self.off_y += dy
        self._save_calib()
        self._show_toast(f"注入偏移: ({self.off_x:+d}, {self.off_y:+d}) 手机像素（Home 归零）", 2.5)

    def _save_calib(self):
        try:
            with open(CALIB_PATH, "w", encoding="utf-8") as f:
                json.dump({"off_x": self.off_x, "off_y": self.off_y}, f)
        except Exception:
            pass

    def _post_async(self, path, params):
        def _send():
            try:
                requests.post(BASE + path, params=params, timeout=2, headers=AUTH_HDR)
            except Exception:
                pass
        threading.Thread(target=_send, daemon=True).start()

    # ==================== 控制面板 ====================

    def open_control_panel(self):
        """请主程序打开 Qt 控制面板（三栏：快捷操作 / 播放器 / 通知 / 应用启动器）。

        面板在**主程序**里（只有那边有通知、媒体、应用列表这些数据），而本窗口是
        独立进程、没法创建主程序的 Qt 对象，所以走 /api/local_ui 让主程序自己去开。
        """
        def _go():
            try:
                r = requests.post(MAIN_BASE + "/api/local_ui",
                                  json={"action": "open_control_panel"},
                                  timeout=3, headers=AUTH_HDR)
                ok = r.status_code == 200
            except Exception:
                ok = False
            self.toast_msg.emit(
                "已打开控制面板" if ok else "打开失败（桌面端未运行？）", 2.5)
        threading.Thread(target=_go, daemon=True).start()

    # ==================== 快捷控制（经桌面端主服务 58627 下发）====================

    @staticmethod
    def _main_cmd(cmd, extra=None):
        """把指令交给桌面端主服务，由它入队给手机（本窗口是独立进程，拿不到消息队列）"""
        try:
            requests.post(MAIN_BASE + "/api/local_cmd",
                          json={"cmd": cmd, "extra": extra or {}},
                          timeout=2, headers=AUTH_HDR)
            return True
        except Exception:
            return False

    def _send_cmd(self, cmd):
        def _send():
            ok = self._main_cmd(cmd)
            self.toast_msg.emit(
                f"已发送：{cmd}" if ok else "发送失败（桌面端未运行？）", 2.0)
        threading.Thread(target=_send, daemon=True).start()

    def _poll_main_status(self):
        """问主服务要手机状态：亮/灭屏（窗口标题要用）。

        2026-10-07：音量和静音的控件已经随旧控制面板一起删掉了 —— 那些控件现在在
        Qt 控制面板里（它自己连 phone_volume_received / phone_mute_received）。
        这里只留亮/灭屏，别再去碰已经不存在的控件。
        """
        try:
            d = requests.get(MAIN_BASE + "/api/status", timeout=2, headers=AUTH_HDR).json()
        except Exception:
            return
        locked = d.get("phone_locked")
        self.phone_locked = None if locked is None else bool(locked)

    # ── 主题跟随（本进程是独立的，主程序切主题它收不到信号）──
    def _poll_theme(self):
        """盯 theme.json 的 mtime：主程序那边切了主题，这边跟着重刷。

        只 stat 不读内容，2s 一次，开销可以忽略。不这样做的话，投屏窗口会一直
        停在启动时的那套配色，主程序切了深色它还是浅色。
        """
        palette = _load_palette()
        try:
            st = os.stat(palette._THEME_FILE)
            sig = (st.st_mtime, st.st_size)
        except Exception:
            return
        if self._theme_sig is None:
            self._theme_sig = sig
            return
        if sig == self._theme_sig:
            return
        self._theme_sig = sig
        try:
            with open(palette._THEME_FILE, "r", encoding="utf-8") as f:
                name = palette.resolve(json.load(f).get("theme") or palette.current_name())
            palette.set_palette(name, save=False)
            palette.apply(QApplication.instance())
            # 全局 QSS 只管通用控件；本窗口的条/按钮配色在 _local_qss() 里，
            # 主题一换必须自己重刷，否则还是旧配色。
            self.setStyleSheet(_local_qss())
            apply_dark_title_bar(self)
            self.update()
        except Exception:
            pass

    def _place_right(self):
        """默认贴在屏幕右侧，像个立在旁边的手机（#0：必须扣掉标题栏/边框，首屏就进屏内）"""
        geo = QGuiApplication.primaryScreen().availableGeometry()
        sw, sh = geo.width(), geo.height()
        frame_w, frame_h = self._frame_extra()
        max_client_h = max(int(sh) - frame_h, 160)
        w = 420
        # 老实现是 0.88×可用高，但那算出来的是**客户区**高 → 真机再加 32~39 的边框就贴边。
        # 现在按"扣掉边框后的客户区"算，并且至少给画布留 CHROME + 180 的余量。
        h = min(920, max(int(max_client_h * 0.88), self._chrome_height() + 180))
        self.setGeometry(QRect(max(int(sw) - w - 40 + geo.left(), geo.left()),
                               max(geo.top() + (max_client_h - h) // 2, geo.top()),
                               w, h))

    def toggle_topmost(self):
        """📌 置顶开关（**全窗口唯一的一个**，#15）：点一次置顶，再点取消（t 快捷键同走这里）。

        ⚠️ 2026-10-25（#15）：以前顶栏和底栏各有一个「📌 置顶」，各持一份状态
        （`_topmost` / `_pin_on`），功能完全一样 —— 点其中一个，另一个的文案不变；
        再点另一个两份状态各自翻转，"最后一次点击谁赢"。用户问的「为什么出现了
        两个置顶的按钮」就是这段历史。现在只保留这一个，`_pin_on` 退化成同一份
        状态的别名（贴条分支和 _build_stick_panel 还在读它）。
        """
        self._topmost = not self._topmost
        self._pin_on = self._topmost          # 贴条分支/老代码还读它，写同一个值
        try:
            if getattr(self, "_scrcpy_docked", False):
                # 贴条状态：setWindowFlag 会把 Tool/Frameless 一起冲掉（任务栏图标会回来），
                # 所以整组标志重设一遍（原 toggle_pin_stick 的逻辑，合并进来）。
                on_top = Qt.WindowStaysOnTopHint if self._topmost else Qt.Widget
                self.setWindowFlags(Qt.FramelessWindowHint | Qt.Tool | on_top)
            else:
                self.setWindowFlag(Qt.WindowStaysOnTopHint, self._topmost)
            # setWindowFlag 会把窗口隐藏掉（Qt 内部重建 native handle），必须重新 show
            self.show()
            self.raise_()
        except Exception:
            pass
        txt = "📌 已置顶" if self._topmost else "📌 置顶"
        for _n in ("pin_btn", "pin_stick_btn"):
            try:
                _b = getattr(self, _n, None)
                if _b is not None:
                    _b.setText(txt)
            except Exception:
                pass
        if self._topmost:
            self._show_toast("窗口已置顶", 1.5)

    def switch_phone_ime(self):
        """切换手机输入法 —— **来回切**：当前是 PhoneHub 输入法就切回默认，否则切过去。

        两级策略：
        1. **adb 可用 → 全自动**。先 `settings get secure default_input_method` 看当前是哪个，
           再决定 `ime set` 切过去还是切回来；PhoneHub 输入法没启用过就先 `ime enable`。
        2. **adb 不通 → 半自动**。发 `ime_switch` 让手机弹系统输入法选择器，用户点一下。

        ⚠️ 为什么"来回切"必须在电脑端做：**切换输入法要 WRITE_SECURE_SETTINGS**，
        普通应用拿不到（`InputMethodManager.setInputMethod` 会被权限挡掉），
        只有系统选择器或 adb 能改。所以 adb 是唯一能一键来回切的路子 ——
        手机端那条路只能弹选择器，用户自己挑。
        """
        def _try():
            # 用工程内自带的 adb（desktop/adb/adb.exe）；旧位置 android-sdk/platform-tools
            # 作为兜底也由 toolpaths 覆盖。**不再依赖系统 PATH**。
            try:
                from toolpaths import ADB as adb
            except Exception:
                adb = os.path.join(
                    os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                    "android-sdk", "platform-tools", "adb.exe")
            if adb and os.path.exists(adb):
                try:
                    # 已有连接的设备就直接用；没有再尝试无线连接
                    out = subprocess.run(
                        [adb, "devices"], capture_output=True, text=True, timeout=5).stdout
                    if "device" not in out.replace("offline", "").replace("unauthorized", ""):
                        subprocess.run([adb, "connect", "192.168.3.60:5555"],
                                       capture_output=True, text=True, timeout=6)

                    def _sh(*args):
                        r = subprocess.run([adb, "shell"] + list(args),
                                           capture_output=True, text=True, timeout=6)
                        return (r.stdout or "").strip()

                    cur = _sh("settings", "get", "secure", "default_input_method")
                    if cur == PHONE_IME_ID:
                        # 当前就是 PhoneHub 输入法 → 切回别的已启用输入法
                        others = [x.strip() for x in _sh("ime", "list", "-s").splitlines()
                                  if x.strip() and x.strip() != PHONE_IME_ID]
                        if not others:
                            self.toast_msg.emit("手机上没有别的输入法可切回", 3.0)
                            return
                        _sh("ime", "set", others[0])
                        self.toast_msg.emit("已切回默认输入法（%s）" % others[0], 2.5)
                        return
                    # 当前不是 → 切到 PhoneHub 输入法（没启用过就先启用）
                    _sh("ime", "enable", PHONE_IME_ID)
                    _sh("ime", "set", PHONE_IME_ID)
                    self.toast_msg.emit("已切到 PhoneHub 输入法（电脑打字）", 2.5)
                    return
                except Exception:
                    pass      # adb 这条路不通，落到下面的选择器兜底
            # adb 不通 → 让手机自己弹选择器
            if self._main_cmd("ime_switch"):
                self.toast_msg.emit(
                    "adb 不可用，已在手机弹出选择器，请点「PhoneHub 输入法」", 4.0)
            else:
                self.toast_msg.emit("发送失败（桌面端未运行？）", 2.5)
        threading.Thread(target=_try, daemon=True).start()

    def toggle_fullscreen(self):
        self._fullscreen = not self._fullscreen
        if self._fullscreen:
            self.showFullScreen()
        else:
            self.showNormal()

    def toggle_audio(self):
        if sd is None:
            self._audio_state("不可用")
            return
        if self.audio.running:
            self.audio.stop()
        else:
            self.audio.start()

    def _audio_state(self, txt):
        """音频状态落地 → 底部那行**状态文本**（#11；信号在主线程触发，可直接改控件）。"""
        raw = (txt or "").strip()
        self._last_audio_state = raw          # 模式切换时要按新模式重算文案
        try:
            if str(getattr(self, "_mirror_mode", "0")) == "2":
                show = self.SOUND_NO_VIDEO     # 仅画面：本来就没有声音可播
            elif raw == "试听中":
                show = self.SOUND_PLAYING
            elif raw in ("", "关"):
                show = self.SOUND_IDLE
            else:
                show = "🔇 手机声音未播放（%s）" % raw
            if self.audio_btn.text() != show:
                self.audio_btn.setText(show)
        except Exception:
            pass

    # ── #7 热键生命周期：show 注册 / close 注销 / hide 条件注销 ──────────

    def closeEvent(self, ev):
        """窗口关闭 → 注销全局热键（否则 Ctrl+Alt+T/I/M 一直被本进程占着）。"""
        try:
            self._unregister_hotkeys(quiet=True)
        except Exception:
            pass
        try:
            super().closeEvent(ev)
        except Exception:
            pass

    def hideEvent(self, ev):
        """窗口被隐藏 → **条件**注销全局热键。

        ⚠️ 为什么不是无条件注销：`_follow_scrcpy()` 在 **scrcpy 被最小化/隐藏** 时
        会把本窗口 `setVisible(False)`（进程还活着、scrcpy 仍持有焦点）。那种状态下
        用户正是"焦点在投屏窗口里" —— 热键必须继续可用，否则 #7 原地复发。
        所以只在"没在跑 scrcpy / 不在跟随"的普通隐藏时才释放组合键。
        """
        try:
            busy = (getattr(self, "_scrcpy_following", False)
                    or getattr(self, "_scrcpy_proc", None) is not None
                    or getattr(self, "_scrcpy_docked", False))
            if not busy:
                self._unregister_hotkeys(quiet=True)
        except Exception:
            pass
        try:
            super().hideEvent(ev)
        except Exception:
            pass

    def close(self):
        global RUNNING
        RUNNING = False
        # #7：窗口要没了 → 必须先注销全局热键，否则 Ctrl+Alt+T/I/M 会一直被本进程占着
        #   （窗口关掉后热键还在手里，用户按了没反应、别的程序也用不了）。
        try:
            self._unregister_hotkeys()
        except Exception:
            pass
        try:
            self.audio.stop()
        except Exception:
            pass
        try:
            super().close()
        except Exception:
            pass

    def run(self):
        t = threading.Thread(target=reader_thread, daemon=True)
        t.start()
        # ⚠️ 音频**放后台线程**启动，绝不能在 self.show() 之前同步跑
        #    （2026-10-22 用户实测「提示已打开窗口、实际没有窗口」）。
        #    原因：self.audio.start() 要打开 WASAPI 环回设备，个别机器上会卡住甚至挂死；
        #    它原来排在 self.show() 前面 → 进程活着但窗口永远不出现。
        #    改成后台线程后，UI 一定先上屏，音频晚到几毫秒无所谓。
        try:
            threading.Thread(target=self.audio.start, daemon=True,
                             name="audio-start").start()
        except Exception:
            pass
        self.timer = QTimer(self)
        self.timer.timeout.connect(self.tick)
        # ⚠️ 8ms（125Hz）轮询，不是原来的 20ms（2026-10-18 调）：
        #   20ms 的**硬上限就是 50fps**，手机端 H.264 已经能稳定 60fps，
        #   显示端反倒被定时器钉死在 50 —— 用户实测"始终跑不到 60"。
        #   改成 8ms：60fps 只需 16.7ms 出一次帧，8ms 足够覆盖，还留了余量
        #   给偶发的调度抖动（晚到一帧也不会被跳过）。
        #   注意 timeBeginPeriod(1) 必须在定时器之后调用（见下），否则粒度不够。
        self.timer.start(8)
        # ⚠️ 定时器必须**精确**：Windows 默认 coarse timer（15.6ms 粒度）会把 20ms
        #   合并成 ~31ms → 显示帧率被钉死在 30fps 以下。timeBeginPeriod(1) 让它走
        #   high-resolution 路径。（只影响本进程的调度精度，不动任何环境变量。）
        try:
            import ctypes
            ctypes.windll.winmm.timeBeginPeriod(1)
        except Exception:
            pass
        # ★ 2026-10-23（用户要求）：**不要在 scrcpy 出现之前先把旧投屏窗口弹出来**。
        #   以前的顺序是 show() → 250ms 后起 scrcpy → 再压成竖条，
        #   所以用户先看到一个带画面/状态栏的普通窗口闪一下，才变成竖条。
        #   现在：窗口先不显示，直接起 scrcpy；等 scrcpy 窗口真的出现了，
        #   由 _dock_to_scrcpy 把它压成竖条后再显示。
        # ★ 2026-10-23（用户澄清后重定）：**不要先弹这个带「投屏B」按钮的窗口**。
        #   用户原意是「删掉它，只留 scrcpy + 竖条」。保留本进程只因为：
        #     · 音频链路（WASAPI 播放 + 录制）在它里面
        #     · 键盘转发 / 鼠标 tap-swipe / 竖条按钮 都在它里面
        #   但对用户来说它**只有一个形态**：贴在 scrcpy 左侧的竖条。
        #   所以这里先不显示，等 scrcpy 窗口真的出现、_dock_to_scrcpy 压成竖条后再 show()。
        # ⚠️ 2026-10-24：不再"先藏起来等 scrcpy"。实测藏起来之后 Qt show() 不可靠，
        #   窗口十几秒都不出现（用户在等一个空白屏幕）。改成立刻显示：
        #   先看到窗口（带"无信号"），scrcpy 起来后再被压成左侧竖条。
        self._hide_until_scrcpy = False
        # 后台线程的探测结果靠信号回到 UI 线程（见 _probe_ok / _probe_fail）
        try:
            self._probe_ok.connect(self._spawn_scrcpy)
            self._probe_fail.connect(self._on_scrcpy_no_device)
            # ★ 问题A：探测到手机走原始投屏链路 → 不起 scrcpy，直接显示画面区
            self._probe_original.connect(self._on_probe_original)
        except Exception:
            pass
        try:
            self.show()
            self.raise_()
            self.activateWindow()
            import ctypes
            ctypes.windll.user32.ShowWindow(int(self.winId()), 1)   # SW_SHOWNORMAL
        except Exception:
            pass
        QTimer.singleShot(150, self._start_scrcpy)
        QApplication.instance().exec_()

    def tick(self):
        if not RUNNING:
            return
        # ★ 2026-10-25（audio-chain）：把 /status 采样落到控件上。
        #   `_poll_status` 跑在后台线程、**只写属性**；所有 setVisible/setGeometry/
        #   requests 都收敛到这里（UI 线程）。这就是 scrcpy-bridge 报的 #16
        #   「后台线程碰控件 + 3 秒阻塞」的修法。
        #   ⚠️ 位置很关键：必须在下面「scrcpy 跟随模式整段 return」**之前** ——
        #   否则 scrcpy 模式下模式切换（→仅音频/→仅画面）就再也不会被处理了
        #   （P0-2 踩过同一类坑）。
        self._apply_status_ui()
        # ★ 问题#7：清掉"原始投屏 → scrcpy"残留的最后一帧，条件是手机帧静默 ≥300ms。
        #   同样必须在早退之前（切到 scrcpy 后 scrcpy_following=True 会整段 return）。
        self._maybe_clear_last_frame()
        # ★ 问题A（2026-10-24）：链路检查必须放在**最前面** ——
        #   下面的「scrcpy 跟随模式跳过渲染」会整段 return，
        #   而"手机改走原始投屏 → 收掉 scrcpy 显示画面区"正是发生在这个状态下。
        self._check_chain_switch()
        # ★ 2026-10-28：把本窗口的**画布尺寸**报给电脑端服务（自研链路）。
        #   解码端是 ffmpeg 一次完成「H.264 解码 + MJPEG 编码」，瓶颈在 JPEG 的像素量上；
        #   窗口平时只有 ~420×517，全分辨率重编码纯属白烧（实测 888×1920 全分辨率
        #   重编码 54.8fps，缩到画布尺寸后 100+fps，端到端 26→50fps）。
        try:
            self._maybe_report_live_target()
        except Exception:
            pass
        # ★ P0-2（审核确认）：轮询必须放在**所有** early return 之前 ——
        #   scrcpy 跟随模式下下面会整段 return，而这时手机可能正在
        #   「切到原始投屏」「切到仅音频」，不轮询的话 mode/capture_video 就冻结了，
        #   用户点手机切了、电脑端毫无反应（现象1/问题A 的最大残留）。
        _now_poll = time.time()
        if _now_poll - self._last_status_poll > 1.0:
            self._last_status_poll = _now_poll
            threading.Thread(target=self._poll_status, daemon=True).start()
            threading.Thread(target=self._poll_main_status, daemon=True).start()
        if _now_poll - self._last_theme_poll > 2.0:
            self._last_theme_poll = _now_poll
            self._poll_theme()
            # #18：投屏窗口的用户设置（顶部状态栏开关）—— 同一节拍、只在 mtime 变时读
            self._poll_cfg()
        # ★ 2026-10-24（用户反馈"音频传输很卡"）：
        #   scrcpy 在跑时，本窗口的画面区被 scrcpy 完全覆盖，这里再每 8ms 解一帧
        #   自研画面纯属白烧 CPU —— 而音频播放/采集线程和 UI 线程抢的就是这些 CPU。
        #   所以 scrcpy 模式（且没回退）下直接跳过渲染与轮询，只保留跟随定时器。
        if getattr(self, "_scrcpy_following", False) and not getattr(self, "_selfbuilt", False):
            return
        snap = snapshot()

        # ⚠️ 窗口不可见（最小化/隐藏）时**完全不渲染**：只推进 last_seq，
        #   恢复可见的那一拍会自动补上最新一帧。后台逐帧解码缩放是纯浪费——
        #   对方电脑 CPU 更强却 <10fps，这条要优先排查（比如投屏时一直最小化窗口）。
        #   注意判断的是顶层窗口：self 是中央控件，isVisible() 只看显式 hide，
        #   最小化时仍返回 True，必须看顶层窗口的 isMinimized()。
        _win = self.window()
        # 只拦「最小化 / 显式隐藏」两种确定不渲染的情况；被别的窗口遮挡但自己可见，
        # 画面仍可能从边缘露出来，不能停。
        if (_win is not None and _win.isMinimized()) or not self.isVisible():
            if snap["seq"] != self.last_seq:
                self.last_seq = snap["seq"]
            return

        if snap["seq"] != self.last_seq:
            # ⚠️⚠️ 这里**不要加"跳过一帧"式的背压丢帧**（2026-10-10 加过，被用户实测否决：
            #   最高 30~40fps 掉到 ≤10fps，已全部删除）。原因：
            #     · tick() 在 UI 线程里**同步**跑 render()，Qt 定时器不会排队过期帧——
            #       "队列越积越深"这个前提根本不成立；
            #     · 手机产帧可能 >20Hz，每两拍渲一拍等于把帧率**腰斩**。
            #   显示端要做的是让 render() 本身更快，不是主动丢帧。
            self.last_seq = snap["seq"]
            # ⚠️ 必须按 `kind` 分流，不能"jpeg 非空就整帧"：瓦片包到达后
            #   SHARED["jpeg"] 仍留着上一张整帧（旧基线），只判非空会永远走整帧分支、
            #   增量永远不生效 —— 这正是"改完没效果"最容易踩的坑。
            if snap.get("kind") == "tiles" and snap.get("tiles") is not None:
                self.render_tiles(snap["tiles"])
            elif snap.get("jpeg") is not None:
                self.render(snap["jpeg"])

        # 录制按钮状态跟随服务端
        if self.rec_state != self._shown_rec_state:
            self._shown_rec_state = self.rec_state
            if self.rec_state:
                self.rec_btn.setText("■ 停止录制")
                self.rec_btn.setObjectName("liveStop")
            else:
                self.rec_btn.setText("● 开始录制")
                self.rec_btn.setObjectName("liveRec")
            self._restyle(self.rec_btn)

        self.update_bar(snap)

    @staticmethod
    def _restyle(w):
        """改完 objectName 要重刷一次 QSS 匹配（QSS 是按选择器匹配的）。"""
        try:
            w.style().unpolish(w)
            w.style().polish(w)
            w.update()
        except Exception:
            pass

    def _target_size(self, src_w, src_h):
        """按画面比例算出"显示尺寸"（原始尺寸 → 窗口可用区）。

        ⚠️ 必须**向下取整到偶对齐**（2026-10-18 修撕裂）：
           原来 `int(src_w * ratio)` 出来的尺寸和 QLabel 实际可用区的比例差
           百分之几（实测 425x920 vs 437x920，宽高比差 2.7%），QLabel 就会
           自己把 pixmap 再缩放一次去塞满控件 —— 每次重绘都做一次插值，
           画面边缘就是用户看到的「撕裂/发虚」。
           现在按可用区**比例精确裁**：短边铺满、长边四舍五入到最近偶对齐尺寸，
           使 pixmap 尺寸与可用区比例一致，QLabel 就只需 1:1 平铺，不再缩放。
        """
        avail_w = max(self.view.width(), 1)
        avail_h = max(self.view.height(), 1)
        r = min(avail_w / float(src_w), avail_h / float(src_h))
        w = int(round(src_w * r))
        h = int(round(src_h * r))
        # 夹到控件内，并做偶数对齐（Qt 贴图偶对齐更快，也避免 1px 抖动）
        w = max(min(w, avail_w) & ~1, 2)
        h = max(min(h, avail_h) & ~1, 2)
        return w, h

    def render(self, jpeg):
        """整帧 JPEG → 解码（缩到显示尺寸）+ 显示，并刷新贴图基线。

        ⚠️ 这条路径现在是"慢路径"（每帧一次全帧解码+缩放，720p ~17ms / 1080p ~25ms），
        正常情况下手机走增量，只有首帧、尺寸变化、或大幅变化时才落到这里 ——
        那正是它该贵的场合。日常小改动请走 render_tiles()。
        """
        t_dec = time.perf_counter()
        # ⚠️ 先从 JPEG 头拿**源尺寸**（Image.open 只读头，不解码）
        try:
            probe = Image.open(io.BytesIO(jpeg))
            src_w, src_h = probe.size
        except Exception:
            return

        if self.first_frame or (src_w, src_h) != self.frame_size:
            first = self.first_frame
            self.first_frame = False
            self._fit_window_to(src_w, src_h, first=first)
            # 打一条日志，方便自动化验证。
            # ⚠️ 必须走 _log() 不能直接 print：mirror_server 优先用 pythonw.exe 拉起本进程，
            #    那种情况下 sys.stdout **是 None**。而 render() 是 QTimer 槽函数，
            #    PyQt5 里槽函数抛异常会直接 abort 掉整个进程（tkinter 只是打印报错）——
            #    一个"想打条日志"的 print 会把投屏窗口整个搞没。
            if first:
                _log("[窗口] 已显示第一帧 %dx%d" % (src_w, src_h))
            else:
                _log("[窗口] 画面尺寸变化 %dx%d → %dx%d（手机横竖屏切换）" % (
                    self.frame_size[0], self.frame_size[1], src_w, src_h))

        vw, vh = self._target_size(src_w, src_h)
        img = self.assembler.build_full(jpeg, vw, vh)
        if img is None:
            return

        self._show(img)
        self.frame_size = (src_w, src_h)      # 源尺寸（不是缩放后的）
        self.frame_kb = len(jpeg) / 1024.0
        self.ms_assemble = 0.0
        self._last_resize = "整帧draft"
        dt = (time.perf_counter() - t_dec) * 1000.0
        self.render_ms = dt if self.render_ms is None else (self.render_ms * 0.8 + dt * 0.2)

    def render_tiles(self, tiles):
        """增量包 → 窗口侧贴图 + 显示（方案 A 的核心路径）。

        `tiles` = (header_str, body_bytes)。服务端不合成、不重编码，
        这里只做：解码变化的几块小图（并缩到显示尺寸）→ 贴到缩尺基线上 → 显示。
        实测 720p 4.0ms / 1080p 5.2ms（含 tobytes），是整帧路径的 1/5。

        ⚠️⚠️ **当前是死代码，请勿删除**（2026-10-18 复核确认）。

        调用点只有 tick() 里 `snap["kind"] == "tiles"` 那一支，而 kind 由
        服务端 /stream 写：/upload 的瓦片分支确实会调 `_update_live_tiles()`
        把 `_live_is_tiles` 置 True（mirror_server.py:540）。**但是**
        H.264 路径（2026-10-18 起的默认路径）走的是 X-H264 分支，
        它在同一把锁里把 `_live_is_tiles` 又写回 False
        （mirror_server.py:1905），所以只要手机端 `use_h264` 为 true，
        这条分支永远进不来 —— 这就是 AGENTS.md「H.264 路径下窗口每帧走整帧
        JPEG，render_tiles() 只在手机端 JPEG 增量路径才会被触发」的含义。

        保留原因：手机端 `use_h264` 是**可关的**（设置页开关，个别机型
        编码器异常时要关）。关掉后手机走回 ImageReader/JPEG + 瓦片差分，
        这条路径就是主路径，删了窗口直接不显示。

        如果哪天 H.264 成为唯一路径，再连 `_TileAssembler` / `feed_tiles()`
        / `parse_mpjpeg()` 的瓦片分支一起删，不要只删本函数。
        """
        t_all = time.perf_counter()
        header, body = tiles
        t0 = time.perf_counter()
        img = self.assembler.feed_tiles(header, body)
        self.ms_assemble = (time.perf_counter() - t0) * 1000.0
        if img is None:
            # 基线不可用（刚打开/窗口被缩放/切了画质）→ 这一包贴不了。
            # ⚠️ 必须**主动**向服务端要一张整帧：增量模式下手机不会自发发整帧，
            #    光等着画面会永久卡住（这是方案 A 最容易漏的一环）。
            #    限流：最多每 0.5s 请求一次，避免窗口持续不可用时把 409 打爆。
            now = time.time()
            if now - self._last_full_req > 0.5:
                self._last_full_req = now
                threading.Thread(target=self._request_full_frame,
                                 daemon=True).start()
            return

        self._show(img)
        self.frame_kb = len(body) / 1024.0
        self._last_resize = "增量贴图"
        dt = (time.perf_counter() - t_all) * 1000.0
        self.render_ms = dt if self.render_ms is None else (self.render_ms * 0.8 + dt * 0.2)

    def _request_full_frame(self):
        """向 5423 服务请求一张整帧（基线作废时用，见 render_tiles 的说明）。"""
        try:
            requests.post(BASE + "/request_full", timeout=(2, 3), headers=AUTH_HDR)
        except Exception:
            pass

    def _show(self, img):
        """把已经缩到显示尺寸的 PIL 图交给 QLabel（不再缩放）。"""
        self.photo = _pil_to_pixmap(img)
        self.view.set_pixmap(self.photo)
        self.shown += 1
        self.blank_since = time.time()

        span = time.time() - self.fps_win_start
        if span >= 1.0:
            self.fps = self.shown / span
            self.shown = 0
            self.fps_win_start = time.time()

    def _canonical_canvas(self):
        """**标准画布尺寸**（宽, 高）—— 两种"带画面"模式共用同一口径（2026-10-26 用户 #6）。

        来源与 `_fit_window_to()` 同一套算数（可用区高 × `CANVAS_H_OF_AVAIL`，再按视频比例
        定宽、宽度不足 200 时按宽回算高）。单独抽出来是给 `_spawn_scrcpy()` 用的：
        启动时就把 `--window-width/--window-height` 给 scrcpy，让它**一开始就是这个尺寸**，
        不要先按自己的"屏高 90%"定尺寸、再被我们 SetWindowPos 摆一次（那正是
        "scrcpy 模式的窗口还大"的来源）。拿不到比例时返回 (0, 0) → 调用方不加这两个参数。
        """
        aspect = None
        wh = self._video_wh()
        if wh:
            v_short, v_long = wh
            aspect = (v_long / float(v_short)) if self._video_is_landscape() \
                else (v_short / float(v_long))
        if not aspect:
            try:
                fw, fh = getattr(self, "frame_size", (0, 0))
                if fw and fh:
                    aspect = float(fw) / float(fh)
            except Exception:
                aspect = None
        if not aspect or aspect <= 0:
            aspect = 1080.0 / 2340.0            # 兜底：竖屏手机 1080x2340（19.5:9）
        try:
            geo = QGuiApplication.primaryScreen().availableGeometry()
            avail_h = int(geo.height())
            frame_w, frame_h = self._frame_extra()
            chrome_h = self._chrome_height()
            max_client_h = max(avail_h - max(int(frame_h), 0), 160)
            cap_h = int(max_client_h * self.CANVAS_H_OF_AVAIL)
            cap_h = max(min(cap_h, max(int((max_client_h - chrome_h) * 0.98), 120)), 120)
            h = cap_h
            w = int(round(h * aspect))
            if w < 200:
                w = 200
                h = int(round(w / aspect))
            return (int(w), int(h))
        except Exception:
            return (0, 0)

    def _fit_window_to(self, fw, fh, first=False, force=False):
        """按画面比例调整窗口：竖屏→窄高窗，横屏→宽窗。

        ⚠️⚠️ 2026-10-19 修两处用户反馈：
          1) 「切换画质/切换横竖屏后窗口又回到了原位置」
             旧实现每次都把 x,y 重算成固定值（sw-w-40 / 垂直居中），
             于是任何一次尺寸变化都会把窗口**搬回**那个默认角落。
             现在：**只在首帧定位**；之后调整尺寸一律保持当前左上角，
             只在窗口被顶出屏幕外时才拉回来。
          2) 「有概率窗口乱闪（横竖屏疯狂切换）」
             旧实现在**任何**尺寸变化时都重设几何。手机端旋转/重建过程中
             会短暂送出几种相近尺寸，窗口就跟着反复变形。
             现在：宽高比变化小于 [_FIT_ASPECT_EPS] 时**完全不动窗口**
             （画面由 MirrorView 自己缩放填充，视觉上无差异）。
        """
        if fw <= 0 or fh <= 0:
            return
        ratio = fw / float(fh)
        # 宽高比几乎没变 → 不折腾窗口（抗抖动，避免"乱闪"）
        # force=True：chrome 显隐改变了可用客户区高度，宽高比没变也必须重算一次，
        # 否则会留下 87px 的黑边（P1-5）。
        if (not first) and (not force) and self._fitted_ratio is not None:
            if abs(ratio - self._fitted_ratio) / max(self._fitted_ratio, 1e-6) < self._FIT_ASPECT_EPS:
                self._fitted_ratio = ratio
                return
        self._fitted_ratio = ratio

        geo = QGuiApplication.primaryScreen().availableGeometry()
        avail_w, avail_h = int(geo.width()), int(geo.height())
        # ★ #0（2026-10-25 修）：`setGeometry()` 设的是**客户区**，而
        #   `availableGeometry()` 给的是**外层**可用区 —— 真机上差一个标题栏+边框
        #   （实测 32~39px）。老代码把 0.88×可用高 当画布高、再 +CHROME_H(87) 得到
        #   客户区 727（可用高才 728），再加边框就是 760~766 → 底栏 61px 被屏幕
        #   切掉一大半（用户："窗口太长屏幕显示不下"）。
        frame_w, frame_h = self._frame_extra()
        chrome_h = self._chrome_height()
        max_client_h = max(avail_h - frame_h, 160)
        max_client_w = max(avail_w - frame_w, 120)
        # 画布可用高 = 客户区高 − 上下两栏；再留 2% 呼吸（贴边时底栏容易被任务栏/边框吃掉）
        max_canvas_h = max(int((max_client_h - chrome_h) * 0.98), 120)
        # ★ #1（2026-10-26 用户："scrcpy 下的手机屏幕依然有点高，再让窗口等比例矮一些"）
        #   上面那个 0.98 会让画布**用满**屏高：用户这块屏是 1366x768（扣任务栏后
        #   可用高 728），画布 ≈602、窗口外层 ≈715 → 几乎顶天立地，看着"太高"。
        #   这里再压一道与屏高挂钩的上限（同时按比例收窄，画面比例不变、四边无黑边）。
        #   0.70 → 画布 ≈488、窗口 ≈570（约 78% 屏高）。**想更矮就调小这个数**
        #   （0.62 ≈432）；想回到"几乎占满"就改成 1.0（等价于旧行为）。
        _cap_h = max(int(max_client_h * self.CANVAS_H_OF_AVAIL), 120)
        max_canvas_h = max(min(max_canvas_h, _cap_h), 120)
        target_h = min(max_canvas_h, 1000)
        max_w = int(max_client_w * 0.6)
        target_w = int(round(target_h * fw / float(fh)))
        if target_w > max_w:                 # 横屏：受屏幕宽度限制，按宽度反算高度
            target_w = max_w
            target_h = max(int(round(target_w * fh / float(fw))), 200)
        # 宽度下限（防止极扁的画布算出几像素宽）。原来写 240 —— 但 240 也是**窗口**
        # 的最小宽度，竖屏 1440p 档画布高 488 时理论宽只有 226，被抬到 240 就**破了比例**
        # （画布 240x488 = 0.492 vs 视频 0.461 → 左右各留 9px 黑边，再被"空隙检测"误判）。
        # 现在：下限 200，且宽被抬高时**高度跟着重算**，比例始终精确（见下一行）。
        target_w = max(target_w, 200)
        target_h = int(round(target_w * fh / float(fw)))
        # chrome 按**当前真实可见**的两栏算（#18 关掉顶栏时是 61，不再是常量 87）
        target_h = target_h + chrome_h
        target_h = min(target_h, max_client_h)   # 再夹一次：客户区绝不能比可用区还高

        if first or not self.isVisible():
            # 首帧：放到右侧、垂直居中（老行为）
            x = geo.left() + max(avail_w - target_w - 40, 0)
            y = geo.top() + max((max_client_h - target_h) // 2, 0)
        else:
            # 后续：**保持用户当前的位置**，别把窗口搬走
            cur = self.geometry()
            x, y = cur.x(), cur.y()
        # 统一夹进屏幕：**外层**（客户区 + 边框）必须完整落在可用区内
        x = min(max(x, geo.left()),
                max(geo.left() + avail_w - frame_w - target_w, geo.left()))
        y = min(max(y, geo.top()),
                max(geo.top() + max_client_h - target_h, geo.top()))
        self.setGeometry(QRect(x, y, target_w, target_h))
        # 兜底自纠：高 DPI 下真机边框可能比兜底值更大 → 外层真的越界就再压一点高度。
        try:
            _fh = self.frameGeometry().height() - self.geometry().height()
            _over = (y + target_h + max(int(_fh), frame_h)) - (geo.top() + avail_h)
            if _over > 0:
                target_h = max(target_h - _over, chrome_h + 120)
                self.setGeometry(QRect(x, y, target_w, target_h))
        except Exception:
            pass

    def update_bar(self, snap):
        parts = []
        if self.frame_size[0]:
            parts.append("%dx%d" % self.frame_size)
            parts.append("%.1f fps" % self.fps)
            parts.append("%.1f KB" % self.frame_kb)
            # 每帧耗时（解码/贴图 + 缩放显示）—— 卡顿时一眼看出是不是卡在这
            if self.render_ms is not None:
                parts.append("渲染%.1fms" % self.render_ms)
            # 增量模式下顺带标出"贴图耗时"，方便区分瓶颈在贴图还是缩放
            if self.ms_assemble:
                parts.append("贴图%.1fms" % self.ms_assemble)

        ok_c = self._c("success", "#00e676")
        bad_c = self._c("danger", "#ff5252")
        dim_c = self._c("text_dim", "#8a8a8a")

        age = time.time() - self.blank_since if self.frame_size[0] else None
        if not snap["connected"]:
            # 带上具体原因：以前只写"PC 服务未连接"，看不出是 401 还是连接被拒
            err = (snap.get("error") or "").strip()
            status = f"PC 服务未连接（{err}）" if err else "PC 服务未连接"
            color = bad_c
        elif self.frame_size[0] == 0:
            status, color = "等待手机画面...", dim_c
        elif age is not None and age > 2.0:
            status, color = "画面静止", dim_c
        else:
            status, color = "接收中", ok_c

        # #11：投屏模式变了要重算底部声音文案（仅画面模式播不了声音，文案不一样）
        try:
            if self._mirror_mode != getattr(self, "_shown_mirror_mode", None):
                self._shown_mirror_mode = self._mirror_mode
                self._audio_state(getattr(self, "_last_audio_state", ""))
        except Exception:
            pass

        text = "  ".join(parts + [status])
        if self.rec_state and not self.ctrl_ready and self.frame_size[0]:
            text += "  ｜反向控制未就绪(手机开无障碍)"
        text += "  [键盘:%s]" % ("开" if self._kb_enabled else "关")
        if time.time() < self._toast[1]:          # 临时提示优先显示
            text = self._toast[0]
        self.bar.setText(text)
        self.bar.setStyleSheet("font-family: Consolas, monospace; color: %s;" % color)
        # 标题只留两句有用的：手机当前状态 + 画面分辨率
        if not snap["connected"] or self.frame_size[0] == 0:
            state = "锁屏" if self.phone_locked else "无信号"
        else:
            state = "锁屏" if self.phone_locked else "正常"
        reso = "%dx%d" % self.frame_size if self.frame_size[0] else ""
        self.setWindowTitle(" · ".join([s for s in ("PhoneHub 手机屏幕", state, reso) if s]))


def _init_qt_app():
    """建 QApplication 并套上主程序那套调色板。

    关键点：主题不在本进程里选，而是从 `~/PhoneHub/data/theme.json` 读
    （palette.current_name() 首次调用就会读）——主程序切主题写的就是这个文件，
    两边因此天然一致。QSS + QPalette 一起套，缺 QPalette 的话交替行底色
    之类仍走系统浅色（见 palette.build_palette 的说明）。
    """
    # Qt 在 Windows 上从 Qt5Core.dll 的位置推导插件目录时走 ANSI 8 位路径，
    # 安装路径含非 ASCII 就推不出来。直接用本文件内的实现（main.py 只是壳）。
    _fix_qt_plugin_path()
    _install_crash_logger()

    palette = _load_palette()
    app = QApplication.instance() or QApplication(sys.argv)
    app.setApplicationName("PhoneHub")
    app.setOrganizationName("PhoneHub")
    app.setFont(QFont("Microsoft YaHei UI", 9))
    # 图标 + 任务栏身份：本进程独立于主程序，得自己设（否则任务栏归到 python.exe）
    try:
        from styles import app_icon, set_windows_app_id
        set_windows_app_id()
        _ic = app_icon()
        if _ic is not None:
            app.setWindowIcon(_ic)
    except Exception:
        pass
    palette.apply(app)
    return app


if __name__ == "__main__":
    # 画面窗口是「显示 + 音频回放」进程，延迟最敏感、体量又小 ——
    # 提到 ABOVE_NORMAL，CPU 被别的程序占满时优先保住它（见 win_priority 的说明）。
    win_priority.boost_process_priority()
    _log("[启动] %s" % win_priority.describe())
    _log("[启动] 开始初始化 Qt …")
    _app = _init_qt_app()
    _log("[启动] QApplication 就绪，开始构造窗口 …")
    _w = LiveWindow()
    _log("[启动] 窗口对象已创建，进入 run() …")
    _w.run()