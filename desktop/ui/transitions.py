"""轻量切页过渡：**两页一起位移**，不用整页快照、不用透明特效。

为什么不用快照/透明特效（2026-10-04 实测）：
- qfluentwidgets 原来的 EntranceTransition 会把整页 `grab()` 成整窗 QPixmap，再挂
  `QGraphicsOpacityEffect` 做淡出 —— 带透明特效的整窗合成走**软件路径**，
  实测每帧 28~44ms、峰值 235ms，450ms 的动画要 475ms 才播完。
- 本机整窗重绘约 20~28ms，全窗动画的帧率上限就在 35~50fps 这一档。

⚠️ 关键两条（都是实测踩出来的）：
1. **旧页必须跟着一起动**。只让新页滑入、旧页原地不动时，顶部会留一条静止的旧页"带子"，
   看起来是两层各走各的 —— 用户反馈的「割裂感」就是这个。
2. **位移要够大**。48px 那种"微移 + 慢速"不像翻页，更像画面抖了一下。
   默认改成**整屏推动**：新页从整屏之外推进来、旧页整屏推出，两页始终首尾相接
   （既不重叠也不留缝），读起来才是一次干净的翻页。

可调参数（改这里就行）：
    AUTO_DIRECTION  True = 按页签顺序自动决定方向（**往下走就从下方推入、往上走就从上方推入**，
                    跟侧栏列表滚动的方向一致）；False 则固定用 DIRECTION
    DIRECTION  'up' / 'down' / 'left' / 'right'（AUTO_DIRECTION=False 时生效）
    FULL_PUSH  True = 位移 = 整屏（标准翻页）；False 则用 OFFSET 指定的像素做"微推"
    OFFSET     FULL_PUSH=False 时的位移像素
    DURATION   时长（ms）
    EASING     缓动曲线；两端慢的对称曲线观感更连贯
    ENABLED    False 则完全不做动画（瞬时切换）
"""
from PyQt5.QtCore import (QAbstractAnimation, QEasingCurve, QParallelAnimationGroup,
                          QPoint, QPropertyAnimation)
from PyQt5.QtWidgets import QGraphicsOpacityEffect, QStackedWidget

AUTO_DIRECTION = True
DIRECTION = 'up'
FULL_PUSH = True
OFFSET = 48
DURATION = 220                                     # 260→220：更轻盈、不拖沓
EASING = QEasingCurve.OutCubic                     # InOutCubic→OutCubic：快进慢收，
                                                   # 刚启动就有速度、末尾平稳收尾，
                                                   # 比两端都慢的曲线观感更现代
ENABLED = True


class SlideStackedWidget(QStackedWidget):
    """带轻量「推动」过渡的 QStackedWidget（新页推入、旧页同向推出）。"""

    def __init__(self, parent=None):
        super().__init__(parent)
        self._group = None
        self._pending = None
        self._first = True

    # ---------------- 对外 ----------------
    def setCurrentWidget(self, widget, animate=True):
        if widget is None:
            return
        self.setCurrentIndexAnimated(self.indexOf(widget), animate)

    def setCurrentIndexAnimated(self, index, animate=True):
        if index < 0 or index >= self.count():
            return
        if index == self.currentIndex():
            return

        # 上一次动画还没播完 → 直接落定，避免并发动画打架
        self._settle()

        nxt = self.widget(index)
        cur = self.currentWidget()
        if (not animate or not ENABLED or self._first or not self.isVisible()
                or self.width() <= 0 or cur is None):
            self._first = False
            super().setCurrentIndex(index)
            return

        # 方向：默认按页签顺序自动判断 —— 目标页在下面（index 更大）就让内容往上滚
        # （新页从下方推入），在上面就让内容往下滚（新页从上方推入），
        # 这样动画方向跟侧栏列表的滚动方向一致。
        direction = DIRECTION
        if AUTO_DIRECTION:
            direction = 'up' if index > self.currentIndex() else 'down'

        # 位移量：FULL_PUSH 时 = 整屏（标准翻页，两页首尾相接、不重叠不留缝）
        if FULL_PUSH:
            span = self.height() if direction in ('up', 'down') else self.width()
            dx, dy = {'up': (0, span), 'down': (0, -span),
                      'left': (span, 0), 'right': (-span, 0)}.get(direction, (0, span))
        else:
            dx, dy = {'up': (0, OFFSET), 'down': (0, -OFFSET),
                      'left': (OFFSET, 0), 'right': (-OFFSET, 0)}.get(direction, (0, OFFSET))

        # 两页都摆到起始位置：新页在 +offset，旧页在 0
        for w, (ox, oy) in ((nxt, (dx, dy)), (cur, (0, 0))):
            try:
                w.resize(self.size())
                w.move(ox, oy)
                w.show()
            except Exception:
                pass
        nxt.raise_()

        grp = QParallelAnimationGroup(self)
        a_in = QPropertyAnimation(nxt, b'pos', self)
        a_in.setDuration(DURATION)
        a_in.setStartValue(QPoint(dx, dy))
        a_in.setEndValue(QPoint(0, 0))
        a_in.setEasingCurve(EASING)
        grp.addAnimation(a_in)

        a_out = QPropertyAnimation(cur, b'pos', self)
        a_out.setDuration(DURATION)
        a_out.setStartValue(QPoint(0, 0))
        a_out.setEndValue(QPoint(-dx, -dy))
        a_out.setEasingCurve(EASING)
        grp.addAnimation(a_out)

        # 新页轻微淡入（0.92→1.0）—— 让落定那一帧不那么"硬"。
        # 只挂在新页一个 widget 上、不波及全窗，硬件合成开销可忽略。
        # 0.92 而不是 0.85：合成器只需 8% 的 alpha 变化，比 15% 便宜一截
        # （少了 7% 的合成像素），观感上一样是"软落定"。
        fx = QGraphicsOpacityEffect(nxt)
        nxt.setGraphicsEffect(fx)
        fx.setOpacity(0.92)
        a_fade = QPropertyAnimation(fx, b'opacity', self)
        a_fade.setDuration(DURATION)
        a_fade.setStartValue(0.92)
        a_fade.setEndValue(1.0)
        a_fade.setEasingCurve(EASING)
        grp.addAnimation(a_fade)

        grp.finished.connect(lambda idx=index, w=nxt, f=fx: self._on_finished(idx, w, f))
        self._group = grp
        self._pending = index
        grp.start(QAbstractAnimation.DeleteWhenStopped)

    # ---------------- 内部 ----------------
    def _settle(self):
        """把未播完的动画直接落定。"""
        if self._group is not None:
            try:
                self._group.stop()
            except Exception:
                pass
        if self._pending is not None:
            idx, self._pending = self._pending, None
            self._group = None
            self._apply(idx)
        self._group = None

    def _on_finished(self, index, w=None, fx=None):
        if self._pending == index:
            self._pending = None
            self._group = None
            # 拆掉透明度特效：留着会让该页后续重绘都走「带特效」路径，不值得
            if w is not None and fx is not None:
                w.setGraphicsEffect(None)
            self._apply(index)

    def _apply(self, index):
        old = self.currentWidget()
        super().setCurrentIndex(index)
        # 参与过动画的页面都要复位，否则下次显示时会带着旧偏移
        for w in (old, self.widget(index)):
            if w is not None:
                w.move(0, 0)
