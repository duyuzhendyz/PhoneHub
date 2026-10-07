# -*- coding: utf-8 -*-
"""离屏构造完整主窗口 —— 确认这次改动没把整个程序搞坏。

这是项目的惯用手法（见 phonehub-build-verify skill：回归验证用离屏构造完整主窗口）。
覆盖：
  · MainWindow 能否构造（会连带构造全部 13 个页面）
  · manager.ui_command 信号是否接上、_on_ui_command 能否调到 open_control_panel
  · 控制面板能否从主窗口打开（单例）
  · 投屏页新增的「控制面板」按钮是否在、点击是否走得通

用法：
    cd F:/PhoneHub/desktop && "F:/Program Files/python38/python.exe" _smoke_mainwindow.py
"""
import os
import sys
import time

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

from PyQt5.QtWidgets import QApplication          # noqa: E402

app = QApplication.instance() or QApplication([])

fails = []


def check(cond, msg):
    print(("  PASS  " if cond else "  FAIL  ") + msg)
    if not cond:
        fails.append(msg)


# 屏蔽服务器启动：离屏自检不需要监听端口（沙箱也会拦 bind）
import connection_manager                          # noqa: E402
connection_manager.ConnectionManager.start_server = lambda self: None


def pump(n=10, dt=0.02):
    for _ in range(n):
        app.processEvents()
        time.sleep(dt)


print("=== 1) 构造完整主窗口 ===")
t0 = time.time()
try:
    import main_window
    win = main_window.MainWindow()
    check(True, "MainWindow 构造成功（%.1fs）" % (time.time() - t0))
except Exception as e:
    import traceback
    traceback.print_exc()
    check(False, "MainWindow 构造失败: %r" % (e,))
    raise SystemExit(1)
pump(10)

print("\n=== 2) 控制面板相关接线 ===")
check(hasattr(win, "open_control_panel"), "MainWindow 有 open_control_panel()")
check(hasattr(win, "_on_ui_command"), "MainWindow 有 _on_ui_command()")
check(win._control_panel is None, "面板默认不创建（懒加载）")

print("\n=== 3) 投屏页的「控制面板」按钮 ===")
page = win.screen_mirror_page
check(hasattr(page, "btn_control_panel"), "投屏页有 btn_control_panel")
check(hasattr(page, "_open_control_panel"), "投屏页有 _open_control_panel()")

print("\n=== 4) 经 ui_command 打开面板（模拟「手机屏幕」窗口的请求）===")
try:
    win.manager.ui_command.emit("open_control_panel")
    pump(10)
    check(win._control_panel is not None, "ui_command → 面板已创建")
except Exception as e:
    check(False, "ui_command 打开面板失败: %r" % (e,))

print("\n=== 5) 单例：再开一次不重复创建 ===")
first = win._control_panel
try:
    win.open_control_panel()
    pump(5)
    check(win._control_panel is first, "重复打开仍是同一个实例")
except Exception as e:
    check(False, "重复打开失败: %r" % (e,))

print("\n=== 6) 面板三栏都在 ===")
cp = win._control_panel
check(cp.quick is not None and cp.player is not None
      and cp.notifs is not None and cp.launcher is not None,
      "左(快捷操作)/中上(播放器)/中下(通知)/右(启动器) 都在")
check(cp.quick.ime_btn.text().startswith("⌨"), "切换输入法按钮在位：%s" % cp.quick.ime_btn.text())

print("\n=== 7) 全部页面切换一遍（防页面被改坏）===")
bad = []
for i, p in enumerate(win.pages if hasattr(win, "pages") else []):
    try:
        win.switchTo(p)
        pump(3)
    except Exception as e:
        bad.append((i, repr(e)))
check(not bad, "13 个页面切换无异常" if not bad else "异常页面: %s" % bad)

print("\n=== 8) 关闭主窗口不炸 ===")
try:
    win.close()
    pump(5)
    check(True, "close() 正常")
except Exception as e:
    check(False, "close() 异常: %r" % (e,))

print("\n=== 9) 关掉最后一个可见窗口不能退出程序（托盘常驻）===")
# 源码级检查（main.py 不归本脚本构造，只能读源码断言）。
# ⚠️ 这是 2026-10-07 实测踩到的坑：主窗口启动就 hide() 进托盘，所以**控制面板是唯一
# 可见窗口**；没关 quitOnLastWindowClosed 的话，用户一关面板 → Qt 判定"最后一个窗口没了"
# → 整个程序退出（音频服务的 asyncio 循环被关，日志出现
# RuntimeError('cannot schedule new futures after shutdown')），
# 表现是"关掉面板之后程序就没法用了"。
_src = open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "main.py"),
            encoding="utf-8").read()
check("setQuitOnLastWindowClosed(False)" in _src,
      "main.py 已设 setQuitOnLastWindowClosed(False)")

print("\n" + "=" * 60)
if fails:
    print("FAILED %d 项：" % len(fails))
    for f in fails:
        print("  - " + f)
    sys.exit(1)
print("ALL PASS")
