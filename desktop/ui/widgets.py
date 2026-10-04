"""原生 Qt 版的「同名组件」，用来顶替 qfluentwidgets 的控件。

设计要点：
- **类名/方法名与 qfluentwidgets 保持一致**，所以页面文件只需要把
  `from qfluentwidgets import ...` 改成 `from ui.compat import ...`，主体代码一行不用动。
- 构造参数用宽松解析：`PushButton("文字")`、`PushButton(FIF.ICON, "文字")`、
  `PushButton("文字", parent)` 都能吃（qfluentwidgets 的签名很随意，照抄它的调用习惯）。
- `setIcon(FluentIcon.X)` 自动转成 QIcon。
- 外观全部由 `ui/palette.py` 的全局 QSS 负责，这里只负责「挂对 objectName」。
"""
from PyQt5.QtCore import QPoint, QRect, QSize, Qt, QTimer
from PyQt5.QtGui import QFont, QIcon, QPainter, QPixmap
from PyQt5.QtWidgets import (QCheckBox, QComboBox, QFrame, QHBoxLayout, QLabel,
                             QLayout, QLineEdit, QListWidget, QProgressBar,
                             QPushButton, QRadioButton, QScrollArea, QSizePolicy,
                             QSpinBox, QTabBar, QTableWidget, QTextEdit,
                             QToolButton, QTreeWidget, QVBoxLayout, QWidget,
                             QWidgetItem)

from . import palette

# ============================== 图标与参数解析 ==============================
try:
    from .icon_source import FluentIcon as _FluentIcon        # 图标源（只用到它的图标引擎）
except Exception:                                             # pragma: no cover
    _FluentIcon = None


def _icon_of(obj):
    """FluentIcon / QIcon / None → QIcon 或 None。"""
    if obj is None:
        return None
    if isinstance(obj, QIcon):
        return obj
    fn = getattr(obj, 'icon', None)
    if callable(fn):
        try:
            ic = fn()
            if isinstance(ic, QIcon):
                return ic
        except Exception:
            pass
    if isinstance(obj, str):
        return QIcon(obj)
    return None


def _is_icon_like(obj):
    if isinstance(obj, QIcon):
        return True
    if _FluentIcon is not None and isinstance(obj, _FluentIcon):
        return True
    return False


def _split(args):
    """从任意参数序列里挑出 (icon, text, parent)。"""
    icon = text = parent = None
    for a in args:
        if isinstance(a, QWidget):
            parent = a
        elif isinstance(a, str):
            if text is None:
                text = a
        elif _is_icon_like(a):
            if icon is None:
                icon = a
    return icon, text, parent


def setFont(widget, fontSize=14, weight=None):
    """与 qfluentwidgets 同签名（**fontSize 是像素**，weight 是 QFont.Weight）。"""
    if isinstance(fontSize, QFont):
        widget.setFont(fontSize)
        return
    f = widget.font()
    f.setFamily('Microsoft YaHei UI')
    try:
        f.setPixelSize(int(fontSize))
    except Exception:
        pass
    if weight is not None:
        try:
            f.setWeight(weight)
        except Exception:
            pass
    widget.setFont(f)


# ============================== 文本 ==============================
class _BaseLabel(QLabel):
    def __init__(self, *args, **kw):
        _i, text, parent = _split(args)
        super().__init__(text or '', parent if parent is not None else kw.get('parent'))


class TitleLabel(_BaseLabel):
    def __init__(self, *args, **kw):
        super().__init__(*args, **kw)
        self.setObjectName('h1')


class SubtitleLabel(_BaseLabel):
    def __init__(self, *args, **kw):
        super().__init__(*args, **kw)
        self.setObjectName('h2')


class BodyLabel(_BaseLabel):
    pass


class CaptionLabel(_BaseLabel):
    def __init__(self, *args, **kw):
        super().__init__(*args, **kw)
        self.setObjectName('cap')


class StrongBodyLabel(_BaseLabel):
    def __init__(self, *args, **kw):
        super().__init__(*args, **kw)
        f = self.font()
        f.setBold(True)
        self.setFont(f)


