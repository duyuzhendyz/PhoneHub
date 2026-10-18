# -*- coding: utf-8 -*-
"""
PhoneHub 副屏测试 · 电脑端服务
=================================
把电脑屏幕实时投到手机上，手机全屏显示并可用手指直接操控电脑鼠标。
**独立测试程序**，端口 5433，不依赖主程序（PhoneHub）。

运行：
    python server.py
    # 电脑上自测：  浏览器打开 http://localhost:5433/
    # 手机上使用：  App 里填电脑 IP + 端口 5433（打开 /m 页）

设计要点
--------
1. 抓屏：mss 抓取**指定显示器** → 缩到 MAX_WIDTH → JPEG。
   传输用 MJPEG（multipart/x-mixed-replace），浏览器/WebView 一张 <img> 就能放，
   手机传过来的就是最终字节，PC 端不做二次编解码。
2. 显示器可选：默认主屏。装了「虚拟显示器驱动」后，系统会多出一块显示器，
   在这里选中它 → 电脑桌面就能**扩展到手机**（真·副屏，可以把窗口拖过去）。
3. 触摸/鼠标：ctypes SendInput 注入。坐标一律用**归一化 0..1**（相对当前抓取的
   那块屏），与分辨率、缩放完全解耦；多显示器用 MOUSEEVENTF_VIRTUALDESK 映射到
   整个虚拟桌面，避免"点副屏跑到主屏"。
4. 有客户端连接才抓屏，没人看就待机（省 CPU）。

环境变量（都可选）
------------------
PHONEHUB_SS_PORT     端口，默认 5433
PHONEHUB_SS_MONITOR  默认抓取的显示器序号（1=主屏），默认 1
PHONEHUB_SS_WIDTH    降采样目标宽度，默认 1280
PHONEHUB_SS_QUALITY  JPEG 质量，默认 72
PHONEHUB_SS_FPS      目标帧率，默认 60
PHONEHUB_SS_DRY_RUN  =1 时不真的注入鼠标（供无头自测）
"""

import io
import os
import time
import ctypes
import shutil
import logging
import threading
import subprocess

from flask import Flask, Response, request, jsonify

# ==================== 配置 ====================

HOST = os.environ.get("PHONEHUB_SS_HOST", "0.0.0.0")
PORT = int(os.environ.get("PHONEHUB_SS_PORT", "5433"))
FPS = int(os.environ.get("PHONEHUB_SS_FPS", "30"))
MAX_WIDTH = int(os.environ.get("PHONEHUB_SS_WIDTH", "1024"))
JPEG_QUALITY = int(os.environ.get("PHONEHUB_SS_QUALITY", "55"))
# ffmpeg 后端的画质（-q:v，2~31，越小越清晰）。8 ≈ 每帧 70KB@1024
QSCALE = int(os.environ.get("PHONEHUB_SS_QSCALE", "8"))
# 抓屏后端：auto / ffmpeg / mss
BACKEND = os.environ.get("PHONEHUB_SS_BACKEND", "auto").lower()
DRY_RUN = os.environ.get("PHONEHUB_SS_DRY_RUN", "0") == "1"
# 压测用：无视"有没有人看"，一直抓屏（测真实抓屏帧率）
ALWAYS_CAPTURE = os.environ.get("PHONEHUB_SS_ALWAYS", "0") == "1"
DEFAULT_MONITOR = int(os.environ.get("PHONEHUB_SS_MONITOR", "1"))

logging.basicConfig(level=logging.INFO, format="%(asctime)s [副屏] %(levelname)s %(message)s")
logger = logging.getLogger("phonehub-secondscreen")

# ==================== 共享状态 ====================

_state_lock = threading.Lock()
_latest_frame = None          # 最新一帧 JPEG 字节
_frame_w = 0                  # 当前帧宽（降采样后）
_frame_h = 0                  # 当前帧高
_frame_ts = 0.0               # 最新帧时间戳
_frame_seq = 0                # 帧序号（单调递增；比时间戳可靠，Windows 上 time.time() 只有 ~15ms 粒度）
_capture_fps = 0.0            # 实测抓屏帧率（诊断用）
_monitor_index = DEFAULT_MONITOR
_monitor_rect = None          # 当前显示器矩形 [left, top, width, height]
_monitor_list = []            # 显示器列表（快照）
_backend_name = "?"           # 实际使用的抓屏后端
_sct = None                   # mss 实例（定时重建，以便发现热插拔的显示器）
_sct_born = 0.0

