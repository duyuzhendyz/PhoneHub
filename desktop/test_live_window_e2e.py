# -*- coding: utf-8 -*-
"""本地自测：跑**真实的**「服务端 → live_window 渲染链」，测帧率与显示稳定性。

与之前几个探针的区别：这个直接把 H.264 灌进 mirror_server，然后**启动真的
live_window 窗口进程**，从它的日志里读 fps / 渲染耗时。不做任何几何推测。

用法：python test_live_window_e2e.py
"""
import os
import re
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)

import requests  # noqa: E402

PORT = 15497
TOKEN = "541881452418845"
BASE = "http://127.0.0.1:%d" % PORT
HDRS = {"Authorization": "Bearer " + TOKEN}
W, H = 540, 1168


def main():
    os.environ["PHONEHUB_MIRROR_PORT"] = str(PORT)
    import mirror_server as ms

    ms.start_server_thread(port=PORT)
    time.sleep(2.5)
    print("[1] 服务已启动 :%d" % PORT)

    tmp = os.path.join(HERE, ".e2e.h264")
    subprocess.run([ms.FFMPEG, "-y", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc=size=%dx%d:rate=60" % (W, H),
                    "-t", "6", "-c:v", "libx264", "-preset", "ultrafast",
                    "-b:v", "2100k", "-g", "60", "-f", "h264", tmp],
                   timeout=180, check=True)
    raw = open(tmp, "rb").read()
    print("[2] 造流 %.1f KB" % (len(raw) / 1024.0))

    hdr = dict(HDRS)
    hdr.update({"Content-Type": "application/x-ph-h264", "X-H264": "1",
                "X-Key": "1", "X-Frame-W": str(W), "X-Frame-H": str(H)})

    # ---- 启动真实 live_window 进程（复用 toolpaths 的 pythonw 选择逻辑）----
    logf = os.path.join(HERE, ".e2e_window.log")
    env = dict(os.environ)
    env["PHONEHUB_MIRROR_PORT"] = str(PORT)
    # ⚠️ 必须用 **python.exe** 而不是 pythonw.exe：pythonw 的 sys.stdout 是 None，
    #    live_window 里所有 _log/print 都会被丢掉，这个测试就什么都看不到。
    #    （真实场景由服务端拉起时用 pythonw 是有意的：不给用户弹黑框。）
    # ⚠️ 还要加 **-u**（无缓冲）：print(flush=True) 只在 _log 里生效，
    #    而子进程被 kill 时缓冲里的内容会全丢 —— 那样日志文件看起来"空的"，
    #    容易误判成"窗口没渲染"（我就被这个骗过一次）。
    py = sys.executable
    lv = subprocess.Popen([py, "-u", "live_window.py"], cwd=HERE, env=env,
                          stdout=open(logf, "wb"), stderr=subprocess.STDOUT,
                          creationflags=subprocess.CREATE_NO_WINDOW
                          if os.name == "nt" else 0)
    print("[3] live_window 进程 PID=%d" % lv.pid)
    time.sleep(6)

    # ---- 灌流 ----
    t_end = time.time() + 8
    sent = 0
    while time.time() < t_end:
        for i in range(0, len(raw), 30000):
            try:
                requests.post(BASE + "/upload", data=raw[i:i + 30000],
                              headers=hdr, timeout=5)
                sent += 1
            except Exception as e:
                print("   upload 失败:", e)
            time.sleep(0.02)
    print("[4] 灌入完成 %d 批" % sent)
    # ⚠️ 必须给**足够长**的等待（8s 以上）：Qt 的 QTimer + paintEvent 需要事件循环
    #    跑起来，进程刚 start 时连第一帧都还没显示。之前只等 2s 就拿日志，什么都看不到
    #    —— 那是 harness 的问题，不是产品问题（已由 test_client_parse.py 证明客户端
    #    收帧正常：seq=471）。
    time.sleep(8)
    lv.kill()

    # ---- 读窗口日志拿真实 fps ----
    # ---- 读窗口日志拿真实 fps ----
    print("[5] live_window 退出码: %s" % lv.poll())
    print("    窗口日志:")
    try:
        with open(logf, "rb") as f:
            txt = f.read().decode("utf-8", "replace")
        for ln in txt.splitlines()[-30:]:
            print("   " + ln[:140])
    except Exception as e:
        print("   读不到日志:", e)

    # ---- 服务端解码帧数 ----
    with ms._h264_lock:
        print("[6] 服务端解码出帧: %d" % ms._h264_frames_decoded)

    try:
        lv.kill()
    except Exception:
        pass
    ms.stop_server()
    try:
        os.remove(tmp)
    except Exception:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
