"""PhoneHub — 主题工具（新主题层：复刻本机 tkinter/ttk）。

原来这里负责把主题同步给 qfluentwidgets；现在整套外观由 `ui/palette.py` 的全局 QSS 负责，
本模块只保留「页面还在用的那些函数」，签名不变：
    get_theme / _c / set_theme / set_item_text_color
    apply_dark_title_bar / dark_dialog_style / dark_msg_box
    page_title_style 等文本样式函数
"""
import ctypes
import ctypes.wintypes
import os

from ui import palette

_SETTINGS_DIR = os.path.join(os.path.expanduser("~"), "PhoneHub", "data")
_THEME_FILE = os.path.join(_SETTINGS_DIR, "theme.json")


def get_theme():
    """'light' / 'dark'（首次调用从 theme.json 读，默认 light）。"""
    return palette.current_name()


def set_theme(theme):
    """切主题：落盘 + 重刷全局 QSS + 图标重新上色 + 强制所有窗口重绘。"""
    palette.set_palette(theme, save=True)
    try:
        from ui import icons
        icons.refresh_all()          # 图标是按主题色画出来的，必须跟着重刷
    except Exception:
        pass
    try:
        from PyQt5.QtWidgets import QApplication, QWidget
        app = QApplication.instance()
        if app is not None:
            palette.apply(app)
            for w in app.topLevelWidgets():
                try:
                    # 子控件也要 unpolish/polish：全局 QSS 换了，但已经 polish 过的控件
                    # 不会自己重算；只刷顶层会出现「一半新主题一半旧主题」。
                    for c in [w] + w.findChildren(QWidget):
                        c.style().unpolish(c)
                        c.style().polish(c)
                        c.update()
                    # 再强制同步重绘一次，避免个别平台/驱动下只排队不刷新
                    w.repaint()
                    # 系统标题栏不吃 QSS，必须逐个窗口重设 DWM 暗色属性
                    apply_dark_title_bar(w)
                except Exception:
                    pass
    except Exception:
        pass


def _c():
    """当前调色板（含旧键名别名：bg/surface/border/accent/success/warning/error…）。"""
    return palette.current()


# ─── Windows 标题栏 / 窗口边框：跟随主题 ──────────────────────────────
def _get_hwnd(widget):
    try:
        return int(widget.winId())
    except Exception:
        return None


def _dwm_set(hwnd, attr, value):
    """DwmSetWindowAttribute 包装。返回 True 表示系统认了这个属性。"""
    try:
        hr = ctypes.windll.dwmapi.DwmSetWindowAttribute(
            hwnd, attr, ctypes.byref(ctypes.c_int(value)), ctypes.sizeof(ctypes.c_int))
        return hr == 0
    except Exception:
        return False


def _force_repaint_frame(hwnd):
    """只改属性标题栏不会立刻重绘，缩 1px 再还原逼系统重画非客户区。"""
    try:
        user32 = ctypes.windll.user32
        rect = ctypes.wintypes.RECT()
        if user32.GetWindowRect(hwnd, ctypes.byref(rect)):
            w, h = rect.right - rect.left, rect.bottom - rect.top
            SWP_NOMOVE, SWP_NOZORDER, SWP_NOACTIVATE = 0x0002, 0x0004, 0x0010
            flags = SWP_NOMOVE | SWP_NOZORDER | SWP_NOACTIVATE
            user32.SetWindowPos(hwnd, 0, 0, 0, w, h - 1, flags)
            user32.SetWindowPos(hwnd, 0, 0, 0, w, h, flags)
    except Exception:
        pass


def apply_dark_title_bar(widget):
    """按当前主题设置标题栏明暗 + 窗口边框色（函数名保留，供旧代码继续调用）。

    ⚠️ 这里的明暗**不能**再写 `get_theme() == 'dark'`：主题键是 `ttk-dark` 等 10 套，
    那个判断恒为假 → 深色主题下标题栏始终是白底黑字。统一走 `palette.is_dark()`
    （按窗口底色亮度算），新增深色主题自动生效。
    """
    hwnd = _get_hwnd(widget)
    if hwnd is None:
        return
    dark = palette.is_dark()

    # ① 非客户区明暗：DWMWA_USE_IMMERSIVE_DARK_MODE。20 = 1809+，19 = 1803。
    #    旧写法「成功就 break」在这里不成立 —— DwmSetWindowAttribute 对不存在的属性
    #    也可能返回 0，所以两个都发一遍，谁生效算谁。
    for attr in (20, 19):
        _dwm_set(hwnd, attr, 1 if dark else 0)

    # ② 窗口边框：DWM 默认画系统强调色（Win10 蓝 / Win11 跟随设置），
    #    跟应用配色完全对不上。要跟主题一致就得显式给 DWMWA_BORDER_COLOR；
    #    浅色时给 DWMWA_COLOR_DEFAULT 交回系统默认。
    #    34 = Win10 2004+，33 = 更早。
    border = _dwm_border_color()
    if border is not None:
        for attr in (34, 33):
            _dwm_set(hwnd, attr, border)

    _force_repaint_frame(hwnd)