_clients_lock = threading.Lock()
_active_clients = 0

# 鼠标指示位置（归一化），供网页画准星
_cursor_nx = 0.5
_cursor_ny = 0.5


def _has_clients():
    if ALWAYS_CAPTURE:
        return True
    with _clients_lock:
        return _active_clients > 0


# ==================== DPI / 屏幕度量 ====================

def make_dpi_aware():
    """声明进程 DPI 感知：截图与鼠标坐标统一为物理像素，避免缩放导致准星偏移。"""
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
    except Exception:
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass


def virtual_desktop():
    """整个虚拟桌面（所有显示器合并）的 left/top/width/height（物理像素）。"""
    u = ctypes.windll.user32
    x = u.GetSystemMetrics(76)   # SM_XVIRTUALSCREEN
    y = u.GetSystemMetrics(77)   # SM_YVIRTUALSCREEN
    w = u.GetSystemMetrics(78)   # SM_CXVIRTUALSCREEN
    h = u.GetSystemMetrics(79)   # SM_CYVIRTUALSCREEN
    if w <= 0 or h <= 0:
        x, y, w, h = 0, 0, u.GetSystemMetrics(0), u.GetSystemMetrics(1)
    return x, y, w, h


# ==================== 抓屏线程 ====================

def _resample_lanczos():
    """Pillow 9.1+ 用 Image.Resampling.LANCZOS，老版本用 Image.LANCZOS。"""
    from PIL import Image
    try:
        return Image.Resampling.LANCZOS
    except AttributeError:
        return Image.LANCZOS


def _shot_buffer(shot):
    """拿 mss 的原始 BGRA 缓冲。

    ⚠️ 用 `shot.raw`（bytearray）而不是 `shot.bgra`（bytes(self.raw)）——
    后者每帧要多拷 4MB，本机实测约 20ms/帧，是纯浪费。
    """
    raw = getattr(shot, "raw", None)
    if raw is None:
        raw = shot.bgra
    return raw


def _encode_cv2(shot):
    """cv2 路径：BGRA → BGR → 缩放 → JPEG。比 PIL 快数倍（走 SSE）。"""
    import numpy as np
    import cv2
    w, h = shot.width, shot.height
    frame = np.frombuffer(_shot_buffer(shot), dtype=np.uint8).reshape(h, w, 4)
    frame = cv2.cvtColor(frame, cv2.COLOR_BGRA2BGR)
    if w > MAX_WIDTH:
        scale = MAX_WIDTH / float(w)
        frame = cv2.resize(frame, (MAX_WIDTH, max(1, int(h * scale))),
                           interpolation=cv2.INTER_LINEAR)
    ok, buf = cv2.imencode(".jpg", frame, [int(cv2.IMWRITE_JPEG_QUALITY), JPEG_QUALITY])
    if not ok:
        return None, 0, 0
    return buf.tobytes(), frame.shape[1], frame.shape[0]


def _encode_pil(shot, resample):
    """PIL 兜底路径（没装 cv2 时用）。"""
    from PIL import Image
    w, h = shot.width, shot.height
    img = Image.frombytes("RGB", (w, h), _shot_buffer(shot), "raw", "BGRX")
    if w > MAX_WIDTH:
        scale = MAX_WIDTH / float(w)
        img = img.resize((MAX_WIDTH, max(1, int(h * scale))), resample)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=JPEG_QUALITY)
    return buf.getvalue(), img.width, img.height


