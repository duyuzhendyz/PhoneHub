# -*- coding: utf-8 -*-
"""PhoneHub 功能演示视频合成。

把「真实桌面端截图 + 手机端界面复刻截图」合成成 1920x1080 / 30fps 的演示片：
  开场 → 总览 → 13 项功能逐页展示（带 Ken Burns 缓动、标题条、说明字幕）→ 结尾

帧不落盘，直接以 rawvideo 管道喂给 ffmpeg 编码。

用法：
    "F:/Program Files/python38/python.exe" render_video.py          # 全量
    "F:/Program Files/python38/python.exe" render_video.py --test   # 只渲染前 3 个场景
"""
import os
import sys
import json
import math
import subprocess
import time

from PIL import Image, ImageDraw, ImageFilter, ImageFont

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

HERE = os.path.dirname(os.path.abspath(__file__))
D_SHOTS = os.path.join(HERE, "shots", "desktop")
P_SHOTS = r"F:/PhoneHub/app/build/demo_shots"   # Robolectric NATIVE 真实渲染产物
ASSETS = os.path.join(HERE, "assets")
ICON = r"F:/PhoneHub/desktop/icon.png"
OUT_MP4 = os.path.join(HERE, "PhoneHub_功能演示.mp4")
FFMPEG = r"D:/Program Files/ffmpeg-master-latest-win64-gpl-shared/bin/ffmpeg.exe"

W, H, FPS = 1920, 1080, 30

BG_A = (11, 13, 18)
BG_B = (19, 24, 33)
ACCENT = (169, 199, 255)
TEXT = (233, 237, 245)
TEXT2 = (146, 155, 170)
TEXT3 = (104, 112, 126)

FONT_R = r"C:/Windows/Fonts/msyh.ttc"
FONT_B = r"C:/Windows/Fonts/msyhbd.ttc"
_fc = {}


def F(size, bold=False):
    k = (size, bold)
    if k not in _fc:
        _fc[k] = ImageFont.truetype(FONT_B if bold else FONT_R, size)
    return _fc[k]


def load_logo(size):
    """icon.png 是「黑底 + 蓝青渐变圆环」，直接贴会在深色背景上留一个黑方块。
    用亮度当 alpha，把黑底抠掉，只留圆环。"""
    im = Image.open(ICON).convert("RGBA").resize((size, size), Image.LANCZOS)
    a = im.convert("L").point(lambda v: min(255, v * 4))
    im.putalpha(a)
    return im


def ease(t):
    """easeOutCubic"""
    return 1 - (1 - t) ** 3


def ease_io(t):
    """easeInOutQuad"""
    return 2 * t * t if t < 0.5 else 1 - (-2 * t + 2) ** 2 / 2


# ============================================================== 背景
def build_bg():
    bg = Image.new("RGB", (W, H), BG_A)
    d = ImageDraw.Draw(bg)
    for y in range(H):
        t = y / H
        d.line((0, y, W, y), fill=(
            int(BG_A[0] + (BG_B[0] - BG_A[0]) * t),
            int(BG_A[1] + (BG_B[1] - BG_A[1]) * t),
            int(BG_A[2] + (BG_B[2] - BG_A[2]) * t)))

    # 两团品牌色光晕
    glow = Image.new("RGB", (W, H), (0, 0, 0))
    gd = ImageDraw.Draw(glow)
    gd.ellipse((W * 0.52, -260, W * 1.12, 420), fill=(30, 44, 74))
    gd.ellipse((-300, H - 480, 460, H + 200), fill=(22, 30, 52))
    glow = glow.filter(ImageFilter.GaussianBlur(150))
    bg = Image.blend(bg, Image.new("RGB", (W, H), (0, 0, 0)), 0.0)
    from PIL import ImageChops
    bg = ImageChops.add(bg, glow)

    # 细网格
    grid = Image.new("L", (W, H), 0)
    gd2 = ImageDraw.Draw(grid)
    for x in range(0, W, 48):
        gd2.line((x, 0, x, H), fill=9)
    for y in range(0, H, 48):
        gd2.line((0, y, W, y), fill=9)
    bg = Image.composite(Image.new("RGB", (W, H), (26, 32, 44)), bg, grid)
    return bg


BG = build_bg()


# ============================================================== 设备外框
def shadow_layer(size, radius, blur=34, alpha=150, dy=18):
    pad = blur * 3
    sh = Image.new("L", (size[0] + pad * 2, size[1] + pad * 2), 0)
    ImageDraw.Draw(sh).rounded_rectangle(
        (pad, pad, pad + size[0], pad + size[1]), radius, fill=alpha)
    sh = sh.filter(ImageFilter.GaussianBlur(blur))
    return sh, pad, dy


