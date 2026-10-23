# -*- coding: utf-8 -*-
"""移动路线图页面：进入即直接加载地图（内嵌 QWebEngineView；不自动弹浏览器）

注意（重要）：内嵌浏览器依赖 PyQtWebEngine，而 QtWebEngine 要求在 QApplication 创建**之前**
设置 `Qt.AA_ShareOpenGLContexts`（或先 import QtWebEngineWidgets）——这件事在 main.py 里做。
如果哪天发现本页只显示"内嵌地图不可用"，先看这里打印的那行日志和 main.py 的初始化顺序。
"""
import os
import webbrowser

from PyQt5.QtWidgets import QWidget, QVBoxLayout, QHBoxLayout, QFrame
from PyQt5.QtCore import QUrl, Qt, QTimer
from PyQt5.QtGui import QFont, QColor
from ui.compat import BodyLabel, setFont, FluentIcon as FIF, PushButton
from styles import _c, get_theme

# 地图服务地址（桌面端 connection_manager 已拉起 livemap_server，监听本机 5678）
MAP_URL = "http://127.0.0.1:5678/"

# 提示文字颜色**不要写死**（原来写死 #9e9e9e，切到 nord/github 等深色主题后
# 这个灰在深底上偏亮且不随主题走）。统一由 _hint_style() 按当前调色板生成，
# 并在 refresh_theme() 里重刷。
_LOAD_TIMEOUT_MS = 12000


def _hint_style() -> str:
    """顶部提示文字样式：颜色取主题的 text_dim，跟着主题走。"""
    return "color: %s; font-size: 12px;" % _c()["text_secondary"]


def _page_bg() -> str:
    """网页底色（跟着主题走）。

    QtWebEngine 的画布默认是**纯白**：地图服务还没响应、或者加载失败时整页就是一片白，
    深色主题下非常刺眼（用户原话"差点闪瞎我"）。这里统一改成主题色，
    并且先塞一张同色底的占位页，保证从头到尾都不会出现白屏。
    """
    try:
        from ui import palette
        dark = palette.is_dark()
    except Exception:
        dark = True
    return "#0f1113" if dark else "#ffffff"   # 与 map.html 的 --bg 一致


def _themed_html(text: str) -> str:
    """同主题色的占位/提示页（替换白屏，也替换白底的错误页）。"""
    bg = _page_bg()
    fg = "#1a1a1a" if bg == "#ffffff" else "#e6e8ea"
    return (
        f"<html><body style=\"margin:0;height:100vh;background:{bg};color:{fg};"
        f"display:flex;align-items:center;justify-content:center;"
        f"font:14px 'Microsoft YaHei',system-ui,sans-serif\">{text}</body></html>"
    )


