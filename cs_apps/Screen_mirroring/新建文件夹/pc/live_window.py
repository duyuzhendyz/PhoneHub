"""
电脑端的"手机屏幕"窗口 —— 投屏过程中实时显示手机画面。

用法：
    python live_window.py [端口]        默认端口 5423
    （推荐用 pythonw.exe 启动，不会带一个黑色控制台窗口）

特性：
  · 置顶常驻，可以拖动到屏幕任意位置
  · 自适应窗口大小（画面按比例缩放，不变形）
  · 顶部状态条：分辨率 / 实际显示帧率 / 帧大小 / 连接状态
  · Esc 关闭；F 切换全屏；T 切换置顶
  · 帧是直接从 PC 端服务的 /stream 拿的原始 JPEG，不解码重编码，延迟很低
"""

import io
import os
import re
import sys
import threading
import time

import tkinter as tk

import requests
from PIL import Image, ImageTk

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else int(
    os.environ.get("PHONEHUB_MIRROR_PORT", "5423"))
BASE = "http://127.0.0.1:%d" % PORT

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
            with session.get(BASE + "/stream", stream=True, timeout=(5, 15)) as r:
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


# ── 界面 ─────────────────────────────────────────────────
class LiveWindow:

    def __init__(self):
        self.root = tk.Tk()
        self.root.title("手机屏幕 · 实时")
        self.root.configure(bg=BG)
        self.root.attributes("-topmost", True)
        self.root.minsize(240, 360)
        self.root.geometry("420x920")
        self._place_right()

        self.root.bind("<Escape>", lambda e: self.close())
        self.root.bind("f", lambda e: self.toggle_fullscreen())
        self.root.bind("t", lambda e: self.toggle_topmost())
        self.root.protocol("WM_DELETE_WINDOW", self.close)

        self.bar = tk.Label(
            self.root, text="正在连接...", bg=BG_BAR, fg=FG_DIM,
            anchor="w", padx=10, pady=4, font=("Consolas", 9))
        self.bar.pack(side="top", fill="x")

        self.screen = tk.Label(
            self.root,
            text="等待手机画面\n\n请在手机上点「② 开始投屏录制」",
            bg=BG, fg=FG_DIM, font=("Microsoft YaHei UI", 11), justify="center")
        self.screen.pack(side="top", fill="both", expand=True)

        self.last_seq = -1
        self.photo = None
        self.shown = 0
        self.fps_win_start = time.time()
        self.fps = 0.0
        self.frame_size = (0, 0)
        self.frame_kb = 0.0
        self.first_frame = True
        self.blank_since = time.time()

    def _place_right(self):
        """默认贴在屏幕右侧，像个立在旁边的手机"""
        self.root.update_idletasks()
        sw = self.root.winfo_screenwidth()
        sh = self.root.winfo_screenheight()
        w, h = 420, min(920, int(sh * 0.88))
        self.root.geometry("%dx%d+%d+%d" % (w, h, max(sw - w - 40, 0), max((sh - h) // 2, 0)))

    def toggle_topmost(self):
        cur = bool(self.root.attributes("-topmost"))
        self.root.attributes("-topmost", not cur)

    def toggle_fullscreen(self):
        self.root.attributes("-fullscreen", not bool(self.root.attributes("-fullscreen")))

    def close(self):
        global RUNNING
        RUNNING = False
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

        self.update_bar(snap)
        self.root.after(20, self.tick)

    def render(self, jpeg):
        try:
            img = Image.open(io.BytesIO(jpeg))
        except Exception:
            return

        if self.first_frame:
            self.first_frame = False
            self._fit_window_to(img.width, img.height)
            # 首帧打一条到 stdout，方便自动化验证（pythonw 下无处输出，无影响）
            print("[窗口] 已显示第一帧 %dx%d" % (img.width, img.height), flush=True)

        avail_w = max(self.screen.winfo_width(), 1)
        avail_h = max(self.screen.winfo_height(), 1)
        ratio = min(avail_w / float(img.width), avail_h / float(img.height))
        tw = max(int(img.width * ratio), 1)
        th = max(int(img.height * ratio), 1)

        # 尺寸刚好一致就跳过缩放（解码本身也要几毫秒，能省一步是一步）
        if (tw, th) == img.size:
            self.photo = ImageTk.PhotoImage(img)
        else:
            self.photo = ImageTk.PhotoImage(img.resize((tw, th), Image.BILINEAR))
        self.screen.configure(image=self.photo, text="")
        self.screen.image = self.photo       # 必须留引用，否则会被回收

        self.frame_size = img.size
        self.frame_kb = len(jpeg) / 1024.0
        self.shown += 1
        self.blank_since = time.time()

        span = time.time() - self.fps_win_start
        if span >= 1.0:
            self.fps = self.shown / span
            self.shown = 0
            self.fps_win_start = time.time()

    def _fit_window_to(self, fw, fh):
        """第一次收到画面时，把窗口调成手机的比例"""
        sh = self.root.winfo_screenheight()
        sw = self.root.winfo_screenwidth()
        target_h = min(int(sh * 0.88), 1000)
        target_w = int(target_h * fw / float(fh)) + 2
        x = max(sw - target_w - 40, 0)
        y = max((sh - target_h - 30) // 2, 0)
        self.root.geometry("%dx%d+%d+%d" % (target_w, target_h + 24, x, y))

    def update_bar(self, snap):
        parts = []
        if self.frame_size[0]:
            parts.append("%dx%d" % self.frame_size)
            parts.append("%.1f fps" % self.fps)
            parts.append("%.1f KB" % self.frame_kb)

        age = time.time() - self.blank_since if self.frame_size[0] else None
        if not snap["connected"]:
            status, color = "PC 服务未连接", FG_BAD
        elif self.frame_size[0] == 0:
            status, color = "等待手机画面...", FG_DIM
        elif age is not None and age > 2.0:
            status, color = "画面静止", FG_DIM
        else:
            status, color = "接收中", FG_OK

        text = "  ".join(parts + [status])
        self.bar.configure(text=text, fg=color)
        self.root.title("手机屏幕 · 实时" + ("  " + " ".join(parts) if parts else ""))

    def run(self):
        t = threading.Thread(target=reader_thread, daemon=True)
        t.start()
        self.root.after(20, self.tick)
        self.root.mainloop()


if __name__ == "__main__":
    LiveWindow().run()
