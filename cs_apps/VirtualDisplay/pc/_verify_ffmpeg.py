# -*- coding: utf-8 -*-
"""验证改后的 ffmpeg 参数可用，并打印 stderr（捕获 -vsync 0 等报错）。"""
import os, sys, time, subprocess
os.environ["PHONEHUB_VD_WIDTH"] = "960"
os.environ["PHONEHUB_VD_QSCALE"] = "10"
os.environ["PHONEHUB_VD_FPS"] = "30"
os.environ["PHONEHUB_VD_ALWAYS"] = "1"
os.environ["PHONEHUB_VD_DRY_RUN"] = "1"
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import server as S

mon = S.current_monitor()
print("target:", mon["name"], mon["width"], "x", mon["height"], "(virtual)" if mon["virtual"] else "")
exe = S._find_ffmpeg()
print("ffmpeg:", exe)
args = S._ffmpeg_args(exe, mon)
print("args:", " ".join(args))

proc = subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0)
buf = bytearray()
frames = 0
total = 0
t0 = time.time()
SOI, EOI = b"\xff\xd8\xff", b"\xff\xd9"
while time.time() - t0 < 4.0:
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
        frames += 1
        total += len(data)
proc.kill()
err = proc.stderr.read().decode("utf-8", "replace")
try:
    proc.wait(timeout=2)
except Exception:
    pass
el = time.time() - t0
print("frames=%d  elapsed=%.2fs  fps=%.1f  mean=%.1f KB  stderr=%r"
      % (frames, el, frames/el if el else 0, (total/frames/1024.0) if frames else 0, err[:200]))
