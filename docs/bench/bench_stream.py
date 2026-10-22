# -*- coding: utf-8 -*-
"""/stream 帧率实测（前后对照）。

用法：
    python bench_stream.py <phase>        # phase = before | after

机器：A 机 i5-4210U 2C4T 8GB（所有性能结论只对该机成立）
端口：15489（绝不使用 5423）
流程：
  1. 进程内 import mirror_server 起服务
  2. baseline：外部 60Hz 往 ms._live_jpeg 写**新 bytes 对象**，期望 ~55fps
  3. 真实链路：ffmpeg 造 H.264 流灌 /upload + 解码线程驱动
  4. /stream 收 part，记录到达时刻 → fps / median_iv / p95
  5. stop_server()
"""
import json
import os
import pickle
import statistics
import subprocess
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
DUR = 6.0          # 每轮采样时长
OUT = "F:\\PhoneHub\\.tmp\\bench_%s.json" % PHASE
FRAME_POOL = "F:\\PhoneHub\\.tmp\\frame_pool.pkl"
POOL = []


def _stats(ts, dur):
    """fps + 帧间隔统计（去掉首帧，含连接建立）。"""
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
                print("   [%s] ⚠️ buf 高压 %d 字节（part 没收完就断开/解析卡住）"
                      % (label, len(buf)))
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


def make_jpeg(seed_color=(30, 60, 90)):
    """造一个全新 bytes 对象（每帧必须不同 id，否则覆盖模型的去重会拦下）。"""
    import cv2
    import numpy as np
    img = np.full((H, W, 3), seed_color, dtype=np.uint8)
    ok, enc = cv2.imencode(".jpg", img, [int(cv2.IMWRITE_JPEG_QUALITY), 70])
    return enc.tobytes()


def baseline(ms):
    """对照组1：外部 60Hz 写新 bytes 到 _live_jpeg（与服务端解码无关，只测 /stream 出口）。"""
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
            # ⚠️ 必须把整帧路径的**全部**状态一起写全，否则 gen() 会走瓦片分支
            #    （_live_is_tiles 为 True）→ 拿不到整帧 → baseline 结果为 null。
            # 这与服务端 _update_live() 写的是同一组变量。
            # ⚠️ 2026-10-19 修正：必须同步递增 _live_seq——v3 gen() 的判据是
            #    "_live_seq 变了才早醒"，不递增 seq 的话 gen() 永远走 deadline 兜底
            #    路径（+16.67ms，被 Windows 定时器量化成 31.2ms）→ 30fps 天花板。
            #    这与 _update_live() 的写法一致（:517 附近）。
            ms._live_jpeg = b
            ms._live_is_tiles = False
            ms._live_w, ms._live_h = W, H
            ms._live_bytes = len(b)
            ms._live_ts = time.monotonic()
            ms._live_seq += 1
        writes += 1
        time.sleep(1.0 / 60.0)
    dur = DUR
    time.sleep(0.8)
    stop["v"] = True
    time.sleep(0.4)
    st = _stats(out, dur)
    print("   [baseline] /stream %s | 写入 %d 次 | TCP chunk %d 个 / %d 字节"
          % (st, writes, dbg["chunks"], dbg["bytes"]))
    return st


def make_stream():
    tmp = os.path.join("F:\\PhoneHub\\.tmp", ".bench_%s.h264" % PHASE)
    subprocess.run([__import__("mirror_server").FFMPEG, "-y", "-hide_banner",
                    "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc=size=%dx%d:rate=60" % (W, H),
                    "-t", "9", "-c:v", "libx264", "-preset", "ultrafast",
                    "-b:v", "2100k", "-g", "60", "-f", "h264", tmp],
                   timeout=300, check=True)
    data = open(tmp, "rb").read()
    os.remove(tmp)
    return data


def real_link(ms, raw):
    """对照组2：真实链路 —— ffmpeg 造的 H.264 灌 /upload + 解码线程驱动。"""
    stop = {"v": False}
    out = []
    dbg = {"chunks": 0, "bytes": 0}
    t = threading.Thread(target=consume, args=(stop, out, "real", dbg), daemon=True)
    t.start()
    time.sleep(1.5)

    hdr = dict(HDRS)
    hdr.update({"Content-Type": "application/x-ph-h264", "X-H264": "1",
                "X-Key": "1", "X-Frame-W": str(W), "X-Frame-H": str(H)})

    t_end = time.time() + DUR
    sent = 0
    while time.time() < t_end:
        for i in range(0, len(raw), 60000):
            try:
                requests.post(BASE + "/upload", data=raw[i:i + 60000],
                              headers=hdr, timeout=5)
                sent += 1
            except Exception as e:
                print("   upload 失败:", e)
            time.sleep(1.0 / 60.0)
    time.sleep(0.8)
    stop["v"] = True
    time.sleep(0.4)
    st = _stats(out, DUR)
    with ms._h264_lock:
        dec = ms._h264_frames_decoded
    print("   [real] /stream %s | 灌入 %d 批 | 服务端解码 %d 帧 | TCP chunk %d 个 / %d 字节"
          % (st, sent, dec, dbg["chunks"], dbg["bytes"]))
    st = st or {}
    st["decoded"] = dec
    st["uploaded_batches"] = sent
    return st


def main():
    os.environ["PHONEHUB_MIRROR_PORT"] = str(PORT)
    import mirror_server as ms
    # 不起 tkinter/Qt 窗口：投屏会话也不该弹
    ms.LIVE_AUTO_OPEN = False
    assert ms.start_server_thread(port=PORT), "服务启动失败"
    time.sleep(2.0)
    print("[%s] 服务 :%d 就绪" % (PHASE, PORT))

    raw = make_stream()
    print("[%s] 测试流 %.1f KB" % (PHASE, len(raw) / 1024.0))

    global POOL
    with open(FRAME_POOL, "rb") as f:
        POOL = pickle.load(f)
    print("[%s] 帧池 %d 张（不同 bytes 对象）" % (PHASE, len(POOL)))

    print("--- 对照组1 baseline（外部 60Hz 写 _live_jpeg）---")
    b = baseline(ms)
    print("--- 对照组2 真实链路（ffmpeg 流 → /upload → 解码线程）---")
    r = real_link(ms, raw)

    ms.stop_server()
    res = {"phase": PHASE, "baseline": b, "real_link": r}
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(res, f, ensure_ascii=False, indent=2)
    print("[%s] 结果写入 %s" % (PHASE, OUT))
    print(json.dumps(res, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