class IconWidget(QLabel):
    """只显示一个图标的小控件（图标按当前主题上色）。"""

    def __init__(self, icon=None, parent=None, **kw):
        super().__init__(parent)
        self._src = None
        if icon is not None:
            from . import icons
            icons.register(self, icon)      # 登记后切主题会自动重刷

    def setIcon(self, icon):
        from . import icons
        self._src = icon
        ic = icons.themed(icon, icons.DEFAULT_SIZE)
        if not ic.isNull():
            self.setPixmap(ic.pixmap(QSize(icons.DEFAULT_SIZE, icons.DEFAULT_SIZE)))


# ============================== 按钮 ==============================
class _IconButton:
    """混入：让 setIcon 能吃 FluentIcon，并**按当前主题上色**。

    注意 `super().setIcon()` 在 MRO 里落到 QPushButton/QToolButton 的 C++ 实现，
    不会回到这里，所以不会递归。
    """

    def setIcon(self, icon):
        from . import icons
        super().setIcon(icons.themed(icon, icons.DEFAULT_SIZE))
        icons.track(self, icon)


class PushButton(_IconButton, QPushButton):
    def __init__(self, *args, **kw):
        icon, text, parent = _split(args)
        super().__init__(text or '', parent if parent is not None else kw.get('parent'))
        if icon is not None:
            self.setIcon(icon)


class PrimaryPushButton(PushButton):
    def __init__(self, *args, **kw):
        super().__init__(*args, **kw)
        self.setObjectName('primary')


class ToolButton(_IconButton, QToolButton):
    def __init__(self, *args, **kw):
        icon, text, parent = _split(args)
        super().__init__(parent if parent is not None else kw.get('parent'))
        if icon is not None:
            self.setIcon(icon)
        if text:
            self.setText(text)
        self.setAutoRaise(True)


class TransparentToolButton(ToolButton):
    pass


class ToggleButton(PushButton):
    def __init__(self, *args, **kw):
        super().__init__(*args, **kw)
        self.setCheckable(True)


# ============================== 输入 ==============================
class LineEdit(QLineEdit):
    def __init__(self, *args, **kw):
        _i, text, parent = _split(args)
        super().__init__(text or '', parent if parent is not None else kw.get('parent'))


class PasswordLineEdit(LineEdit):
    def __init__(self, *args, **kw):
        super().__init__(*args, **kw)
        self.setEchoMode(QLineEdit.Password)


class SearchLineEdit(LineEdit):
    def __init__(self, *args, **kw):
        super().__init__(*args, **kw)
        self.setClearButtonEnabled(True)


class TextEdit(QTextEdit):
    def __init__(self, *args, **kw):
        _i, text, parent = _split(args)
        super().__init__(text or '', parent if parent is not None else kw.get('parent'))


class PlainTextEdit(TextEdit):
    pass


class ComboBox(QComboBox):
    def __init__(self, *args, **kw):
        _i, text, parent = _split(args)
        super().__init__(parent if parent is not None else kw.get('parent'))


class CheckBox(QCheckBox):
    def __init__(self, *args, **kw):
        _i, text, parent = _split(args)
        super().__init__(text or '', parent if parent is not None else kw.get('parent'))


class RadioButton(QRadioButton):
    def __init__(self, *args, **kw):
        _i, text, parent = _split(args)
        super().__init__(text or '', parent if parent is not None else kw.get('parent'))


class SpinBox(QSpinBox):
    def __init__(self, *args, **kw):
        _i, _t, parent = _split(args)
        super().__init__(parent if parent is not None else kw.get('parent'))


# ============================== 列表 / 表格 / 树 / 标签条 ==============================
class ListWidget(QListWidget):
    def __init__(self, parent=None, **kw):
        super().__init__(parent)


class TableWidget(QTableWidget):
    def __init__(self, *args, **kw):
        parent = None
        for a in args:
            if isinstance(a, QWidget):
                parent = a
        super().__init__(parent)


class TreeWidget(QTreeWidget):
    def __init__(self, parent=None, **kw):
        super().__init__(parent)