def _ensure_sct():
    """按需创建/重建 mss 实例（每 2 秒重建一次，能发现热插拔的显示器）。"""
    global _sct, _sct_born, _monitor_list
    now = time.time()
    if _sct is not None and (now - _sct_born) < 2.0:
        return _sct
    try:
        if _sct is not None:
            try:
                _sct.close()
            except Exception:
                pass
        import mss
        _sct = mss.mss()
        _sct_born = now
        # monitors[0] 是所有屏的并集，1..N 才是每块屏；对外只暴露 1..N
        mons = []
        for i in range(1, len(_sct.monitors)):
            m = _sct.monitors[i]
            mons.append({
                "index": i,
                "left": m["left"], "top": m["top"],
                "width": m["width"], "height": m["height"],
            })
        _monitor_list = mons
    except Exception as e:
        logger.warning("初始化 mss 失败: %s", e)
        _sct = None
    return _sct


def _current_monitor():
    """返回 (monitor_dict, index)；索引越界时回退到主屏(1)。"""
    sct = _ensure_sct()
    if sct is None:
        return None, 0
    n = len(sct.monitors)          # 含 index 0
    idx = _monitor_index
    if idx < 1 or idx >= n:
        idx = 1 if n > 1 else 0
    if idx == 0:
        return None, 0
    return sct.monitors[idx], idx


def _bump_fps(win):
    """帧率统计窗口：win = [起始时刻, 帧数]"""
    global _capture_fps
    win[1] += 1
    if win[1] >= 10:
        now = time.time()
        if now - win[0] > 0:
            _capture_fps = win[1] / (now - win[0])
        win[0], win[1] = now, 0


def _store_frame(data, fw, fh, rect):
    global _latest_frame, _frame_w, _frame_h, _frame_ts, _frame_seq, _monitor_rect
    with _state_lock:
        _latest_frame = data
        _frame_w, _frame_h = fw, fh
        _frame_ts = time.time()
        _frame_seq += 1
        if rect is not None:
            _monitor_rect = rect


# ---------- 后端 A：mss + cv2（纯 Python，无外部依赖）----------

def mss_loop():
    global _latest_frame, _frame_w, _frame_h, _frame_ts, _monitor_rect, _capture_fps
    resample = _resample_lanczos()
    use_cv2 = True
    try:
        import cv2  # noqa: F401
    except ImportError:
        use_cv2 = False
        logger.info("未装 opencv，改用 Pillow 编码（帧率会低一些）")
    delay = 1.0 / max(1, FPS)
    win = [time.time(), 0]
    while True:
        try:
            if not _has_clients():
                time.sleep(0.3)
                win[0], win[1] = time.time(), 0
                continue
            mon, idx = _current_monitor()
            if mon is None:
                time.sleep(0.3)
                continue
            sct = _sct
            t0 = time.time()
            shot = sct.grab(mon)
            if use_cv2:
                data, fw, fh = _encode_cv2(shot)
            else:
                data, fw, fh = _encode_pil(shot, resample)
            if data:
                _store_frame(data, fw, fh,
                             (mon["left"], mon["top"], mon["width"], mon["height"]))
                _bump_fps(win)
            dt = time.time() - t0
            if dt < delay:
                time.sleep(delay - dt)
        except Exception as e:
            logger.warning("抓屏失败: %s", e)
            time.sleep(0.1)


# ---------- 后端 B：ffmpeg gdigrab（C 实现，快得多）----------

def _find_ffmpeg():
    """优先 PATH，其次几个常见位置。找不到返回 None。"""
    exe = shutil.which("ffmpeg")
    if exe:
        return exe
    for p in (
        r"D:\Program Files\ffmpeg-master-latest-win64-gpl-shared\bin\ffmpeg.exe",
        r"C:\ffmpeg\bin\ffmpeg.exe",
        r"F:\ffmpeg\bin\ffmpeg.exe",
        os.path.join(os.path.dirname(os.path.abspath(__file__)), "ffmpeg", "bin", "ffmpeg.exe"),
    ):
        if os.path.isfile(p):
            return p
    return None


