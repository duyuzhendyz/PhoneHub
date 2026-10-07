import sys
import os
import threading
from PyQt5.QtCore import Qt, qInstallMessageHandler  # 使用 qInstallMessageHandler

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))


def _fix_qt_plugin_path():
    """把 PyQt5 自带的 Qt 插件目录显式告诉 Qt（修中文路径导致插件找不到的问题）。

    根因：Qt 在 Windows 上从 Qt5Core.dll 的位置推导插件目录时走的是 ANSI 8 位路径。
    一旦安装路径含非 ASCII 字符（例如 C:\\Users\\中文名\\AppData\\Roaming\\...\\PyQt5），
    中文会被写成 "??"，推出来的目录不存在 → 创建 QApplication 时直接报：
        qt.qpa.plugin: Could not find the Qt platform plugin "windows" in ""
        This application failed to start because no Qt platform plugin could be initialized.
    实测（Python 3.9 / C:\\Users\\华为）：QLibraryInfo.location(PluginsPath) 返回
    'C:/Users/??/...'、QCoreApplication.libraryPaths() 返回 []。
    这里用 Python 自己拼路径（能正确处理 Unicode）补进 Qt 的库搜索路径。
    路径正常时本函数是空操作，对英文路径的机器没有任何影响。
    """
    try:
        import PyQt5
        plugins = os.path.join(os.path.dirname(PyQt5.__file__), 'Qt5', 'plugins')
        if not os.path.isdir(plugins):
            return
        from PyQt5.QtCore import QCoreApplication
        norm = os.path.normcase(os.path.normpath(plugins))
        existing = {os.path.normcase(os.path.normpath(p))
                    for p in QCoreApplication.libraryPaths()}
        if norm not in existing:
            QCoreApplication.addLibraryPath(plugins)
    except Exception:
        # 这里绝不能抛异常把程序拦在启动前；真有问题时 Qt 自己的报错更明确
        pass


_fix_qt_plugin_path()


def _install_crash_logger():
    """把未捕获异常的堆栈也写进落盘日志。

    PyQt5 从 5.5 起：**Qt 槽函数（含 QTimer 回调）里未捕获的 Python 异常，
    会先走 sys.excepthook 打印堆栈，然后调用 abort() 直接结束整个进程**。
    表现是"程序跑着跑着自己关了"，控制台一闪而过、事后完全查不到原因
    （2026-09-24 用户在新机器上遇到的就是这个：服务全起来 3 秒后进程消失）。

    覆盖 sys.excepthook 不能阻止 abort，但能把堆栈追加到
    ~/PhoneHub/log_desktop.txt，下次再出问题就有据可查。
    """
    import datetime
    import traceback
    log_path = os.path.join(os.path.expanduser("~"), "PhoneHub", "log_desktop.txt")

    def _hook(exc_type, exc, tb):
        try:
            os.makedirs(os.path.dirname(log_path), exist_ok=True)
            with open(log_path, "a", encoding="utf-8") as f:
                f.write("\n%s  [CRASH] 槽函数里抛出未捕获异常（Qt 即将终止进程）\n"
                        % datetime.datetime.now().strftime("%H:%M:%S"))
                traceback.print_exception(exc_type, exc, tb, file=f)
                f.write("\n")
        except Exception:
            pass
        # 照旧打到 stderr，别把信息吞掉
        sys.__excepthook__(exc_type, exc, tb)

    sys.excepthook = _hook


_install_crash_logger()


def message_handler(msgtype, msgcontext, msg):
    """过滤 Qt 输出的特定警告信息"""
    # msgtype 是整数：0=Debug, 1=Log, 2=Warning, 3=Critical, 4=Fatal
    # 只过滤警告级别的消息（2），并检查是否包含特定字符串
    if msgtype == 2:
        if "QWindowsFontEngine" in str(msg) and "GetTextMetrics" in str(msg):
            return  # 不返回值（None），直接返回即可阻止消息输出
    # 其他消息正常返回 None，会让它们正常输出


