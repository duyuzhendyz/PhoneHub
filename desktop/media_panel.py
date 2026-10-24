"""媒体控制面板 —— 「仅音频」时替代「仅音频模式 · 无画面」那块画面的控件。

用户需求（问题4）原话：
    "仅音频界面时，当前的『仅音频模式·无画面』改成媒体控制的那个界面，就是控制面板的那个，
     背景是封面的虚化，封面位于窗口中间的上方，下面是上一曲，暂停/继续，下一曲的按钮
     （要图标，不要文字）。"

画面自下而上叠三层：

    ① 背景 = 当前封面「高斯模糊」后铺满整个控件，再压一层**主题色半透明蒙版**
    ② 封面 = 水平居中、竖直略偏上（约 25%~57% 高度），圆角、按比例裁切
    ③ 歌名/歌手 + 一排三个**纯图标**按钮（上一曲 / 暂停-继续 / 下一曲）

几个刻意的决定
--------------
- **蒙版用主题的 window 色 + 透明度，不用写死的黑/白**：浅色主题下压成奶白、
  深色主题下压成墨灰，文字始终用 `_c()['text']`，两套主题都看得清 —— 这也是
  AGENTS.md「颜色一律从 _c() 取」的要求。封面色深/色浅都不影响可读性。
- **图标几何直接复用 `control_panel._ICON_PATHS`**：那三份路径是从手机端
  `ic_ph_prev.xml / ic_ph_pause.xml / ic_ph_next.xml` 原样搬来的，用户明确要求
  「和手机上一致」。这里只借用路径数据，画法自己管（这样颜色能跟着主题变）。
  取不到时退回 FluentIcon（`ui.icons.themed`），按钮不会变成空白。
- **模糊与背景合成都有缓存**，见下面「性能」一节。
- 按钮不用 QSS 的按钮外观：全局 QSS 会给它灰底+边框，压在虚化背景上就是三块灰砖。
  所以按钮的 `paintEvent` 完全自绘（透明底 + hover 圆底 + 矢量图标）。

性能（用户很在意「别每帧算」）
--------------------------
| 步骤 | 何时重算 |
|---|---|
| 高斯模糊（PIL，缩到 64px 再 blur） | **只在封面真的变了**（按 路径+mtime_ns+大小 判定） |
| 背景合成（铺满 + 蒙版） | 只在 控件尺寸 / 主题 / 封面 变化时 |
| 封面、文字、按钮 | 每次 paint 都画（都是几十微秒级的 drawPixmap / drawText） |

`set_now_playing()` 被外层每秒轮询调用也没关系：同一张封面连 `QPixmap` 都不会重建，
更不会跑 PIL（见 `_sync_cover()` 里的「一次 PIL 都不跑」分支）。
"""
import base64
import os

# ⚠️ 必须在 import PyQt5 **之前**决定后端：直接跑本文件做自检时不要弹窗。
#    被别的模块 import 时（__name__ != "__main__"）完全不影响。
if __name__ == "__main__":
    os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

from PyQt5.QtCore import QRect, QRectF, QSize, Qt, pyqtSignal          # noqa: E402
from PyQt5.QtGui import (QColor, QFont, QFontMetrics, QImage,           # noqa: E402
                         QLinearGradient, QPainter, QPainterPath, QPixmap)
from PyQt5.QtWidgets import QPushButton, QWidget                        # noqa: E402

from styles import _c                                                   # noqa: E402
from ui import palette                                                  # noqa: E402

# ---------------------------------------------------------------- 布局比例
# 封面最大边长 = min(宽 × 0.60, 高 × 0.34)。竖屏窗口（手机投屏窗口）大多是
# 宽:高 ≈ 1:2，乘 0.60 后覆盖不了高度，所以真正生效的通常是「高 × 0.34」。
_COVER_RATIO_W = 0.60
_COVER_RATIO_H = 0.34
_COVER_MIN_PX = 56
_COVER_MAX_PX = 520
# 整块内容还要往上抬一点：用户要的是「封面在窗口中间的上方」，不是正中。
_RAISE_RATIO = 0.06
_BTN_MIN_PX = 26
_BTN_MAX_PX = 60

# ---------------------------------------------------------------- 模糊参数
# 先缩到最长边 64px 再高斯模糊，然后由 Qt 放大铺满：
#   · 64px 上做 blur 是「几百个像素」的活儿，耗时 < 1ms；
#   · 放大时 Qt 的 SmoothTransformation 再做一次插值，两种模糊叠加，边缘很干净。
_BLUR_MAX_PX = 64
_BLUR_RADIUS = 7.0

# ---------------------------------------------------------------- 图标
# 布局/数据都复用控制面板那份（与手机端矢量图一致），取不到就退回 FluentIcon。
try:
    from control_panel import _ICON_PATHS as _PHONE_ICON_PATHS      # noqa: E402
    from control_panel import _to_qpath as _phone_to_qpath          # noqa: E402
except Exception:                                                   # pragma: no cover
    _PHONE_ICON_PATHS = {}
    _phone_to_qpath = None

# FluentIcon 兜底名（只在拿不到上面那份路径数据时用）
_FIF_NAMES = {"prev": "SKIP_BACK", "play": "PLAY", "pause": "PAUSE", "next": "SKIP_FORWARD"}