def _ffmpeg_args(exe, mon):
    """构造 gdigrab 抓屏命令。mon 为 mss 的显示器 dict（提供区域坐标）。"""
    args = [exe, "-hide_banner", "-loglevel", "error",
            "-f", "gdigrab", "-framerate", str(FPS), "-draw_mouse", "1"]
    if mon is not None:
        args += ["-offset_x", str(mon["left"]), "-offset_y", str(mon["top"]),
                 "-video_size", "%dx%d" % (mon["width"], mon["height"])]
    args += ["-i", "desktop",
             "-vf", "scale=%d:-2" % MAX_WIDTH,
             "-q:v", str(QSCALE),
             "-f", "mjpeg", "-"]
    return args


def _jpeg_size(data):
    """从 JPEG 里读宽高（扫 SOF0/SOF1/SOF2）。失败返回 (0,0)。"""
    i = 2
    n = len(data)
    while i + 9 < n:
        if data[i] != 0xFF:
            i += 1
            continue
        m = data[i + 1]
        if m in (0xC0, 0xC1, 0xC2):
            h = (data[i + 5] << 8) | data[i + 6]
            w = (data[i + 7] << 8) | data[i + 8]
            return w, h
        if m in (0xD8, 0x01) or 0xD0 <= m <= 0xD7:
            i += 2
            continue
        seg = (data[i + 2] << 8) | data[i + 3]
        i += 2 + seg
    return 0, 0


def ffmpeg_loop():
    """跑 ffmpeg 抓屏 → 从 stdout 解析 MJPEG 帧 → 存最新帧。

    没人看时杀掉 ffmpeg（省 CPU），有人看再拉起。ffmpeg 意外退出会自动重启。
    """
    exe = _find_ffmpeg()
    if not exe:
        logger.warning("没找到 ffmpeg，回退到 mss 抓屏")
        return mss_loop()
    logger.info("抓屏后端: ffmpeg (%s)", exe)
    SOI, EOI = b"\xff\xd8\xff", b"\xff\xd9"
    proc = None
    buf = bytearray()
    win = [time.time(), 0]
    mon_key = None

    def stop_proc():
        nonlocal proc
        if proc is not None:
            try:
                proc.kill()
                proc.stdout.close()
            except Exception:
                pass
            try:
                proc.wait(timeout=2)
            except Exception:
                pass
            proc = None

    try:
        while True:
            if not _has_clients():
                if proc is not None:
                    stop_proc()
                time.sleep(0.3)
                win[0], win[1] = time.time(), 0
                continue
            mon, idx = _current_monitor()
            if mon is None:
                time.sleep(0.3)
                continue
            rect = (mon["left"], mon["top"], mon["width"], mon["height"])
            # 换显示器 → 重启 ffmpeg
            if proc is not None and mon_key != rect:
                stop_proc()
            if proc is None:
                with _state_lock:
                    _monitor_rect = rect
                try:
                    proc = subprocess.Popen(_ffmpeg_args(exe, mon), stdout=subprocess.PIPE,
                                            stderr=subprocess.DEVNULL, bufsize=0)
                except Exception as e:
                    logger.warning("启动 ffmpeg 失败: %s", e)
                    time.sleep(1.0)
                    continue
                mon_key = rect
                buf = bytearray()
            chunk = proc.stdout.read(65536)
            if not chunk:
                # ffmpeg 退出（参数错误 / 被抓的屏没了）→ 重启
                logger.warning("ffmpeg 已退出，1 秒后重启")
                stop_proc()
                mon_key = None
                time.sleep(1.0)
                continue
            buf += chunk
            while True:
                i = buf.find(SOI)
                if i < 0:
                    del buf[:-3]
                    break
                j = buf.find(EOI, i + 3)
                if j < 0:
                    if i > 0:
                        del buf[:i]
                    break
                data = bytes(buf[i:j + 2])
                del buf[:j + 2]
                fw, fh = _jpeg_size(data)
                _store_frame(data, fw, fh, None)
                _bump_fps(win)
    except Exception as e:
        logger.warning("ffmpeg 抓屏线程异常: %s", e)
    finally:
        stop_proc()


