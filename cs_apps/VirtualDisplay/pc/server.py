# -*- coding: utf-8 -*-
"""
PhoneHub 真副屏（VirtualDisplay）· 电脑端服务
=============================================
让手机成为电脑**多出来的一块显示器**（扩展桌面，不是镜像）。

和隔壁 `cs_apps/SecondScreen`（镜像版）的区别：
  · SecondScreen = 抓主屏 → 手机看主屏（画面一样，不是多一块屏）
  · 本程序      = 电脑先有一块**虚拟显示器**（靠 IDD 驱动），桌面扩展到它上面，
                  再把**那一块**投给手机 → 窗口能真的拖到手机上

依赖一个虚拟显示器驱动（Indirect Display Driver）：
  · 本目录 `driver/` 里已带 **Virtual Display Driver (VDD)**（微软签名，IddCx 1.2，
    Win10 19045 可用），用 `install_vdd.bat` 一键安装。
  · 装好后系统会多出一块「Virtual Display Driver」显示器，在「显示设置」里设成
    **扩展**，桌面就变宽了。
  · 本服务负责：识别那块虚拟屏 → 抓它 → MJPEG 推给手机 → 手机触摸反过来控鼠标。

运行：
    python server.py
    # 电脑自测：  浏览器 http://localhost:5433/
    # 手机使用：  App 填电脑 IP + 端口 5433

环境变量
--------
PHONEHUB_VD_PORT      端口，默认 5433
PHONEHUB_VD_MONITOR   指定抓第几块显示器（默认 0 = 自动挑虚拟屏）
PHONEHUB_VD_WIDTH     降采样目标宽度，默认 1280
PHONEHUB_VD_FPS       目标帧率，默认 30
PHONEHUB_VD_QSCALE    ffmpeg -q:v（2~31，越小越清晰），默认 8
PHONEHUB_VD_BACKEND   auto / gdigrab / ddagrab / mss
PHONEHUB_VD_OUTPUT_IDX 强制 ddagrab 的 output_idx（主屏与虚拟屏同分辨率、自动探测歧义时用）
PHONEHUB_VD_SETTINGS  vdd_settings.xml 路径，默认 C:\\VirtualDisplayDriver\\vdd_settings.xml
PHONEHUB_VD_DRY_RUN   =1 时不真的注入鼠标（自测用）
PHONEHUB_VD_ALWAYS    =1 时无视有没有人看，一直抓屏（压测用）
"""

import io
import os
import re
import time
import ctypes
import shutil
import logging
import threading
import subprocess
from ctypes import wintypes

from flask import Flask, Response, request, jsonify

# ==================== 配置 ====================

HOST = os.environ.get("PHONEHUB_VD_HOST", "0.0.0.0")
PORT = int(os.environ.get("PHONEHUB_VD_PORT", "5433"))
FPS = int(os.environ.get("PHONEHUB_VD_FPS", "60"))
# 默认降采样到 960 宽：单帧体积更小 → 传输延迟更低、局域网抖动时不易掉帧。
# 注意：本机 gdigrab 在虚拟适配器上实测只有 ~24fps（与分辨率无关），
# 降低分辨率不会提高帧率，只会降低单帧大小与延迟。
MAX_WIDTH = int(os.environ.get("PHONEHUB_VD_WIDTH", "960"))
JPEG_QUALITY = int(os.environ.get("PHONEHUB_VD_QUALITY", "55"))
# QSCALE 是 ffmpeg -q:v（2~31，越大越省体积）。默认 10 比原来的 8 更省，
# 在手机小屏上肉眼几乎无差，但单帧体积从 ~72KB 降到 ~37KB。
QSCALE = int(os.environ.get("PHONEHUB_VD_QSCALE", "10"))
BACKEND = os.environ.get("PHONEHUB_VD_BACKEND", "auto").lower()
# ddagrab（DXGI Desktop Duplication）的 output_idx 自动探测；若主屏与虚拟屏同分辨率导致
# 探测歧义，可用 PHONEHUB_VD_OUTPUT_IDX 强制指定（先用 _probe_ddagrab.py 看哪个是虚拟屏）。
FORCE_OUTPUT_IDX = os.environ.get("PHONEHUB_VD_OUTPUT_IDX", "")
FORCE_OUTPUT_IDX = int(FORCE_OUTPUT_IDX) if (FORCE_OUTPUT_IDX and FORCE_OUTPUT_IDX.strip()) else None
DRY_RUN = os.environ.get("PHONEHUB_VD_DRY_RUN", "0") == "1"
ALWAYS_CAPTURE = os.environ.get("PHONEHUB_VD_ALWAYS", "0") == "1"
FORCE_MONITOR = int(os.environ.get("PHONEHUB_VD_MONITOR", "0"))   # 0 = 自动挑虚拟屏

VDD_SETTINGS = os.environ.get("PHONEHUB_VD_SETTINGS",
                              r"C:\VirtualDisplayDriver\vdd_settings.xml")
HERE = os.path.dirname(os.path.abspath(__file__))
DRIVER_DIR = os.path.join(os.path.dirname(HERE), "driver")

logging.basicConfig(level=logging.INFO, format="%(asctime)s [真副屏] %(levelname)s %(message)s")
logger = logging.getLogger("phonehub-virtualdisplay")

# ==================== 共享状态 ====================

_state_lock = threading.Lock()
_latest_frame = None
_frame_w = 0
_frame_h = 0
_frame_ts = 0.0
_frame_seq = 0
_capture_fps = 0.0
_monitor_index = FORCE_MONITOR     # 0 = 自动
_monitor_rect = None               # (left, top, w, h) 当前抓的那块屏
_monitor_list = []
_monitor_born = 0.0
_backend_name = "?"
_sct = None

_clients_lock = threading.Lock()
_active_clients = 0

_cursor_nx = 0.5
_cursor_ny = 0.5


def _has_clients():
    if ALWAYS_CAPTURE:
        return True
    with _clients_lock:
        return _active_clients > 0


# ==================== DPI / 显示器枚举 ====================

def make_dpi_aware():
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
    except Exception:
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass


class _RECT(ctypes.Structure):
    _fields_ = [("left", ctypes.c_long), ("top", ctypes.c_long),
                ("right", ctypes.c_long), ("bottom", ctypes.c_long)]


class _MONITORINFOEXW(ctypes.Structure):
    _fields_ = [("cbSize", wintypes.DWORD), ("rcMonitor", _RECT), ("rcWork", _RECT),
                ("dwFlags", wintypes.DWORD), ("szDevice", ctypes.c_wchar * 32)]