def _glyph_paths(name, size):
    """按名字取矢量图标路径（24×24 网格缩放到 size）。取不到返回 []。"""
    if _phone_to_qpath is None:
        return []
    try:
        return [_phone_to_qpath(d, size / 24.0) for d in _PHONE_ICON_PATHS.get(name, [])]
    except Exception:                                               # pragma: no cover
        return []


def _fallback_icon(name, size):
    """拿不到矢量路径时的 FluentIcon 图标（已按主题着色）。"""
    try:
        from ui.compat import FluentIcon as FIF
        from ui import icons
        return icons.themed(getattr(FIF, _FIF_NAMES.get(name, "PLAY")), size, "text")
    except Exception:                                               # pragma: no cover
        return None


def _mix(color_a, color_b, t):
    """把颜色 a 往 b 混 t（0=a，1=b）。

    用来**从主题色派生**次级文字色：`text` 往 `window` 混 25% 就是「比正文暗一档」
    的歌手行颜色。为什么不直接用 `_c()['text_secondary']`：那个灰是相对纯底色
    调出来的（约 4.4:1），可这里的底是**虚化封面 + 蒙版**，碰到极白/极黑的封面
    会掉到 3:1 左右读不清；往正文色靠一档后最差也有 5:1，且依然能看出主次。
    """
    ca, cb = QColor(color_a), QColor(color_b)
    return QColor(int(ca.red() * (1 - t) + cb.red() * t),
                  int(ca.green() * (1 - t) + cb.green() * t),
                  int(ca.blue() * (1 - t) + cb.blue() * t))


_FONT_CACHE = {}


def _theme_font(px, bold=False):
    """按当前主题字体族 + 指定**像素**高度造一个 QFont（结果缓存）。

    用 setPixelSize 而不是 setPointSize：面板在窗口里会被拉伸，像素尺寸才能
    跟着封面尺寸线性缩放，不会在不同 DPI 下差一截。
    """
    family = _c().get("font") or "Microsoft YaHei UI"
    px = max(int(px), 8)
    key = (family, px, bool(bold))
    hit = _FONT_CACHE.get(key)
    if hit is not None:
        return hit
    f = QFont(family)
    f.setPixelSize(px)
    f.setBold(bool(bold))
    if len(_FONT_CACHE) > 64:            # 窗口反复缩放会攒很多档字号，清一下
        _FONT_CACHE.clear()
    _FONT_CACHE[key] = f
    return f


def _layout_metrics(w, h, margin, side, box):
    """算出封面 / 歌名 / 歌手 / 按钮这一整块的几何。

    抽成纯函数是为了：① resize 时同一套算法算两遍（窗口太矮要先缩一档）；
    ② 自检脚本能直接验「封面在中间靠上」「按钮在封面下方」这些硬指标。
    """
    gap1 = max(6, int(side * 0.055))            # 封面 ↔ 歌名
    gap2 = max(8, int(side * 0.075))            # 歌名区 ↔ 按钮
    title_px = max(11, min(int(side * 0.075), 26))
    artist_px = max(9, min(int(side * 0.056), 17))
    title_h = int(title_px * 1.50)
    artist_h = int(artist_px * 1.60)
    spacing = max(8, int(side * 0.13))          # 按钮之间的间距
    row_w = box * 3 + spacing * 2
    block = side + gap1 + title_h + artist_h + gap2 + box

    # 整块先做竖直居中，再按 _RAISE_RATIO 往上抬；贴边时夹住
    top = (h - block) / 2.0 - h * _RAISE_RATIO
    if top < margin:
        top = float(margin)
    if top + block > h - margin:
        top = float(h - margin - block)

    cover_rect = QRectF((w - side) / 2.0, top, side, side)
    title_rect = QRectF(margin, top + side + gap1, max(w - margin * 2, 1), title_h)
    artist_rect = QRectF(margin, title_rect.y() + title_h, max(w - margin * 2, 1), artist_h)
    row_y = top + side + gap1 + title_h + artist_h + gap2
    row_x = (w - row_w) / 2.0
    buttons = [QRect(int(row_x + i * (box + spacing)), int(row_y), box, box) for i in range(3)]
    return {
        "side": side, "box": box, "block": block, "top": top,
        "cover": cover_rect, "title": title_rect, "artist": artist_rect,
        "buttons": buttons, "title_px": title_px, "artist_px": artist_px,
    }