def capture_loop():
    """按后端分发。"""
    global _backend_name
    if BACKEND == "mss":
        _backend_name = "mss"
        return mss_loop()
    if BACKEND == "ffmpeg":
        _backend_name = "ffmpeg"
        return ffmpeg_loop()
    # auto：有 ffmpeg 就用 ffmpeg
    if _find_ffmpeg():
        _backend_name = "ffmpeg"
        return ffmpeg_loop()
    _backend_name = "mss"
    logger.info("抓屏后端: mss + cv2（没找到 ffmpeg）")
    return mss_loop()


# ==================== 鼠标注入 ====================

def _send_mouse(flags, mx=0, my=0, wheel=0):
    """ctypes SendInput 注入一个鼠标事件。mx/my 为 0..65535 绝对坐标。"""
    if DRY_RUN:
        return
    from ctypes import wintypes

    u = ctypes.windll.user32

    class MOUSEINPUT(ctypes.Structure):
        _fields_ = [
            ("dx", wintypes.LONG), ("dy", wintypes.LONG),
            ("mouseData", wintypes.DWORD), ("dwFlags", wintypes.DWORD),
            ("time", wintypes.DWORD), ("dwExtraInfo", ctypes.POINTER(wintypes.ULONG)),
        ]

    class INPUT(ctypes.Structure):
        class _U(ctypes.Union):
            _fields_ = [("mi", MOUSEINPUT)]
        _anonymous_ = ("_u",)
        _fields_ = [("type", wintypes.DWORD), ("_u", _U)]

    i = INPUT()
    i.type = 0
    i.mi = MOUSEINPUT(dx=int(mx), dy=int(my), mouseData=int(wheel),
                      dwFlags=int(flags), time=0,
                      dwExtraInfo=ctypes.pointer(wintypes.ULONG(0)))
    u.SendInput(1, ctypes.byref(i), ctypes.sizeof(INPUT))


MOUSEEVENTF_MOVE = 0x0001
MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004
MOUSEEVENTF_RIGHTDOWN = 0x0008
MOUSEEVENTF_RIGHTUP = 0x0010
MOUSEEVENTF_WHEEL = 0x0800
MOUSEEVENTF_ABSOLUTE = 0x8000
MOUSEEVENTF_VIRTUALDESK = 0x4000


def _abs_coords(nx, ny):
    """归一化(相对当前显示器) → 0..65535(相对整个虚拟桌面)。"""
    with _state_lock:
        rect = _monitor_rect
    if rect is None:
        rect = (0, 0, ctypes.windll.user32.GetSystemMetrics(0),
                ctypes.windll.user32.GetSystemMetrics(1))
    mx, my, mw, mh = rect
    px = mx + max(0.0, min(1.0, nx)) * mw
    py = my + max(0.0, min(1.0, ny)) * mh
    vx, vy, vw, vh = virtual_desktop()
    ax = int((px - vx) / max(1, vw) * 65535)
    ay = int((py - vy) / max(1, vh) * 65535)
    return max(0, min(65535, ax)), max(0, min(65535, ay))


def perform_mouse(nx, ny, op, delta=0):
    """op: move / click / right / down / up / wheel"""
    global _cursor_nx, _cursor_ny
    ax, ay = _abs_coords(nx, ny)
    base = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK
    if op == "move":
        _send_mouse(base, ax, ay)
    elif op == "down":
        _send_mouse(base | MOUSEEVENTF_LEFTDOWN, ax, ay)
    elif op == "up":
        _send_mouse(base | MOUSEEVENTF_LEFTUP, ax, ay)
    elif op == "right":
        _send_mouse(base | MOUSEEVENTF_RIGHTDOWN, ax, ay)
        _send_mouse(base | MOUSEEVENTF_RIGHTUP, ax, ay)
    elif op == "wheel":
        _send_mouse(base | MOUSEEVENTF_WHEEL, ax, ay, int(delta) * 120)
    else:  # click
        _send_mouse(base | MOUSEEVENTF_LEFTDOWN, ax, ay)
        _send_mouse(base | MOUSEEVENTF_LEFTUP, ax, ay)
    if op != "wheel":
        _cursor_nx, _cursor_ny = nx, ny


# ==================== Flask ====================

app = Flask(__name__)


@app.route("/")
def index():
    """电脑端自测页（浏览器打开即可验证服务是否正常）。"""
    return DESKTOP_PAGE


