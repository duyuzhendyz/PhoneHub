"""PhoneHub 主题预览 —— **按本机真实 tkinter/ttk 实测值复刻**，纯 PyQt5，不使用 tkinter

用法：
    "F:/Program Files/python38/python.exe" desktop/theme_demo.py

数据来源（2026-10-04 实测本机 tkinter 8.6.9 / ttk 主题 = vista）：
    ttk.Style().theme_use() == 'vista'
    字体            Microsoft YaHei UI 9pt（TkDefaultFont / TkHeadingFont）
    窗口底色        #F0F0F0          SystemButtonFace
    文字            #000000          SystemWindowText
    输入框底/边     #FFFFFF / #7A7A7A
    按钮底/边       #E1E1E1 / #ADADAD（**纯平，无渐变**）
    按钮禁用        #CCCCCC / 文字 #6D6D6D
    Labelframe 边   #DCDCDC
    Notebook 边     #D9D9D9（选中标签 #FFFFFF，未选 #F0F0F0）
    Treeview 底/边  #FFFFFF / #828790（表头 #FFFFFF，底部一条 #828790）
    选中行          #0078D7
    进度条          #06B025 / 槽 #E6E6E6
    滑块            滑块头 #007AD9，轨道 #D6D6D6
    滚动条          槽 #F0F0F0，滑块描边 #DCDCDC

顶栏可切「浅色（= 真实 ttk 实测值）」/「深色（同形状换配色）」
"""
import os
import sys
import tempfile

from PyQt5.QtCore import QPoint, QSize, Qt
from PyQt5.QtGui import QColor, QFont, QFontDatabase, QPainter, QPen, QPixmap
from PyQt5.QtWidgets import (QAbstractButton, QAction, QApplication, QCheckBox,
                             QComboBox, QFrame, QGroupBox, QHBoxLayout, QLabel,
                             QLineEdit, QListWidget, QListWidgetItem, QMainWindow,
                             QMenu, QProgressBar, QPushButton, QRadioButton,
                             QScrollArea, QSlider, QSpinBox, QStatusBar,
                             QTableWidget, QTableWidgetItem, QTabWidget,
                             QTextEdit, QVBoxLayout, QWidget)

# ============================== 调色板 ==============================
# 浅色：**全部来自真机实测**（见文件头）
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
    danger='#C42B1C', danger_text='#FFFFFF',
    info_bg='#E5F1FB', info_border='#0078D7',
)

# 深色：同形状换配色（ttk 无官方深色主题，给个可选项）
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
    danger='#8B2318', danger_text='#FFFFFF',
    info_bg='#33404D', info_border='#3C7FB1',
)

ASSETS = os.path.join(tempfile.gettempdir(), 'phonehub_theme_demo')


# ============================== 运行时生成的小图 ==============================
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


def ensure_assets():
    """勾 / 单选点 / 下拉箭头 / 数值框上下箭头。
    QSS 的 image: 只能引用文件，而且用 border 拼三角形在 Qt 里不生效，必须用图片。"""
    os.makedirs(ASSETS, exist_ok=True)
    out = {}
    for tag, pal in (('light', LIGHT), ('dark', DARK)):
        ck = os.path.join(ASSETS, 'check_%s.png' % tag)
        if not os.path.exists(ck):
            pm = QPixmap(13, 13)
            pm.fill(Qt.transparent)
            p = QPainter(pm)
            p.setRenderHint(QPainter.Antialiasing)
            p.setPen(QPen(QColor(pal['check_mark']), 1.8, Qt.SolidLine, Qt.RoundCap, Qt.RoundJoin))
            p.drawPolyline(QPoint(3, 6), QPoint(5, 9), QPoint(10, 3))
            p.end()
            pm.save(ck)
        out['check_' + tag] = ck.replace('\\', '/')
        dot = os.path.join(ASSETS, 'dot_%s.png' % tag)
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
        out['dot_' + tag] = dot.replace('\\', '/')
        ar = os.path.join(ASSETS, 'arrow_%s.png' % tag)
        if not os.path.exists(ar):
            _poly(ar, [(0, 0), (9, 0), (4, 5)], pal['arrow'], (9, 5))
        out['arrow_' + tag] = ar.replace('\\', '/')
        au = os.path.join(ASSETS, 'arrow_up_%s.png' % tag)
        if not os.path.exists(au):
            _poly(au, [(0, 5), (9, 5), (4, 0)], pal['arrow'], (9, 5))
        out['arrow_up_' + tag] = au.replace('\\', '/')
    return out


