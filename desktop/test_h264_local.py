# -*- coding: utf-8 -*-
"""本地自测：不用手机，直接按**手机端的真实协议**灌数据，检查电脑端能否出画。

模拟的是 phonemirrorservice.kt 的行为：
  1. POST /upload，头 X-H264:1 / X-Frame-W / X-Frame-H / X-Key，
     body 是**多帧合并的 Annex-B H.264**（批量合并后的形态）；
  2. 读 /status 看 received / live.fps / live.bytes；
  3. 读 /stream 数 MJPEG part 个数，并取 /frame.jpg 两次比 MD5
     —— 后者是"画面到底有没有更新"的硬证据。

用法：
    python test_h264_local.py            # 用 ffmpeg 造流
"""
import hashlib
import io
import os
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)

import requests  # noqa: E402

FF = os.path.join(HERE, "ffmpeg", "bin", "ffmpeg.exe")
PORT = 15499
TOKEN = "541881452418845"
BASE = "http://127.0.0.1:%d" % PORT
HDRS = {"Authorization": "Bearer " + TOKEN}
W, H = 540, 1168


def make_stream(seconds=4, fps=60):
    """造一段 H.264 裸流（Annex-B），尽量贴近手机端码率。"""
    out = os.path.join(HERE, ".test_h264.h264")
    cmd = [FF, "-y", "-hide_banner", "-loglevel", "error",
           "-f", "lavfi", "-i", "testsrc=size=%dx%d:rate=%d" % (W, H, fps),
           "-t", str(seconds),
           "-c:v", "libx264", "-preset", "ultrafast",
           "-b:v", "2100k", "-g", str(fps),   # 1 秒一个 I 帧，和手机端一致
           "-f", "h264", out]
    subprocess.run(cmd, timeout=180, check=True)
    with open(out, "rb") as f:
        return f.read()


def main():
    os.environ["PHONEHUB_MIRROR_PORT"] = str(PORT)
    # 把输出目录指到工程内（沙箱下写工作区外会被拒）
    os.environ.setdefault("PHONEHUB_TEST", "1")
    import mirror_server as ms

    ms.start_server_thread(port=PORT)
    time.sleep(2.5)
    print("[1] 服务已启动 :%d" % PORT)

    raw = make_stream()
    print("[2] 造流完成: %.1f KB" % (len(raw) / 1024.0))

    # ---- 后台起一个 /stream 消费者，统计真实推出的 part 数 ----
    stats = {"parts": 0, "bytes": 0, "stop": False}

    def consume():
        try:
            r = requests.get(BASE + "/stream", headers=HDRS, stream=True, timeout=30)
            buf = b""
            for chunk in r.iter_content(8192):
                if stats["stop"]:
                    break
                buf += chunk
                stats["bytes"] += len(chunk)
                stats["parts"] = buf.count(b"--frame\r\n")
        except Exception as e:
            print("   /stream 异常:", type(e).__name__, e)

    t = threading.Thread(target=consume, daemon=True)
    t.start()
    time.sleep(1.0)
    print("[3] /stream 消费者已接入")

    # ---- 按手机端的批量形态灌数据：每次 30KB，头带 X-H264 ----
    hdr = dict(HDRS)
    hdr.update({"Content-Type": "application/x-ph-h264", "X-H264": "1",
                "X-Key": "1", "X-Frame-W": str(W), "X-Frame-H": str(H)})
    sent = 0
    fails = 0
    for i in range(0, len(raw), 30000):
        try:
            rr = requests.post(BASE + "/upload", data=raw[i:i + 30000],
                               headers=hdr, timeout=5)
            if rr.status_code == 200:
                sent += 1
            else:
                fails += 1
                print("   非200:", rr.status_code, rr.text[:100])
        except Exception as e:
            fails += 1
            print("   异常:", type(e).__name__, str(e)[:60])
        time.sleep(0.008)          # ≈ 手机端 10 请求/秒的节奏
    print("[4] 上传完成: 成功 %d 批 / 失败 %d 批" % (sent, fails))

    # ---- 采样 /status ----
    print("[5] /status 采样:")
    for k in range(4):
        s = requests.get(BASE + "/status", headers=HDRS, timeout=3).json()
        print("     received=%s  live.fps=%s  bytes=%s  %sx%s"
              % (s.get("received"), s["live"]["fps"], s["live"]["bytes"],
                 s["live"]["w"], s["live"]["h"]))
        time.sleep(0.6)

    # ---- 硬证据：/frame.jpg 连取两次比 MD5 ----
    a = requests.get(BASE + "/frame.jpg", headers=HDRS, timeout=5)
    # 再灌一点，确认画面真的动
    for i in range(0, min(len(raw), 300000), 30000):
        requests.post(BASE + "/upload", data=raw[i:i + 30000], headers=hdr, timeout=5)
        time.sleep(0.01)
    b = requests.get(BASE + "/frame.jpg", headers=HDRS, timeout=5)
    ma = hashlib.md5(a.content).hexdigest() if a.status_code == 200 else "none"
    mb = hashlib.md5(b.content).hexdigest() if b.status_code == 200 else "none"
    print("[6] /frame.jpg  A=%s(%d字节)  B=%s(%d字节)"
          % (ma[:12], len(a.content), mb[:12], len(b.content)))
    changed = ma != mb and ma != "none"
    print("     画面是否在更新:", "✓ 是" if changed else "✗ 否（停在第一帧）")

    stats["stop"] = True
    time.sleep(0.5)
    print("[7] /stream 共推出 part 数: %d（%.1f KB）"
          % (stats["parts"], stats["bytes"] / 1024.0))

    with ms._h264_lock:
        decoded = ms._h264_frames_decoded
    print("[8] 解码线程出帧总数: %d" % decoded)

    ok = changed and stats["parts"] > 30 and decoded > 100
    print("\n==== 结论: %s ====" % ("通过 ✓" if ok else "失败 ✗"))
    ms.stop_server()
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
