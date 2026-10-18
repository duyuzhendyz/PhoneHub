# -*- coding: utf-8 -*-
"""查各显示器真实刷新率，并测 FPS=30 / FPS=60 下抓虚拟屏的实际帧率。"""
import os, sys, time, subprocess, ctypes
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import server as S  # noqa: E402

SOI, EOI = b"\xff\xd8\xff", b"\xff\xd9"


def refresh_of(device):
    try:
        buf = ctypes.create_string_buffer(220)
        arr = ctypes.cast(buf, ctypes.POINTER(ctypes.c_ushort))
        arr[34] = 220  # dmSize @ offset 68
        if ctypes.windll.user32.EnumDisplaySettingsW(device, -1, buf):  # ENUM_CURRENT_SETTINGS
            return ctypes.cast(buf, ctypes.POINTER(ctypes.c_uint))[29]  # dmDisplayFrequency @ 116
    except Exception as e:
        return "err:%s" % e
    return None


print("== 各显示器实际刷新率 ==")
for m in S.list_monitors(force=True):
    print("  #%d %-24s %dx%d  refresh=%s"
          % (m["index"], m["name"] or "?", m["width"], m["height"], refresh_of(m["device"])))

# VDD 配置里的 refresh
vs = S.read_vdd_settings()
print("== VDD resolutions ==")
for r in (vs or {}).get("resolutions", []):
    print("   %dx%d @%d" % (r["width"], r["height"], r["refresh"]))


def measure(width, q, fps, dur=4.0):
    S.MAX_WIDTH, S.QSCALE, S.FPS = width, q, fps
    mon = S.current_monitor()
    exe = S._find_ffmpeg()
    args = S._ffmpeg_args(exe, mon)
    proc = subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)
    buf = bytearray(); frames = 0; total = 0; t0 = time.time()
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
    proc.kill()
    try:
        proc.wait(timeout=2)
    except Exception:
        pass
    el = time.time() - t0
    print("  FPS请求=%d -> 实测 %.1f fps | 帧均 %.1f KB | 码率 %.2f MB/s"
          % (fps, frames / el if el else 0, (total / frames / 1024.0) if frames else 0,
             (total / el / 1024 / 1024.0) if el else 0))


print("== 抓虚拟屏帧率 ==")
measure(960, 10, 30)
measure(960, 10, 60)
