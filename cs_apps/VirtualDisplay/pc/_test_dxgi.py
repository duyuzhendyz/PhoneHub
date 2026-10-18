# -*- coding: utf-8 -*-
"""探测 ffmpeg ddagrab (DXGI Desktop Duplication) 在本机是否可用，及抓虚拟屏的帧率/分辨率。"""
import os, sys, time, subprocess
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import server as S  # noqa: E402

SOI, EOI = b"\xff\xd8\xff", b"\xff\xd9"
exe = S._find_ffmpeg()
print("ffmpeg:", exe)
print("=== ffmpeg 设备列表(看有无 ddagrab) ===")
r = subprocess.run([exe, "-hide_banner", "-devices"], capture_output=True, text=True, timeout=30)
for line in r.stderr.splitlines() + r.stdout.splitlines():
    if "ddagrab" in line.lower() or "gdigrab" in line.lower() or "demux" in line.lower():
        print("  ", line.strip())


def test(name, args, dur=3.0):
    proc = subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0)
    buf = bytearray(); frames = 0; total = 0; t0 = time.time(); first = None
    while time.time() - t0 < dur:
        ch = proc.stdout.read(65536)
        if not ch:
            break
        buf += ch
        while True:
            i = buf.find(SOI)
            if i < 0:
                del buf[:-3]; break
            j = buf.find(EOI, i + 3)
            if j < 0:
                if i > 0:
                    del buf[:i]
                break
            data = bytes(buf[i:j + 2]); del buf[:j + 2]
            frames += 1; total += len(data)
            if first is None:
                w, h = S._jpeg_size(data)
                first = (w, h, len(data))
    proc.kill()
    try:
        proc.wait(timeout=2)
    except Exception:
        pass
    err = proc.stderr.read().decode("utf-8", "replace")[:400]
    el = time.time() - t0
    print("%s: %.1f fps | 首帧=%s | 帧均 %.1f KB | err=%r"
          % (name, frames / el if el else 0, first, (total / frames / 1024.0) if frames else 0, err))
    return first


print("=== ddagrab 默认(整个桌面) ===")
test("ddagrab-desktop", [exe, "-hide_banner", "-loglevel", "error",
      "-f", "ddagrab", "-framerate", "60", "-i", "desktop",
      "-vf", "scale=960:-2", "-q:v", "10", "-f", "mjpeg", "-"])

print("=== ddagrab 指定抓取虚拟屏区域(1366,0,1366,768) ===")
test("ddagrab-vregion", [exe, "-hide_banner", "-loglevel", "error",
      "-f", "ddagrab", "-framerate", "60", "-offset_x", "1366", "-offset_y", "0",
      "-video_size", "1366x768", "-i", "desktop",
      "-vf", "scale=960:-2", "-q:v", "10", "-f", "mjpeg", "-"])