def make_window(shot_path, w, title):
    """桌面端窗口：标题栏（三个圆点 + 标题）+ 内容截图，整体圆角。"""
    if not shot_path.lower().endswith((".png", ".jpg")):
        shot_path += ".png"
    im = Image.open(shot_path).convert("RGB")
    h = int(w * im.height / im.width)
    body = im.resize((w, h), Image.LANCZOS)
    BAR = 38
    total = (w, h + BAR)
    card = Image.new("RGB", total, (28, 32, 40))
    d = ImageDraw.Draw(card)
    d.rectangle((0, 0, w, BAR), fill=(33, 38, 47))
    for i, c in enumerate([(255, 95, 87), (254, 188, 46), (40, 200, 64)]):
        cx = 22 + i * 21
        d.ellipse((cx - 6, BAR // 2 - 6, cx + 6, BAR // 2 + 6), fill=c)
    tw = d.textlength(title, font=F(17, True))
    d.text(((w - tw) / 2, BAR / 2 - 11), title, font=F(17, True), fill=(168, 176, 190))
    card.paste(body, (0, BAR))

    mask = Image.new("L", total, 0)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, w - 1, h + BAR - 1), 13, fill=255)
    card = card.convert("RGBA")
    card.putalpha(mask)

    d = ImageDraw.Draw(card)
    d.rounded_rectangle((0, 0, w - 1, h + BAR - 1), 13, outline=(74, 82, 96, 220), width=2)
    return card


def make_phone(shot_path, h, punch=True):
    """手机端：圆角机身 + 挖孔 + 截图。"""
    if not shot_path.lower().endswith((".png", ".jpg")):
        shot_path += ".png"
    im = Image.open(shot_path).convert("RGB")
    w = int(h * im.width / im.height)
    body = im.resize((w, h), Image.LANCZOS)
    FRAME = 11
    total = (w + FRAME * 2, h + FRAME * 2)
    card = Image.new("RGB", total, (44, 50, 60))
    card.paste(body, (FRAME, FRAME))
    mask = Image.new("L", total, 0)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, total[0] - 1, total[1] - 1), 46, fill=255)
    card = card.convert("RGBA")
    card.putalpha(mask)

    d = ImageDraw.Draw(card)
    d.rounded_rectangle((0, 0, total[0] - 1, total[1] - 1), 46,
                        outline=(96, 104, 118, 235), width=3)
    if punch:
        cx = total[0] // 2
        d.rounded_rectangle((cx - 42, FRAME + 7, cx + 42, FRAME + 31), 12, fill=(14, 16, 21, 255))
        d.ellipse((cx + 26, FRAME + 13, cx + 36, FRAME + 23), fill=(24, 30, 42, 255))
    return card


def place(base, card, xy, sh):
    """带投影地贴到 base（RGBA）上。"""
    mask, pad, dy = sh
    bx = xy[0] - pad
    by = xy[1] - pad + dy
    shadow = Image.new("RGBA", mask.size, (6, 8, 12, 0))
    shadow.putalpha(mask)
    base.alpha_composite(shadow, (bx, by))
    base.alpha_composite(card, xy)


# ============================================================== 控件坐标
# capture_desktop.py 导出的「每个页面里各控件相对窗口客户区的坐标」。
# 演示视频里的鼠标要精准点到按钮上，靠肉眼估是不行的。
try:
    with open(os.path.join(HERE, "coords.json"), encoding="utf-8") as _f:
        COORDS = json.load(_f)
except Exception:
    COORDS = {}

DESK_W, DESK_H = 1600, 1000      # 桌面端截图原始尺寸
PH_W, PH_H = 1080, 2340          # 手机端截图原始尺寸
WIN_BAR = 38                     # 窗口标题栏高度


def find_ctrl(page, text, cls=None):
    """按文字找控件（子串匹配），返回相对客户区的 (x, y, w, h)。"""
    for w in COORDS.get(page, []):
        if text in w["text"] and (cls is None or w["cls"] == cls):
            return w["x"], w["y"], w["w"], w["h"]
    return None


# ============================================================== 操作层绘制
CURSOR_PTS = [(0, 0), (0, 18), (4.2, 13.8), (7.4, 20.2), (10.6, 18.8),
              (7.4, 12.6), (12.6, 12.6)]


