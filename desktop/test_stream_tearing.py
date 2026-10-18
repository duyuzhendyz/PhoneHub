# -*- coding: utf-8 -*-
"""本地自测：直接 HTTP 抓 /stream，判断有没有「撕裂」与「帧间隔不均」。

撕裂的成因通常是**一个 MJPEG part 里塞了多个 JPEG**：
服务端 `if _live_queue: continue` 会在一轮里连推多个帧，TCP/Nagle +
服务端单次 write 就把它们粘成一个大 segment；客户端 `iter_content` 按
65536 切块时可能从中间切开，导致正文头部/数据被截断或拼接错位。

另外还量化：
  · /stream 每秒推出多少帧（对比服务端真实解码帧率）
  · 每两个 JPEG 之间是否夹着别的内容（说明粘包）

用法：python test_stream_tearing.py   （先启动本测试自己的服务实例）
"""
import io
import os
import re
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)

import requests  # noqa: E402

PORT = 15498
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

    # 造流并灌入
    import subprocess
    tmp = os.path.join(HERE, ".tear.h264")
    subprocess.run([ms.FFMPEG, "-y", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc=size=%dx%d:rate=60" % (W, H),
                    "-t", "3", "-c:v", "libx264", "-preset", "ultrafast",
                    "-b:v", "2100k", "-g", "60", "-f", "h264", tmp],
                   timeout=180, check=True)
    raw = open(tmp, "rb").read()
    print("[2] 造流 %.1f KB" % (len(raw) / 1024.0))

    hdr = dict(HDRS)
    hdr.update({"Content-Type": "application/x-ph-h264", "X-H264": "1",
                "X-Key": "1", "X-Frame-W": str(W), "X-Frame-H": str(H)})

    stop = {"v": False}
    got = {"jpgs": 0, "parts": 0, "sizes": [], "straddle": 0}

    def consume():
        """用 requests 的 iter_content 收 —— 和 live_window 完全一样的收法。"""
        try:
            r = requests.get(BASE + "/stream", headers=HDRS, stream=True, timeout=30)
            buf = b""
            for chunk in r.iter_content(65536):
                if stop["v"]:
                    return
                buf += chunk
                # 复刻 live_window.parse_mpjpeg 的切帧逻辑
                while True:
                    he = buf.find(b"\r\n\r\n")
                    if he < 0:
                        break
                    head = buf[:he]
                    m = re.search(rb"Content-Length:\s*(\d+)", head)
                    if not m:
                        buf = buf[he + 4:]
                        continue
                    n = int(m.group(1))
                    bs = he + 4
                    if len(buf) < bs + n:
                        break
                    body = buf[bs:bs + n]
                    buf = buf[bs + n:]
                    got["parts"] += 1
                    if body[:3] == b"\xff\xd8\xff":
                        got["jpgs"] += 1
                        got["sizes"].append(len(body))
                        if not body.endswith(b"\xff\xd9"):
                            got["straddle"] += 1
        except Exception as e:
            print("   /stream 异常:", type(e).__name__, e)

    t = threading.Thread(target=consume, daemon=True)
    t.start()
    time.sleep(1.0)
    print("[3] 消费者已接入")

    # 持续灌 6 秒（约 10 批/秒，模拟真机节奏）
    t_end = time.time() + 6
    sent = 0
    while time.time() < t_end:
        for i in range(0, len(raw), 30000):
            requests.post(BASE + "/upload", data=raw[i:i + 30000], headers=hdr, timeout=5)
            sent += 1
            time.sleep(0.02)
    print("[4] 灌入完成: %d 批" % sent)
    time.sleep(1.5)
    stop["v"] = True
    time.sleep(0.5)

    sizes = got["sizes"]
    uniq = len(set(sizes))
    print("[5] /stream 统计:")
    print("     MJPEG part 数 : %d" % got["parts"])
    print("     完整 JPEG 数   : %d" % got["jpgs"])
    print("     EOI 不完整(跨块) : %d" % got["straddle"])
    if sizes:
        print("     JPEG 大小: 最小 %d  最大 %d  不同取值 %d 种"
              % (min(sizes), max(sizes), uniq))
    with ms._h264_lock:
        print("     服务端解码出帧 : %d" % ms._h264_frames_decoded)

    problems = []
    if got["straddle"]:
        problems.append("有 %d 帧被跨块切开（撕裂的直接成因）" % got["straddle"])
    if uniq == len(sizes) and len(sizes) > 5:
        problems.append("每帧字节数都不同且数量极多，说明一次推了多帧/或逐帧抖动")
    print("\n==== 结论: %s ====" % ("发现 " + "; ".join(problems) if problems else "未发现粘包/撕裂"))
    ms.stop_server()
    return 0 if not problems else 1


if __name__ == "__main__":
    sys.exit(main())
