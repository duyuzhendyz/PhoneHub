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
| 高斯模糊（PIL，缩到 192px 再 blur） | **只在封面真的变了**（按 路径+mtime_ns+大小 判定） |
| 背景合成（铺满 + 蒙版） | 只在 控件尺寸 / 主题 / 封面 变化时 |
| 封面、文字、按钮 | 每次 paint 都画（都是几十微秒级的 drawPixmap / drawText） |

`set_now_playing()` 被外层每秒轮询调用也没关系：同一张封面连 `QPixmap` 都不会重建，
更不会跑 PIL（见 `_sync_cover()` 里的「一次 PIL 都不跑」分支）。
"""
import base64
import os
import re

# ⚠️ 必须在 import PyQt5 **之前**决定后端：直接跑本文件做自检时不要弹窗。
#    被别的模块 import 时（__name__ != "__main__"）完全不影响。
if __name__ == "__main__":
    os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

from PyQt5.QtCore import QRect, QRectF, QSize, Qt, pyqtSignal          # noqa: E402
from PyQt5.QtGui import (QColor, QFont, QFontMetrics, QImage,           # noqa: E402
                         QLinearGradient, QPainter, QPainterPath, QPixmap)
from PyQt5.QtWidgets import QPushButton, QWidget                        # noqa: E402

from styles import _c, get_theme                                      # noqa: E402


def _theme_name():
    """当前主题名 —— **只**用来给背景缓存做失效键，不参与配色。

    ⚠️ 这里刻意**不** import `ui.palette`：AGENTS.md 规定 legacy 副本不许有 `ui/`
    层，而本文件要求**一字不差**地复制到 legacy 那份（两份必须同步，否则用户在
    legacy 里看到的还是老毛病）。`styles.get_theme()` 两边都有：主工程里它就是
    `palette.current_name()` 的转发，legacy 里读 qfluentwidgets 的主题。
    取不到就返回常量 —— 最坏情况是切主题后要等一次 resize 才重算背景，不会崩。
    """
    try:
        return str(get_theme())
    except Exception:                                                # pragma: no cover
        return "default"


# ---------------------------------------------------------------- 布局比例
# 封面最大边长 = min(宽 × 0.60, 高 × 0.34)。竖屏窗口（手机投屏窗口）大多是
# 宽:高 ≈ 1:2，乘 0.60 后覆盖不了高度，所以真正生效的通常是「高 × 0.34」。
_COVER_RATIO_W = 0.60
_COVER_RATIO_H = 0.34
_COVER_MIN_PX = 56
_COVER_MAX_PX = 520
# 整块内容还要往上抬一点：用户要的是「封面在窗口中间的上方」，不是正中。
_RAISE_RATIO = 0.06

# ⚠️ 2026-10-25 修（用户 #2：「上一曲 / 暂停 / 下一曲 三个控制按钮太小」）
# 原来是 `_BTN_MIN_PX = 26` + `box = side * 0.17`：竖屏 245x615 下 side=147，
# 0.17×147=24 → 夹到 26 → **三个按钮实际只有 26×26 px**（图标 13px，
# 实测整颗按钮里只有 32~36 个像素被画出图形），鼠标很难点、看着也像三个小点。
# 现在：地板 48（≥ 44 的可点面积是 Windows/macOS 触摸规范的常用下限），
# 上限 92，按封面边长 0.26 走；任何路径（含窗口被拉扁的等比缩小分支）
# 都不许低于 `_BTN_HIT_FLOOR = 44`。
_BTN_MIN_PX = 48
_BTN_MAX_PX = 92
_BTN_HIT_FLOOR = 44
_BTN_RATIO = 0.26          # 按钮边长 / 封面边长
_GLYPH_RATIO = 0.54        # 图标边长 / 按钮边长

# ---------------------------------------------------------------- 模糊参数
# 先缩到最长边 `_BLUR_SRC_PX` 再高斯模糊，然后由 Qt 在**同比例小画布**上合完
# 蒙版、再一次性放大铺满控件：
#   · 192px 上做 blur 是「几万个像素」的活儿，单次约 1~2 ms，只在换封面时做一次；
#   · 放大时 Qt 的 SmoothTransformation 再做一次插值，两种模糊叠加，边缘很干净。
#
# ⚠️ 2026-10-25 修（用户 #2：「背景虚化**不明显**」）：原来 `_BLUR_MAX_PX = 64`。
#    64px 的源铺到 245x615 的面板上是 9.6 倍放大，模糊细节全没了，只剩一片
#    色雾 —— 用户看到的就是"一块底色"，而不是"封面被虚化"。192px 放大后仍能
#    看出封面的色块结构（这就是"虚化明显"的观感），代价只有换封面时多 1~2ms。
_BLUR_SRC_PX = 192
_BLUR_RADIUS = 11.0
# 背景合成画布（铺封面 + 敷蒙版的那张小图，最后一次性放大到控件尺寸）。
_BG_CANVAS_PX = 192

# ---------------------------------------------------------------- 图标
# 四份 pathData **照搬手机端矢量图标**（24×24 viewport）：
#   app/src/main/res/drawable/ic_ph_prev.xml / ic_ph_pause.xml / ic_ph_next.xml
# 用户要求「和手机上一致」，所以用同一份数据 —— 不是找一套"看起来差不多"的图标。
# 手机端没有 ic_ph_play.xml（暂停态走系统控件），play 按同一套网格补的。
#
# ⚠️ 为什么内嵌一份而不是只 import control_panel：legacy 副本（PhoneHub_backups）
#    没有 control_panel.py（那是主工程的 UI 层附件），import 不到就会变成
#    三个**空按钮**。内嵌后两个副本的图标完全一致，也不受 control_panel 重构影响。
_BUILTIN_ICON_PATHS = {
    "prev":  ["M6,6 L6,18 L8,18 L8,6 Z", "M18,6 L10,12 L18,18 Z"],
    "pause": ["M7,5 L10,5 L10,19 L7,19 Z", "M14,5 L17,5 L17,19 L14,19 Z"],
    "next":  ["M18,6 L18,18 L16,18 L16,6 Z", "M6,6 L14,12 L6,18 Z"],
    "play":  ["M8,5 L19,12 L8,19 Z"],
}
try:
    from control_panel import _ICON_PATHS as _PHONE_ICON_PATHS      # noqa: E402
except Exception:                                                   # pragma: no cover
    _PHONE_ICON_PATHS = _BUILTIN_ICON_PATHS

_ICON_PATHS = _PHONE_ICON_PATHS or _BUILTIN_ICON_PATHS
_TOK = re.compile(r"([MLZmlz])|(-?\d*\.?\d+)")

# FluentIcon 兜底名（只在连内嵌路径都出不来时用；正常永远走不到）
_FIF_NAMES = {"prev": "SKIP_BACK", "play": "PLAY", "pause": "PAUSE", "next": "SKIP_FORWARD"}


def _to_qpath(d, s):
    """pathData(只含 M/L/Z) → QPainterPath，按 s 缩放。

    比 control_panel 里那份多一层兜底：上面这几份路径全是 M/L/Z + 整数坐标，
    够用就行，不写通用 SVG 解析器。
    """
    p = QPainterPath()
    cmd = None
    nums = []
    for m in _TOK.finditer(str(d)):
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


def _glyph_paths(name, size):
    """按名字取矢量图标路径（24×24 网格缩放到 size）。取不到返回 []。"""
    try:
        return [_to_qpath(d, size / 24.0) for d in _ICON_PATHS.get(name, [])]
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


# ------------------------------------------------------------ 对比度工具（WCAG）
def _luminance(color):
    """WCAG 相对亮度（0=黑，1=白）。sRGB 先做 gamma 反解，不能直接拿 0~255 比。"""
    c = QColor(color)
    vals = []
    for v in (c.red(), c.green(), c.blue()):
        s = v / 255.0
        vals.append(s / 12.92 if s <= 0.03928 else ((s + 0.055) / 1.055) ** 2.4)
    return 0.2126 * vals[0] + 0.7152 * vals[1] + 0.0722 * vals[2]


def _contrast(color_a, color_b):
    """两色的 WCAG 对比度（1~21）。"""
    la, lb = _luminance(color_a), _luminance(color_b)
    hi, lo = max(la, lb), min(la, lb)
    return (hi + 0.05) / (lo + 0.05)


def _mix_alpha(bg, fg, alpha):
    """把 fg 按 alpha（0~255）盖在 bg 上，返回混合后的 QColor。"""
    b, f = QColor(bg), QColor(fg)
    k = max(min(alpha / 255.0, 1.0), 0.0)
    return QColor(int(round(b.red() * (1 - k) + f.red() * k)),
                  int(round(b.green() * (1 - k) + f.green() * k)),
                  int(round(b.blue() * (1 - k) + f.blue() * k)))


def _ensure_contrast(color, bg, target=3.05):
    """把文字色朝「远离底色」的方向推，直到对 bg 的对比度 ≥ target。

    ⚠️ 为什么需要（2026-10-25 P3，video-chain 实测的 P1）：
    `ttk-dark`（window #2B2B2B / text #E8E8E8）压**纯白封面**时，歌名 2.86:1、
    歌手（`_mix(text, window, 0.25)` 调暗一档后）只有 **1.99:1** —— 只靠描边不够，
    真·对比度必须自己拉起来。这里在**不改变色相**的前提下向纯黑/纯白插值，
    取第一个达标的档位（10% 步进），保证任何封面/主题组合都 ≥ 3.0。

    bg 亮 → 往纯黑推；bg 暗 → 往纯白推（选对比度增长快的那个方向）。
    """
    if bg is None:
        return QColor(color)
    c = QColor(color)
    if _contrast(c, bg) >= target:
        return c
    black, white = QColor(0, 0, 0), QColor(255, 255, 255)
    # 两个方向都试，取能达标且改动更小的那个（保持观感）
    best = None
    for aim in (black, white):
        for step in range(1, 11):
            cand = _mix(c, aim, step / 10.0)
            if _contrast(cand, bg) >= target:
                if best is None or step < best[0]:
                    best = (step, cand)
                break
    if best is not None:
        return best[1]
    # 极端情况：纯黑/纯白哪个对比度高用哪个
    return black if _contrast(black, bg) >= _contrast(white, bg) else white


# 蒙版渐变的 4 个 alpha 控制点：顶 → 封面底 → 歌名顶 → 底
# （`_build_bg` 与 `_mask_alpha_at` 共用这一份；改这里两处同时生效）
# ⚠️ 2026-10-25 P3 复审（video-chain 实测）：ttk-dark `window=#2B2B2B / text=#E8E8E8`
#    压纯白封面时，a=142 那档只有 **2.86:1**（< 3.0）。首两档各 +12、末档 +8 后，
#    歌名行变成 **3.16:1**、歌手行更高；虚化色差只从 129.7 掉到 ~124（远高于阈值 20）。
_MASK_STOPS = (108, 124, 152, 178)


def _mask_alpha_at(frac, cb_frac, tt_frac):
    """蒙版在面板某高度（frac 0~1）处的不透明度。

    与 `_build_bg` 里那段 `QLinearGradient` 完全等价（4 个控制点之间的线性插值），
    抽出来是为了让 `_paint_text` 能**算出这一行文字底下真实的背景色**，
    从而按实际对比度决定描边强度。
    """
    xs = [0.0,
          max(min(cb_frac, 0.95), 0.01),
          max(min(tt_frac, 0.99), 0.02),
          1.0]
    # 控制点的 x 必须单调递增，否则插值没有意义（极端尺寸下会撞一起）
    for i in range(1, 4):
        if xs[i] < xs[i - 1]:
            xs[i] = xs[i - 1]
    if xs[2] > xs[3]:
        xs[2] = xs[3]
    frac = max(min(frac, 1.0), 0.0)
    for i in range(3):
        x0, x1 = xs[i], xs[i + 1]
        if frac <= x1 or i == 2:
            if x1 - x0 <= 1e-9:
                return float(_MASK_STOPS[i])
            k = max(min((frac - x0) / (x1 - x0), 1.0), 0.0)
            return _MASK_STOPS[i] * (1 - k) + _MASK_STOPS[i + 1] * k
    return float(_MASK_STOPS[-1])


def _draw_halo_text(painter, rect, text, color, bg_hex, bg_alpha=None, bg_mean=None):
    """画一行带**抗色描边**的文字（亮字描暗边 / 暗字描亮边）。

    为什么要描边：为了让整块面板从顶到底都能看见虚化（#2 修"只有一半"），
    蒙版从 86%~96% 不透明降到 ≤67%，背景就会保留虚化封面的明暗。
    极端封面（纯白雪景 / 纯黑专辑）下正文色可能与背景贴近 ——
    这里按「正文色比底色亮还是暗」自动挑反色描边。

    ⚠️ 2026-10-25 P3 复审（video-chain 实测出来的 P1）：固定 1px/alpha120 的描边在
    「深色主题 + 纯白封面」下不够 —— 实测正文对背景只有 2.86:1，描边又细又发虚。
    现在按**真实估算对比度自适应**：
        · 传了 `bg_mean`（虚化封面平均色）+ `bg_alpha` 就先算出这一行的真实底色，
          再算 WCAG 对比度；
        · ratio < 3.2 → 描边 alpha 提到 215/200、偏移扩到 2px 双圈（8 次 drawText）；
        · 否则维持 1px 四向（4 次）。
    代价：最坏情况每行多 4 次 drawText（几十微秒），只在极端封面上发生。
    """
    t = QColor(color)
    bg = QColor(bg_hex)
    ratio = None
    if bg_mean is not None and bg_alpha is not None:
        # 蒙版是「主题 window 色按 alpha 盖在虚化封面之上」→ 估算这一行的真实底色
        bg = _mix_alpha(bg_mean, bg_hex, bg_alpha)
        ratio = _contrast(t, bg)
    need_strong = (ratio is not None and ratio < 3.2)
    if t.lightness() >= bg.lightness():
        halo = QColor(0, 0, 0)
        halo.setAlpha(215 if need_strong else 120)      # 亮字压暗边
    else:
        halo = QColor(255, 255, 255)
        halo.setAlpha(200 if need_strong else 160)      # 暗字压亮边
    offsets = ((-1, 0), (1, 0), (0, -1), (0, 1))
    if need_strong:
        offsets += ((-2, 0), (2, 0), (0, -2), (0, 2))
    painter.setPen(halo)
    for dx, dy in offsets:
        painter.drawText(rect.translated(dx, dy), Qt.AlignCenter, text)
    painter.setPen(t)
    painter.drawText(rect, Qt.AlignCenter, text)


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
        self._size = max(int(self._box * _GLYPH_RATIO), 12)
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

    ⚠️ Qt 的硬约束：`QPixmap` / 控件只能在 GUI 线程碰。`set_now_playing()` 里会建
    QPixmap，所以理论上必须在 GUI 线程调用；但**外层是在后台线程轮询的**
    （`live_window._poll_status` 由 `threading.Thread` 拉起，里面会调
    `_refresh_media_now_playing()` → 本方法），直接建 QPixmap 属于未定义行为，
    轻则图错乱、重则随机崩。所以这里加了**线程守护**：发现自己在非 GUI 线程就
    把参数丢进 `self._pending_now_playing`，通过 `_marshal` 信号（自动走
    QueuedConnection）挪回 GUI 线程再落地。调用方不用改。
    """

    prevClicked = pyqtSignal()
    playPauseClicked = pyqtSignal()
    nextClicked = pyqtSignal()
    _marshal = pyqtSignal()          # 跨线程搬运 set_now_playing 的私有信号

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
        self._blur_mean = None       # 虚化封面的平均色（估算文字底色的对比度用）
        self._cover_ver = 0          # 封面版本号：变了就让背景/贴图缓存失效
        self._blur_builds = 0        # 真正跑过几次模糊（自检断言「别每帧算」）
        self._cover_draw = None      # 已经缩好、可直接贴上去的封面（(pm, dx, dy)）
        self._cover_draw_key = None  # (宽, 高, 封面版本) —— 变了才重缩
        self._bg_pm = None
        self._bg_sig = None
        self._pending_now_playing = None     # 非 GUI 线程调 set_now_playing 时的暂存
        self._marshal.connect(self._apply_pending_now_playing)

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
        # ★ 线程守护（2026-10-25）：外层是在后台线程轮询的，见类 docstring。
        #   从非 GUI 线程调用时不能建 QPixmap → 丢给 GUI 线程再落地。
        if not self._on_gui_thread():
            self._pending_now_playing = (cover_path, title, artist, playing)
            self._marshal.emit()
            return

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

    # ---------- 线程守护 ----------
    def _on_gui_thread(self):
        """当前是否在 GUI（控件所属）线程。取不到 QThread 时保守返回 True。"""
        try:
            from PyQt5.QtCore import QThread
            return QThread.currentThread() is self.thread()
        except Exception:                                            # pragma: no cover
            return True

    def _apply_pending_now_playing(self):
        """`_marshal` 的槽：在 GUI 线程把后台线程暂存的那次刷新落地。"""
        payload = self._pending_now_playing
        self._pending_now_playing = None
        if payload is None:
            return
        try:
            self.set_now_playing(*payload)
        except Exception:                                            # pragma: no cover
            pass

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
        # 虚化封面的平均色：`_paint_text` 用它估算"这一行文字底下是什么颜色"，
        # 从而按真实对比度决定描边强度（2026-10-25 P3，video-chain 实测的 P1）。
        self._blur_mean = _mean_color(self._blur_pm) if self._blur_pm is not None else None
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
        box = self._button_box(w, side, margin)
        geo = _layout_metrics(w, h, margin, side, box)

        # 窗口太矮（用户把窗口拉扁了）→ 整块等比缩一档再算。
        # ⚠️ 按钮有地板 `_BTN_HIT_FLOOR`（44）：可以缩小间距/封面，但**不能**
        #    跟着缩成点不动 —— 用户抱怨的就是「按钮太小」。
        avail = h - margin * 2
        if geo["block"] > avail > 0:
            k = max(avail / float(geo["block"]), 0.15)
            side = max(int(side * k), 40)
            box = max(int(box * k), _BTN_HIT_FLOOR)
            box = min(box, self._button_box(w, side, margin))
            geo = _layout_metrics(w, h, margin, side, box)

        self._apply_geometry(geo)

    @staticmethod
    def _button_box(w, side, margin):
        """按钮边长：按封面边长 × `_BTN_RATIO`，夹在 [_BTN_MIN_PX, _BTN_MAX_PX]。"""
        spacing = max(8, int(side * 0.13))
        box = max(_BTN_MIN_PX, min(int(side * _BTN_RATIO), _BTN_MAX_PX))
        # 再按可用宽度收一手：三个按钮 + 两个间距必须塞得进面板宽度
        room = (w - margin * 2 - spacing * 2) // 3
        if room >= _BTN_HIT_FLOOR:
            box = min(box, room)
        else:
            # 极端窄（正常窗口不会到这，最小宽度 240）：宁可靠边也不出界
            box = max(room, 8)
        return max(box, 8)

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
        # 背景缓存键里放「主题名」：切主题只调 update()，不会通知我们，
        # 靠这个键就能在切主题后的第一帧自动重算（蒙版色是主题色）。
        sig = (self.width(), self.height(), _theme_name(), self._cover_ver)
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
        所以先在一张**与控件同比例的小画布**（最长边 `_BG_CANVAS_PX`）上把
        「封面铺满 + 蒙版」合完，再一次性放大到控件尺寸。蒙版是线性渐变，在小画布上
        敷完再双线性放大，与全尺寸敷的结果一致（渐变对双线性插值是线性的）。
        合起来：整体合成从 57 ms 降到约 10 ms，拖窗口缩放不再顿。

        ⚠️ 小画布的边长别再往小改（曾经是 64）：64px 放大 9.6 倍后封面的结构全丢了，
        用户看到的是"一块色雾"，不是"封面被虚化"（#2「背景虚化不明显」）。
        """
        w, h = max(int(w), 1), max(int(h), 1)
        c = _c()
        base = QColor(c["card"])

        # ① 小画布（同比例）
        if w >= h:
            cw = _BG_CANVAS_PX
            ch = max(int(round(_BG_CANVAS_PX * h / float(w))), 1)
        else:
            cw = max(int(round(_BG_CANVAS_PX * w / float(h))), 1)
            ch = _BG_CANVAS_PX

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
            # ⚠️⚠️ 2026-10-25 修（用户 #2 原话：「背景虚化不明显，**貌似背景只有一半**」）
            #   原来的四档是 140 → 150 → **222 → 246**：蒙版在歌名那一行往下压到
            #   86%~96% 不透明，虚化只剩 4%~14% 透出来 —— 实测（245x615）
            #   "下半段与封面无关"的程度只有上半段的 1/4，肉眼就是**上半截有虚化、
            #   下半截纯底色**，正好是用户说的"只有一半"。
            #
            #   现在整条曲线压在 **≤ 170（67%）** 以内，保证**从顶到底**都看得见
            #   虚化封面；文字可读性不靠"糊死背景"，改由 `_paint_text()` 的
            #   抗色描边（暗底白字描黑边 / 亮底黑字描白边）保证 —— 两种极端封面都测过。
            #
            #   曲线形状：上浅下深，仍然是自然的暗角（下方信息和按钮更"沉"一点），
            #   但差值只有 96→170，不会再出现"一半有、一半没有"的断层。
            mask = QColor(c["window"])

            def _stop(alpha):
                col = QColor(mask)
                col.setAlpha(int(alpha))
                return col

            cover_bottom = self._cover_rect.bottom() if self._cover_rect else h * 0.55
            text_top = self._title_rect.y() if self._title_rect else cover_bottom + 20
            g = QLinearGradient(0, 0, 0, ch)
            g.setColorAt(0.0, _stop(_MASK_STOPS[0]))
            g.setColorAt(max(min(cover_bottom / float(h), 0.95), 0.01),
                         _stop(_MASK_STOPS[1]))
            g.setColorAt(max(min(text_top / float(h), 0.99), 0.02),
                         _stop(_MASK_STOPS[2]))
            g.setColorAt(1.0, _stop(_MASK_STOPS[3]))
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

    def _text_bg_estimate(self, rect):
        """估算「这一行文字底下」的真实底色 + 该处蒙版 alpha。

        蒙版的 alpha 随 y 变（见 `_MASK_STOPS`），所以歌名行和歌手行的底色不同 ——
        对比度补偿和描边强度都得按**各行自己的**底色算。
        拿不到封面平均色（无封面/纯色兜底）时返回 (None, None, None)。
        """
        if self._blur_mean is None:
            return None, None, None
        h = max(self.height(), 1)
        cb = (self._cover_rect.bottom() / float(h)) if self._cover_rect else 0.55
        tt = (self._title_rect.y() / float(h)) if self._title_rect else cb + 0.03
        frac = (rect.y() + rect.height() * 0.5) / float(h)
        alpha = _mask_alpha_at(frac, cb, tt)
        # 蒙版是「主题 window 色按 alpha 盖在虚化封面之上」
        bg = _mix_alpha(self._blur_mean, _c()["window"], alpha)
        return bg, alpha, self._blur_mean

    def _paint_text(self, p):
        c = _c()
        w = max(self.width(), 1)

        title_rect = self._title_rect
        show_title = self._title or "未在播放"
        f_title = _theme_font(self._geo["title_px"], bold=True)
        fm = QFontMetrics(f_title)
        elided = fm.elidedText(show_title, Qt.ElideRight, max(w - 24, 20))
        p.setFont(f_title)
        _bg, _a, _m = self._text_bg_estimate(title_rect)
        _draw_halo_text(p, title_rect, elided,
                        _ensure_contrast(QColor(c["text"]), _bg), c["window"],
                        bg_alpha=_a, bg_mean=_m)

        if self._artist:
            f_sub = _theme_font(self._geo["artist_px"])
            fm2 = QFontMetrics(f_sub)
            elided2 = fm2.elidedText(self._artist, Qt.ElideRight, max(w - 24, 20))
            p.setFont(f_sub)
            # 歌手色 = 正文色往底色混 25%（见 _mix 的说明：直接上 text_secondary
            # 在极白/极黑封面上会读不清）；再按这一行的真实底色做对比度补偿。
            _bg2, _a2, _m2 = self._text_bg_estimate(self._artist_rect)
            _draw_halo_text(p, self._artist_rect, elided2,
                            _ensure_contrast(_mix(c["text"], c["window"], 0.25), _bg2),
                            c["window"], bg_alpha=_a2, bg_mean=_m2)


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

    ⚠️ 顺序很关键：**先用 Qt 缩到 _BLUR_SRC_PX，再交给 PIL 模糊**。
    反过来（整图转 PIL → 缩 → 模糊）实测 1000px 封面要 32.9 ms/张；
    先缩再模糊只要 3.7 ms —— 因为 PIL 那头从 4MB 变成 200KB 以内。
    缩放交给 Qt 顺带解决了 stride/行尾补零的麻烦（RGBA8888 固定 4 字节/像素）。

    `_BLUR_SRC_PX` 从 64 提到 192（2026-10-25，#2「虚化不明显」）：64px 的源放大到
    245x615 面板是 9.6 倍，封面的明暗结构全糊成一块色雾；192px 只多花 1~2 ms
    （且只在换封面时跑一次），放大后仍能看出封面色块的走向 = 看得出"这是封面被虚化"。
    """
    if pm is None or pm.isNull():
        return None
    try:
        from PIL import Image, ImageFilter
        small = pm.scaled(_BLUR_SRC_PX, _BLUR_SRC_PX, Qt.KeepAspectRatio,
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


def _mean_color(pm):
    """一张 QPixmap 的平均色（8×8 取样，够给对比度估算用，别全图遍历）。"""
    if pm is None or pm.isNull():
        return None
    try:
        img = pm.toImage().convertToFormat(QImage.Format_RGB32)
        w, h = max(img.width(), 1), max(img.height(), 1)
        n = 0
        sr = sg = sb = 0
        for gy in range(8):
            y = min(int((gy + 0.5) * h / 8.0), h - 1)
            for gx in range(8):
                x = min(int((gx + 0.5) * w / 8.0), w - 1)
                c = QColor(img.pixel(x, y))
                sr += c.red()
                sg += c.green()
                sb += c.blue()
                n += 1
        n = max(n, 1)
        return QColor(int(sr / n), int(sg / n), int(sb / n))
    except Exception:                                                # pragma: no cover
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

    print("\n=== 4b) 用户 #2 两条硬指标：虚化铺满整高 / 按钮 ≥44 ===")
    # ① 按钮 hitbox：用户原话「三个控制按钮太小」，原来只有 26x26
    for (w2, h2) in ((245, 615), (480, 308), (420, 720)):
        panel.resize(w2, h2)
        app.processEvents()
        app.processEvents()
        boxes = [(b.width(), b.height()) for b in
                 (panel.btn_prev, panel.btn_play, panel.btn_next)]
        check(all(bw >= _BTN_HIT_FLOOR and bh >= _BTN_HIT_FLOOR for (bw, bh) in boxes),
              "%dx%d 下按钮 hitbox ≥ %d（实际 %s）"
              % (w2, h2, _BTN_HIT_FLOOR, " / ".join("%dx%d" % b for b in boxes)))

    # ② 虚化覆盖整个高度：有封面 / 无封面两张图逐行比色差。
    #    某一行色差 ≈ 0 就是「这一行的虚化被蒙版吃干净了」= 用户说的"只有一半"。
    #    只在封面下方采样（封面那块本身就有图，比不出蒙版的问题）。
    if cover_path:
        for (w2, h2) in ((245, 615), (480, 308)):
            pair = []
            for cv in (cover_path, None):
                p2 = MediaPanel()
                p2.resize(w2, h2)
                p2.show()
                app.processEvents()
                p2.set_now_playing(cv, "十年人间", "盗墓笔记", True)
                app.processEvents()
                p2.resize(w2, h2)
                app.processEvents()
                pair.append(p2.grab().toImage())
                p2.hide()
            img_on, img_off = pair
            diffs = []
            for frac in (0.62, 0.70, 0.78, 0.86, 0.94, 0.99):
                y = min(int(h2 * frac), h2 - 1)
                tot = 0
                n = 0
                for x in range(2, w2 - 2, 3):
                    a = img_on.pixel(x, y)
                    b = img_off.pixel(x, y)
                    tot += (abs(((a >> 16) & 0xFF) - ((b >> 16) & 0xFF))
                            + abs(((a >> 8) & 0xFF) - ((b >> 8) & 0xFF))
                            + abs((a & 0xFF) - (b & 0xFF)))
                    n += 1
                diffs.append(tot / float(max(n, 1)))
            check(min(diffs) > 20.0,
                  "%dx%d 下半段（62%%~99%% 高）仍然看得见虚化：逐行色差 %s，最小 %.1f > 20"
                  % (w2, h2, " ".join("%.0f" % d for d in diffs), min(diffs)))

    print("\n=== 4c) 线程守护：后台线程调 set_now_playing ===")
    if cover_path:
        import threading as _th
        _res = {}

        def _worker():
            try:
                panel.set_now_playing(cover_path, "线程来的", "worker", True)
                _res["queued"] = panel._pending_now_playing is not None
            except Exception as _we:                                 # pragma: no cover
                _res["err"] = repr(_we)

        _t = _th.Thread(target=_worker, daemon=True)
        _t.start()
        _t.join(5)
        check("err" not in _res, "后台线程调用不崩（%s）" % _res.get("err"))
        check(_res.get("queued") is True,
              "后台线程的刷新被暂存，没在子线程里建 QPixmap")
        app.processEvents()          # 事件循环把 _marshal 的槽跑掉
        app.processEvents()
        check(panel.state()["title"] == "线程来的",
              "processEvents 之后已在 GUI 线程落地（title=%r）"
              % panel.state()["title"])

    print("\n=== 4d) WCAG 对比度：歌名/歌手 对「虚化封面 + 蒙版」底色 ===")
    # ⚠️ 这条是 2026-10-25 P3 复审（video-chain 用真调色板算出来）补上的：
    #    之前自测只验"这里有笔画"（强跳变像素数），对比度 1.79:1 时照样有跳变，
    #    所以「深色主题 + 纯白封面」2.86:1 的 P1 没被抓到。这里直接算 WCAG。
    try:
        h_now = max(panel.height(), 1)
        cb_f = (panel._cover_rect.bottom() / float(h_now)) if panel._cover_rect else 0.55
        tt_f = (panel._title_rect.y() / float(h_now)) if panel._title_rect else cb_f + 0.03
        rows = {
            "歌名": (panel._title_rect.y() + panel._title_rect.height() * 0.5) / float(h_now),
            "歌手": (panel._artist_rect.y() + panel._artist_rect.height() * 0.5) / float(h_now),
        }
        combos = []
        try:
            from ui import palette as _pal          # 主工程有；legacy 没有就只测当前主题
            for tname in ("ttk-light", "ttk-dark"):
                _p = _pal.THEMES[tname]
                combos.append((tname, _p["window"], _p["text"]))
        except Exception:
            _cc = _c()
            combos.append((_theme_name(), _cc["window"], _cc["text"]))

        covers = (("纯白封面", "#FFFFFF"), ("纯黑封面", "#000000"),
                  ("中灰封面", "#808080"), ("高饱和红", "#D32F2F"))
        worst_overall = (99.0, "")
        for (tname, win_hex, text_hex) in combos:
            worst_theme = (99.0, "")
            for label, frac in rows.items():
                alpha = _mask_alpha_at(frac, cb_f, tt_f)
                # ⚠️ 断言的是**最终画出来的颜色**（先混色再补偿），不是原始主题色
                base_col = (QColor(text_hex) if label == "歌名"
                            else _mix(QColor(text_hex), win_hex, 0.25))
                for (cl, chex) in covers:
                    bg = _mix_alpha(QColor(chex), win_hex, alpha)
                    ratio = _contrast(_ensure_contrast(base_col, bg), bg)
                    if ratio < worst_theme[0]:
                        worst_theme = (ratio, "%s/%s/%s" % (tname, cl, label))
                    if ratio < worst_overall[0]:
                        worst_overall = (ratio, "%s/%s/%s" % (tname, cl, label))
            check(worst_theme[0] >= 3.0,
                  "%s 补偿后最差对比度 %.2f:1 ≥ 3.0（%s）"
                  % (tname, worst_theme[0], worst_theme[1]))
        print("      （全体最差 %.2f:1 @ %s；阈值 3.0 = WCAG AA 大字）"
              % (worst_overall[0], worst_overall[1]))
    except Exception as e:                                            # pragma: no cover
        check(False, "对比度自检崩溃: %r" % (e,))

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
    orig = globals().get("_theme_name")
    try:
        sig_light = None
        if panel._bg_sig is not None:
            sig_light = panel._bg_sig[2]
        globals()["_theme_name"] = lambda: "ttk-dark"
        panel.repaint()
        check(panel._bg_sig is not None and panel._bg_sig[2] == "ttk-dark",
              "切主题后背景缓存按主题重算（%s → ttk-dark）" % (sig_light,))
    except Exception as e:                                            # pragma: no cover
        check(False, "切主题崩溃: %r" % (e,))
    finally:
        if orig is not None:
            globals()["_theme_name"] = orig
        panel.repaint()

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
