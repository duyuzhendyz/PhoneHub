"""运行时生成 QSS 需要的小图（勾选 / 单选点 / 下拉箭头 / 上下箭头）。

QSS 的 `image:` 只能引用文件；而且**用 border 拼三角形在 Qt 里不生效**（会渲染成小方块），
所以这些图形必须落成 PNG。生成到 %TEMP%，不进仓库。
"""
import os
import tempfile

from PyQt5.QtCore import QPoint, Qt
from PyQt5.QtGui import QColor, QPainter, QPen, QPixmap

def _assets_dir():  # _assets_dir_fixed
    """资产目录：优先 %TEMP%，拿不到就退到 ~/PhoneHub/data/ui_assets。

    ⚠️ 2026-10-23 实测踩坑：`tempfile.gettempdir()` 在**没有任何可用临时目录**的
    环境里会直接抛 FileNotFoundError（候选里连 %TEMP% 都不可用时）。这会让
    `import ui.assets` 失败 → palette.apply() 炸 → 「手机屏幕」子进程一起启动就退出
    （退出码 1），表现就是「窗口一直打不开」。所以这里必须兜底，不能让主题层
    因为一个临时目录把整个窗口拖死。
    """
    # ⚠️ 2026-10-23 实测：在受限沙箱里启动的桌面端，**用户目录不可写**
    #   （%USERPROFILE%\PhoneHub\data 的 ACL 里只有 CodexSandboxUsers:ReadAndExecute），
    #   makedirs 直接 WinError 5。而工程目录是可写的，所以**工程内优先**。
    here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))   # desktop/
    cands = [os.path.join(here, '.cache', 'ui_assets')]
    try:
        cands.append(os.path.join(tempfile.gettempdir(), 'phonehub_ui_assets'))
    except Exception:
        pass
    cands.append(os.path.join(os.path.expanduser('~'), 'PhoneHub', 'data', 'ui_assets'))
    for d in cands:
        try:
            os.makedirs(d, exist_ok=True)
            # 真正验证可写：只在目录存在是不够的
            probe = os.path.join(d, '.w')
            with open(probe, 'w') as f:
                f.write('1')
            os.remove(probe)
            return d
        except Exception:
            continue
    return cands[-1]


_DIR = _assets_dir()
_cache = {}


def _p(path):
    return path.replace('\\', '/')


def _poly(path, pts, color, size):
    pm = QPixmap(*size)
    pm.fill(Qt.transparent)
    p = QPainter(pm)
    p.setRenderHint(QPainter.Antialiasing)
    p.setPen(Qt.NoPen)
    p.setBrush(QColor(color))
    p.drawPolygon(*[QPoint(*q) for q in pts])
    p.end()
    pm.save(path)


def ensure(pal):
    """按调色板生成（或复用）四个小图，返回 {'check','dot','arrow','arrow_up'}。"""
    key = (pal['check_mark'], pal['arrow'])
    if key in _cache:
        return _cache[key]
    os.makedirs(_DIR, exist_ok=True)
    tag = '%s_%s' % (pal['check_mark'].lstrip('#'), pal['arrow'].lstrip('#'))

    check = os.path.join(_DIR, 'check_%s.png' % tag)
    if not os.path.exists(check):
        pm = QPixmap(13, 13)
        pm.fill(Qt.transparent)
        p = QPainter(pm)
        p.setRenderHint(QPainter.Antialiasing)
        p.setPen(QPen(QColor(pal['check_mark']), 1.8, Qt.SolidLine, Qt.RoundCap, Qt.RoundJoin))
        p.drawPolyline(QPoint(3, 6), QPoint(5, 9), QPoint(10, 3))
        p.end()
        pm.save(check)

    dot = os.path.join(_DIR, 'dot_%s.png' % tag)
    if not os.path.exists(dot):
        pm = QPixmap(13, 13)
        pm.fill(Qt.transparent)
        p = QPainter(pm)
        p.setRenderHint(QPainter.Antialiasing)
        p.setPen(Qt.NoPen)
        p.setBrush(QColor(pal['check_mark']))
        p.drawEllipse(3, 3, 7, 7)
        p.end()
        pm.save(dot)

    arrow = os.path.join(_DIR, 'arrow_%s.png' % tag)
    if not os.path.exists(arrow):
        _poly(arrow, [(0, 0), (9, 0), (4, 5)], pal['arrow'], (9, 5))

    arrow_up = os.path.join(_DIR, 'arrow_up_%s.png' % tag)
    if not os.path.exists(arrow_up):
        _poly(arrow_up, [(0, 5), (9, 5), (4, 0)], pal['arrow'], (9, 5))

    out = dict(check=_p(check), dot=_p(dot), arrow=_p(arrow), arrow_up=_p(arrow_up))
    _cache[key] = out
    return out
