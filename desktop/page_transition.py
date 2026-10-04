"""轻量切页过渡：**不用整页快照、不用 QGraphicsOpacityEffect**。

背景（2026-10-04 实测）：
    qfluentwidgets 自带的 EntranceTransitionStackedWidget 每次切页会把当前页
    `widget.grab()` 成整窗 QPixmap，再给这个快照 QLabel 挂 QGraphicsOpacityEffect
    做淡出。带透明特效的整窗合成在 Qt 里走**软件路径**，本机（2014 Dell / 1366x768）
    实测动画期间每帧绘制 28~44 ms、峰值 235 ms，动画实际耗时 0.8~1.2 s（设计值 450 ms），
    帧率只有 23~35 fps 且伴随明显卡顿 —— 用户反馈的「切页卡」就是它。

本实现只做**位移**：新页从下方 offset 处滑入、旧页原样留在下面当背景，动画结束再切索引。
没有 pixmap 抓取、没有透明特效，每帧只需重绘一条露出带。
"""

import os

from PyQt5.QtCore import QPoint, QPropertyAnimation, QEasingCurve, Qt
from PyQt5.QtWidgets import QStackedWidget

from qfluentwidgets.components.widgets.stacked_widget import TransitionStackedWidget

# 新页滑入的起始纵向偏移（px）。比库里 Entrance 的 140 小，位移短、露出带窄、重绘更省。
OFFSET = 64
# 动画时长（ms）。库里的 Entrance 是 150(out) + 300(in) = 450；这里单段 260 更干脆。
DURATION = 260

# 页面是否保留 qfluentwidgets 默认的 WA_TranslucentBackground。
# 半透明页要和父级做 alpha 混合，整窗重绘更贵。设 PH_OPAQUE_PAGES=0 可切回旧行为做对照。
OPAQUE_PAGES = os.environ.get('PH_OPAQUE_PAGES', '1') != '0'


class SlideTransitionStackedWidget(TransitionStackedWidget):
    """只做位移的切页过渡，替代 EntranceTransitionStackedWidget。"""

    def addWidget(self, w):
        # 不设 WA_TranslucentBackground：页面本身是不透明的，交给系统直接填充，
        # 省掉整窗 alpha 混合（基类的 addWidget 会给每个页面加上这个属性）。
        if not OPAQUE_PAGES:
            w.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
        return QStackedWidget.addWidget(self, w)

    def insertWidget(self, index, w):
        if not OPAQUE_PAGES:
            w.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
        return QStackedWidget.insertWidget(self, index, w)

    def _setUpTransitionAnimation(self, nextIndex: int, duration: int, isBack: bool):
        ms = duration or DURATION
        offset = -OFFSET if isBack else OFFSET

        nxt = self.widget(nextIndex)
        cur = self.currentWidget()
        if nxt is None:
            return

        # 旧页保持可见、留在下层当背景：它不参与动画，就不用为它做任何合成
        if cur is not None and cur is not nxt:
            cur.resize(self.size())
            cur.show()
            cur.lower()

        nxt.resize(self.size())
        nxt.setGeometry(0, offset, self.width(), self.height())
        nxt.show()
        nxt.raise_()

        ani = QPropertyAnimation(nxt, b'pos', self)
        ani.setDuration(ms)
        ani.setStartValue(QPoint(0, offset))
        ani.setEndValue(QPoint(0, 0))
        ani.setEasingCurve(QEasingCurve.OutCubic)
        self._aniGroup.addAnimation(ani)