def draw_cursor(img, x, y, sc=1.0):
    """经典箭头光标：白填充 + 深色描边，带一点投影。"""
    layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    pts = [(x + px * sc, y + py * sc) for px, py in CURSOR_PTS]
    d.polygon([(px + 1.6 * sc, py + 1.6 * sc) for px, py in pts], fill=(0, 0, 0, 90))
    d.polygon(pts, fill=(255, 255, 255, 255), outline=(26, 30, 38, 255))
    img.alpha_composite(layer)


def draw_ripple(img, x, y, t):
    """点击波纹：两圈由小到大的扩散环。"""
    if t < 0 or t > 0.75:
        return
    layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    for i, delay in enumerate((0.0, 0.16)):
        p = (t - delay) / 0.6
        if p <= 0 or p >= 1:
            continue
        r = 12 + 62 * ease(p)
        a = int(210 * (1 - p) ** 1.6)
        d.ellipse((x - r, y - r, x + r, y + r),
                  outline=(169, 199, 255, a), width=max(2, int(4 * (1 - p)) + 1))
    img.alpha_composite(layer)


def draw_highlight(img, box, t):
    """控件高亮框：先描一层柔光，再压一条实线，带轻微的呼吸感。"""
    if box is None:
        return
    x, y, w, h = box
    pulse = 0.72 + 0.28 * math.sin(t * 6.0)
    layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    for spread, alpha, wd in ((10, int(46 * pulse), 9), (5, int(96 * pulse), 5), (2, int(235 * pulse), 3)):
        d.rounded_rectangle((x - spread, y - spread, x + w + spread, y + h + spread),
                            radius=8 + spread // 2,
                            outline=(169, 199, 255, alpha), width=wd)
    img.alpha_composite(layer)


def draw_caption(img, text, alpha=1.0, y=H - 150, size=30):
    """底部解说字幕：半透明胶囊底条 + 居中文字 + 左侧品牌色竖条。"""
    if not text or alpha <= 0.01:
        return
    a = max(0.0, min(1.0, alpha))
    fnt = F(size, True)
    layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)
    tw = d.textlength(text, font=fnt)
    padx, pady = 36, 18
    bw, bh = tw + padx * 2, size + pady * 2
    bx = (W - bw) / 2
    d.rounded_rectangle((bx, y, bx + bw, y + bh), radius=bh // 2,
                        fill=(9, 12, 18, int(216 * a)), outline=(58, 70, 92, int(212 * a)), width=2)
    d.rounded_rectangle((bx + 14, y + bh / 2 - 11, bx + 19, y + bh / 2 + 11), 3,
                        fill=(ACCENT[0], ACCENT[1], ACCENT[2], int(255 * a)))
    d.text((bx + padx, y + pady - 2), text, font=fnt, fill=(240, 244, 252, int(255 * a)))
    img.alpha_composite(layer)


def to_video_xy(ctx, where, ctrl):
    """把「控件在截图里的坐标」换算成视频画面坐标。

    ctx 由 content_* 返回，记录窗口/手机贴到画布上的位置与缩放比。
    """
    x, y, w, h = ctrl
    if where == "desktop":
        ox, oy, sc = ctx["win"]
        return (ox + x * sc, oy + (WIN_BAR + y) * sc,
                w * sc, h * sc)
    else:
        ox, oy, sc = ctx["phone"]
        return (ox + x * sc, oy + y * sc, w * sc, h * sc)


# ============================================================== 场景内容层
def content_desktop(shot, win_w=None):
    layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    w = win_w or 1180
    card = make_window(os.path.join(D_SHOTS, shot), w, "PhoneHub")
    sh = shadow_layer(card.size, 13)
    x = (W - card.width) // 2
    y = 150 + (742 - card.height) // 2
    place(layer, card, (x, y), sh)
    return layer, {"win": (x, y, w / DESK_W)}


def content_duo(shot, phone, win_w=1155, ph_h=706):
    layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    card = make_window(os.path.join(D_SHOTS, shot), win_w, "PhoneHub")
    pcard = make_phone(os.path.join(P_SHOTS, phone), ph_h)
    gap = 62
    total = card.width + gap + pcard.width
    x0 = (W - total) // 2
    ytop = 150
    cy = ytop + (742 - card.height) // 2
    py = ytop + (742 - pcard.height) // 2
    place(layer, card, (x0, cy), shadow_layer(card.size, 13))
    px = x0 + card.width + gap
    place(layer, pcard, (px, py), shadow_layer(pcard.size, 46))
    return layer, {"win": (x0, cy, win_w / DESK_W),
                   "phone": (px + 11, py + 11, ph_h / PH_H)}


