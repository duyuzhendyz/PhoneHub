# -*- coding: utf-8 -*-
"""用桩对象调真实的 LiveWindow.render()，验证缩放分支 + 新旧逻辑同台对比。

项目的惯用手法（见 phonehub-build-verify skill：测纯逻辑用桩对象调未绑定方法）。
不需要 5423 服务、不需要手机。

⚠️ 三个坑（都踩过，别再犯）：
  1. Qt 窗口必须 show() + processEvents()，未 show 时不参与布局，
     view.width()/height() 拿不到真实尺寸 → 缩放目标变成 1x2，测出来的耗时全是假的。
  2. 本机屏幕只有 1366x768，**高过 ~740 的窗口会被裁** —— 想构造"放大"场景
     必须把源图做小（用 200x433 这种），否则裁完还是缩小。
  3. Qt 版 render() 走 `view` 控件 + QPixmap（不是 Tk 的 ImageTk），
     桩对象必须同时具备这两者。
"""
import io
import os
import sys
import time

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from PIL import Image, ImageDraw              # noqa: E402
from PyQt5.QtGui import QPixmap               # noqa: E402
import live_window                            # noqa: E402
from live_window import LiveWindow            # noqa: E402

REAL_W, REAL_H = 1080, 2340


def make_jpeg(w, q):
    h = int(REAL_H * w / REAL_W)
    img = Image.new("RGB", (w, h))
    d = ImageDraw.Draw(img)
    for i in range(0, h, 24):
        d.rectangle([0, i, w, i + 12], fill=((i * 7) % 256, (i * 13) % 256, (i * 29) % 256))
    for i in range(0, w, 40):
        d.line([(i, 0), (i, h)], fill=(255, 255, 255), width=2)
    b = io.BytesIO()
    img.save(b, format="JPEG", quality=q)
    return b.getvalue()


def old_render(self, jpeg):
    """**旧逻辑**（2026-10-07 之前）：全尺寸解码 + 每帧 LANCZOS。仅用于对比。"""
    img = Image.open(io.BytesIO(jpeg))
    avail_w = max(self.view.width(), 1)
    avail_h = max(self.view.height(), 1)
    ratio = min(avail_w / float(img.width), avail_h / float(img.height))
    tw = max(int(img.width * ratio), 1)
    th = max(int(img.height * ratio), 1)
    if (tw, th) == img.size:
        pix = _pil_to_pixmap(img)
    else:
        pix = _pil_to_pixmap(img.resize((tw, th), Image.LANCZOS))
    self.view.set_pixmap(pix)


class Stub:
    """render() 用到的字段全集（真实窗口的同名字段，值填桩）。"""

    def __init__(self, view):
        self.view = view
        self.photo = None
        self.first_frame = True
        self.frame_size = (0, 0)
        self.render_ms = None
        self._last_resize = ""
        self.frame_kb = 0.0
        self.shown = 0
        self.blank_since = time.time()
        self.fps_win_start = time.time()
        self.fps = 0.0

    def _fit_window_to(self, w, h):
        pass                                   # 桩：不改真实窗口


def timeit(fn, st, jpeg, n=40):
    fn(st, jpeg)                               # 预热
    t0 = time.perf_counter()
    for _ in range(n):
        fn(st, jpeg)
    return (time.perf_counter() - t0) / n * 1000.0


def run_case(win, view, src_w, q, win_w, win_h, expect=None, n=40):
    win.setFixedSize(win_w, win_h)
    win.show()
    win.view.resize(win_w, win_h)
    QAPP.processEvents()
    lw, lh = view.width(), view.height()

    jpeg = make_jpeg(src_w, q)
    st = Stub(view)
    LiveWindow.render(st, jpeg)
    branch = st._last_resize
    src = st.frame_size

    new_ms = timeit(LiveWindow.render, st, jpeg, n)
    old_ms = timeit(old_render, st, jpeg, n)

    ok = "OK" if (expect is None or branch == expect) else "!! 期望 %s" % expect
    print("  %-11s 画面区 %-11s %-9s 旧 %6.2f ms → 新 %6.2f ms  (%4.1fx)  %s"
          % ("%dx%d" % src, "%dx%d" % (lw, lh), branch, old_ms, new_ms,
             old_ms / new_ms if new_ms else 0, ok))
    if expect is not None and branch != expect:
        raise AssertionError("分支不符：得到 %s，期望 %s" % (branch, expect))
    return old_ms, new_ms


def main():
    global QAPP
    QAPP = live_window._init_qt_app()
    # 借 LiveWindow 的真实控件做画面区（它就是一块 QLabel + set_pixmap）
    win = LiveWindow()
    view = win.view

    print("=" * 96)
    print("真实 render() 验证 + 新旧对比（桩对象，无服务/无手机；每项 40 帧）")
    print("=" * 96)
    tot_old = tot_new = 0.0
    cases = [
        ("缩小（画面区比源小）", [
            (400, 25, 313, 700, "BOX"),
            (720, 40, 313, 700, "BOX"),
            (1080, 60, 313, 700, "BOX"),
        ]),
        # 源做小才构造得出"放大"：本机屏幕高 768，窗口高过 ~740 会被裁
        ("放大（画面区比源大）", [
            (200, 25, 400, 700, "BILINEAR"),
        ]),
        ("尺寸几乎一致（应走「跳过」）", [
            (200, 25, 202, 437, "跳过"),
        ]),
    ]
    for title, rows in cases:
        print("— %s —" % title)
        for src_w, q, w, h, exp in rows:
            o, n = run_case(win, view, src_w, q, w, h, expect=exp)
            tot_old += o
            tot_new += n
    win.close()
    print("=" * 96)
    print("合计：旧 %.2f ms → 新 %.2f ms，平均提速 %.1fx"
          % (tot_old, tot_new, tot_old / tot_new if tot_new else 0))
    print("三种分支都按预期走到，无异常")


_pil_to_pixmap = live_window._pil_to_pixmap

if __name__ == "__main__":
    main()