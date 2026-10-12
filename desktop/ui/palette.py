"""调色板与全局 QSS。

**所有颜色都是 2026-10-04 对真机 tkinter 实测得到的**（tk 8.6.9，`ttk.Style().theme_use()` = vista）：

    ttk 主题       vista
    字体           Microsoft YaHei UI 9pt（TkDefaultFont / TkHeadingFont）
    窗口底色       #F0F0F0      SystemButtonFace
    文字           #000000      SystemWindowText
    按钮 底/边     #E1E1E1 / #ADADAD（纯平无渐变）
    输入框 底/边   #FFFFFF / #7A7A7A
    Labelframe 边  #DCDCDC
    Notebook 边    #D9D9D9（选中标签 #FFFFFF）
    Treeview 底/边 #FFFFFF / #828790（表头白底）
    选中行         #0078D7
    进度条         #06B025 / 槽 #E6E6E6
    滑块           头 #007AD9 / 轨道 #D6D6D6（已滑过不填充）
"""
import json
import os

_SETTINGS_DIR = os.path.join(os.path.expanduser("~"), "PhoneHub", "data")
_THEME_FILE = os.path.join(_SETTINGS_DIR, "theme.json")

# ---------------------------------------------------------------- 浅色（= 实测值）
LIGHT = dict(
    window='#F0F0F0', field='#FFFFFF',
    text='#000000', text_dim='#6D6D6D', text_disabled='#6D6D6D',
    btn='#E1E1E1', btn_border='#ADADAD',
    btn_hover='#E5F1FB', btn_hover_border='#0078D7',
    btn_press='#CDE4F7', btn_press_border='#005499',
    btn_dis='#CCCCCC', btn_dis_border='#BFBFBF',
    entry_border='#7A7A7A',
    frame_border='#DCDCDC',
    tab_border='#D9D9D9', tab_sel='#FFFFFF', tab_un='#F0F0F0',
    tree_border='#828790', header='#FFFFFF',
    select='#0078D7', select_text='#FFFFFF',
    trough='#E6E6E6', chunk='#06B025',
    groove='#D6D6D6', thumb='#007AD9',
    scroll_border='#DCDCDC', scroll_thumb='#F0F0F0',
    check_border='#7A7A7A', check_mark='#1A1A1A',
    arrow='#4A4A4A',
    menu_hl='#0078D7',
    danger='#C42B1C', danger_hover='#A82318', danger_text='#FFFFFF',
    info_bg='#E5F1FB', info_border='#0078D7',
    warn_bg='#FFF4CE', warn_border='#9D5D00',
    err_bg='#FDE7E9', err_border='#C42B1C',
    ok_bg='#DFF6DD', ok_border='#107C10',
    nav_sel='#CCE4F7', nav_hover='#E5F1FB',
    card='#F0F0F0',
    alt_row='#F7F7F7',
    # ---- 风格参数（其它风格会覆盖这几个）----
    r_sm=2, r_lg=2, font='Microsoft YaHei UI', fs=9,
    btn_shape='rect', btn_fill='flat', input_style='box', tab_style='tab',
    density='normal', border_w=1, bevel=False,
    # 风格覆盖规则用的名字（与 _expand 出来的保持一致）
    btn_bg='#E1E1E1', track='#E6E6E6', panel_border='#DCDCDC',
    # ---- 兼容旧代码的键名（页面里大量 c['success'] / c['accent'] 这类用法）----
    bg='#F0F0F0', surface='#F0F0F0', surface_hover='#E5F1FB',
    border='#ADADAD', border_subtle='#DCDCDC',
    text_secondary='#6D6D6D', accent='#0078D7', accent_hover='#005499',
    success='#107C10', warning='#9D5D00', error='#C42B1C',
    card_border='#DCDCDC', flyout='#FFFFFF',
)

