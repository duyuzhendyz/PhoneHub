# -*- coding: utf-8 -*-
"""手机 → 电脑 上传速率监视器（**独立小工具**，tkinter，不依赖 PyQt5）。

用户 #2（2026-10-26）原话：
    "我发现投屏时的上传网速太快。你给我写个单独的 py 程序，tkinter 监测当前手机
     发送的是音频/视频/音视频和每秒的速度和当前这一帧的大小"

## 跑法

    :: 用你自己的 cmd（裸 python 就是那个 3.8）
    python desktop\\rx_monitor.py

    :: agent 沙箱里要绝对路径
    & "F:\\Program Files\\python38\\python.exe" F:\\PhoneHub\\desktop\\rx_monitor.py

参数：`--port 5423`（投屏服务端口）、`--host`、`--interval 0.5`（采样周期）、`--json`（只打印一次原始 JSON）。

## 它读什么（不碰手机、不碰 adb，纯本地只读）

`http://127.0.0.1:5423/status` 的下面几段（`mirror_server.py` 提供）：
  · `rx.*`      —— 按流分类的接收速率 / 帧数 / 最近一帧字节数 / 编码尺寸
  · `mirror_mode`       0=音视频 1=仅音频 2=仅画面
  · `capture_video`     true=手机自己采集（原始投屏链路），false=画面由 scrcpy 提供
  · `live.*`     —— PC 侧最近解码出来的一帧（尺寸/字节/帧率），2 秒没新帧就报 0

⚠️ 前提：**投屏服务（5423）得在跑**。它由桌面程序的「投屏」页按需拉起
（`pages/screen_mirror.py` 的 `_ensure_service()`）；服务没起时本工具会提示
"5423 连不上"，这并不代表手机没在传。

## 判读表（和 rx_probe.py 一个口径）

| 现象 | 含义 |
|---|---|
| 仅音频模式，音频 ~190 KB/s，视频 0 | ✅ 正常（48kHz/2ch/16bit 的 PCM 就是这么快） |
| 仅音频模式，视频 > 0 | ❌ 手机还在发画面（#1 那类 bug） |
| 仅画面/音视频，视频有速率但 `丢弃` > 0 | 手机在发、PC 按 scrcpy 链路丢了（正常，scrcpy 提供画面） |
| 视频速率 → 0 且 `最近帧` 一直变大 | 手机没在发画面 |
"""
import argparse
import json
import os
import sys
import threading
import time
import tkinter as tk
from tkinter import font as tkfont

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_TOKEN = "541881452418845"

MODE_TEXT = {"0": "音视频", "1": "仅音频", "2": "仅画面"}
#: 判"这一路有没有在传"的阈值（字节/秒）。PCM 音频流 ~192 KB/s，画面流远大于此，
#: 静止时都接近 0，所以 3 KB/s 足够把"有没有"分开，又不会被零头噪声误判。
FLOW_MIN_BPS = 3000.0
#: 低于这个速率（但仍在发）→ 手机在"静音保活"（2026-10-26：没声音时手机每秒只发 1 块
#: ≈11 KB/s；正常 48k/2ch/16bit 是 ≈192 KB/s，差一个数量级，很好区分）
FLOW_QUIET_BPS = 24 * 1024.0

BG = "#14161a"
FG = "#e8eaed"
DIM = "#9aa0a6"
OK = "#3ddc84"
WARN = "#ffb300"
BAD = "#ff5252"
VID = "#ff7043"
AUD = "#4fc3f7"


# ── 读 token（与主程序/投屏服务同源）────────────────────────────────────
def read_token():
    for p in (os.path.join(HERE, "settings.json"),
              os.path.join(HERE, "..", "settings.json")):
        try:
            with open(p, "r", encoding="utf-8") as f:
                return (json.load(f) or {}).get("secret_token") or DEFAULT_TOKEN
        except Exception:
            continue
    return DEFAULT_TOKEN


def fmt_bytes(n):
    """字节数 → 人类可读（B/KB/MB）。"""
    try:
        n = float(n or 0)
    except (TypeError, ValueError):
        return "-"
    for unit in ("B", "KB", "MB", "GB"):
        if abs(n) < 1024.0 or unit == "GB":
            return ("%.0f %s" if unit == "B" else "%.1f %s") % (n, unit)
        n /= 1024.0
    return "-"


def fmt_rate(bps):
    """字节/秒 → `123.4 KB/s  (0.99 Mbps)`。"""
    try:
        b = float(bps or 0)
    except (TypeError, ValueError):
        b = 0.0
    return "%.1f KB/s   %.2f Mbps" % (b / 1024.0, b * 8.0 / 1e6)