class _DISPLAY_DEVICEW(ctypes.Structure):
    _fields_ = [("cb", wintypes.DWORD), ("DeviceName", ctypes.c_wchar * 32),
                ("DeviceString", ctypes.c_wchar * 128), ("StateFlags", wintypes.DWORD),
                ("DeviceID", ctypes.c_wchar * 128), ("DeviceKey", ctypes.c_wchar * 128)]


# LPARAM 用 c_double（64 位、与指针同宽）—— 与已实测通过的枚举脚本保持一致
_MONITORENUMPROC = ctypes.WINFUNCTYPE(
    ctypes.c_int, ctypes.c_void_p, ctypes.c_void_p,
    ctypes.POINTER(_RECT), ctypes.c_double)

# 名字里带这些词 → 判定为虚拟显示器
_VIRTUAL_HINTS = ("virtual", "idd", "indirect", "mtt", "spacedesk", "oray", "parsec", "sunlogin")


def _looks_virtual(name):
    n = (name or "").lower()
    return any(k in n for k in _VIRTUAL_HINTS)


def _adapter_names():
    """\\.\\DISPLAYn -> 适配器友好名"""
    user32 = ctypes.windll.user32
    names = {}
    i = 0
    while True:
        dd = _DISPLAY_DEVICEW()
        dd.cb = ctypes.sizeof(_DISPLAY_DEVICEW)
        if not user32.EnumDisplayDevicesW(None, i, ctypes.byref(dd), 0):
            break
        names[dd.DeviceName] = dd.DeviceString
        i += 1
    return names


def enumerate_monitors():
    """枚举**已启用**的显示器，带名称 + 是否虚拟。"""
    user32 = ctypes.windll.user32
    found = []

    def cb(hmon, hdc, lprc, data):
        mi = _MONITORINFOEXW()
        mi.cbSize = ctypes.sizeof(_MONITORINFOEXW)
        if user32.GetMonitorInfoW(hmon, ctypes.byref(mi)):
            found.append(mi)
        return 1

    user32.EnumDisplayMonitors(0, 0, _MONITORENUMPROC(cb), 0)
    names = _adapter_names()

    out = []
    for idx, mi in enumerate(found, 1):
        r = mi.rcMonitor
        name = names.get(mi.szDevice, "")
        out.append({
            "index": idx,
            "device": mi.szDevice,
            "name": name,
            "left": r.left, "top": r.top,
            "width": r.right - r.left, "height": r.bottom - r.top,
            "primary": bool(mi.dwFlags & 1),
            "virtual": _looks_virtual(name),
        })
    return out


def list_monitors(force=False):
    """带 1.5 秒缓存的显示器列表。"""
    global _monitor_list, _monitor_born
    now = time.time()
    if force or not _monitor_list or (now - _monitor_born) > 1.5:
        try:
            _monitor_list = enumerate_monitors()
            _monitor_born = now
        except Exception as e:
            logger.warning("枚举显示器失败: %s", e)
    return _monitor_list


def current_monitor():
    """决定抓哪块屏：显式指定 > 自动挑虚拟屏 > 主屏 > 第一块。"""
    mons = list_monitors()
    if not mons:
        return None
    if _monitor_index:
        for m in mons:
            if m["index"] == _monitor_index:
                return m
    for m in mons:
        if m["virtual"]:
            return m
    for m in mons:
        if m["primary"]:
            return m
    return mons[0]


# ==================== 虚拟显示器驱动（VDD）控制 ====================

def _iter_display_adapters():
    """遍历所有显示适配器（含未启用的）。"""
    user32 = ctypes.windll.user32
    i = 0
    while True:
        dd = _DISPLAY_DEVICEW()
        dd.cb = ctypes.sizeof(_DISPLAY_DEVICEW)
        if not user32.EnumDisplayDevicesW(None, i, ctypes.byref(dd), 0):
            return
        yield dd
        i += 1


def vdd_device_present():
    """是否装了**本程序配套的 VDD**（MttVDD / "Virtual Display Driver"）。

    ⚠️ 不能只用 _looks_virtual：这台机器上还留着向日葵的 OrayIddDriver（孤儿驱动，
    没有配套软件去驱动它），会被误判成"驱动已装"。所以这里只认 VDD 自己。
    """
    for dd in _iter_display_adapters():
        desc = (dd.DeviceString or "")
        did = (dd.DeviceID or "").lower()
        if "mttvdd" in did or "virtual display driver" in desc.lower():
            return True, desc
    return False, ""


def other_virtual_adapters():
    """除 VDD 外，系统里其它虚拟显示适配器（比如 Oray/向日葵留下的）。"""
    out = []
    for dd in _iter_display_adapters():
        desc = dd.DeviceString or ""
        did = (dd.DeviceID or "").lower()
        if "mttvdd" in did or "virtual display driver" in desc.lower():
            continue
        if _looks_virtual(desc):
            out.append(desc)
    return out


def vdd_active():
    """虚拟显示器是否**已启用**（桌面真的多了一块）。"""
    return any(m["virtual"] for m in list_monitors(force=True))


def read_vdd_settings():
    """读回当前 vdd_settings.xml 里的关键值。"""
    if not os.path.isfile(VDD_SETTINGS):
        return None
    try:
        raw = open(VDD_SETTINGS, "r", encoding="utf-8", errors="replace").read()
    except OSError:
        return None
    out = {"path": VDD_SETTINGS, "count": None, "resolutions": []}
    m = re.search(r"<count>\s*(\d+)\s*</count>", raw)
    if m:
        out["count"] = int(m.group(1))
    for w, h, r in re.findall(
            r"<width>\s*(\d+)\s*</width>\s*<height>\s*(\d+)\s*</height>"
            r"(?:\s*<refresh_rate>\s*(\d+)\s*</refresh_rate>)?", raw):
        out["resolutions"].append({"width": int(w), "height": int(h),
                                   "refresh": int(r) if r else 60})
    return out


