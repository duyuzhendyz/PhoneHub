# -*- coding: utf-8 -*-
"""探测 ffmpeg ddagrab 的 output_idx 与虚拟显示器的对应关系。

ddagrab 是 DXGI Desktop Duplication（系统级桌面复制），按 output_idx 抓「某一块输出」。
本脚本对每个候选 output_idx 抓 1 帧 JPEG，读出尺寸，与 enumerate_monitors() 里虚拟屏的尺寸/坐标比对，
找出该用哪个 output_idx。
"""
import os
import sys
import time
import shutil
import subprocess

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import server  # noqa: E402

FF = r"D:\Program Files\ffmpeg-master-latest-win64-gpl-shared\bin\ffmpeg.exe"
if not os.path.isfile(FF):
    FF = shutil.which("ffmpeg") or server._find_ffmpeg()


def grab_one(output_idx, dur=1.5):
    out = os.path.join(HERE, "_dda_probe_%d.jpg" % output_idx)
    if os.path.exists(out):
        os.remove(out)
    # ddagrab 是 libavfilter 源（不是 demuxer），必须用 -f lavfi -i "ddagrab=..."
    args = [FF, "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i",
            "ddagrab=output_idx=%d:draw_mouse=1:framerate=60" % output_idx,
            "-t", str(dur), "-q:v", "10", "-f", "mjpeg", out]
    t0 = time.time()
    r = subprocess.run(args, capture_output=True, timeout=40)
    dt = time.time() - t0
    if not os.path.isfile(out) or os.path.getsize(out) == 0:
        err = r.stderr.decode("utf-8", "replace").strip().splitlines()
        err = err[-1] if err else "no output"
        return None, dt, err[-220:]
    with open(out, "rb") as f:
        data = f.read()
    w, h = server._jpeg_size(data)
    return (w, h), dt, "ok"


def main():
    print("ffmpeg:", FF)
    mons = server.enumerate_monitors()
    print("枚举到的显示器:")
    for m in mons:
        print("  #%d %r %dx%d @(%d,%d) virtual=%s primary=%s"
              % (m["index"], m["name"], m["width"], m["height"],
                 m["left"], m["top"], m["virtual"], m["primary"]))

    virt = [m for m in mons if m["virtual"]]
    print("\n探测 ddagrab output_idx = 0..%d:" % (len(mons) + 1))
    candidates = []
    for oi in range(0, len(mons) + 2):
        res, dt, msg = grab_one(oi)
        if res:
            w, h = res
            size_match = [(m["index"], m["name"]) for m in mons
                          if m["width"] == w and m["height"] == h]
            tag = "size匹配=%s" % size_match if size_match else "无匹配"
            print("  output_idx=%d: %dx%d  (%.2fs)  %s" % (oi, w, h, dt, tag))
            candidates.append((oi, w, h, size_match))
        else:
            print("  output_idx=%d: 失败 -> %s" % (oi, msg))

    # 给结论
    print("\n=== 结论 ===")
    for oi, w, h, sm in candidates:
        if virt and any(m["width"] == w and m["height"] == h for m in virt):
            # 尺寸能唯一落到虚拟屏
            others = [s for s in sm if not any(
                m["virtual"] and m["index"] == s[0] for m in mons)]
            if not others:
                print("  推荐 output_idx=%d （尺寸 %dx%d 唯一匹配虚拟屏）" % (oi, w, h))
            else:
                print("  候选 output_idx=%d （尺寸 %dx%d，但主屏也同尺寸，需人工确认/或用 PHONEHUB_VD_OUTPUT_IDX 锁定）"
                      % (oi, w, h))


if __name__ == "__main__":
    main()