class LocationMapPage(QWidget):
    """移动路线图：进入页面才加载地图，绝不自动弹浏览器。

    - 环境装了 PyQtWebEngine → 内嵌 QWebEngineView 渲染（进页面即显示）；
    - 创建失败或加载失败 → 在顶部给出**具体原因**，用户可点「在浏览器中打开」，不自动拉起浏览器。
    """

    def __init__(self, manager):
        super().__init__()
        self.manager = manager
        self._loaded = False          # 是否已发起过加载
        self._load_ok = False         # 上次加载是否成功（失败的话下次进页面重试）
        self._loading = False
        self._web = None
        self._web_tried = False       # 内嵌浏览器只尝试创建一次
        self._t_load0 = 0.0
        self._profile = None          # 必须持有引用：profile 被 GC 掉页面就白了
        self._manual_click = False    # 用户点过「加载内嵌地图」（放行崩溃计数闸门）
        self._setup_ui()

    def _setup_ui(self):
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.setSpacing(0)

        # 顶部信息条
        top = QFrame()
        self._top = top
        top.setFixedHeight(46)
        top.setStyleSheet(
            "background-color: %s; border-bottom: 1px solid %s;"
            % (_c()["window"], _c()["frame_border"]))
        tl = QHBoxLayout(top)
        tl.setContentsMargins(16, 0, 16, 0)
        tl.setSpacing(12)

        title = BodyLabel("移动路线图")
        self._title = title
        title.setStyleSheet("color: %s; font-size: 15px; font-weight: 600;" % _c()["text"])
        tl.addWidget(title)
        tl.addStretch(1)

        self._hint = BodyLabel("点「加载内嵌地图」或「在浏览器中打开」查看路线")
        self._hint.setStyleSheet(_hint_style())
        tl.addWidget(self._hint)

        # ⛔ 内嵌浏览器不再自动创建（本机曾因此原生崩溃闪退，2026-10-10）：
        #   加一个手动按钮，用户自己决定要不要试。
        self._embed_btn = PushButton("加载内嵌地图")
        self._embed_btn.setFixedHeight(30)
        self._embed_btn.clicked.connect(self._manual_load)
        tl.addWidget(self._embed_btn)

        self._open_btn = PushButton("在浏览器中打开")
        self._open_btn.setFixedHeight(30)
        self._open_btn.clicked.connect(self._open_browser)
        tl.addWidget(self._open_btn)
        layout.addWidget(top)

        # 地图容器
        self._container = QWidget()
        self._container.setLayout(QVBoxLayout())
        self._container.layout().setContentsMargins(0, 0, 0, 0)
        layout.addWidget(self._container, 1)

        # 注意：这里**不创建**内嵌浏览器，改成进页面时才建（见 _ensure_web），
        # 免得 QtWebEngine 的初始化拖慢程序启动。

    def refresh_theme(self):
        """主题切换后重设顶部条底色与内嵌网页画布底色（原先是写死的深灰）。"""
        try:
            self._top.setStyleSheet(
                "background-color: %s; border-bottom: 1px solid %s;"
                % (_c()["window"], _c()["frame_border"]))
            self._title.setStyleSheet(
                "color: %s; font-size: 15px; font-weight: 600;" % _c()["text"])
            self._hint.setStyleSheet(_hint_style())
            self._web.page().setBackgroundColor(QColor(_page_bg()))
        except Exception:
            pass

    def _log(self, msg):
        try:
            self.manager.log(f"[地图] {msg}")
        except Exception:
            print(f"[地图] {msg}")

    def _ensure_web(self):
        """按需创建内嵌浏览器（只建一次）。

        为什么不放在 __init__：import QtWebEngineWidgets 要载入 Qt5WebEngineCore.dll（上百 MB），
        再初始化 Chromium；程序一启动就付这笔钱，会让"托盘图标/主窗口出现"明显变慢。
        改成进页面时才做：首屏（工具栏 + 提示）立刻画出来，浏览器就绪后再把地图填进去。
        """
        if self._web_tried:
            return self._web
        # ⛔ 默认**永不自动到这里**——showEvent 已不再自动加载，只有用户主动点
        #   「加载内嵌地图」或设了 PHONEHUB_MAP_EMBED=1 才会走到这。
        #   下面两道闸是"手动点了也先拦一下"的兜底，别再往上加自动路径。
        # ⚠️ 本机若已连续因内嵌浏览器原生崩溃过（main.py 记账），这里直接不创建：
        #   QtWebEngine 初始化崩的是**进程本身**，try/except 拦不住，闪退就是这么来的。
        #   地图功能不受影响——顶部提示会引导用「在浏览器中打开」。
        try:
            _n = int((open(os.path.join(os.path.expanduser("~"), "PhoneHub", "data",
                                        "webengine_crashes.txt")).read() or "0").strip() or 0)
        except Exception:
            _n = 0
        # ⚠️ 这道闸**不能把用户的手动点击也拦掉**——否则「加载内嵌地图」按钮永远灰着，
        #   那台电脑就彻底没机会再试内嵌视图了。只有自动路径（PHONEHUB_MAP_EMBED=1）
        #   才尊重崩溃计数；手动点击一律放行（崩了由 main.py 的记账继续降级）。
        if _n >= 2 and not getattr(self, '_manual_click', False)                 and os.environ.get("PHONEHUB_MAP_EMBED") != "1":
            self._web_tried = True
            self._web = None
            self._log("本机内嵌浏览器已崩溃 %d 次，本次不创建内嵌视图（请用右上角「在浏览器中打开」）" % _n)
            self._hint.setText("内嵌地图在本机不稳定，点右上角「在浏览器中打开」")
            return None
        self._web_tried = True
        import time
        t0 = time.time()
        try:
            from PyQt5.QtWebEngineWidgets import (QWebEngineView, QWebEngineProfile,
                                                  QWebEnginePage)
            self._web = QWebEngineView()
            # 用**非持久化（off-the-record）** profile + 关掉磁盘缓存：
            #  · 地图页是本地 127.0.0.1 服务，服务端本来也发 Cache-Control: no-store，不需要缓存；
            #  · 省掉默认 profile 在 %LOCALAPPDATA% 下建目录/加锁/扫盘的开销（首启尤其明显）。
            try:
                self._profile = QWebEngineProfile()
                self._profile.setHttpCacheType(QWebEngineProfile.NoCache)
                self._web.setPage(QWebEnginePage(self._profile, self._web))
            except Exception as e:
                self._log(f"改用自定义 profile 失败（不影响使用）: {type(e).__name__}: {e}")
            self._web.loadFinished.connect(self._on_load_finished)
            try:
                # 把网页画布底色设成主题色：服务没响应/加载失败时不会白得刺眼
                self._web.page().setBackgroundColor(QColor(_page_bg()))
            except Exception as e:
                self._log(f"设置网页底色失败（不影响使用）: {type(e).__name__}: {e}")
            try:
                # 渲染进程崩溃时给个明确提示，别让人对着白屏猜
                self._web.renderProcessTerminated.connect(self._on_render_terminated)
            except Exception:
                pass
            # 先铺一张同色底的占位页，再发起真正的加载（消除加载前的白屏）
            try:
                self._web.setHtml(_themed_html("正在连接地图服务…"))
            except Exception:
                pass
            self._container.layout().addWidget(self._web)
            self._log(f"内嵌浏览器初始化耗时 {int((time.time() - t0) * 1000)} ms")
        except Exception as e:
            self._web = None
            # 最常见的原因：main.py 没在 QApplication 之前设置 AA_ShareOpenGLContexts。
            # 以前这里静默吞掉、还误报成"未安装 PyQtWebEngine"，导致问题一直查不出来。
            self._log(f"内嵌浏览器创建失败 → {type(e).__name__}: {e}")
            self._hint.setText("内嵌地图不可用，点右上角「在浏览器中打开」")
        return self._web

    def warmup(self):
        """启动后预热：提前把内嵌浏览器和地图页准备好，首次进本页几乎秒开。

        由 main.py 在启动几秒后调用（不占启动关键路径）；失败也不影响功能。
        """
        if self._loaded:
            return
        self._loaded = True
        self._load_map()

    def showEvent(self, event):
        # ⛔ 2026-10-10 用户拍板：**进页面也不自动创建内嵌浏览器**。
        #   那台电脑上一进「移动路线图」页（showEvent → _ensure_web → QWebEngineView）
        #   就原生崩溃——和预热是同一条 Chromium 初始化路径，崩的是进程本身，
        #   try/except 拦不住。所以这里改成：默认只显示提示 + 「在浏览器中打开」按钮，
        #   **必须由用户手动点一下**才创建内嵌视图（点了还崩的机器就用外部浏览器）。
        #   想恢复旧行为（进页面即自动加载）：设环境变量 PHONEHUB_MAP_EMBED=1。
        if os.environ.get("PHONEHUB_MAP_EMBED") == "1":
            if (not self._loaded) or (not self._load_ok):
                self._loaded = True
                self._load_map()
        else:
            # 默认：进页面**什么都不加载**。只有用户点了「加载内嵌地图」才创建视图；
            # 已经手动加载成功过、之后又切回来时不重复加载（_loaded 仍为 True）。
            if not self._loaded:
                try:
                    self._hint.setText("内嵌浏览器不会自动启动（本机曾因此闪退）。"
                                       "可点「加载内嵌地图」再试，或「在浏览器中打开」。")
                except Exception:
                    pass
        super().showEvent(event)

    def _load_map(self):
        if self._ensure_web() is None:
            return
        import time
        self._loading = True
        self._t_load0 = time.time()
        self._hint.setText("正在加载地图…")
        self._web.load(QUrl(MAP_URL))
        QTimer.singleShot(_LOAD_TIMEOUT_MS, self._on_load_timeout)

    def _on_load_timeout(self):
        if self._loading:
            self._loading = False
            self._hint.setText("内嵌地图加载超时，点右上角「在浏览器中打开」")
            self._log(f"内嵌加载超时（{_LOAD_TIMEOUT_MS}ms 未完成）")

    def _on_load_finished(self, ok):
        self._loading = False
        self._load_ok = bool(ok)
        import time
        cost = int((time.time() - self._t_load0) * 1000) if self._t_load0 else -1
        self._log(f"网页加载完成 ok={ok} 耗时 {cost} ms")
        if ok:
            self._hint.setText("地图已就绪 · 自动刷新开启")
        else:
            self._hint.setText("内嵌地图加载失败，点右上角「在浏览器中打开」")
            # 加载失败时 Chromium 会给一张白底错误页，同样刺眼 —— 换成同主题色的提示
            try:
                self._web.setHtml(
                    _themed_html("地图服务未就绪（127.0.0.1:5678）"
                                 "<br><br>可点右上角「在浏览器中打开」重试"))
            except Exception:
                pass

    def _on_render_terminated(self, status, code):
        self._loading = False
        self._hint.setText("内嵌地图渲染进程异常退出，点右上角「在浏览器中打开」")
        self._log(f"渲染进程退出: status={status} code={code}"
                  "（若本机 Chromium 因这类原因起不来，可设环境变量"
                  " QTWEBENGINE_CHROMIUM_FLAGS=--no-sandbox 或 --disable-gpu 再试）")

    def _manual_load(self):
        """「加载内嵌地图」按钮：用户主动点击才创建 QWebEngineView。"""
        if self._web is not None and self._load_ok:
            return
        self._manual_click = True   # 绕过下面的崩溃计数闸门（见 _ensure_web 注释）
        try:
            self._hint.setText("正在启动内嵌浏览器…")
            from PyQt5.QtWidgets import QApplication
            QApplication.processEvents()
        except Exception:
            pass
        self._loaded = True
        self._load_map()
        if self._web is None:
            # _ensure_web 已把失败原因写进日志并给了提示；这里补一句兜底文案
            try:
                self._hint.setText("内嵌地图不可用，点右上角「在浏览器中打开」")
            except Exception:
                pass

    def _open_browser(self):
        try:
            webbrowser.open(MAP_URL)
        except Exception:
            pass