def write_vdd_settings(count, width, height, refresh, extra=None):
    """写 vdd_settings.xml。extra = [(w,h,r), ...] 附加分辨率。"""
    res = [(width, height, refresh)]
    for w, h, r in (extra or []):
        if (w, h, r) not in res:
            res.append((w, h, r))
    blocks = "\n".join(
        "        <resolution>\n"
        "            <width>%d</width>\n"
        "            <height>%d</height>\n"
        "            <refresh_rate>%d</refresh_rate>\n"
        "        </resolution>" % (w, h, r) for w, h, r in res)
    xml = """<?xml version='1.0' encoding='utf-8'?>
<vdd_settings>
    <monitors>
        <count>%d</count>
    </monitors>

    <gpu>
        <friendlyname>default</friendlyname>
    </gpu>

    <global>
        <g_refresh_rate>60</g_refresh_rate>
        <g_refresh_rate>90</g_refresh_rate>
        <g_refresh_rate>120</g_refresh_rate>
    </global>

    <resolutions>
%s
    </resolutions>

    <logging>
        <SendLogsThroughPipe>true</SendLogsThroughPipe>
        <logging>false</logging>
        <debuglogging>false</debuglogging>
    </logging>

    <colour>
        <SDR10bit>false</SDR10bit>
        <HDRPlus>false</HDRPlus>
        <ColourFormat>RGB</ColourFormat>
    </colour>

    <cursor>
        <HardwareCursor>true</HardwareCursor>
        <CursorMaxX>128</CursorMaxX>
        <CursorMaxY>128</CursorMaxY>
        <AlphaCursorSupport>true</AlphaCursorSupport>
        <XorCursorSupportLevel>2</XorCursorSupportLevel>
    </cursor>

    <edid>
        <CustomEdid>false</CustomEdid>
        <PreventSpoof>false</PreventSpoof>
        <EdidCeaOverride>false</EdidCeaOverride>
    </edid>

    <edid_integration>
        <enabled>false</enabled>
        <auto_configure_from_edid>false</auto_configure_from_edid>
        <edid_profile_path>EDID/monitor_profile.xml</edid_profile_path>
        <override_manual_settings>false</override_manual_settings>
        <fallback_on_error>true</fallback_on_error>
    </edid_integration>

    <hdr_advanced>
        <hdr10_static_metadata>
            <enabled>false</enabled>
            <max_display_mastering_luminance>1000.0</max_display_mastering_luminance>
            <min_display_mastering_luminance>0.05</min_display_mastering_luminance>
            <max_content_light_level>1000</max_content_light_level>
            <max_frame_avg_light_level>400</max_frame_avg_light_level>
        </hdr10_static_metadata>
        <color_primaries>
            <enabled>false</enabled>
            <red_x>0.640</red_x><red_y>0.330</red_y>
            <green_x>0.300</green_x><green_y>0.600</green_y>
            <blue_x>0.150</blue_x><blue_y>0.060</blue_y>
            <white_x>0.3127</white_x><white_y>0.3290</white_y>
        </color_primaries>
        <color_space>
            <enabled>false</enabled>
            <gamma_correction>2.2</gamma_correction>
            <primary_color_space>sRGB</primary_color_space>
            <enable_matrix_transform>false</enable_matrix_transform>
        </color_space>
    </hdr_advanced>

    <auto_resolutions>
        <enabled>false</enabled>
        <source_priority>manual</source_priority>
        <edid_mode_filtering>
            <min_refresh_rate>24</min_refresh_rate>
            <max_refresh_rate>240</max_refresh_rate>
            <exclude_fractional_rates>false</exclude_fractional_rates>
            <min_resolution_width>640</min_resolution_width>
            <min_resolution_height>480</min_resolution_height>
            <max_resolution_width>7680</max_resolution_width>
            <max_resolution_height>4320</max_resolution_height>
        </edid_mode_filtering>
        <preferred_mode>
            <use_edid_preferred>false</use_edid_preferred>
            <fallback_width>%d</fallback_width>
            <fallback_height>%d</fallback_height>
            <fallback_refresh>%d</fallback_refresh>
        </preferred_mode>
    </auto_resolutions>

    <color_advanced>
        <bit_depth_management>
            <auto_select_from_color_space>false</auto_select_from_color_space>
            <force_bit_depth>8</force_bit_depth>
            <fp16_surface_support>true</fp16_surface_support>
        </bit_depth_management>
        <color_format_extended>
            <sdr_white_level>80.0</sdr_white_level>
        </color_format_extended>
    </color_advanced>
</vdd_settings>
""" % (count, blocks, width, height, refresh)
    d = os.path.dirname(VDD_SETTINGS)
    if d:
        os.makedirs(d, exist_ok=True)
    with open(VDD_SETTINGS, "w", encoding="utf-8") as f:
        f.write(xml)
    return VDD_SETTINGS


def _nefcon():
    p = os.path.join(DRIVER_DIR, "nefcon", "x64", "nefconc.exe")
    return p if os.path.isfile(p) else None


def find_vdd_instance():
    """从 pnputil 里找虚拟显示器设备的实例 ID（ROOT\\MTTVDD\\0000 之类）。"""
    try:
        r = subprocess.run(["pnputil", "/enum-devices", "/class", "Display"],
                           capture_output=True, timeout=30)
        txt = r.stdout.decode("utf-8", "replace")
        for block in re.split(r"\r?\n\r?\n", txt):
            low = block.lower()
            if "mttvdd" in low or "virtual display" in low:
                m = re.search(r"(ROOT\\[A-Za-z0-9_&\\]+)", block)
                if m:
                    return m.group(1)
    except Exception as e:
        logger.warning("查找虚拟显示器实例失败: %s", e)
    return None


def restart_vdd_device():
    """改完配置要让驱动重读 → 重启设备节点。"""
    inst = find_vdd_instance()
    if inst:
        try:
            r = subprocess.run(["pnputil", "/restart-device", inst],
                               capture_output=True, timeout=60)
            ok = (r.returncode == 0)
            logger.info("重启虚拟显示器设备 %s -> %s", inst, "OK" if ok else "失败")
            return ok, inst
        except Exception as e:
            return False, str(e)
    # 兜底：nefcon 重新 install（会重建设备节点）
    nf = _nefcon()
    inf = os.path.join(DRIVER_DIR, "VirtualDisplayDriver", "MttVDD.inf")
    if nf and os.path.isfile(inf):
        try:
            r = subprocess.run([nf, "install", inf, r"Root\MttVDD"],
                               capture_output=True, timeout=120)
            return r.returncode == 0, "nefcon install"
        except Exception as e:
            return False, str(e)
    return False, "没找到设备实例，也没有 nefcon"


# ==================== 抓屏 ====================

def _bump_fps(win):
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


def _resample_lanczos():
    from PIL import Image
    try:
        return Image.Resampling.LANCZOS
    except AttributeError:
        return Image.LANCZOS


def _encode_cv2(shot):
    import numpy as np
    import cv2
    w, h = shot.width, shot.height
    raw = getattr(shot, "raw", None) or shot.bgra
    frame = np.frombuffer(raw, dtype=np.uint8).reshape(h, w, 4)
    frame = cv2.cvtColor(frame, cv2.COLOR_BGRA2BGR)
    if w > MAX_WIDTH:
        s = MAX_WIDTH / float(w)
        frame = cv2.resize(frame, (MAX_WIDTH, max(1, int(h * s))),
                           interpolation=cv2.INTER_LINEAR)
    ok, buf = cv2.imencode(".jpg", frame, [int(cv2.IMWRITE_JPEG_QUALITY), JPEG_QUALITY])
    if not ok:
        return None, 0, 0
    return buf.tobytes(), frame.shape[1], frame.shape[0]