def content_phone_only(phone_a, phone_b):
    layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    h = 700
    a = make_phone(os.path.join(P_SHOTS, phone_a), h)
    b = make_phone(os.path.join(P_SHOTS, phone_b), h)
    gap = 90
    total = a.width + gap + b.width
    x0 = (W - total) // 2
    y = 152 + (740 - a.height) // 2
    place(layer, a, (x0, y), shadow_layer(a.size, 46))
    place(layer, b, (x0 + a.width + gap, y), shadow_layer(b.size, 46))
    return layer, {"phone": (x0 + 11, y + 11, h / PH_H),
                   "phone_b": (x0 + a.width + gap + 11, y + 11, h / PH_H)}


# ============================================================== UI 覆盖层
def build_ui(scene):
    """固定不动的标题 / 序号 / 说明层。"""
    ui = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    d = ImageDraw.Draw(ui)

    if scene["kind"] == "intro":
        return ui, None

    # 左上标题 + 强调竖条
    title = scene.get("title", "")
    d.rounded_rectangle((84, 74, 90, 118), 3, fill=ACCENT)
    d.text((112, 76), title, font=F(34, True), fill=TEXT)

    # 右上序号
    idx = scene.get("idx")
    if idx:
        s = f"{idx:02d} / 13"
        tw = d.textlength(s, font=F(21, True))
        d.text((W - 84 - tw, 84), s, font=F(21, True), fill=TEXT3)

    # 右上：功能归属标签（双向 / 手机 → 电脑 …）
    # 底部的说明交给随操作变化的动态字幕，这里不再重复画静态文案。
    tag = scene.get("tag", "")
    if tag:
        fnt = F(19)
        tw = d.textlength(tag, font=fnt)
        bx = W - 84 - tw - 22
        d.rounded_rectangle((bx, 118, W - 84 + 4, 152), 8,
                            fill=(22, 28, 40, 225), outline=(56, 68, 90, 205), width=1)
        d.text((bx + 11, 122), tag, font=fnt, fill=(148, 168, 198))
    return ui, None