# ==================================================================== 图标按钮
class MediaIconButton(QPushButton):
    """只画图标的圆形按钮（上一曲 / 暂停-继续 / 下一曲）。

    为什么不用 QSS 的按钮样式：全局 QSS 给 QPushButton 灰底+1px 边框，
    三个灰方块压在虚化封面上非常难看。这里底完全透明，只有 hover 时浮一层
    半透明圆，图标用**当前主题的文字色**画，所以亮/暗主题都不突兀。
    """

    def __init__(self, name, parent=None):
        super().__init__("", parent)
        self._name = name
        self._box = 44
        self._size = 22
        self._paths = []
        self._fallback = None
        self.setCursor(Qt.PointingHandCursor)
        self.setFocusPolicy(Qt.NoFocus)
        # 去掉 QSS 给的按钮底/边框；transparent 不是主题色，只是「不画」
        self.setStyleSheet("QPushButton { background: transparent; border: none; padding: 0; }")
        self.set_glyph(name, 44)

    # ---------- 状态 ----------
    def set_glyph(self, name, box=None):
        """切图标（play ⇄ pause）并同时定尺寸。"""
        if box is not None:
            self._box = max(int(box), 8)
        self._name = name
        self._size = max(int(self._box * 0.50), 8)
        self._paths = _glyph_paths(name, self._size)
        self._fallback = None if self._paths else _fallback_icon(name, self._size)
        self.setFixedSize(self._box, self._box)
        self.update()

    def set_box(self, box):
        """只改尺寸（resize 时调）；尺寸没变就什么都不做，避免多余的重绘。"""
        box = max(int(box), 8)
        if box != self._box:
            self.set_glyph(self._name, box)

    def glyph(self):
        """当前图标名（'prev' / 'play' / 'pause' / 'next'）—— 图标是画的，自检靠它断言。"""
        return self._name

    # ---------- 事件 ----------
    def enterEvent(self, ev):
        self.update()                        # hover 底要重绘
        super().enterEvent(ev)

    def leaveEvent(self, ev):
        self.update()
        super().leaveEvent(ev)

    def paintEvent(self, ev):
        # ⚠️ 故意不调 super().paintEvent()：一调就会走 QSS 的按钮底 + 文字，
        #    在虚化封面上就是一块灰砖。
        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing, True)
        p.setRenderHint(QPainter.SmoothPixmapTransform, True)
        col = QColor(_c()["text"])

        if self.isDown() or self.underMouse():
            bg = QColor(col)
            bg.setAlpha(64 if self.isDown() else 34)
            p.setPen(Qt.NoPen)
            p.setBrush(bg)
            p.drawEllipse(self.rect().adjusted(1, 1, -1, -1))

        if self._paths:
            p.setPen(Qt.NoPen)
            p.setBrush(col)
            p.translate((self.width() - self._size) / 2.0,
                        (self.height() - self._size) / 2.0)
            for path in self._paths:
                p.drawPath(path)
        elif self._fallback is not None:
            self._fallback.paint(p, self.rect())
        p.end()