def mss_loop():
    """纯 Python 兜底抓屏（没 ffmpeg 时）。"""
    global _sct
    resample = _resample_lanczos()
    try:
        import cv2  # noqa: F401
        use_cv2 = True
    except ImportError:
        use_cv2 = False
    delay = 1.0 / max(1, FPS)
    win = [time.time(), 0]
    while True:
        try:
            if not _has_clients():
                time.sleep(0.3)
                win[0], win[1] = time.time(), 0
                continue
            mon = current_monitor()
            if mon is None:
                time.sleep(0.3)
                continue
            if _sct is None:
                import mss
                _sct = mss.mss()
            box = {"left": mon["left"], "top": mon["top"],
                   "width": mon["width"], "height": mon["height"]}
            t0 = time.time()
            shot = _sct.grab(box)
            if use_cv2:
                data, fw, fh = _encode_cv2(shot)
            else:
                from PIL import Image
                raw = getattr(shot, "raw", None) or shot.bgra
                img = Image.frombytes("RGB", (shot.width, shot.height), raw, "raw", "BGRX")
                if img.width > MAX_WIDTH:
                    s = MAX_WIDTH / float(img.width)
                    img = img.resize((MAX_WIDTH, max(1, int(img.height * s))), resample)
                b = io.BytesIO()
                img.save(b, format="JPEG", quality=JPEG_QUALITY)
                data, fw, fh = b.getvalue(), img.width, img.height
            if data:
                _store_frame(data, fw, fh,
                             (mon["left"], mon["top"], mon["width"], mon["height"]))
                _bump_fps(win)
            dt = time.time() - t0
            if dt < delay:
                time.sleep(delay - dt)
        except Exception as e:
            logger.warning("mss 抓屏失败: %s", e)
            time.sleep(0.3)


def _ffmpeg_supports(exe, filt):
    """该 ffmpeg 构建是否带某个 filter（如 ddagrab）。"""
    try:
        r = subprocess.run([exe, "-hide_banner", "-filters"],
                           capture_output=True, timeout=20)
        return filt.encode("utf-8", "replace") in r.stdout
    except Exception:
        return False


def _find_ffmpeg(need_filter=None):
    cands = [
        r"D:\Program Files\ffmpeg-master-latest-win64-gpl-shared\bin\ffmpeg.exe",
        shutil.which("ffmpeg"),
        r"C:\ffmpeg\bin\ffmpeg.exe", r"F:\ffmpeg\bin\ffmpeg.exe",
        os.path.join(DRIVER_DIR, "ffmpeg", "bin", "ffmpeg.exe"),
    ]
    cands = [c for c in cands if c and os.path.isfile(c)]
    if need_filter:
        for c in cands:
            if _ffmpeg_supports(c, need_filter):
                return c
    return cands[0] if cands else None


def _gdigrab_args(exe, mon):
    # 低延迟靠三条路径：① 降低 MAX_WIDTH / 提高 QSCALE（单帧更小，传输更快、
    #    局域网抖动时不掉帧）；② Flask 响应用 direct_passthrough=True（不缓冲 MJPEG 流）；
    #    ③ ffmpeg muxer 加 -flush_packets 1 -avioflags direct —— **关键**，否则 muxer 会
    #    按 max_interleave_delta（默认 ~1s）攒包，导致手机端看到的是攒了约 0.5~1s 的旧帧。
    # 试过给 ffmpeg 加 -vsync 0 / -fflags nobuffer / -flags low_delay：要么让 mjpeg 编码器
    # 初始化失败（0 帧），要么把 gdigrab 抓取从 ~25fps 拖到 3fps，全部弃用。
    return [exe, "-hide_banner", "-loglevel", "error",
            "-f", "gdigrab", "-framerate", str(FPS), "-draw_mouse", "1",
            "-offset_x", str(mon["left"]), "-offset_y", str(mon["top"]),
            "-video_size", "%dx%d" % (mon["width"], mon["height"]),
            "-i", "desktop",
            "-vf", "scale=%d:-2" % MAX_WIDTH,
            "-q:v", str(QSCALE),
            "-flush_packets", "1", "-avioflags", "direct",
            "-f", "mjpeg", "-"]


def _ddagrab_args(exe, mon, output_idx):
    # DXGI Desktop Duplication（系统级桌面复制，OBS/Discord 同款底层）。
    # ddagrab 是 libavfilter 源（不是 demuxer），输出 d3d11 硬件帧，必须先 hwdownload
    # 到 CPU、转 bgra，再 scale + 编码 mjpeg。强制 yuvj420p(4:2:0) 降低码率。
    # -flush_packets 1 -avioflags direct：每帧立刻写管道，消除 muxer 攒包导致的高延迟。
    return [exe, "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i",
            "ddagrab=output_idx=%d:draw_mouse=1:framerate=%d" % (output_idx, FPS),
            "-vf", "hwdownload,format=bgra,scale=%d:-2" % MAX_WIDTH,
            "-pix_fmt", "yuvj420p",
            "-q:v", str(QSCALE),
            "-flush_packets", "1", "-avioflags", "direct",
            "-f", "mjpeg", "-"]


# ---------- ddagrab output_idx 自动探测 ----------
_dda_cache = {}          # (left,top,w,h) -> output_idx
_dda_probe_tmp = os.path.join(HERE, "_dda_probe_%d.jpg")


def _jpg_signature(path, sw=32, sh=18):
    try:
        from PIL import Image
        im = Image.open(path).convert("L").resize((sw, sh))
        return list(im.getdata())
    except Exception:
        return None


def _mae(a, b):
    if not a or not b or len(a) != len(b):
        return 1e9
    return sum(abs(x - y) for x, y in zip(a, b)) / float(len(a))


def _probe_one_frame(args, out_path, timeout=25):
    try:
        if os.path.exists(out_path):
            os.remove(out_path)
        subprocess.run(args, capture_output=True, timeout=timeout)
        return os.path.isfile(out_path) and os.path.getsize(out_path) > 0
    except Exception:
        return False


