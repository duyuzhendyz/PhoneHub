# -*- coding: utf-8 -*-
"""端到端测速：同时量「解码帧率」和「/stream 推给窗口的帧率」。

为什么要两个数：
  · 解码帧率（/status 里 decoded 的增量）= PC 吃下了多少帧
  · /stream 帧率 = 「手机屏幕」窗口真正收到多少帧 ← 用户看到的 fps 就是它
两者差得多，说明瓶颈在覆盖模型/等待逻辑；两个都低，说明瓶颈在手机端产帧或上传。

用法：
  python measure_e2e.py [秒数] [stream客户端数]
"""
import re
import sys
import threading
import time
import urllib.request

TOKEN = "541881452418845"
BASE = "http://127.0.0.1:5423"
HDR = {"Authorization": f"Bearer {TOKEN}"}


def get_status():
    req = urllib.request.Request(f"{BASE}/status", headers=HDR)
    with urllib.request.urlopen(req, timeout=5) as r:
        import json
        return json.loads(r.read().decode("utf-8"))


class StreamCounter:
    """模仿 live_window：连上 /stream，数收到多少帧。"""

    def __init__(self):
        self.frames = 0
        self.bytes = 0
        self.err = None
        self._stop = False

    def run(self):
        try:
            req = urllib.request.Request(f"{BASE}/stream", headers=HDR)
            with urllib.request.urlopen(req, timeout=10) as r:
                buf = b""
                while not self._stop:
                    chunk = r.read(65536)
                    if not chunk:
                        break
                    self.bytes += len(chunk)
                    buf += chunk
                    # 每个 part 以 --frame 开头
                    n = buf.count(b"--frame")
                    if n:
                        self.frames += n
                        idx = buf.rfind(b"--frame")
                        buf = buf[idx:]
        except Exception as e:
            self.err = f"{e.__class__.__name__}: {e}"

    def stop(self):
        self._stop = True


def main():
    secs = int(sys.argv[1]) if len(sys.argv) > 1 else 20
    ncli = int(sys.argv[2]) if len(sys.argv) > 2 else 1

    clients = [StreamCounter() for _ in range(ncli)]
    for c in clients:
        threading.Thread(target=c.run, daemon=True).start()
    time.sleep(1.5)

    samples = []
    t0 = time.monotonic()
    prev = None
    while time.monotonic() - t0 < secs:
        try:
            st = get_status()
        except Exception as e:
            print(f"  status 失败: {e}")
            time.sleep(1)
            continue
        now = time.monotonic()
        dec = st.get("pipeline", {}).get("decoded_frames")
        if dec is None:
            dec = st.get("decode_frames")
        recv = st.get("received")
        live = st.get("live") or {}
        xf = st.get("xfer") or {}
        spf = sum(c.frames for c in clients)
        if prev:
            dt = now - prev[0]
            dps = (dec - prev[1]) / dt if (dec is not None and prev[1] is not None) else 0
            rps = (recv - prev[2]) / dt if (recv is not None and prev[2] is not None) else 0
            sps = (spf - prev[3]) / dt
            samples.append((dps, rps, sps, xf))
            print(f"  decode={dps:5.1f}fps  recv={rps:5.1f}fps  stream={sps:5.1f}fps  "
                  f"live.fps={live.get('fps')}  src={live.get('src')} "
                  f"queued={xf.get('queued_bytes')} age={xf.get('receiver_age_ms')} "
                  f"gen={xf.get('gen')} seq={xf.get('seq')} gaps={xf.get('seq_gaps')} "
                  f"keyreq={xf.get('need_key_count')} oneway={xf.get('one_way_ms')}", flush=True)
        prev = (now, dec, recv, spf)
        time.sleep(1)

    for c in clients:
        c.stop()
    if samples:
        n = len(samples)
        d = sum(s[0] for s in samples) / n
        r = sum(s[1] for s in samples) / n
        s = sum(s[2] for s in samples) / n
        dmin = min(x[0] for x in samples)
        smin = min(x[2] for x in samples)
        print("\n" + "=" * 70)
        print(f"平均: decode {d:.1f} fps / recv {r:.1f} fps / stream {s:.1f} fps")
        print(f"最低: decode {dmin:.1f} fps / stream {smin:.1f} fps   （用户要的'稳定'看这个）")
        for c in clients:
            if c.err:
                print(f"  stream 客户端异常: {c.err}")
    else:
        print("没采到样本（status 里 decoded/received 字段名可能不同）")
        try:
            print("status keys:", list(get_status().keys()))
            print("pipeline keys:", list((get_status().get("pipeline") or {}).keys()))
        except Exception:
            pass


if __name__ == "__main__":
    main()
