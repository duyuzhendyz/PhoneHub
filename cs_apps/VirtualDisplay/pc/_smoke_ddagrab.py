# -*- coding: utf-8 -*-
"""冒烟测试：实际跑 server.py 的 ddagrab 抓屏线程，确认能抓到虚拟屏并出帧。"""
import os
import sys
import time
import threading

os.environ["PHONEHUB_VD_BACKEND"] = "ddagrab"
os.environ["PHONEHUB_VD_ALWAYS"] = "1"      # 没有观看者也一直抓
os.environ["PHONEHUB_VD_FPS"] = "60"
os.environ["PHONEHUB_VD_WIDTH"] = "960"
os.environ["PHONEHUB_VD_QSCALE"] = "10"

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import server  # noqa: E402

print("ffmpeg(ddagrab-capable):", server._find_ffmpeg(need_filter="ddagrab"))
print("current_monitor:", server.current_monitor())

t = threading.Thread(target=server.capture_loop, daemon=True)
t.start()

for i in range(6):
    time.sleep(1.5)
    with server._state_lock:
        print("t=%.1fs backend=%s fps=%.1f frame=%dx%d seq=%d rect=%s"
              % ((i + 1) * 1.5, server._backend_name, server._capture_fps,
                 server._frame_w, server._frame_h, server._frame_seq,
                 server._monitor_rect))

with server._state_lock:
    ok = server._latest_frame is not None and server._frame_seq > 0
print("\nRESULT:", "PASS" if ok else "FAIL", "backend=", server._backend_name)