def _gdigrab_ref(mon):
    """抓虚拟屏区域 1 帧作内容参照（用于 ddagrab 多输出同分辨率时比对）。"""
    exe = _find_ffmpeg()
    if not exe:
        return None
    p = os.path.join(HERE, "_dda_ref.jpg")
    if _probe_one_frame([
        exe, "-hide_banner", "-loglevel", "error",
        "-f", "gdigrab", "-framerate", "1", "-draw_mouse", "0",
        "-offset_x", str(mon["left"]), "-offset_y", str(mon["top"]),
        "-video_size", "%dx%d" % (mon["width"], mon["height"]),
        "-i", "desktop", "-frames:v", "1", "-q:v", "10", "-f", "mjpeg", p], p):
        return _jpg_signature(p)
    return None


def _ddagrab_output_for(mon):
    """返回该显示器对应的 ddagrab output_idx；找不到返回 None（调用方回退 gdigrab）。"""
    if FORCE_OUTPUT_IDX is not None:
        return FORCE_OUTPUT_IDX
    rect = (mon["left"], mon["top"], mon["width"], mon["height"])
    if rect in _dda_cache:
        return _dda_cache[rect]
    exe = _find_ffmpeg(need_filter="ddagrab")
    if not exe:
        return None
    # 1) 探测每个 output_idx 抓到的尺寸
    sizes = {}
    for oi in range(0, len(list_monitors()) + 2):
        p = _dda_probe_tmp % oi
        if _probe_one_frame([
            exe, "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i",
            "ddagrab=output_idx=%d:draw_mouse=0:framerate=1" % oi,
            "-vf", "hwdownload,format=bgra", "-frames:v", "1", "-q:v", "10",
            "-f", "mjpeg", p], p):
            with open(p, "rb") as f:
                w, h = _jpeg_size(f.read())
            sizes[oi] = (w, h)
    # 2) 尺寸匹配
    matches = [oi for oi, (w, h) in sizes.items()
               if w == mon["width"] and h == mon["height"]]
    chosen = None
    if len(matches) == 1:
        chosen = matches[0]
    elif len(matches) > 1:
        # 尺寸歧义（如主屏与虚拟屏同为 1366x768）：用内容比对挑出虚拟屏那块
        ref = _gdigrab_ref(mon)
        best_mae = 1e9
        for oi in matches:
            sig = _jpg_signature(_dda_probe_tmp % oi)
            m = _mae(ref, sig)
            if m < best_mae:
                best_mae = m
                chosen = oi
        if chosen is None:
            chosen = matches[0]
        logger.warning("ddagrab output_idx 尺寸歧义(%dx%d)，按内容匹配选 output_idx=%d",
                       mon["width"], mon["height"], chosen)
    else:
        # 尺寸对不上 = 这个显示器根本没有对应的 DXGI output（实测：纵向虚拟屏 768x1366
        # 就没有，DXGI 桌面复制只暴露物理/主屏 output）。这时**绝不能**随手挑一个 output，
        # 那会把主屏画面当成副屏推给手机（手机看着方向永远对不上）。
        # 返回 None → 调用方抛 RuntimeError → _run_ffmpeg_capture 自动回退 gdigrab
        #（gdigrab 按 -offset_x/-offset_y/-video_size 抓矩形，虚拟屏抓得到）。
        if sizes:
            logger.warning("ddagrab 没有 %dx%d 的 output（现有 output: %s），回退 gdigrab 抓虚拟屏",
                           mon["width"], mon["height"],
                           ", ".join("%dx%d@%d" % (w, h, oi) for oi, (w, h) in sorted(sizes.items())))
        else:
            logger.warning("ddagrab 没有任何可用 output，回退 gdigrab")
    if chosen is not None:
        _dda_cache[rect] = chosen
        logger.info("ddagrab 绑定虚拟屏 -> output_idx=%d", chosen)
    return chosen


def _ddagrab_build_args(exe, mon):
    oi = _ddagrab_output_for(mon)
    if oi is None:
        raise RuntimeError("找不到虚拟屏对应的 ddagrab output_idx")
    return _ddagrab_args(exe, mon, oi)


def _jpeg_size(data):
    i, n = 2, len(data)
    while i + 9 < n:
        if data[i] != 0xFF:
            i += 1
            continue
        m = data[i + 1]
        if m in (0xC0, 0xC1, 0xC2):
            return (data[i + 7] << 8) | data[i + 8], (data[i + 5] << 8) | data[i + 6]
        if m in (0xD8, 0x01) or 0xD0 <= m <= 0xD7:
            i += 2
            continue
        i += 2 + ((data[i + 2] << 8) | data[i + 3])
    return 0, 0


def _run_ffmpeg_capture(build_args, backend_label):
    global _backend_name
    exe = (_find_ffmpeg(need_filter="ddagrab") if backend_label == "ddagrab"
           else _find_ffmpeg())
    if not exe:
        logger.warning("没找到 ffmpeg，回退 mss 抓屏")
        _backend_name = "mss"
        return mss_loop()
    _backend_name = backend_label     # 回退后标签要跟着变，否则 /api/screen 一直报旧后端
    logger.info("抓屏后端: %s (%s)", backend_label, exe)
    SOI, EOI = b"\xff\xd8\xff", b"\xff\xd9"
    proc = None
    buf = bytearray()
    win = [time.time(), 0]
    key = None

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
            mon = current_monitor()
            if mon is None:
                time.sleep(0.3)
                continue
            rect = (mon["left"], mon["top"], mon["width"], mon["height"])
            if proc is not None and key != rect:
                stop_proc()
            if proc is None:
                try:
                    args = build_args(exe, mon)
                except Exception as e:
                    logger.warning("%s 构造参数失败: %s", backend_label, e)
                    # ddagrab → gdigrab；gdigrab 也失败才退到纯 Python 的 mss。
                    if backend_label == "ddagrab":
                        return ffmpeg_loop()
                    logger.warning("gdigrab 也用不了，退到 mss 抓屏")
                    _backend_name = "mss"
                    return mss_loop()
                with _state_lock:
                    _monitor_rect = rect
                logger.info("开始抓屏[%s]: 显示器 #%d %s %dx%d @(%d,%d) %s",
                            backend_label, mon["index"], mon["name"] or "?",
                            mon["width"], mon["height"], mon["left"], mon["top"],
                            "(虚拟屏)" if mon["virtual"] else "")
                try:
                    proc = subprocess.Popen(args, stdout=subprocess.PIPE,
                                            stderr=subprocess.DEVNULL, bufsize=0)
                except Exception as e:
                    logger.warning("启动 ffmpeg 失败: %s", e)
                    time.sleep(1.0)
                    continue
                key = rect
                buf = bytearray()
            chunk = proc.stdout.read(65536)
            if not chunk:
                logger.warning("ffmpeg 已退出，1 秒后重启")
                stop_proc()
                key = None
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
        logger.warning("%s 抓屏线程异常: %s", backend_label, e)
    finally:
        stop_proc()


