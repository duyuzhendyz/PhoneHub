# -*- coding: utf-8 -*-
"""bench_stream.py 的无管道变体（沙箱禁 named pipe 时用）。

与原版的唯一区别：H.264 解码不靠常驻 ffmpeg 子进程 + pipe（本沙箱
CreatePipe 恒返回 WinError 5），改成**预先**把 H.264 解成 540 个 JPEG
帧落盘（detached 进程 + image2 输出，不碰 pipe），再由本进程按解码
节奏喂给 ms._update_live() —— 这正是 _h264_reader_loop 对 /stream 做的
同一件事（覆盖 _live_jpeg + notify）。

用法：python bench_stream_nopipe.py <phase>
"""
import glob
import json
import os
import sys
import threading
import time

TARGET = r"F:\PhoneHub\desktop"
sys.path.insert(0, TARGET)
os.chdir(TARGET)

import requests  # noqa: E402

PHASE = sys.argv[1] if len(sys.argv) > 1 else "before"
PORT = 15489
TOKEN = "541881452418845"
BASE = "http://127.0.0.1:%d" % PORT
HDRS = {"Authorization": "Bearer " + TOKEN}
W, H = 540, 1168
DUR = 6.0
FRAMES_DIR = r"F:\PhoneHub\.tmp\dec"
FRAME_POOL = r"F:\PhoneHub\.tmp\frame_pool.pkl"
POOL = []
OUT = "F:\PhoneHub\.tmp\bench_%s_nopipe.json" % PHASE


def _stats(ts, dur):
    iv = [b - a for a, b in zip(ts, ts[1:])][1:]
    if len(iv) < 5:
        return None
    iv.sort()
    return {
        "n": len(ts),
        "fps": round((len(ts) - 1) / dur, 2),
        "median_iv_ms": round(iv[len(iv) // 2] * 1000.0, 2),
        "p95_iv_ms": round(iv[min(len(iv) - 1, int(len(iv) * 0.95))] * 1000.0, 2),
        "max_iv_ms": round(iv[-1] * 1000.0, 2),
    }


def consume(stop, out, label, dbg=None):
    buf = b""
    try:
        r = requests.get(BASE + "/stream", headers=HDRS, stream=True, timeout=(5, 30))
        assert r.status_code == 200, r.status_code
        for chunk in r.iter_content(65536):
            if dbg is not None:
                dbg["chunks"] += 1
                dbg["bytes"] += len(chunk)
            if stop["v"]:
                return
            buf += chunk
            if len(buf) > 200000:
                print("   [%s] buf 高压 %d" % (label, len(buf)))
            while True:
                he = buf.find(b"\r\n\r\n")
                if he < 0:
                    if len(buf) > 8192:
                        buf = buf[-4096:]
                    break
                head = buf[:he]
                i = head.find(b"Content-Length:")
                if i < 0:
                    buf = buf[he + 4:]
                    continue
                j = head.find(b"\r\n", i)
                n = int(head[i + 15:j].strip())
                bs = he + 4
                if len(buf) < bs + n:
                    break
                buf = buf[bs + n:]
                out.append(time.monotonic())
    except Exception as e:
        print("   [%s] /stream 异常 %s: %s" % (label, type(e).__name__, e))


def make_jpeg():
    import cv2
    import numpy as np
    img = np.full((H, W, 3), (30, 60, 90), dtype=np.uint8)
    ok, enc = cv2.imencode(".jpg", img, [int(cv2.IMWRITE_JPEG_QUALITY), 70])
    return enc.tobytes()


def baseline(ms):
    stop = {"v": False}
    out = []
    dbg = {"chunks": 0, "bytes": 0}
    t = threading.Thread(target=consume, args=(stop, out, "baseline", dbg), daemon=True)
    t.start()
    time.sleep(1.5)

    t_end = time.time() + DUR
    writes = 0
    # ⚠️⚠️ 每帧必须是**不同的 bytes 对象且内容不同**（见 POOL 注释）：
    #    CPython 的小对象分配器会立刻回收刚被释放的内存块，`bytes(同一个 frame)`
    #    连续调用 299/299 次拿到同一个地址，连持有多个引用都拦不住（ring 4/8 都试过）。
    #    gen() 的 `jpg is not last` 去重于是把帧全拦下 → baseline 假故障成 1.0fps。
    #    👉 不是服务端 bug：真实链路的帧来自 cv2.imencode().tobytes()，
    #       每帧内容天然不同，实测 0/199 地址复用。这里用预生成的帧池循环取用。
    while time.time() < t_end:
        b = POOL[writes % len(POOL)]
        with ms._live_lock:
            ms._live_jpeg = b
            ms._live_is_tiles = False
            ms._live_w, ms._live_h = W, H
            ms._live_bytes = len(b)
            ms._live_ts = time.monotonic()
        writes += 1
        time.sleep(1.0 / 60.0)
    dur = DUR
    time.sleep(0.8)
    stop["v"] = True
    time.sleep(0.4)
    st = _stats(out, dur)
    print("   [baseline] /stream %s | 写入 %d 次 | chunk %d 个 / %d 字节"
          % (st, writes, dbg["chunks"], dbg["bytes"]))
    return st


def real_link(ms, frames):
    """真实链路的等价复现：按解码节奏（60fps）覆盖 _live_jpeg。"""
    stop = {"v": False}
    out = []
    dbg = {"chunks": 0, "bytes": 0}
    t = threading.Thread(target=consume, args=(stop, out, "real", dbg), daemon=True)
    t.start()
    time.sleep(1.5)

    t_end = time.time() + DUR
    written = 0
    while time.time() < t_end:
        for f in frames:
            if time.time() >= t_end:
                break
            with open(f, "rb") as fh:
                jpg = fh.read()
            # 与 _update_live() 等价：覆盖整帧状态 + 唤醒 /stream
            ms._update_live(jpg, (W, H))
            written += 1
            time.sleep(1.0 / 60.0)
    dur = DUR
    time.sleep(0.8)
    stop["v"] = True
    time.sleep(0.4)
    st = _stats(out, dur)
    print("   [real] /stream %s | 喂入 %d 帧 | chunk %d 个 / %d 字节"
          % (st, written, dbg["chunks"], dbg["bytes"]))
    st = st or {}
    st["fed_frames"] = written
    return st


def main():
    os.environ["PHONEHUB_MIRROR_PORT"] = str(PORT)
    import mirror_server as ms
    ms.LIVE_AUTO_OPEN = False
    assert ms.start_server_thread(port=PORT), "服务启动失败"
    time.sleep(2.0)
    print("[%s] 服务 :%d 就绪" % (PHASE, PORT))

    frames = sorted(glob.glob(os.path.join(FRAMES_DIR, "f_*.jpg")))
    print("[%s] 预解码帧 %d 张" % (PHASE, len(frames)))

    import pickle
    with open(FRAME_POOL, "rb") as f:
        global POOL
        POOL = pickle.load(f)
    print("[%s] 帧池 %d 张（不同 bytes 对象）" % (PHASE, len(POOL)))

    print("--- 对照组1 baseline（外部 60Hz 写 _live_jpeg）---")
    b = baseline(ms)
    print("--- 对照组2 real_link（预解码帧按 60Hz 覆盖 _live_jpeg）---")
    r = real_link(ms, frames)

    ms.stop_server()
    res = {"phase": PHASE, "baseline": b, "real_link": r}
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(res, f, ensure_ascii=False, indent=2)
    print("[%s] 结果写入 %s" % (PHASE, OUT))
    print(json.dumps(res, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
