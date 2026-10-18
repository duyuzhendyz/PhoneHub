# -*- coding: utf-8 -*-
"""本地自测：H.264 路径下「窗口显示尺寸」与「贴图基线」是否错位。

撕裂的直接成因：pixmap 尺寸 != QLabel 尺寸比例，QLabel 仍会自己缩放显示；
而服务端每帧按 _target_size() 重新算目标尺寸，若窗口实际尺寸与
`_fit_window_to()` 设定的不一致（标题栏 46px、边框、最小尺寸夹取等），
每帧的 target 就会抖动 → 忽大忽小 → 视觉撕裂。

本测试用真实的 540x1168 源，复刻 _target_size/_fit_window_to 的算式，
比较「窗口可用区」和「pixmap 尺寸」的比例差，并检查逐帧目标是否稳定。
"""
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)

# ⚠️ 必须在 QWidget 之后导入，且要 stub 掉 PyQt5 依赖的重资源
from live_window import LiveWindow  # noqa: E402

SRC_W, SRC_H = 540, 1168          # H.264 实际输出尺寸


def target_size(src_w, src_h, avail_w, avail_h):
    """直接用 live_window 里的真实实现（不再另抄一份，免得测的是旧逻辑）。"""
    # 造一个最小替身：只需要 .view.width()/height() 和 _target_size()
    class _V:
        def __init__(self, w, h):
            self._w, self._h = w, h

        def width(self):
            return self._w

        def height(self):
            return self._h

    class _Owner:
        def __init__(self, w, h):
            self.view = _V(w, h)

    return LiveWindow._target_size(_Owner(avail_w, avail_h), src_w, src_h)


def fit_window_to(fw, fh, screen_w=1920, screen_h=1080):
    """live_window._fit_window_to 的复刻（+46 标题栏）。"""
    max_h = min(int(screen_h * 0.88), 1000)
    max_w = int(screen_w * 0.6)
    target_h = max_h
    target_w = int(target_h * fw / float(fh)) + 2
    if target_w > max_w:
        target_w = max_w
        target_h = max(int(target_w * fh / float(fw)), 200)
    target_w = max(target_w, 240)
    return target_w, target_h + 46        # +46 = 标题栏


def view_area(win_w, win_h, chrome_w=4, chrome_h=50, bar_h=46):
    """窗口几何里真正留给画面的区域（去掉边框和底部状态栏）。

    ⚠️ live_window 里 view 是放到一个带状态栏的布局里的，
    这里按 main_window 的实际结构估：左右各 ~2px、底部状态栏 ~30px。
    """
    return max(win_w - chrome_w, 1), max(win_h - bar_h - 30, 1)


def main():
    print("=== H.264(540x1168) 帧几何检查 ===\n")
    sw, sh = 1920, 1080
    ww, wh = fit_window_to(SRC_W, SRC_H, sw, sh)
    print("fit_window_to      : 窗口 %dx%d（含标题栏/状态栏）" % (ww, wh))
    aw, ah = view_area(ww, wh)
    print("view 可用区        : %dx%d" % (aw, ah))
    print("view 宽高比        : %.4f" % (aw / float(ah)))
    print("画面宽高比         : %.4f" % (SRC_W / float(SRC_H)))
    print("  → 比值为 %.2f；若明显 != 1，QLabel 会二次缩放 → 撕裂风险"
          % ((aw / float(ah)) / (SRC_W / float(SRC_H))))

    print("\n--- _target_size 逐帧稳定性（窗口静止不动时）---")
    sizes = set()
    for _ in range(6):
        sizes.add(target_size(SRC_W, SRC_H, aw, ah))
    print("同一 view 尺寸算出的 target 取值数: %d（应为 1）" % len(sizes))
    if len(sizes) == 1:
        print("  → %dx%d" % tuple(sizes.pop()))

    print("\n--- 窗口被 resize 一次后，target 是否跟着变（基线跟着变才对）---")
    aw2, ah2 = view_area(ww + 40, wh + 40)
    t2 = target_size(SRC_W, SRC_H, aw2, ah2)
    print("view %dx%d → target %dx%d" % (aw2, ah2, t2[0], t2[1]))

    # 结论
    print("\n--- 判定 ---")
    problems = []
    r = (aw / float(ah)) / (SRC_W / float(SRC_H))
    if r < 0.98 or r > 1.02:
        problems.append("view 宽高比与画面差 %.1f%% → QLabel 自己再缩放，产生撕裂" % (abs(r - 1) * 100))
    if len(sizes) != 1:
        problems.append("target 尺寸在同一 view 下不稳定")

    if problems:
        for p in problems:
            print("  ✗ " + p)
        print("\n==== 结论: 发现撕裂成因 ====")
        return 1
    print("  ✓ 几何自洽")
    print("\n==== 结论: 未发现几何问题 ====")
    return 0


if __name__ == "__main__":
    sys.exit(main())
