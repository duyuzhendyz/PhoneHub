"""图标：让 FluentIcon 跟随**本项目的主题**配色。

背景（2026-10-04 实测）：`FluentIcon.X.icon()` 渲染出来的颜色跟着 qfluentwidgets 自己的主题，
而我们已经不用它的主题管理（`qconfig.theme` 一直停在 LIGHT）—— 所以浅色/深色下量出来
**都是纯黑 #000000**，深色主题下黑图标压在深灰底上基本看不见。

做法：把图标按当前主题的文字色**重新上色**（保留 alpha 的 SourceIn 着色），
并登记到 `_registry`，切主题时 `refresh_all()` 统一重刷。
"""
from PyQt5.QtCore import QSize, Qt
from PyQt5.QtGui import QColor, QIcon, QPainter, QPixmap

from . import palette

DEFAULT_SIZE = 16
_registry = []          # [(widget, source, size, color_key)]


def _tint(src_qicon, color, size):
    """把图标重着色：保留原图 alpha，只换颜色。

    ⚠️ 这里**故意不做缓存**。
    曾经按 `id(src_qicon)` 做缓存键 → `FluentIcon.X.icon()` 每次返回的是**临时 QIcon 对象**，
    它被回收后 id 会被下一个临时对象复用 → 所有图标全命中同一条缓存，
    结果**界面上所有图标都变成同一个**（实测 7 个不同图标的位图指纹完全相同）。
    重着色一张 16x16 的图只要几十微秒，不值得为它冒这个险。
    """
    pm = src_qicon.pixmap(QSize(size, size))
    if pm.isNull():
        return src_qicon
    out = QPixmap(pm.size())
    out.fill(Qt.transparent)
    p = QPainter(out)
    p.drawPixmap(0, 0, pm)
    p.setCompositionMode(QPainter.CompositionMode_SourceIn)
    p.fillRect(out.rect(), QColor(color))
    p.end()
    return QIcon(out)


def themed(source, size=DEFAULT_SIZE, color_key='text'):
    """把 FluentIcon / QIcon 按当前主题上色，返回新的 QIcon。"""
    from .widgets import _icon_of
    qi = _icon_of(source)
    if qi is None:
        return QIcon()
    return _tint(qi, palette.current()[color_key], size)


def _apply(widget, source, size, color_key):
    try:
        widget.setIcon(themed(source, size, color_key))
    except Exception:
        pass


def track(widget, source, size=DEFAULT_SIZE, color_key='text'):
    """只登记，不设置图标。

    给 `_IconButton.setIcon` 用：那边已经自己 `super().setIcon(tinted)` 了，
    这里若再调 `widget.setIcon()` 会重新进入它自己的 override → 无限递归。
    """
    _registry.append((widget, source, size, color_key))


def register(widget, source, size=DEFAULT_SIZE, color_key='text'):
    """登记并立即设置图标（给不走 override 的场景用，如导航条目）。"""
    _apply(widget, source, size, color_key)
    _registry.append((widget, source, size, color_key))


def refresh_all():
    """主题切换后重刷所有登记过的图标；顺手清掉已销毁的控件。"""
    alive = []
    for item in list(_registry):
        w = item[0]
        try:
            w.objectName()          # 访问一下，已销毁的控件会抛异常
        except Exception:
            continue
        _apply(*item)
        alive.append(item)
    _registry[:] = alive
