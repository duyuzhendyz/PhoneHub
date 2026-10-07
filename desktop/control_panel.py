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
import re

from PyQt5.QtCore import Qt, QSize, QTimer, QRectF, QEvent, pyqtSignal
from PyQt5.QtGui import (QColor, QFont, QImage, QPainter,
                         QPainterPath, QPixmap, QLinearGradient)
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
# ⚠️ 已废弃（2026-10-07）：改成按窗口实际高度动态算，见 NotifPanel._fit_count()。
# 写死条数没法适应「通知正文有长有短」——3 条可能只占半屏，也可能把面板撑爆。
# 保留这个名字只为兼容可能的外部引用，新代码别用。
NOTIF_COLLAPSED_MAX = 3

# ---------------------------------------------------------------- 播放器图标
# ⚠️ 这三份路径**直接搬自手机端的矢量图标**，不是自己画的：
#   app/src/main/res/drawable/ic_ph_prev.xml / ic_ph_pause.xml / ic_ph_next.xml
# 用户要求「改成和手机上一致的图标样式」，所以用同一份 pathData（24x24 viewport），
# 这样两端的图形是像素级一致的，而不是"看起来差不多"。
# 手机端没有 ic_ph_play.xml（暂停态走系统控件），play 按同一套 24x24 网格补的。
_ICON_PATHS = {
    "prev":  ["M6,6 L6,18 L8,18 L8,6 Z", "M18,6 L10,12 L18,18 Z"],
    "pause": ["M7,5 L10,5 L10,19 L7,19 Z", "M14,5 L17,5 L17,19 L14,19 Z"],
    "next":  ["M18,6 L18,18 L16,18 L16,6 Z", "M6,6 L14,12 L6,18 Z"],
    "play":  ["M8,5 L19,12 L8,19 Z"],
}

_TOK = re.compile(r"([MLZmlz])|(-?\d*\.?\d+)")


def _to_qpath(d, s):
    """pathData(只含 M/L/Z) → QPainterPath，按 s 缩放。

    够用就行，不写通用 SVG 解析器 —— 上面这几份路径全是 M/L/Z + 整数坐标。
    """
    p = QPainterPath()
    cmd = None
    nums = []
    for m in _TOK.finditer(d):
        if m.group(1):
            cmd = m.group(1).upper()
            nums = []
            if cmd == "Z":
                p.closeSubpath()
            continue
        nums.append(float(m.group(2)))
        if len(nums) == 2:
            x, y = nums[0] * s, nums[1] * s
            if cmd == "M":
                p.moveTo(x, y)
                cmd = "L"          # M 之后的坐标对按 L 处理（SVG 语义）
            else:
                p.lineTo(x, y)
            nums = []
    return p


def _fit_cover(pm, box_w, box_h):
    """把封面缩放进 box_w x box_h 的方格里，**完整可见 + 不浪费像素**。

    为什么不能用 `KeepAspectRatioByExpanding`：它是"缩到刚好填满方格"，
    横图封面（1000x300）会变成 240x72，再由 QLabel 从中间裁掉左右各一半——
    歌名/人物被切掉，看着就像"糊/不完整"。这里必须用 KeepAspectRatio。

    为什么小图要放大：实测不少流媒体（网易云）下发的 `METADATA_KEY_ALBUM_ART`
    **本身就是 64px 左右的缩略图**（base64 只有 2~4 KB）。这种源如果原样贴在
    72px 的格子里，Qt 会按 devicePixelRatio 再插值一次，反而更糊；
    主动放大到格子尺寸 + SmoothTransformation，插值只做一次，观感更干净。
    """
    if pm is None or pm.isNull():
        return QPixmap()
    box_w, box_h = max(int(box_w), 1), max(int(box_h), 1)
    longest = max(pm.width(), pm.height())
    if longest > max(box_w, box_h):
        # 大图：等比缩到刚好装下（不放大、不裁切）
        return pm.scaled(box_w, box_h, Qt.KeepAspectRatio, Qt.SmoothTransformation)
    # 小图（含刚好等大的情况）：放大到装下为止，一次高质量插值
    scale = max(box_w / float(pm.width()), box_h / float(pm.height()))
    if scale > 1.0:
        return pm.scaled(max(int(pm.width() * scale), 1), max(int(pm.height() * scale), 1),
                         Qt.KeepAspectRatio, Qt.SmoothTransformation)
    return pm