# ---------------------------------------------------------------- 深色（同形状换配色）
DARK = dict(
    window='#2B2B2B', field='#1E1E1E',
    text='#E8E8E8', text_dim='#9A9A9A', text_disabled='#6E6E6E',
    btn='#3A3A3A', btn_border='#5A5A5A',
    btn_hover='#454545', btn_hover_border='#6FA8DC',
    btn_press='#2A2A2A', btn_press_border='#3C7FB1',
    btn_dis='#333333', btn_dis_border='#454545',
    entry_border='#6A6A6A',
    frame_border='#3D3D3D',
    tab_border='#4A4A4A', tab_sel='#2B2B2B', tab_un='#333333',
    tree_border='#5A5A5A', header='#3A3A3A',
    select='#2A5B8C', select_text='#FFFFFF',
    trough='#232323', chunk='#1F8A34',
    groove='#3D3D3D', thumb='#3C7FB1',
    scroll_border='#454545', scroll_thumb='#3A3A3A',
    check_border='#6A6A6A', check_mark='#D0D0D0',
    arrow='#B0B0B0',
    menu_hl='#2A5B8C',
    danger='#8B2318', danger_hover='#6E1B12', danger_text='#FFFFFF',
    info_bg='#33404D', info_border='#3C7FB1',
    warn_bg='#4A3F1E', warn_border='#C7A33B',
    err_bg='#4A2A2C', err_border='#C42B1C',
    ok_bg='#243A22', ok_border='#4E9A46',
    nav_sel='#2A5B8C', nav_hover='#3A3A3A',
    card='#2B2B2B',
    alt_row='#262626',
    # ---- 风格参数 ----
    r_sm=2, r_lg=2, font='Microsoft YaHei UI', fs=9,
    btn_shape='rect', btn_fill='flat', input_style='box', tab_style='tab',
    density='normal', border_w=1, bevel=False,
    btn_bg='#3A3A3A', track='#232323', panel_border='#3D3D3D',
    # ---- 兼容旧代码的键名 ----
    bg='#2B2B2B', surface='#2B2B2B', surface_hover='#454545',
    border='#5A5A5A', border_subtle='#3D3D3D',
    text_secondary='#9A9A9A', accent='#6FA8DC', accent_hover='#3C7FB1',
    success='#4E9A46', warning='#C7A33B', error='#FF99A4',
    card_border='#3D3D3D', flyout='#2B2B2B',
)

def _rgb(h):
    return [int(h[i:i + 2], 16) for i in (1, 3, 5)]


def _shade(h, t):
    """t>0 往白靠（变亮），t<0 往黑靠（变暗）。"""
    r, g, b = _rgb(h)
    if t >= 0:
        return '#%02X%02X%02X' % tuple(int(v + (255 - v) * t) for v in (r, g, b))
    k = 1 + t
    return '#%02X%02X%02X' % tuple(int(v * k) for v in (r, g, b))


def _luma(h):
    r, g, b = _rgb(h)
    return (r * 299 + g * 587 + b * 114) / 1000


_FONT = '"Microsoft YaHei UI", "Segoe UI", sans-serif'
_palette_name = None
_cached_qss = {}

# ============================== 主题 ==============================
# 软件里**只有两套**：'ttk-light' / 'ttk-dark'，即上面按真机实测值复刻的 ttk 外观。
# 核对：python -c "import sys;sys.path.insert(0,'desktop');from ui.palette import THEMES;print(len(THEMES))"
#
# 另外 9 套现代风格（win11/macos/m3/shadcn/github/vscode/nord/linear/aero）的配色数据
# 仍留在 ui/designs.py，但**已从软件的 THEMES 摘掉** —— 它们只在 desktop/ui_showcase.py
# 里并排预览用，走下面的 SHOWCASE，不参与 theme_items()、不出现在设置页下拉里。
from .designs import STYLES as _DESIGNS      # noqa: E402


def _expand(d):
    """把演示风格的「简版配色」补成 app 需要的完整调色板。"""
    return dict(
        window=d['bg'], field=d['input_bg'],
        text=d['text'], text_dim=d['dim'], text_disabled=d['dim'],
        btn=d['btn_bg'], btn_border=d['btn_border'],
        btn_hover=d['btn_hover'], btn_hover_border=d['accent'],
        btn_press=d['sel'], btn_press_border=d['accent'],
        btn_dis=d['track'], btn_dis_border=d['border'],
        entry_border=d['input_border'], input_border=d['input_border'],
        frame_border=d['panel_border'],
        tab_border=d['panel_border'], tab_sel=d['panel'], tab_un=d['bg'],
        tree_border=d['panel_border'], header=d['panel'],
        select=d['sel'], select_text=d['sel_text'],
        trough=d['track'], chunk=d['chunk'],
        groove=d['input_border'], thumb=d['accent'],
        scroll_border=d['panel_border'], scroll_thumb=d['input_border'],
        check_border=d['input_border'], check_mark=d['on_accent'],
        arrow=d['dim'],
        menu_hl=d['accent'],
        danger='#C42B1C', danger_hover='#A82318', danger_text='#FFFFFF',
        info_bg=d['sel'], info_border=d['accent'],
        warn_bg=d['track'], warn_border='#9D5D00',
        err_bg=d['track'], err_border='#C42B1C',
        ok_bg=d['track'], ok_border='#107C10',
        nav_sel=d['sel'], nav_hover=d['btn_hover'],
        card=d['panel'], alt_row=d['panel'],
        r_sm=d['r_sm'], r_lg=d['r_lg'], font=d['font'], fs=d['fs'],
        # 保留演示风格的原始键名，让「风格覆盖规则」两端名字一致
        btn_bg=d['btn_bg'], track=d['track'],
        panel=d['panel'], panel_border=d['panel_border'],
        # 形状 / 装饰 / 疏密（这些才是把各套风格拉开差距的东西）
        btn_shape=d.get('btn_shape', 'rect'), btn_fill=d.get('btn_fill', 'flat'),
        input_style=d.get('input_style', 'box'), tab_style=d.get('tab_style', 'tab'),
        density=d.get('density', 'normal'), border_w=d.get('border_w', 1),
        bevel=d.get('bevel', False),
        # 旧键名别名
        bg=d['bg'], surface=d['panel'], surface_hover=d['btn_hover'],
        border=d['border'], border_subtle=d['panel_border'],
        text_secondary=d['dim'], accent=d['accent'], accent_hover=d['accent_hover'],
        success='#107C10', warning='#9D5D00', error='#C42B1C',
        card_border=d['panel_border'], flyout=d['panel'],
    )


