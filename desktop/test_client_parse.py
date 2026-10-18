# -*- coding: utf-8 -*-
"""本地自测：用 **live_window 的真实 parse_mpjpeg** 收 /stream，看帧有没有到位。

前面 e2e 测试暴露的现象是：服务端解码出 711 帧、HTTP 层「观看端接入」，
但 live_window 日志里没有「已显示第一帧」——怀疑帧在**客户端切帧**这一段丢了。

这个探针把 live_window.parse_mpjpeg 原样拿来收 /stream，不启动 Qt，
因此不依赖 GUI、也不受 pythonw 影响，可以精确定位是网络问题还是解析问题。
"""
import os
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)

import requests  # noqa: E402

PORT = 15495
TOKEN = "541881452418845"
BASE = "http://127.0.0.1:%d" % PORT
HDRS = {"Authorization": "Bearer " + TOKEN}
W, H = 540, 1168


def main():
    os.environ["PHONEHUB_MIRROR_PORT"] = str(PORT)
    import mirror_server as ms
    import live_window as lw

    ms.start_server_thread(port=PORT)
    time.sleep(2.5)
    print("[1] 服务已启动 :%d" % PORT)

    import subprocess
    tmp = os.path.join(HERE, ".parse.h264")
    subprocess.run([ms.FFMPEG, "-y", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc=size=%dx%d:rate=60" % (W, H),
                    "-t", "4", "-c:v", "libx264", "-preset", "ultrafast",
                    "-b:v", "2100k", "-g", "60", "-f", "h264", tmp],
                   timeout=180, check=True)
    raw = open(tmp, "rb").read()
    print("[2] 造流 %.1f KB" % (len(raw) / 1024.0))

    hdr = dict(HDRS)
    hdr.update({"Content-Type": "application/x-ph-h264", "X-H264": "1",
                "X-Key": "1", "X-Frame-W": str(W), "X-Frame-H": str(H)})

    stop = {"v": False}
    stat = {"parts": 0, "jpeg": 0, "seq": 0, "kind": "", "err": ""}

    def consume():
        """完全按 live_window.reader_thread 的做法来。"""
        try:
            sess = requests.Session()
            with sess.get(BASE + "/stream", stream=True, timeout=(5, 15),
                          headers=HDRS) as r:
                print("    /stream HTTP %d" % r.status_code)
                buf = b""
                for chunk in r.iter_content(65536):
                    if stop["v"]:
                        break
                    buf = lw.parse_mpjpeg(buf + chunk)
        except Exception as e:
            stat["err"] = "%s: %s" % (type(e).__name__, e)

    t = threading.Thread(target=consume, daemon=True)
    t.start()
    time.sleep(1.5)
    print("[3] /stream 消费者已接入")

    # 灌流
    t_end = time.time() + 5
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
    print("[4] 灌入 %d 批" % sent)
    time.sleep(2)
    stop["v"] = True
    time.sleep(0.5)

    snap = lw.snapshot()
    with ms._h264_lock:
        dec = ms._h264_frames_decoded
    print("[5] live_window.SHARED:")
    print("     seq        = %d" % snap["seq"])
    print("     kind       = %r" % snap["kind"])
    print("     jpeg 长度  = %s" % (len(snap["jpeg"]) if snap["jpeg"] else None))
    print("     tiles      = %s" % ("有" if snap["tiles"] else "None"))
    print("     connected  = %s  error=%r" % (snap["connected"], snap["error"]))
    print("[6] 服务端解码帧: %d" % dec)
    if stat["err"]:
        print("[7] /stream 异常: %s" % stat["err"])

    ok = snap["seq"] > 100 and dec > 100
    print("\n==== 结论: %s ====" % ("通过 ✓（客户端收帧正常）" if ok else "失败 ✗"))
    ms.stop_server()
    try:
        os.remove(tmp)
    except Exception:
        pass
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
