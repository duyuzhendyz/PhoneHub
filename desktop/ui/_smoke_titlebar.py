# -*- coding: utf-8 -*-
"""标题栏/边框跟随主题的离屏自验（2026-10-05）。

不连真机、不弹窗：用 QApplication + 离屏平台 + 真实 QWidget（winId 存在，DWM 调用会真跑），
遍历**软件提供的 2 套主题**（ttk-light / ttk-dark），断言
    1) palette.is_dark() 与主题实际明暗一致（另外 9 套 SHOWCASE 调色板也一并验，
       它们只在 ui_showcase.py 预览用，不进软件主题列表）；
    2) apply_dark_title_bar() 在浅色主题下发 0（交回系统浅色标题栏），深色下发 1；
    3) 窗口边框色 COLORREF 深色取 frame_border、浅色交回 DWMWA_COLOR_DEFAULT；
    4) 旧代码里那套 `current_name() == 'dark'` 判断确实是坏的（说明修的是真问题）；
    5) location_map._page_bg() 的白/黑底与主题明暗一致；
    6) 页面提示文字颜色取自调色板（没有写死且不刷新的颜色）；
    7) isDarkTheme / qconfig.theme 与 is_dark 一致。

⚠️ **必须用项目真实的解释器跑**（PyQt5 装在 3.8 里）：
    "F:/Program Files/python38/python.exe" ui/_smoke_titlebar.py
裸 `python` 命中的是 WorkBuddy 自带 3.13，**没装 PyQt5**。
（`py -3` 恰好也指向 F:\Program Files\python38，是同一个解释器，可以用。）
本脚本开头会检查版本并直接报错退出，避免"换个能跑的解释器"得到假结论。
"""
import os
import sys

# ── 环境闸门：必须在 import PyQt5 之前挡住错误解释器 ──────────────────
# 按**版本**判，不按路径：只要是 3.8（项目真实环境）就放行，
# 免得换种调用方式（绝对路径 / py -3 / PATH）就误报。
if sys.version_info[:2] != (3, 8):
    sys.stderr.write(
        '\n[环境错误] 这个自验必须用项目真实的 Python 3.8 跑（PyQt5 装在那）：\n'
        '    "F:/Program Files/python38/python.exe" ui/_smoke_titlebar.py\n'
        '当前：%s (Python %d.%d)\n'
        '（裸 `python` 是 WorkBuddy 自带 3.13，没装 PyQt5，别拿它凑数）\n\n'
        % (sys.executable, sys.version_info[0], sys.version_info[1]))
    sys.exit(2)

os.environ.setdefault('QT_QPA_PLATFORM', 'offscreen')
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from ui import palette
import styles

# 软件真正提供的主题（设置页下拉里就这两套）
EXPECT_DARK = {
    'ttk-light': False, 'ttk-dark': True,
}

# 9 套现代风格已从软件主题里摘掉（只在 desktop/ui_showcase.py 里预览），
# 但 is_dark() 是通用判定，顺手拿 SHOWCASE 的调色板验一下它对深浅仍然判得准。
EXPECT_DARK_SHOWCASE = {
    'win11': False, 'macos': False, 'm3': False, 'shadcn': False, 'github': True,
    'vscode': True, 'nord': True, 'linear': True, 'aero': False,
}

fails = []


def check(cond, msg):
    print(('  PASS  ' if cond else '  FAIL  ') + msg)
    if not cond:
        fails.append(msg)


print('=== 1) is_dark() 与各主题实际明暗一致 ===')
for key, want in EXPECT_DARK.items():
    got = palette.is_dark(palette.THEMES[key])
    check(got == want, '%-10s is_dark=%-5s (期望 %s)' % (key, got, want))
print('  -- SHOWCASE（仅 ui_showcase.py 预览用，不属于软件主题）--')
for key, want in EXPECT_DARK_SHOWCASE.items():
    got = palette.is_dark(palette.SHOWCASE[key])
    check(got == want, '%-10s is_dark=%-5s (期望 %s)' % (key, got, want))

print('\n=== 2) 修复前那套判断确实是坏的（回归依据）===')
# 旧写法 `current_name() == 'dark'` 对真实的深色主题键恒为假 ——
# 键是 'ttk-dark'，从来就不等于 'dark'，当年就是它让深色主题下标题栏一直白底黑字。
palette._palette_name = 'ttk-dark'
old_pred = (palette.current_name() == 'dark')      # 修复前的写法
check(old_pred is False and palette.is_dark() is True,
      'ttk-dark   旧判断 current_name()=="dark" -> %s（恒假）；新 is_dark() -> %s'
      % (old_pred, palette.is_dark()))

