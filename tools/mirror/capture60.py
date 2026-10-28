# -*- coding: utf-8 -*-
"""抓 60 秒「原始投屏」的真实数据（手机真机，不需要模拟器）。

用法：
    python tools/mirror/capture60.py                 # 等到第一帧开始，然后抓 60 秒
    python tools/mirror/capture60.py --seconds 60 --wait 600

它做三件事：
  1. **等**手机端真的开始推画面（`/status` 里 decoded_frames / rx 字节开始增长），
     最多等 `--wait` 秒（默认 10 分钟）；
  2. 之后每秒采一次 `/status`，采满 `--seconds` 秒；
  3. 打印逐秒表 + 汇总（解码帧率 / `/stream` 输出帧率 / 视频码率 / 分辨率 / 积压）。

为什么用 `/status` 而不是抓 `/stream`：`/status` 里有**服务端自报**的解码帧数与 rx 字节，
是"手机真的送来了多少、PC 真的解出来多少"的权威口径；`/stream` 只是显示端再分发一次。
"""
import argparse
import statistics
import sys
import time

try:
    import requests
except ImportError:
    print("需要 requests（用工程自带的 python38 跑）")
    raise

DEFAULT_TOKEN = "541881452418845"


def snap(base, token, timeout=3):
    try:
        return requests.get(base + "/status", timeout=timeout,
                            headers={"Authorization": "Bearer " + token}).json()
    except Exception as e:
        return {"_err": repr(e)}


def pick(d, path, default=0):
    cur = d
    for k in path.split("."):
        if not isinstance(cur, dict):
            return default
        cur = cur.get(k)
        if cur is None:
            return default
    return cur


def start_stream_counter(base, token):
    """起一个 /stream 消费者，按秒统计"真正到达显示端的帧数"（= 人眼看到的帧率）。"""
    import re
    import threading
    per_sec = {}
    state = {"run": True, "total": 0, "bytes": 0, "err": None}

    def work():
        try:
            r = requests.get(base + "/stream", stream=True, timeout=(3, 15),
                             headers={"Authorization": "Bearer " + token})
            if r.status_code != 200:
                state["err"] = "HTTP %s" % r.status_code
                return
            buf = b""
            for chunk in r.iter_content(chunk_size=65536):
                if not state["run"]:
                    break
                if not chunk:
                    continue
                buf += chunk
                while True:
                    i = buf.find(b"--frame\r\n")
                    if i < 0:
                        break
                    j = buf.find(b"\r\n\r\n", i)
                    if j < 0:
                        break
                    m = re.search(rb"Content-Length:\s*(\d+)", buf[i:j])
                    if not m:
                        buf = buf[j + 4:]
                        continue
                    ln = int(m.group(1))
                    s = j + 4
                    if len(buf) < s + ln:
                        break
                    buf = buf[s + ln:]
                    state["total"] += 1
                    state["bytes"] += ln
                    sec = int(time.time())
                    per_sec[sec] = per_sec.get(sec, 0) + 1
                if len(buf) > (4 << 20):
                    buf = buf[-65536:]
        except Exception as e:
            state["err"] = repr(e)

    th = threading.Thread(target=work, daemon=True, name="cap-stream")
    th.start()
    return per_sec, state


