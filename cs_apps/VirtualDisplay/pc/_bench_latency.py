# -*- coding: utf-8 -*-
"""真副屏 · 抓屏延迟基准：量化不同 宽度/质量/帧率 下的 fps 与单帧体积。"""
import os, sys, time, subprocess

# 先设好环境变量再 import server
WIDTH = os.environ.get("BENCH_WIDTH", "1280")
QSCALE = os.environ.get("BENCH_Q", "8")
FPS = os.environ.get("BENCH_FPS", "30")
os.environ["PHONEHUB_VD_WIDTH"] = WIDTH
os.environ["PHONEHUB_VD_QSCALE"] = QSCALE
os.environ["PHONEHUB_VD_FPS"] = FPS
os.environ["PHONEHUB_VD_ALWAYS"] = "1"
os.environ["PHONEHUB_VD_DRY_RUN"] = "1"
os.environ["PHONEHUB_VD_MONITOR"] = "0"

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import server as S  # noqa: E402

SOI, EOI = b"\xff\xd8\xff", b"\xff\xd9"


def parse_jpeg_size(data):
    i, n = 2, len(data)
    while i + 9 < n:
        if data[i] != 0xFF:
            i += 1
            continue
        m = data[i + 1]
        if m in (0xC0, 0xC1, 0xC2):
            return ((data[i + 7] << 8) | data[i + 8]), ((data[i + 5] << 8) | data[i + 6])
        if m in (0xD8, 0x01) or 0xD0 <= m <= 0xD7:
            i += 2
            continue
        i += 2 + ((data[i + 2] << 8) | data[i + 3])
    return 0, 0


def bench_one(width, q, fps, dur=4.0):
    S.MAX_WIDTH = width
    S.QSCALE = q
    S.FPS = fps
    mon = S.current_monitor()
    if not mon:
        print("  没有可用显示器，跳过"); return None
    exe = S._find_ffmpeg()
    if not exe:
        print("  没找到 ffmpeg"); return None
    args = S._ffmpeg_args(exe, mon)
    proc = subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)
    buf = bytearray()
    frames = 0
    total = 0
    t0 = time.time()
    last = t0
    while time.time() - t0 < dur:
        chunk = proc.stdout.read(65536)
        if not chunk:
            break
        buf += chunk
        while True:
            i = buf.find(SOI)
            if i < 0:
                del buf[:-3]; break
            j = buf.find(EOI, i + 3)
            if j < 0:
                if i > 0:
                    del buf[:i]
                break
            data = bytes(buf[i:j + 2])
            del buf[:j + 2]
            w, h = parse_jpeg_size(data)
            frames += 1
            total += len(data)
    proc.kill()
    try:
        proc.wait(timeout=2)
    except Exception:
        pass
    el = time.time() - t0
    fps_actual = frames / el if el > 0 else 0
    mean_kb = (total / frames / 1024.0) if frames else 0
    mbps = (total / el / 1024.0 / 1024.0) if el > 0 else 0
    print("  W=%4d Q=%-2d FPS=%-2d | 实测 %5.1f fps | 帧均 %5.1f KB | 码率 %5.2f MB/s  (%dx%d)"
          % (width, q, fps, fps_actual, mean_kb, mbps, mon["width"], mon["height"]))
    return fps_actual, mean_kb, mbps


if __name__ == "__main__":
    mon0 = S.current_monitor()
    print("[基准] 当前虚拟/目标显示器: %s %dx%d %s"
          % (mon0["name"] if mon0 else "?", mon0["width"] if mon0 else 0,
             mon0["height"] if mon0 else 0, "(虚拟)" if (mon0 and mon0["virtual"]) else ""))
    print("[基准] 扫描若干参数组合（每项约 4 秒）...")
    for w in (1280, 960, 720):
        for q in (8, 10, 12):
            bench_one(w, q, 30)
    print("[基准] 完成。")
