"""PhoneHub 控制面板（Qt）—— 手机屏幕投屏时的总控窗口。

## 布局（2026-10-07 按需求重做，替代原来 tkinter 那扇「控制面板」）
```
┌───────────┬──────────────────────────────┬─────────────┐
│ 快捷操作   │  正在播放（封面虚化做背景）     │  应用启动器  │
│ 小按钮网格 │  ┌────┬─────────────────┐    │  [搜索框]   │
│ + 音量     │  │封面│ 歌名             │    │  ─────────  │
│           │  │    │ 歌手 · 专辑       │    │  应用列表   │
│           │  │    ├─────────────────┤    │  (点击启动) │
│           │  │    │  ⏮   ⏯   ⏭      │    │             │
│           │  └────┴─────────────────┘    │             │
│           │  ──────────────────────────   │             │
│           │  通知（超出折叠，展开可滚动）   │             │
└───────────┴──────────────────────────────┴─────────────┘
```

## 几个刻意的决定
- **播放器信息在右、控制键也在右**（歌名在上、⏮⏯⏭ 在下），封面单独在左。
  需求原话：「这仨…在右边，和那些歌曲信息放在一起，让歌曲信息在上，这些在下」。
- **封面虚化背景上必压一层暗色蒙版**：需求明确要求「颜色不要和文字一致防止看不清」——
  光有虚化不够，封面色浅时白字会糊掉，所以叠加半透明黑底 + 文字带阴影。
- **通知为空时整块隐藏**（需求：「没有就啥也不显示吧，别显示"无"了」）。
- 播放器数据来自**手机**上报（`now_playing` 上行），不是电脑自己的媒体会话 ——
  这是控制手机的面板，上一曲/暂停/下一曲也都是下发给手机的。
"""
import base64

from PyQt5.QtCore import Qt, QSize, QTimer, QRectF, pyqtSignal
from PyQt5.QtGui import (QColor, QFont, QImage, QPainter, QPainterPath, QPixmap,
                         QLinearGradient)
from PyQt5.QtWidgets import (QWidget, QVBoxLayout, QHBoxLayout, QGridLayout, QLabel,
                             QSizePolicy, QListWidgetItem, QFrame, QSlider,
                             QScrollArea, QGraphicsDropShadowEffect)

from styles import _c
from ui.compat import (BodyLabel, CardWidget, CaptionLabel, ListWidget, PushButton,
                       SearchLineEdit, StrongBodyLabel, SubtitleLabel, TransparentToolButton)

# 手机端「快捷操作」指令（与投屏页、原 tkinter 控制面板同一组）
QUICK_CMDS = [
    ("锁屏", "lock"), ("唤起", "wake"), ("返回", "back"),
    ("主屏", "home"), ("最近任务", "recents"), ("通知栏", "open_notifications_panel"),
    ("控制中心", "control_center"), ("手机截图", "screenshot"),
]

# 通知折叠时最多显示几条
NOTIF_COLLAPSED_MAX = 3


def _btn(parent, text, slot, height=30, obj=None):
    """统一的小按钮：高度固定、字号小一号，排成网格时不臃肿。"""
    b = PushButton(text, parent)
    b.setFixedHeight(height)
    b.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
    if obj:
        b.setObjectName(obj)
    if slot is not None:
        b.clicked.connect(slot)
    return b