print('\n=== 3) 真窗口：DWM 标题栏 + 边框色 ===')
from PyQt5.QtWidgets import QApplication, QWidget
app = QApplication.instance() or QApplication([])

# 记录 apply_dark_title_bar 实际下发的值（包一层，不改行为）
seen = []
_orig = styles._dwm_set


def _spy(hwnd, attr, value):
    seen.append((attr, value))
    return _orig(hwnd, attr, value)


styles._dwm_set = _spy

win = QWidget()
win.setWindowTitle('PhoneHub')
hwnd = styles._get_hwnd(win)
check(hwnd is not None, '真实窗口取到 hwnd=%s' % hwnd)

for key, want_dark in EXPECT_DARK.items():
    palette.set_palette(key, save=False)
    seen.clear()
    styles.apply_dark_title_bar(win)

    dark_vals = [v for a, v in seen if a in (20, 19)]
    check(bool(dark_vals) and all(v == (1 if want_dark else 0) for v in dark_vals),
          '%-10s 标题栏暗色属性下发=%s（期望 %d）' % (key, dark_vals, 1 if want_dark else 0))

    border = styles._dwm_border_color()
    if want_dark:
        c = palette.current()
        h = c['frame_border'].lstrip('#')
        r, g, b = int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16)
        want_border = (b << 16) | (g << 8) | r
        check(border == want_border,
              '%-10s 边框色=%06X（期望 frame_border %s 的 BGR %06X）'
              % (key, border & 0xFFFFFF, c['frame_border'], want_border & 0xFFFFFF))
    else:
        check(border == 0xFFFFFFFF,
              '%-10s 边框色=交回系统默认(浅色主题不该染边框)' % key)

styles._dwm_set = _orig

print('\n=== 4) 切主题实时更新：连切两套，DWM 值跟着变 ===')
palette.set_palette('ttk-dark', save=False)
styles.apply_dark_title_bar(win)
seen.clear(); styles._dwm_set = _spy
styles.apply_dark_title_bar(win)
dark_after = [v for a, v in seen if a in (20, 19)]
palette.set_palette('ttk-light', save=False)
seen.clear()
styles.apply_dark_title_bar(win)
light_after = [v for a, v in seen if a in (20, 19)]
check(all(v == 1 for v in dark_after) and all(v == 0 for v in light_after),
      '深色->%s / 浅色->%s（DWM 属性即时跟随，无需重启）' % (dark_after, light_after))
styles._dwm_set = _orig

print('\n=== 5) 地图页画布底色跟着主题 ===')
from pages import location_map
for key, want_dark in EXPECT_DARK.items():
    palette.set_palette(key, save=False)
    bg = location_map._page_bg()
    check((bg == '#0f1113') == want_dark, '%-10s _page_bg=%s（深色主题=%s）' % (key, bg, want_dark))

print('\n=== 6) 页面里没有写死、且切主题不刷新的颜色 ===')
# 地图页提示文字原来写死 #9e9e9e，refresh_theme() 也不重刷它 → 深色主题下不跟随。
for key, want_dark in EXPECT_DARK.items():
    palette.set_palette(key, save=False)
    c = palette.current()
    got = location_map._hint_style()
    check(c['text_secondary'] in got and want_dark == palette.is_dark(),
          '%-10s _hint_style=%s（取 text_secondary %s，深色=%s）'
          % (key, got, c['text_secondary'], want_dark))

print('\n=== 7) isDarkTheme / qconfig.theme 与 is_dark 一致 ===')
from ui import compat
for key in EXPECT_DARK:
    palette.set_palette(key, save=False)
    check(compat.isDarkTheme() == palette.is_dark()
          and compat.qconfig.theme == (compat.Theme.DARK if palette.is_dark() else compat.Theme.LIGHT),
          '%-10s isDarkTheme=%s qconfig.theme=%s' % (key, compat.isDarkTheme(), compat.qconfig.theme))

# 还原用户真实主题
palette.set_palette(palette.current_name(), save=False)
try:
    import json
    with open(os.path.join(os.path.expanduser('~'), 'PhoneHub', 'data', 'theme.json')) as f:
        real = json.load(f).get('theme')
    if real:
        palette.set_palette(real, save=False)
        print('\n（已还原当前主题：%s）' % real)
except Exception:
    pass

print('\n' + '=' * 60)
if fails:
    print('FAILED %d 项：' % len(fails))
    for f in fails:
        print('  - ' + f)
    sys.exit(1)
print('ALL PASS')