@app.route("/m")
def mobile():
    """手机端全屏页（Android App 的 WebView 加载这个）。"""
    return MOBILE_PAGE


@app.route("/stream")
def stream():
    def gen():
        global _active_clients
        with _clients_lock:
            _active_clients += 1
        try:
            last_seq = -1
            while True:
                with _state_lock:
                    data = _latest_frame
                    seq = _frame_seq
                if data:
                    # 只在有新帧时才吐（静止画面不重复灌，省带宽）
                    if seq != last_seq:
                        last_seq = seq
                        yield (b"--frame\r\nContent-Type: image/jpeg\r\n"
                               b"Content-Length: " + str(len(data)).encode() + b"\r\n\r\n"
                               + data + b"\r\n")
                    else:
                        time.sleep(0.004)
                else:
                    time.sleep(0.02)
        finally:
            with _clients_lock:
                _active_clients = max(0, _active_clients - 1)

    return Response(gen(), mimetype="multipart/x-mixed-replace; boundary=frame")


@app.route("/frame.jpg")
def frame_jpg():
    with _state_lock:
        data = _latest_frame
    if not data:
        return Response(status=503)
    return Response(data, mimetype="image/jpeg")


@app.route("/api/screen")
def api_screen():
    _ensure_sct()          # 确保显示器列表已就绪（不依赖是否有人在看）
    with _state_lock:
        return jsonify({
            "monitor": _monitor_index,
            "monitors": _monitor_list,
            "frame_w": _frame_w,
            "frame_h": _frame_h,
            "fps": round(_capture_fps, 1),
            "backend": _backend_name,
            "clients": _active_clients,
        })


@app.route("/api/monitor", methods=["POST"])
def api_monitor():
    """切换抓取的显示器：{"index": 2}"""
    global _monitor_index
    try:
        data = request.get_json(force=True, silent=True) or {}
        idx = int(data.get("index", 1))
    except Exception:
        return jsonify({"status": "error", "msg": "bad index"}), 400
    global _sct
    with _state_lock:
        _sct = None            # 强制重建，拿到最新显示器列表
        _monitor_index = idx
    logger.info("切换显示器 -> %d", idx)
    return jsonify({"status": "ok", "monitor": idx})


@app.route("/api/cursor")
def api_cursor():
    """真实鼠标位置（相对当前显示器，归一化）。"""
    try:
        from ctypes import wintypes

        class POINT(ctypes.Structure):
            _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]
        pt = POINT()
        if ctypes.windll.user32.GetCursorPos(ctypes.byref(pt)):
            with _state_lock:
                rect = _monitor_rect
            if rect:
                mx, my, mw, mh = rect
                nx = (pt.x - mx) / float(mw)
                ny = (pt.y - my) / float(mh)
                return jsonify({"x": max(0.0, min(1.0, nx)), "y": max(0.0, min(1.0, ny))})
    except Exception:
        pass
    return jsonify({"x": _cursor_nx, "y": _cursor_ny})


@app.route("/api/mouse", methods=["POST"])
def api_mouse():
    try:
        d = request.get_json(force=True, silent=True) or {}
        nx = float(d.get("x", _cursor_nx))
        ny = float(d.get("y", _cursor_ny))
        op = str(d.get("op", "click"))
        delta = int(d.get("delta", 0))
        perform_mouse(nx, ny, op, delta)
        return jsonify({"status": "ok"})
    except Exception as e:
        logger.warning("鼠标操作失败: %s", e)
        return jsonify({"status": "error", "msg": str(e)}), 400


# ==================== 页面 ====================

