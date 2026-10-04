"""PhoneHub — 主题工具（新主题层：复刻本机 tkinter/ttk）。

原来这里负责把主题同步给 qfluentwidgets；现在整套外观由 `ui/palette.py` 的全局 QSS 负责，
本模块只保留「页面还在用的那些函数」，签名不变：
    get_theme / _c / set_theme / set_item_text_color
    apply_dark_title_bar / dark_dialog_style / dark_msg_box
    page_title_style 等文本样式函数
"""
import ctypes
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
                except Exception:
                    pass
    except Exception:
        pass


def _c():
    """当前调色板（含旧键名别名：bg/surface/border/accent/success/warning/error…）。"""
    return palette.current()


# ─── Windows 标题栏：跟随主题（浅色主题必须是浅色标题栏）─────────────────
def _get_hwnd(widget):
    try:
        return int(widget.winId())
    except Exception:
        return None


def apply_dark_title_bar(widget):
    """按当前主题设置标题栏明暗（函数名保留，供旧代码继续调用）。"""
    hwnd = _get_hwnd(widget)
    if hwnd is None:
        return
    is_dark = 1 if get_theme() == "dark" else 0
    for attr in (20, 19):          # DWMWA_USE_IMMERSIVE_DARK_MODE（新/旧编号）
        try:
            ctypes.windll.dwmapi.DwmSetWindowAttribute(
                hwnd, attr, ctypes.byref(ctypes.c_int(is_dark)), ctypes.sizeof(ctypes.c_int))
            return
        except Exception:
            continue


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
