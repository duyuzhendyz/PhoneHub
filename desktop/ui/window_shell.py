"""窗口壳：QMainWindow + 自建侧栏导航 + 原生标题栏 + QStackedWidget。

替代 qfluentwidgets 的 FluentWindow。**不再自绘标题栏** —— 用系统原生标题栏：
既省一大块绘制开销，也正好是 ttk 程序的样子。

对外保持原来的调用习惯（main_window.py 只改继承的基类）：
    win.addSubInterface(page, icon, title, NavigationItemPosition.BOTTOM)
    win.switchTo(page)
    win.stackedWidget            # QStackedWidget（settings.py 会遍历它找 refresh_theme）
"""
from PyQt5.QtCore import QSize, Qt, pyqtSignal
from PyQt5.QtWidgets import (QApplication, QButtonGroup, QFrame, QHBoxLayout, QLabel,
                             QMainWindow, QPushButton, QScrollArea, QSizePolicy,
                             QVBoxLayout, QWidget)

from . import palette
from .compat import NavigationItemPosition
from .transitions import SlideStackedWidget


class NavButton(QPushButton):
    """侧栏条目：图标 + 文字，左对齐，可选中。"""

    def __init__(self, icon, text, parent=None):
        super().__init__(text, parent)
        self.setObjectName('navItem')
        self.setCheckable(True)
        self.setAutoExclusive(False)
        self.setCursor(Qt.PointingHandCursor)
        # 需求：左侧选择时不要出现「虚线围成的框」。
        # 那是 Qt 在有键盘焦点时自绘的 focus rect —— 鼠标点一下就留下，看着像选中样式坏了。
        # 根因是按钮拿到了焦点。这里直接不让它抢焦点（NoFocus）：鼠标点击不再留框。
        # ⚠️ 仍保留 StrongFocus 之外的可访问性：侧栏用鼠标/触摸操作，键盘用户走 Tab 到
        #    内容区控件，导航项本身不需要单独的 Tab 停留点。
        # 与 palette.py 里 `QPushButton#navItem:focus` 那条是双保险（QSS 在某些
        # Windows 主题下盖不住自绘的 focus rect）。
        self.setFocusPolicy(Qt.NoFocus)
        if icon is not None:
            from . import icons
            icons.register(self, icon)      # 按主题上色 + 登记（切主题自动重刷）
            self.setIconSize(QSize(16, 16))
        self.setSizePolicy(QSizePolicy.Preferred, QSizePolicy.Fixed)


class PhoneHubWindow(QMainWindow):
    pageChanged = pyqtSignal(int)

    def __init__(self, title='PhoneHub', parent=None):
        super().__init__(parent)
        self.setWindowTitle(title)
        # 标题栏/任务栏图标（QApplication 上设过就会继承；这里显式再来一次，
        # 免得本窗口在 setWindowIcon 之前就被构造出来 —— 见 styles.apply_app_icon）
        try:
            from styles import apply_app_icon
            apply_app_icon(self)
        except Exception:
            pass

        # 全局样式：设在 QApplication 上，这样弹窗/菜单/提示也一起生效
        app = QApplication.instance()
        if app is not None:
            palette.apply(app)

        central = QWidget()
        self.setCentralWidget(central)
        root = QHBoxLayout(central)
        root.setContentsMargins(0, 0, 0, 0)
        root.setSpacing(0)

        # ---------------- 侧栏 ----------------
        self._nav_panel = QWidget()
        self._nav_panel.setObjectName('navPanel')
        self._nav_panel.setFixedWidth(168)
        nav_v = QVBoxLayout(self._nav_panel)
        nav_v.setContentsMargins(0, 6, 0, 6)
        nav_v.setSpacing(0)

        self._nav_scroll = QScrollArea()
        self._nav_scroll.setWidgetResizable(True)
        self._nav_scroll.setFrameShape(QFrame.NoFrame)
        self._nav_scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        self._nav_host = QWidget()
        self._nav_layout = QVBoxLayout(self._nav_host)
        self._nav_layout.setContentsMargins(0, 0, 0, 0)
        self._nav_layout.setSpacing(0)
        self._nav_layout.addStretch()
        self._nav_scroll.setWidget(self._nav_host)
        nav_v.addWidget(self._nav_scroll, 1)

        # 侧栏底部：连接状态（原来 _create_status_widget 建了却没挂到界面上）
        self._nav_footer = QWidget()
        foot = QVBoxLayout(self._nav_footer)
        foot.setContentsMargins(10, 4, 10, 2)
        foot.setSpacing(2)
        nav_v.addWidget(self._nav_footer, 0)

        root.addWidget(self._nav_panel, 0)

        # ---------------- 页面栈（带轻量位移过渡，见 ui/transitions.py）----------------
        self.stackedWidget = SlideStackedWidget()
        root.addWidget(self.stackedWidget, 1)

        self._nav_group = QButtonGroup(self)
        self._nav_group.setExclusive(True)
        self._buttons = []          # [(button, widget)]
        self._bottom_buttons = []
        self.stackedWidget.currentChanged.connect(self.pageChanged.emit)

    # ============================== 对外 API ==============================
    def addSubInterface(self, widget, icon, text, position=NavigationItemPosition.SCROLL):
        """加一个页面 + 侧栏条目。position=BOTTOM 的条目排在侧栏末尾。"""
        widget.setObjectName(text)
        self.stackedWidget.addWidget(widget)
        btn = NavButton(icon, text, self._nav_host)
        btn.clicked.connect(lambda _c=False, w=widget: self.switchTo(w))
        self._nav_group.addButton(btn)

        if position == NavigationItemPosition.BOTTOM:
            self._bottom_buttons.append((btn, widget))
            self._nav_layout.insertWidget(self._nav_layout.count() - 1, btn)
        else:
            self._buttons.append((btn, widget))
            # 插到 stretch 之前
            self._nav_layout.insertWidget(self._nav_layout.count() - 1, btn)
        return btn

    def switchTo(self, widget):
        if widget is None:
            return
        self.stackedWidget.setCurrentWidget(widget)
        self._sync_buttons(widget)

    def currentWidget(self):
        return self.stackedWidget.currentWidget()

    def navFooterLayout(self):
        """侧栏底部布局，供外部塞状态标签。"""
        return self._nav_footer.layout()

    # ============================== 内部 ==============================
    def _sync_buttons(self, widget):
        for btn, w in self._buttons + self._bottom_buttons:
            btn.setChecked(w is widget)

    def set_status_widget(self, *widgets):
        lay = self._nav_footer.layout()
        for w in widgets:
            if w is not None:
                lay.addWidget(w)

    # 主题切换时重刷样式
    def refresh_style(self):
        app = QApplication.instance()
        if app is not None:
            palette.apply(app)


def apply_app_style():
    """供 main.py 在创建 QApplication 后调用。"""
    app = QApplication.instance()
    if app is not None:
        palette.apply(app)
