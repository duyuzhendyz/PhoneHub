# -*- coding: utf-8 -*-
"""模拟手机端投屏（最大熵画面）压测 —— "每一帧的每一小块颜色都不一样"。

它把自己当成**一台手机**：按清晰度档的分辨率/码率生成 H.264 裸流，再用**和手机完全
同一套协议**（`POST /upload` + `X-H264/X-Key/X-Frame-WH/X-Seq/X-Gen/X-Ts-Us`，多帧合并成
批次）推给电脑端，最后统计：

  · 发送侧：实际发出多少帧、多少 Mbps、有没有被本地队列丢弃；
  · 电脑侧：`/stream`（MJPEG）端到端每秒收到多少帧 —— 这就是"人眼看到的帧率"；
  · 可选：`/status` 里服务端自报的解码/显示指标。

为什么画面要"最大熵"：真实投屏里画面有大量相似区域，H.264 靠帧间预测能压得很小；
**每 8×8 像素换一个随机颜色、而且每帧都换**时，帧间预测彻底失效，编码器只能吃满码率、
解码端每帧都要重做全画面，这是链路的最坏情况（也是"高负荷投屏界面"的等价物）。

实现要点（为什么要"先编码成文件再按 60fps 回放"）：
  本机 i5-4210U 用 libx264 软件编码 1080×2336 跑不到 60fps，若边编边发，
  瓶颈会落在**模拟器自己**身上，测出来的帧率毫无意义。所以分两阶段：
    ① 准备阶段：把 `--prep-frames` 帧最大熵画面编码成 H.264 文件（慢，但只做一次）；
    ② 压测阶段：把这段码流**按 60fps 精确回放**（几乎不耗 CPU）。
  因为每帧本来就是随机噪声，循环回放在观感和负载上与"每帧都不一样"完全等价。

用法：
    # 电脑端测试台先起来（另一个窗口）
    python tools/mirror/rig_pc.py

    # 再跑模拟（默认 60 秒、省流量档 540x1168@3M）
    python tools/mirror/sim_phone.py --tier eco --seconds 60

    python tools/mirror/sim_phone.py --tier hd         # 888x1920@8M
    python tools/mirror/sim_phone.py --list-tiers
    python tools/mirror/sim_phone.py --dry --tier eco  # 不连服务端，只验生成/编码吞吐

⚠️ 服务端默认 `SCRCPY_ONLY=True` 会把画面帧丢弃（那是给 scrcpy 链路省 CPU 的）。
   本程序启动时会先 `POST /fallback?on=1` 把"自研视频回退"打开，结束时恢复。
"""
from __future__ import print_function

import argparse
import json
import os
import queue
import re
import statistics
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
DESKTOP = os.path.join(ROOT, "desktop")
sys.path.insert(0, DESKTOP)

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

import requests                                    # noqa: E402

# ── 清晰度档：宽、高、码率（bps）。宽高都按 8 对齐（scrcpy/编码器的实际输出尺寸） ──
TIERS = {
    "eco": dict(w=540,  h=1168, bps=3_000_000,
                label="自研链路·省流量 540x1168 @3M"),
    "sd": dict(w=496,  h=1080, bps=4_000_000,
               label="scrcpy·标清 496x1080 @4M"),
    "hd": dict(w=888,  h=1920, bps=8_000_000,
               label="scrcpy·高清 888x1920 @8M"),
    "native": dict(w=1080, h=2336, bps=8_000_000,
                   label="scrcpy·原生 1080x2336 @8M"),
}

DEFAULT_TOKEN = "541881452418845"


def _ffmpeg():
    try:
        import toolpaths
        p = toolpaths.FFMPEG
        if p:
            return p
    except Exception:
        pass
    return "ffmpeg"


def _raise_timer_resolution():
    """Windows 粗定时器 15.6ms 会让 60fps 的节拍抖成 31ms（见 AGENTS 的 live_window 段）。"""
    if os.name != "nt":
        return
    try:
        import ctypes
        ctypes.windll.winmm.timeBeginPeriod(1)
    except Exception:
        pass


# ══════════════════════ 1. 最大熵画面生成 + 编码 ══════════════════════