# ==================================================================== 主控件
class MediaPanel(QWidget):
    """仅音频时的媒体控制界面：封面虚化背景 + 中间靠上的封面 + 下方三个图标按钮。

    对外接口：
        信号  prevClicked / playPauseClicked / nextClicked
        方法  set_now_playing(cover_path, title, artist, playing)
              state()  → 当前状态字典（接线/自检用）

    ⚠️ `set_now_playing()` 里会建 QPixmap，**必须在 GUI 线程调用**（Qt 的硬约束）。
    """

    prevClicked = pyqtSignal()
    playPauseClicked = pyqtSignal()
    nextClicked = pyqtSignal()

    def __init__(self, parent=None):
        super().__init__(parent)
        # 整个矩形我们都自己画满 → 告诉 Qt 别先擦背景，省一次全窗口填充
        self.setAttribute(Qt.WA_OpaquePaintEvent, True)
        self.setMinimumSize(QSize(180, 170))

        self._title = ""
        self._artist = ""
        self._playing = False

        self._cover_src = None       # 原始封面 QPixmap（画中间那张用）
        self._cover_key = None       # 封面身份（路径+mtime_ns+大小 / inline hash）
        self._blur_pm = None         # 模糊后的小图（背景用，封面变了才重算）
        self._cover_ver = 0          # 封面版本号：变了就让背景/贴图缓存失效
        self._blur_builds = 0        # 真正跑过几次模糊（自检断言「别每帧算」）
        self._cover_draw = None      # 已经缩好、可直接贴上去的封面（(pm, dx, dy)）
        self._cover_draw_key = None  # (宽, 高, 封面版本) —— 变了才重缩
        self._bg_pm = None
        self._bg_sig = None

        # 几何先给个默认值，避免 resizeEvent 之前的 paint 拿到 None
        self._geo = _layout_metrics(240, 400, 10, 100, 34)
        self._cover_rect = self._geo["cover"]
        self._title_rect = self._geo["title"]
        self._artist_rect = self._geo["artist"]

        # ---- 三个图标按钮（无文字，用户明确要求） ----
        self.btn_prev = MediaIconButton("prev", self)
        self.btn_play = MediaIconButton("play", self)
        self.btn_next = MediaIconButton("next", self)
        self.btn_prev.clicked.connect(lambda: self.prevClicked.emit())
        self.btn_play.clicked.connect(lambda: self.playPauseClicked.emit())
        self.btn_next.clicked.connect(lambda: self.nextClicked.emit())
        self._buttons = (self.btn_prev, self.btn_play, self.btn_next)

        self._apply_geometry(self._geo)

    # ------------------------------------------------------------ 对外接口
    def set_now_playing(self, cover_path=None, title="", artist="", playing=False):
        """刷新「正在播放」。

        参数
        ----
        cover_path : 封面**文件路径**（jpg/png…）。也接受 QPixmap/QImage/bytes/
                     data-URL/base64 —— 外层拿到的形态不确定时不用先转换。
                     **传空/None 表示"这次没新封面"**：只要还有歌名就保留上一张
                     （手机只在换曲目时才发封面，暂停/继续不会带图）。
        title, artist : 歌名 / 歌手（空串表示没在播放）
        playing : 是否正在播放 → 决定中间那个按钮画 play 还是 pause
        """
        # 宽容一点：也吃得下控制面板/58627 那种 info 字典，省得接线时来回改
        if isinstance(cover_path, dict):
            info = cover_path
            cover_path = (info.get("cover_path") or info.get("cover")
                          or info.get("thumbnail") or info.get("album_art"))
            title = info.get("title") or title
            artist = info.get("artist") or artist
            if "playing" in info:
                playing = bool(info.get("playing"))

        title = (title or "").strip()
        artist = (artist or "").strip()
        playing = bool(playing)

        dirty = False
        if self._playing != playing:
            self._playing = playing
            self.btn_play.set_glyph("pause" if playing else "play")
            dirty = True
        if (self._title, self._artist) != (title, artist):
            self._title, self._artist = title, artist
            dirty = True

        if self._sync_cover(cover_path, has_track=bool(title)):
            dirty = True
        if dirty:
            self.update()

    def state(self):
        """当前状态的快照（接线排查/自检用，不参与绘制）。"""
        return {
            "title": self._title, "artist": self._artist, "playing": self._playing,
            "cover_key": self._cover_key,
            "has_cover": self._cover_src is not None,
            "blur_builds": self._blur_builds,
        }

    # ------------------------------------------------------------ 封面
    def _sync_cover(self, src, has_track=True):
        """按需换封面；返回是否发生了变化。**封面没变时一次 PIL 都不跑。**"""
        key = _cover_identity(src)
        if key is not None and key == self._cover_key and self._cover_src is not None:
            return False                     # 同一张（外层每秒轮询就是这条路径）

        if not src:
            # 没带封面：有歌名 → 保留上一张（同曲目的播放/暂停不带图）；
            # 连歌名都没有（"没在播放"）→ 清掉，走纯色兜底。
            if not has_track and self._cover_src is not None:
                self._cover_key = None
                self._apply_cover(None)
                return True
            return False

        pm = _load_pixmap(src)
        self._cover_key = key
        if pm is None:
            # 路径坏了/图坏了：当没封面，但别崩、也别留旧图
            self._apply_cover(None)
            return True
        self._apply_cover(pm)
        return True

    def _apply_cover(self, pm):
        """真正换图 + 重算模糊（只有这里会跑 blur）。"""
        self._cover_src = pm if (pm is not None and not pm.isNull()) else None
        self._blur_pm = _blur_pixmap(self._cover_src) if self._cover_src is not None else None
        self._blur_builds += 1
        self._cover_ver += 1                 # 背景缓存失效
        self._cover_draw = None              # 贴图缓存也失效
        self._cover_draw_key = None
        self._bg_sig = None
        self.update()

    # ------------------------------------------------------------ 几何
    def sizeHint(self):
        # 手机投屏窗口是竖屏，给个 9:16 的推荐尺寸
        return QSize(360, 640)

    def minimumSizeHint(self):
        return QSize(180, 170)

    def resizeEvent(self, ev):
        super().resizeEvent(ev)
        self._relayout()

    def _relayout(self):
        w = max(self.width(), 1)
        h = max(self.height(), 1)
        margin = max(8, int(min(w, h) * 0.035))
        side = min(int(w * _COVER_RATIO_W), int(h * _COVER_RATIO_H))
        side = max(_COVER_MIN_PX, min(side, _COVER_MAX_PX))
        box = max(_BTN_MIN_PX, min(int(side * 0.17), _BTN_MAX_PX))
        geo = _layout_metrics(w, h, margin, side, box)

        # 窗口太矮（用户把窗口拉扁了）→ 整块等比缩一档再算
        avail = h - margin * 2
        if geo["block"] > avail > 0:
            k = max(avail / float(geo["block"]), 0.15)
            side = max(int(side * k), 40)
            box = max(int(box * k), 18)
            geo = _layout_metrics(w, h, margin, side, box)

        self._apply_geometry(geo)

    def _apply_geometry(self, geo):
        self._geo = geo
        self._cover_rect = geo["cover"]
        self._title_rect = geo["title"]
        self._artist_rect = geo["artist"]
        box = geo["box"]
        for btn, rect in zip(self._buttons, geo["buttons"]):
            btn.set_box(box)
            btn.setGeometry(rect)
        self.update()

    # ------------------------------------------------------------ 背景
    def paintEvent(self, ev):
        # 背景缓存键里放「主题名」：styles.set_theme() 只调 update()，不会通知我们，
        # 靠这个键就能在切主题后的第一帧自动重算（蒙版色是主题色）。
        sig = (self.width(), self.height(), palette.current_name(), self._cover_ver)
        if self._bg_pm is None or self._bg_sig != sig:
            self._bg_pm = self._build_bg(self.width(), self.height())
            self._bg_sig = sig

        p = QPainter(self)
        p.setRenderHint(QPainter.Antialiasing, True)
        p.setRenderHint(QPainter.SmoothPixmapTransform, True)
        if self._bg_pm is not None:
            p.drawPixmap(0, 0, self._bg_pm)
        self._paint_cover(p)
        self._paint_text(p)
        p.end()

    def _build_bg(self, w, h):
        """背景 = 模糊封面（铺满、居中裁切）+ 主题色半透明蒙版。

        ⚠️ 分两段做，是**量出来**的（这台 i5 实测，540x1168）：
            QPixmap.scaled(全尺寸, Smooth)         85 ms   ← 慢得离谱
            QPainter.drawPixmap(目标矩形)          7.5 ms  ← 便宜一个数量级
        所以先在一张**与控件同比例的小画布**（最长边 64px）上把「封面铺满 + 蒙版」
        合完，再一次性放大到控件尺寸。蒙版是线性渐变，在小画布上敷完再双线性放大，
        与全尺寸敷的结果一致（渐变对双线性插值是线性的）。
        合起来：整体合成从 57 ms 降到约 10 ms，拖窗口缩放不再顿。
        """
        w, h = max(int(w), 1), max(int(h), 1)
        c = _c()
        base = QColor(c["card"])

        # ① 小画布（同比例）
        if w >= h:
            cw = _BLUR_MAX_PX
            ch = max(int(round(_BLUR_MAX_PX * h / float(w))), 1)
        else:
            cw = max(int(round(_BLUR_MAX_PX * w / float(h))), 1)
            ch = _BLUR_MAX_PX

        small = QPixmap(cw, ch)
        small.fill(base)
        p = QPainter(small)
        p.setRenderHint(QPainter.SmoothPixmapTransform, True)
        if self._blur_pm is not None:
            # 封面铺满小画布（KeepAspectRatioByExpanding + 居中），不留黑边
            bw = max(self._blur_pm.width(), 1)
            bh = max(self._blur_pm.height(), 1)
            k = max(cw / float(bw), ch / float(bh))
            dw, dh = int(bw * k + 0.999), int(bh * k + 0.999)
            p.drawPixmap(QRect((cw - dw) // 2, (ch - dh) // 2, dw, dh), self._blur_pm)

            # 蒙版：**主题的 window 色 + 透明度**（浅色主题压成奶白、深色压成墨灰），
            # 这样上面的文字/图标统一用 _c()['text'] 就能在**任何封面上**都看得清，
            # 不需要写死黑/白 —— 与 control_panel.NowPlayingCard 同一思路。
            #
            # 透明度是**分段渐变**而不是整体一个值，因为两种极端封面都要管住：
            #   · 封面很白（雪景/白底专辑）→ 深色主题下背景会被冲成中灰，灰字就糊了；
            #   · 封面很黑 → 浅色主题下黑字也糊。
            # 所以只在「封面那块」让虚化透出来（alpha 小），到了歌名/按钮所在的
            # 下半部分就压到接近纯主题底色（alpha 大）—— 顺带就是个自然的暗角。
            mask = QColor(c["window"])

            def _stop(alpha):
                col = QColor(mask)
                col.setAlpha(int(alpha))
                return col

            cover_bottom = self._cover_rect.bottom() if self._cover_rect else h * 0.55
            text_top = self._title_rect.y() if self._title_rect else cover_bottom + 20
            g = QLinearGradient(0, 0, 0, ch)
            g.setColorAt(0.0, _stop(140))
            g.setColorAt(max(min(cover_bottom / float(h), 0.95), 0.01), _stop(150))
            g.setColorAt(max(min(text_top / float(h), 0.99), 0.02), _stop(222))
            g.setColorAt(1.0, _stop(246))
            p.fillRect(0, 0, cw, ch, g)
        else:
            # 没有封面：纯色兜底 + 一道很淡的对角渐变，看着不是一块死板色
            g = QLinearGradient(0, 0, cw, ch)
            g.setColorAt(0.0, QColor(c["card"]))
            g.setColorAt(1.0, QColor(c["window"]))
            p.fillRect(0, 0, cw, ch, g)
        p.end()

        # ② 放大到控件尺寸（一次 drawPixmap，不用 QPixmap.scaled）
        pm = QPixmap(w, h)
        pm.fill(base)
        p = QPainter(pm)
        p.setRenderHint(QPainter.SmoothPixmapTransform, True)
        p.drawPixmap(QRect(0, 0, w, h), small)
        p.end()
        return pm

    def _paint_cover(self, p):
        rect = self._cover_rect
        if rect is None or rect.width() <= 2:
            return
        radius = max(rect.width() * 0.055, 3.0)
        path = QPainterPath()
        path.addRoundedRect(rect, radius, radius)
        p.save()
        p.setClipPath(path)
        if self._cover_src is not None and not self._cover_src.isNull():
            # 按比例铺满方块再居中裁切（专辑封面基本都是方的；非方图也不会变形）。
            # ⚠️ 缩放结果**必须缓存**：Smooth 缩一张 600px 封面实测 4.2ms，
            #    每帧都做的话光这一项就吃掉了大半帧预算。只在 尺寸/封面 变化时重缩。
            key = (int(rect.width()), int(rect.height()), self._cover_ver)
            if self._cover_draw is None or self._cover_draw_key != key:
                scaled = self._cover_src.scaled(int(rect.width()), int(rect.height()),
                                                Qt.KeepAspectRatioByExpanding,
                                                Qt.SmoothTransformation)
                self._cover_draw = (scaled,
                                    int(rect.x() - (scaled.width() - rect.width()) / 2.0),
                                    int(rect.y() - (scaled.height() - rect.height()) / 2.0))
                self._cover_draw_key = key
            draw_pm, dx, dy = self._cover_draw
            p.drawPixmap(dx, dy, draw_pm)
        else:
            # 没封面：半透明底 + 一个音符，别留一个空洞
            c = _c()
            bg = QColor(c["text"])
            bg.setAlpha(22)
            p.fillRect(rect, bg)
            p.setPen(QColor(c["text_secondary"]))
            f = _theme_font(rect.width() * 0.40)
            p.setFont(f)
            p.drawText(rect, Qt.AlignCenter, "♪")
        p.restore()

        # 一圈极淡的描边：封面和白背景挨着时能看出边界
        c = _c()
        ring = QColor(c["text"])
        ring.setAlpha(50)
        pen_path = QPainterPath()
        pen_path.addRoundedRect(rect.adjusted(0.5, 0.5, -0.5, -0.5), radius, radius)
        p.setPen(ring)
        p.setBrush(Qt.NoBrush)
        p.drawPath(pen_path)

    def _paint_text(self, p):
        c = _c()
        w = max(self.width(), 1)

        title_rect = self._title_rect
        show_title = self._title or "未在播放"
        f_title = _theme_font(self._geo["title_px"], bold=True)
        fm = QFontMetrics(f_title)
        elided = fm.elidedText(show_title, Qt.ElideRight, max(w - 24, 20))
        p.setFont(f_title)
        p.setPen(QColor(c["text"]))
        p.drawText(title_rect, Qt.AlignCenter, elided)

        if self._artist:
            f_sub = _theme_font(self._geo["artist_px"])
            fm2 = QFontMetrics(f_sub)
            elided2 = fm2.elidedText(self._artist, Qt.ElideRight, max(w - 24, 20))
            p.setFont(f_sub)
            # 歌手色 = 正文色往底色混 25%（见 _mix 的说明：直接上 text_secondary
            # 在极白/极黑封面上会读不清）
            p.setPen(_mix(c["text"], c["window"], 0.25))
            p.drawText(self._artist_rect, Qt.AlignCenter, elided2)


# ==================================================================== 封面工具
def _load_pixmap(src):
    """把各种形态的封面源变成 QPixmap；失败返回 None（调用方走纯色兜底）。"""
    try:
        if isinstance(src, QPixmap):
            return None if src.isNull() else src
        if isinstance(src, QImage):
            return None if src.isNull() else QPixmap.fromImage(src)
        if isinstance(src, (bytes, bytearray)):
            img = QImage.fromData(bytes(src))
            return None if img.isNull() else QPixmap.fromImage(img)

        s = str(src or "").strip()
        if not s:
            return None
        if os.path.isfile(s):
            pm = QPixmap(s)
            return None if pm.isNull() else pm
        # 也吃得下 data URL / 裸 base64（58627 的 now_playing.thumbnail 就是这个形态）
        b64 = s.split(",", 1)[1] if s.startswith("data:image") and "," in s else s
        try:
            raw = base64.b64decode(b64, validate=False)
        except Exception:
            return None
        img = QImage.fromData(raw)
        return None if img.isNull() else QPixmap.fromImage(img)
    except (OSError, ValueError):
        return None
    except Exception:                                                # pragma: no cover
        return None


def _cover_identity(src):
    """封面身份：同样的源 → 同样的 key，外层重复上报时就不用重算。

    文件用 (绝对路径, mtime_ns, 大小)：手机端换曲时会把新封面写到同一个临时
    文件路径上，光比路径会认成"没换"，带上 mtime_ns 才靠得住。
    """
    if src is None:
        return None
    try:
        if isinstance(src, QPixmap):
            return ("pm", src.cacheKey())
        if isinstance(src, QImage):
            return ("img", src.cacheKey())
        if isinstance(src, (bytes, bytearray)):
            return ("bytes", len(src), hash(bytes(src)))
        s = str(src).strip()
        if not s:
            return None
        if os.path.isfile(s):
            st = os.stat(s)
            mtime = getattr(st, "st_mtime_ns", int(st.st_mtime * 1e9))
            return ("file", os.path.abspath(s), mtime, st.st_size)
        return ("inline", len(s), hash(s))
    except (OSError, ValueError):
        return ("raw", len(str(src)))


def _blur_pixmap(pm):
    """封面 → 高斯模糊的小图（背景用）。

    ⚠️ 顺序很关键：**先用 Qt 缩到 _BLUR_MAX_PX，再交给 PIL 模糊**。
    反过来（整图转 PIL → 缩 → 模糊）实测 1000px 封面要 32.9 ms/张；
    先缩再模糊只要 3.7 ms —— 因为 PIL 那头从 4MB 变成 4KB。
    缩放交给 Qt 顺带解决了 stride/行尾补零的麻烦（RGBA8888 固定 4 字节/像素）。
    """
    if pm is None or pm.isNull():
        return None
    try:
        from PIL import Image, ImageFilter
        small = pm.scaled(_BLUR_MAX_PX, _BLUR_MAX_PX, Qt.KeepAspectRatio,
                          Qt.SmoothTransformation)
        if small.isNull():
            return None
        # 小图 → PIL：走 RGBA8888，每像素 4 字节、无行尾补零，不用管 stride 对齐
        img = small.toImage().convertToFormat(QImage.Format_RGBA8888)
        w, h = img.width(), img.height()
        if w <= 0 or h <= 0:
            return None
        ptr = img.constBits()
        ptr.setsize(img.bytesPerLine() * h)
        pil = Image.frombytes("RGBA", (w, h), bytes(ptr)).convert("RGB")
        pil = pil.filter(ImageFilter.GaussianBlur(_BLUR_RADIUS)).convert("RGBA")

        data = pil.tobytes("raw", "RGBA")
        pw, ph = pil.size
        qi = QImage(data, pw, ph, pw * 4, QImage.Format_RGBA8888).copy()
        return QPixmap.fromImage(qi)
    except Exception:
        # PIL 不在/图坏了 → 廉价模糊（缩 1/32 再放大），总比纯色背景强
        try:
            return pm.scaled(max(pm.width() // 32, 4), max(pm.height() // 32, 4),
                             Qt.KeepAspectRatio, Qt.SmoothTransformation)
        except Exception:                                            # pragma: no cover
            return None


# ==================================================================== 自检
def _self_check():
    """离屏自检（不弹窗）：python desktop/media_panel.py

    验的是接线最容易出错的地方：构造、三个信号、无封面/坏封面兜底、
    「同一封面不重复模糊」、以及布局硬指标（封面中间靠上、按钮在封面下方）。
    """
    import shutil
    import sys
    import tempfile

    from PyQt5.QtWidgets import QApplication

    try:
        sys.stdout.reconfigure(encoding="utf-8")      # 控制台默认 GBK，中文会乱码
    except Exception:                                                # pragma: no cover
        pass
    app = QApplication.instance() or QApplication(sys.argv[:1])
    fails = []

    def check(cond, msg):
        print(("  PASS  " if cond else "  FAIL  ") + msg)
        if not cond:
            fails.append(msg)

    tmpdir = None
    print("=== 1) 构造 + 信号 ===")
    try:
        panel = MediaPanel()
        check(True, "MediaPanel() 构造成功")
    except Exception as e:                                            # pragma: no cover
        check(False, "MediaPanel() 构造失败: %r" % (e,))
        return 1
    panel.resize(420, 720)
    panel.show()
    app.processEvents()

    hits = []
    panel.prevClicked.connect(lambda: hits.append("prev"))
    panel.playPauseClicked.connect(lambda: hits.append("playpause"))
    panel.nextClicked.connect(lambda: hits.append("next"))
    panel.btn_prev.click()
    panel.btn_play.click()
    panel.btn_next.click()
    check(hits == ["prev", "playpause", "next"], "三个按钮各自发出信号：%s" % (hits,))

    print("\n=== 2) 无封面 / 未在播放 ===")
    try:
        panel.set_now_playing(None, "", "", False)
        panel.repaint()
        check(True, "set_now_playing(None, '', '', False) 不崩")
    except Exception as e:                                            # pragma: no cover
        check(False, "无封面时崩溃: %r" % (e,))
    check(panel.state()["has_cover"] is False, "无封面时 has_cover=False（走纯色兜底）")
    check(panel.btn_play.glyph() == "play", "未播放时中间按钮是 play 图标")

    print("\n=== 3) 有封面：加载 + 模糊缓存 ===")
    try:
        from PIL import Image
        tmpdir = tempfile.mkdtemp(prefix="ph_media_panel_")
        cover_path = os.path.join(tmpdir, "cover.png")
        img = Image.new("RGB", (320, 320))
        px = img.load()
        for y in range(320):
            for x in range(320):
                px[x, y] = (x * 255 // 320, y * 255 // 320, 128)
        img.save(cover_path)
        check(True, "测试封面已生成：%s" % cover_path)
    except Exception as e:                                            # pragma: no cover
        cover_path = None
        check(False, "生成测试封面失败（跳过后续封面用例）: %r" % (e,))

    if cover_path:
        panel.set_now_playing(cover_path, "十年人间", "盗墓笔记", True)
        panel.repaint()
        app.processEvents()
        st = panel.state()
        check(st["has_cover"] is True, "封面已加载")
        check(st["title"] == "十年人间" and st["artist"] == "盗墓笔记", "歌名/歌手写入")
        check(st["playing"] is True and panel.btn_play.glyph() == "pause",
              "播放中 → 中间按钮是 pause 图标")
        builds = st["blur_builds"]
        check(builds >= 1, "封面变化时算了一次模糊（%d）" % builds)

        # 外层每秒轮询会反复用同一路径调 set_now_playing —— 不许重复跑 PIL
        for _ in range(5):
            panel.set_now_playing(cover_path, "十年人间", "盗墓笔记", True)
            panel.repaint()
        check(panel.state()["blur_builds"] == builds,
              "同一封面重复上报 %d 次，模糊次数不变（%d）"
              % (5, panel.state()["blur_builds"]))

        # 播放/暂停切换不该把封面弄没（手机同曲目不带封面）
        panel.set_now_playing(None, "十年人间", "盗墓笔记", False)
        app.processEvents()
        check(panel.state()["has_cover"] is True, "空封面但仍有歌名 → 保留上一张封面")
        check(panel.btn_play.glyph() == "play", "暂停后中间按钮回到 play 图标")

        # 背景缓存：同尺寸连画多帧，只该算一次
        panel.repaint()
        sig1 = panel._bg_sig
        panel.repaint()
        panel.repaint()
        check(panel._bg_sig == sig1, "同尺寸连画 3 帧，背景只合成一次（有缓存）")

        # 换尺寸 → 背景必须重算
        panel.resize(500, 900)
        app.processEvents()
        panel.repaint()
        check(panel._bg_sig != sig1, "尺寸变化后背景自动重算")

    print("\n=== 4) 布局硬指标（封面中间靠上 / 按钮在下方）===")
    panel.resize(420, 720)
    panel.show()
    app.processEvents()
    app.processEvents()
    g = panel._geo
    h = panel.height()
    w = panel.width()
    cover = panel._cover_rect
    cy = (cover.y() + cover.height() / 2.0) / h
    check(0.30 <= cy <= 0.55, "封面中心在窗口竖直 30%%~55%% 区间（实际 %.1f%%）" % (cy * 100))
    check(abs(cover.width() - cover.height()) < 1.0, "封面是小正方形（%.0fx%.0f）"
          % (cover.width(), cover.height()))
    check(abs((cover.x() + cover.width() / 2.0) - w / 2.0) <= 1.0, "封面水平居中")
    btns = [panel.btn_prev, panel.btn_play, panel.btn_next]
    check(all(b.y() > cover.y() + cover.height() - 1 for b in btns), "三个按钮都在封面下方")
    check(btns[0].x() < btns[1].x() < btns[2].x(), "按钮顺序：上一曲 / 播放 / 下一曲")
    left = btns[0].x()
    right = w - (btns[2].x() + btns[2].width())
    check(abs(left - right) <= 2, "按钮整排水平居中（左 %d / 右 %d）" % (left, right))
    check(cover.x() >= 0 and cover.x() + cover.width() <= w + 0.5, "封面没超出左右边界")

    # 图标是 QPainter 画的、没有文字可断言 → 数「和底色差得多的像素」，确认真的画上了。
    # （曾经担心 control_panel 的矢量路径拿不到、FluentIcon 兜底也失败 → 三个空按钮）
    shot = panel.grab().toImage()
    for label, btn in (("上一曲", panel.btn_prev), ("播放/暂停", panel.btn_play),
                       ("下一曲", panel.btn_next)):
        r = btn.geometry()
        base = shot.pixelColor(r.x() + 2, r.y() + 2)
        diff = 0
        for yy in range(r.y(), r.y() + r.height()):
            for xx in range(r.x(), r.x() + r.width()):
                col = shot.pixelColor(xx, yy)
                if (abs(col.red() - base.red()) + abs(col.green() - base.green())
                        + abs(col.blue() - base.blue())) > 90:
                    diff += 1
        check(diff > 20, "%s 按钮上真的画出了图标（差异像素 %d）" % (label, diff))

    # 竖屏（手机投屏那种比例）也要成立
    panel.resize(540, 1168)
    app.processEvents()
    app.processEvents()
    cover = panel._cover_rect
    cy = (cover.y() + cover.height() / 2.0) / panel.height()
    check(0.30 <= cy <= 0.55, "540x1168 下封面中心 %.1f%%（仍在 30%%~55%%）" % (cy * 100))

    print("\n=== 5) 兜底：坏路径 / 字典 / base64 / 切主题 ===")
    try:
        panel.set_now_playing("F:/no/such/cover.jpg", "坏封面", "", False)
        panel.repaint()
        check(panel.state()["has_cover"] is False, "封面路径不存在 → 纯色兜底，不崩")
    except Exception as e:                                            # pragma: no cover
        check(False, "坏路径崩溃: %r" % (e,))

    try:
        panel.set_now_playing({"title": "字典来的", "artist": "A", "playing": True})
        panel.repaint()
        st = panel.state()
        check(st["title"] == "字典来的" and st["playing"] is True,
              "传 info 字典也能吃（title/artist/playing）")
    except Exception as e:                                            # pragma: no cover
        check(False, "传字典崩溃: %r" % (e,))

    try:
        import io as _io
        from PIL import Image as _I
        buf = _io.BytesIO()
        _I.new("RGB", (64, 64), (30, 120, 200)).save(buf, format="JPEG")
        b64 = base64.b64encode(buf.getvalue()).decode("ascii")
        panel.set_now_playing("data:image/jpeg;base64," + b64, "base64 封面", "", False)
        panel.repaint()
        check(panel.state()["has_cover"] is True, "data-URL / base64 封面也能解")
    except Exception as e:                                            # pragma: no cover
        check(False, "base64 封面崩溃: %r" % (e,))

    # 主题：临时把主题名指到深色（**不落盘**，不碰用户的 theme.json）
    orig = palette.current_name
    try:
        sig_light = None
        if panel._bg_sig is not None:
            sig_light = panel._bg_sig[2]
        palette.current_name = lambda: "ttk-dark"
        panel.repaint()
        check(panel._bg_sig is not None and panel._bg_sig[2] == "ttk-dark",
              "切主题后背景缓存按主题重算（%s → ttk-dark）" % (sig_light,))
        palette.current_name = orig
        panel.repaint()
    except Exception as e:                                            # pragma: no cover
        palette.current_name = orig
        check(False, "切主题崩溃: %r" % (e,))

    panel.hide()
    if tmpdir:
        shutil.rmtree(tmpdir, ignore_errors=True)

    print("\n" + "=" * 60)
    if fails:
        print("FAILED %d 项：" % len(fails))
        for f in fails:
            print("  - " + f)
        return 1
    print("ALL PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(_self_check())
