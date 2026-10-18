# -*- coding: utf-8 -*-
"""严格模拟 server.py 的真实路径：ffmpeg 写 stdout 管道，本进程用与 capture_loop
相同的 read(65536) 循环读管道、解析 MJPEG、按到达时刻给每帧打时间戳。
验证 -flush_packets / -avioflags direct / -max_interleave_delta 在「管道」下是否真的逐帧 flush。
用法：python _bench_pipe.py <noflush|flush|flush2>
"""
import subprocess, sys, time, os

FF = r"D:\Program Files\ffmpeg-master-latest-win64-gpl-shared\bin\ffmpeg.exe"
mode = sys.argv[1] if len(sys.argv) > 1 else "noflush"

base = [FF, "-hide_banner", "-loglevel", "error",
        "-f", "lavfi", "-i", "color=c=red:s=960x540:r=60",
        "-vf", "scale=960:-2", "-q:v", "10"]
if mode == "flush":
    base += ["-flush_packets", "1", "-avioflags", "direct"]
elif mode == "flush2":
    base += ["-flush_packets", "1", "-avioflags", "direct", "-max_interleave_delta", "0"]
# 真实路径：输出到 stdout 管道（-f mjpeg -），而不是文件
base += ["-f", "mjpeg", "-"]

p = subprocess.Popen(base, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)

SOI = b"\xff\xd8\xff"
EOI = b"\xff\xd9"
buf = bytearray()
times = []
t0 = None
count = 0
start = time.time()

while True:
    chunk = p.stdout.read(65536)
    if not chunk:
        break
    buf += chunk
    while True:
        i = buf.find(SOI)
        if i < 0:
            del buf[:-3]
            break
        j = buf.find(EOI, i + 3)
        if j < 0:
            if i > 0:
                del buf[:i]
            break
        now = time.time()
        if t0 is not None:
            times.append(now - t0)
        t0 = now
        count += 1
        del buf[:j + 2]
    if time.time() - start > 4:
        break

try:
    p.stdout.close()
except Exception:
    pass
try:
    p.kill()
except Exception:
    pass

if not times:
    print("[%s] 没有解析到任何帧（管道无数据）" % mode)
    sys.exit(0)

times.sort()
n = len(times)
avg = sum(times) / n
med = times[n // 2]
p95 = times[int(n * 0.95)] if n > 1 else times[0]
print("[%s] 管道实时捕获帧数=%d  fps~=%.1f" % (mode, count, 1.0 / avg))
print("[%s] 逐帧到达间隔: min=%.1fms median=%.1fms avg=%.1fms p95=%.1fms max=%.1fms"
      % (mode, times[0] * 1000, med * 1000, avg * 1000, p95 * 1000, times[-1] * 1000))
if times[-1] > med * 6:
    print("[%s] >> 攒包明显：帧爆发式到达（管道未被逐帧 flush）" % mode)
else:
    print("[%s] >> 逐帧稳定到达（管道已实时 flush）" % mode)