THEMES = {'ttk-light': LIGHT, 'ttk-dark': DARK}
THEME_LABELS = {'ttk-light': 'ttk 浅色（本机实测）', 'ttk-dark': 'ttk 深色（本机实测）'}

# ---- 仅供 ui_showcase.py 预览：9 套现代风格，**不属于软件提供的主题** ----
SHOWCASE = {d['key']: _expand(d) for d in _DESIGNS}
SHOWCASE_LABELS = {d['key']: d['name'] for d in _DESIGNS}
SHOWCASE_ORDER = [d['key'] for d in _DESIGNS]

# 旧值兼容：theme.json 里以前存过 'light' / 'dark'，以及那 9 套现代风格。
# 'light'/'dark' 直接映射；已下架的风格按它自己的明暗退到对应 ttk 主题
# （原先选 nord/vscode 这种深色的，不该被甩到浅色上闪一下白）。
_ALIAS = {'light': 'ttk-light', 'dark': 'ttk-dark'}
_RETIRED = {k: ('ttk-dark' if _luma(v['window']) <= 140 else 'ttk-light')
            for k, v in SHOWCASE.items()}


def resolve(name):
    """把外部传来的名字归一到 THEMES 的键（未知值一律退回 ttk-light）。"""
    name = _ALIAS.get(name, name)
    if name in THEMES:
        return name
    return _RETIRED.get(name, 'ttk-light')


def theme_items():
    """[(key, 显示名)]，给设置页的下拉框用 —— 只有软件真正提供的两套。"""
    return [(k, THEME_LABELS[k]) for k in ('ttk-light', 'ttk-dark')]


def current_name():
    """当前主题键。首次调用时从 theme.json 读。"""
    global _palette_name
    if _palette_name is None:
        _palette_name = 'ttk-light'          # 默认：本机 ttk 浅色
        try:
            if os.path.exists(_THEME_FILE):
                with open(_THEME_FILE, 'r', encoding='utf-8') as f:
                    v = json.load(f).get('theme', 'ttk-light')
                    if v:
                        _palette_name = resolve(v)
        except Exception:
            pass
    return _palette_name


def current():
    return THEMES.get(current_name(), LIGHT)


def color(key):
    return current()[key]


def is_dark(pal=None):
    """当前（或给定）调色板是不是深色 —— **唯一的明暗判定入口**。

    ⚠️ 以前各处判断明暗是写 `current_name() == 'dark'`，但主题键一直是 `ttk-light` /
    `ttk-dark`（更早还有 win11/macos/github/vscode/nord 那一批），**永远不等于 'dark'**
    → 标题栏的 DWM 暗色属性永远设不上、深色主题下标题栏仍是白底黑字。
    这里改成按窗口底色的亮度判断（`_luma <= 140`，与 `_overrides()` 里算 light 的阈值一致），
    以后再加任何深色主题都自动生效，不需要再补一处 `== 'ttk-dark'`。
    """
    c = pal or current()
    try:
        return _luma(c['window']) <= 140
    except Exception:
        return False


def set_palette(name, save=True):
    """切换主题并落盘。name 可以是任意主题键，也兼容旧的 'light'/'dark'。"""
    global _palette_name, _cached_qss
    _palette_name = resolve(name)
    _cached_qss.clear()
    if save:
        try:
            os.makedirs(_SETTINGS_DIR, exist_ok=True)
            with open(_THEME_FILE, 'w', encoding='utf-8') as f:
                json.dump({'theme': _palette_name}, f)
        except Exception:
            pass


