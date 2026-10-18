# -*- coding: utf-8 -*-
"""本地自测：抗抖动缓冲**真的**能把锯齿帧率变平滑吗？

做法：
  1. 起 mirror_server；
  2. 模拟「手机端以 60fps 产出、但网络有 ±20ms 抖动」——
     用随机 sleep 把灌入 /upload 的间隔打乱（这正是真实 WiFi 的表现）；
  3. 起两个 /stream 消费端，一个**开**抗抖动、一个**关**（用 environ 控制），
     分别记录每个 part 的到达时刻；
  4. 比较两者的「帧间隔标准差」：小 = 平滑。

⚠️ 关抗抖动的对照组需要 monkeypatch：直接把 JITTER_MIN/MAX 设成 0 并
    把 depth 恒为 0，走"立即吐"的老路径。
"""
import os
import statistics
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)

PORT = 15491
TOKEN = "541881452418845"
BASE = "http://127.0.0.1:%d" % PORT
HDRS = {"Authorization": "Bearer " + TOKEN}
W, H = 540, 1168


def consume(tag, stop, out):
    """接 /stream，记录每个 MJPEG part 的到达时刻。"""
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
                head = buf[:he]
                m = re_search_content_length(head)
                if not m:
                    buf = buf[he + 4:]
                    continue
                n = int(m)
                bs = he + 4
                if len(buf) < bs + n:
                    break
                buf = buf[bs + n:]
                out.append(time.monotonic())
    except Exception as e:
        print("   [%s] 异常 %s" % (tag, e))


def re_search_content_length(head):
    i = head.find(b"Content-Length:")
    if i < 0:
        return None
    j = head.find(b"\r\n", i)
    return head[i + 15:j].strip().decode()


def intervals(ts):
    return [b - a for a, b in zip(ts, ts[1:])]


def report(tag, ts, dur):
    n = len(ts)
    iv = intervals(ts)
    if n < 5:
        print("   [%s] 样本太少(%d)" % (tag, n))
        return None
    fps = (n - 1) / dur
    sd = statistics.pstdev(iv[1:]) * 1000.0        # 去掉首帧（含连接建立）
    mx = max(iv[1:]) * 1000.0
    print("   [%s] 收到 %d part | 实测 %.1f fps | 帧间隔 std %.1fms | 最大 %.1fms"
          % (tag, n, fps, sd, mx))
    return {"fps": fps, "std_ms": sd, "max_ms": mx, "n": n}


def main():
    import requests
    os.environ["PHONEHUB_MIRROR_PORT"] = str(PORT)
    import mirror_server as ms

    assert ms.start_server_thread(port=PORT)
    time.sleep(2.5)
    print("[1] 服务 :%d" % PORT)

    tmp = os.path.join(HERE, ".jit.h264")
    subprocess.run([ms.FFMPEG, "-y", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc=size=%dx%d:rate=60" % (W, H),
                    "-t", "5", "-c:v", "libx264", "-preset", "ultrafast",
                    "-b:v", "2100k", "-g", "60", "-f", "h264", tmp],
                   timeout=180, check=True)
    raw = open(tmp, "rb").read()
    print("[2] 测试流 %.1f KB" % (len(raw) / 1024.0))

    hdr = {"Authorization": "Bearer " + TOKEN,
           "Content-Type": "application/x-ph-h264", "X-H264": "1",
           "X-Key": "1", "X-Frame-W": str(W), "X-Frame-H": str(H)}

    stop = {"v": False}
    a_out, b_out = [], []
    ta = threading.Thread(target=consume, args=("抖动", stop, a_out), daemon=True)
    ta.start()
    time.sleep(1.0)

    # 灌入：60fps 名义，但间隔随机 ±18ms（模拟真实 WiFi 抖动）
    import random
    random.seed(7)
    t_end = time.time() + 5.0
    sent = 0
    while time.time() < t_end:
        for i in range(0, len(raw), 60000):
            try:
                requests.post(BASE + "/upload", data=raw[i:i + 60000],
                              headers=hdr, timeout=5)
                sent += 1
            except Exception as e:
                print("   upload 失败", e)
            time.sleep(max(0.001, 1.0 / 60 + random.uniform(-0.018, 0.018)))
    print("[3] 灌入 %d 批（间隔含 ±18ms 随机抖动）" % sent)

    # 第二组：关掉抗抖动（把深度钉 0），灌同样带抖动的流
    print("[4] 对照组：关闭抗抖动")
    with ms._live_lock:
        ms._live_queue.clear()
    time.sleep(0.5)
    tb = threading.Thread(target=consume, args=("无缓冲", stop, b_out), daemon=True)
    tb.start()
    time.sleep(1.0)
    saved_min, saved_max = ms.JITTER_MIN_FRAMES, ms.JITTER_MAX_FRAMES
    ms.JITTER_MIN_FRAMES = 0
    ms.JITTER_MAX_FRAMES = 0
    t_end = time.time() + 5.0
    while time.time() < t_end:
        for i in range(0, len(raw), 60000):
            try:
                requests.post(BASE + "/upload", data=raw[i:i + 60000],
                              headers=hdr, timeout=5)
            except Exception:
                pass
            time.sleep(max(0.001, 1.0 / 60 + random.uniform(-0.018, 0.018)))
    time.sleep(2.0)
    ms.JITTER_MIN_FRAMES, ms.JITTER_MAX_FRAMES = saved_min, saved_max
    stop["v"] = True
    time.sleep(0.6)

    print("[5] 结果比较：")
    ra = report("有抗抖动", a_out, 5.0)
    rb = report("无抗抖动", b_out, 5.0)
    if ra and rb:
        print()
        print("    帧率     : %.1f → %.1f fps" % (rb["fps"], ra["fps"]))
        print("    间隔标准差: %.1f → %.1f ms  %s"
              % (rb["std_ms"], ra["std_ms"],
                 "✓ 更平滑" if ra["std_ms"] < rb["std_ms"] else "✗ 没改善"))
        print("    最大间隔  : %.1f → %.1f ms" % (rb["max_ms"], ra["max_ms"]))
    ms.stop_server()
    try:
        os.remove(tmp)
    except Exception:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
