"""桌面端集成自测：投屏页（ScreenMirrorPage）能否真正驱动 5423 服务。

不弹界面（QT_QPA_PLATFORM=offscreen）、不弹 tkinter 窗口（PHONEHUB_LIVE_WINDOW=0）、
不碰真机 —— 帧/音频都用合成数据。
用法（在 desktop 目录下）：
    QT_QPA_PLATFORM=offscreen PHONEHUB_LIVE_WINDOW=0 "F:/Program Files/python38/python.exe" ../_diag/smoke_mirror_page.py
"""
import os
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
DESKTOP = os.path.normpath(os.path.join(HERE, "..", "desktop"))
sys.path.insert(0, DESKTOP)
os.environ["QT_QPA_PLATFORM"] = "offscreen"
os.environ.setdefault("PHONEHUB_LIVE_WINDOW", "0")

import numpy as np
import requests
from PyQt5.QtWidgets import QApplication

app = QApplication([])

import pages.screen_mirror as sm          # noqa: E402


class FakeSignal:
    def connect(self, *a, **k):
        pass


class FakeManager:
    current_channel = "none"
    receive_dir = os.path.expanduser("~/PhoneHub/Received")
    adb_device_id = None
    local_ip = "127.0.0.1"
    _pc_stream_running = False
    _pc_audio_running = False

    def send_command(self, *a, **k):
        pass

    sent = []

    def send_action(self, action, extra=None):
        FakeManager.sent.append((action, extra))

    def _get_local_ip(self):
        return "127.0.0.1"

    connection_status_changed = FakeSignal()
    phone_volume_received = FakeSignal()
    phone_mute_received = FakeSignal()


def pump(seconds):
    end = time.time() + seconds
    while time.time() < end:
        app.processEvents()
        time.sleep(0.05)


def jpeg(seed=0, w=400, h=866):
    rng = np.random.default_rng(seed)
    img = (rng.random((h, w, 3)) * 60 + 100).astype("uint8")
    import cv2
    ok, buf = cv2.imencode(".jpg", img, [int(cv2.IMWRITE_JPEG_QUALITY), 60])
    assert ok
    return buf.tobytes()


def main():
    page = sm.ScreenMirrorPage(FakeManager())
    page._live_window_opened = True          # 别真去弹 tkinter 窗口

    print("== 1. 页面首次显示 → 自动启动 5423 服务 ==")
    page.show()
    pump(3)
    for _ in range(40):
        if page._svc_ok:
            break
        pump(0.25)
    assert page._svc_ok, page.svc_state_label.text()
    port = page._port
    print("   服务已就绪:", page.svc_state_label.text())
    assert port == 5423, port

    print("== 2. 点「开始录制」→ POST /record/start ==")
    page._toggle_record()
    pump(1.5)
    st = requests.get(f"http://127.0.0.1:{port}/status", timeout=3).json()
    print("   /status.recording =", st["recording"], "| 按钮 =", page.rec_btn.text())
    assert st["recording"] is True
    assert page.rec_btn.text().startswith("■")

    print("== 3. 手机推帧（合成）→ 页面状态栏应刷新 ==")
    body = jpeg()
    for i in range(8):
        requests.post(f"http://127.0.0.1:{port}/upload", data=body,
                      headers={"Content-Type": "image/jpeg", "X-Capture-Ts": str(i * 16),
                               "X-Ctrl": "1"}, timeout=3)
        time.sleep(0.03)
    pump(2.5)                                 # 等页面 1s 一次的 /status 轮询
    print("   状态栏:", page.svc_stat_label.text())
    print("   录制行:", page.rec_status_label.text())
    assert "收到帧" in page.svc_stat_label.text()
    assert "127.0.0.1" in page.svc_state_label.text()

    print("== 4. 点「停止录制」→ /record/stop，再 /stop 收尾 ==")
    page._toggle_record()
    pump(1.5)
    requests.post(f"http://127.0.0.1:{port}/stop", timeout=10)
    pump(6)
    st = requests.get(f"http://127.0.0.1:{port}/status", timeout=3).json()
    print("   最近产物:", [f["filename"] for f in st["last_files"]])
    assert st["last_files"], "没有录制产物"
    assert page.rec_btn.text().startswith("●")

    print("== 5. 「手机投屏到电脑」→ 给手机发 mirror_start（带本机地址）==")
    page._toggle_phone_mirror()
    pump(0.5)
    print("   已发送:", FakeManager.sent[-1])
    action, extra = FakeManager.sent[-1]
    assert action == "mirror_start" and extra.get("mirror_port") == port
    assert page.phone_to_pc_btn.text() == "停止手机投屏"
    page._toggle_phone_mirror()
    pump(0.3)
    assert FakeManager.sent[-1][0] == "mirror_stop"

    print("== 6. 点「停止投屏服务」==")
    page._stop_service()
    for _ in range(40):
        if not page._svc_ok:
            break
        pump(0.25)
    print("   ", page.svc_state_label.text())
    assert not page._svc_ok
    print("\nALL OK ✅  投屏页 ↔ 5423 服务 全链路自测通过")


if __name__ == "__main__":
    main()