def build_palette(pal=None):
    """生成与主题匹配的 QPalette。

    ⚠️ **只设 QSS 是不够的**：有些颜色 Qt 不走样式表，而是从应用调色板取 ——
    最典型的就是**列表/表格的交替行底色**（`setAlternatingRowColors(True)` 用的
    `QPalette.AlternateBase`）。不设调色板的话，深色主题下每隔一行还是系统默认的浅色
    （实测 `#F5F5F5`），配上 QSS 给的浅色文字 → **那一行完全看不见**。
    占位提示文字、禁用态、选中高亮、Tooltip 同理。
    """
    from PyQt5.QtGui import QColor, QPalette
    c = pal or current()
    p = QPalette()
    p.setColor(QPalette.Window, QColor(c['window']))
    p.setColor(QPalette.WindowText, QColor(c['text']))
    p.setColor(QPalette.Base, QColor(c['field']))
    p.setColor(QPalette.AlternateBase, QColor(c['alt_row']))
    p.setColor(QPalette.Text, QColor(c['text']))
    p.setColor(QPalette.Button, QColor(c['btn']))
    p.setColor(QPalette.ButtonText, QColor(c['text']))
    p.setColor(QPalette.BrightText, QColor(c['danger']))
    p.setColor(QPalette.Highlight, QColor(c['select']))
    p.setColor(QPalette.HighlightedText, QColor(c['select_text']))
    p.setColor(QPalette.ToolTipBase, QColor(c['field']))
    p.setColor(QPalette.ToolTipText, QColor(c['text']))
    p.setColor(QPalette.Link, QColor(c['select']))
    try:                                    # Qt 5.12+
        p.setColor(QPalette.PlaceholderText, QColor(c['text_dim']))
    except Exception:
        pass
    # 禁用态
    for role in (QPalette.WindowText, QPalette.Text, QPalette.ButtonText):
        p.setColor(QPalette.Disabled, role, QColor(c['text_disabled']))
    p.setColor(QPalette.Disabled, QPalette.Base, QColor(c['btn_dis']))
    p.setColor(QPalette.Disabled, QPalette.Button, QColor(c['btn_dis']))
    p.setColor(QPalette.Disabled, QPalette.Highlight, QColor(c['btn_dis']))
    p.setColor(QPalette.Disabled, QPalette.HighlightedText, QColor(c['text_disabled']))
    return p


def apply(app=None):
    """把当前主题的 QSS + QPalette 一起套到应用上（切主题时也要调）。"""
    from PyQt5.QtWidgets import QApplication
    app = app or QApplication.instance()
    if app is None:
        return
    app.setPalette(build_palette())
    app.setStyleSheet(build_qss())