class TabBar(QTabBar):
    """qfluentwidgets 的 TabBar 用 (routeKey, text) 两参；这里映射到 Qt 的 addTab(text)。"""

    def __init__(self, parent=None, **kw):
        super().__init__(parent)
        self._keys = []
        self.setDrawBase(False)
        self.setExpanding(False)

    def addTab(self, routeKey, text, icon=None, onClick=None):
        ic = _icon_of(icon)
        idx = super().addTab(text) if ic is None else super().addTab(ic, text)
        self._keys.append(routeKey)
        if callable(onClick):
            self.tabBarClicked.connect(lambda i, cb=onClick, k=routeKey: cb(k) if i == idx else None)
        return idx

    def keyAt(self, index):
        try:
            return self._keys[index]
        except Exception:
            return None


class ProgressBar(QProgressBar):
    def __init__(self, parent=None, **kw):
        super().__init__(parent)


class IndeterminateProgressBar(ProgressBar):
    def __init__(self, parent=None, **kw):
        super().__init__(parent)
        self.setRange(0, 0)


# ============================== 容器 ==============================
class SmoothScrollArea(QScrollArea):
    def __init__(self, parent=None, **kw):
        super().__init__(parent)
        self.setWidgetResizable(True)
        self.setFrameShape(QFrame.NoFrame)
        self.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)


class ScrollArea(SmoothScrollArea):
    pass


class CardWidget(QFrame):
    def __init__(self, parent=None, **kw):
        super().__init__(parent)
        self.setObjectName('card')


class SimpleCardWidget(CardWidget):
    pass


class HeaderCardWidget(CardWidget):
    pass


class Separator(QFrame):
    def __init__(self, parent=None):
        super().__init__(parent)
        self.setObjectName('sep')
        self.setFixedHeight(1)


# ============================== FlowLayout ==============================
class FlowLayout(QLayout):
    """按行高自动换行的流式布局（照 qfluentwidgets 的同一算法实现）。"""

    def __init__(self, parent=None, needAni=False, isTight=False, **kw):
        super().__init__(parent)
        self._items = []
        self._h_space = 6
        self._v_space = 6

    def addItem(self, item):
        self._items.append(item)

    def count(self):
        return len(self._items)

    def itemAt(self, index):
        return self._items[index] if 0 <= index < len(self._items) else None

    def takeAt(self, index):
        return self._items.pop(index) if 0 <= index < len(self._items) else None

    def expandingDirections(self):
        return Qt.Orientations(0)

    def hasHeightForWidth(self):
        return True

    def heightForWidth(self, width):
        return self._do_layout(QRect(0, 0, width, 0), True)

    def setGeometry(self, rect):
        super().setGeometry(rect)
        self._do_layout(rect, False)

    def sizeHint(self):
        return self.minimumSize()

    def minimumSize(self):
        size = QSize()
        for it in self._items:
            size = size.expandedTo(it.minimumSize())
        m = self.contentsMargins()
        return size + QSize(m.left() + m.right(), m.top() + m.bottom())

    def _do_layout(self, rect, test_only):
        m = self.contentsMargins()
        eff = rect.adjusted(m.left(), m.top(), -m.right(), -m.bottom())
        x, y, line_h = eff.x(), eff.y(), 0
        for it in self._items:
            w = it.widget()
            if w is not None and w.isHidden():
                continue
            hint = it.sizeHint()
            nx = x + hint.width() + self._h_space
            if nx - self._h_space > eff.right() and line_h > 0:
                x = eff.x()
                y = y + line_h + self._v_space
                nx = x + hint.width() + self._h_space
                line_h = 0
            if not test_only:
                it.setGeometry(QRect(QPoint(x, y), hint))
            x = nx
            line_h = max(line_h, hint.height())
        return y + line_h - rect.y() + m.bottom()


# ============================== InfoBar（提示条）==============================
class InfoBarPosition:
    TOP_LEFT = 0
    TOP_RIGHT = 1
    BOTTOM_LEFT = 2
    BOTTOM_RIGHT = 3
    TOP = 4
    BOTTOM = 5


