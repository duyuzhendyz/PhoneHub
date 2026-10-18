# -*- coding: utf-8 -*-
"""真机 + PC 服务联测：当前 VDD 复制拓扑下，验证 App 是否收帧。"""
import os
import sys
import time
import io
import threading
import subprocess
import xml.etree.ElementTree as ET

import requests
import psutil
from PIL import Image, ImageChops, ImageStat

HERE = os.path.dirname(os.path.abspath(__file__))
PORT = 5433
BASE = "http://127.0.0.1:%d" % PORT
ADB = r"C:\PhoneHub\android-sdk\platform-tools\adb.exe"
OUT = os.path.join(HERE, "_phone_e2e.txt")
PHONE_SHOT = os.path.join(HERE, "_phone_e2e.png")
UI_XML = os.path.join(HERE, "_phone_ui.xml")


def log(s):
    print(s)
    with open(OUT, "a", encoding="utf-8") as f:
        f.write(s + "\n")


def adb(*args, timeout=20):
    return subprocess.run([ADB] + list(args), stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, timeout=timeout)


def dump_ui():
    adb("shell", "uiautomator", "dump", "/sdcard/vd_ui.xml", timeout=25)
    p = adb("pull", "/sdcard/vd_ui.xml", UI_XML)
    if p.returncode:
        return None
    try:
        return ET.parse(UI_XML).getroot()
    except Exception:
        return None


def node_bounds(root, rid):
    if root is None:
        return None
    for e in root.iter("node"):
        if e.attrib.get("resource-id", "").endswith("/" + rid):
            b = e.attrib.get("bounds", "")
            nums = [int(x) for x in __import__("re").findall(r"-?\d+", b)]
            if len(nums) == 4:
                return nums
    return None


open(OUT, "w", encoding="utf-8").close()
env = dict(os.environ)
env["PHONEHUB_VD_PORT"] = str(PORT)
env["PHONEHUB_VD_DRY_RUN"] = "1"  # 本测只验证画面，避免注入鼠标
server = subprocess.Popen([sys.executable, os.path.join(HERE, "server.py")],
                          cwd=HERE, env=env, stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT)
server_ps = psutil.Process(server.pid)
watch_response = [None]
watch_error = [None]
watch_stop = threading.Event()


def local_viewer():
    try:
        r = requests.get(BASE + "/stream", stream=True, timeout=(5, 40))
        watch_response[0] = r
        for _ in r.iter_content(65536):
            if watch_stop.is_set():
                break
    except Exception as e:
        watch_error[0] = repr(e)


viewer = None
result = 1
try:
    # PC 服务启动
    for _ in range(50):
        try:
            requests.get(BASE + "/api/screen", timeout=1)
            break
        except Exception:
            time.sleep(0.3)
    else:
        raise RuntimeError("PC 服务未启动")

    d = requests.get(BASE + "/api/screen", timeout=3).json()
    v = requests.get(BASE + "/api/vdisplay", timeout=3).json()
    log("VDD installed=%s active=%s | displays=%d" % (
        v.get("driver_installed"), v.get("active"), len(d.get("monitors", []))))
    for m in d.get("monitors", []):
        log("  #%d %s %dx%d virtual=%s primary=%s" % (
            m["index"], m["name"], m["width"], m["height"], m["virtual"], m["primary"]))

    # 本地打开 MJPEG viewer 来启动抓屏；这不计入手机 App 连接判据
    viewer = threading.Thread(target=local_viewer, daemon=True)
    viewer.start()
    time.sleep(1.5)

    # 重启自家 App，让它用已保存的 IP/端口走完整连接流程
    adb("shell", "am", "force-stop", "com.ph.virtualdisplay")
    time.sleep(0.5)
    adb("shell", "am", "start", "-n", "com.ph.virtualdisplay/.MainActivity")
    time.sleep(2)

    root = dump_ui()
    bounds = node_bounds(root, "connectBtn")
    if not bounds:
        log("FAIL: 找不到连接按钮（UI hierarchy 无 connectBtn）")
        raise RuntimeError("connect button unavailable")
    x = (bounds[0] + bounds[2]) // 2
    y = (bounds[1] + bounds[3]) // 2
    log("点连接按钮 center=(%d,%d) bounds=%s" % (x, y, bounds))
    adb("shell", "input", "tap", str(x), str(y))

    # 等 Android 的 HTTP MJPEG 连接（本地 viewer 占一个 client，App 另占一个）
    phone_clients = 0
    for i in range(35):
        time.sleep(1)
        d = requests.get(BASE + "/api/screen", timeout=3).json()
        phone_clients = d.get("clients", 0)
        if phone_clients >= 2:
            break
    log("stream clients=%d (local viewer + phone expected 2), wait=%ds" % (phone_clients, i + 1))

    # 取桌面帧
    r = requests.get(BASE + "/frame.jpg", timeout=10)
    r.raise_for_status()
    frame = Image.open(io.BytesIO(r.content)).convert("RGB")
    d = requests.get(BASE + "/api/screen", timeout=3).json()
    log("PC frame=%dx%d fps=%s backend=%s bytes=%d" % (
        frame.width, frame.height, d.get("fps"), d.get("backend"), len(r.content)))

    # 手机截图并粗略比较 app 中央画面区域与 PC 最近帧
    p = adb("exec-out", "screencap", "-p", timeout=20)
    if not p.stdout.startswith(b"\x89PNG"):
        raise RuntimeError("phone screenshot failed: %r" % p.stderr[:100])
    with open(PHONE_SHOT, "wb") as f:
        f.write(p.stdout)
    phone = Image.open(io.BytesIO(p.stdout)).convert("RGB")
    log("phone screenshot=%dx%d" % phone.size)
    if phone.width / float(phone.height) >= frame.width / float(frame.height):
        h = phone.height
        w = int(h * frame.width / float(frame.height))
        x0 = (phone.width - w) // 2
        crop = phone.crop((x0, 0, x0 + w, h))
    else:
        w = phone.width
        h = int(w * frame.height / float(frame.width))
        y0 = (phone.height - h) // 2
        crop = phone.crop((0, y0, w, y0 + h))
    diff = ImageChops.difference(crop, frame.resize(crop.size))
    mae = sum(ImageStat.Stat(diff).mean) / 3.0
    log("手机画面与电脑最近帧 MAE=%.1f / 255（越小越相似，叠加控件会增加误差）" % mae)

    pid = adb("shell", "pidof", "com.ph.virtualdisplay").stdout.decode("utf-8", "replace").strip()
    log("phone app pid=" + (pid or "none"))
    result = 0 if phone_clients >= 2 and d.get("fps", 0) > 0 else 2
finally:
    watch_stop.set()
    if watch_response[0] is not None:
        try:
            watch_response[0].close()
        except Exception:
            pass
    # kill ffmpeg child then test server, leave no test process running
    try:
        for child in server_ps.children(recursive=True):
            try:
                child.kill()
            except Exception:
                pass
        server.terminate()
        try:
            server.wait(timeout=5)
        except Exception:
            server.kill()
    except Exception:
        pass

log("RESULT=" + ("PASS" if result == 0 else "INCOMPLETE"))
sys.exit(result)