def make_frame(w, h, tile, rng, pattern="noise", frame_idx=0):
    """生成一帧。

    · pattern="noise"（默认，用户要求的最坏情况）：每 tile×tile 个像素一个**随机**颜色，
      且每帧重新随机 —— 帧间预测彻底失效；
    · pattern="blocks"：同尺寸色块，但颜色按"平滑渐变 + 每帧整体平移"变化，
      更接近真实界面/视频（有空间相关性）——用来对照"内容熵"对链路的影响。
    """
    import numpy as np
    # 用 ceil 取块数：w/h 不是 tile 的整数倍时，先多铺一点再裁掉右边/下边
    tw = max(1, (w + tile - 1) // tile)
    th = max(1, (h + tile - 1) // tile)
    if pattern == "blocks":
        yy, xx = np.meshgrid(np.arange(th), np.arange(tw), indexing="ij")
        ph = frame_idx * 0.05
        r = ((xx * 7 + frame_idx * 3) % 256)
        g = ((yy * 11 + frame_idx * 5) % 256)
        b = ((xx + yy) * 5 + int(ph * 100)) % 256
        small = np.stack([r, g, b], axis=2).astype(np.uint8)
    else:
        small = rng.integers(0, 256, size=(th, tw, 3), dtype=np.uint8)
    big = np.repeat(np.repeat(small, tile, axis=0), tile, axis=1)
    return np.ascontiguousarray(big[:h, :w])


def build_stream(w, h, tile, fps, bps, frames, gop, out_path, log=print, pattern="noise"):
    """编码 `frames` 帧最大熵画面到 H.264 裸流文件（Annex-B）。返回耗时（秒）。"""
    import numpy as np
    ff = _ffmpeg()
    cmd = [ff, "-hide_banner", "-loglevel", "error", "-y",
           "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", "%dx%d" % (w, h),
           "-r", str(fps), "-i", "-",
           "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
           "-b:v", str(bps), "-maxrate", str(int(bps * 1.4)),
           "-bufsize", str(int(bps * 2)), "-g", str(gop),
           "-keyint_min", str(gop), "-sc_threshold", "0",
           # aud=1：每帧前插一个 Access Unit Delimiter，客户端据此切帧（与手机端一样按帧发）
           "-x264-params", "aud=1",
           "-f", "h264", out_path]
    rng = np.random.default_rng(20261028)
    t0 = time.time()
    p = subprocess.Popen(cmd, stdin=subprocess.PIPE,
                         stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    try:
        for i in range(frames):
            p.stdin.write(make_frame(w, h, tile, rng, pattern, i).tobytes())
        p.stdin.close()
    except Exception as e:
        log("[准备] 写编码器失败: %r" % (e,))
    rc = p.wait()
    dt = time.time() - t0
    if rc != 0:
        err = (p.stderr.read() or b"").decode("utf-8", "replace")[-800:]
        raise RuntimeError("ffmpeg 编码失败 rc=%s\n%s" % (rc, err))
    return dt


# ══════════════════════ 2. 裸流切帧（按 AUD 切成一个个访问单元） ══════════════════════

def split_access_units(data):
    """把 Annex-B 裸流切成访问单元列表 [(start, end, is_keyframe), ...]。"""
    starts = []
    i = 0
    n = len(data)
    while i < n - 3:
        if data[i] == 0 and data[i + 1] == 0 and data[i + 2] == 1:
            starts.append(i)
            i += 3
        elif (i < n - 4 and data[i] == 0 and data[i + 1] == 0
              and data[i + 2] == 0 and data[i + 3] == 1):
            starts.append(i)
            i += 4
        else:
            i += 1
    aus = []
    cur = None
    for idx, s in enumerate(starts):
        e = starts[idx + 1] if idx + 1 < len(starts) else n
        sc = 4 if data[s + 2] == 0 else 3
        nal_type = data[s + sc] & 0x1F
        if nal_type == 9:                      # AUD = 新的一帧开始
            if cur is not None:
                aus.append([cur, s, False])
            cur = s
    if cur is not None:
        aus.append([cur, n, False])
    # 正确标注关键帧：从 cur 到下一个 AUD 之间是否出现 type==5
    out = []
    for k, (s, e, _kf) in enumerate(aus):
        chunk = data[s:e]
        kf = False
        j = 0
        while j < len(chunk) - 3:
            if chunk[j] == 0 and chunk[j + 1] == 0 and chunk[j + 2] == 1:
                t = chunk[j + 3] & 0x1F
                if t == 5:
                    kf = True
                    break
                j += 3
            else:
                j += 1
        out.append((s, e, kf))
    return out


def prepare(cfg, args, log):
    """准备阶段：生成/复用最大熵码流，返回 (字节数据, 帧表)。"""
    cache_dir = os.path.join(ROOT, ".tmp", "sim")
    try:
        os.makedirs(cache_dir, exist_ok=True)
    except Exception:
        cache_dir = None
    tag = "%s_%s_%dx%d_%dms_%dk_t%d_g%d" % (
        args.tier, args.pattern, cfg["w"], cfg["h"], cfg["bps"] // 1000,
        args.prep_frames, args.tile, args.gop)
    path = os.path.join(cache_dir or ".", tag + ".h264")
    if os.path.exists(path) and os.path.getsize(path) > 1024 and not args.rebuild:
        log("[准备] 复用已编码码流：%s（%.2f MB）"
            % (os.path.basename(path), os.path.getsize(path) / 1048576.0))
    else:
        log("[准备] 正在编码 %d 帧最大熵画面（%dx%d，块 %dpx，%d kbps）…"
            % (args.prep_frames, cfg["w"], cfg["h"], args.tile, cfg["bps"] // 1000))
        dt = build_stream(cfg["w"], cfg["h"], args.tile, args.fps, cfg["bps"],
                          args.prep_frames, args.gop, path, log=log,
                          pattern=args.pattern)
        log("[准备] 编码完成：%d 帧用了 %.1fs（软件编码 %.1f fps，仅准备阶段）"
            % (args.prep_frames, dt, args.prep_frames / max(dt, 1e-6)))
    data = open(path, "rb").read()
    aus = split_access_units(data)
    if not aus:
        raise RuntimeError("切帧失败：码流里没有 AUD，检查 ffmpeg 的 -x264-params aud=1")
    keys = sum(1 for a in aus if a[2])
    log("[准备] 切出 %d 帧（关键帧 %d 个，GOP=%d），码流 %.2f MB → 单帧平均 %.1f KB"
        % (len(aus), keys, args.gop, len(data) / 1048576.0,
           len(data) / 1024.0 / max(len(aus), 1)))
    return data, aus


# ══════════════════════ 3. 按协议推给电脑端 ══════════════════════

class Uploader(threading.Thread):
    """模拟手机端的发送线程：取到帧就合并成批次 POST /upload（同手机 3 帧/48KB/8ms 口径）。"""

    BATCH_BYTES = 48 * 1024
    BATCH_COUNT = 3
    BATCH_WAIT = 0.008

    def __init__(self, base, token, q, aus, data, w, h, log):
        threading.Thread.__init__(self, name="sim-upload", daemon=True)
        self.base = base
        self.token = token
        self.q = q
        self.aus = aus
        self.data = data
        self.w = w
        self.h = h
        self.log = log
        self.sent = 0
        self.sent_bytes = 0
        self.fail = 0
        self.stop_evt = threading.Event()
        self.seq = 0
        self.session = requests.Session()
        self.t0 = None
        self.sent_ts = []

    def run(self):
        sess = self.session
        hdr = {"Authorization": "Bearer " + self.token,
               "Content-Type": "application/x-ph-h264"}
        while not self.stop_evt.is_set():
            try:
                first = self.q.get(timeout=0.2)
            except queue.Empty:
                continue
            if first is None:
                break
            idxs = [first]
            nbytes = self.aus[first][1] - self.aus[first][0]
            deadline = time.monotonic() + self.BATCH_WAIT
            while len(idxs) < self.BATCH_COUNT and nbytes < self.BATCH_BYTES:
                timeout = deadline - time.monotonic()
                if timeout <= 0:
                    break
                try:
                    nxt = self.q.get(timeout=timeout)
                except queue.Empty:
                    break
                if nxt is None:
                    self.q.put(None)
                    break
                idxs.append(nxt)
                nbytes += self.aus[nxt][1] - self.aus[nxt][0]
            body = b"".join(self.data[self.aus[i][0]:self.aus[i][1]] for i in idxs)
            key = any(self.aus[i][2] for i in idxs)
            self.seq += len(idxs)
            now_us = int(time.monotonic_ns() // 1000)
            h = dict(hdr)
            h["X-H264"] = "1"
            h["X-Key"] = "1" if key else "0"
            h["X-Frame-W"] = str(self.w)
            h["X-Frame-H"] = str(self.h)
            h["X-Seq"] = str(self.seq)
            h["X-Gen"] = "1"
            h["X-Ts-Us"] = str(now_us)
            h["X-Capture-Ts"] = str(int(time.time() * 1000))
            h["X-Ctrl"] = "0"
            try:
                r = sess.post(self.base + "/upload", data=body, headers=h, timeout=4)
                ok = r.status_code in (200, 204)
            except Exception:
                ok = False
            if ok:
                self.sent += len(idxs)
                self.sent_bytes += len(body)
                if self.t0 is None:
                    self.t0 = time.monotonic()
                self.sent_ts.append(time.monotonic())
            else:
                self.fail += 1
        try:
            self.session.close()
        except Exception:
            pass


class StreamWatcher(threading.Thread):
    """消费 /stream（MJPEG）：数每秒真正到达的帧 —— 这就是"看到的帧率"。"""

    def __init__(self, base, token, log):
        threading.Thread.__init__(self, name="sim-stream", daemon=True)
        self.base = base
        self.token = token
        self.log = log
        self.count = 0
        self.bytes = 0
        self.sizes = []
        self.per_sec = {}
        self.stop_evt = threading.Event()
        self.error = None

    def run(self):
        try:
            r = requests.get(self.base + "/stream", stream=True, timeout=(3, 10),
                             headers={"Authorization": "Bearer " + self.token})
            if r.status_code != 200:
                self.error = "HTTP %s" % r.status_code
                return
            buf = b""
            t_cur = int(time.time())
            n_cur = 0
            for chunk in r.iter_content(chunk_size=65536):
                if self.stop_evt.is_set():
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
                    self.count += 1
                    self.bytes += ln
                    self.sizes.append(ln)
                    n_cur += 1
                    now = int(time.time())
                    if now != t_cur:
                        self.per_sec[t_cur] = n_cur
                        t_cur, n_cur = now, 0
                if len(buf) > 4 << 20:      # 防御：解析失败时别无限吃内存
                    buf = buf[-65536:]
            if n_cur:
                self.per_sec[t_cur] = n_cur
        except Exception as e:
            self.error = repr(e)


class StatusWatcher(threading.Thread):
    """每秒读一次 /status，记录**服务端自报**的解码帧率与显示帧率（用于定位瓶颈在谁身上）。"""

    def __init__(self, base, token, log):
        threading.Thread.__init__(self, name="sim-status", daemon=True)
        self.base = base
        self.token = token
        self.log = log
        self.stop_evt = threading.Event()
        self.decoded = []        # (t, decoded_frames 累计)
        self.live_fps = []
        self.live_kb = []
        self.error = None

    def run(self):
        hdr = {"Authorization": "Bearer " + self.token}
        while not self.stop_evt.is_set():
            try:
                d = requests.get(self.base + "/status", headers=hdr, timeout=3).json()
                pl = d.get("pipeline") or {}
                lv = d.get("live") or {}
                self.decoded.append((time.monotonic(), int(pl.get("decoded_frames") or 0)))
                self.live_fps.append(float(lv.get("fps") or 0.0))
                self.live_kb.append(float(lv.get("bytes") or 0) / 1024.0)
            except Exception as e:
                self.error = repr(e)
            self.stop_evt.wait(1.0)

    def decoded_fps(self):
        """用相邻采样差值算服务端解码帧率（去掉首尾各一个采样）。"""
        pts = self.decoded[1:-1] if len(self.decoded) > 2 else self.decoded
        out = []
        for (t0, c0), (t1, c1) in zip(pts, pts[1:]):
            dt = t1 - t0
            if dt > 0.2:
                out.append((c1 - c0) / dt)
        return out


# ══════════════════════ 4. 主流程 ══════════════════════

def toggle_fallback(base, token, on, log):
    try:
        r = requests.post(base + "/fallback", params={"on": 1 if on else 0},
                          headers={"Authorization": "Bearer " + token}, timeout=4)
        log("[服务端] 自研视频回退 = %s（HTTP %s）" % ("开" if on else "关", r.status_code))
        return True
    except Exception as e:
        log("[服务端] 切换自研视频回退失败: %r" % (e,))
        return False


def main(argv=None):
    ap = argparse.ArgumentParser(description="模拟手机端投屏（最大熵画面）压测")
    ap.add_argument("--tier", default="eco", help="清晰度档：%s" % "/".join(TIERS))
    ap.add_argument("--list-tiers", action="store_true", help="列出档位后退出")
    ap.add_argument("--seconds", type=float, default=60.0, help="压测时长（秒），默认 60")
    ap.add_argument("--fps", type=int, default=60, help="目标帧率，默认 60")
    ap.add_argument("--tile", type=int, default=8, help="色块边长（像素），默认 8")
    ap.add_argument("--gop", type=int, default=30, help="关键帧间隔，默认 30")
    ap.add_argument("--prep-frames", type=int, default=90, help="准备阶段编码多少帧，默认 90")
    ap.add_argument("--rebuild", action="store_true", help="忽略缓存，重新编码")
    ap.add_argument("--url", default="http://127.0.0.1:5423", help="投屏服务地址")
    ap.add_argument("--token", default=DEFAULT_TOKEN, help="Bearer token")
    ap.add_argument("--queue", type=int, default=60, help="本地发送队列上限（同手机 SEND_QUEUE_CAP）")
    ap.add_argument("--no-stream", action="store_true", help="不消费 /stream（只测发送侧）")
    ap.add_argument("--pattern", default="noise", choices=["noise", "blocks"],
                    help="画面形态：noise=整屏随机色块（最坏情况，默认）/ blocks=平滑色块（接近真实内容）")
    ap.add_argument("--live-target", default="",
                    help="模拟显示端画布尺寸，如 420x500（服务端会先把画面缩到这个尺寸"
                         "再编 MJPEG）；不传=全分辨率")
    ap.add_argument("--dry", action="store_true", help="不连服务端，只验生成/编码/回放吞吐")
    args = ap.parse_args(argv)

    if args.list_tiers:
        for k, v in TIERS.items():
            print("  %-7s %s" % (k, v["label"]))
        return 0
    if args.tier not in TIERS:
        print("未知档位：%s（可选 %s）" % (args.tier, "/".join(TIERS)))
        return 2

    _raise_timer_resolution()
    cfg = TIERS[args.tier]
    log = lambda s: print(s, flush=True)

    log("=" * 78)
    log("模拟手机投屏压测：%s" % cfg["label"])
    log("  画面：每 %d×%d 像素一个随机色块，且**每帧重新随机**（帧间预测完全失效）"
        % (args.tile, args.tile))
    log("  时长：%.0f 秒 @ %d fps（目标 %d 帧）"
        % (args.seconds, args.fps, int(args.seconds * args.fps)))
    log("=" * 78)

    data, aus = prepare(cfg, args, log)

    if args.dry:
        # 只回放 3 秒，量"按节拍发得出去吗"
        n = int(3 * args.fps)
        t0 = time.perf_counter()
        for i in range(n):
            due = t0 + i / float(args.fps)
            d = due - time.perf_counter()
            if d > 0:
                time.sleep(d)
        dt = time.perf_counter() - t0
        log("[dry] 按 %d fps 回放 %d 帧用了 %.2fs → 实际 %.1f fps"
            % (args.fps, n, dt, n / dt))
        log("[dry] 码流平均 %.1f kbps（目标 %d kbps）"
            % (len(data) / 1024.0 * 8 / (len(aus) / float(args.fps)),
               cfg["bps"] // 1000))
        return 0

    base = args.url.rstrip("/")
    toggle_fallback(base, args.token, True, log)
    # 模拟「手机屏幕」窗口把自己的画布尺寸报给服务端（解码端会先缩到这个尺寸再编 MJPEG）
    if args.live_target:
        try:
            _w, _h = [int(x) for x in args.live_target.lower().split("x")]
            r = requests.post(base + "/live_target", params={"w": _w, "h": _h},
                              headers={"Authorization": "Bearer " + args.token},
                              timeout=4)
            d = r.json() if r.status_code == 200 else {}
            log("[服务端] 显示端画布 = %dx%d → 解码输出 %s（HTTP %s）"
                % (_w, _h, d.get("out"), r.status_code))
        except Exception as e:
            log("[服务端] 上报显示端画布失败: %r" % (e,))

    q = queue.Queue(maxsize=max(4, args.queue))
    up = Uploader(base, args.token, q, aus, data, cfg["w"], cfg["h"], log)
    watcher = None
    if not args.no_stream:
        watcher = StreamWatcher(base, args.token, log)
        watcher.start()
    stat = StatusWatcher(base, args.token, log)
    if not args.no_stream:
        time.sleep(0.5)
    stat.start()

    up.start()
    dropped = 0
    total = int(args.seconds * args.fps)
    t0 = time.perf_counter()
    log("[压测] 开始：%.0f 秒，按 %d fps 节拍发送…" % (args.seconds, args.fps))
    try:
        for i in range(total):
            due = t0 + i / float(args.fps)
            d = due - time.perf_counter()
            while d > 0:
                if d > 0.002:
                    time.sleep(min(d - 0.001, 0.02))
                else:
                    time.sleep(0)          # 让出时间片，避免最后 1~2ms 睡过头
                d = due - time.perf_counter()
            idx = i % len(aus)
            try:
                q.put_nowait(idx)
            except queue.Full:
                # 服务端跟不上 → 丢最旧的（和手机 SEND_QUEUE_CAP 行为一致）
                try:
                    q.get_nowait()
                    dropped += 1
                except queue.Empty:
                    pass
                try:
                    q.put_nowait(idx)
                except queue.Full:
                    dropped += 1
    except KeyboardInterrupt:
        log("[压测] 中断")
    time.sleep(0.6)                      # 让队尾和在途请求落地
    up.stop_evt.set()
    elapsed = time.perf_counter() - t0
    time.sleep(0.4)
    if watcher is not None:
        watcher.stop_evt.set()
    stat.stop_evt.set()

    # ── 汇总 ──
    sent = up.sent
    sent_bytes = up.sent_bytes
    wall = elapsed
    log("")
    log("=" * 78)
    log("【发送侧】目标 %d 帧 / %.0f 秒" % (total, args.seconds))
    log("  实际发出 %d 帧（%.1f fps），%.2f Mbps，本地队列丢弃 %d 帧，HTTP 失败 %d 次"
        % (sent, sent / wall, sent_bytes * 8 / wall / 1e6, dropped, up.fail))
    if watcher is not None:
        per = [v for k, v in sorted(watcher.per_sec.items())]
        per = per[1:] if len(per) > 2 else per      # 丢掉第一秒和最后一秒的边界效应
        if per:
            log("【电脑侧 /stream 端到端】%d 帧总计，平均 %.1f fps，中位 %.1f，最低 %d，最高 %d"
                % (watcher.count, statistics.mean(per), statistics.median(per),
                   min(per), max(per)))
        else:
            log("【电脑侧 /stream 端到端】%d 帧总计（分秒统计为空）" % watcher.count)
        if watcher.sizes:
            log("  MJPEG 单帧平均 %.0f KB，传输 %.2f MB/s"
                % (statistics.mean(watcher.sizes) / 1024.0,
                   watcher.bytes / max(wall, 1e-6) / 1e6))
        if watcher.error:
            log("  ⚠️ /stream 异常：%s" % watcher.error)
    dec = stat.decoded_fps()
    if dec:
        log("【服务端自报】H.264 解码 %.0f fps（中位 %.0f）"
            % (statistics.mean(dec), statistics.median(dec)))
    lf = [v for v in stat.live_fps if v > 0]
    if lf:
        log("  服务端 live.fps 中位 %.0f（这是它自己算的「写进 /stream 槽位」的帧率）"
            % statistics.median(lf))
    if stat.error:
        log("  ⚠️ /status 异常：%s" % stat.error)
    # 结论
    if watcher is not None and watcher.sizes:
        per = [v for k, v in sorted(watcher.per_sec.items())]
        per = per[1:] if len(per) > 2 else per
        med = statistics.median(per) if per else 0
        log("")
        log("【结论】最大熵画面下，端到端显示 %.1f fps（目标 %d fps）%s"
            % (med, args.fps, "✅ 达标" if med >= args.fps * 0.8
               else "❌ 不足（差 %.0f%%）" % (100 * (1 - med / float(args.fps)))))
    log("=" * 78)

    toggle_fallback(base, args.token, False, log)
    return 0


if __name__ == "__main__":
    sys.exit(main())