class InfoBar(QFrame):
    """浮动提示条。`InfoBar.success(title, content, parent=..., duration=..., position=...)`"""

    _live = {}          # parent -> [InfoBar,...]，用于堆叠

    def __init__(self, kind='info', title='', content='', parent=None,
                 duration=3000, position=InfoBarPosition.TOP_RIGHT, isClosable=True, **_kw):
        super().__init__(parent)
        self.setObjectName({'info': 'info', 'success': 'ok', 'warning': 'warn', 'error': 'err'}[kind])
        self._duration = duration
        self._position = position
        self._closed = False

        lay = QHBoxLayout(self)
        lay.setContentsMargins(10, 7, 6, 7)
        lay.setSpacing(8)
        box = QVBoxLayout()
        box.setContentsMargins(0, 0, 0, 0)
        box.setSpacing(1)
        if title:
            t = QLabel(str(title))
            t.setObjectName('h3')
            t.setWordWrap(True)
            box.addWidget(t)
        if content:
            c = QLabel(str(content))
            c.setWordWrap(True)
            box.addWidget(c)
        lay.addLayout(box, 1)
        if isClosable:
            btn = QPushButton('✕')
            btn.setObjectName('flat')
            btn.setFixedSize(20, 20)
            btn.clicked.connect(self.close_bar)
            lay.addWidget(btn, 0, Qt.AlignTop)

        self.setFixedWidth(360)
        self.adjustSize()
        self.setAttribute(Qt.WA_StyledBackground, True)

    # ---- 静态工厂（与 qfluentwidgets 同签名）----
    @classmethod
    def success(cls, title='', content='', **kw):
        return cls._make('success', title, content, **kw)

    @classmethod
    def info(cls, title='', content='', **kw):
        return cls._make('info', title, content, **kw)

    @classmethod
    def warning(cls, title='', content='', **kw):
        return cls._make('warning', title, content, **kw)

    @classmethod
    def error(cls, title='', content='', **kw):
        return cls._make('error', title, content, **kw)

    @classmethod
    def _make(cls, kind, title, content, **kw):
        parent = kw.get('parent')
        bar = cls(kind, title, content, **kw)
        try:
            bar.show_bar(parent)
        except Exception:
            pass
        return bar

    # ---- 显示 / 关闭 ----
    def show_bar(self, parent=None):
        host = parent if isinstance(parent, QWidget) else self.parentWidget()
        if host is None:
            return
        self.setParent(host)
        stack = InfoBar._live.setdefault(host, [])
        stack.append(self)
        self._reposition()
        self.show()
        self.raise_()
        if self._duration and self._duration > 0:
            QTimer.singleShot(self._duration, self.close_bar)

    def _reposition(self):
        host = self.parentWidget()
        if host is None:
            return
        stack = [b for b in InfoBar._live.get(host, []) if b is not self and b.isVisible()]
        m = 12
        y_off = m + sum(b.height() + 8 for b in stack)
        w = min(self.width(), max(200, host.width() - 2 * m))
        self.setFixedWidth(w)
        if self._position in (InfoBarPosition.TOP_RIGHT, InfoBarPosition.BOTTOM_RIGHT):
            x = host.width() - w - m
        elif self._position in (InfoBarPosition.TOP_LEFT, InfoBarPosition.BOTTOM_LEFT):
            x = m
        else:
            x = (host.width() - w) // 2
        if self._position in (InfoBarPosition.BOTTOM_LEFT, InfoBarPosition.BOTTOM_RIGHT,
                              InfoBarPosition.BOTTOM):
            y = host.height() - self.height() - y_off
        else:
            y = y_off
        self.move(max(0, x), max(0, y))

    def close_bar(self):
        if self._closed:
            return
        self._closed = True
        host = self.parentWidget()
        if host is not None:
            stack = InfoBar._live.get(host, [])
            if self in stack:
                stack.remove(self)
            for b in stack:
                try:
                    b._reposition()
                except Exception:
                    pass
        self.hide()
        self.deleteLater()
