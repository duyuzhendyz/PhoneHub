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
    # ⚠️ QtWebEngine 的崩溃降级状态（次数计数 + flags）必须在 QApplication 创建**之前**
    #   读出来，因为 QTWEBENGINE_CHROMIUM_FLAGS 是在那时生效的。helper 放最前面。
    def _webengine_state_dir():
        return os.path.join(os.path.expanduser("~"), "PhoneHub", "data")

    def _we_read(name, default=""):
        try:
            with open(os.path.join(_webengine_state_dir(), name), encoding="utf-8") as f:
                return (f.read() or default).strip()
        except Exception:
            return default

    def _we_write(name, val):
        try:
            d = _webengine_state_dir()
            os.makedirs(d, exist_ok=True)
            with open(os.path.join(d, name), "w", encoding="utf-8") as f:
                f.write(str(val))
        except Exception:
            pass

    def _we_crash_count():
        try:
            return int(_we_read("webengine_crashes.txt", "0") or 0)
        except Exception:
            return 0

    # ⚠️ 先记账再决定（必须在读 flags/预热状态之前）：上一轮预热确实启动了、
    #   但崩溃标记没被解除 → 进程死在 Chromium 初始化里（原生崩溃，try 拦不住），
    #   计数 +1。幂等：记过之后 warmed_up 会随标记一起清掉，不会重复累加。
    if (_we_read("webengine_warmed_up.txt") == "1"
            and os.path.exists(os.path.join(_webengine_state_dir(),
                                            "map_warmup.marker"))):
        try:
            _we_write("webengine_crashes.txt", _we_crash_count() + 1)
            _we_write("webengine_warmed_up.txt", "0")
            print("[启动] 检测到上次内嵌浏览器预热导致崩溃 → WebEngine 降级计数 +1")
        except Exception:
            pass

    QApplication.setAttribute(Qt.AA_ShareOpenGLContexts)
    # 内嵌地图只是 2D canvas，用不到 GPU 加速；关掉 GPU 进程能省掉驱动/GPU 初始化那段开销
    # （Chromium 会因此少起一个子进程，慢机器上差别很明显），也顺手绕开一类"白屏/卡住"问题。
    # 想用 GPU 就自己设 QTWEBENGINE_CHROMIUM_FLAGS 覆盖，这里不硬覆盖已有值。
    #
    # ⚠️ --disable-gpu 还不够：QtWebEngine 5.15（Chromium 87）在个别机器上仍然会在
    #   初始化阶段**原生崩溃**（不是 Python 异常，try 挡不住，进程直接没了）。
    #   实测踩坑：用户另一台电脑启动后约 3 秒闪退，日志恰好停在「开始预热内嵌浏览器…」。
    #   这类崩溃最常见的成因是 **GPU 进程沙箱 / renderer 沙箱在该机器的安全软件、
    #   受限账户或精简系统上调不通**。所以再叠一层保守标志（仍可被用户环境变量覆盖）：
    #     --no-sandbox            跳过 Chromium 自己的沙箱（本地 127.0.0.1 地图页，风险可控）
    #     --disable-gpu-compositing 连合成也走软件路径，配合 --disable-gpu 更彻底
    # 分级标志：第 0 级只关 GPU；崩过一次起升到第 1 级（再关沙箱与 GPU 合成）。
    _WE_FLAGS = [
        "--disable-gpu",                                        # level 0
        "--disable-gpu --no-sandbox --disable-gpu-compositing",  # level 1+
    ]
    _we_crashes = _we_crash_count()
    _level = 1 if _we_crashes >= 1 else 0
    _want_flags = _WE_FLAGS[_level]
    _user_flags = os.environ.get("QTWEBENGINE_CHROMIUM_FLAGS")
    if _user_flags and _user_flags != _we_read("webengine_flags_used.txt", ""):
        # 用户自己设的值（且不是我们上一轮写回去的那个）→ 尊重，不覆盖
        print("[启动] QTWEBENGINE_CHROMIUM_FLAGS 沿用用户值: %s" % _user_flags)
    else:
        os.environ["QTWEBENGINE_CHROMIUM_FLAGS"] = _want_flags
    try:
        _we_write("webengine_flags_used.txt", _want_flags)
    except Exception:
        pass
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
    #
    # ⚠️ 但 try 挡不住**原生崩溃**：个别机器上 Chromium 初始化会直接把进程干掉
    #   （2026-10-10 用户在另一台电脑上实测：日志停在"开始预热内嵌浏览器…"即闪退）。
    #   所以这里做三层防护：
    #     1) 预热前落崩溃标记（crash marker）+ 把 warmed_up 置 1；程序**稳定运行满 60 秒**
    #        才解除（Chromium 的 GPU/渲染子进程是异步起、异步崩的，warmup() 返回不代表安全）。
    #     2) 下次启动在文件顶部（QApplication 之前）核对这两个状态：标记还在 → 判定
    #        "死在预热里"，崩溃计数 +1 并自动跳过本次预热；连续 2 次则连内嵌浏览器都不再
    #        创建（地图页引导用「在浏览器中打开」），flags 也升到 --no-sandbox 档。
    #     3) 想手动强制跳过/恢复：设 PHONEHUB_NO_MAP_WARMUP=1 / =0。
    #   状态文件都在 ~/PhoneHub/data/（map_warmup.marker / webengine_crashes.txt /
    #   webengine_warmed_up.txt / webengine_flags_used.txt）。
    def _warmup_marker_path():
        return os.path.join(_webengine_state_dir(), "map_warmup.marker")

    def _warmup_allowed():
        """返回 (能不能预热, 原因)。环境变量优先级最高；其次是崩溃次数。"""
        env = os.environ.get("PHONEHUB_NO_MAP_WARMUP")
        if env == "1":
            return False, "PHONEHUB_NO_MAP_WARMUP=1（手动跳过）"
        if env == "0":
            return True, "PHONEHUB_NO_MAP_WARMUP=0（手动恢复）"
        if _we_crashes >= 2:
            return False, "本机内嵌浏览器已连续崩溃 %d 次，改用保守模式（地图请用「在浏览器中打开」；想重置请删 ~/PhoneHub/data/webengine_crashes.txt）" % _we_crashes
        try:
            if os.path.exists(_warmup_marker_path()):
                return False, "上次疑似崩在内嵌浏览器预热里，本次自动跳过"
        except Exception:
            pass
        return True, ""

    def _warmup_mark():
        try:
            mp = _warmup_marker_path()
            os.makedirs(os.path.dirname(mp), exist_ok=True)
            with open(mp, "w") as f:
                f.write("in-use")
        except Exception:
            pass

    def _warmup_clear():
        try:
            os.remove(_warmup_marker_path())
        except Exception:
            pass

    def _warmup_map():
        try:
            window.manager.log("[地图] 开始预热内嵌浏览器…")
        except Exception:
            pass
        # ⚠️ 先落崩溃标记再预热。标记由「稳定运行满 60 秒」那次回调统一解除
        # （见 _we_stabilized）：Chromium 子进程是异步起、异步崩的，warmup() 返回不代表安全。
        _warmup_mark()
        # 把"预热确实开始了"这个事实落盘：若进程随后死掉且没走到解除点，
        # 下次启动据此判定 Chromium 初始化崩了一次，升级降级措施。
        _we_write("webengine_warmed_up.txt", "1")
        try:
            window.location_map_page.warmup()
            try:
                window.manager.log("[地图] 预热调用返回")
            except Exception:
                pass
        except Exception as e:
            # Python 层异常（不是原生崩溃）→ 与 Chromium 无关，立刻解除标记，
            # 免得把一次普通的 profile 失败误判成"这台机器不能开预热"。
            _warmup_clear()
            try:
                window.manager.log(f"[地图] 预热失败（不影响使用）: {type(e).__name__}: {e}")
            except Exception:
                pass

    # 预热会拉起 QtWebEngine（Chromium）。个别机器上 Chromium 初始化会把整个进程带崩，
    # 排查/临时绕过：设环境变量 PHONEHUB_NO_MAP_WARMUP=1 即跳过预热（地图页照常能用，
    # 只是第一次点「移动路线图」要多等几秒）。
    # ⛔⛔ 默认**永不自动拉起 Chromium**（2026-10-10 二次修改）：
    #   第一版只关了"启动后预热"，但进「移动路线图」页的 showEvent 仍会自动创建
    #   QWebEngineView——那是同一条崩溃路径，所以问题依旧。现在两边都关死：
    #     · 这里不再调度任何预热；
    #     · location_map.showEvent 也不再自动加载（见该文件）。
    #   想看地图：点页面里的「在浏览器中打开」（外部浏览器，零风险），
    #   或主动点「加载内嵌地图」再试内嵌视图。
    #   想恢复旧的自动行为：设 PHONEHUB_MAP_EMBED=1（进页面即自动加载），
    #   并设 PHONEHUB_MAP_WARMUP=1（启动 3 秒后预热）。
    _env_on = os.environ.get("PHONEHUB_MAP_WARMUP") == "1"
    if _env_on:
        _can_warm, _why = _warmup_allowed()
        if not _can_warm and _why.startswith("上次"):
            pass   # 手动开了也仍然尊重"上次崩过"这一次跳过
        else:
            _can_warm, _why = True, ""
    else:
        _can_warm, _why = False, "默认不自动预热（要恢复请设 PHONEHUB_MAP_WARMUP=1）"
    if not _can_warm:
        try:
            window.manager.log("[地图] 跳过预热：%s" % _why)
        except Exception:
            pass
        # 跳过预热的几种情况都不能留下旧标记，否则下次会被误判成"又崩了一次"：
        #   · 「上次疑似崩在预热里」这条本来就以标记存在为前提 → 保持原样
        #   · 其余（连续崩溃 ≥2 / =1 手动跳过 / =0 手动恢复）都是"这次没跑预热" → 删标记。
        #     =1 的持续跳过靠环境变量本身保证，不依赖标记。
        if not _why.startswith("上次"):
            _warmup_clear()
    else:
        if _why == "":
            _warmup_clear()   # 正常启动：先清掉旧标记，若这次仍崩，下次会重新置上
        try:
            QTimer.singleShot(3000, _warmup_map)
        except Exception:
            pass

    # 稳定运行满 60 秒 → 认为这台机器没问题，清零崩溃计数与预热痕迹，
    # 让降级只是「临时绕路」而不是永久判定（之后若环境变化还会自动重试）。
    def _we_stabilized():
        try:
            _warmup_clear()   # 活过 60 秒 → Chromium 确实在本机正常工作，解除崩溃标记
            if _we_crashes:
                _we_write("webengine_crashes.txt", 0)
                window.manager.log("[地图] 运行已稳定 60 秒，WebEngine 崩溃计数清零")
            _we_write("webengine_warmed_up.txt", "0")
        except Exception:
            pass
    try:
        QTimer.singleShot(60000, _we_stabilized)
    except Exception:
        pass

    # ⚠️ QtWebEngine（Chromium）在**部分机器**上初始化会把整个进程原生崩掉
    #   （try/except 拦不住；2026-10-10 用户在另一台电脑上实测：日志停在
    #    「开始预热内嵌浏览器…」约 3 秒后闪退）。最常见成因是 Chromium 的沙箱 /
    #    GPU 子进程在那台机器的安全软件、受限账户或精简系统上调不通。
    #   降级按「崩溃次数」逐级自动完成，用户无需配置（状态文件都在 ~/PhoneHub/data/）：
    #     第 1 次崩 → 下次 flags 升到 --no-sandbox 档 + 跳过一次预热试探
    #     第 2 次崩 → 下次彻底跳过预热与内嵌视图（地图页退回「在浏览器中打开」）
    #     稳定运行满 60 秒 → 计数清零，之后还会自动重试（见 _we_stabilized）
    #（_we_crashes / helper 在文件顶部 QApplication 之前已定义——flags 必须在那时生效）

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
