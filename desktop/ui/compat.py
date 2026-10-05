"""适配层：用 **原生 Qt 控件**顶替 qfluentwidgets，但保持同名导出。

页面文件只需要把
    from qfluentwidgets import (PushButton, BodyLabel, ...)
改成
    from ui.compat import (PushButton, BodyLabel, ...)
主体代码一行都不用动。

FluentIcon 仍然取自 qfluentwidgets —— 只用到它的**图标引擎**（不碰任何控件），
所以外观和渲染开销都已经和它无关；将来要彻底删掉这个依赖，只需把这里换成自带的图标源。
"""
from PyQt5.QtWidgets import QMainWindow, QStackedWidget

# ---- 图标：经 ui/icon_source 统一导入（那里顺便屏蔽了它的启动广告）----
from .icon_source import FluentIcon  # noqa: F401

from . import palette
from .widgets import (  # noqa: F401
    BodyLabel, CaptionLabel, CardWidget, CheckBox, ComboBox, FlowLayout, HeaderCardWidget,
    IconWidget, IndeterminateProgressBar, InfoBar, InfoBarPosition, LineEdit, ListWidget,
    PasswordLineEdit, PlainTextEdit, PrimaryPushButton, ProgressBar, PushButton, RadioButton,
    ScrollArea, SearchLineEdit, Separator, SimpleCardWidget, SmoothScrollArea, SpinBox,
    StrongBodyLabel, SubtitleLabel, TabBar, TableWidget, TextEdit, TitleLabel, ToggleButton,
    ToolButton, TransparentToolButton, TreeWidget, setFont,
)

# ============================== 主题相关 ==============================


class Theme:
    """兼容 qfluentwidgets 的 Theme 枚举。"""

    LIGHT = 'light'
    DARK = 'dark'
    AUTO = 'light'


class _QConfig:
    """兼容 qconfig.theme 的读写。"""

    def __init__(self):
        self._theme = None

    @property
    def theme(self):
        return Theme.DARK if palette.is_dark() else Theme.LIGHT

    @theme.setter
    def theme(self, value):
        self._theme = value
        palette.set_palette('dark' if value == Theme.DARK else 'light', save=False)


qconfig = _QConfig()


def setTheme(theme):
    """切到指定主题（并落盘到 theme.json）。"""
    palette.set_palette('dark' if theme == Theme.DARK else 'light')


def setThemeColor(color, save=True):
    """强调色定制功能已移除（2026-10-04 前的决定），保留空实现避免调用方报错。"""
    return None


def isDarkTheme():
    # 按调色板亮度判断，不是比主题键名 —— 见 palette.is_dark() 的说明。
    return palette.is_dark()


# ============================== 窗口壳 / 栈容器 ==============================
class NavigationItemPosition:
    """兼容 qfluentwidgets 的导航位置枚举。"""

    TOP = 'top'
    SCROLL = 'scroll'
    BOTTOM = 'bottom'


# 真正的窗口壳在 ui/window_shell.py；这里给个别名兜住直接 import FluentWindow 的地方
class FluentWindow(QMainWindow):
    pass


# 切页过渡：项目自己的 page_transition.py 已改成纯位移实现，这里只是兜底
TransitionStackedWidget = QStackedWidget
