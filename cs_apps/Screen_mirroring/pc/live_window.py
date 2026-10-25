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

import sys as _sys, os as _os
# ⚠️ 独立运行支持（2026-10-22）：
#   本文件是「投屏测试专用电脑端」的窗口，同步自 PhoneHub desktop/live_window.py。
#   它依赖主项目的 styles / toolpaths / nowin，这里把 desktop 挂进 sys.path。
_here = _os.path.dirname(_os.path.abspath(__file__))
_cand = _os.path.join(_os.path.dirname(_os.path.dirname(_os.path.dirname(_here))), "desktop")
if not _os.path.isdir(_cand):
    _cand = r"F:\PhoneHub\desktop"
if _os.path.isdir(_cand) and _cand not in _sys.path:
    _sys.path.insert(0, _cand)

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

# PhoneHub 输入法的组件名（adb `ime` 命令用这个 id）
PHONE_IME_ID = "com.phonehub/.PhoneHubIME"

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else int(
    os.environ.get("PHONEHUB_MIRROR_PORT", "5423"))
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
                img = img.resize((view_w, view_h), Image.BOX)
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
        # 降采样 FIR 的跨块状态（余数 + 尾巴）。见 _downsample 的说明。
        self._dsm_state = {"carry_l": np.zeros(0, dtype=np.float32),
                           "carry_r": np.zeros(0, dtype=np.float32),
                           "ok": False}

    # ── 对外 ──
    def start(self):
        if self.running or sd is None:
            return
        self.stream_rate = self._query_rate()
        with self.lock:
            self.wpos = 0; self.filled = 0
            self.primed = False; self._in_gap = True; self._fade = 0
            self._carry = b""; self.got_bytes = 0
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
        """每 5s 同步一次手机端采样率（用户中途改音质档位时能跟上）。

        ⚠️ 采样率变了必须**清空缓冲**（2026-10-07 修）：
        缓冲里已经躺着按旧倍率降采样过的样本，倍率一变那些样本的时长就不对了，
        播放出来就是破音。所以这里清空 + 取消 primed，让它重新预填充 ——
        听感是一小段静音，但**不会破音**，这个取舍是对的。
        """
        while self.running:
            for _ in range(50):
                if not self.running:
                    return
                time.sleep(0.1)
            if not self.running:
                return
            try:
                st = requests.get(self.base + "/status", timeout=3, headers=AUTH_HDR).json()
                r = int((st.get("audio") or {}).get("rate") or 48000)
                if 8000 <= r <= 192000 and r != self.stream_rate:
                    self.stream_rate = r
                    self._on_rate_changed()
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
                    self.report("音频流中断: %s" % type(e).__name__)
            if self.running:
                self.report("重连中…")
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
        """
        sr = self.stream_rate
        n = len(l)
        if n == 0:
            return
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


from PyQt5.QtCore import Qt, QTimer, pyqtSignal, QRect   # noqa: E402
from PyQt5.QtGui import QFont, QGuiApplication            # noqa: E402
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
        self.setMinimumSize(240, 120)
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
        self.setMinimumSize(240, self.CHROME_H + 180)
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

        # 标题栏行：状态文字（左）+ 📌 置顶开关（右，点击切换，永久置顶/取消）
        # 系统标题栏没法往上面加按钮，所以放在紧贴标题栏下面的状态条里
        bar_row = QFrame()
        bar_row.setObjectName("liveBar")
        bar_row.setFixedHeight(26)
        bar_lay = QHBoxLayout(bar_row)
        bar_lay.setContentsMargins(8, 0, 0, 0)
        bar_lay.setSpacing(0)
        self.bar = QLabel("正在连接...")
        self.bar.setObjectName("liveBarText")
        self.bar.setStyleSheet("font-family: Consolas, monospace;")
        bar_lay.addWidget(self.bar, 1)
        self.pin_btn = _FlatButton("📌 置顶", self.toggle_topmost)
        self.pin_btn.setObjectName("liveFlat")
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

        # 底部两行：上行=试听开关 + 录制开关；下行=两点滑动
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
        self.audio_btn = _Button(
            "🔊 声音:关" if sd is not None else "声音不可用(缺 sounddevice)",
            self.toggle_audio)
        self.audio_btn.setObjectName("liveAccent")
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
        # 投屏B：scrcpy -m 1080 --video-codec=h265，窗口被收养进本窗口
        self.scrcpy_btn = _Button("投屏B · scrcpy H.265", self.toggle_scrcpy)
        row2.addWidget(self.scrcpy_btn, 0)
        # 贴条模式的「置顶」按钮（2026-10-22：贴左侧后，全屏时靠它保持可见）
        # ⌨ 键盘输入（2026-10-23 用户要求）：
        # scrcpy 本身就把物理键盘映射进手机，但前提是 **scrcpy 窗口拿到焦点**。
        # 竖条是独立窗口，点它一下焦点就跑竖条上来了，打字全被吞掉。
        # 所以给一个按钮：点它 → 把 scrcpy 窗口提到前台并还原（若被最小化）→ 直接开打。
        # ⌨ 键盘：把焦点交给**本窗口**，之后按键走原有的实体键盘转发
        # （keyPressEvent → _main_cmd("key") → 手机 performKeyInput）。
        # 注意不是把焦点给 scrcpy —— scrcpy 已经被 --keyboard=disabled 关掉键盘了。
        self.kbd_btn = _Button("⌨ 键盘", self.focus_keyboard)
        self.kbd_btn.setObjectName("liveFlat")
        self.pin_stick_btn = _Button("📌 置顶", self.toggle_pin_stick)
        row2.addWidget(self.pin_stick_btn, 0)
        root.addWidget(bottom, 0)
        # 存一下：投屏B 时要把它单独留着，其余隐藏（2026-10-22 用户要求
        # 「把原来的 pyqt5 窗口下面那些组件也弄到 scrcpy 的窗口上」）
        self.bottom_bar = bottom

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
        threading.Thread(target=self._probe_and_spawn, daemon=True,
                         name="scrcpy-probe").start()

    def _probe_and_spawn(self):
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
        exe = self._scrcpy_exe()
        if not exe:
            self._show_now("没找到 scrcpy.exe")
            return
        args = [
            exe, "-s", serial,
            "-m", "1080",                       # 最大边长 1080
            "--video-codec=h265",               # 用户指定 H.265
            "--no-audio",                       # Android 10 上 scrcpy 给不了音频
            # ★ 2026-10-23（解决高负载下延迟无上限）：
            #   scrcpy 来不及渲染会丢帧，但**编码器和 TCP 发送缓冲不会丢** ——
            #   码率一高，WiFi 上行堵住，延迟就只增不减堆到 10 秒以上。
            #   码率封顶 + 限制帧率，才能让排队有上界（画质几乎看不出区别）。
            "--max-fps=60",
            "-b", "8M",
            # ★★ 2026-10-23：键盘**一律交给本程序自己转发**，scrcpy 不接管。
            #   --keyboard=sdk 会让 Android 认为接了物理键盘 → 手机软键盘 +
            #   键盘切换器里那条一起消失（用户实测反馈）。
            #   本窗口有「实体键盘转发」（keyPressEvent + _KB_KEYMAP）：
            #     按键 → _main_cmd("key") → 58627 → 手机 performKeyInput。
            "--keyboard=disabled",
            # ★ 2026-10-24（用户再定案）：scrcpy 显示窗口**去掉标题栏**，跟随本窗口
            "--window-borderless",
            # 只为「能找到它的窗口」加标题，**不影响渲染/画质**
            "--window-title=" + self.SCRCPY_TITLE,
        ]
        try:
            self._scrcpy_proc = subprocess.Popen(args)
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
            self.scrcpy_btn.setText("■ 关闭投屏B")
            self.swipe_btn.setVisible(False)   # 两点滑动属于自研画面链路，scrcpy 下没有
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
        if not hasattr(self, "_follow_timer"):
            self._follow_timer = QTimer(self)
            self._follow_timer.timeout.connect(self._follow_scrcpy)
        self._follow_timer.start(5)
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

    def focus_keyboard(self):
        """把键盘焦点交给本窗口，之后直接打字即可（走原有 keyPressEvent 转发）。

        为什么不是交给 scrcpy：scrcpy 用 --keyboard=disabled 启动，键盘由我们自己转发
        （_KB_KEYMAP → _main_cmd("key") → 手机 performKeyInput），这样手机的软键盘和
        键盘切换器都不会被顶掉。
        """
        try:
            self.raise_()
            self.activateWindow()
            self.setFocus(Qt.OtherFocusReason)
            self._set_kb_enabled(True)
            self.toast_msg.emit("键盘已就绪：直接打字会转发到手机", 4.0)
        except Exception as e:
            try:
                self.toast_msg.emit("切键盘失败: %s" % e, 3.0)
            except Exception:
                pass

    def focus_scrcpy(self):
        """把键盘焦点交给 scrcpy 窗口（键盘/中文输入法就能直接打进手机）。

        为什么要这个按钮：竖条是独立窗口，点它会把焦点抢过来，之后打字全落在竖条上，
        手机完全收不到。scrcpy 本身支持物理键盘映射 + Android 输入法，只要窗口有焦点就行。
        """
        proc = getattr(self, "_scrcpy_proc", None)
        if proc is None or proc.poll() is not None:
            self.toast_msg.emit("投屏B 没在跑，先点「投屏B」", 3.0)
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
        """贴条「置顶」开关：置顶后 scrcpy 全屏时也一直显示。"""
        self._pin_on = not getattr(self, "_pin_on", False)
        try:
            # 2026-10-23：贴条状态下 setWindowFlag 会把 Tool/Frameless 一起冲掉，
            # 任务栏图标就又回来了。所以贴条时整组标志重设一遍。
            if getattr(self, "_scrcpy_docked", False):
                on_top = Qt.WindowStaysOnTopHint if self._pin_on else Qt.Widget
                self.setWindowFlags(Qt.FramelessWindowHint | Qt.Tool | on_top)
            else:
                self.setWindowFlag(Qt.WindowStaysOnTopHint, self._pin_on)
            self.show()          # 改 window flag 后必须重新 show 才生效
        except Exception:
            pass
        try:
            self.pin_stick_btn.setText("📌 已置顶" if self._pin_on else "📌 置顶")
        except Exception:
            pass

    #: 贴条用的竖排按钮列表（顺序即显示顺序）
    def _build_stick_panel(self):
        """把底部按钮改成**竖排**，用于贴左侧的窄条。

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
        btns = [getattr(self, n, None) for n in
                ("audio_btn", "rec_btn", "kbd_btn", "ctrl_btn", "swipe_btn",
                 "pin_stick_btn")]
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
        """退出投屏B：把按钮搬回原来的两排横排。"""
        panel = getattr(self, "_stick_panel", None)
        if panel is None:
            return
        back1 = [getattr(self, n, None) for n in ("audio_btn", "rec_btn")]
        back2 = [getattr(self, n, None) for n in
                 ("ctrl_btn", "swipe_btn", "scrcpy_btn", "pin_stick_btn")]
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

        为什么这么做（2026-10-22 用户要求）：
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
        """不做任何嵌入 —— 投屏B 直接用 scrcpy 自己的窗口（2026-10-22 用户要求）。

        历史教训（同一天连续踩了两次）：
          · SetParent 成子窗口 → SDL2/GL 表面停止绘制 → **纯黑**；
          · 改成 owner + 位置跟随 → 拖窗口时明显**不跟手**，清晰度也受影响。
        结论：**不要碰 scrcpy 的窗口**。它原生渲染就是最优解。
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
        self.setGeometry(int(want_cx) - int(fx), int(want_cy) - int(fy),
                         max(int(want_cw), 1), max(int(want_ch), 1))

    def _sync_scrcpy_to_shell(self, u, hwnd):
        """**本窗口驱动**：把 scrcpy 窗口摆到本窗口画布区的屏幕矩形上。"""
        view_tl = self.view.mapToGlobal(self.view.rect().topLeft())
        x, y = int(view_tl.x()), int(view_tl.y())
        w, h = int(self.view.width()), int(self.view.height())
        if w < 40 or h < 40:          # 还没完成布局，别拿假尺寸去摆人家
            return
        # ⚠️ 用 SetWindowPos 直接设**外层矩形**：Qt 的 setGeometry 换算会差一个边框，
        #    和 GetWindowRect 比就永远"对不齐"（之前踩过）。
        SWP_NOZORDER, SWP_NOACTIVATE = 0x0004, 0x0010
        u.SetWindowPos(int(hwnd), None, x, y, w, h,
                       SWP_NOZORDER | SWP_NOACTIVATE)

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
        不再每 5ms 无脑 SetWindowPos（那会让 SDL 窗口反复处理 WM_WINDOWPOSCHANGED → 卡）。
        """
        proc = getattr(self, "_scrcpy_proc", None)
        if proc is None:
            return
        if proc.poll() is not None:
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
        try:
            import ctypes
            from ctypes import wintypes
            u = ctypes.windll.user32
            u.FindWindowW.restype = wintypes.HWND
            hwnd = u.FindWindowW(None, self.SCRCPY_TITLE)
            if not hwnd:
                return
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
                try:
                    self._sync_scrcpy_to_shell(u, hwnd)
                except Exception:
                    pass
                self._sync_last_shell = self._win_rect(int(self.winId()))
                self._sync_last_scrcpy = self._scrcpy_rect(hwnd)
                self._last_sync_src = "shell"
                _log("[投屏B] scrcpy 窗口已接管：首次由本窗口定尺寸，之后双向跟随")
            # scrcpy 被最小化 → 本窗口跟着藏（恢复可见后自动补对齐）
            if bool(u.IsIconic(int(hwnd))):
                if self.isVisible():
                    self.setVisible(False)
                return
            rc_sw = self._scrcpy_rect(hwnd)
            if not rc_sw:
                return
            if rc_sw[2] < 40 or rc_sw[3] < 40:
                return
            if not self.isVisible():
                self.setVisible(True)
            self_hwnd = int(self.winId())
            # 本窗口被最小化时别参与：最小化后 GetWindowRect 是 (-32000,-32000) 的假值
            if bool(u.IsIconic(self_hwnd)):
                return
            rc_sh = self._win_rect(self_hwnd)
            if not rc_sh:
                return

            drv = self._decide_sync_src(rc_sh, rc_sw)
            if drv is None:
                # 两边都没动 → 只补 owner，收工
                self._rearm_owner(hwnd)
                return

            if drv == "shell":
                self._sync_scrcpy_to_shell(u, hwnd)
            else:
                self._sync_shell_to_scrcpy(rc_sw)
            self._last_sync_src = drv
            # ⚠️ 防回环的收尾：把刚刚程序改出来的**实际矩形**记成新基准。
            self._sync_last_shell = self._win_rect(self_hwnd)
            self._sync_last_scrcpy = self._scrcpy_rect(hwnd)
            self._rearm_owner(hwnd)
        except Exception as e:
            if not getattr(self, "_follow_err_logged", False):
                self._follow_err_logged = True
                _log("[投屏B] 跟随失败: %r" % (e,))

    def _stop_scrcpy(self, quiet=False):
        """关掉投屏B：结束 scrcpy 进程，并**通知手机停止投屏**（用户 2026-10-24 要求双向）。

        注意：scrcpy 正常退出（用户关窗）也走这里，所以"电脑端停 → 手机停"自动成立。

        quiet=True：**不通知手机**停投屏，只把 scrcpy 收掉。
                   用于「手机改走原始投屏链路，画面改由手机采集」——
                   那条链路下手机必须继续投屏，发 mirror_stop 会把它掐掉。
        """
        if not quiet and (getattr(self, "_scrcpy_following", False)
                          or getattr(self, "_selfbuilt", False)):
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
                import ctypes
                ctypes.windll.user32.SetParent(hwnd, None)
            except Exception:
                pass
            self._scrcpy_hwnd = None
        try:
            if getattr(self, "_scrcpy_follow", None):
                self._scrcpy_follow.stop()
        except Exception:
            pass
        proc = getattr(self, "_scrcpy_proc", None)
        self._scrcpy_proc = None
        if proc is not None:
            try:
                proc.terminate()
                proc.wait(timeout=3)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass
        try:
            self._undock_from_scrcpy()
            # 由统一入口决定显示画面还是媒体面板（仅音频时必须是面板）
            self._show_chain_content("view")
            self.scrcpy_btn.setText("投屏B · scrcpy H.265")
        except Exception:
            pass
        # 双向跟随的基准清零：下次起 scrcpy 重新对齐（见 _follow_scrcpy）
        self._sync_last_shell = None
        self._sync_last_scrcpy = None
        self._last_sync_src = None

    def _c(self, key, default=None):
        try:
            return _c().get(key, default)
        except Exception:
            return default

    def showEvent(self, ev):
        super().showEvent(ev)
        # 系统标题栏不吃 QSS，必须单独走 DWM（深色主题下否则是白底黑字）。
        # 每次显示都重设一遍：主题可能在窗口隐藏期间被改过。
        try:
            apply_dark_title_bar(self)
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

    #: 顶部状态条 26 + 底部按钮栏 61 = 87（2026-10-25 实测）
    CHROME_H = 87

    def _chrome_visible(self):
        """chrome 是否真的占着空间（P1-4：_fit_window_to 据此决定要不要加高度）。"""
        try:
            return bool(self.top_bar_row.isVisible() and self.bottom_bar.isVisible())
        except Exception:
            return False

    def _ensure_chrome_visible(self):
        """确保顶部状态条 / 底部按钮栏**可见**，并按新的画布高度重算窗口。

        2026-10-25 用户第二次纠正（原话）：「我要的占满是占满除了顶部和底部栏的
        其余中间位置，而不是现在这样顶部底部栏都没了」——
        所以 chrome **永远保留**：scrcpy / 原始画面 / 仅音频的媒体面板
        都只占**中间画布区**，上下两栏一直在。
        原先那套"画面类形态一律把 chrome 收掉"的做法作废。
        """
        changed = False
        for n in ("top_bar_row", "bottom_bar"):
            w = getattr(self, n, None)
            try:
                if w is not None:
                    if not w.isVisible():
                        changed = True
                    w.setVisible(True)
            except Exception:
                pass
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
                # P0-3（审核确认）：scrcpy 模式下本窗口内容**必须是 view** ——
                # scrcpy 是无边框独立窗口，由 _sync_*_to_* 摆在 view 的画布区上，
                # _canvas_offsets() 也以 view 为基准。显示 scrcpy_host 会露出
                # 一整块 #000（黑块）+ 坐标源陈旧 → 窗口过高/摆错。
                self.scrcpy_host.setVisible(False)
                self.view.setVisible(True)
                self._ensure_chrome_visible()
            else:
                self.scrcpy_host.setVisible(False)
                self.view.setVisible(True)
                self._ensure_chrome_visible()
        except Exception:
            pass
    def _apply_media_panel(self, on):
        """仅音频时切到媒体控制面板，并**占满整个投屏窗口**（用户 2026-10-25 要求）。"""
        p = getattr(self, "media_panel", None)
        if p is None:
            _log("[媒体面板] 未创建，无法切换（on=%s）" % on)
            return
        if on == getattr(self, "_media_panel_on", None):
            return
        _log("[媒体面板] 切换 on=%s（mode=%s）" % (on, getattr(self, "_mirror_mode", "?")))
        self._media_panel_on = on
        try:
            p.setVisible(bool(on))
            self.view.setVisible(not on)
            self.scrcpy_host.setVisible(not on)
            if on:
                # 仅音频：面板只占中间画布区，上下两栏照旧留着
                self._ensure_chrome_visible()
                # 用户要求：切了仅音频就不该再有画面 → 把 scrcpy 停掉
                if getattr(self, "_scrcpy_proc", None) is not None:
                    try:
                        self._stop_scrcpy(quiet=True)
                        _log("[投屏B] 仅音频：已停止 scrcpy")
                    except Exception:
                        pass
            else:
                # 从仅音频切回来：把画面区**恢复显示**（否则 view 还藏着，一片黑）
                self._show_chain_content(
                    "scrcpy" if getattr(self, "_scrcpy_proc", None) is not None else "view")
        except Exception:
            pass
        if on:
            self._refresh_media_now_playing()

    def _refresh_media_now_playing(self):
        """从主程序 58627 取当前播放（含完整封面 base64）喂给面板。"""
        p = getattr(self, "media_panel", None)
        if p is None:
            return
        try:
            r = requests.get(MAIN_BASE + "/api/now_playing", timeout=2, headers=AUTH_HDR)
            info = r.json() if r.status_code == 200 else {}
        except Exception:
            info = {}
        try:
            p.set_now_playing(info or {}, )
        except Exception:
            pass

    def _poll_status(self):
        try:
            d = requests.get(BASE + "/status", timeout=3, headers=AUTH_HDR).json()
            self.ctrl_ready = bool((d.get("live") or {}).get("ctrl"))
            self.rec_state = bool(d.get("recording"))
            self._mirror_mode = str(d.get("mirror_mode", "0"))
            _nowdiag = time.monotonic()
            if _nowdiag - getattr(self, "_diag_ts", 0.0) > 10.0:
                self._diag_ts = _nowdiag
                _log("[诊断] mode=%s capture_video=%s panel=%s scrcpy=%s view可见=%s"
                     % (self._mirror_mode, d.get("capture_video"),
                        "有" if getattr(self, "media_panel", None) else "无",
                        "跑" if getattr(self, "_scrcpy_proc", None) else "停",
                        self.view.isVisible()))
            # 仅音频(mode=1) → 显示媒体控制面板，隐藏两块画面区
            try:
                self._apply_media_panel(self._mirror_mode == "1")
                if self._mirror_mode == "1":
                    self._refresh_media_now_playing()  # 每秒刷一次曲目/封面
            except Exception:
                pass
            # ★ 2026-10-24（用户要求）：链路切到 scrcpy 时，scrcpy 必须跟着起来 ——
            #   否则"原始投屏中开 scrcpy"会切过去了但没有画面来源。
            #   防误启：用户主动关掉 scrcpy 时 _scrcpy_user_closed=True，此处不再拉起；
            #   链路一旦回到原始（capture_video=True）就复位该标记。
            try:
                cv = getattr(self, "_capture_video", None)
                if cv is True:
                    self._scrcpy_user_closed = False
                elif cv is False and getattr(self, "_scrcpy_proc", None) is None \
                        and not getattr(self, "_selfbuilt", False) \
                        and not getattr(self, "_scrcpy_user_closed", False) \
                        and self._mirror_mode in ("0", "2"):
                    _log("[投屏B] 链路切到 scrcpy，自动拉起")
                    self._start_scrcpy()
            except Exception:
                pass
            # ★ 问题A（2026-10-24）：手机当前**链路**（true=原始投屏 / false=scrcpy）。
            #   这里只记录（本函数跑在后台线程，**不能**碰控件）；
            #   真正的动作在 UI 线程 tick() → _check_chain_switch()。
            #   用「连续 2 次轮询都是 True」做防抖 —— 注意计数**在这里**按轮询累加，
            #   不能在 tick() 里按 8ms 累加（那样一个采样就够 2 次，等于没防抖）。
            _cv = d.get("capture_video")
            self._capture_video = None if _cv is None else bool(_cv)
            if self._capture_video is True:
                self._cv_true_hits = getattr(self, "_cv_true_hits", 0) + 1
            else:
                self._cv_true_hits = 0
            session = bool(d.get("session"))
            # 键盘转发启用条件（用户要求）：投屏进行中 且 模式为 音视频(0)/仅画面(2)。
            # 仅音频(1)没有画面、通常没有输入场景，不启用。
            # 「焦点在投屏窗口」由 Qt 的 keyPressEvent 天然满足（无全局钩子）。
            # 2026-10-23：贴条（投屏B）期间也必须开键盘转发 ——
            # 画面在 scrcpy 那扇窗口里，键盘是我们自己转发的（scrcpy --keyboard=disabled）。
            kb_on = bool(session and self._mirror_mode in ("0", "2"))
            if getattr(self, "_scrcpy_docked", False) or getattr(self, "_scrcpy_following", False):
                kb_on = True
            self._set_kb_enabled(kb_on)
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
        """默认贴在屏幕右侧，像个立在旁边的手机"""
        geo = QGuiApplication.primaryScreen().availableGeometry()
        sw, sh = geo.width(), geo.height()
        w, h = 420, min(920, int(sh * 0.88))
        self.setGeometry(QRect(max(sw - w - 40, 0), max((sh - h) // 2, 0), w, h))

    def toggle_topmost(self):
        """📌 置顶开关：点击永久置顶，再次点击取消（t 快捷键同走这里）。"""
        self._topmost = not self._topmost
        self.setWindowFlag(Qt.WindowStaysOnTopHint, self._topmost)
        # setWindowFlag 会把窗口隐藏掉（Qt 内部重建 native handle），必须重新 show
        self.show()
        self.raise_()
        self.pin_btn.setText("📌 已置顶" if self._topmost else "📌 置顶")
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
        """音频状态落地（信号在主线程触发，可直接改控件）。"""
        try:
            self.audio_btn.setText("🔊 声音:" + txt)
        except Exception:
            pass

    def close(self):
        global RUNNING
        RUNNING = False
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
        # ★ 问题A（2026-10-24）：链路检查必须放在**最前面** ——
        #   下面的「scrcpy 跟随模式跳过渲染」会整段 return，
        #   而"手机改走原始投屏 → 收掉 scrcpy 显示画面区"正是发生在这个状态下。
        self._check_chain_switch()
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
        sh, sw = geo.height(), geo.width()
        max_h = min(int(sh * 0.88), 1000)
        max_w = int(sw * 0.6)
        target_h = max_h
        target_w = int(target_h * fw / float(fh)) + 2
        if target_w > max_w:                 # 横屏：受屏幕宽度限制，按宽度反算高度
            target_w = max_w
            target_h = max(int(target_w * fh / float(fw)), 200)
        target_w = max(target_w, 240)
        # P1-4（审核确认）：原写死 +46 跟真实 chrome 高度（87）不符，会多算/少算黑边。
        # 现在按 _chrome_visible() 加真实值 —— 2026-10-25 二次纠正后 chrome 恒可见 → 恒 +87。
        target_h = target_h + (self.CHROME_H if self._chrome_visible() else 0)

        if first or not self.isVisible():
            # 首帧：放到右侧、垂直居中（老行为）
            x = max(sw - target_w - 40, 0)
            y = max((sh - target_h - 30) // 2, 0)
        else:
            # 后续：**保持用户当前的位置**，别把窗口搬走
            cur = self.geometry()
            x, y = cur.x(), cur.y()
            # 只在窗口被顶出屏幕时才拉回来
            x = min(max(x, geo.left()), max(geo.right() - target_w, geo.left()))
            y = min(max(y, geo.top()), max(geo.bottom() - target_h, geo.top()))
        self.setGeometry(QRect(x, y, target_w, target_h))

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
    # 安装路径含非 ASCII（用户名是中文）就推不出来 → 直接报
    # "Could not find the Qt platform plugin"。主程序 main.py 里有同一个补丁，
    # 这里必须同样调用 —— 本进程也是 PyQt5 客户端，路径条件完全一样。
    try:
        from main import _fix_qt_plugin_path
        _fix_qt_plugin_path()
    except Exception:
        pass
    try:
        from main import _install_crash_logger
        _install_crash_logger()
    except Exception:
        pass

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