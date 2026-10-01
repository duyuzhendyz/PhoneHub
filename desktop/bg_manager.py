"""
PhoneHub 桌面端 — 自定义界面背景

四种模式：
  solid  纯色
  grad   渐变色（两色 + 角度）
  image  图片（拉伸铺满）
  blur   图片并虚化（PIL 预模糊 + 可调变暗）

配置持久化到 ~/PhoneHub/data/background.json；
apply_background(window) 把样式直接作用到 FluentWindow。
"""

import os
import json
import math

_DATA_DIR = os.path.join(os.path.expanduser("~"), "PhoneHub", "data")
_BG_FILE = os.path.join(_DATA_DIR, "background.json")

DEFAULT = {
    "mode": "solid",          # solid | grad | image | blur
    "color": "#1C1C1C",
    "grad_a": "#1F2A44",
    "grad_b": "#3A1F44",
    "angle": 45,
    "image": "",
    "blur_radius": 22,
    "dim": 90,                # 0~255，图片上叠的暗色 alpha
    "accent": "#60CDFF",      # 主题色（强调/选中反馈）
}

_cache = None


def load_config():
    global _cache
    if _cache is not None:
        return dict(_cache)
    cfg = dict(DEFAULT)
    try:
        if os.path.exists(_BG_FILE):
            with open(_BG_FILE, "r", encoding="utf-8") as f:
                data = json.load(f) or {}
            cfg.update(data)
    except Exception:
        pass
    _cache = cfg
    return dict(cfg)


def save_config(cfg):
    global _cache
    merged = dict(DEFAULT)
    merged.update(load_config())
    merged.update(cfg or {})
    _cache = merged
    try:
        os.makedirs(_DATA_DIR, exist_ok=True)
        with open(_BG_FILE, "w", encoding="utf-8") as f:
            json.dump(merged, f, ensure_ascii=False, indent=2)
    except Exception:
        pass
    return merged


def _fwd(p):
    return (p or "").replace("\\", "/")


def _blurred(path, radius):
    """PIL 预模糊并缓存到 data 目录，返回可用的图片路径。"""
    try:
        from PIL import Image, ImageFilter
        if not os.path.exists(path):
            return path
        digest = abs(hash((os.path.abspath(path), int(radius), os.path.getmtime(path))))
        out = os.path.join(_DATA_DIR, "bg_cache_%d.jpg" % digest)
        if not os.path.exists(out):
            os.makedirs(_DATA_DIR, exist_ok=True)
            im = Image.open(path).convert("RGB")
            w, h = im.size
            scale = 1600.0 / max(w, h)
            if scale < 1:
                im = im.resize((max(1, int(w * scale)), max(1, int(h * scale))))
            im = im.filter(ImageFilter.GaussianBlur(radius=max(0.1, float(radius))))
            im.save(out, quality=88)
        return out
    except Exception:
        return path


def _background_value(cfg):
    """返回可直接放进 QSS 的 background 值字符串。"""
    mode = cfg.get("mode", "solid")
    if mode == "grad":
        a = cfg.get("grad_a", "#1F2A44")
        b = cfg.get("grad_b", "#3A1F44")
        ang = int(cfg.get("angle", 45)) % 360
        rad = math.radians(ang)
        x1 = 0.5 - 0.5 * math.cos(rad)
        y1 = 0.5 + 0.5 * math.sin(rad)
        x2 = 0.5 + 0.5 * math.cos(rad)
        y2 = 0.5 - 0.5 * math.sin(rad)
        return ("qlineargradient(x1:%.3f, y1:%.3f, x2:%.3f, y2:%.3f, stop:0 %s, stop:1 %s)"
                % (x1, y1, x2, y2, a, b))

    if mode in ("image", "blur"):
        path = cfg.get("image", "")
        if path and os.path.exists(path):
            if mode == "blur":
                path = _blurred(path, cfg.get("blur_radius", 22))
            return "url('%s')" % _fwd(path)
        return cfg.get("color", "#1C1C1C")

    return cfg.get("color", "#1C1C1C")


def build_qss(cfg=None):
    cfg = cfg or load_config()
    bg = _background_value(cfg)
    mode = cfg.get("mode", "solid")
    # 图片/虚化：拉伸铺满；纯色/渐变：直接 background
    if mode in ("image", "blur"):
        rule = ("FluentWindow { border-image: %s 0 0 0 0 stretch stretch; }" % bg)
    else:
        rule = ("FluentWindow { background: %s; }" % bg)
    # 让中间容器透明，露出窗口背景
    extra = (
        "FluentWindow QStackedWidget, FluentWindow QStackedWidget > QWidget "
        "{ background: transparent; }"
    )
    return rule + "\n" + extra


ACCENTS = ["#60CDFF", "#A78BFA", "#4ADE80", "#FB923C", "#F472B6", "#F87171", "#22D3EE", "#FACC15"]


def apply_accent(cfg=None):
    """把主题色同步到 qfluentwidgets 的全局强调色。"""
    try:
        from qfluentwidgets import setThemeColor
        c = (cfg or load_config()).get("accent", "#60CDFF")
        from PyQt5.QtGui import QColor
        setThemeColor(QColor(c))
    except Exception:
        pass


def apply_background(window, cfg=None):
    """把背景样式应用到主窗口（幂等，可反复调用）。"""
    try:
        window.setStyleSheet(build_qss(cfg))
    except Exception:
        pass