# ============================== QSS ==============================
def build_qss(c, a, tag):
    return """
* { font-family: "Microsoft YaHei UI", "Segoe UI", sans-serif; font-size: 9pt; outline: 0; }
QWidget { background: %(window)s; color: %(text)s; }
QScrollArea, QScrollArea > QWidget > QWidget { background: %(window)s; }
QLabel { background: transparent; }
QLabel#h1 { font-size: 13pt; font-weight: 600; }
QLabel#h2 { font-size: 10pt; font-weight: 600; }
QLabel#h3 { font-size: 9pt;  font-weight: 600; }
QLabel#cap { color: %(text_dim)s; }
QLabel#mono { font-family: Consolas, monospace; }

/* ---- 按钮：纯平 #E1E1E1 + 1px #ADADAD，无渐变 ---- */
QPushButton {
    background: %(btn)s; border: 1px solid %(btn_border)s; border-radius: 2px;
    padding: 2px 11px; min-height: 16px; color: %(text)s;
}
QPushButton:hover { background: %(btn_hover)s; border-color: %(btn_hover_border)s; }
QPushButton:pressed { background: %(btn_press)s; border-color: %(btn_press_border)s; }
QPushButton:disabled {
    background: %(btn_dis)s; color: %(text_disabled)s; border-color: %(btn_dis_border)s;
}
QPushButton#danger { background: %(danger)s; color: %(danger_text)s; border-color: %(danger_dk)s; }
QPushButton#flat { background: transparent; border: none; color: %(select)s; padding: 2px 4px; }
QPushButton#flat:hover { text-decoration: underline; }

/* ---- 输入：白底 + 1px #7A7A7A ---- */
QLineEdit, QTextEdit, QPlainTextEdit, QSpinBox {
    background: %(field)s; color: %(text)s; border: 1px solid %(entry_border)s;
    border-radius: 0px; padding: 2px 3px;
    selection-background-color: %(select)s; selection-color: %(select_text)s;
}
QLineEdit:focus, QTextEdit:focus, QSpinBox:focus { border-color: %(select)s; }
QLineEdit:disabled, QTextEdit:disabled, QSpinBox:disabled {
    background: %(btn_dis)s; color: %(text_disabled)s;
}
QLineEdit[readOnly="true"] { background: %(btn_dis)s; color: %(text_dim)s; }
QSpinBox::up-button, QSpinBox::down-button {
    width: 15px; background: %(btn)s; border-left: 1px solid %(btn_border)s;
}
QSpinBox::up-button { border-bottom: 1px solid %(btn_border)s; }
QSpinBox::up-arrow { image: url(%(arrow_up)s); width: 7px; height: 4px; }
QSpinBox::down-arrow { image: url(%(arrow)s); width: 7px; height: 4px; }

/* ---- 下拉框 ---- */
QComboBox {
    background: %(btn)s; border: 1px solid %(btn_border)s; border-radius: 2px;
    padding: 2px 4px; min-height: 16px; color: %(text)s;
}
QComboBox:hover { border-color: %(btn_hover_border)s; }
QComboBox::drop-down {
    subcontrol-origin: padding; subcontrol-position: center right;
    width: 17px; border-left: 1px solid %(btn_border)s; background: transparent;
}
QComboBox::down-arrow { image: url(%(arrow)s); width: 9px; height: 5px; }
QComboBox QAbstractItemView {
    background: %(field)s; color: %(text)s; border: 1px solid %(btn_border)s;
    selection-background-color: %(select)s; selection-color: %(select_text)s; outline: 0;
}

/* ---- 勾选 / 单选：13px 方框 ---- */
QCheckBox, QRadioButton { background: transparent; color: %(text)s; spacing: 5px; }
QCheckBox::indicator, QRadioButton::indicator {
    width: 13px; height: 13px; border: 1px solid %(check_border)s; background: %(field)s;
}
QCheckBox::indicator { border-radius: 1px; }
QRadioButton::indicator { border-radius: 7px; }
QCheckBox::indicator:checked { image: url(%(check)s); }
QRadioButton::indicator:checked { image: url(%(dot)s); }
QCheckBox:disabled, QRadioButton:disabled { color: %(text_disabled)s; }

/* ---- 滑块：细轨道 + 蓝色竖向滑块头，已滑过部分不填充 ---- */
QSlider { background: transparent; }
QSlider::groove:horizontal {
    height: 3px; background: %(groove)s; border: none; border-radius: 0px;
}
QSlider::handle:horizontal {
    width: 7px; height: 17px; margin: -7px 0; border-radius: 2px;
    background: %(thumb)s; border: none;
}

/* ---- 进度条 ---- */
QProgressBar {
    background: %(trough)s; border: 1px solid %(btn_border)s; border-radius: 0px;
    height: 16px; text-align: center; color: %(text)s;
}
QProgressBar::chunk { background: %(chunk)s; border-radius: 0px; }

/* ---- Treeview / 列表 / 表格：白底 + #828790 外框，表头也是白的 ---- */
QListWidget, QTableWidget, QTreeView {
    background: %(field)s; color: %(text)s; border: 1px solid %(tree_border)s;
    outline: 0;
}
QListWidget::item, QTreeView::item { padding: 2px 4px; border: none; }
QListWidget::item:hover, QTreeView::item:hover { background: %(btn_hover)s; }
QListWidget::item:selected, QTableWidget::item:selected, QTreeView::item:selected {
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

/* ---- Notebook：选中标签白底并与内容连成一体 ---- */
QTabWidget::pane { border: 1px solid %(tab_border)s; background: %(tab_un)s; top: -1px; }
QTabBar { background: transparent; }
QTabBar::tab {
    background: %(tab_un)s; color: %(text)s; border: 1px solid %(tab_border)s;
    border-bottom: none; border-top-left-radius: 2px; border-top-right-radius: 2px;
    padding: 3px 10px; margin-right: 2px; margin-bottom: -1px;
}
QTabBar::tab:selected { background: %(tab_sel)s; padding-bottom: 4px; }
QTabBar::tab:hover { color: %(text)s; }

/* ---- Labelframe ---- */
QGroupBox {
    border: 1px solid %(frame_border)s; border-radius: 2px;
    margin-top: 8px; padding-top: 7px; background: transparent;
}
QGroupBox::title {
    subcontrol-origin: margin; left: 7px; padding: 0 3px; color: %(text)s;
}

/* ---- 滚动条：极简，槽 = 窗口底色 ---- */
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

/* ---- 菜单 / 状态栏 / 提示 ---- */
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
QFrame#sep { background: %(frame_border)s; max-height: 1px; border: none; }
QFrame#info { background: %(info_bg)s; border: 1px solid %(info_border)s; border-radius: 2px; }
""" % dict(c, check=a['check_' + tag], dot=a['dot_' + tag], arrow=a['arrow_' + tag],
           arrow_up=a['arrow_up_' + tag], danger_dk=c['danger'])