DESKTOP_PAGE = """<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="UTF-8">
<title>副屏测试 · 电脑端</title>
<style>
  html,body{margin:0;height:100%;background:#111;color:#ddd;font:14px system-ui,sans-serif;}
  #top{padding:10px 14px;background:#1c1c1c;display:flex;align-items:center;}
  #top b{font-size:16px;margin-right:16px;}
  select,button{background:#2a2a2a;color:#eee;border:1px solid #444;border-radius:6px;padding:6px 10px;font-size:14px;margin-right:8px;}
  #stat{margin-left:auto;color:#8f8;}
  #box{position:absolute;left:0;right:0;top:48px;bottom:0;display:flex;align-items:center;justify-content:center;background:#000;}
  #screen{max-width:100%;max-height:100%;}
</style></head><body>
<div id="top">
  <b>副屏测试 · 电脑端</b>
  <label>显示器</label><select id="mon"></select>
  <button id="reload">刷新列表</button>
  <span id="stat">连接中…</span>
</div>
<div id="box"><img id="screen" src="/stream" alt=""></div>
<script>
function loadMons(){
  fetch('/api/screen',{cache:'no-store'}).then(function(r){return r.json();}).then(function(d){
    var sel=document.getElementById('mon'); sel.innerHTML='';
    (d.monitors||[]).forEach(function(m){
      var o=document.createElement('option');
      o.value=m.index;
      o.text='显示器 '+m.index+'  ('+m.width+'x'+m.height+')';
      if(m.index===d.monitor) o.selected=true;
      sel.appendChild(o);
    });
    document.getElementById('stat').textContent='帧 '+d.frame_w+'x'+d.frame_h+' · '+d.fps+' fps · '+d.backend+' · 观看 '+d.clients;
  }).catch(function(){});
}
document.getElementById('mon').addEventListener('change',function(){
  fetch('/api/monitor',{method:'POST',headers:{'Content-Type':'application/json'},
    body:JSON.stringify({index:parseInt(this.value,10)})}).then(loadMons);
});
document.getElementById('reload').addEventListener('click',loadMons);
setInterval(loadMons,2000); loadMons();
</script></body></html>
"""

