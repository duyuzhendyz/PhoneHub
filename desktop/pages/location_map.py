# -*- coding: utf-8 -*-
"""移动路线图页面：进入即直接加载地图（内嵌优先，装不上就降级到系统浏览器）"""
import webbrowser

from PyQt5.QtWidgets import QWidget, QVBoxLayout, QHBoxLayout, QFrame
from PyQt5.QtCore import QUrl, Qt, QTimer
from PyQt5.QtGui import QFont
from qfluentwidgets import BodyLabel, setFont, FluentIcon as FIF, PushButton
from styles import _c, get_theme

# 地图服务地址（桌面端 connection_manager 已拉起 livemap_server，监听本机 5678）
MAP_URL = "http://127.0.0.1:5678/"

_HINT_STYLE = "color: #9e9e9e; font-size: 12px;"


class LocationMapPage(QWidget):
    """移动路线图：进入页面即尝试直接显示地图。

    - 若环境装了 PyQtWebEngine → 内嵌 QWebEngineView 渲染；
    - 否则降级：自动用系统默认浏览器打开地图，并在页面给出提示与按钮。
    """

    def __init__(self, manager):
        super().__init__()
        self.manager = manager
        self._setup_ui()
        # 进入页面即加载地图（单次，避免每次切回来都重载）
        QTimer.singleShot(0, self._load_map)

    def _setup_ui(self):
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(0)

        # 顶部信息条
        top = QFrame()
        top.setFixedHeight(46)
        top.setStyleSheet("background-color: #2d2d2d; border: none;")
        tl = QHBoxLayout(top)
        tl.setContentsMargins(16, 0, 16, 0)
        tl.setSpacing(12)

        title = BodyLabel("移动路线图")
        title.setStyleSheet("color: #ffffff; font-size: 15px; font-weight: 600;")
        tl.addWidget(title)
        tl.addStretch(1)

        self._hint = BodyLabel("正在加载地图…")
        self._hint.setStyleSheet(_HINT_STYLE)
        tl.addWidget(self._hint)

        self._open_btn = PushButton("在浏览器中打开")
        self._open_btn.setFixedHeight(30)
        self._open_btn.clicked.connect(self._open_browser)
        tl.addWidget(self._open_btn)
        layout.addWidget(top)

        # 地图容器
        self._container = QWidget()
        self._container.setLayout(QVBoxLayout())
        self._container.layout().setContentsMargins(0, 0,0, 0)
        layout.addWidget(self._container, 1)

        # 尝试内嵌 QWebEngineView
        self._web = None
        try:
            from PyQt5.QtWebEngineWidgets import QWebEngineView
            self._web = QWebEngineView()
            self._web.loadFinished.connect(self._on_load_finished)
            self._container.layout().addWidget(self._web)
        except Exception:
            self._web = None
            self._show_fallback(
                "未安装 PyQtWebEngine，已改用系统浏览器打开地图（可安装 PyQtWebEngine 后内嵌）"
            )

    def _load_map(self):
        if self._web is not None:
            self._web.load(QUrl(MAP_URL))
        else:
            # 降级：直接拉起系统浏览器
            self._open_browser()

    def _on_load_finished(self, ok):
        if ok:
            self._hint.setText("地图已就绪 · 自动刷新开启")
        else:
            self._show_fallback("内嵌地图加载失败，已改用系统浏览器打开")

    def _show_fallback(self, msg):
        self._hint.setText(msg)
        # 兜底：直接打开浏览器（即便内嵌失败也能看地图）
        self._open_browser()

    def _open_browser(self):
        try:
            webbrowser.open(MAP_URL)
        except Exception:
            pass