def _overrides(c):
    """按风格的「形状 / 装饰 / 疏密」参数追加 QSS。

    基础模板只管配色与基本结构；**各套风格的真正差别在这里** ——
    QSS 是后写覆盖先写，所以这些规则追加在末尾就能生效。
    """
    out = []
    light = _luma(c['window']) > 140

    # ---------------- 疏密 ----------------
    d = c.get('density', 'normal')
    if d == 'compact':
        out.append('QPushButton { padding: 1px 9px; min-height: 13px; }'
                   'QLineEdit, QComboBox, QSpinBox, QDoubleSpinBox { padding: 1px 4px; min-height: 13px; }'
                   'QListWidget::item, QTreeWidget::item { padding: 1px 4px; }')
    elif d == 'roomy':
        out.append('QPushButton { padding: 5px 18px; min-height: 20px; }'
                   'QLineEdit, QComboBox, QSpinBox, QDoubleSpinBox { padding: 5px 8px; min-height: 18px; }'
                   'QListWidget::item, QTreeWidget::item { padding: 5px 7px; }')

    # ---------------- 按钮形状 ----------------
    if c.get('btn_shape') == 'pill':
        out.append('QPushButton, QToolButton { border-radius: 999px; }')

    fill = c.get('btn_fill', 'flat')
    if fill == 'gradient':
        out.append('QPushButton { background: qlineargradient(x1:0, y1:0, x2:0, y2:1,'
                   ' stop:0 %s, stop:1 %s); }'
                   % (_shade(c['btn_bg'], 0.10), _shade(c['btn_bg'], -0.09)))
        out.append('QPushButton:hover { background: qlineargradient(x1:0, y1:0, x2:0, y2:1,'
                   ' stop:0 %s, stop:1 %s); }'
                   % (_shade(c['btn_hover'], 0.12), _shade(c['btn_hover'], -0.06)))
    elif fill == 'gloss':
        # 玻璃高光：上半段亮、中间一道分界、下半段暗，再加一条高光顶边
        out.append('QPushButton { background: qlineargradient(x1:0, y1:0, x2:0, y2:1,'
                   ' stop:0 %s, stop:0.48 %s, stop:0.5 %s, stop:1 %s); }'
                   % (_shade(c['btn_bg'], 0.55), _shade(c['btn_bg'], 0.18),
                      _shade(c['btn_bg'], -0.05), _shade(c['btn_bg'], -0.18)))
        out.append('QPushButton:hover { background: qlineargradient(x1:0, y1:0, x2:0, y2:1,'
                   ' stop:0 %s, stop:0.48 %s, stop:0.5 %s, stop:1 %s); }'
                   % (_shade(c['btn_hover'], 0.6), _shade(c['btn_hover'], 0.2),
                      _shade(c['btn_hover'], -0.04), _shade(c['btn_hover'], -0.16)))
        out.append('QPushButton { border-top: 1px solid %s; }' % _shade(c['btn_bg'], 0.7))

    if c.get('bevel'):
        # 立体斜面：输入类控件左上偏暗、右下偏亮（Win7 那种内凹感）
        out.append('QLineEdit, QComboBox, QSpinBox, QDoubleSpinBox, QTextEdit {'
                   ' border-top-color: %s; border-left-color: %s;'
                   ' border-right-color: %s; border-bottom-color: %s; }'
                   % (_shade(c['input_border'], -0.3), _shade(c['input_border'], -0.22),
                      _shade(c['input_border'], 0.25), _shade(c['input_border'], 0.3)))

    # ---------------- 输入框形态 ----------------
    ist = c.get('input_style', 'box')
    if ist == 'underline':
        # Fluent 风：只留一条底边
        out.append('QLineEdit, QTextEdit, QPlainTextEdit, QSpinBox, QDoubleSpinBox {'
                   ' border: none; border-bottom: 1px solid %s; border-radius: 0px;'
                   ' background: %s; padding-bottom: 3px; }'
                   % (c['entry_border'], c['field']))
        out.append('QLineEdit:focus, QTextEdit:focus, QPlainTextEdit:focus {'
                   ' border-bottom: 2px solid %s; }' % c['select'])
    elif ist == 'filled':
        # Material 风：无描边、填充底，聚焦时底部一条强调色
        fill_bg = _shade(c['field'], -0.05 if light else 0.07)
        out.append('QLineEdit, QTextEdit, QPlainTextEdit, QSpinBox, QDoubleSpinBox {'
                   ' border: none; border-bottom: 1px solid %s; border-top-left-radius: %dpx;'
                   ' border-top-right-radius: %dpx; border-bottom-left-radius: 0px;'
                   ' border-bottom-right-radius: 0px; background: %s; }'
                   % (c['entry_border'], c['r_sm'], c['r_sm'], fill_bg))
        out.append('QLineEdit:focus, QTextEdit:focus, QPlainTextEdit:focus {'
                   ' border-bottom: 2px solid %s; }' % c['select'])

    # ---------------- 标签页形态 ----------------
    ts = c.get('tab_style', 'tab')
    if ts == 'underline':
        out.append('QTabBar::tab { background: transparent; border: none;'
                   ' border-bottom: 2px solid transparent; border-radius: 0px;'
                   ' padding: 5px 12px; margin: 0 1px; }'
                   'QTabBar::tab:selected { background: transparent;'
                   ' border-bottom: 2px solid %s; padding-bottom: 5px; }' % c['select'])
    elif ts == 'segment':
        seg_bg = _shade(c['track'], -0.04 if light else 0.06)
        out.append('QTabBar::tab { background: %s; border: none; border-radius: 999px;'
                   ' padding: 4px 15px; margin: 2px 3px; color: %s; }'
                   % (seg_bg, c['text_dim']))
        out.append('QTabBar::tab:hover { color: %s; }' % c['text'])
        out.append('QTabBar::tab:selected { background: %s; color: %s; padding-bottom: 4px; }'
                   % (c['select'], c['select_text']))

    return '\n'.join(out)


def build_qss(pal=None):
    """生成全局 QSS（结果按配色缓存）。"""
    name = current_name() if pal is None else 'custom'
    if name in _cached_qss:
        return _cached_qss[name]
    c = pal or current()
    from . import assets
    a = assets.ensure(c)
    qss = _TEMPLATE % dict(
        c, font='"%s", "Microsoft YaHei UI", sans-serif' % c.get('font', 'Microsoft YaHei UI'),
        fs=c.get('fs', 9), r_sm=c.get('r_sm', 2), r_lg=c.get('r_lg', 2),
        check=a['check'], dot=a['dot'], arrow=a['arrow'], arrow_up=a['arrow_up'],
        danger_hover=c['danger_hover'],
        info_fg=c['text'], ok_fg=c['text'],
    )
    # 风格专属规则（形状 / 装饰 / 疏密）追加在末尾 —— QSS 后写覆盖先写
    extra = _overrides(c)
    if extra:
        qss += '\n' + extra
    if pal is None:
        _cached_qss[name] = qss
    return qss