class IconButton(PushButton):
    """画手机同款矢量图标的按钮。

    原来用的是 ⏮ ⏯ ⏭ 文字符号 —— 用户明确说"太难看"。改用手机端的矢量路径后，
    图形、比例、留白都和手机一致（不是找一套"类似"的图标凑）。
    """

    def __init__(self, name, slot=None, parent=None, box=34, size=17, color="#E8E8E8"):
        super().__init__("", parent)
        self._box, self._size, self._color = box, size, color
        self._icon_name = name
        self._paths = [_to_qpath(d, size / 24.0) for d in _ICON_PATHS.get(name, [])]
        self.setFixedSize(box, box)
        self.setCursor(Qt.PointingHandCursor)
        if slot is not None:
            self.clicked.connect(slot)

    def set_icon(self, name):
        self._icon_name = name
        self._paths = [_to_qpath(d, self._size / 24.0) for d in _ICON_PATHS.get(name, [])]
        self.update()

    def icon_name(self):
        """当前图标名（自检/断言用 —— 图标是画出来的，没有文字可断言）。"""
        return self._icon_name

    def paintEvent(self, ev):
        super().paintEvent(ev)              # 底色/边框交给全局 QSS
        if not self._paths:
            return
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing, True)
        p.setPen(Qt.NoPen)
        p.setBrush(QColor(self._color))
        p.translate((self.width() - self._size) / 2.0, (self.height() - self._size) / 2.0)
        for path in self._paths:
            p.drawPath(path)
        p.end()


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

        # ---- 小按钮网格 ----
        # ⚠️ 必须 **2 列**：原来 3 列时每格只有 ~56px，而「最近任务」「控制中心」是 4 个字
        # （9pt 下约 48px + 按钮左右 padding 22px = 70px）→ **文字被截断**。
        # 用户 2026-10-07 反馈「左边的有一些文字显示不全」就是这个。
        grid_card = CardWidget(self)
        g = QGridLayout(grid_card)
        g.setContentsMargins(10, 10, 10, 10)
        g.setSpacing(6)
        g.setColumnStretch(0, 1)
        g.setColumnStretch(1, 1)
        for i, (text, cmd) in enumerate(QUICK_CMDS):
            g.addWidget(_btn(grid_card, text, lambda _=False, c=cmd: self._send(c),
                             height=30), i // 2, i % 2)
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
        # 固定高度 + 固定竖直策略 → 在中间栏里钉死，通知变多变少都不会挤动它
        self.setFixedHeight(104)
        self.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)

        lay = QHBoxLayout(self)
        lay.setContentsMargins(12, 10, 12, 10)
        lay.setSpacing(12)

        # ---- 左：封面 ----
        self.cover = QLabel(self)
        self.cover.setFixedSize(72, 72)
        self.cover.setAlignment(Qt.AlignCenter)
        self.cover.setStyleSheet("background: rgba(255,255,255,26); border-radius: 8px;")
        self.cover.setText("♪")
        lay.addWidget(self.cover, 0, Qt.AlignVCenter)

        # ---- 右：上信息 / 下控制键 ----
        right = QVBoxLayout()
        right.setContentsMargins(0, 0, 0, 0)
        right.setSpacing(4)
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
        ctrl.setSpacing(8)
        # 手机同款矢量图标（不再是 ⏮⏯⏭ 文字符号）
        self.btn_prev = IconButton("prev", lambda: self._send("media_prev"), self,
                                   box=32, size=16)
        self.btn_play = IconButton("play", lambda: self._send("media_play_pause"), self,
                                   box=32, size=16)
        self.btn_next = IconButton("next", lambda: self._send("media_next"), self,
                                   box=32, size=16)
        for b in (self.btn_prev, self.btn_play, self.btn_next):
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
            # 留一条桌面侧痕迹：手机端日志只在"真的收到并执行"时才有记录，
            # 出问题时要能区分「没发出去」和「发出去手机没执行」。
            try:
                self.manager.log("[控制面板] 下发媒体键: %s" % cmd)
            except Exception:
                pass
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
            self.btn_play.set_icon("play")
            self._rebuild_bg()
            return
        self.title.setText(title)
        bits = [b for b in (artist, album) if b]
        self.sub.setText(" · ".join(bits))
        self.btn_play.set_icon("pause" if info.get("playing") else "play")

        thumb = info.get("thumbnail") or ""
        pm = self._decode_cover(thumb)
        if pm is not None:
            self._cover_src = pm
            self.cover.setText("")
            self.cover.setPixmap(_fit_cover(pm, self.cover.width(), self.cover.height()))
        elif not thumb:
            # 手机只在**换曲目**时才发封面（同曲目的播放/暂停/进度变化不发，省流量）。
            # 所以这里收到空 thumbnail 时**必须保留上一张**，不能清掉 ——
            # 否则每次暂停/继续都会把封面弄没。
            pass
        else:
            # 有 thumbnail 但解不出来 → 当作没有封面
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
    """手机当前通知：实时全部。

    ## 显示多少条由**窗口实际高度**决定，不是写死的条数（2026-10-07 用户要求）

    需求原话：「始终显示，往下放，直到再下一条将超出窗口边界，才开始折叠」。
    早先这里是 `NOTIF_COLLAPSED_MAX = 3` 写死 —— 通知正文有长有短，3 条可能
    只占半屏（显得空），也可能每条正文很长直接把面板撑爆（显得"全堆一块"）。

    现在的做法：
      · 折叠态按**实测卡片高度**逐条累加，装不下下一条就停；
      · 剩余高度即使还塞得下，也留一点余量，别贴着窗口底边；
      · 一条都放不下时至少显示 1 条（否则用户以为通知丢了）；
      · 高度是布局算出来的，窗口缩放时要重算 → `resizeEvent` 里触发 `_rebuild`。

    没有通知时**整块隐藏**（需求明确不要显示"无"）。
    """

    def __init__(self, manager, parent=None):
        super().__init__(parent)
        self.manager = manager
        self.active = {}                 # key -> notif
        self._expanded = False
        self._fit_shown = 0         # 折叠态实测能显示几条（_apply_fit算出来的）
        self._last_budget = -1        # 上次算折叠时的可用高度（用来跳过无谓重算）
        self._notif_access = None        # None=还不知道；False=手机没开通知使用权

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

        # ---- 权限未授予时的提示条（手机没开通知使用权 → 永远收不到通知）----
        # 用户要求：「通知如果检测到无法获取，就提示授予权限」
        self.perm_row = CardWidget(self)
        pl = QHBoxLayout(self.perm_row)
        pl.setContentsMargins(10, 8, 10, 8)
        pl.setSpacing(8)
        self.perm_label = BodyLabel("未授予通知使用权，收不到手机通知", self.perm_row)
        self.perm_label.setWordWrap(True)
        pl.addWidget(self.perm_label, 1)
        self.perm_btn = _btn(self.perm_row, "去授予", self._request_perm, height=26)
        self.perm_btn.setFixedWidth(64)
        pl.addWidget(self.perm_btn)
        self.perm_row.setVisible(False)
        lay.addWidget(self.perm_row)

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

        # 盯住父容器尺寸：显示条数是按高度算的，而高度预算来自父容器
        QTimer.singleShot(0, self._install_host_watch)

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

    def set_notif_access(self, ok):
        """手机上报的通知使用权状态（False → 显示「去授予」提示条）。"""
        self._notif_access = bool(ok)
        self._apply_visibility()

    def _request_perm(self):
        """让手机跳到系统的「通知使用权」设置页。

        手机端已有 `request_notif_permission` 指令做这件事（会 startActivity 到
        ACTION_NOTIFICATION_LISTENER_SETTINGS），这里直接复用，不另造一套。
        """
        try:
            self.manager.send_command("request_notif_permission")
        except Exception:
            pass

    def _apply_visibility(self):
        denied = self._notif_access is False
        n = len(self.active)
        self.perm_row.setVisible(denied)
        self.scroll.setVisible(not denied)
        # ⚠️ 「展开/收起」按钮的显隐**不在这里管**：它取决于「实测折叠后剩几条」，
        #    只有 _rebuild() 算得出来。这里再 setVisible 会把它覆盖掉（曾导致
        #    明明折叠了却不出现按钮）。_rebuild 末尾会调本方法，所以顺序无害。
        # 没权限 → 整块留着（要显示提示条）；有权限但没通知 → 整块隐藏
        self.setVisible(denied or n > 0)

    # 折叠时底部留的余量：别让最后一张卡贴着窗口底边。
    # 12px ≈ 一行小字的高度，肉眼看就是"还有一点没显示完"的暗示。
    _BOTTOM_GAP = 12

    def _avail_height(self):
        """折叠态能给通知卡片用的高度。

        ⚠️ **不能用 self.height()**：本控件在布局里跟着内容走高，
        用自己的高度会自我循环（显示几条 → 控件变高 → 能显示更多 → …）。

        预算 =外层 `notif_host`（占剩余空间那个容器）的高度
              − 上面钉着的播放器卡片高度 − 中间间距 − 本块标题行 − 底部余量。
        实测 860x500 面板：host 368 − player 104 − 间距 8 − 标题 25 − 余量 12 ≈ 219。
        """
        host = self.parentWidget()
        if host is None:
            return max(self.height(), 0)
        # 同一个 layout 里、排在 NotifPanel 前面的兄弟控件 = 固定高度的播放器卡片
        player_h = 0
        lay = host.layout()
        if lay is not None:
            for i in range(lay.count()):
                it = lay.itemAt(i)
                w = it.widget()
                if w is self:
                    break                 # 到自己了，前面那些就是要让位的
                if isinstance(w, NowPlayingCard):
                    player_h = w.sizeHint().height()
                    break
        head = self.head_label.sizeHint().height() + 8      # 标题行 + 间距
        used = player_h + head + self._BOTTOM_GAP
        if lay is not None and lay.spacing():
            used += lay.spacing()
        return max(host.height() - used, 0)

    def _rebuild(self):
        """按实测卡片高度决定折叠态显示几条。

        **全部卡片都真建出来、让 Qt 自己算高度**，然后从第 N+1 条起隐藏 ——
        比估算文本行数可靠得多（通知正文的行数取决于字体、宽度、换行位置）。
        所以这里不返回"该显示几条"，而是把状态记在 `self._fit_shown`。
        """
        items = list(self.active.values())
        n = len(items)
        self.head_label.setText("通知（%d）" % n if n else "通知")

        # 清掉旧卡片（保留末尾的 stretch）
        while self.body_lay.count() > 1:
            it = self.body_lay.takeAt(0)
            w = it.widget()
            if w is not None:
                w.deleteLater()

        cards = [self._make_card(nf) for nf in items]
        for c in cards:
            self.body_lay.insertWidget(self.body_lay.count() - 1, c)

        if self._expanded or n == 0:
            for c in cards:
                c.setVisible(True)
            self._fit_shown = n
        else:
            self._fit_shown = self._apply_fit(cards)

        # 折叠时按「装得下几条」决定还剩多少要展开；
        # 展开态 `_fit_shown == n`，按钮就只剩「收起」这一个作用 ——
        # 所以两种状态都要显示按钮，只有文案/剩余数不同。
        need_toggle = n > self._fit_shown or self._expanded
        self.toggle_btn.setVisible(need_toggle and self._notif_access is not False)
        if need_toggle:
            self.toggle_btn.setText("收起" if self._expanded
                                    else "展开（剩 %d 条）" % (n - self._fit_shown))

        self.scroll.verticalScrollBar().setValue(0)
        self._apply_visibility()

    def _apply_fit(self, cards):
        """把装不下的卡片隐藏，返回实际显示了几条。

        逐条累加 `card.sizeHint().height()`，下一条会超出预算就停。
        **至少留 1 条** —— 一条都不显示会被用户当成"通知丢了"。
        """
        budget = self._avail_height()
        self._last_budget = budget          # 记下来给 _rebuild_settled 判断要不要重算
        if budget <= 0:
            # 高度还没算出来（首帧/还没布局）：先全显示，下一次 resizeEvent 会重算
            for c in cards:
                c.setVisible(True)
            return len(cards)
        used = 0.0
        shown = 0
        for c in cards:
            h = c.sizeHint().height()
            if shown and used + h > budget:
                c.setVisible(False)          # 这条及以后的都藏起来
                continue
            c.setVisible(True)
            used += h
            shown += 1
        return max(shown, 1) if cards else 0

    def resizeEvent(self, ev):
        """自身尺寸变了要重算显示几条。

        ⚠️ 只监听自己**不够**：本控件在布局里跟着内容走高，真正变的是外层
        `notif_host`（它占剩余空间）。窗口拉高时 host 变高、NotifPanel 尺寸
        可能不变 → 收不到自己的 resizeEvent，显示条数就不会跟着变
        （实测 860x500 显示 3 条，860x900 仍只显示 3 条）。
        所以由外层 ControlPanel 在自己的 resizeEvent 里调 `on_panel_resized()`
        （见 ControlPanel.resizeEvent）；这里只兜底处理"通知块自身被拉高"的情况。
        """
        super().resizeEvent(ev)
        # 延到布局更新完再算：resizeEvent 里 layout 还没跑完，尺寸是旧的
        QTimer.singleShot(0, self._on_resized)

    def on_panel_resized(self):
        """由 ControlPanel.resizeEvent 调用（那里才知道窗口真的变了）。"""
        QTimer.singleShot(0, self._on_resized)

    def _install_host_watch(self):
        """监听父容器（notif_host）的尺寸变化 —— 那里才是高度预算的来源。"""
        try:
            host = self.parentWidget()
            if host is not None:
                host.installEventFilter(self)
        except Exception:
            pass

    def eventFilter(self, obj, ev):
        """父容器尺寸变了 → 重算能显示几条。"""
        try:
            if ev.type() == QEvent.Resize and obj is not self.parentWidget():
                QTimer.singleShot(0, self._on_resized)
        except Exception:
            pass
        return super().eventFilter(obj, ev)

    def _on_resized(self):
        """高度变化后重算。

        ⚠️ 这里**必须延迟到布局稳定后再算**，而且要多算一轮：
        窗口刚 resize 的那一刻，父容器高度还没更新（实测 resize 到 700 时
        host 还是旧的 368），这时算出来的条数是错的。
        所以：第一轮 `_rebuild` 用旧高度→ 让布局跑完 → 再 `_rebuild` 一次，
        这时 `_avail_height()` 才是新高度。

        （事件过滤器 `installEventFilter` 在这里当兜底，但离屏/部分平台下
        收不到 Resize 事件，不能只指望它。）
        """
        try:
            if not self.isVisible() or self._expanded or not self.active:
                return
            self._rebuild()
            QTimer.singleShot(60, self._rebuild_settled)
        except Exception:
            pass

    def _rebuild_settled(self):
        """布局稳定后的第二轮：只在「高度确实变了」时才真重算，避免无谓闪烁。"""
        try:
            if not self.isVisible() or self._expanded or not self.active:
                return
            if self._avail_height() == self._last_budget:
                return                     # 高度没变，_fit_shown 已经是对的
            self._rebuild()
        except Exception:
            pass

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
        # 2026-10-07 用户反馈「面板太大了」→ 收小一档，并压缩间距
        self.resize(860, 500)
        self.setMinimumSize(720, 400)

        root = QHBoxLayout(self)
        root.setContentsMargins(10, 10, 10, 10)
        root.setSpacing(10)

        self.quick = QuickActions(manager, self)
        # 220 是算出来的下限，不是拍脑袋：2 列时每格 = (220-20边距-6间距)/2 = 97px，
        # 而最宽的「最近任务」9pt 下 68px + QSS 左右 padding 22px = 90px，留 7px 余量。
        # 200 宽时每格只有 87px < 90 → 会截断（用户反馈「文字显示不全」）。
        self.quick.setFixedWidth(220)
        root.addWidget(self.quick)

        mid = QVBoxLayout()
        mid.setContentsMargins(0, 0, 0, 0)
        mid.setSpacing(8)
        # 播放器**固定高度、钉在最上面**：下面的通知再多、再展开滚动，它都不动
        self.player = NowPlayingCard(manager, self)
        mid.addWidget(self.player, 0)
        # ⚠️ 通知块没通知时会**整块隐藏**（需求）。所以不能直接把它塞进 mid ——
        # 隐藏后这一栏就没有可拉伸的项了，Qt 会把播放器推到垂直中间，
        # 用户看到的正是「没有固定到最上面」。
        # 用一个**始终存在**的宿主容器占住剩余空间，把通知块放在它的顶部。
        notif_host = QWidget(self)
        nh = QVBoxLayout(notif_host)
        nh.setContentsMargins(0, 0, 0, 0)
        nh.setSpacing(0)
        self.notifs = NotifPanel(manager, self)
        nh.addWidget(self.notifs, 0)
        nh.addStretch(1)
        mid.addWidget(notif_host, 1)
        root.addLayout(mid, 1)

        self.launcher = AppLauncher(manager, self)
        self.launcher.setFixedWidth(224)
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
        # 手机状态里带 notif_access → 决定通知块显示"列表"还是"去授予权限"提示
        try:
            m.phone_status_received.connect(self._on_phone_status)
        except Exception:
            pass

    def _on_phone_status(self, body):
        try:
            if "notif_access" in (body or {}):
                self.notifs.set_notif_access(body.get("notif_access"))
        except Exception:
            pass

    def resizeEvent(self, ev):
        """窗口尺寸变了 → 通知区要重算能显示几条。

        为什么必须在这里：通知区是「跟着内容走高」的，它的尺寸通常不变，
        只监听它自己收不到 resize；真正的高度预算来自 `notif_host`
        （占剩余空间的容器），而它的高度由本窗口决定。所以只能从窗口这一层通知。
        """
        super().resizeEvent(ev)
        try:
            self.notifs.on_panel_resized()
        except Exception:
            pass

    def showEvent(self, ev):
        super().showEvent(ev)
        # 标题栏跟着主题走（深色主题下要是白底黑字会非常刺眼）。
        # 每次显示都重设一遍：主题可能在面板隐藏期间被改过。
        try:
            from styles import apply_dark_title_bar
            apply_dark_title_bar(self)
        except Exception:
            pass
        # 回填最近一次「正在播放」：面板可能是后打开的，先用手上这份立刻显示
        last = getattr(self.manager, "last_now_playing", None)
        if last:
            try:
                self.player.set_now_playing(last)
            except Exception:
                pass
        # 再主动让手机立刻重报一次（忽略去重）—— 手机只在曲目/播放态变化时上报，
        # 平时可能几十秒都没消息，干等会让面板一直空着。
        try:
            self.manager.send_command("get_now_playing")
        except Exception:
            pass
        # 打开时拉一次应用列表（没连手机就什么也不做，别报错）
        if not self.launcher._loaded:
            QTimer.singleShot(300, self.launcher.request)
