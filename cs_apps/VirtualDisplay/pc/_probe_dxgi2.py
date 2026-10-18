# -*- coding: utf-8 -*-
"""探测：系统里是否有带 ddagrab 的 ffmpeg；以及 dxcam 能否在本题创建并抓取。"""
import os, subprocess, glob

# 1) 找所有 ffmpeg.exe，看哪个带 ddagrab
cands = []
for base in (r"D:\Program Files\ffmpeg-master-latest-win64-gpl-shared\bin",
             r"C:\ffmpeg\bin", r"F:\ffmpeg\bin",
             r"F:\PhoneHub\desktop\ffmpeg\bin", r"F:\PhoneHub\cs_apps\VirtualDisplay\driver\ffmpeg\bin"):
    p = os.path.join(base, "ffmpeg.exe")
    if os.path.isfile(p):
        cands.append(p)
# 也搜 PATH
import shutil
pp = shutil.which("ffmpeg")
if pp and pp not in cands:
    cands.append(pp)

print("=== 各 ffmpeg 是否带 ddagrab ===")
for p in cands:
    try:
        r = subprocess.run([p, "-hide_banner", "-devices"], capture_output=True, text=True, timeout=30)
        txt = r.stderr + r.stdout
        has = "ddagrab" in txt.lower()
        print("  %s -> ddagrab=%s" % (p, has))
    except Exception as e:
        print("  %s -> ERR %s" % (p, e))

# 2) dxcam
print("=== dxcam ===")
try:
    import dxcam
    print("  dxcam 已安装, version=", getattr(dxcam, "__version__", "?"))
except ImportError as e:
    print("  dxcam 未安装:", e)
    print("  (尝试 pip install dxcam ...)")
    try:
        subprocess.run(["F:/Program Files/python38/python.exe", "-m", "pip", "install", "dxcam",
                        "--no-input"], capture_output=True, text=True, timeout=180)
        import dxcam
        print("  dxcam 安装后导入成功")
    except Exception as e2:
        print("  dxcam 安装/导入失败:", e2)
        dxcam = None

if dxcam:
    import numpy as np
    tried = []
    for ai in (0, 1):
        for oi in (0, 1):
            try:
                cam = dxcam.create(adapter_idx=ai, output_idx=oi)
                if cam is None:
                    print("  adapter=%d output=%d -> create 返回 None" % (ai, oi))
                    continue
                cam.start(target_fps=60)
                time_s = __import__("time").time()
                frames = 0
                while __import__("time").time() - time_s < 2.0:
                    img = cam.get_latest_frame()
                    if img is not None:
                        frames += 1
                cam.stop()
                print("  adapter=%d output=%d -> 抓到 %d 帧/2s, shape=%s" % (ai, oi, frames, img.shape if img is not None else None))
                tried.append((ai, oi, frames))
            except Exception as e:
                print("  adapter=%d output=%d -> 异常 %s" % (ai, oi, str(e)[:120]))
    print("  dxcam 试探完成, 成功:", tried)