def main(argv=None):
    ap = argparse.ArgumentParser(description="抓 60 秒原始投屏数据")
    ap.add_argument("--seconds", type=float, default=60.0, help="采样时长，默认 60")
    ap.add_argument("--wait", type=float, default=600.0, help="等第一帧最多多久，默认 600")
    ap.add_argument("--url", default="http://127.0.0.1:5423")
    ap.add_argument("--token", default=DEFAULT_TOKEN)
    ap.add_argument("--no-stream", action="store_true",
                    help="不自己消费 /stream（默认会连一个消费者，量端到端帧率）")
    args = ap.parse_args(argv)
    base = args.url.rstrip("/")

    d = snap(base, args.token)
    if "_err" in d:
        print("连不上 5423：%s" % d["_err"])
        return 2
    print("服务在跑：capture_video=%s mirror_mode=%s pipeline.source=%s"
          % (d.get("capture_video"), d.get("mirror_mode"),
             pick(d, "pipeline.source", "?")))

    # ── 等第一帧 ──
    print("等手机端开始推画面（最多 %.0f 秒）…" % args.wait)
    t_wait = time.time()
    base_dec = int(pick(d, "pipeline.decoded_frames", 0))
    base_rx = (int(pick(d, "pipeline.rx_video_bytes_per_s", 0) or 0))
    started = False
    prev_dec, prev_t = base_dec, time.time()
    while time.time() - t_wait < args.wait:
        time.sleep(1.0)
        d = snap(base, args.token)
        dec = int(pick(d, "pipeline.decoded_frames", 0))
        rx = float(pick(d, "pipeline.rx_video_bytes_per_s", 0) or 0)
        now = time.time()
        fps_now = (dec - prev_dec) / max(now - prev_t, 0.1)
        prev_dec, prev_t = dec, now
        # ⚠️ 只在**真的有画面在动**时才开抓：手机静屏时 MediaProjection 不产帧，
        #    一帧两帧也能算"开始了"，那样抓到的 60 秒几乎全是静止数据（实测 1.7fps）。
        if fps_now >= 10.0 or rx >= 1_500_000:
            started = True
            break
        # 每 10 秒提示一次，方便判断手机是不是还没点开始
        el = int(time.time() - t_wait)
        if el % 10 == 0:
            print("  …还没画面（已等 %ds）capture_video=%s source=%s"
                  % (el, d.get("capture_video"), pick(d, "pipeline.source", "?")), flush=True)
    if not started:
        print("超时：手机端一直没推画面过来")
        return 3

    per_sec, st = ({}, {})
    if not args.no_stream:
        per_sec, st = start_stream_counter(base, args.token)
        time.sleep(0.3)
    print("检测到画面，开始采样 %.0f 秒…" % args.seconds, flush=True)
    samples = []
    t0 = time.time()
    last = d
    while time.time() - t0 < args.seconds:
        time.sleep(1.0)
        d = snap(base, args.token)
        now = time.time()
        dec = int(pick(d, "pipeline.decoded_frames", 0))
        lv = d.get("live") or {}
        samples.append(dict(
            t=now - t0,
            dec=dec,
            live_fps=float(lv.get("fps") or 0.0),
            w=int(lv.get("w") or 0), h=int(lv.get("h") or 0),
            jpg=int(lv.get("bytes") or 0),
            rx_bps=float(pick(d, "pipeline.rx_video_bytes_per_s", 0) or 0),
            in_fps=float(pick(d, "pipeline.input_fps", 0) or 0),
            queued=float(pick(d, "xfer.queued", 0) or 0),
            oneway=pick(d, "xfer.one_way_ms", None),
        ))
        last = d
        s = samples[-1]
        s["disp"] = per_sec.get(int(now), 0) if per_sec else 0
        print("  t=%4.1fs 解码=%5.1f 槽位=%5.1f 到达显示端=%3d fps  画面=%dx%d  %5.1f Mbps  jpg=%dKB"
              % (s["t"], s["in_fps"], s["live_fps"], s["disp"], s["w"], s["h"],
                 s["rx_bps"] * 8 / 1e6, s["jpg"] // 1024), flush=True)

    # ── 汇总：解码帧率用"帧数差/时间差"算，比服务端的瞬时值更稳 ──
    fps = []
    for a, b in zip(samples, samples[1:]):
        dt = b["t"] - a["t"]
        if dt > 0.2:
            fps.append((b["dec"] - a["dec"]) / dt)
    live = [s["live_fps"] for s in samples if s["live_fps"] > 0]
    rx = [s["rx_bps"] for s in samples if s["rx_bps"] > 0]
    res = [(s["w"], s["h"]) for s in samples if s["w"]]
    jpg = [s["jpg"] for s in samples if s["jpg"] > 0]

    def stat(name, arr, unit=""):
        if not arr:
            print("  %-12s 无数据" % name)
            return
        print("  %-12s 平均 %.1f%s  中位 %.1f%s  最低 %.1f  最高 %.1f  样本 %d"
              % (name, statistics.mean(arr), unit, statistics.median(arr), unit,
                 min(arr), max(arr), len(arr)))

    print("")
    print("=" * 74)
    print("【60 秒原始投屏实测】")
    print("  分辨率      %s" % (("%dx%d" % res[-1]) if res else "未知"))
    stat("解码帧率", fps, " fps")
    stat("/stream 输出", live, " fps")
    stat("视频码率", [v * 8 / 1e6 for v in rx], " Mbps")
    stat("MJPEG 单帧", [v / 1024.0 for v in jpg], " KB")
    disp = [sp["disp"] for sp in samples if sp.get("disp", 0) > 0]
    if disp:
        stat("到达显示端", disp, " fps")
    if st.get("err"):
        print("  ⚠️ /stream 消费端异常：%s" % st["err"])
    tot = samples[-1]["dec"] - samples[0]["dec"] if len(samples) > 1 else 0
    print("  这 %.0f 秒共解出 %d 帧（服务端累计 decoded_frames：%d）"
          % (args.seconds, tot, last and pick(last, "pipeline.decoded_frames", 0)))
    print("  服务端解码输出尺寸 decoder_out=%s  显示端画布 live_target=%s"
          % (pick(last, "pipeline.decoder_out"), pick(last, "pipeline.live_target")))
    print("=" * 74)
    return 0


if __name__ == "__main__":
    sys.exit(main())