MOBILE_PAGE = """<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover">
<title>副屏</title>
<style>
  html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden;}
  *{-webkit-user-select:none;user-select:none;-webkit-tap-highlight-color:transparent;box-sizing:border-box;}
  #wrap{position:fixed;left:0;top:0;right:0;bottom:0;overflow:hidden;background:#000;}
  #screen{position:absolute;left:50%;top:50%;transform:translate(-50%,-50%);
          max-width:100%;max-height:100%;-webkit-user-drag:none;}
  #wrap.cover #screen{width:100%;height:100%;max-width:none;max-height:none;object-fit:cover;}
  #hud{position:absolute;left:8px;top:8px;color:#0f0;font:12px monospace;
       background:rgba(0,0,0,.45);padding:3px 7px;border-radius:6px;z-index:9;pointer-events:none;}
  #dot{position:absolute;width:20px;height:20px;margin:-10px 0 0 -10px;border-radius:50%;
       border:2px solid #0f0;box-shadow:0 0 8px #0f0;pointer-events:none;z-index:8;opacity:0;}
  #bar{position:absolute;left:0;right:0;bottom:0;display:flex;
       background:rgba(18,18,18,.92);padding:6px;z-index:10;}
  #bar.hidden{display:none;}
  .b{flex:1;height:42px;margin:0 3px;border:none;border-radius:8px;
     background:#2d2d2d;color:#eee;font-size:14px;}
  .b:active{background:#3d3d3d;}
  #tab{position:absolute;right:10px;bottom:56px;width:40px;height:40px;border-radius:50%;
       background:rgba(60,60,60,.6);color:#ccc;border:none;font-size:18px;z-index:11;display:none;}
</style></head><body>
<div id="wrap">
  <img id="screen" src="/stream" alt="">
  <div id="hud">连接中…</div>
  <div id="dot"></div>
  <button id="tab">≡</button>
  <div id="bar" class="hidden">
    <button class="b" id="bR">右键</button>
    <button class="b" id="bFit">适应</button>
    <button class="b" id="bHide">隐藏</button>
  </div>
</div>
<script>
var img=document.getElementById('screen');
var hud=document.getElementById('hud');
var dot=document.getElementById('dot');
var wrap=document.getElementById('wrap');
var bar=document.getElementById('bar');
var tab=document.getElementById('tab');
var cursorX=0.5, cursorY=0.5;

function post(obj){
  fetch('/api/mouse',{method:'POST',headers:{'Content-Type':'application/json'},
    body:JSON.stringify(obj)}).catch(function(){});
}
function showDot(nx,ny){
  var r=img.getBoundingClientRect();
  dot.style.left=(r.left+nx*r.width)+'px';
  dot.style.top =(r.top +ny*r.height)+'px';
  dot.style.opacity=1;
}
function toNorm(clientX,clientY){
  var r=img.getBoundingClientRect();
  var nx=(clientX-r.left)/r.width;
  var ny=(clientY-r.top)/r.height;
  return [Math.max(0,Math.min(1,nx)),Math.max(0,Math.min(1,ny))];
}

// 画面状态轮询
setInterval(function(){
  fetch('/api/screen',{cache:'no-store'}).then(function(r){return r.json();}).then(function(d){
    hud.textContent=d.frame_w+'x'+d.frame_h+' · '+d.fps+'fps · 显示器 '+d.monitor;
  }).catch(function(){});
},1500);

// ---- 单指：直接触摸（按下=左键按下，移动=移动，抬起=左键抬起）----
var dragging=false, lastTwo=null;
function onStart(e){
  if(e.touches.length===1){
    dragging=true;
    var t=e.touches[0];
    var p=toNorm(t.clientX,t.clientY);
    cursorX=p[0]; cursorY=p[1];
    showDot(p[0],p[1]);
    post({x:p[0],y:p[1],op:'down'});
    e.preventDefault();
  } else if(e.touches.length===2){
    dragging=false;
    post({x:cursorX,y:cursorY,op:'up'});   // 先松开左键
    var a=e.touches[0], b=e.touches[1];
    lastTwo=(a.clientY+b.clientY)/2;
    e.preventDefault();
  }
}
function onMove(e){
  if(e.touches.length===1 && dragging){
    var t=e.touches[0];
    var p=toNorm(t.clientX,t.clientY);
    cursorX=p[0]; cursorY=p[1];
    showDot(p[0],p[1]);
    post({x:p[0],y:p[1],op:'move'});
    e.preventDefault();
  } else if(e.touches.length===2){
    var a=e.touches[0], b=e.touches[1];
    var y=(a.clientY+b.clientY)/2;
    if(lastTwo!==null){
      var dy=y-lastTwo;
      if(Math.abs(dy)>8){
        post({x:cursorX,y:cursorY,op:'wheel',delta:(dy>0?-1:1)});
        lastTwo=y;
      }
    }
    e.preventDefault();
  }
}
function onEnd(e){
  if(dragging){
    post({x:cursorX,y:cursorY,op:'up'});
    dragging=false;
  }
  lastTwo=null;
  e.preventDefault();
}
wrap.addEventListener('touchstart',onStart,{passive:false});
wrap.addEventListener('touchmove',onMove,{passive:false});
wrap.addEventListener('touchend',onEnd,{passive:false});
wrap.addEventListener('touchcancel',onEnd,{passive:false});

// ---- 按钮 ----
document.getElementById('bR').addEventListener('click',function(){
  post({x:cursorX,y:cursorY,op:'right'});
});
document.getElementById('bFit').addEventListener('click',function(){
  if(wrap.className==='cover'){ wrap.className=''; this.textContent='适应'; }
  else { wrap.className='cover'; this.textContent='填充'; }
});
document.getElementById('bHide').addEventListener('click',function(){
  bar.className='hidden'; tab.style.display='block';
});
tab.addEventListener('click',function(){
  bar.className=''; tab.style.display='none';
});
</script></body></html>
"""


# ==================== 启动 ====================

def main():
    make_dpi_aware()
    threading.Thread(target=capture_loop, daemon=True).start()
    logger.info("副屏服务已启动: http://localhost:%d/  (手机用 /m)", PORT)
    logger.info("显示器: %s", _monitor_list or "(待抓屏后刷新)")
    if DRY_RUN:
        logger.info("DRY_RUN=1：鼠标注入已禁用（自测模式）")
    # 用 Flask 自带服务器（threaded），MJPEG 长连接最稳
    app.run(host=HOST, port=PORT, threaded=True)


if __name__ == "__main__":
    main()
