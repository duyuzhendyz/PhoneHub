"""真机端到端验证：手机投屏 → PC，观察增量传输是否真的生效。

做的事：
  1. 在本机起 5423 镜像服务（真实 mirror_server）
  2. 等手机端连上来（用户在手机上点「启动投屏」并同意录屏授权）
  3. 持续采样 /status，统计：
       received / measured_fps / live 帧尺寸 / 记录到的 received 增量
  4. 从 PC 侧统计收到的 HTTP 请求体字节数（monkey-patch upload_frame 入口计数）
  5. 报告：帧数、平均帧字节、估算带宽

用法：
  python desktop/_smoke_tile_device.py [持续秒数]
默认跑 45 秒。
"""
import os
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)

DURATION = int(sys.argv[1]) if len(sys.argv) > 1 else 45
PORT = int(os.environ.get("PHONEHUB_MIRROR_PORT", "5423"))
os.environ["PHONEHUB_MIRROR_PORT"] = str(PORT)

import mirror_server as ms  # noqa: E402

# ── 统计口：包一层 _compose_tiles / upload_frame 来计字节与瓦片数 ──
stats = {
    "full_frames": 0, "full_bytes": 0,
    "tile_pkts": 0, "tile_bytes": 0, "tile_count": 0,
    "errors": 0, "need_full": 0,
    "sizes": {},
}
_stats_lock = threading.Lock()

_orig_compose = ms._compose_tiles


def compose_wrapper(header, body):
    try:
        parts = header.split(";")[1:]
        with _stats_lock:
            stats["tile_pkts"] += 1
            stats["tile_bytes"] += len(body)
            stats["tile_count"] += len(parts)
        r = _orig_compose(header, body)
        if r is None:
            with _stats_lock:
                stats["need_full"] += 1
        return r
    except Exception:
        with _stats_lock:
            stats["errors"] += 1
        raise


ms._compose_tiles = compose_wrapper

_orig_setbase = ms._set_base_frame


def setbase_wrapper(bgr):
    # 上游整帧路径会调它；用来统计整帧次数与字节（字节在 _update_live 侧更准）
    if bgr is not None:
        with _stats_lock:
            stats["full_frames"] += 1
            h, w = bgr.shape[:2]
            key = "%dx%d" % (w, h)
            stats["sizes"][key] = stats["sizes"].get(key, 0) + 1
    return _orig_setbase(bgr)


ms._set_base_frame = setbase_wrapper

# 整帧字节数从 _update_live 统计：整帧路径直接存原始 JPEG；瓦片路径是二次编码，
# 那部分不该算进"整帧"，所以用是否在 _compose_tiles 里来区分。
_in_tile = threading.local()
_orig_update_live = ms._update_live


def update_live_wrapper(jpeg_bytes, size):
    if not getattr(_in_tile, "active", False):
        with _stats_lock:
            stats["full_bytes"] += len(jpeg_bytes)
    return _orig_update_live(jpeg_bytes, size)


ms._update_live = update_live_wrapper

_orig_compose2 = ms._compose_tiles


def compose_wrapper2(header, body):
    _in_tile.active = True
    try:
        return _orig_compose2(header, body)
    finally:
        _in_tile.active = False


ms._compose_tiles = compose_wrapper2


def main():
    print("启动 5423 镜像服务（端口 %d）..." % PORT)
    ms.start_server_thread()
    time.sleep(2.0)

    print("请在手机上：打开 PhoneHub → 投屏页 → 「启动投屏」，并同意录屏授权。")
    print("采集 %d 秒...\n" % DURATION)

    t0 = time.time()
    last_received = None
    samples = []
    while time.time() - t0 < DURATION:
        time.sleep(3)
        st = ms._status_snapshot() if hasattr(ms, "_status_snapshot") else None
        # 直接用内部计数器更可靠
        recv = ms._frame_count
        if last_received is None:
            last_received = recv
        delta = recv - last_received
        last_received = recv
        with _stats_lock:
            snap = dict(stats)
        samples.append((delta, snap))
        print("  t=%4.1fs  帧+%-4d 累计 %-5d | 整帧 %-4d 瓦片包 %-5d 瓦片数 %-6d | 未建底图 %d"
              % (time.time() - t0, delta, recv,
                 snap["full_frames"], snap["tile_pkts"], snap["tile_count"], snap["need_full"]))

    with _stats_lock:
        s = dict(stats)

    total_pkts = s["full_frames"] + s["tile_pkts"]
    total_bytes = s["full_bytes"] + s["tile_bytes"]
    print("\n" + "=" * 60)
    print("结果")
    print("  整帧包    : %d" % s["full_frames"])
    print("  瓦片包    : %d" % s["tile_pkts"])
    print("  瓦片总数  : %d" % s["tile_count"])
    print("  未建底图  : %d（409 次数，应只在开头出现）" % s["need_full"])
    print("  解析错误  : %d" % s["errors"])
    print("  尺寸分布  : %s" % s["sizes"])
    if s["tile_pkts"] > 0:
        avg_tiles = s["tile_count"] / float(s["tile_pkts"])
        print("  平均每包瓦片: %.1f" % avg_tiles)
    print("=" * 60)

    if s["tile_pkts"] == 0:
        print("[WARN] 没有收到任何瓦片包 —— 增量传输没有生效（或手机没开始投屏）")
        return 1
    if s["errors"] > 0:
        print("[WARN] 出现解析错误")
        return 1
    print("[OK] 增量传输已在真机上生效")
    return 0


if __name__ == "__main__":
    sys.exit(main())