def main():
    # 主进程也提一级：投屏收帧（5423）、音频搬运都在这里，
    # CPU 被别的程序占满时（用户压缩个文件就够）不提升就会被饿死。
    # 只到 ABOVE_NORMAL，不会把用户自己的前台工作压住 —— 见 win_priority 的说明。
    import win_priority
    win_priority.boost_process_priority()
    import time
    t_start = time.time()

    from PyQt5.QtWidgets import QApplication, QSystemTrayIcon, QMenu, QAction, QInputDialog
    from PyQt5.QtGui import QFont, QIcon
    from PyQt5.QtCore import Qt, QTimer

    # 必须在导入任何 qfluentwidgets 模块之前创建 QApplication。
    #
    # ⚠️ QtWebEngine（「移动路线图」页的内嵌地图）有个硬性要求：**必须在 QApplication
    #    创建之前**设置 AA_ShareOpenGLContexts（或在此之前 import QtWebEngineWidgets）。
    #    否则之后再去 import 会直接抛：
    #      ImportError: QtWebEngineWidgets must be imported or Qt.AA_ShareOpenGLContexts
    #                   must be set before a QCoreApplication instance is created
    #    那一句以前被 location_map.py 的 except 静默吞掉，表现为「路线图页永远不显示地图」。
    QApplication.setAttribute(Qt.AA_ShareOpenGLContexts)
    # 内嵌地图只是 2D canvas，用不到 GPU 加速；关掉 GPU 进程能省掉驱动/GPU 初始化那段开销
    # （Chromium 会因此少起一个子进程，慢机器上差别很明显），也顺手绕开一类"白屏/卡住"问题。
    # 想用 GPU 就自己设 QTWEBENGINE_CHROMIUM_FLAGS 覆盖，这里不硬覆盖已有值。
    os.environ.setdefault("QTWEBENGINE_CHROMIUM_FLAGS", "--disable-gpu")
    app = QApplication(sys.argv)
    t_app = time.time()

    # ⚠️⚠️ 必须关掉「最后一个窗口关闭就退出」——本程序是**托盘常驻**的：
    # 主窗口启动后就 hide() 进托盘，所以任何时刻可见窗口都可能只有一个。
    # 不关的话，用户一关掉那个窗口（比如控制面板），Qt 就判定"最后一个窗口没了"
    # → 整个程序退出：音频服务的 asyncio 循环被关掉，日志里会出现
    #   RuntimeError('cannot schedule new futures after shutdown')，
    # 表现是"关掉面板之后程序就没法用了"（2026-10-07 实测踩到）。
    # 退出只走托盘菜单的「退出」，那里有完整的清理逻辑。
    app.setQuitOnLastWindowClosed(False)

    # ⭐ 添加：设置消息过滤器，屏蔽不需要的 Qt 警告输出
    qInstallMessageHandler(message_handler)
    
    app.setApplicationName("PhoneHub")
    app.setOrganizationName("PhoneHub")
    app.setFont(QFont("Microsoft YaHei UI", 9))   # 与 ttk 主题一致（实测 TkDefaultFont 就是它）

    # 设置主题（首次触发 qfluentwidgets 导入，此时 QApplication 已存在）
    from styles import get_theme, _c
    get_theme()

    # 导入主窗口（触发所有页面模块的 qfluentwidgets 导入）
    from main_window import MainWindow

    window = MainWindow()
    t_win = time.time()
    # 启动耗时落盘：用户反馈"卡很久才出现界面"时，靠这几行数字定位到底卡在哪一段
    try:
        window.manager.log(
            f"[启动] QApplication {int((t_app - t_start) * 1000)} ms | "
            f"MainWindow(含全部页面) {int((t_win - t_app) * 1000)} ms | "
            f"合计 {int((t_win - t_start) * 1000)} ms"
        )
    except Exception:
        pass
    # 启动后不显示主窗口，最小化到托盘
    window.hide()

    # ===== 系统托盘图标 =====
    icon_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "icon.ico")
    if os.path.exists(icon_path):
        tray_icon_icon = QIcon(icon_path)
    else:
        tray_icon_icon = window.windowIcon()
    tray_icon = QSystemTrayIcon(tray_icon_icon, app)
    tray_icon.setToolTip("PhoneHub")
    tray_icon.activated.connect(lambda reason: (
        window.showNormal(), window.activateWindow(), window.raise_()
    ) if reason in (QSystemTrayIcon.DoubleClick, QSystemTrayIcon.Trigger) else None)

    # 右键菜单样式统一由全局 QSS 负责（ui/palette.py），这里不再内联
    tray_menu = QMenu()

    def _show_window():
        t0 = time.time()
        window.showNormal()
        window.activateWindow()
        window.raise_()
        t_shown = time.time()

        def _after():
            # showNormal() 只是"请求显示"，真正绘制要等回到事件循环；
            # 这段差值能直接暴露"点托盘后卡很久才出界面"的耗时。
            try:
                window.manager.log(
                    f"[启动] 托盘点击→主窗口: showNormal {int((t_shown - t0) * 1000)} ms | "
                    f"回到事件循环累计 {int((time.time() - t0) * 1000)} ms")
            except Exception:
                pass

        QTimer.singleShot(0, _after)

    action_show = QAction("显示主窗口", app)
    action_show.triggered.connect(_show_window)
    tray_menu.addAction(action_show)

    # 控制面板（Qt 三栏）：托盘里直接开，不用先进主窗口再切投屏页
    action_panel = QAction("控制面板", app)
    action_panel.triggered.connect(lambda: window.open_control_panel())
    tray_menu.addAction(action_panel)

    tray_menu.addSeparator()

    action_send_text = QAction("发送文字", app)
    action_send_text.triggered.connect(lambda: _tray_send_text(window))
    tray_menu.addAction(action_send_text)

    action_send_clip = QAction("推送剪贴板", app)
    action_send_clip.triggered.connect(lambda: _tray_send_clipboard(window))
    tray_menu.addAction(action_send_clip)

    tray_menu.addSeparator()

    def _quit_app():
        """托盘「退出」：停掉后台服务与子窗口，再退事件循环，最后兜底强制结束。

        原来的写法是 `lambda: (window.manager.stop(), app.quit())`：一旦 stop() 里
        任何一步卡住/抛错，app.quit() 就永远执行不到，表现为"右键退出关不掉程序"。
        这里逐步 try 隔离 + 加 1.2s 兜底 os._exit，保证一定能退出。
        """
        # 1) 先隐藏托盘图标，避免进程结束后任务栏残留幽灵图标
        try:
            tray_icon.hide()
        except Exception:
            pass
        # 2) 停投屏服务 + 关掉「手机屏幕」子窗口进程（它是独立进程，否则会残留）
        try:
            m = sys.modules.get("mirror_server")   # 只有用过投屏才 import 过，避免无谓加载 cv2
            if m is not None:
                m.stop_server()
        except Exception:
            pass
        # 3) 停主服务（Flask / 移动路线图 / 音频网页等）
        try:
            window.manager.stop()
        except Exception:
            pass
        # 4) 退出 Qt 事件循环
        try:
            app.quit()
        except Exception:
            pass
        # 5) 兜底：1.2s 内没退干净就强制结束进程，确保「退出」一定生效
        QTimer.singleShot(1200, lambda: os._exit(0))

    action_quit = QAction("退出", app)
    action_quit.triggered.connect(_quit_app)
    tray_menu.addAction(action_quit)

    tray_icon.setContextMenu(tray_menu)
    tray_icon.show()
    try:
        window.manager.log(
            f"[启动] 托盘图标就绪（程序已可用），总用时 {int((time.time() - t_start) * 1000)} ms")
    except Exception:
        pass

    # 启动 3 秒后在后台预热内嵌地图（不占启动关键路径）：
    # 提前把 QtWebEngine + 地图页拉起来，第一次点「移动路线图」几乎秒开。
    # 必须包 try：Qt 定时器回调里抛出的异常会被 PyQt5 直接 abort 掉整个进程
    # （见 _install_crash_logger 的说明），一个可选的"预热"不该让程序自己关掉。
    def _warmup_map():
        try:
            window.manager.log("[地图] 开始预热内嵌浏览器…")
        except Exception:
            pass
        try:
            window.location_map_page.warmup()
            try:
                window.manager.log("[地图] 预热调用返回")
            except Exception:
                pass
        except Exception as e:
            try:
                window.manager.log(f"[地图] 预热失败（不影响使用）: {type(e).__name__}: {e}")
            except Exception:
                pass

    # 预热会拉起 QtWebEngine（Chromium）。个别机器上 Chromium 初始化会把整个进程带崩，
    # 排查/临时绕过：设环境变量 PHONEHUB_NO_MAP_WARMUP=1 即跳过预热（地图页照常能用，
    # 只是第一次点「移动路线图」要多等几秒）。
    if os.environ.get("PHONEHUB_NO_MAP_WARMUP") != "1":
        try:
            QTimer.singleShot(3000, _warmup_map)
        except Exception:
            pass

    # 自动拉起「手机→电脑投屏」的接收服务（5423）：手机上一点"开始投屏"，电脑这边已经在听了，
    # 不用先进投屏页手动点「启动投屏服务」。
    # 必须放后台线程 + 延迟 2 秒：mirror_server 顶层就 import cv2/numpy（很重），
    # 不能让它的加载挡住主窗口/托盘出现；start_server_thread() 本身幂等，投屏页再点一次也无害。
    def _auto_start_mirror_receiver():
        try:
            time.sleep(2.0)
            import mirror_server
            ok = mirror_server.start_server_thread()
            window.manager.log(f"[投屏] 开机自动启动接收服务(5423)：{'成功' if ok else '失败'}")
        except Exception as e:
            try:
                window.manager.log(f"[投屏] 自动启动接收服务失败: {type(e).__name__}: {e}")
            except Exception:
                pass

    threading.Thread(target=_auto_start_mirror_receiver, daemon=True,
                     name="auto-mirror-recv").start()

    sys.exit(app.exec_())


def _tray_send_text(window):
    """托盘快捷发送文字"""
    from PyQt5.QtWidgets import QInputDialog, QLineEdit
    text, ok = QInputDialog.getText(None, "发送文字到手机", "输入内容:", QLineEdit.Normal)
    if ok and text:
        window.manager.send_text(text)
        window.text_page.recv_text.setPlainText(text)


def _tray_send_clipboard(window):
    """托盘推送剪贴板"""
    import pyperclip
    try:
        text = pyperclip.paste()
        if text:
            window.manager.send_clipboard(text)
    except Exception:
        pass


if __name__ == "__main__":
    main()
