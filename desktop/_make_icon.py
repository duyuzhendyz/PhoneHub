# -*- coding: utf-8 -*-
"""从 icon.png 生成多尺寸的 desktop/icon.ico。

⚠️ 为什么要多尺寸（2026-10-19）：
    原来的 icon.ico **只有一张 16×16**，而 Windows 各处要的尺寸不一样：
        标题栏 16×16 · 任务栏/Alt-Tab 32×32 · 资源管理器大图标 48/256
    只有小图时系统只能把 16×16 拉大 → 任务栏、Alt-Tab 里的图标是糊的
    （用户反馈的"默认图标/图标难看"就是这个）。
    这里从 256×256 的 icon.png 一次生成全套，系统按需取用，不再缩放。

用法：
    "F:/Program Files/python38/python.exe" desktop/_make_icon.py
改图标：替换 icon.png（建议 ≥256×256）后重跑本脚本。
"""
import os
import sys

from PIL import Image

_HERE = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(_HERE, "icon.png")
DST = os.path.join(_HERE, "icon.ico")

#: Windows 实际会用到的尺寸（含 256 给资源管理器"超大图标"）
SIZES = [(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)]


def main():
    if not os.path.exists(SRC):
        print("找不到源图：%s" % SRC)
        return 1
    src = Image.open(SRC).convert("RGBA")
    if max(src.size) < 256:
        print("⚠️ 源图只有 %dx%d，建议至少 256×256，否则大尺寸会糊" % src.size)
    # PIL 会按 sizes 逐级用 LANCZOS 缩小，得到的每张都是独立位图
    src.save(DST, format="ICO", sizes=SIZES)

    # 回读校验：确认每个尺寸都真的写进去了（免得又出现"只有 16×16"）
    with Image.open(DST) as im:
        got = sorted(im.info.get("sizes") or [])
    want = sorted(SIZES)
    print("已生成 %s（%d 字节）" % (DST, os.path.getsize(DST)))
    print("内含尺寸: %s" % (got,))
    missing = [s for s in want if s not in got]
    if missing:
        print("⚠️ 缺少尺寸: %s" % (missing,))
        return 2
    print("全部尺寸齐备 ✓")
    return 0


if __name__ == "__main__":
    sys.exit(main())