_TEMPLATE = """
* { font-family: %(font)s; font-size: %(fs)spt; }
QWidget { background: %(window)s; color: %(text)s; }
QScrollArea, QScrollArea > QWidget > QWidget { background: %(window)s; }
QAbstractScrollArea::corner { background: %(window)s; border: none; }
QLabel { background: transparent; }
QLabel#h1 { font-size: 13pt; font-weight: 600; }
QLabel#h2 { font-size: 10pt; font-weight: 600; }
QLabel#h3 { font-size: 9pt;  font-weight: 600; }
QLabel#cap { color: %(text_dim)s; }
QLabel#mono { font-family: Consolas, monospace; }
QLabel#dim { color: %(text_dim)s; }
/* 「未静音」这类警示标签：颜色跟主题走，不要在页面里写死 */
QLabel#muteIndicator { color: %(danger)s; font-weight: 600; }

/* ---------------- 按钮：纯平 #E1E1E1 + 1px #ADADAD ---------------- */
QPushButton {
    background: %(btn)s; border: 1px solid %(btn_border)s; border-radius: 2px;
    padding: 2px 11px; min-height: 16px; color: %(text)s;
    border-radius: %(r_sm)dpx;
}
QPushButton:hover { background: %(btn_hover)s; border-color: %(btn_hover_border)s; }
QPushButton:pressed { background: %(btn_press)s; border-color: %(btn_press_border)s; }
QPushButton:disabled {
    background: %(btn_dis)s; color: %(text_disabled)s; border-color: %(btn_dis_border)s;
}
QPushButton#primary { background: %(btn)s; border: 1px solid %(select)s; font-weight: 600; }
QPushButton#primary:hover { background: %(btn_hover)s; }
QPushButton#primary:pressed { background: %(btn_press)s; }
/* 可选中按钮（如设置页的「深色/浅色主题」）：选中态 = 当前生效的那个 */
QPushButton:checked {
    background: %(btn_press)s; border-color: %(select)s; font-weight: 600;
}
QPushButton#danger { background: %(danger)s; color: %(danger_text)s; border-color: %(danger)s; }
QPushButton#danger:hover { background: %(danger_hover)s; }
/* 「文字按钮」(`#flat`)：投屏页那一批小按钮用它。
   需求：用户说这些按钮是「蓝色的条条的按钮」，要**真正的按钮**。
   原来是无底色、无描边、只有蓝字 + hover 下划线 —— 一屏十几个排下来像一排蓝色链接，
   既不像按钮、也看不出边界。现在给它一套完整的按钮外观：
     常态 = 浅底 + 描边 + 正常文字色（不再是蓝字，蓝色留给真正的主操作）
     hover = 加深底色 + 强调色描边
     pressed = 更深一档
   这样它和 `#primary` 的关系变成「次级按钮 vs 主按钮」，层次仍在但都是按钮。 */
QPushButton#flat {
    background: %(btn)s; border: 1px solid %(btn_border)s;
    border-radius: %(r_sm)dpx; color: %(text)s; padding: 4px 9px;
}
QPushButton#flat:hover { background: %(btn_hover)s; border-color: %(select)s; }
QPushButton#flat:pressed { background: %(btn_press)s; border-color: %(select)s; }
QPushButton#flat:disabled {
    background: %(btn_dis)s; color: %(text_disabled)s; border-color: %(btn_dis_border)s;
}
QToolButton {
    background: transparent; border: 1px solid transparent;
    border-radius: %(r_sm)dpx; padding: 2px 4px;
}
QToolButton:hover { background: %(btn_hover)s; border-color: %(btn_hover_border)s; }
QToolButton:checked { background: %(btn_press)s; border-color: %(btn_press_border)s; }
QToolButton:disabled { color: %(text_disabled)s; }

/* ---------------- 输入 ---------------- */
QLineEdit, QTextEdit, QPlainTextEdit, QSpinBox, QDoubleSpinBox {
    background: %(field)s; color: %(text)s; border: 1px solid %(entry_border)s;
    border-radius: %(r_sm)dpx; padding: 2px 3px;
    selection-background-color: %(select)s; selection-color: %(select_text)s;
}
QLineEdit:focus, QTextEdit:focus, QPlainTextEdit:focus, QSpinBox:focus { border-color: %(select)s; }
QLineEdit:disabled, QTextEdit:disabled, QSpinBox:disabled {
    background: %(btn_dis)s; color: %(text_disabled)s;
}
QLineEdit[readOnly="true"] { background: %(btn_dis)s; color: %(text_dim)s; }
QSpinBox::up-button, QSpinBox::down-button, QDoubleSpinBox::up-button, QDoubleSpinBox::down-button {
    width: 15px; background: %(btn)s; border-left: 1px solid %(btn_border)s;
}
QSpinBox::up-button, QDoubleSpinBox::up-button { border-bottom: 1px solid %(btn_border)s; }
QSpinBox::up-arrow, QDoubleSpinBox::up-arrow { image: url(%(arrow_up)s); width: 7px; height: 4px; }
QSpinBox::down-arrow, QDoubleSpinBox::down-arrow { image: url(%(arrow)s); width: 7px; height: 4px; }

/* ---------------- 下拉框 ---------------- */
QComboBox {
    background: %(btn)s; border: 1px solid %(btn_border)s; border-radius: %(r_sm)dpx;
    padding: 2px 4px; min-height: 16px; color: %(text)s;
}
QComboBox:hover { border-color: %(btn_hover_border)s; }
QComboBox:disabled { background: %(btn_dis)s; color: %(text_disabled)s; }
QComboBox::drop-down {
    subcontrol-origin: padding; subcontrol-position: center right;
    width: 17px; border-left: 1px solid %(btn_border)s; background: transparent;
}
QComboBox::down-arrow { image: url(%(arrow)s); width: 9px; height: 5px; }
QComboBox QAbstractItemView {
    background: %(field)s; color: %(text)s; border: 1px solid %(btn_border)s;
    selection-background-color: %(select)s; selection-color: %(select_text)s; outline: 0;
}

/* ---------------- 勾选 / 单选 ---------------- */
QCheckBox, QRadioButton { background: transparent; color: %(text)s; spacing: 5px; }
QCheckBox::indicator, QRadioButton::indicator {
    width: 13px; height: 13px; border: 1px solid %(check_border)s; background: %(field)s;
}
QCheckBox::indicator { border-radius: 1px; }
QRadioButton::indicator { border-radius: 7px; }
QCheckBox::indicator:checked { image: url(%(check)s); }
QRadioButton::indicator:checked { image: url(%(dot)s); }
QCheckBox:disabled, QRadioButton:disabled { color: %(text_disabled)s; }

/* ---------------- 滑块 ---------------- */
QSlider { background: transparent; }
QSlider::groove:horizontal { height: 3px; background: %(groove)s; border: none; border-radius: 0px; }
QSlider::handle:horizontal {
    width: 7px; height: 17px; margin: -7px 0; border-radius: 2px; background: %(thumb)s;
}
QSlider::groove:vertical { width: 3px; background: %(groove)s; border: none; }
QSlider::handle:vertical {
    height: 7px; width: 17px; margin: 0 -7px; border-radius: 2px; background: %(thumb)s;
}

/* ---------------- 进度条 ---------------- */
QProgressBar {
    background: %(trough)s; border: 1px solid %(btn_border)s; border-radius: 0px;
    height: 16px; text-align: center; color: %(text)s;
}
QProgressBar::chunk { background: %(chunk)s; border-radius: 0px; }

/* ---------------- 列表 / 表格 / 树 ---------------- */
QListWidget, QTableWidget, QTreeWidget, QListView, QTableView, QTreeView {
    background: %(field)s; color: %(text)s; border: 1px solid %(tree_border)s; outline: 0;
}
QListWidget::item, QTreeWidget::item, QListView::item, QTreeView::item { padding: 2px 4px; }
QListWidget::item:hover, QTreeWidget::item:hover { background: %(btn_hover)s; }
QListWidget::item:selected, QTableWidget::item:selected, QTreeWidget::item:selected,
QListView::item:selected, QTableView::item:selected, QTreeView::item:selected {
    background: %(select)s; color: %(select_text)s;
}
QTableWidget { gridline-color: %(frame_border)s; }
QHeaderView { background: transparent; }
QHeaderView::section {
    background: %(header)s; color: %(text)s; border: none;
    border-right: 1px solid %(frame_border)s; border-bottom: 1px solid %(tree_border)s;
    padding: 2px 4px;
}
QTableCornerButton::section { background: %(header)s; border: none; }

/* ---------------- 标签页 ---------------- */
QTabWidget::pane { border: 1px solid %(tab_border)s; background: %(tab_un)s; top: -1px; }
QTabBar { background: transparent; }
QTabBar::tab {
    background: %(tab_un)s; color: %(text)s; border: 1px solid %(tab_border)s;
    border-bottom: none; border-top-left-radius: %(r_sm)dpx; border-top-right-radius: %(r_sm)dpx;
    padding: 3px 10px; margin-right: 2px; margin-bottom: -1px;
}
QTabBar::tab:selected { background: %(tab_sel)s; padding-bottom: 4px; }

/* ---------------- 分组框 ---------------- */
QGroupBox {
    border: 1px solid %(frame_border)s; border-radius: %(r_lg)dpx;
    margin-top: 8px; padding-top: 7px; background: transparent;
}
QGroupBox::title {
    subcontrol-origin: margin; left: 7px; padding: 0 3px; color: %(text)s;
}

/* ---------------- 滚动条 ---------------- */
QScrollBar:vertical { background: %(window)s; width: 15px; border-left: 1px solid %(scroll_border)s; }
QScrollBar::handle:vertical {
    background: %(scroll_thumb)s; border: 1px solid %(scroll_border)s;
    border-radius: 2px; min-height: 22px; margin: 1px;
}
QScrollBar:horizontal { background: %(window)s; height: 15px; border-top: 1px solid %(scroll_border)s; }
QScrollBar::handle:horizontal {
    background: %(scroll_thumb)s; border: 1px solid %(scroll_border)s;
    border-radius: 2px; min-width: 22px; margin: 1px;
}
QScrollBar::add-line, QScrollBar::sub-line { width: 0; height: 0; }
QScrollBar::add-page, QScrollBar::sub-page { background: transparent; }

/* ---------------- 菜单 / 提示 / 状态栏 ---------------- */
QMenuBar { background: %(window)s; border-bottom: 1px solid %(frame_border)s; }
QMenuBar::item { background: transparent; padding: 3px 9px; }
QMenuBar::item:selected { background: %(menu_hl)s; color: %(select_text)s; }
QMenu { background: %(window)s; border: 1px solid %(btn_border)s; padding: 2px; }
QMenu::item { padding: 3px 20px; background: transparent; }
QMenu::item:selected { background: %(menu_hl)s; color: %(select_text)s; }
QMenu::separator { height: 1px; background: %(frame_border)s; margin: 2px 5px; }
QStatusBar { background: %(window)s; border-top: 1px solid %(frame_border)s; }
QStatusBar::item { border: none; }
QToolTip {
    background: %(field)s; color: %(text)s; border: 1px solid %(entry_border)s; padding: 2px 4px;
}
QDialog, QMessageBox { background: %(window)s; color: %(text)s; }
QDialog QLabel, QMessageBox QLabel { background: transparent; color: %(text)s; }
QDialog QPushButton, QMessageBox QPushButton {
    background: %(btn)s; border: 1px solid %(btn_border)s; border-radius: 2px;
    padding: 3px 14px; min-width: 58px; color: %(text)s; border-radius: %(r_sm)dpx;
}
QDialog QPushButton:hover, QMessageBox QPushButton:hover {
    background: %(btn_hover)s; border-color: %(btn_hover_border)s;
}
QDialog QPushButton:default, QMessageBox QPushButton:default { border-color: %(select)s; }

/* ---------------- 本项目专用容器 ---------------- */
QFrame#card { background: %(card)s; border: 1px solid %(frame_border)s; border-radius: %(r_lg)dpx; }
QFrame#sep { background: %(frame_border)s; max-height: 1px; border: none; }
QFrame#hsep { background: %(frame_border)s; max-width: 1px; border: none; }
QFrame#info { background: %(info_bg)s; border: 1px solid %(info_border)s; border-radius: %(r_sm)dpx; }
QFrame#warn { background: %(warn_bg)s; border: 1px solid %(warn_border)s; border-radius: %(r_sm)dpx; }
QFrame#err  { background: %(err_bg)s;  border: 1px solid %(err_border)s;  border-radius: %(r_sm)dpx; }
QFrame#ok   { background: %(ok_bg)s;   border: 1px solid %(ok_border)s;   border-radius: %(r_sm)dpx; }

/* 侧栏导航 */
QWidget#navPanel { background: %(window)s; border-right: 1px solid %(frame_border)s; }
QPushButton#navItem {
    background: transparent; border: none; border-radius: 0px;
    padding: 0px 10px; min-height: 32px; text-align: left; color: %(text)s;
}
QPushButton#navItem:hover { background: %(nav_hover)s; }
QPushButton#navItem:checked { background: %(nav_sel)s; }
/* 需求：左侧导航选中时会出现一个**虚线围成的框**。
   那不是选中态（选中态是上面的 :checked 底色），而是 Qt 的**焦点框**
   （Windows 主题下给有键盘焦点的按钮画一圈虚线 focus rect）。
   用 :focus 显式把边框画成和常态一样，覆盖掉默认的虚线；选中反馈只由底色表达。
   ⚠️ 不能只写 `outline: 0`：Qt 的 QSS 不认 outline 属性，虚线来自样式自绘的
   focus rect，必须把 border 明确写出来才会被盖住。 */
QPushButton#navItem:focus { border: none; background: transparent; }
QPushButton#navItem:focus:hover { background: %(nav_hover)s; }
QPushButton#navItem:focus:checked { background: %(nav_sel)s; }
QWidget#titleBar { background: %(window)s; border-bottom: 1px solid %(frame_border)s; }
QLabel#titleText { background: transparent; font-weight: 600; }
QLabel#statusText { background: transparent; color: %(text_dim)s; }
"""