# ==================================================================== 左侧：快捷操作
class QuickActions(QWidget):
    """左栏：音量 + 一排小按钮网格。原来每个按钮独占一整行，太长。"""

    def __init__(self, manager, parent=None):
        super().__init__(parent)
        self.manager = manager
        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(8)

        lay.addWidget(SubtitleLabel("快捷操作", self))

        # ---- 音量 ----
        vol_card = CardWidget(self)
        vl = QVBoxLayout(vol_card)
        vl.setContentsMargins(10, 8, 10, 8)
        vl.setSpacing(4)
        row = QHBoxLayout()
        row.addWidget(BodyLabel("音量", vol_card))
        self.vol_slider = QSlider(Qt.Horizontal, vol_card)
        self.vol_slider.setRange(0, 15)
        self.vol_slider.setValue(7)
        row.addWidget(self.vol_slider, 1)
        self.vol_value = CaptionLabel("7", vol_card)
        self.vol_value.setFixedWidth(18)
        row.addWidget(self.vol_value)
        vl.addLayout(row)
        self.mute_btn = _btn(vol_card, "静音", self._toggle_mute, height=28)
        vl.addWidget(self.mute_btn)
        lay.addWidget(vol_card)

        self.vol_slider.valueChanged.connect(
            lambda v: self.vol_value.setText(str(v)))
        self.vol_slider.sliderReleased.connect(self._send_volume)
        self._phone_muted = False

        # ---- 小按钮网格（3 列）----
        grid_card = CardWidget(self)
        g = QGridLayout(grid_card)
        g.setContentsMargins(10, 10, 10, 10)
        g.setSpacing(6)
        for i, (text, cmd) in enumerate(QUICK_CMDS):
            g.addWidget(_btn(grid_card, text, lambda _=False, c=cmd: self._send(c),
                             height=30), i // 3, i % 3)
        lay.addWidget(grid_card)

        self.ime_btn = _btn(self, "⌨ 切换输入法", self._switch_ime, height=30)
        lay.addWidget(self.ime_btn)
        lay.addStretch(1)

    def _send(self, cmd):
        try:
            self.manager.send_command(cmd)
        except Exception:
            pass

    def _send_volume(self):
        try:
            self.manager.send_command("set_volume", extra={"volume": self.vol_slider.value()})
        except Exception:
            pass

    def _toggle_mute(self):
        self._send("vol_mute")
        self._phone_muted = not self._phone_muted
        self.mute_btn.setText("取消静音" if self._phone_muted else "静音")

    def _switch_ime(self):
        """切换手机输入法 —— 来回切（adb 可用就全自动，见 live_window.switch_phone_ime）。"""
        try:
            self.manager.send_command("ime_switch")
        except Exception:
            pass

    def set_phone_volume(self, v):
        """手机端同步过来的音量（拖动中不覆盖用户操作）。"""
        if self.vol_slider.isSliderDown():
            return
        try:
            v = int(v)
            self.vol_slider.setValue(v)
            self.vol_value.setText(str(v))
        except Exception:
            pass

    def set_phone_muted(self, muted):
        self._phone_muted = bool(muted)
        self.mute_btn.setText("取消静音" if muted else "静音")


# ==================================================================== 中上：正在播放
class NowPlayingCard(QWidget):
    """正在播放：封面虚化做背景，封面在左；右侧上半歌曲信息、下半 ⏮⏯⏭。

    背景处理（关键在「看得清」）：
      1. 封面缩到很小再放大回来 → 得到廉价但自然的模糊（比 QGraphicsBlurEffect 快得多）
      2. 上面**必须**再压一层暗色渐变蒙版：封面色浅时白字会糊掉
      3. 文字再加一层黑色阴影，双保险
    """

    def __init__(self, manager, parent=None):
        super().__init__(parent)
        self.manager = manager
        self._cover_src = None        # 原始封面 QPixmap（重新模糊用）
        self._bg_cache = None         # 缓存的模糊背景（尺寸变化才重算）
        self._bg_size = None
        self.setMinimumHeight(132)
        self.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)

        lay = QHBoxLayout(self)
        lay.setContentsMargins(14, 12, 14, 12)
        lay.setSpacing(14)

        # ---- 左：封面 ----
        self.cover = QLabel(self)
        self.cover.setFixedSize(96, 96)
        self.cover.setAlignment(Qt.AlignCenter)
        self.cover.setStyleSheet("background: rgba(255,255,255,26); border-radius: 8px;")
        self.cover.setText("♪")
        lay.addWidget(self.cover, 0, Qt.AlignVCenter)

        # ---- 右：上信息 / 下控制键 ----
        right = QVBoxLayout()
        right.setContentsMargins(0, 0, 0, 0)
        right.setSpacing(6)
        right.addStretch(1)

        self.title = StrongBodyLabel("未在播放", self)
        self.title.setWordWrap(False)
        self._shadow(self.title)
        right.addWidget(self.title)

        self.sub = CaptionLabel("", self)
        self._shadow(self.sub)
        right.addWidget(self.sub)

        ctrl = QHBoxLayout()
        ctrl.setContentsMargins(0, 2, 0, 0)
        ctrl.setSpacing(10)
        self.btn_prev = _btn(self, "⏮", lambda: self._send("media_prev"), height=32)
        self.btn_play = _btn(self, "⏯", lambda: self._send("media_play_pause"), height=32)
        self.btn_next = _btn(self, "⏭", lambda: self._send("media_next"), height=32)
        for b in (self.btn_prev, self.btn_play, self.btn_next):
            b.setFixedWidth(46)
            ctrl.addWidget(b)
        ctrl.addStretch(1)
        right.addLayout(ctrl)
        right.addStretch(1)

        lay.addLayout(right, 1)

    @staticmethod
    def _shadow(w):
        e = QGraphicsDropShadowEffect(w)
        e.setBlurRadius(6)
        e.setOffset(0, 1)
        e.setColor(QColor(0, 0, 0, 220))
        w.setGraphicsEffect(e)

    def _send(self, cmd):
        try:
            self.manager.send_command(cmd)
        except Exception:
            pass

    # ---------- 数据 ----------
    def set_now_playing(self, info):
        """info: {title, artist, album, thumbnail(base64), playing}"""
        info = info or {}
        title = (info.get("title") or "").strip()
        artist = (info.get("artist") or "").strip()
        album = (info.get("album") or "").strip()
        if not title:
            self.title.setText("未在播放")
            self.sub.setText("")
            self.cover.setPixmap(QPixmap())
            self.cover.setText("♪")
            self._cover_src = None
            self._rebuild_bg()
            return
        self.title.setText(title)
        bits = [b for b in (artist, album) if b]
        self.sub.setText(" · ".join(bits))
        self.btn_play.setText("⏸" if info.get("playing") else "▶")

        thumb = info.get("thumbnail") or ""
        pm = self._decode_cover(thumb)
        if pm is not None:
            self._cover_src = pm
            self.cover.setText("")
            self.cover.setPixmap(pm.scaled(96, 96, Qt.KeepAspectRatioByExpanding,
                                           Qt.SmoothTransformation))
        else:
            self._cover_src = None
            self.cover.setPixmap(QPixmap())
            self.cover.setText("♪")
        self._rebuild_bg()

    @staticmethod
    def _decode_cover(b64):
        if not b64:
            return None
        try:
            raw = base64.b64decode(b64)
            img = QImage.fromData(raw)
            return QPixmap.fromImage(img) if not img.isNull() else None
        except Exception:
            return None

    # ---------- 背景：模糊 + 暗色蒙版 ----------
    def _rebuild_bg(self):
        self._bg_cache = None
        self.update()

    def resizeEvent(self, ev):
        super().resizeEvent(ev)
        self._bg_cache = None

    def _make_bg(self):
        w, h = max(self.width(), 1), max(self.height(), 1)
        pm = QPixmap(w, h)
        base = _c().get("card") or "#1C2026"
        pm.fill(QColor(base))
        if self._cover_src is not None:
            p = QPainter(pm)
            # 缩小再放大 = 廉价模糊（CoverFill 铺满，不裁出黑边）
            small = self._cover_src.scaled(max(w // 24, 8), max(h // 24, 8),
                                           Qt.IgnoreAspectRatio, Qt.SmoothTransformation)
            p.drawPixmap(0, 0, small.scaled(w, h, Qt.IgnoreAspectRatio,
                                            Qt.SmoothTransformation))
            p.end()
        # 暗色蒙版：左浓右淡（左上是封面，右侧要放文字，越往右越需要压暗保证可读）
        p = QPainter(pm)
        g = QLinearGradient(0, 0, w, 0)
        g.setColorAt(0.0, QColor(0, 0, 0, 120))
        g.setColorAt(1.0, QColor(0, 0, 0, 205))
        p.fillRect(0, 0, w, h, g)
        p.end()
        return pm

    def paintEvent(self, ev):
        if self._bg_cache is None or self._bg_size != (self.width(), self.height()):
            self._bg_cache = self._make_bg()
            self._bg_size = (self.width(), self.height())
        p = QPainter(self)
        path = QPainterPath()
        path.addRoundedRect(QRectF(0, 0, self.width(), self.height()), 8, 8)
        p.setClipPath(path)
        p.drawPixmap(0, 0, self._bg_cache)
        p.end()


# ==================================================================== 中下：通知
class NotifPanel(QWidget):
    """手机当前通知：实时全部；超出 NOTIF_COLLAPSED_MAX 就折叠，展开后可滚动。

    没有通知时**整块隐藏**（需求明确不要显示"无"）。
    """

    def __init__(self, manager, parent=None):
        super().__init__(parent)
        self.manager = manager
        self.active = {}                 # key -> notif
        self._expanded = False

        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(6)

        head = QHBoxLayout()
        self.head_label = SubtitleLabel("通知", self)
        head.addWidget(self.head_label)
        head.addStretch(1)
        self.toggle_btn = _btn(self, "展开", self._toggle, height=26)
        self.toggle_btn.setFixedWidth(64)
        head.addWidget(self.toggle_btn)
        lay.addLayout(head)

        self.scroll = QScrollArea(self)
        self.scroll.setWidgetResizable(True)
        self.scroll.setFrameShape(QFrame.NoFrame)
        self.scroll.setHorizontalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        self.body = QWidget(self.scroll)
        self.body_lay = QVBoxLayout(self.body)
        self.body_lay.setContentsMargins(0, 0, 0, 0)
        self.body_lay.setSpacing(6)
        self.body_lay.addStretch(1)
        self.scroll.setWidget(self.body)
        lay.addWidget(self.scroll, 1)

        self.setVisible(False)           # 没通知就不显示

    # ---------- 数据 ----------
    def on_notification(self, n):
        n = n or {}
        key = n.get("key") or n.get("sbn_id") or (
            "%s|%s|%s" % (n.get("package", ""), n.get("title", ""), n.get("text", "")))
        if n.get("cleared"):
            self.active.pop(key, None)
        else:
            self.active[key] = n
        self._rebuild()

    def _toggle(self):
        self._expanded = not self._expanded
        self._rebuild()

    def _rebuild(self):
        items = list(self.active.values())
        n = len(items)
        self.setVisible(n > 0)           # 空 → 整块不显示
        if n == 0:
            return
        self.head_label.setText("通知（%d）" % n)
        need_toggle = n > NOTIF_COLLAPSED_MAX
        self.toggle_btn.setVisible(need_toggle)
        if need_toggle:
            self.toggle_btn.setText("收起" if self._expanded else "展开")
        show = items if (self._expanded or not need_toggle) else items[:NOTIF_COLLAPSED_MAX]

        # 清掉旧卡片（保留末尾的 stretch）
        while self.body_lay.count() > 1:
            it = self.body_lay.takeAt(0)
            w = it.widget()
            if w is not None:
                w.deleteLater()

        for nf in show:
            self.body_lay.insertWidget(self.body_lay.count() - 1, self._make_card(nf))

    def _make_card(self, nf):
        card = CardWidget(self.body)
        cl = QVBoxLayout(card)
        cl.setContentsMargins(10, 8, 10, 8)
        cl.setSpacing(2)
        app = nf.get("app_name") or (nf.get("package", "") or "").split(".")[-1]
        head = QHBoxLayout()
        head.addWidget(CaptionLabel(app, card))
        head.addStretch(1)
        head.addWidget(CaptionLabel(nf.get("time_str") or "", card))
        cl.addLayout(head)
        t = StrongBodyLabel(nf.get("title") or "(无标题)", card)
        t.setWordWrap(True)
        cl.addWidget(t)
        text = nf.get("text") or ""
        if text:
            b = BodyLabel(text, card)
            b.setWordWrap(True)
            cl.addWidget(b)
        return card


# ==================================================================== 右侧：应用启动器
class AppLauncher(QWidget):
    """应用启动器：搜索框在上，下面只列**可启动**的应用，点击直接启动。

    ⚠️ 用 `launchable` 字段过滤：手机上报的 app_list 里包含系统服务（没有启动入口），
    那些点了没反应。需求原话：「只要能启动的应用，别管是不是系统的」。
    """

    def __init__(self, manager, parent=None):
        super().__init__(parent)
        self.manager = manager
        self.apps = []                   # [{name, package, launchable, system}]
        self._loaded = False

        lay = QVBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        lay.setSpacing(8)
        lay.addWidget(SubtitleLabel("应用启动器", self))

        self.search = SearchLineEdit(self)
        self.search.setPlaceholderText("搜索应用…")
        self.search.setFixedHeight(30)
        self.search.textChanged.connect(lambda _: self._fill())
        lay.addWidget(self.search)

        self.list = ListWidget(self)
        self.list.itemDoubleClicked.connect(self._on_item)
        self.list.itemClicked.connect(self._on_item)
        lay.addWidget(self.list, 1)

        self.hint = CaptionLabel("点击「刷新」拉取手机应用列表", self)
        lay.addWidget(self.hint)
        self.refresh_btn = _btn(self, "刷新应用列表", self.request, height=28)
        lay.addWidget(self.refresh_btn)

    def request(self):
        self.hint.setText("正在拉取…")
        try:
            self.manager.send_action("app_list_request", {})
        except Exception:
            self.hint.setText("发送失败（未连接？）")

    def on_app_list(self, apps):
        self.apps = [a for a in (apps or []) if a.get("launchable", True)]
        self._loaded = True
        self.hint.setText("共 %d 个可启动应用" % len(self.apps))
        self._fill()

    def _fill(self):
        kw = (self.search.text() or "").strip().lower()
        self.list.clear()
        shown = 0
        for a in self.apps:
            name = a.get("name") or a.get("package", "")
            pkg = a.get("package", "")
            if kw and kw not in name.lower() and kw not in pkg.lower():
                continue
            it = QListWidgetItem(name)
            it.setData(Qt.UserRole, pkg)
            it.setToolTip(pkg)
            self.list.addItem(it)
            shown += 1
            if shown >= 400:             # 防手滑：列表再长也没必要全塞进去
                break

    def _on_item(self, item):
        pkg = item.data(Qt.UserRole)
        if not pkg:
            return
        try:
            self.manager.send_command("open_app", {"package": pkg})
        except Exception:
            pass


# ==================================================================== 面板本体
class ControlPanel(QWidget):
    """长方形三栏窗口。从主程序打开（投屏页按钮 / 托盘菜单 / 「手机屏幕」窗口的控制面板键）。"""

    def __init__(self, manager, parent=None):
        super().__init__(parent, Qt.Window)
        self.manager = manager
        self.setWindowTitle("PhoneHub 控制面板")
        self.resize(1000, 620)
        self.setMinimumSize(820, 480)

        root = QHBoxLayout(self)
        root.setContentsMargins(12, 12, 12, 12)
        root.setSpacing(12)

        self.quick = QuickActions(manager, self)
        self.quick.setFixedWidth(232)
        root.addWidget(self.quick)

        mid = QVBoxLayout()
        mid.setContentsMargins(0, 0, 0, 0)
        mid.setSpacing(10)
        self.player = NowPlayingCard(manager, self)
        mid.addWidget(self.player)
        self.notifs = NotifPanel(manager, self)
        mid.addWidget(self.notifs, 1)
        root.addLayout(mid, 1)

        self.launcher = AppLauncher(manager, self)
        self.launcher.setFixedWidth(250)
        root.addWidget(self.launcher)

        self._wire()

    def _wire(self):
        m = self.manager
        try:
            m.notification_received.connect(self.notifs.on_notification)
        except Exception:
            pass
        try:
            m.now_playing_received.connect(self.player.set_now_playing)
        except Exception:
            pass
        try:
            m.app_list_received.connect(self.launcher.on_app_list)
        except Exception:
            pass
        try:
            m.phone_volume_received.connect(self.quick.set_phone_volume)
            m.phone_mute_received.connect(self.quick.set_phone_muted)
        except Exception:
            pass

    def showEvent(self, ev):
        super().showEvent(ev)
        # 打开时拉一次应用列表（没连手机就什么也不做，别报错）
        if not self.launcher._loaded:
            QTimer.singleShot(300, self.launcher.request)