def ffmpeg_loop():
    """gdigrab 抓屏（旧后端，DXGI 不可用时回退）。"""
    return _run_ffmpeg_capture(_gdigrab_args, "gdigrab")


def ddagrab_loop():
    """DXGI Desktop Duplication 抓屏（新后端，更低延迟）。"""
    return _run_ffmpeg_capture(_ddagrab_build_args, "ddagrab")


def capture_loop():
    global _backend_name
    if BACKEND == "mss":
        _backend_name = "mss"
        return mss_loop()
    if BACKEND == "gdigrab":
        _backend_name = "gdigrab"
        return ffmpeg_loop()
    if BACKEND == "ddagrab":
        _backend_name = "ddagrab"
        return ddagrab_loop()
    # auto：优先 ddagrab（DXGI Desktop Duplication），否则 gdigrab，最后 mss
    if _find_ffmpeg(need_filter="ddagrab"):
        _backend_name = "ddagrab"
        return ddagrab_loop()
    if _find_ffmpeg():
        _backend_name = "gdigrab"
        return ffmpeg_loop()
    _backend_name = "mss"
    return mss_loop()


# ==================== 鼠标注入 ====================

MOUSEEVENTF_MOVE = 0x0001
MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004
MOUSEEVENTF_RIGHTDOWN = 0x0008
MOUSEEVENTF_RIGHTUP = 0x0010
MOUSEEVENTF_WHEEL = 0x0800
MOUSEEVENTF_ABSOLUTE = 0x8000
MOUSEEVENTF_VIRTUALDESK = 0x4000


def _send_mouse(flags, mx=0, my=0, wheel=0):
    if DRY_RUN:
        return

    class MOUSEINPUT(ctypes.Structure):
        _fields_ = [("dx", wintypes.LONG), ("dy", wintypes.LONG),
                    ("mouseData", wintypes.DWORD), ("dwFlags", wintypes.DWORD),
                    ("time", wintypes.DWORD), ("dwExtraInfo", ctypes.POINTER(wintypes.ULONG))]

    class INPUT(ctypes.Structure):
        class _U(ctypes.Union):
            _fields_ = [("mi", MOUSEINPUT)]
        _anonymous_ = ("_u",)
        _fields_ = [("type", wintypes.DWORD), ("_u", _U)]

    i = INPUT()
    i.type = 0
    i.mi = MOUSEINPUT(dx=int(mx), dy=int(my), mouseData=int(wheel), dwFlags=int(flags),
                      time=0, dwExtraInfo=ctypes.pointer(wintypes.ULONG(0)))
    ctypes.windll.user32.SendInput(1, ctypes.byref(i), ctypes.sizeof(INPUT))


def virtual_desktop():
    u = ctypes.windll.user32
    x, y = u.GetSystemMetrics(76), u.GetSystemMetrics(77)
    w, h = u.GetSystemMetrics(78), u.GetSystemMetrics(79)
    if w <= 0 or h <= 0:
        x, y, w, h = 0, 0, u.GetSystemMetrics(0), u.GetSystemMetrics(1)
    return x, y, w, h


def _abs_coords(nx, ny):
    # 始终以「当前选中的显示器」为基准（扩展模式下 = 虚拟副屏），不用缓存的
    # _monitor_rect —— 否则显示拓扑变化后，手机仍会把鼠标打到旧屏/主屏。
    mon = current_monitor()
    if mon:
        mx, my, mw, mh = mon["left"], mon["top"], mon["width"], mon["height"]
    else:
        mx, my, mw, mh = 0, 0, ctypes.windll.user32.GetSystemMetrics(0), \
            ctypes.windll.user32.GetSystemMetrics(1)
    px = mx + max(0.0, min(1.0, nx)) * mw
    py = my + max(0.0, min(1.0, ny)) * mh
    vx, vy, vw, vh = virtual_desktop()
    return (max(0, min(65535, int((px - vx) / max(1, vw) * 65535))),
            max(0, min(65535, int((py - vy) / max(1, vh) * 65535))))


def perform_mouse(nx, ny, op, delta=0):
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
    else:
        _send_mouse(base | MOUSEEVENTF_LEFTDOWN, ax, ay)
        _send_mouse(base | MOUSEEVENTF_LEFTUP, ax, ay)
    if op != "wheel":
        _cursor_nx, _cursor_ny = nx, ny


# ==================== Flask ====================

app = Flask(__name__)


@app.route("/")
def index():
    return DESKTOP_PAGE


@app.route("/m")
def mobile():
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
                    data, seq = _latest_frame, _frame_seq
                if data:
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

    # direct_passthrough=True：让 Werkzeug 把生成器直接写给 socket，
    # 不再包一层缓冲，MJPEG 每帧一到达就立刻发出去（低延迟关键）。
    resp = Response(gen(), mimetype="multipart/x-mixed-replace; boundary=frame",
                    direct_passthrough=True)
    # 禁止任何反向代理 / 浏览器 / Werkzeug 自身对这段长流做缓冲。
    resp.headers["Cache-Control"] = "no-cache, no-store, must-revalidate"
    resp.headers["Pragma"] = "no-cache"
    resp.headers["X-Accel-Buffering"] = "no"
    return resp


@app.route("/frame.jpg")
def frame_jpg():
    with _state_lock:
        data = _latest_frame
    if not data:
        return Response(status=503)
    return Response(data, mimetype="image/jpeg")


@app.route("/api/screen")
def api_screen():
    mons = list_monitors(force=True)
    cur = current_monitor()
    with _state_lock:
        return jsonify({
            "monitor": cur["index"] if cur else 0,
            "monitors": mons,
            "frame_w": _frame_w, "frame_h": _frame_h,
            "fps": round(_capture_fps, 1),
            "backend": _backend_name,
            "clients": _active_clients,
        })


@app.route("/api/monitor", methods=["POST"])
def api_monitor():
    global _monitor_index
    try:
        idx = int((request.get_json(force=True, silent=True) or {}).get("index", 0))
    except Exception:
        return jsonify({"status": "error", "msg": "bad index"}), 400
    with _state_lock:
        _monitor_index = idx
    logger.info("切换显示器 -> %s", idx or "自动")
    return jsonify({"status": "ok", "monitor": idx})


@app.route("/api/cursor")
def api_cursor():
    try:
        class POINT(ctypes.Structure):
            _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]
        pt = POINT()
        if ctypes.windll.user32.GetCursorPos(ctypes.byref(pt)):
            mon = current_monitor()
            if mon:
                mx, my, mw, mh = mon["left"], mon["top"], mon["width"], mon["height"]
                return jsonify({"x": max(0.0, min(1.0, (pt.x - mx) / float(mw))),
                                "y": max(0.0, min(1.0, (pt.y - my) / float(mh)))})
    except Exception:
        pass
    return jsonify({"x": _cursor_nx, "y": _cursor_ny})