def _dwm_border_color():
    """把主题边框色转成 DWM 用的 COLORREF（BGR + 0x00RRGGBB）。深色给边框色，浅色交回默认。"""
    DWMWA_COLOR_DEFAULT = 0xFFFFFFFF
    try:
        c = palette.current()
        if not palette.is_dark(c):
            return DWMWA_COLOR_DEFAULT
        h = c['frame_border'].lstrip('#')
        r, g, b = int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16)
        return (b << 16) | (g << 8) | r
    except Exception:
        return None


# ─── 应用图标（标题栏 / 任务栏 / Alt-Tab）──────────────────────────────
# ⚠️ 2026-10-19：全工程原来**没有任何一处 setWindowIcon** —— Windows 于是给每个
#    窗口画 Qt 的默认图标（用户反馈的"默认图标"就是这个）。
#    图标文件 desktop/icon.ico 由 _make_icon.py 从 icon.png 生成，
#    内含 16/24/32/48/64/128/256 全套尺寸（原来只有 16×16，任务栏会被拉糊）。
_ICON_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "icon.ico")
_app_icon = None


def app_icon():
    """PhoneHub 的 QIcon（desktop/icon.ico）。读不到就返回空 QIcon，绝不抛。"""
    global _app_icon
    if _app_icon is None:
        try:
            from PyQt5.QtGui import QIcon
            _app_icon = QIcon(_ICON_PATH) if os.path.exists(_ICON_PATH) else QIcon()
        except Exception:
            try:
                from PyQt5.QtGui import QIcon
                _app_icon = QIcon()
            except Exception:
                return None
    return _app_icon


def apply_app_icon(widget):
    """给窗口设标题栏/任务栏图标（幂等，失败静默）。

    QApplication 上设一次就能覆盖同进程内**之后创建**的所有窗口；
    这个函数是给"独立进程的窗口"（「手机屏幕」窗口）和"想早点定下来"的窗口用的。
    """
    try:
        ic = app_icon()
        if ic is not None and not ic.isNull():
            widget.setWindowIcon(ic)
    except Exception:
        pass


def set_windows_app_id(app_id="PhoneHub.Desktop"):
    """把本进程登记成 PhoneHub，让任务栏按 PhoneHub 分组/取图标。

    ⚠️ 不调这个的话，Windows 任务栏会把窗口归到 python.exe 名下 ——
       即使 setWindowIcon 设了图标，任务栏"固定到任务栏"的图标与分组仍是 Python 的。
    """
    try:
        ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID(app_id)
    except Exception:
        pass


# ─── 弹窗：全局 QSS 已经管了，这里返回空串，避免用旧配色把样式覆盖回去 ───
def dark_dialog_style():
    return ""


def dark_msg_box(parent, icon, title, text, buttons=None):
    """兼容旧调用的消息框（样式走全局 QSS）。"""
    from PyQt5.QtWidgets import QMessageBox
    if buttons is None:
        buttons = QMessageBox.Ok
    msg = QMessageBox(parent)
    msg.setIcon(icon)
    msg.setWindowTitle(title)
    msg.setText(text)
    msg.setStandardButtons(buttons)
    try:
        apply_dark_title_bar(msg)
    except Exception:
        pass
    return msg.exec_()


def set_item_text_color(item, column=-1):
    """**空操作**（保留签名，7 个页面在调）。

    原来这里给每个列表项**在创建那一刻**写死当时的主题文字色 —— 于是切到深色后，
    已存在的项还是旧主题的黑色文字，压在深色列表上完全看不见
    （用户报的「列表框里的文字不兼容深色」就是这个）。
    现在列表/树的文字颜色统一由全局 QSS 的 QListWidget / QTreeWidget 的 color 负责，
    切主题会跟着变，这里不需要再做任何事。
    """
    return


# ─── 文本样式函数（页面用 setStyleSheet 调它们，尺寸按 ttk 的 9pt 基准重定）──
def page_title_style():
    return "font-size: 16px; font-weight: 600;"


def section_title_style():
    return "font-size: 13px; font-weight: 600;"


def subtitle_style():
    return "font-size: 12px; color: %s;" % _c()['text_secondary']


def body_style():
    return "font-size: 12px;"


def caption_style():
    return "font-size: 11px; color: %s;" % _c()['text_secondary']


def accent_text_style():
    return "font-size: 12px; color: %s; font-weight: 500;" % _c()['accent']


def success_text_style():
    return "font-size: 12px; color: %s;" % _c()['success']


def error_text_style():
    return "font-size: 12px; color: %s;" % _c()['error']


def stat_value_style():
    return "font-size: 20px; font-weight: 600; color: %s;" % _c()['accent']


# 旧代码里的空操作（保留签名）
def set_card_style(frame):
    pass


def set_card_style_no_shadow(frame):
    pass


def set_surface_style(frame):
    pass


def add_shadow(widget, **kwargs):
    pass


def WIN10_BUTTON_STYLE():
    return ""


def WIN10_PRIMARY_BUTTON_STYLE():
    return ""


def SIDEBAR_BUTTON_STYLE():
    return ""


def MAIN_WINDOW_STYLE():
    return ""
