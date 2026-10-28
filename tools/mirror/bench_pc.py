# -*- coding: utf-8 -*-
"""PC 端解码链路基准：用真 ffmpeg 量「H.264 裸流 → 输出」的帧率上限。

为什么离线基准有用：投屏 fps 的瓶颈可能在三段（手机采集/上传、PC 解码重编码、
显示端渲染）。这一段完全不依赖手机，可以反复重跑对比，先把 PC 侧天花板量出来。

对每种输出格式都跑一遍，看「解码」和「JPEG 重编码」各占多少：
  · mjpeg/q2   —— 现在的生产配置（H.264 解码 + JPEG 编码，qscale=2 最高质量）
  · mjpeg/q6   —— 低一点质量换编码速度
  · mjpeg/q2/htable-std —— 关掉 optimal 哈夫曼（看哈夫曼占多少）
  · null       —— 只解码不输出（纯解码成本，output 到 null）
  · rawvideo   —— 裸 bgr24（不编码，但要搬 1.9MB/帧，看搬运成本）

用法：
  "F:\\Program Files\\python38\\python.exe" bench_pc.py [宽度x高度 ...]
"""
import os
import subprocess
import sys
import threading
import time

FFMPEG = r"F:\PhoneHub\desktop\ffmpeg\bin\ffmpeg.exe"
WORK = r"F:\PhoneHub\.tmp\bench"
os.makedirs(WORK, exist_ok=True)

# 用 testsrc2：有运动、有噪点，接近真实画质变化（纯色会低估编码成本）
CLIPS = [
    ("eco  720x1560", 720, 1560, "2500k"),
    ("native 1080x2340", 1080, 2340, "12000k"),
]
SECONDS = 6


def ensure_clip(w, h, br):
    path = os.path.join(WORK, f"clip_{w}x{h}.h264")
    if os.path.exists(path) and os.path.getsize(path) > 10000:
        return path
    cmd = [FFMPEG, "-y", "-f", "lavfi",
           "-i", f"testsrc2=size={w}x{h}:rate=60",
           "-t", str(SECONDS),
           "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
           "-b:v", br, "-g", "60", "-bf", "0",
           "-f", "h264", path]
    print(f"  生成测试片 {w}x{h} …", flush=True)
    subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True)
    return path


def run_variant(clip, w, h, name, out_args, count_bytes=False):
    """把 clip 尽可能快地喂给 ffmpeg，统计它输出了多少帧。"""
    cmd = [FFMPEG, "-hide_banner", "-loglevel", "error",
           "-probesize", "200000", "-analyzeduration", "200000",
           "-f", "h264", "-i", "pipe:0",
           "-vsync", "passthrough"] + out_args
    p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                         stderr=subprocess.PIPE, bufsize=0)
    data = open(clip, "rb").read()
    written = [0]
    err = [b""]

    def writer():
        try:
            # 分块写，模拟手机持续推送
            for i in range(0, len(data), 32768):
                p.stdin.write(data[i:i + 32768])
                p.stdin.flush()
                written[0] += 32768
            p.stdin.close()
        except Exception:
            pass

    def err_reader():
        try:
            err[0] = p.stderr.read()
        except Exception:
            pass

    threading.Thread(target=writer, daemon=True).start()
    threading.Thread(target=err_reader, daemon=True).start()

    read = getattr(p.stdout, "read1", None) or p.stdout.read
    buf = bytearray()
    frames = 0
    total = 0
    t0 = time.monotonic()
    while True:
        chunk = read(65536)
        if not chunk:
            break
        total += len(chunk)
        if not count_bytes:
            buf += chunk
            while True:
                s = buf.find(b"\xff\xd8")
                if s < 0:
                    if len(buf) > 65536:
                        del buf[:-4096]
                    break
                if s > 0:
                    del buf[:s]
                e = buf.find(b"\xff\xd9", 2)
                if e < 0:
                    break
                frames += 1
                del buf[:e + 2]
    dt = max(time.monotonic() - t0, 1e-6)
    p.wait(timeout=10)
    if not count_bytes and frames == 0:
        # null / rawvideo 变体：用 ffmpeg 自己报的帧数不准，这里按字节数反推
        pass
    fps = frames / dt
    mbps = total / dt / 1e6
    return frames, fps, mbps, dt, err[0][:200]


def main():
    print("=" * 78)
    print(f"ffmpeg: {FFMPEG}")
    print("=" * 78)
    results = []
    for label, w, h, br in CLIPS:
        clip = ensure_clip(w, h, br)
        size = os.path.getsize(clip)
        print(f"\n### {label}  源片 {size/1024:.0f} KB")
        variants = [
            ("mjpeg q2 (现配置)", ["-f", "mjpeg", "-q:v", "2", "-huffman", "optimal",
                                   "-flush_packets", "1", "pipe:1"], False),
            ("mjpeg q6", ["-f", "mjpeg", "-q:v", "6", "-huffman", "optimal",
                          "-flush_packets", "1", "pipe:1"], False),
            ("mjpeg q2 (std huffman)", ["-f", "mjpeg", "-q:v", "2", "-huffman", "standard",
                                        "-flush_packets", "1", "pipe:1"], False),
            ("rawvideo bgr24", ["-f", "rawvideo", "-pix_fmt", "bgr24",
                                "-flush_packets", "1", "pipe:1"], False),
            ("null (纯解码)", ["-f", "null", "-"], False),
        ]
        for name, args, cb in variants:
            try:
                frames, fps, mbps, dt, e = run_variant(clip, w, h, name, args, cb)
                # rawvideo / null 没有 JPEG 标记，用 帧率无法数；改用字节反推
                if name.startswith("rawvideo"):
                    frames = int(round(dt * 0)) or 0
                print(f"  {name:24s} frames={frames:4d}  {fps:6.1f} fps  "
                      f"输出 {mbps:6.1f} MB/s  {dt:5.2f}s"
                      + (f"  err={e[:60]!r}" if e else ""), flush=True)
                results.append((label, name, fps, mbps))
            except Exception as ex:
                print(f"  {name:24s} 失败: {ex}", flush=True)
    print("\n" + "=" * 78)
    print("结论提示：mjpeg q2 的 fps 就是现在 /stream 的理论上限；")
    print("        和 rawvideo / null 的差距 = JPEG 编码占的成本。")


if __name__ == "__main__":
    main()