@app.route("/api/mouse", methods=["POST"])
def api_mouse():
    try:
        d = request.get_json(force=True, silent=True) or {}
        perform_mouse(float(d.get("x", _cursor_nx)), float(d.get("y", _cursor_ny)),
                      str(d.get("op", "click")), int(d.get("delta", 0)))
        return jsonify({"status": "ok"})
    except Exception as e:
        return jsonify({"status": "error", "msg": str(e)}), 400


@app.route("/api/vdisplay")
def api_vdisplay_get():
    """虚拟显示器现状。"""
    present, desc = vdd_device_present()
    mons = list_monitors(force=True)
    virt = [m for m in mons if m["virtual"]]
    return jsonify({
        "driver_installed": present,
        "driver_name": desc,
        "active": len(virt) > 0,
        "virtual_monitors": virt,
        "all_monitors": mons,
        "other_virtual_drivers": other_virtual_adapters(),
        "settings_path": VDD_SETTINGS,
        "settings_exists": os.path.isfile(VDD_SETTINGS),
        "settings": read_vdd_settings(),
        "nefcon": bool(_nefcon()),
        "instance": find_vdd_instance(),
    })


@app.route("/api/vdisplay", methods=["POST"])
def api_vdisplay_set():
    """改虚拟显示器：{"count":1,"width":1920,"height":1080,"refresh":60,"restart":true}"""
    d = request.get_json(force=True, silent=True) or {}
    try:
        count = int(d.get("count", 1))
        width = int(d.get("width", 1920))
        height = int(d.get("height", 1080))
        refresh = int(d.get("refresh", 60))
    except Exception:
        return jsonify({"status": "error", "msg": "bad params"}), 400
    count = max(1, min(10, count))
    if not (640 <= width <= 7680 and 480 <= height <= 4320):
        return jsonify({"status": "error", "msg": "resolution out of range"}), 400
    if not (24 <= refresh <= 240):
        refresh = 60
    try:
        path = write_vdd_settings(count, width, height, refresh,
                                  extra=[(1920, 1080, 60), (1280, 720, 60), (1024, 600, 60)])
    except OSError as e:
        return jsonify({"status": "error", "msg": "写配置失败: %s" % e}), 500
    result = {"status": "ok", "settings": path, "count": count,
              "width": width, "height": height, "refresh": refresh, "restarted": False}
    if d.get("restart", True):
        ok, info = restart_vdd_device()
        result["restarted"] = ok
        result["restart_info"] = info
    return jsonify(result)


# ==================== 页面 ====================

DESKTOP_PAGE = """<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="UTF-8">
<title>真副屏 · 电脑端</title>
<style>
  html,body{margin:0;height:100%;background:#111;color:#ddd;font:14px system-ui,sans-serif;}
  #top{padding:10px 14px;background:#1c1c1c;display:flex;align-items:center;flex-wrap:wrap;}
  #top b{font-size:16px;margin-right:16px;}
  select,input,button{background:#2a2a2a;color:#eee;border:1px solid #444;border-radius:6px;
    padding:6px 10px;font-size:14px;margin-right:8px;}
  input{width:72px;}
  #stat{margin-left:auto;color:#8f8;}
  #vd{padding:8px 14px;background:#161616;border-top:1px solid #262626;font-size:13px;}
  .ok{color:#8f8;} .bad{color:#f88;}
  #box{position:absolute;left:0;right:0;top:96px;bottom:0;display:flex;align-items:center;
    justify-content:center;background:#000;}
  #screen{max-width:100%;max-height:100%;}
</style></head><body>
<div id="top">
  <b>真副屏 · 电脑端</b>
  <label>显示器</label><select id="mon"></select>
  <button id="reload">刷新</button>
  <span id="stat">连接中…</span>
</div>
<div id="vd">
  虚拟显示器：<span id="vdState">检查中…</span>
  &nbsp;|&nbsp; 数量 <input id="vdCount" type="number" min="1" max="10" value="1">
  <input id="vdW" type="number" value="1920"> × <input id="vdH" type="number" value="1080">
  @ <input id="vdR" type="number" value="60">Hz
  <button id="vdApply">写入配置并重启驱动</button>
  <span id="vdMsg"></span>
</div>
<div id="box"><img id="screen" src="/stream" alt=""></div>
<script>
function esc(s){return String(s==null?'':s).replace(/[<>&]/g,function(c){
  return {'<':'&lt;','>':'&gt;','&':'&amp;'}[c];});}
function loadMons(){
  fetch('/api/screen',{cache:'no-store'}).then(function(r){return r.json();}).then(function(d){
    var sel=document.getElementById('mon'); sel.innerHTML='';
    (d.monitors||[]).forEach(function(m){
      var o=document.createElement('option');
      o.value=m.index;
      o.text='#'+m.index+' '+(m.virtual?'[虚拟] ':'')+(m.name||'?')+' '+m.width+'x'+m.height;
      if(m.index===d.monitor) o.selected=true;
      sel.appendChild(o);
    });
    document.getElementById('stat').textContent=
      '帧 '+d.frame_w+'x'+d.frame_h+' · '+d.fps+' fps · '+d.backend+' · 观看 '+d.clients;
  }).catch(function(){});
}
function loadVd(){
  fetch('/api/vdisplay',{cache:'no-store'}).then(function(r){return r.json();}).then(function(d){
    var el=document.getElementById('vdState');
    if(!d.driver_installed){
      el.innerHTML='<span class="bad">未安装 VDD 驱动</span>（跑 install_vdd.bat）';
    } else if(!d.active){
      el.innerHTML='<span class="bad">驱动已装但虚拟屏没启用</span>（'+esc(d.driver_name)+'）';
    } else {
      el.innerHTML='<span class="ok">已启用 '+d.virtual_monitors.length+' 块</span>（'+esc(d.driver_name)+'）';
    }
    if(d.other_virtual_drivers && d.other_virtual_drivers.length){
      el.innerHTML += ' &nbsp;<span style="color:#888">（另有其它虚拟显示驱动：'
        + esc(d.other_virtual_drivers.join('、')) + '）</span>';
    }
    var s=d.settings;
    if(s&&s.count) document.getElementById('vdCount').value=s.count;
    if(s&&s.resolutions&&s.resolutions.length){
      document.getElementById('vdW').value=s.resolutions[0].width;
      document.getElementById('vdH').value=s.resolutions[0].height;
      document.getElementById('vdR').value=s.resolutions[0].refresh;
    }
  }).catch(function(){});
}
document.getElementById('mon').addEventListener('change',function(){
  fetch('/api/monitor',{method:'POST',headers:{'Content-Type':'application/json'},
    body:JSON.stringify({index:parseInt(this.value,10)})}).then(loadMons);
});
document.getElementById('reload').addEventListener('click',function(){loadMons();loadVd();});
document.getElementById('vdApply').addEventListener('click',function(){
  var m=document.getElementById('vdMsg'); m.textContent='正在写入并重启驱动…';
  fetch('/api/vdisplay',{method:'POST',headers:{'Content-Type':'application/json'},
    body:JSON.stringify({
      count:parseInt(document.getElementById('vdCount').value,10),
      width:parseInt(document.getElementById('vdW').value,10),
      height:parseInt(document.getElementById('vdH').value,10),
      refresh:parseInt(document.getElementById('vdR').value,10),
      restart:true})})
   .then(function(r){return r.json();}).then(function(d){
     m.textContent = d.status==='ok'
        ? (d.restarted?'已写入并重启驱动 ✓':'配置已写入（重启失败：'+esc(d.restart_info)+'）')
        : ('失败：'+esc(d.msg));
     setTimeout(loadVd,2500);
   }).catch(function(e){ m.textContent='失败：'+e; });
});
setInterval(loadMons,2000); loadMons(); loadVd(); setInterval(loadVd,5000);
</script></body></html>
"""