# ============================================================== 开场 / 结尾
def draw_intro(t, dur):
    """开场：logo 弹入 + 标题 + 副标题 + 标语。"""
    f = Image.new("RGB", (W, H), BG_A)
    f = BG.copy()
    layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)

    # ---- logo
    t1 = min(1.0, max(0.0, t / 1.3))
    e = ease(t1)
    size = int(176 + 30 * e)
    try:
        logo = load_logo(size)
    except Exception:
        logo = Image.new("RGBA", (size, size), (169, 199, 255, 255))
    if t1 > 0:
        # 光晕
        halo = Image.new("RGBA", (W, H), (0, 0, 0, 0))
        hr = int(size * 2.5)
        ImageDraw.Draw(halo).ellipse(
            (W // 2 - hr // 2, 300 - hr // 2, W // 2 + hr // 2, 300 + hr // 2),
            fill=(70, 104, 176, int(120 * e)))
        halo = halo.filter(ImageFilter.GaussianBlur(90))
        layer.alpha_composite(halo)
        layer.alpha_composite(logo, (W // 2 - size // 2, 300 - size // 2))

    # ---- 标题
    t2 = min(1.0, max(0.0, (t - 1.1) / 0.9))
    if t2 > 0:
        e2 = ease(t2)
        txt = "PhoneHub"
        fnt = F(96, True)
        tw = d.textlength(txt, font=fnt)
        col = (int(TEXT[0] * e2 + BG_A[0] * (1 - e2)),
               int(TEXT[1] * e2 + BG_A[1] * (1 - e2)),
               int(TEXT[2] * e2 + BG_A[2] * (1 - e2)))
        d.text(((W - tw) / 2, 420 + int(14 * (1 - e2))), txt, font=fnt, fill=col)

    # ---- 副标题
    t3 = min(1.0, max(0.0, (t - 2.0) / 0.9))
    if t3 > 0:
        e3 = ease(t3)
        txt = "手机 × 电脑 · 一体化协同工具"
        fnt = F(34)
        tw = d.textlength(txt, font=fnt)
        col = (int(TEXT2[0] * e3 + BG_A[0] * (1 - e3)),
               int(TEXT2[1] * e3 + BG_A[1] * (1 - e3)),
               int(TEXT2[2] * e3 + BG_A[2] * (1 - e3)))
        d.text(((W - tw) / 2, 552 + int(12 * (1 - e3))), txt, font=fnt, fill=col)

    # ---- 分隔线 + 标语
    t4 = min(1.0, max(0.0, (t - 3.1) / 0.9))
    if t4 > 0:
        e4 = ease(t4)
        lw = int(300 * e4)
        d.rounded_rectangle((W // 2 - lw // 2, 640, W // 2 + lw // 2, 643), 2,
                            fill=(70, 84, 112, int(255 * e4)))
    t5 = min(1.0, max(0.0, (t - 3.5) / 0.9))
    if t5 > 0:
        e5 = ease(t5)
        txt = "13 项功能 · 一个局域网就够 · 无需登录 · 数据不出内网"
        fnt = F(25)
        tw = d.textlength(txt, font=fnt)
        col = (int(TEXT3[0] * e5 + BG_A[0] * (1 - e5)),
               int(TEXT3[1] * e5 + BG_A[1] * (1 - e5)),
               int(TEXT3[2] * e5 + BG_A[2] * (1 - e5)))
        d.text(((W - tw) / 2, 676), txt, font=fnt, fill=col)

    f = Image.alpha_composite(f.convert("RGBA"), layer).convert("RGB")
    return f


def draw_outro(t, dur):
    f = BG.copy()
    layer = Image.new("RGBA", (W, H), (0, 0, 0, 0))
    d = ImageDraw.Draw(layer)

    t1 = min(1.0, max(0.0, t / 0.9))
    e = ease(t1)
    size = int(128 + 12 * e)
    try:
        logo = load_logo(size)
    except Exception:
        logo = Image.new("RGBA", (size, size), (169, 199, 255, 255))
    layer.alpha_composite(logo, (W // 2 - size // 2, 252))

    t2 = min(1.0, max(0.0, (t - 0.6) / 0.8))
    if t2 > 0:
        e2 = ease(t2)
        txt = "PhoneHub"
        fnt = F(76, True)
        tw = d.textlength(txt, font=fnt)
        col = (int(TEXT[0] * e2 + BG_A[0] * (1 - e2)),
               int(TEXT[1] * e2 + BG_A[1] * (1 - e2)),
               int(TEXT[2] * e2 + BG_A[2] * (1 - e2)))
        d.text(((W - tw) / 2, 402), txt, font=fnt, fill=col)

    t3 = min(1.0, max(0.0, (t - 1.3) / 0.8))
    if t3 > 0:
        e3 = ease(t3)
        items = [
            ("Android 端", "Kotlin · Material 3 · MediaProjection"),
            ("电脑端", "Python · PyQt5 · Flask"),
            ("通信", "局域网直连 58627 · 投屏 5423 · 隧道可选"),
        ]
        y = 546
        for i, (k, v) in enumerate(items):
            a = min(1.0, max(0.0, (t - 1.3 - i * 0.22) / 0.7))
            if a <= 0:
                continue
            ea = ease(a)
            kc = (int(ACCENT[0] * ea + BG_A[0] * (1 - ea)),
                  int(ACCENT[1] * ea + BG_A[1] * (1 - ea)),
                  int(ACCENT[2] * ea + BG_A[2] * (1 - ea)))
            vc = (int(TEXT2[0] * ea + BG_A[0] * (1 - ea)),
                  int(TEXT2[1] * ea + BG_A[1] * (1 - ea)),
                  int(TEXT2[2] * ea + BG_A[2] * (1 - ea)))
            d.text((W // 2 - 300, y), k, font=F(23, True), fill=kc)
            d.text((W // 2 - 90, y + 2), v, font=F(22), fill=vc)
            y += 52

    t4 = min(1.0, max(0.0, (t - 2.8) / 0.9))
    if t4 > 0:
        e4 = ease(t4)
        txt = "本地直连 · 无需云端 · 数据不出内网"
        fnt = F(26)
        tw = d.textlength(txt, font=fnt)
        col = (int(TEXT3[0] * e4 + BG_A[0] * (1 - e4)),
               int(TEXT3[1] * e4 + BG_A[1] * (1 - e4)),
               int(TEXT3[2] * e4 + BG_A[2] * (1 - e4)))
        d.text(((W - tw) / 2, 742), txt, font=fnt, fill=col)

    f = Image.alpha_composite(f.convert("RGBA"), layer).convert("RGB")
    return f


# ============================================================== 操作播放器
class Ops:
    """把「操作脚本」编译成随时间变化的画面元素（光标 / 点击波纹 / 高亮 / 解说）。

    脚本写法（元组）：
        ("cap",   t, "字幕文字")                # 显示一句解说
        ("move",  t, ("desktop", "按钮文字"))   # 光标移到某个控件上（文字子串匹配）
        ("click", t)                            # 在光标当前位置点一下

    控件坐标来自 coords.json（capture_desktop.py 用 Qt 自己导出的），
    所以光标能精准落在按钮中心，不是靠肉眼估的。
    """

    MOVE_SEC = 0.85
    CAP_MIN = 1.8
    CAP_MAX = 3.6

    def __init__(self, page, actions, ctx):
        self.moves = []
        self.clicks = []
        self.caps = []
        self.his = []
        if not actions or not ctx:
            return
        pos = (W * 0.88, H * 1.05)
        raw_caps = []
        for a in actions:
            kind, t = a[0], a[1]
            if kind == "cap":
                raw_caps.append((t, a[2]))
            elif kind == "move":
                where, text = a[2]
                ctrl = find_ctrl(page, text)
                if ctrl is None:
                    print(f"   [ops] 找不到控件「{text}」({page})，跳过")
                    continue
                bx, by, bw, bh = to_video_xy(ctx, where, ctrl)
                p1 = (bx + bw / 2, by + bh / 2)
                self.moves.append((t, t + self.MOVE_SEC, pos, p1))
                self.his.append((t + self.MOVE_SEC * 0.55, t + 3.4, (bx, by, bw, bh)))
                pos = p1
            elif kind == "click":
                self.clicks.append((t, pos[0], pos[1]))
        for i, (t, txt) in enumerate(raw_caps):
            end = raw_caps[i + 1][0] - 0.12 if i + 1 < len(raw_caps) else t + self.CAP_MAX
            self.caps.append((t, max(end, t + self.CAP_MIN), txt))

    def state(self, t):
        """返回该时刻要画的 (光标位置, 波纹列表, 高亮框, 字幕)。"""
        cur, vis = None, False
        for (t0, t1, p0, p1) in self.moves:
            if t < t0:
                break
            if t >= t1:
                cur, vis = p1, True
            else:
                p = ease_io((t - t0) / (t1 - t0))
                cur = (p0[0] + (p1[0] - p0[0]) * p, p0[1] + (p1[1] - p0[1]) * p)
                vis = True
                break
        ripples = [(x, y, t - ct) for (ct, x, y) in self.clicks if 0.0 <= t - ct <= 0.8]
        hi = next((b for (t0, t1, b) in self.his if t0 <= t <= t1), None)
        cap, cap_a = None, 0.0
        for (t0, t1, s) in self.caps:
            if t0 <= t <= t1:
                cap = s
                a = min(1.0, (t - t0) / 0.28)          # 淡入
                if t1 - t < 0.25:                       # 淡出
                    a = min(a, (t1 - t) / 0.25)
                cap_a = max(0.0, a)
                break
        return (cur if vis else None), ripples, hi, cap, cap_a


# ============================================================== 场景表
SCENES = [
    dict(kind="intro", dur=8.0),

    dict(kind="duo", dur=7.5, shot="01_dashboard", phone="01_home", title="总览",
         idx=None, tag="总览",
         actions=[("cap", 0.6, "电脑端 13 项功能 · 手机端 12 项功能"),
                  ("cap", 4.1, "同一套局域网协议，两端实时互通")]),

    dict(kind="desktop", dur=6.8, shot="01_dashboard", title="仪表盘", idx=1, tag="电脑端",
         actions=[("cap", 0.5, "电脑与手机的状态实时同屏"),
                  ("move", 1.3, ("desktop", "推送剪贴板")),
                  ("click", 2.5),
                  ("cap", 3.0, "点一下，电脑剪贴板立刻出现在手机上")]),

    dict(kind="duo", dur=8.2, shot="02_file_transfer", phone="02_files", title="文件传输", idx=2,
         tag="双向",
         actions=[("cap", 0.5, "电脑端选择要发送的文件"),
                  ("move", 1.2, ("desktop", "选择文件发送")),
                  ("click", 2.4),
                  ("cap", 2.9, "手机端实时显示进度、速率与剩余时间"),
                  ("cap", 5.5, "传输记录自动留档，可随时重发")]),

    dict(kind="duo", dur=7.6, shot="03_clipboard", phone="03_clipboard", title="剪贴板同步", idx=3,
         tag="双向",
         actions=[("cap", 0.5, "两端剪贴板实时双向同步"),
                  ("move", 1.2, ("desktop", "立即同步剪贴板")),
                  ("click", 2.4),
                  ("cap", 2.9, "电脑上复制的内容，手机上直接粘贴")]),

    dict(kind="desktop", dur=7.2, shot="04_text_share", title="文字互传", idx=4, tag="双向",
         actions=[("cap", 0.5, "随手把一段文字丢到另一端"),
                  ("move", 1.2, ("desktop", "发送文字")),
                  ("click", 2.4),
                  ("cap", 2.9, "不经过任何第三方服务器，数据不出内网")]),

    dict(kind="duo", dur=10.8, shot="05_screen_mirror", phone="05_mirror", title="投屏与反向控制",
         idx=5, tag="重点功能",
         actions=[("cap", 0.5, "电脑端一键发起投屏"),
                  ("move", 1.3, ("desktop", "启动手机投屏")),
                  ("click", 2.5),
                  ("cap", 3.0, "手机授权后开始 60fps 推流并内录音轨"),
                  ("move", 4.8, ("desktop", "打开手机屏幕窗口")),
                  ("click", 6.0),
                  ("cap", 6.5, "电脑上弹出实时画面，鼠标键盘可反向操控手机")]),

    dict(kind="duo", dur=8.0, shot="06b_camera_window", page="06_camera", phone="06_camera",
         title="共享摄像头", idx=6, tag="双向",
         actions=[("cap", 0.5, "把手机摄像头变成电脑的高清摄像头"),
                  ("move", 1.3, ("desktop", "查看手机摄像头")),
                  ("click", 2.5),
                  ("cap", 3.0, "画面独立窗口显示，可随时切换前后镜头")]),

    dict(kind="duo", dur=7.6, shot="07_notifications", phone="07_notifications", title="通知读取",
         idx=7, tag="手机 → 电脑",
         actions=[("cap", 0.5, "手机通知实时汇聚到电脑"),
                  ("move", 1.3, ("desktop", "刷新活动通知")),
                  ("click", 2.5),
                  ("cap", 3.0, "可按应用筛选，支持直接回复与远程操作")]),

    dict(kind="duo", dur=7.6, shot="08_location_map", phone="08_map", title="移动路线图", idx=8,
         tag="手机 → 电脑",
         actions=[("cap", 0.5, "记录手机移动轨迹"),
                  ("move", 1.3, ("desktop", "在浏览器中打开")),
                  ("click", 2.5),
                  ("cap", 3.0, "在电脑端地图上回放，可按时间段查看")]),

    dict(kind="duo", dur=8.0, shot="09_file_manager", phone="09_filemanager", title="远程文件管理",
         idx=9, tag="双向",
         actions=[("cap", 0.5, "在电脑上直接浏览手机目录"),
                  ("move", 1.3, ("desktop", "刷新")),
                  ("click", 2.5),
                  ("cap", 3.0, "上传、下载、重命名、删除都在电脑上完成")]),

    dict(kind="desktop", dur=6.8, shot="10_apk_install", title="APK 安装", idx=10, tag="电脑 → 手机",
         actions=[("cap", 0.5, "电脑选包，手机自动安装"),
                  ("cap", 3.4, "省去数据线来回插拔，支持批量推送")]),

    dict(kind="desktop", dur=6.8, shot="11_app_manager", title="应用管理", idx=11, tag="电脑 → 手机",
         actions=[("cap", 0.5, "查看手机已安装的全部应用"),
                  ("move", 1.3, ("desktop", "加载应用列表")),
                  ("click", 2.5),
                  ("cap", 3.0, "支持批量卸载、清除数据、导出安装包")]),

    dict(kind="duo", dur=7.2, shot="12_push_web", phone="11_push", title="推送网页", idx=12,
         tag="电脑 → 手机",
         actions=[("cap", 0.5, "电脑上看到的好链接一键推到手机"),
                  ("move", 1.3, ("desktop", "推送到手机")),
                  ("click", 2.5),
                  ("cap", 3.0, "手机上直接打开，不用再手打地址")]),

    dict(kind="duo", dur=7.2, shot="13_settings", phone="12_settings", title="设置", idx=13, tag="两端",
         actions=[("cap", 0.5, "连接参数、开机自启、剪贴板监听"),
                  ("move", 1.3, ("desktop", "保存连接设置")),
                  ("click", 2.5),
                  ("cap", 3.0, "全部可调，配置自动持久化")]),

    dict(kind="phone2", dur=7.5, phone_a="04_media", phone_b="10_power", title="手机端专属",
         idx=None, tag="手机端",
         actions=[("cap", 0.6, "手机端：媒体控制与电脑电源管理"),
                  ("cap", 3.9, "在手机上就能调节播放、远程关机重启")]),

    dict(kind="outro", dur=8.5),
]

FADE = 0.42          # 淡入淡出时长（秒）
ZOOM = 0.055         # Ken Burns 缩放幅度


def main():
    test = "--test" in sys.argv
    scenes = SCENES[:3] if test else SCENES
    out = OUT_MP4.replace(".mp4", "_test.mp4") if test else OUT_MP4

    total_frames = sum(int(s["dur"] * FPS) for s in scenes)
    print(f"场景 {len(scenes)} 个，共 {total_frames} 帧（{total_frames/FPS:.1f}s）", flush=True)

    cmd = [FFMPEG, "-y", "-loglevel", "error",
           "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", f"{W}x{H}", "-r", str(FPS), "-i", "-",
           "-f", "lavfi", "-i", "anullsrc=r=44100:cl=stereo",
           "-shortest",
           "-c:v", "libx264", "-preset", "medium", "-crf", "18", "-pix_fmt", "yuv420p",
           "-movflags", "+faststart",
           "-c:a", "aac", "-b:a", "96k", out]
    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, bufsize=10 ** 8)

    t_start = time.time()
    done = 0
    for si, sc in enumerate(scenes):
        dur = sc["dur"]
        n = int(dur * FPS)
        kind = sc["kind"]

        if kind in ("intro", "outro"):
            for i in range(n):
                t = i / FPS
                f = draw_intro(t, dur) if kind == "intro" else draw_outro(t, dur)
                a = 1.0
                if t < FADE:
                    a = t / FADE
                elif t > dur - FADE:
                    a = max(0.0, (dur - t) / FADE)
                if a < 1.0:
                    f = Image.blend(Image.new("RGB", (W, H), (0, 0, 0)), f, a)
                proc.stdin.write(f.tobytes())
                done += 1
            continue

        # ---- 内容层
        if kind == "desktop":
            content, ctx = content_desktop(sc["shot"])
        elif kind == "duo":
            content, ctx = content_duo(sc["shot"], sc["phone"])
        else:
            content, ctx = content_phone_only(sc["phone_a"], sc["phone_b"])
        ui, _ = build_ui(sc)
        # BG 与 UI 都是静态的，预合成一次；内容层缩放幅度很小（<=5.5%），
        # 不会侵入标题/说明所在的边距，所以可以先铺 UI 再叠内容。
        base = Image.alpha_composite(BG.convert("RGBA"), ui)

        page = sc.get("page") or sc.get("shot", "")
        ops = Ops(page, sc.get("actions"), ctx)

        for i in range(n):
            t = i / FPS
            p = i / max(1, n - 1)
            z = 1.0 + ZOOM * ease_io(p)               # 缓慢推近
            cw, ch = int(W / z), int(H / z)
            cx = (W - cw) // 2
            cy = int((H - ch) // 2 - 6 * ease_io(p))  # 轻微上移
            cropped = content.crop((cx, cy, cx + cw, cy + ch)).resize((W, H), Image.BILINEAR)

            f = base.copy()
            f.alpha_composite(cropped)

            # ---- 操作层：光标/高亮/波纹是画在「内容坐标系」里的，
            #      必须跟着 Ken Burns 一起做同样的 crop+scale，否则会跟按钮错位。
            cur, ripples, hi, cap, cap_a = ops.state(t)
            sx, sy = W / cw, H / ch
            if hi:
                draw_highlight(f, ((hi[0] - cx) * sx, (hi[1] - cy) * sy,
                                   hi[2] * sx, hi[3] * sy), t)
            for (rx, ry, rt) in ripples:
                draw_ripple(f, (rx - cx) * sx, (ry - cy) * sy, rt)
            if cur:
                draw_cursor(f, (cur[0] - cx) * sx, (cur[1] - cy) * sy, 1.35)
            draw_caption(f, cap, cap_a)

            f = f.convert("RGB")

            a = 1.0
            if t < FADE:
                a = t / FADE
            elif t > dur - FADE:
                a = max(0.0, (dur - t) / FADE)
            if a < 1.0:
                f = Image.blend(Image.new("RGB", (W, H), (0, 0, 0)), f, a)

            proc.stdin.write(f.tobytes())
            done += 1

        el = time.time() - t_start
        print(f"  [{si+1}/{len(scenes)}] {sc.get('title', kind):<10} "
              f"{done}/{total_frames} 帧  {el:.0f}s  剩余约 {el/done*(total_frames-done):.0f}s", flush=True)

    proc.stdin.close()
    proc.wait()
    print("完成 ->", out, f"{time.time()-t_start:.0f}s", flush=True)


if __name__ == "__main__":
    main()
