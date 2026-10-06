# -*- coding: utf-8 -*-
"""生成演示视频用的两张合成素材。

1) camera.jpg —— 模拟「手机摄像头实时画面」（系统壁纸 + 暗角 + 噪点 + 相机 OSD）
2) map.png    —— 模拟「移动路线图」的夜间地图（路网 + 轨迹 + 起终点标记）

输出到 demo_build/assets/
"""
import os
import random
from PIL import Image, ImageDraw, ImageFilter, ImageFont, ImageChops

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "assets")
os.makedirs(OUT, exist_ok=True)

FONT = r"C:/Windows/Fonts/msyh.ttc"
FONT_B = r"C:/Windows/Fonts/msyhbd.ttc"


def font(size, bold=False):
    try:
        return ImageFont.truetype(FONT_B if bold else FONT, size)
    except Exception:
        return ImageFont.load_default()


# ------------------------------------------------------------------ 1. 摄像头画面
def make_camera(w=1280, h=720):
    """合成一张「手机随手拍」的室内桌面照：暖光 + 景深虚化 + 桌面静物。

    系统自带壁纸都是 Windows 蓝 logo，放在「手机摄像头实时画面」里很出戏，
    所以这里直接画一张有质感、有景深的场景。
    """
    HORIZON = 300
    im = Image.new("RGB", (w, h), (18, 16, 14))
    d = ImageDraw.Draw(im)

    # ---- 背景：暖色纵向渐变（室内暖光）
    for y in range(HORIZON):
        t = y / HORIZON
        c = (int(58 - 26 * t), int(48 - 22 * t), int(38 - 18 * t))
        d.line((0, y, w, y), fill=c)

    # ---- 背景 bokeh 光斑
    bokeh = Image.new("RGB", (w, h), (0, 0, 0))
    bd = ImageDraw.Draw(bokeh)
    spots = [(180, 90, 46), (300, 150, 30), (980, 70, 52), (1130, 165, 34), (760, 55, 26)]
    for (x, y, r) in spots:
        bd.ellipse((x - r, y - r, x + r, y + r), fill=(120, 96, 58))
    bokeh = bokeh.filter(ImageFilter.GaussianBlur(26))
    im = ImageChops.add(im, bokeh)
    d = ImageDraw.Draw(im)

    # ---- 桌面（下半部分）
    d.rectangle((0, HORIZON, w, h), fill=(52, 41, 31))
    for i in range(26):                      # 木纹
        yy = HORIZON + 8 + i * 16
        if yy < h:
            d.line((0, yy, w, yy + rnd_shift(i)), fill=(60, 48, 36), width=2)
    # 桌面受光渐变（越靠下越暗）
    grad = Image.new("RGB", (w, h), (0, 0, 0))
    gd = ImageDraw.Draw(grad)
    for y in range(HORIZON, h):
        t = (y - HORIZON) / max(1, h - HORIZON)
        gd.line((0, y, w, y), fill=(int(26 * (1 - t)), int(20 * (1 - t)), int(14 * (1 - t))))
    im = ImageChops.add(im, grad)
    d = ImageDraw.Draw(im)

    # ---- 桌面静物（带投影）
    def shadow(box, blur=16, alpha=170):
        s = Image.new("L", (w, h), 0)
        ImageDraw.Draw(s).ellipse(box, fill=alpha)
        s = s.filter(ImageFilter.GaussianBlur(blur))
        return Image.composite(Image.new("RGB", (w, h), (10, 8, 6)), im, s)

    # 书本
    im = shadow((300, 430, 640, 500))
    d = ImageDraw.Draw(im)
    d.polygon([(306, 452), (628, 436), (640, 470), (318, 488)], fill=(196, 188, 172))
    d.polygon([(306, 452), (318, 488), (318, 496), (306, 460)], fill=(150, 142, 128))
    d.polygon([(628, 436), (640, 470), (640, 478), (628, 444)], fill=(120, 114, 102))

    # 马克杯
    im = shadow((820, 470, 1000, 528))
    d = ImageDraw.Draw(im)
    d.rounded_rectangle((838, 380, 962, 512), 16, fill=(228, 224, 214))
    d.ellipse((838, 368, 962, 400), fill=(244, 242, 236))
    d.ellipse((850, 374, 950, 394), fill=(74, 58, 44))
    d.arc((946, 414, 1004, 472), 270, 90, fill=(228, 224, 214), width=13)

    # 手机（屏幕亮着）
    d.polygon([(640, 512), (790, 496), (806, 604), (656, 622)], fill=(28, 30, 34))
    d.polygon([(652, 522), (780, 508), (793, 594), (665, 609)], fill=(38, 44, 56))
    d.polygon([(652, 522), (780, 508), (783, 528), (655, 542)], fill=(96, 130, 190))

    # ---- 背景虚化：把地平线以上的背景单独模糊，制造景深
    bg = im.crop((0, 0, w, HORIZON)).filter(ImageFilter.GaussianBlur(7))
    im.paste(bg, (0, 0))

    # ---- 暗角
    vig = Image.new("L", (w, h), 0)
    ImageDraw.Draw(vig).ellipse((-w * 0.30, -h * 0.45, w * 1.30, h * 1.45), fill=255)
    vig = vig.filter(ImageFilter.GaussianBlur(120)).point(lambda v: 96 + v * 159 // 255)
    im = Image.merge("RGB", [ImageChops.multiply(ch, vig) for ch in im.split()])

    # ---- 实时视频噪点
    n = Image.effect_noise((w, h), 10).convert("L").point(lambda v: int(v * 0.26))
    im = ImageChops.add(im, Image.merge("RGB", (n, n, n)))

    d = ImageDraw.Draw(im)
    d.text((34, h - 52), "PhoneHub Camera · 1080P · 30fps", font=font(24), fill=(238, 242, 250))
    d.ellipse((w - 150, 30, w - 134, 46), fill=(255, 82, 82))
    d.text((w - 126, 26), "LIVE", font=font(24, True), fill=(242, 246, 255))

    p = os.path.join(OUT, "camera.jpg")
    im.save(p, quality=90)
    return p


def rnd_shift(i):
    return ((i * 37) % 21) - 10


# ------------------------------------------------------------------ 2. 夜间地图
def make_map(w=1460, h=940, seed=20261006):
    rnd = random.Random(seed)
    BG = (26, 30, 36)
    PARK = (30, 43, 34)
    WATER = (26, 38, 52)
    ROAD = (52, 58, 67)
    ROAD2 = (41, 46, 54)
    im = Image.new("RGB", (w, h), BG)
    d = ImageDraw.Draw(im)

    # 公园 / 水域色块
    for _ in range(5):
        x, y = rnd.randint(0, w), rnd.randint(0, h)
        rx, ry = rnd.randint(70, 200), rnd.randint(55, 150)
        d.ellipse((x - rx, y - ry, x + rx, y + ry), fill=PARK)
    for _ in range(2):
        x, y = rnd.randint(0, w), rnd.randint(0, h)
        d.polygon([(x, y), (x + rnd.randint(180, 320), y + rnd.randint(-90, 90)),
                   (x + rnd.randint(220, 360), y + rnd.randint(60, 200)),
                   (x + rnd.randint(-40, 80), y + rnd.randint(90, 220))], fill=WATER)

    # 次干道
    for _ in range(14):
        if rnd.random() < 0.5:
            y = rnd.randint(0, h)
            d.line((0, y, w, y + rnd.randint(-100, 100)), fill=ROAD2, width=3)
        else:
            x = rnd.randint(0, w)
            d.line((x, 0, x + rnd.randint(-100, 100), h), fill=ROAD2, width=3)
    # 主干道
    for _ in range(6):
        if rnd.random() < 0.5:
            y = rnd.randint(0, h)
            d.line((0, y, w, y + rnd.randint(-70, 70)), fill=ROAD, width=8)
        else:
            x = rnd.randint(0, w)
            d.line((x, 0, x + rnd.randint(-70, 70), h), fill=ROAD, width=8)

    # 路名标注
    labels = ["中山路", "人民大道", "科技园路", "滨江东路", "文化街", "解放北路", "南湖环路", "学府路"]
    for i, t in enumerate(labels):
        x, y = rnd.randint(60, w - 220), rnd.randint(50, h - 60)
        d.text((x, y), t, font=font(17), fill=(96, 104, 116))

    # ---------------- 轨迹：起点→终点的基线 + 多重正弦扰动（横跨整图，蜿蜒自然）
    import math
    sx0, sy0 = 150, h - 170
    ex0, ey0 = w - 150, 180
    dx, dy = ex0 - sx0, ey0 - sy0
    L = math.hypot(dx, dy)
    nx, ny = -dy / L, dx / L          # 基线法向
    n = 280
    sm = []
    for i in range(n):
        t = i / (n - 1)
        bx, by = sx0 + dx * t, sy0 + dy * t
        amp = (135 * math.sin(t * math.pi) * (0.62 + 0.38 * math.sin(t * 6.1 + 0.7))
               + 46 * math.sin(t * 12.7 + 1.4) * math.sin(t * math.pi)
               + 18 * math.sin(t * 23.0))
        sm.append((bx + nx * amp, by + ny * amp))

    # 轨迹外发光
    glow = Image.new("RGB", (w, h), (0, 0, 0))
    gd = ImageDraw.Draw(glow)
    gd.line(sm, fill=(30, 80, 160), width=16, joint="curve")
    glow = glow.filter(ImageFilter.GaussianBlur(14))
    im = ImageChops.add(im, glow)
    d = ImageDraw.Draw(im)
    d.line(sm, fill=(77, 163, 255), width=6, joint="curve")

    # 轨迹上的时间点
    for i in range(0, len(sm), 52):
        px, py = sm[i]
        d.ellipse((px - 7, py - 7, px + 7, py + 7), fill=(28, 34, 42),
                  outline=(150, 195, 255), width=3)

    # 起点 / 终点
    sx, sy = sm[0]
    ex, ey = sm[-1]
    d.ellipse((ex - 20, ey - 20, ex + 20, ey + 20), fill=(255, 92, 92))
    d.ellipse((ex - 9, ey - 9, ex + 9, ey + 9), fill=(255, 235, 235))
    d.ellipse((sx - 20, sy - 20, sx + 20, sy + 20), fill=(96, 205, 130))
    d.ellipse((sx - 9, sy - 9, sx + 9, sy + 9), fill=(235, 255, 240))

    # 图例卡片
    card = (w - 268, 24, w - 24, 140)
    d.rounded_rectangle(card, 14, fill=(22, 26, 32), outline=(58, 66, 78), width=2)
    d.ellipse((w - 244, 50, w - 228, 66), fill=(96, 205, 130))
    d.text((w - 216, 46), "起点  08:12", font=font(19), fill=(226, 232, 240))
    d.ellipse((w - 244, 88, w - 228, 104), fill=(255, 92, 92))
    d.text((w - 216, 84), "终点  09:47", font=font(19), fill=(226, 232, 240))
    d.text((w - 244, 116), "轨迹点数 260 · 距离 4.8 km", font=font(15), fill=(150, 160, 175))

    p = os.path.join(OUT, "map.png")
    im.save(p)
    return p


if __name__ == "__main__":
    print(make_camera())
    print(make_map())