MOBILE_PAGE = """<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover">
<title>真副屏</title>
<style>
  html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden;}
  *{-webkit-user-select:none;user-select:none;-webkit-tap-highlight-color:transparent;box-sizing:border-box;}
  #wrap{position:fixed;left:0;top:0;right:0;bottom:0;overflow:hidden;background:#000;}
  #screen{position:absolute;left:50%;top:50%;transform:translate(-50%,-50%);
          max-width:100%;max-height:100%;-webkit-user-drag:none;}
  #hud{position:absolute;left:8px;top:8px;color:#0f0;font:12px monospace;
       background:rgba(0,0,0,.45);padding:3px 7px;border-radius:6px;z-index:9;pointer-events:none;}
  #dot{position:absolute;width:20px;height:20px;margin:-10px 0 0 -10px;border-radius:50%;
       border:2px solid #0f0;box-shadow:0 0 8px #0f0;pointer-events:none;z-index:8;opacity:0;}
  #bar{position:absolute;left:0;right:0;bottom:0;display:flex;
       background:rgba(18,18,18,.92);padding:6px;z-index:10;}
  .b{flex:1;height:42px;margin:0 3px;border:none;border-radius:8px;
     background:#2d2d2d;color:#eee;font-size:14px;}
  .b:active{background:#3d3d3d;}
</style></head><body>
<div id="wrap">
  <img id="screen" src="/stream" alt="">
  <div id="hud">连接中…</div>
  <div id="dot"></div>
  <div id="bar"><button class="b" id="bR">右键</button></div>
</div>
<script>
var img=document.getElementById('screen'),hud=document.getElementById('hud');
var dot=document.getElementById('dot'),wrap=document.getElementById('wrap');
var cursorX=0.5,cursorY=0.5;
function post(o){fetch('/api/mouse',{method:'POST',headers:{'Content-Type':'application/json'},
  body:JSON.stringify(o)}).catch(function(){});}
function showDot(nx,ny){var r=img.getBoundingClientRect();
  dot.style.left=(r.left+nx*r.width)+'px';dot.style.top=(r.top+ny*r.height)+'px';dot.style.opacity=1;}
function toNorm(cx,cy){var r=img.getBoundingClientRect();
  return [Math.max(0,Math.min(1,(cx-r.left)/r.width)),Math.max(0,Math.min(1,(cy-r.top)/r.height))];}
setInterval(function(){fetch('/api/screen',{cache:'no-store'}).then(function(r){return r.json();})
  .then(function(d){hud.textContent=d.frame_w+'x'+d.frame_h+' · '+d.fps+'fps · 显示器 '+d.monitor;})
  .catch(function(){});},1500);
var dragging=false,lastTwo=null;
function onStart(e){
  if(e.touches.length===1){dragging=true;var t=e.touches[0];var p=toNorm(t.clientX,t.clientY);
    cursorX=p[0];cursorY=p[1];showDot(p[0],p[1]);post({x:p[0],y:p[1],op:'down'});e.preventDefault();}
  else if(e.touches.length===2){dragging=false;post({x:cursorX,y:cursorY,op:'up'});
    lastTwo=(e.touches[0].clientY+e.touches[1].clientY)/2;e.preventDefault();}
}
function onMove(e){
  if(e.touches.length===1&&dragging){var t=e.touches[0];var p=toNorm(t.clientX,t.clientY);
    cursorX=p[0];cursorY=p[1];showDot(p[0],p[1]);post({x:p[0],y:p[1],op:'move'});e.preventDefault();}
  else if(e.touches.length===2){var y=(e.touches[0].clientY+e.touches[1].clientY)/2;
    if(lastTwo!==null&&Math.abs(y-lastTwo)>8){post({x:cursorX,y:cursorY,op:'wheel',delta:(y>lastTwo?-1:1)});lastTwo=y;}
    e.preventDefault();}
}
function onEnd(e){if(dragging){post({x:cursorX,y:cursorY,op:'up'});dragging=false;}lastTwo=null;e.preventDefault();}
wrap.addEventListener('touchstart',onStart,{passive:false});
wrap.addEventListener('touchmove',onMove,{passive:false});
wrap.addEventListener('touchend',onEnd,{passive:false});
wrap.addEventListener('touchcancel',onEnd,{passive:false});
document.getElementById('bR').addEventListener('click',function(){post({x:cursorX,y:cursorY,op:'right'});});
</script></body></html>
"""


# ==================== 启动 ====================

def main():
    make_dpi_aware()
    threading.Thread(target=capture_loop, daemon=True).start()
    logger.info("真副屏服务已启动: http://localhost:%d/  (手机用 /m)", PORT)
    present, desc = vdd_device_present()
    if not present:
        logger.warning("!! 没检测到虚拟显示器驱动 —— 先跑 install_vdd.bat")
    else:
        logger.info("虚拟显示器驱动: %s", desc)
        if not vdd_active():
            logger.warning("!! 驱动在，但虚拟屏没启用（去 显示设置 里把它设成「扩展」）")
    if DRY_RUN:
        logger.info("DRY_RUN=1：鼠标注入已禁用")
    app.run(host=HOST, port=PORT, threaded=True)


if __name__ == "__main__":
    main()
