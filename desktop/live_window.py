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
"""

import io
import json
import os
import re
import sys
import threading
import time
import subprocess

import tkinter as tk

import numpy as np
import requests
from PIL import Image, ImageTk

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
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

BG = "#0d0d0d"
BG_BAR = "#161616"
FG = "#d0d0d0"
FG_DIM = "#8a8a8a"
FG_OK = "#00e676"
FG_BAD = "#ff5252"

# 采集线程和界面线程共享的状态
LOCK = threading.Lock()
SHARED = {
    "jpeg": None,        # 最新一帧的原始 JPEG 字节
    "seq": 0,            # 帧序号，用来判断有没有新帧
    "connected": False,
    "error": "",
}
RUNNING = True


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
    """从 MJPEG 字节流里切出一帧帧 JPEG（按 Content-Length 切，最稳）"""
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

        jpg = buf[body_start:body_start + n]
        buf = buf[body_start + n:]
        if jpg[:3] == b"\xff\xd8\xff":
            with LOCK:
                SHARED["jpeg"] = jpg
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

    # ── 对外 ──
    def start(self):
        if self.running or sd is None:
            return
        self.stream_rate = self._query_rate()
        with self.lock:
            self.wpos = 0; self.filled = 0
            self.primed = False; self._in_gap = True; self._fade = 0
            self._carry = b""; self.got_bytes = 0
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
        """每 5s 同步一次手机端采样率（用户中途改音质档位时能跟上）"""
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
                if 8000 <= r <= 192000:
                    self.stream_rate = r
            except Exception:
                pass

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
        # 手机端可能是 96k/192k 采样率，而播放设备固定 48k：
        # 整数倍率用均值滤波降采样（2:1 / 4:1），等效低通，无混叠
        sr = self.stream_rate
        if sr != ARATE and sr > 0:
            if sr % ARATE == 0:
                k = sr // ARATE
                if k > 1:
                    n2 = (len(l) // k) * k
                    if n2 == 0:
                        return
                    l = l[:n2].reshape(-1, k).mean(axis=1)
                    r = r[:n2].reshape(-1, k).mean(axis=1)
            else:
                # 非整数倍率（理论上不出现）：线性插值兜底
                n2 = max(1, int(len(l) * ARATE / sr))
                idx = np.linspace(0.0, len(l) - 1.0, n2)
                l = np.interp(idx, np.arange(len(l)), l)
                r = np.interp(idx, np.arange(len(r)), r)
        n = len(l)
        if n == 0:
            return
        with self.lock:
            end = self.wpos + n
            if end <= ACAP:
                self.ringL[self.wpos:end] = l
                self.ringR[self.wpos:end] = r
            else:
                k = ACAP - self.wpos
                self.ringL[self.wpos:] = l[:k]
                self.ringL[:n - k] = l[k:]
                self.ringR[self.wpos:] = r[:k]
                self.ringR[:n - k] = r[k:]
            self.wpos = end % ACAP
            self.filled = min(ACAP, self.filled + n)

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
class LiveWindow:

    def __init__(self):
        self.root = tk.Tk()
        self.root.title("手机屏幕 · 无信号")
        self.root.configure(bg=BG)
        self.root.attributes("-topmost", False)   # 默认不置顶（按 T 可切换置顶）
        self.root.minsize(240, 360)
        self.root.geometry("420x920")
        self._place_right()

        self.root.bind("<Escape>", lambda e: self.close())
        self.root.bind("f", lambda e: self.toggle_fullscreen())
        self.root.bind("t", lambda e: self.toggle_topmost())
        self.root.protocol("WM_DELETE_WINDOW", self.close)

        # ── 实体键盘转发（2026-10-05 加）──────────────────────────────
        # tkinter 的 bind('<Key>') **只在窗口有焦点时**才收到事件 —— 天然满足
        # 「焦点在投屏窗口才生效，平常死后台」，不需要任何全局钩子包/常驻进程。
        # 是否真正转发由 _kb_enabled 控制（_poll_status 按 /status 的
        # session + mirror_mode 更新：投屏中 且 模式为 音视频/仅画面 才开）。
        # 开启时 f/t/Escape 三个单键快捷键让位给打字（否则没法正常输入），
        # 按钮仍可切换全屏/置顶；关闭时快捷键恢复。
        self._kb_enabled = False
        self._kb_keymap = {
            "Return": "enter", "BackSpace": "backspace", "Tab": "tab",
            "Escape": "esc", "space": "space",
            "Up": "up", "Down": "down", "Left": "left", "Right": "right",
            "Home": "home", "End": "end", "Delete": "delete",
        }
        for i in range(1, 13):
            self._kb_keymap["F%d" % i] = "f%d" % i
        self.root.bind("<Key>", self._on_key)

        # 标题栏行：状态文字（左）+ 📌 置顶开关（右，点击切换，永久置顶/取消）
        # tkinter 用系统标题栏没法往上面加按钮，所以放在紧贴标题栏下面的状态条里
        bar_row = tk.Frame(self.root, bg=BG_BAR)
        bar_row.pack(side="top", fill="x")
        self.bar = tk.Label(
            bar_row, text="正在连接...", bg=BG_BAR, fg=FG_DIM,
            anchor="w", padx=10, pady=4, font=("Consolas", 9))
        self.bar.pack(side="left", fill="x", expand=True)
        self.pin_btn = tk.Label(
            bar_row, text="📌 置顶", bg=BG_BAR, fg=FG_DIM, cursor="hand2",
            padx=10, pady=4, font=("Microsoft YaHei UI", 9))
        self.pin_btn.pack(side="right", fill="y")
        self.pin_btn.bind("<Button-1>", lambda e: self.toggle_topmost())

        # 底部两行：上行=试听开关 + 录制开关；下行=两点滑动
        self.audio = AudioMonitor(BASE, lambda t: self.root.after(0, self._audio_state, t))
        bottom = tk.Frame(self.root, bg=BG)
        bottom.pack(side="bottom", fill="x")
        row1 = tk.Frame(bottom, bg=BG)
        row1.pack(side="top", fill="x")
        row2 = tk.Frame(bottom, bg=BG)
        row2.pack(side="top", fill="x")
        self.audio_btn = tk.Button(
            row1,
            text="🔊 声音:关" if sd is not None else "声音不可用(缺 sounddevice)",
            command=self.toggle_audio, bg="#2196f3", fg="white",
            activebackground="#1976d2", activeforeground="white",
            relief="flat", font=("Microsoft YaHei UI", 10), pady=4)
        self.audio_btn.pack(side="left", fill="x", expand=True)
        self.rec_btn = tk.Button(
            row1, text="● 开始录制", command=self.toggle_record,
            bg="#2e7d32", fg="white", activebackground="#1b5e20",
            activeforeground="white", relief="flat",
            font=("Microsoft YaHei UI", 10), pady=4, width=10)
        self.rec_btn.pack(side="right", fill="y")
        self.swipe_btn = tk.Button(
            row2, text="⟺ 两点滑动（按钮 或 右键点两个位置）", command=self.toggle_swipe_mode,
            bg="#607d8b", fg="white", activebackground="#455a64",
            activeforeground="white", relief="flat",
            font=("Microsoft YaHei UI", 9), pady=3)
        self.swipe_btn.pack(side="left", fill="x", expand=True)
        # 快捷控制已经搬到独立窗口，这里只留一个开/关它的入口
        self.ctrl_btn = tk.Button(
            row2, text="🎛 控制面板", command=self.toggle_control_window,
            bg="#455a64", fg="white", activebackground="#37474f",
            activeforeground="white", relief="flat",
            font=("Microsoft YaHei UI", 9), pady=3, width=11)
        self.ctrl_btn.pack(side="right", fill="y")

        # ---------- 快捷控制：单独一扇窗，不挤在手机屏幕窗口里 ----------
        self._build_control_window()

        self._shown_rec_state = None
        self.phone_locked = None   # 手机亮/灭屏（None=未知），窗口标题要用
        self._phone_muted = False
        self.rclick_p1 = None      # 右键两点滑动的起点
        self._toast = ("", 0.0)    # (文本, 到期时间)：临时提示，避免被状态栏刷新冲掉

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
        self.root.bind("<Left>", lambda e: self._nudge(-15, 0))
        self.root.bind("<Right>", lambda e: self._nudge(15, 0))
        self.root.bind("<Up>", lambda e: self._nudge(0, -15))
        self.root.bind("<Down>", lambda e: self._nudge(0, 15))
        self.root.bind("<Home>", lambda e: self._nudge(0, 0, reset=True))

        self.screen = tk.Label(
            self.root,
            text="等待手机画面\n\n请在手机上点「② 开始投屏录制」",
            bg=BG, fg=FG_DIM, font=("Microsoft YaHei UI", 11), justify="center")
        self.screen.pack(side="top", fill="both", expand=True)
        self.screen.bind("<ButtonPress-1>", self._on_press)
        self.screen.bind("<ButtonRelease-1>", self._on_release)
        self.screen.bind("<ButtonPress-3>", self._on_right_press)   # 右键两点滑动

        self.last_seq = -1
        self.photo = None
        self.shown = 0
        self.fps_win_start = time.time()
        self.fps = 0.0
        self.render_ms = None        # 每帧渲染耗时（滑动平均），状态栏显示用
        self._last_resize = ""       # 上一次用的缩放方式（跳过/draft命中/BOX/BILINEAR）
        self.frame_size = (0, 0)
        self.frame_kb = 0.0
        self.first_frame = True
        self.blank_since = time.time()
        self.ctrl_ready = False     # 手机端反向控制就绪（无障碍+悬浮窗）
        self.rec_state = False
        self._last_status_poll = 0.0
        self._press = None          # (x, y, t) 鼠标按下状态，用于判定点击 vs 拖动

    # ── 实体键盘转发（2026-10-05 加）──────────────────────────────
    def _set_kb_enabled(self, on):
        """开关键盘转发。开启时 f/t/Escape 单键快捷键让位给打字（按钮仍可切换）。

        ⚠️ 这两个方法必须在 __init__ **之外**：上一版把它们插进了 __init__ 中间，
        把 __init__ 的后半段（bar/Canvas/按钮/reader 线程）切到了 _on_key 的
        return 之后，成了永远执行不到的死代码 → 窗口只剩空壳、黑屏、啥也没有
        （2026-10-05 用户实报"窗口还是啥也没有"，就是它）。
        """
        if on == self._kb_enabled:
            return
        self._kb_enabled = on
        if on:
            # 快捷键让位：f/t 不再切全屏/置顶，Escape 不再关窗口
            self.root.unbind("f")
            self.root.unbind("t")
            self.root.unbind("<Escape>")
        else:
            self.root.bind("f", lambda e: self.toggle_fullscreen())
            self.root.bind("t", lambda e: self.toggle_topmost())
            self.root.bind("<Escape>", lambda e: self.close())

    def _on_key(self, ev):
        """窗口有焦点时的按键 → 转发给手机（走桌面端主服务 58627）。

        普通字符（含大小写）原样发 key 字段，手机端 ACTION_SET_TEXT 直写焦点框；
        特殊键按 _kb_keymap 映射成手机端 performKeyInput 认的名字。
        """
        if not self._kb_enabled:
            return None
        key = None
        if ev.char and ev.char.isprintable():
            key = ev.char
        else:
            key = self._kb_keymap.get(ev.keysym)
        if not key:
            return None
        self._main_cmd("key", {"key": key, "mods": []})
        return "break"      # 拦住，避免再触发 f/t/Escape 等其它绑定

    def _poll_status(self):
        try:
            d = requests.get(BASE + "/status", timeout=3, headers=AUTH_HDR).json()
            self.ctrl_ready = bool((d.get("live") or {}).get("ctrl"))
            self.rec_state = bool(d.get("recording"))
            self._mirror_mode = str(d.get("mirror_mode", "0"))
            session = bool(d.get("session"))
            # 键盘转发启用条件（用户要求）：投屏进行中 且 模式为 音视频(0)/仅画面(2)。
            # 仅音频(1)没有画面、通常没有输入场景，不启用。tkinter 的 <Key> 绑定
            # 只在窗口有焦点时收到事件，所以「焦点在投屏窗口」也天然满足 ——
            # 不满足这两条时这里就是死的，不装钩子、不抢键盘、零常驻开销。
            self._set_kb_enabled(session and self._mirror_mode in ("0", "2"))
        except Exception:
            pass

    def _norm(self, x, y):
        """窗口坐标 → 镜像画面的归一化坐标 (0..1)；不在画面上返回 None"""
        if self.photo is None:
            return None
        lw = max(self.screen.winfo_width(), 1)
        lh = max(self.screen.winfo_height(), 1)
        iw, ih = self.photo.width(), self.photo.height()
        if iw <= 0 or ih <= 0:
            return None
        fx = (x - (lw - iw) / 2.0) / iw
        fy = (y - (lh - ih) / 2.0) / ih
        if fx < 0 or fx > 1 or fy < 0 or fy > 1:
            return None
        return fx, fy

    def _on_press(self, ev):
        self._press = (ev.x, ev.y, time.time())

    def _on_release(self, ev):
        p = self._press
        self._press = None
        end = self._norm(ev.x, ev.y)
        if p is None or end is None:
            return
        if self.swipe_arm > 0:
            self._two_point_click(end)
            return
        dist = ((ev.x - p[0]) ** 2 + (ev.y - p[1]) ** 2) ** 0.5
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

    # ── 两点滑动模式：点按钮激活，依次点两个位置，自动从第1点滑到第2点 ──
    #    也可以不按按钮：右键点第一个位置、再右键点第二个位置，直接完成滑动
    SWIPE_IDLE = "⟺ 两点滑动（按钮 或 右键点两个位置）"

    def toggle_swipe_mode(self):
        if self.swipe_arm == 0:
            self.swipe_arm = 1
            self.swipe_btn.configure(text="⟺ 点起点（左键）", bg="#ff9800")
            self._show_toast("两点滑动：请点第一个位置（起点）")
        else:
            self.swipe_arm = 0
            self.rclick_p1 = None
            self.swipe_btn.configure(text=self.SWIPE_IDLE, bg="#607d8b")

    def _two_point_click(self, pt):
        if self.swipe_arm == 1:
            self.swipe_p1 = pt
            self.swipe_arm = 2
            self.swipe_btn.configure(text="⟺ 点终点（左键）", bg="#ff9800")
            self._show_toast("两点滑动：起点已记下，请点终点")
        else:
            self._post_async("/remote_swipe",
                             {"fx1": round(self.swipe_p1[0], 4), "fy1": round(self.swipe_p1[1], 4),
                              "fx2": round(pt[0], 4), "fy2": round(pt[1], 4),
                              "ms": 500, "offx": self.off_x, "offy": self.off_y})
            self.swipe_arm = 0
            self.swipe_btn.configure(text=self.SWIPE_IDLE, bg="#607d8b")
            self._show_toast("两点滑动已发送")

    def _on_right_press(self, ev):
        """右键：第一次记起点，第二次直接滑动（等于按钮+两次左键，但不用按按钮）"""
        pt = self._norm(ev.x, ev.y)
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

    # ── 录制开关（控制 PC 端开始/停止录制，与手机推流解耦）──
    def toggle_record(self):
        if self.rec_state:
            self._post_async("/record/stop", {})
            self._show_toast("已请求停止录制（正在收尾合并...）")
        else:
            self._post_async("/record/start", {})
            self._show_toast("已请求开始录制")

    def _show_toast(self, msg, secs=3.0):
        """状态栏临时提示：update_bar 每 20ms 重写状态栏，提示要单独存一份带过期时间"""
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

    # ==================== 控制面板窗口（快捷控制单独一扇窗）====================

    def _build_control_window(self):
        """把音量 + 静音 + 锁屏/唤起/返回/… 单独放一扇窗。

        原先这些按钮全挤在「手机屏幕」窗口底部，把画面挤得很小；
        挪到独立窗口后主窗口只剩画面 + 声音/录制/两点滑动三行。
        关掉这扇窗不影响主窗口，点主窗口的「🎛 控制面板」可以再打开。
        """
        win = tk.Toplevel(self.root)
        win.title("PhoneHub 控制面板")
        win.configure(bg=BG)
        win.attributes("-topmost", False)
        win.protocol("WM_DELETE_WINDOW", self.hide_control_window)
        self.ctrl_win = win

        vol_row = tk.Frame(win, bg=BG)
        vol_row.pack(side="top", fill="x", padx=10, pady=(10, 4))
        tk.Label(vol_row, text="音量", bg=BG, fg=FG, width=5, anchor="w",
                 font=("Microsoft YaHei UI", 9)).pack(side="left")
        self.vol_var = tk.IntVar(value=7)
        self.vol_scale = tk.Scale(
            vol_row, from_=0, to=15, orient="horizontal", showvalue=False,
            variable=self.vol_var, bg=BG, fg=FG, troughcolor="#333333",
            highlightthickness=0, bd=0, length=150,
            command=lambda v: self._on_volume_change())
        self.vol_scale.pack(side="left", fill="x", expand=True)
        self.vol_value_label = tk.Label(vol_row, text="7", bg=BG, fg=FG, width=3,
                                        font=("Microsoft YaHei UI", 9))
        self.vol_value_label.pack(side="left")
        self._vol_from_phone = False     # 手机端同步过来的值，不要再发回去

        self.mute_btn = tk.Button(
            win, text="静音", command=self._toggle_mute,
            bg="#37474f", fg="white", activebackground="#263238",
            activeforeground="white", relief="flat",
            font=("Microsoft YaHei UI", 9), pady=3)
        self.mute_btn.pack(side="top", fill="x", padx=10, pady=2)

        # 与电脑端投屏页「快捷控制」同一组指令
        self._quick_buttons = {}
        for _text, _cmd in (("锁屏", "lock"), ("唤起", "wake"), ("返回", "back"),
                            ("主屏", "home"), ("最近任务", "recents"),
                            ("通知栏", "open_notifications_panel"),
                            ("控制中心", "control_center"),
                            ("手机截图", "pc_screenshot")):
            _b = tk.Button(
                win, text=_text, command=lambda c=_cmd: self._send_cmd(c),
                bg="#37474f", fg="white", activebackground="#263238",
                activeforeground="white", relief="flat",
                font=("Microsoft YaHei UI", 9), pady=3)
            _b.pack(side="top", fill="x", padx=10, pady=2)
            self._quick_buttons[_cmd] = _b

        # 切换手机输入法：**来回切** —— 再点一次切回默认输入法（见 switch_phone_ime）。
        self.ime_btn = tk.Button(
            win, text="⌨ 切换输入法（默认 ⇄ PhoneHub）", command=self.switch_phone_ime,
            bg="#2196f3", fg="white", activebackground="#1976d2",
            activeforeground="white", relief="flat",
            font=("Microsoft YaHei UI", 9), pady=3)
        self.ime_btn.pack(side="top", fill="x", padx=10, pady=(6, 2))

        self._place_control_window()

    def _place_control_window(self):
        """默认贴在「手机屏幕」窗口左边；左边放不下就放右边。"""
        try:
            self.root.update_idletasks()
            w = max(self.ctrl_win.winfo_reqwidth(), 180)
            x = self.root.winfo_x() - w - 12
            if x < 0:
                x = self.root.winfo_x() + self.root.winfo_width() + 12
            self.ctrl_win.geometry("+%d+%d" % (x, self.root.winfo_y()))
        except Exception:
            pass

    def toggle_control_window(self):
        try:
            if self.ctrl_win.winfo_viewable():
                self.hide_control_window()
            else:
                self.ctrl_win.deiconify()
                self.ctrl_win.lift()
        except Exception:
            pass

    def hide_control_window(self):
        """只是藏起来，不销毁 —— 下次点「控制面板」还能原样打开。"""
        try:
            self.ctrl_win.withdraw()
        except Exception:
            pass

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
            self.root.after(0, lambda: self._show_toast(
                f"已发送：{cmd}" if ok else "发送失败（桌面端未运行？）", 2.0))
        threading.Thread(target=_send, daemon=True).start()

    def _on_volume_change(self):
        """音量滑块：拖动即下发（手机端同步回来的值不再回发，避免抖动）"""
        if self._vol_from_phone:
            return
        v = int(self.vol_var.get())
        self.vol_value_label.configure(text=str(v))
        now = time.time()
        if now - getattr(self, "_last_vol_send", 0.0) < 0.05:
            return
        self._last_vol_send = now
        threading.Thread(target=self._main_cmd, args=("set_volume", {"volume": v}),
                         daemon=True).start()

    def _toggle_mute(self):
        self._phone_muted = not getattr(self, "_phone_muted", False)
        self.mute_btn.configure(text="取消静音" if self._phone_muted else "静音")
        threading.Thread(target=self._main_cmd, args=("vol_mute",), daemon=True).start()

    def _poll_main_status(self):
        """问主服务要手机状态：亮/灭屏 + 音量/静音（窗口标题与音量滑块要用）"""
        try:
            d = requests.get(MAIN_BASE + "/api/status", timeout=2, headers=AUTH_HDR).json()
        except Exception:
            return
        locked = d.get("phone_locked")
        self.phone_locked = None if locked is None else bool(locked)
        vol, muted = d.get("phone_volume"), d.get("phone_muted")
        if isinstance(vol, int):
            self._vol_from_phone = True
            self.vol_var.set(vol)
            self.vol_value_label.configure(text=str(vol))
            self._vol_from_phone = False
        if isinstance(muted, bool) and muted != getattr(self, "_phone_muted", None):
            self._phone_muted = muted
            self.mute_btn.configure(text="取消静音" if muted else "静音")

    def _place_right(self):
        """默认贴在屏幕右侧，像个立在旁边的手机"""
        self.root.update_idletasks()
        sw = self.root.winfo_screenwidth()
        sh = self.root.winfo_screenheight()
        w, h = 420, min(920, int(sh * 0.88))
        self.root.geometry("%dx%d+%d+%d" % (w, h, max(sw - w - 40, 0), max((sh - h) // 2, 0)))

    def toggle_topmost(self):
        """📌 置顶开关：点击永久置顶，再次点击取消（t 快捷键同走这里）。"""
        cur = bool(self.root.attributes("-topmost"))
        new = not cur
        self.root.attributes("-topmost", new)
        if new:
            self.pin_btn.configure(fg=FG_OK, text="📌 已置顶")
        else:
            self.pin_btn.configure(fg=FG_DIM, text="📌 置顶")
        if new:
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
            adb = os.path.join(
                os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                "android-sdk", "platform-tools", "adb.exe")
            if os.path.exists(adb):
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
                            self.root.after(0, lambda: self._show_toast(
                                "手机上没有别的输入法可切回", 3.0))
                            return
                        _sh("ime", "set", others[0])
                        self.root.after(0, lambda n=others[0]: self._show_toast(
                            "已切回默认输入法（%s）" % n, 2.5))
                        return
                    # 当前不是 → 切到 PhoneHub 输入法（没启用过就先启用）
                    _sh("ime", "enable", PHONE_IME_ID)
                    _sh("ime", "set", PHONE_IME_ID)
                    self.root.after(0, lambda: self._show_toast(
                        "已切到 PhoneHub 输入法（电脑打字）", 2.5))
                    return
                except Exception:
                    pass      # adb 这条路不通，落到下面的选择器兜底
            # adb 不通 → 让手机自己弹选择器
            if self._main_cmd("ime_switch"):
                self.root.after(0, lambda: self._show_toast(
                    "adb 不可用，已在手机弹出选择器，请点「PhoneHub 输入法」", 4.0))
            else:
                self.root.after(0, lambda: self._show_toast("发送失败（桌面端未运行？）", 2.5))
        threading.Thread(target=_try, daemon=True).start()

    def toggle_fullscreen(self):
        self.root.attributes("-fullscreen", not bool(self.root.attributes("-fullscreen")))

    def toggle_audio(self):
        if sd is None:
            self._audio_state("不可用")
            return
        if self.audio.running:
            self.audio.stop()
        else:
            self.audio.start()

    def _audio_state(self, txt):
        try:
            self.audio_btn.configure(text="🔊 声音:" + txt)
        except Exception:
            pass

    def close(self):
        global RUNNING
        RUNNING = False
        try:
            self.audio.stop()
        except Exception:
            pass
        # 控制面板是独立顶层窗口，不跟着 root 一起销毁，得手动收掉
        try:
            self.ctrl_win.destroy()
        except Exception:
            pass
        try:
            self.root.destroy()
        except Exception:
            pass

    def tick(self):
        if not RUNNING:
            return
        snap = snapshot()

        if snap["jpeg"] is not None and snap["seq"] != self.last_seq:
            self.last_seq = snap["seq"]
            self.render(snap["jpeg"])

        if time.time() - self._last_status_poll > 1.0:
            self._last_status_poll = time.time()
            threading.Thread(target=self._poll_status, daemon=True).start()
            threading.Thread(target=self._poll_main_status, daemon=True).start()

        # 录制按钮状态跟随服务端（在主线程改控件）
        if self.rec_state != self._shown_rec_state:
            self._shown_rec_state = self.rec_state
            if self.rec_state:
                self.rec_btn.configure(text="■ 停止录制", bg="#d32f2f")
            else:
                self.rec_btn.configure(text="● 开始录制", bg="#2e7d32")

        self.update_bar(snap)
        self.root.after(20, self.tick)

    def render(self, jpeg):
        t_dec = time.perf_counter()
        try:
            img = Image.open(io.BytesIO(jpeg))
        except Exception:
            return
        # ⚠️ 必须在 draft() 之前把**源尺寸**记下来：draft 会把 img.size 改成
        # 缩小后的尺寸，后面所有判断（分辨率变化、状态栏显示）都要用源尺寸。
        src_w, src_h = img.width, img.height

        if self.first_frame or (src_w, src_h) != self.frame_size:
            first = self.first_frame
            self.first_frame = False
            self._fit_window_to(src_w, src_h)
            # 打一条到 stdout，方便自动化验证（pythonw 下无处输出，无影响）
            if first:
                print("[窗口] 已显示第一帧 %dx%d" % (src_w, src_h), flush=True)
            else:
                print("[窗口] 画面尺寸变化 %dx%d → %dx%d（手机横竖屏切换）" % (
                    self.frame_size[0], self.frame_size[1], src_w, src_h), flush=True)

        avail_w = max(self.screen.winfo_width(), 1)
        avail_h = max(self.screen.winfo_height(), 1)
        ratio = min(avail_w / float(src_w), avail_h / float(src_h))
        tw = max(int(src_w * ratio), 1)
        th = max(int(src_h * ratio), 1)

        # ==================== 缩放策略（2026-10-07 实测优化）====================
        # 这台 i5-4210U 上 PIL 的 resample 才是每帧的大头，不是解码：
        #   400x866 → 313x677 ：LANCZOS 20.7ms / BILINEAR 12.9 / BOX 10.9 / draft+BOX 10.4
        #   1080x2340 → 313x678：LANCZOS 91.3ms / BILINEAR 52.2 / BOX 44.9 / draft+BOX 23.5
        # 所以：
        #   ① 先 draft()：让 libjpeg 直接按 1/2、1/4、1/8 解码（源大时省掉整段全尺寸解码）
        #   ② 缩小用 BOX：它本来就是面积平均，缩小时质量够用，比 LANCZOS 快 2~4 倍
        #   ③ 放大用 BILINEAR：BOX 放大是块状马赛克，不能用
        #   ④ 尺寸差 <3% 就干脆不缩：省掉整次 resample（肉眼也看不出来）
        if abs(ratio - 1.0) <= 0.03:
            self.photo = ImageTk.PhotoImage(img)
            self._last_resize = "跳过"
        else:
            img.draft("RGB", (tw, th))          # 会改 img.size，所以下面用它重新判断
            if (tw, th) == img.size:
                self.photo = ImageTk.PhotoImage(img)
                self._last_resize = "draft命中"
            else:
                filt = Image.BOX if (tw, th) < img.size else Image.BILINEAR
                self.photo = ImageTk.PhotoImage(img.resize((tw, th), filt))
                self._last_resize = "BOX" if filt is Image.BOX else "BILINEAR"
        self.screen.configure(image=self.photo, text="")
        self.screen.image = self.photo       # 必须留引用，否则会被回收
        # 每帧渲染耗时（滑动平均）—— 卡顿时用来判断是不是卡在 PC 端解码
        dt = (time.perf_counter() - t_dec) * 1000.0
        self.render_ms = dt if self.render_ms is None else (self.render_ms * 0.8 + dt * 0.2)

        self.frame_size = (src_w, src_h)      # 源尺寸（不是 draft 之后的）
        self.frame_kb = len(jpeg) / 1024.0
        self.shown += 1
        self.blank_since = time.time()

        span = time.time() - self.fps_win_start
        if span >= 1.0:
            self.fps = self.shown / span
            self.shown = 0
            self.fps_win_start = time.time()

    def _fit_window_to(self, fw, fh):
        """按画面比例调整窗口：竖屏→窄高窗，横屏→宽窗（并贴合屏幕范围）"""
        sh = self.root.winfo_screenheight()
        sw = self.root.winfo_screenwidth()
        if fw <= 0 or fh <= 0:
            return
        max_h = min(int(sh * 0.88), 1000)
        max_w = int(sw * 0.6)
        target_h = max_h
        target_w = int(target_h * fw / float(fh)) + 2
        if target_w > max_w:                 # 横屏：受屏幕宽度限制，按宽度反算高度
            target_w = max_w
            target_h = max(int(target_w * fh / float(fw)), 200)
        target_w = max(target_w, 240)
        x = max(sw - target_w - 40, 0)
        y = max((sh - target_h - 30) // 2, 0)
        self.root.geometry("%dx%d+%d+%d" % (target_w, target_h + 24, x, y))

    def update_bar(self, snap):
        parts = []
        if self.frame_size[0]:
            parts.append("%dx%d" % self.frame_size)
            parts.append("%.1f fps" % self.fps)
            parts.append("%.1f KB" % self.frame_kb)
            # PC 端每帧解码+缩放耗时 —— 卡顿时一眼看出是不是卡在这（而不是网络/手机）
            if self.render_ms is not None:
                parts.append("渲染%.1fms" % self.render_ms)

        age = time.time() - self.blank_since if self.frame_size[0] else None
        if not snap["connected"]:
            # 带上具体原因：以前只写"PC 服务未连接"，看不出是 401 还是连接被拒
            err = (snap.get("error") or "").strip()
            status = f"PC 服务未连接（{err}）" if err else "PC 服务未连接"
            color = FG_BAD
        elif self.frame_size[0] == 0:
            status, color = "等待手机画面...", FG_DIM
        elif age is not None and age > 2.0:
            status, color = "画面静止", FG_DIM
        else:
            status, color = "接收中", FG_OK

        text = "  ".join(parts + [status])
        if self.rec_state and not self.ctrl_ready and self.frame_size[0]:
            text += "  ｜反向控制未就绪(手机开无障碍)"
        text += "  [键盘:%s]" % ("开" if self._kb_enabled else "关")
        if time.time() < self._toast[1]:          # 临时提示优先显示
            text = self._toast[0]
        self.bar.configure(text=text, fg=color)
        # 标题只留两句有用的：手机当前状态 + 画面分辨率
        if not snap["connected"] or self.frame_size[0] == 0:
            state = "锁屏" if self.phone_locked else "无信号"
        else:
            state = "锁屏" if self.phone_locked else "正常"
        reso = "%dx%d" % self.frame_size if self.frame_size[0] else ""
        self.root.title(" · ".join([s for s in ("手机屏幕", state, reso) if s]))

    def run(self):
        t = threading.Thread(target=reader_thread, daemon=True)
        t.start()
        # 默认开启实时试听（连上就听；手机还没推流时安静待着，不报错）
        try:
            self.audio.start()
        except Exception:
            pass
        self.root.after(20, self.tick)
        self.root.mainloop()


if __name__ == "__main__":
    # 画面窗口是「显示 + 音频回放」进程，延迟最敏感、体量又小 ——
    # 提到 ABOVE_NORMAL，CPU 被别的程序占满时优先保住它（见 win_priority 的说明）。
    win_priority.boost_process_priority()
    print("[启动] %s" % win_priority.describe(), flush=True)
    LiveWindow().run()