# ============================== 组件 ==============================
class Section(QWidget):
    def __init__(self, title, note=''):
        super().__init__()
        self.v = QVBoxLayout(self)
        self.v.setContentsMargins(0, 0, 0, 0)
        self.v.setSpacing(6)
        t = QLabel(title)
        t.setObjectName('h2')
        self.v.addWidget(t)
        if note:
            n = QLabel(note)
            n.setObjectName('cap')
            n.setWordWrap(True)
            self.v.addWidget(n)
        self.body = QWidget()
        self.bl = QVBoxLayout(self.body)
        self.bl.setContentsMargins(0, 0, 0, 0)
        self.bl.setSpacing(6)
        self.v.addWidget(self.body)

    def row(self, *ws, spacing=7):
        w = QWidget()
        h = QHBoxLayout(w)
        h.setContentsMargins(0, 0, 0, 0)
        h.setSpacing(spacing)
        for x in ws:
            h.addWidget(QLabel(x) if isinstance(x, str) else x)
        h.addStretch()
        self.bl.addWidget(w)
        return w


class Separator(QFrame):
    def __init__(self):
        super().__init__()
        self.setObjectName('sep')
        self.setFixedHeight(1)


# ============================== 主窗口 ==============================
class Demo(QMainWindow):
    def __init__(self, dark=False):
        super().__init__()
        self.setWindowTitle('PhoneHub 主题预览 · 复刻本机 tkinter/ttk')
        self.resize(1000, 760)
        self.dark = dark
        self.assets = ensure_assets()

        mb = self.menuBar()
        for name, items in (('文件', ['打开…', '保存', '-', '退出']),
                            ('编辑', ['撤销', '重做', '-', '全选']),
                            ('帮助', ['关于'])):
            m = QMenu(name, self)
            for it in items:
                if it == '-':
                    m.addSeparator()
                else:
                    m.addAction(QAction(it, self))
            mb.addMenu(m)

        central = QWidget()
        self.setCentralWidget(central)
        root = QVBoxLayout(central)
        root.setContentsMargins(0, 0, 0, 0)
        root.setSpacing(0)

        bar = QFrame()
        bl = QHBoxLayout(bar)
        bl.setContentsMargins(10, 6, 10, 6)
        bl.setSpacing(8)
        t = QLabel('复刻本机 tkinter/ttk（tk 8.6.9 · 主题 vista）')
        t.setObjectName('h3')
        bl.addWidget(t)
        bl.addSpacing(4)
        self.theme_btn = QPushButton('浅色（实测值）')
        self.theme_btn.setFixedWidth(110)
        self.theme_btn.clicked.connect(self.toggle_theme)
        bl.addWidget(self.theme_btn)
        bl.addStretch()
        self.info = QLabel('')
        self.info.setObjectName('cap')
        bl.addWidget(self.info)
        root.addWidget(bar)
        root.addWidget(Separator())

        sa = QScrollArea()
        sa.setWidgetResizable(True)
        sa.setFrameShape(QFrame.NoFrame)
        root.addWidget(sa, 1)
        page = QWidget()
        sa.setWidget(page)
        self.v = QVBoxLayout(page)
        self.v.setContentsMargins(12, 10, 12, 16)
        self.v.setSpacing(16)

        self.build()
        self.apply_style()

        sb = QStatusBar()
        sb.showMessage('就绪  ·  底色 #F0F0F0 / 按钮 #E1E1E1 / 选中 #0078D7 / 进度 #06B025（均为实测值）')
        self.setStatusBar(sb)

    def apply_style(self):
        c = DARK if self.dark else LIGHT
        tag = 'dark' if self.dark else 'light'
        self.setStyleSheet(build_qss(c, self.assets, tag))
        self.theme_btn.setText('深色（换配色）' if self.dark else '浅色（实测值）')
        self.info.setText('当前：%s' % ('深色（同形状换配色）' if self.dark else '浅色 · 真机实测值'))

    def toggle_theme(self):
        self.dark = not self.dark
        self.apply_style()

    # ---------- 内容（分区顺序对齐 tkinter 取样窗口）----------
    def build(self):
        add = self.v.addWidget

        s = Section('按钮', '纯平 #E1E1E1 + 1px #ADADAD，**没有渐变、没有圆角**（这是实测结果，'
                            'ttk 的 vista 按钮在本机就是这个样子）。')
        b1 = QPushButton('普通按钮')
        b3 = QPushButton('禁用按钮')
        b3.setEnabled(False)
        b4 = QPushButton('危险操作')
        b4.setObjectName('danger')
        b5 = QPushButton('链接式')
        b5.setObjectName('flat')
        s.row(b1, b3, b4, b5)
        add(s)

        s = Section('输入', '白底 + 1px #7A7A7A（比按钮描边深），聚焦变 #0078D7。')
        e1 = QLineEdit()
        e1.setFixedWidth(140)
        e2 = QLineEdit()
        e2.setFixedWidth(140)
        e2.setEchoMode(QLineEdit.Password)
        e2.setText('password')
        e3 = QLineEdit('只读')
        e3.setReadOnly(True)
        e3.setFixedWidth(80)
        e4 = QLineEdit('禁用')
        e4.setEnabled(False)
        e4.setFixedWidth(80)
        sp = QSpinBox()
        sp.setRange(0, 9999)
        sp.setValue(58627)
        sp.setFixedWidth(80)
        s.row(e1, e2, e3, e4, sp)
        te = QTextEdit('多行文本框\n第二行')
        te.setFixedHeight(48)
        s.body.layout().addWidget(te)
        add(s)

        s = Section('选择', '下拉框本体同按钮；勾选框 13px，选中打一个深色勾。')
        cb = QComboBox()
        cb.addItems(['192.168.3.9:58627', 'WiFi 直连', 'Cloudflare 隧道'])
        cb.setFixedWidth(180)
        r = s.row(cb, QRadioButton('单选项 A'), QRadioButton('单选项 B'), spacing=12)
        ck = s.row(QCheckBox('复选项 A'), QCheckBox('复选项 B'), QCheckBox('禁用项'))
        ck.layout().itemAt(0).widget().setChecked(True)
        ck.layout().itemAt(2).widget().setEnabled(False)
        add(s)

        s = Section('滑块 / 进度条', '滑块头是蓝色 #007AD9 的竖条，轨道 #D6D6D6，'
                                    '**已滑过部分不填充**；进度条是 ttk 绿 #06B025。')
        sl = QSlider(Qt.Horizontal)
        sl.setRange(0, 100)
        sl.setValue(62)
        sl.setFixedWidth(200)
        p1 = QProgressBar()
        p1.setRange(0, 100)
        p1.setValue(62)
        p1.setFixedWidth(200)
        p2 = QProgressBar()
        p2.setRange(0, 0)
        p2.setFixedWidth(200)
        s.row('滑块', sl)
        s.row('进度', p1)
        s.row('不确定', p2)
        add(s)

        s = Section('Notebook + Treeview', 'Notebook 外框 #D9D9D9，选中标签是**白底**并与内容连成一体；'
                                           'Treeview 外框 #828790，表头也是白底、底部一条 #828790 线。')
        row = QWidget()
        h = QHBoxLayout(row)
        h.setContentsMargins(0, 0, 0, 0)
        h.setSpacing(10)
        nb = QTabWidget()
        nb.setFixedSize(330, 150)
        for name in ('局域网', 'Cloudflare 隧道', '高级'):
            p = QWidget()
            lv = QVBoxLayout(p)
            lv.setContentsMargins(6, 6, 6, 6)
            lv.addWidget(QLabel('%s 面板内容' % name))
            lv.addStretch()
            nb.addTab(p, name)
        h.addWidget(nb)
        tw = QTableWidget(4, 3)
        tw.setHorizontalHeaderLabels(['名称', '大小', '状态'])
        tw.verticalHeader().setVisible(False)
        tw.setFixedHeight(150)
        for r0, data in enumerate([('report.pdf', '1.2 MB', '已完成'),
                                   ('photo.jpg', '3.4 MB', '传输中'),
                                   ('setup.apk', '12 MB', '已完成'),
                                   ('note.txt', '2 KB', '失败')]):
            for cc, txt in enumerate(data):
                tw.setItem(r0, cc, QTableWidgetItem(txt))
        tw.selectRow(1)
        h.addWidget(tw, 1)
        s.body.layout().addWidget(row)
        add(s)

        s = Section('分组框 / 文字层级', 'Labelframe 描边 #DCDCDC（很淡）；'
                                        '字体统一 Microsoft YaHei UI 9pt，层级靠字号粗细。')
        gb = QGroupBox('分组框标题')
        gl = QHBoxLayout(gb)
        gl.addWidget(QLabel('分组里的内容'))
        gl.addStretch()
        s.body.layout().addWidget(gb)
        for obj, txt in (('h1', '一级标题 · 13pt 粗'),
                         ('h2', '二级标题 · 10pt 粗'),
                         ('', '正文 · 9pt（默认）'),
                         ('cap', '说明文字 · 9pt 次要色 #6D6D6D'),
                         ('mono', '等宽 Consolas · 541881452418845')):
            l = QLabel(txt)
            if obj:
                l.setObjectName(obj)
            s.body.layout().addWidget(l)
        add(s)

        s = Section('状态提示', '一条浅蓝信息条 + 一个带 Tooltip 的按钮。')
        f = QFrame()
        f.setObjectName('info')
        fh = QHBoxLayout(f)
        fh.setContentsMargins(8, 5, 8, 5)
        fh.addWidget(QLabel('已连接到 192.168.3.9:58627 · 通道 WiFi 直连'))
        fh.addStretch()
        s.body.layout().addWidget(f)
        tip = QPushButton('悬停看 Tooltip')
        tip.setToolTip('这是工具提示的样式')
        s.row(tip)
        add(s)

        self.v.addStretch()


def main():
    app = QApplication(sys.argv)
    if 'Microsoft YaHei UI' in QFontDatabase().families():
        app.setFont(QFont('Microsoft YaHei UI', 9))
    w = Demo()
    w.show()
    sys.exit(app.exec_())


if __name__ == '__main__':
    main()
