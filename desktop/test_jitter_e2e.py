# -*- coding: utf-8 -*-
"""端到端：抗抖动缓冲是否真能把「带抖动的 60fps 源」变成平滑输出。

测法（公平版）：
  · 源：H.264 测试流，以 60fps 名义灌 /upload，但**间隔加 ±18ms 随机抖动**
        （真实 WiFi 实测 mdev 9.2ms，这里取更狠的 ±18ms 做压力测试）
  · 观测：从 /stream 收 part，记录每帧到达时刻
  · 对照：同一份流灌两次，第一次开抗抖动（depth=2），第二次关（depth=0）

关键指标：**帧间隔的标准差**（std）。std 小 = 平滑 = 不卡。
"""
import os
import random
import re
import statistics
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)

# ⚠️ 端口从 15489 改成 15496（2026-10-18 修）：15489 被
#    docs/bench/bench_stream.py 占用（那是 task-1 的 /stream 帧率基准），
#    两边同时跑会 bind 失败，表现为「服务启动失败」的假阳性。
#    全工程测试端口分配：15491/15492/15493/15494/15495/15496/15497/15498/15499，
#    15489 留给 bench，别再用。
PORT = 15496
TOKEN = "541881452418845"
BASE = "http://127.0.0.1:%d" % PORT
HDRS = {"Authorization": "Bearer " + TOKEN}
W, H = 540, 1168
DUR = 6.0


def consume(stop, out):
    import requests
    buf = b""
    try:
        r = requests.get(BASE + "/stream", headers=HDRS, stream=True, timeout=60)
        for chunk in r.iter_content(65536):
            if stop["v"]:
                return
            buf += chunk
            while True:
                he = buf.find(b"\r\n\r\n")
                if he < 0:
                    if len(buf) > 8192:
                        buf = buf[-4096:]
                    break
                i = buf.find(b"Content-Length:", 0, he)
                if i < 0:
                    buf = buf[he + 4:]
                    continue
                j = buf.find(b"\r\n", i)
                n = int(buf[i + 15:j].strip())
                bs = he + 4
                if len(buf) < bs + n:
                    break
                buf = buf[bs + n:]
                out.append(time.monotonic())
    except Exception as e:
        print("   consumer 异常:", type(e).__name__, e)


def feed(requests, raw, seed):
    """按 60fps + ±18ms 随机抖动灌流。"""
    rnd = random.Random(seed)
    hdr = dict(HDRS)
    hdr.update({"Content-Type": "application/x-ph-h264", "X-H264": "1",
                "X-Key": "1", "X-Frame-W": str(W), "X-Frame-H": str(H)})
    t_end = time.time() + DUR
    sent = 0
    while time.time() < t_end:
        for i in range(0, len(raw), 60000):
            try:
                requests.post(BASE + "/upload", data=raw[i:i + 60000],
                              headers=hdr, timeout=3)
                sent += 1
            except Exception:
                pass
            time.sleep(max(0.001, 1.0 / 60 + rnd.uniform(-0.018, 0.018)))
    return sent


def report(tag, ts):
    n = len(ts)
    if n < 10:
        print("   [%s] 样本太少: %d" % (tag, n))
        return None
    iv = [b - a for a, b in zip(ts, ts[1:])][1:]     # 丢首帧（含连接建立）
    sd = statistics.pstdev(iv) * 1000.0
    mx = max(iv) * 1000.0
    fps = (n - 1) / DUR
    print("   [%s] %d 帧 | %.1f fps | 间隔 std %.1fms | 最大 %.1fms"
          % (tag, n, fps, sd, mx))
    return {"fps": fps, "std": sd, "max": mx, "n": n}


def main():
    import requests
    os.environ["PHONEHUB_MIRROR_PORT"] = str(PORT)
    import mirror_server as ms

    assert ms.start_server_thread(port=PORT)
    time.sleep(2.5)
    print("[1] 服务 :%d" % PORT)

    tmp = os.path.join(HERE, ".e2e_jit.h264")
    subprocess.run([ms.FFMPEG, "-y", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc=size=%dx%d:rate=60" % (W, H),
                    "-t", "7", "-c:v", "libx264", "-preset", "ultrafast",
                    "-b:v", "2100k", "-g", "60", "-f", "h264", tmp],
                   timeout=180, check=True)
    raw = open(tmp, "rb").read()
    print("[2] 测试流 %.1f KB" % (len(raw) / 1024.0))

    # ── 第一轮：开抗抖动 ──
    stop = {"v": False}
    a = []
    threading.Thread(target=consume, args=(stop, a), daemon=True).start()
    time.sleep(1.2)
    print("[3] 第一轮（开抗抖动，depth 起始 %d）" % ms.JITTER_MIN_FRAMES)
    s1 = feed(requests, raw, seed=11)
    time.sleep(1.5)
    print("    灌入 %d 批" % s1)
    stop["v"] = True
    time.sleep(0.8)

    # ── 第二轮：关抗抖动（depth 恒 0）──
    stop2 = {"v": False}
    b = []
    saved_min, saved_max = ms.JITTER_MIN_FRAMES, ms.JITTER_MAX_FRAMES
    ms.JITTER_MIN_FRAMES = 0
    ms.JITTER_MAX_FRAMES = 0
    threading.Thread(target=consume, args=(stop2, b), daemon=True).start()
    time.sleep(1.2)
    print("[4] 第二轮（关抗抖动，对照）")
    s2 = feed(requests, raw, seed=22)
    time.sleep(1.5)
    print("    灌入 %d 批" % s2)
    stop2["v"] = True
    ms.JITTER_MIN_FRAMES, ms.JITTER_MAX_FRAMES = saved_min, saved_max
    time.sleep(0.6)

    print("[5] 结果：")
    ra = report("开抗抖动", a)
    rb = report("关抗抖动", b)
    if ra and rb:
        print()
        print("    帧间隔 std : %.1f → %.1f ms  %s"
              % (rb["std"], ra["std"],
                 "✓ 更平滑" if ra["std"] < rb["std"] * 0.8 else "△ 有改善但不明显"
                 if ra["std"] < rb["std"] else "✗ 无改善"))
        print("    最大间隔   : %.1f → %.1f ms" % (rb["max"], ra["max"]))
        print("    fps        : %.1f → %.1f" % (rb["fps"], ra["fps"]))
        print("    代价       : 缓冲 %d~%d 帧 = 延迟 +%d~%d ms"
              % (saved_min, saved_max,
                 int(saved_min * 1000 / 60), int(saved_max * 1000 / 60)))
    ms.stop_server()
    try:
        os.remove(tmp)
    except Exception:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