def verdict(st):
    """把一次 /status 采样翻成「谁在传」+ 一句人话。返回 (文字, 颜色)。"""
    rx = (st or {}).get("rx") or {}
    v = float(rx.get("video_bytes_per_s") or 0)
    a = float(rx.get("audio_bytes_per_s") or 0)
    mode = str((st or {}).get("mirror_mode") or "?")
    v_on, a_on = v >= FLOW_MIN_BPS, a >= FLOW_MIN_BPS
    if v_on and a_on:
        who, color = "音视频都在传", OK
    elif v_on:
        who, color = "仅在传视频", OK
    elif a_on:
        who, color = "仅在传音频", OK
    else:
        who, color = "没有在上传", DIM
    # 只在音频模式下还在传画面 → 明确的 bug 特征（用户 #1）
    if mode == "1" and v_on:
        return "⚠ 仅音频模式却还在传画面！(%s)" % fmt_rate(v), BAD
    if mode == "2" and a_on:
        return "⚠ 仅画面模式却还在传音频！(%s)" % fmt_rate(a), WARN
    # 静音保活（2026-10-26 用户："没声音发啥啊" 之后的正常状态）：
    # 手机端现在没声音就**不发**，只每秒 1 块保活 ≈11 KB/s，和正常 ≈192 KB/s 差一个数量级。
    if a_on and not v_on and a < FLOW_QUIET_BPS:
        return "静音中 · 只发每秒 1 块保活（%.1f KB/s）" % (a / 1024.0,), DIM
    return who, color


