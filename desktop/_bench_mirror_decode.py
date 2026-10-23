# -*- coding: utf-8 -*-
"""阶段一基准：投屏画面在 PC 端的「解码 + 缩放」每帧耗时。

对比三种做法：
  A 现状   : Image.open() + resize(LANCZOS)          —— 全尺寸解码 + 最贵滤镜
  B draft  : Image.open() + draft() + resize(BILINEAR)
  C draft  : draft 命中原尺寸时完全不 resize

用法（必须用项目解释器）：
    "F:/Program Files/python38/python.exe" demo_build/_bench_mirror_decode.py
"""
import io
import os
import sys
import time

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

from PIL import Image, ImageDraw

# 手机端投屏实际会发的尺寸（QUALITY_LEVELS 对应的 RESOLUTION_WIDTHS = 400/720/1080/2340）
# 真机是 1080x2340，按比例缩放；默认画质 = 400 宽
REAL_W, REAL_H = 1080, 2340
CASES = [(400, 25), (720, 40), (1080, 60)]

# 窗口画面区大约这么大（实测 ~424px 宽）
TARGET_W = 424


def make_jpeg(w, quality):
    """造一张有内容梯度的 JPEG（纯色解码太快，不真实）"""
    h = int(REAL_H * w / REAL_W)
    img = Image.new("RGB", (w, h))
    d = ImageDraw.Draw(img)
    for i in range(0, h, 24):
        d.rectangle([0, i, w, i + 12], fill=((i * 7) % 256, (i * 13) % 256, (i * 29) % 256))
    for i in range(0, w, 40):
        d.line([(i, 0), (i, h)], fill=(255, 255, 255), width=2)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=quality)
    return buf.getvalue(), w, h


def bench(fn, jpeg, n=60):
    fn(jpeg)                                     # 预热
    t0 = time.perf_counter()
    for _ in range(n):
        fn(jpeg)
    return (time.perf_counter() - t0) / n * 1000.0


def path_A(jpeg):
    """现状：全尺寸解码 + LANCZOS"""
    img = Image.open(io.BytesIO(jpeg))
    ratio = min(TARGET_W / float(img.width), 1e9)
    tw, th = max(int(img.width * ratio), 1), max(int(img.height * ratio), 1)
    if (tw, th) == img.size:
        img.load()
        return img
    return img.resize((tw, th), Image.LANCZOS)


def path_B(jpeg):
    """draft 按比例解码 + BILINEAR"""
    img = Image.open(io.BytesIO(jpeg))
    ratio = min(TARGET_W / float(img.width), 1e9)
    tw, th = max(int(img.width * ratio), 1), max(int(img.height * ratio), 1)
    img.draft("RGB", (tw, th))
    if (tw, th) == img.size:
        img.load()
        return img
    return img.resize((tw, th), Image.BILINEAR)


def _cv2():
    import cv2
    return cv2


def path_D(jpeg):
    """cv2 全尺寸解码 + 零拷贝转 PIL + BILINEAR"""
    cv2 = _cv2()
    import numpy as np
    arr = cv2.imdecode(np.frombuffer(jpeg, np.uint8), cv2.IMREAD_COLOR)
    h, w = arr.shape[:2]
    ratio = min(TARGET_W / float(w), 1e9)
    tw, th = max(int(w * ratio), 1), max(int(h * ratio), 1)
    img = Image.frombuffer("RGB", (w, h), arr, "raw", "BGR", 0, 1)
    if (tw, th) == (w, h):
        return img
    return img.resize((tw, th), Image.BILINEAR)


def path_E(jpeg):
    """cv2 按比例解码（REDUCED_2）+ 转 PIL"""
    cv2 = _cv2()
    import numpy as np
    arr = cv2.imdecode(np.frombuffer(jpeg, np.uint8), cv2.IMREAD_REDUCED_COLOR_2)
    h, w = arr.shape[:2]
    ratio = min(TARGET_W / float(w), 1e9)
    tw, th = max(int(w * ratio), 1), max(int(h * ratio), 1)
    img = Image.frombuffer("RGB", (w, h), arr, "raw", "BGR", 0, 1)
    if (tw, th) == (w, h):
        return img
    return img.resize((tw, th), Image.BILINEAR)


def main():
    print("=" * 78)
    print("投屏画面解码基准（窗口目标宽 %d px，每项 60 帧取平均）" % TARGET_W)
    print("=" * 78)
    print("%-16s %9s %9s %9s %9s %9s" % ("源尺寸", "A 现状", "B draft", "D cv2", "E cv2÷2", "JPEG KB"))
    print("-" * 78)
    for w, q in CASES:
        jpeg, iw, ih = make_jpeg(w, q)
        a = bench(path_A, jpeg)
        b = bench(path_B, jpeg)
        try:
            d = bench(path_D, jpeg)
            e = bench(path_E, jpeg)
        except Exception as ex:
            d = e = float("nan")
            print("   (cv2 不可用: %s)" % ex)
        print("%-16s %7.2f ms %7.2f ms %7.2f ms %7.2f ms %8.1f" % (
            "%dx%d q%d" % (iw, ih, q), a, b, d, e, len(jpeg) / 1024.0))
    print("-" * 78)
    print("A=现状(全尺寸解码+LANCZOS)  B=Image.draft+BILINEAR  "
          "D=cv2 全尺寸  E=cv2 IMREAD_REDUCED_COLOR_2")


if __name__ == "__main__":
    main()
