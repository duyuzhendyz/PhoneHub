"""PhoneHub 桌面端主题层 —— 纯 Qt 控件 + 一套 QSS，复刻本机 tkinter/ttk(vista) 风格。

为什么不用 QSS 压 qfluentwidgets：FluentWindow 的标题栏、侧栏指示条、CardWidget 阴影、
InfoBar 动画都是 QPainter 手绘，QSS 管不到，压出来是「一半 ttk 一半 Fluent」的杂糅，
而且渲染开销一点没省。所以这里直接换成原生 Qt 控件。

调色板数值全部来自 2026-10-04 对**本机真实 tkinter** 的实测（tk 8.6.9 / ttk 主题 vista），
不是凭印象画的。
"""
from .palette import (LIGHT, DARK, current, set_palette, build_qss, build_palette,  # noqa: F401
                      apply, color)