class MonitorApp(object):
    """定时轮询 /status 并把数字画到 tkinter 上。轮询在后台线程，UI 在主线程。"""

    def __init__(self, tk_root, host="127.0.0.1", port=5423, interval=0.5):
        self.root = tk_root
        self.host = host
        self.port = int(port)
        self.interval = max(0.2, float(interval))
        self.token = read_token()
        self.url = "http://%s:%d/status" % (self.host, self.port)

        self._lock = threading.Lock()
        self._state = None            # 最近一次成功采样
        self._err = ""
        self._ok_ts = 0.0
        self._samples = []            # [(t, video_bps, audio_bps)]，最多 GRAPH_N 个
        self._paused = False
        self._stop = False
        self._rate_max = 1.0
        self._reset_ts = time.time()
        self.graph_n = 120            # 120 × 0.5s = 60 秒

        self._build_ui()
        threading.Thread(target=self._poll_loop, daemon=True, name="rx-poll").start()
        self.root.after(200, self._tick)

    # ── UI ────────────────────────────────────────────────────────────
    def _build_ui(self):
        r = self.root
        r.title("PhoneHub · 手机上传监视")
        r.configure(bg=BG)
        r.geometry("680x560")
        r.minsize(560, 470)
        mono = tkfont.nametofont("TkFixedFont").copy()
        mono.configure(size=10)
        big = tkfont.Font(family=mono.actual("family"), size=17, weight="bold")
        huge = tkfont.Font(family=mono.actual("family"), size=24, weight="bold")
        self.f_mono, self.f_big, self.f_huge = mono, big, huge

        top = tk.Frame(r, bg=BG)
        top.pack(fill="x", padx=12, pady=(10, 2))
        self.lbl_verdict = tk.Label(top, text="正在连接 5423…", bg=BG, fg=FG,
                                    font=big, anchor="w")
        self.lbl_verdict.pack(side="left", fill="x", expand=True)
        tk.Checkbutton(top, text="置顶", command=self._toggle_top, bg=BG, fg=DIM,
                       selectcolor=BG, activebackground=BG, activeforeground=FG,
                       highlightthickness=0).pack(side="right")

        self.lbl_mode = tk.Label(r, text="", bg=BG, fg=DIM, font=mono, anchor="w")
        self.lbl_mode.pack(fill="x", padx=12)

        # 三块大数字
        cards = tk.Frame(r, bg=BG)
        cards.pack(fill="x", padx=12, pady=(8, 4))
        self.card_video = self._card(cards, "视频（/upload）", VID, huge)
        self.card_audio = self._card(cards, "音频（/audio PCM）", AUD, huge)
        self.card_total = self._card(cards, "合计上传", FG, huge)

        # 明细
        self.lbl_detail = tk.Label(r, text="", bg=BG, fg=FG, font=mono,
                                   anchor="nw", justify="left")
        self.lbl_detail.pack(fill="x", padx=12, pady=(4, 2))

        # 曲线
        self.cv = tk.Canvas(r, bg="#0b0c0e", highlightthickness=0, height=150)
        self.cv.pack(fill="both", expand=True, padx=12, pady=(4, 2))
        self.cv.bind("<Configure>", lambda e: self._draw_graph())

        bar = tk.Frame(r, bg=BG)
        bar.pack(fill="x", padx=12, pady=(0, 8))
        for text, cmd in (("重置曲线", self._reset_graph),
                          ("暂停", self._toggle_pause),
                          ("复制诊断", self._copy_diag)):
            tk.Button(bar, text=text, command=cmd, bg="#242830", fg=FG,
                      activebackground="#333a44", activeforeground=FG,
                      relief="flat", padx=10).pack(side="left", padx=(0, 6))
        self.lbl_foot = tk.Label(bar, text="", bg=BG, fg=DIM, font=mono, anchor="e")
        self.lbl_foot.pack(side="right", fill="x", expand=True)

    def _card(self, parent, title, color, font):
        box = tk.Frame(parent, bg="#1b1e24", bd=0)
        box.pack(side="left", fill="both", expand=True, padx=(0, 8))
        tk.Label(box, text=title, bg="#1b1e24", fg=DIM, font=self.f_mono,
                 anchor="w").pack(fill="x", padx=10, pady=(6, 0))
        val = tk.Label(box, text="—", bg="#1b1e24", fg=color, font=font, anchor="w")
        val.pack(fill="x", padx=10)
        sub = tk.Label(box, text="", bg="#1b1e24", fg=DIM, font=self.f_mono, anchor="w")
        sub.pack(fill="x", padx=10, pady=(0, 8))
        return {"val": val, "sub": sub, "box": box}

    def _toggle_top(self):
        self.root.attributes("-topmost", not bool(self.root.attributes("-topmost")))

    def _toggle_pause(self):
        self._paused = not self._paused
        if self._paused:
            self.lbl_foot.config(text="已暂停采样（曲线停在原地）")

    def _reset_graph(self):
        with self._lock:
            self._samples = []
            self._rate_max = 1.0
        self._reset_ts = time.time()
        self._draw_graph()

    def _copy_diag(self):
        """把当前数字拼成一段文本放进剪贴板（贴给开发者看）。"""
        st = self._state or {}
        rx = st.get("rx") or {}
        lines = [
            "PhoneHub rx_monitor @ %s" % time.strftime("%Y-%m-%d %H:%M:%S"),
            "url                  = %s" % self.url,
            "mirror_mode          = %s (%s)" % (st.get("mirror_mode"),
                                                 MODE_TEXT.get(str(st.get("mirror_mode")), "?")),
            "capture_video        = %s" % st.get("capture_video"),
            "video_bytes_per_s    = %s" % rx.get("video_bytes_per_s"),
            "audio_bytes_per_s    = %s" % rx.get("audio_bytes_per_s"),
            "video_frames_per_s   = %s" % rx.get("video_frames_per_s"),
            "audio_chunks_per_s   = %s" % rx.get("audio_chunks_per_s"),
            "last_frame_bytes     = %s (%sx%s, %s)" % (
                rx.get("last_frame_bytes"), rx.get("last_frame_w"),
                rx.get("last_frame_h"), rx.get("last_frame_kind")),
            "video_dropped_bps    = %s" % rx.get("video_dropped_bytes_per_s"),
            "video_frames_total   = %s" % rx.get("video_frames_total"),
            "audio_bytes_total    = %s" % rx.get("audio_bytes_total"),
            "live                 = %s" % st.get("live"),
            "error                = %s" % self._err,
        ]
        txt = "\n".join(lines)
        try:
            self.root.clipboard_clear()
            self.root.clipboard_append(txt)
            self.lbl_foot.config(text="诊断信息已复制到剪贴板")
        except Exception as e:
            self.lbl_foot.config(text="复制失败: %r" % (e,))
        print(txt)

    # ── 采样 ──────────────────────────────────────────────────────────
    def _poll_loop(self):
        from urllib import request as urlreq
        from urllib import error as urlerr
        hdr = {"Authorization": "Bearer %s" % self.token}
        while not self._stop:
            if self._paused:
                time.sleep(self.interval)
                continue
            st, err = None, ""
            try:
                req = urlreq.Request(self.url, headers=hdr)
                with urlreq.urlopen(req, timeout=2.0) as resp:
                    st = json.loads(resp.read().decode("utf-8", "replace"))
            except urlerr.HTTPError as e:
                err = "HTTP %s（token 不对？）" % e.code
            except urlerr.URLError as e:
                err = "连不上 5423：%s（投屏服务没起来？）" % (e.reason,)
            except Exception as e:
                err = "%r" % (e,)
            now = time.time()
            with self._lock:
                self._err = err
                if st is not None:
                    self._state = st
                    self._ok_ts = now
                    rx = st.get("rx") or {}
                    self._samples.append((now,
                                          float(rx.get("video_bytes_per_s") or 0),
                                          float(rx.get("audio_bytes_per_s") or 0)))
                    if len(self._samples) > self.graph_n:
                        del self._samples[:len(self._samples) - self.graph_n]
                    self._rate_max = max([1.0] + [max(s[1], s[2]) for s in self._samples])
            time.sleep(self.interval)

    # ── 刷新 ──────────────────────────────────────────────────────────
    def _tick(self):
        try:
            self._refresh()
        except Exception as e:                                     # 不让 UI 线程死
            self.lbl_foot.config(text="刷新异常: %r" % (e,))
        self.root.after(200, self._tick)

    def _refresh(self):
        with self._lock:
            st = self._state
            err = self._err
            ok_age = (time.time() - self._ok_ts) if self._ok_ts else None
        if st is None:
            self.lbl_verdict.config(text="连不上 %s" % self.url, fg=BAD)
            self.lbl_mode.config(text=err or "等第一次采样…", fg=BAD)
            for card in (self.card_video, self.card_audio, self.card_total):
                card["val"].config(text="—")
                card["sub"].config(text="")
            self.lbl_detail.config(text="")
            self.lbl_foot.config(text="提示：投屏服务由桌面程序「投屏」页按需拉起")
            self._draw_graph()
            return

        rx = st.get("rx") or {}
        live = st.get("live") or {}
        v = float(rx.get("video_bytes_per_s") or 0)
        a = float(rx.get("audio_bytes_per_s") or 0)

        text, color = verdict(st)
        if ok_age is not None and ok_age > 3.0:
            text, color = "数据已 %ds 没更新（服务卡住？）" % int(ok_age), WARN
        self.lbl_verdict.config(text=text, fg=color)

        mode = str(st.get("mirror_mode") or "?")
        cap = st.get("capture_video")
        cap_txt = ("手机采集（原始投屏）" if cap else
                   "scrcpy 出画面（手机只传声音）" if cap is False else "未知")
        self.lbl_mode.config(
            text="模式 %s · %s   ｜   链路：%s   ｜   %s"
                 % (mode, MODE_TEXT.get(mode, "?"), cap_txt, self.url), fg=DIM)

        self.card_video["val"].config(text=fmt_rate(v).split("  ")[0])
        self.card_video["sub"].config(
            text="%.2f Mbps ｜ %.2f 帧/s ｜ 累计 %s"
                 % (v * 8 / 1e6, float(rx.get("video_frames_per_s") or 0),
                    fmt_bytes(rx.get("video_bytes_total"))))
        self.card_audio["val"].config(text=fmt_rate(a).split("  ")[0])
        self.card_audio["sub"].config(
            text="%.2f Mbps ｜ %.2f 块/s ｜ 累计 %s"
                 % (a * 8 / 1e6, float(rx.get("audio_chunks_per_s") or 0),
                    fmt_bytes(rx.get("audio_bytes_total"))))
        self.card_total["val"].config(
            text="%.1f KB/s" % ((v + a) / 1024.0))
        self.card_total["sub"].config(
            text="%.2f Mbps ｜ 统计窗口 %.0fs"
                 % ((v + a) * 8 / 1e6, float(rx.get("window_s") or 0)))

        lf = rx.get("last_frame_bytes") or 0
        lfw, lfh = rx.get("last_frame_w") or 0, rx.get("last_frame_h") or 0
        lfa = rx.get("last_frame_age")
        drop = float(rx.get("video_dropped_bytes_per_s") or 0)
        drop_txt = ("%s（手机发了、按 scrcpy 链路丢掉）" % fmt_rate(drop)
                    if drop else "0（没有丢）")
        lines = [
            "当前这一帧 : %s%s%s ｜ 类型 %s ｜ %s"
            % (fmt_bytes(lf),
               ("  (%dx%d)" % (lfw, lfh)) if (lfw and lfh) else "",
               ("  平均 %s/帧" % fmt_bytes(rx.get("avg_frame_bytes")))
               if rx.get("avg_frame_bytes") else "",
               rx.get("last_frame_kind") or "-",
               ("%.2fs 前" % lfa) if lfa is not None else "还没收到过画面"),
            "画面累计   : %s 帧 / %s ｜ 音频累计 %s 块 / %s"
            % (rx.get("video_frames_total") or 0, fmt_bytes(rx.get("video_bytes_total")),
               rx.get("audio_chunks_total") or 0, fmt_bytes(rx.get("audio_bytes_total"))),
            "PC 侧丢弃  : %s" % drop_txt,
            "PC 解码帧  : %sx%s @ %.1ffps（%s）"
            % (live.get("w") or 0, live.get("h") or 0, float(live.get("fps") or 0),
               ("%s 前" % (live.get("rx_age"),) + "s") if live.get("rx_age") is not None
               else "还没解出过帧"),
        ]
        if err:
            lines.append("采样错误   : %s" % err)
        self.lbl_detail.config(text="\n".join(lines))
        self.lbl_foot.config(
            text="采样 %s ｜ 每 %.1fs 一次 ｜ 曲线 %d 点"
                 % (time.strftime("%H:%M:%S"), self.interval, self.graph_n))
        self._draw_graph()

    # ── 曲线 ──────────────────────────────────────────────────────────
    def _draw_graph(self):
        cv = self.cv
        try:
            w, h = int(cv.winfo_width()), int(cv.winfo_height())
        except Exception:
            return
        if w < 40 or h < 30:
            return
        cv.delete("all")
        with self._lock:
            samples = list(self._samples)
            vmax = self._rate_max
        pad_l, pad_b, pad_t = 46, 16, 8
        gw, gh = w - pad_l - 8, h - pad_b - pad_t
        if gw < 10 or gh < 10:
            return
        # 网格 + 纵轴刻度（KB/s）
        for i in range(5):
            y = pad_t + gh * i / 4.0
            cv.create_line(pad_l, y, pad_l + gw, y, fill="#20242b")
            kb = vmax * (1 - i / 4.0) / 1024.0
            cv.create_text(pad_l - 4, y, text=("%.0f" % kb), anchor="e",
                           fill=DIM, font=self.f_mono)
        cv.create_text(6, pad_t - 2, text="KB/s", anchor="nw", fill=DIM, font=self.f_mono)
        if len(samples) >= 2:
            n = float(self.graph_n - 1) if self.graph_n > 1 else 1.0
            x0 = pad_l
            step = gw / n
            base = pad_t + gh
            for idx, key, color in ((1, "v", VID), (2, "a", AUD)):
                pts = []
                for i, s in enumerate(samples):
                    x = x0 + i * step
                    y = base - (s[idx] / vmax) * gh
                    pts.extend((x, max(pad_t, min(base, y))))
                if len(pts) >= 4:
                    cv.create_line(*pts, fill=color, width=2, smooth=False)
        cv.create_text(pad_l + 6, pad_t + 4,
                       text="■ 视频 /upload    ■ 音频 /audio", anchor="nw", fill=DIM,
                       font=self.f_mono)
        cv.create_text(pad_l + gw - 4, pad_t + 4,
                       text="最近 %ds" % int(len(samples) * self.interval),
                       anchor="ne", fill=DIM, font=self.f_mono)


def main():
    ap = argparse.ArgumentParser(description="手机→电脑 上传速率监视器（tkinter）")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=5423, help="投屏服务端口（默认 5423）")
    ap.add_argument("--interval", type=float, default=0.5, help="采样周期秒（默认 0.5）")
    ap.add_argument("--json", action="store_true", help="只打印一次 /status 的 rx 段后退出")
    args = ap.parse_args()

    if args.json:
        from urllib import request as urlreq
        req = urlreq.Request("http://%s:%d/status" % (args.host, args.port),
                             headers={"Authorization": "Bearer %s" % read_token()})
        try:
            with urlreq.urlopen(req, timeout=3.0) as resp:
                st = json.loads(resp.read().decode("utf-8", "replace"))
        except Exception as e:
            print("!! 取 /status 失败：%r（投屏服务没起来？）" % (e,))
            return 2
        print(json.dumps({"mirror_mode": st.get("mirror_mode"),
                          "capture_video": st.get("capture_video"),
                          "rx": st.get("rx")}, ensure_ascii=False, indent=2))
        return 0

    root = tk.Tk()
    MonitorApp(root, host=args.host, port=args.port, interval=args.interval)
    root.mainloop()
    return 0


if __name__ == "__main__":
    sys.exit(main())
