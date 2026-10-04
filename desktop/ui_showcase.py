"""现代界面风格演示 —— 8 个风格各开一个窗口，**控件内容完全相同、只换设计语言**。

用法：
    "F:/Program Files/python38/python.exe" desktop/ui_showcase.py

每窗口都是独立的一套「配色 + 圆角 + 疏密 + 字体」，方便横向对比。
本机没有 Inter / Roboto / SF Pro，所以非 Windows 原生的风格用 Segoe UI / HarmonyOS Sans 代替。

性能说明：全部只用 QSS（纯色 + 1px 描边 + 圆角），**没有阴影、没有模糊、没有动画**
—— 这台 2014 年的机器跑得动；真要用毛玻璃/投影，得单独评估开销。
"""
import sys

from PyQt5.QtCore import Qt
from PyQt5.QtGui import QColor, QFont, QPalette
from PyQt5.QtWidgets import (QApplication, QCheckBox, QFrame, QHBoxLayout, QLabel,
                             QLineEdit, QListWidget, QListWidgetItem, QProgressBar,
                             QPushButton, QTabBar, QVBoxLayout, QWidget)

import os, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

# ============================== 8 套风格 ==============================
# 公共结构由 build_qss() 负责，这里只给「设计变量」
from ui.designs import STYLES  # noqa: E402,F401


def build_qss(s):
    return """
* { font-family: "%(font)s", "Microsoft YaHei UI", sans-serif; font-size: %(fs)spt; }
QWidget#root { background: %(bg)s; color: %(text)s; }
QLabel { background: transparent; color: %(text)s; }
QLabel#name { font-size: %(fs_h)spt; font-weight: 600; }
QLabel#desc { color: %(dim)s; }
QLabel#tag  { color: %(accent)s; font-size: %(fs_c)spt; font-weight: 600; }
QLabel#sec  { font-weight: 600; font-size: %(fs_c)spt; color: %(dim)s; }

QFrame#panel { background: %(panel)s; border: 1px solid %(panel_border)s;
               border-radius: %(r_lg)dpx; }

QPushButton {
    background: %(btn_bg)s; color: %(text)s; border: 1px solid %(btn_border)s;
    border-radius: %(r_sm)dpx; padding: %(pad)s;
}
QPushButton:hover { background: %(btn_hover)s; }
QPushButton#primary {
    background: %(accent)s; color: %(on_accent)s; border: 1px solid %(accent)s;
    font-weight: 600;
}
QPushButton#primary:hover { background: %(accent_hover)s; border-color: %(accent_hover)s; }

QLineEdit {
    background: %(input_bg)s; color: %(text)s; border: 1px solid %(input_border)s;
    border-radius: %(r_sm)dpx; padding: 6px 9px;
    selection-background-color: %(accent)s; selection-color: %(on_accent)s;
}
QLineEdit:focus { border: 1px solid %(accent)s; }

QListWidget {
    background: %(panel)s; color: %(text)s; border: 1px solid %(panel_border)s;
    border-radius: %(r_sm)dpx; outline: 0; padding: 3px;
}
QListWidget::item { padding: 6px 8px; border-radius: %(r_item)dpx; }
QListWidget::item:hover { background: %(btn_hover)s; }
QListWidget::item:selected { background: %(sel)s; color: %(sel_text)s; }

QTabBar { background: transparent; }
QTabBar::tab {
    background: transparent; color: %(dim)s; border: none;
    border-bottom: 2px solid transparent; padding: 6px 12px;
}
QTabBar::tab:hover { color: %(text)s; }
QTabBar::tab:selected { color: %(text)s; border-bottom: 2px solid %(accent)s; }

QCheckBox { color: %(text)s; spacing: 7px; background: transparent; }
QCheckBox::indicator { width: 15px; height: 15px; border: 1px solid %(input_border)s;
                       border-radius: %(r_chk)dpx; background: %(input_bg)s; }
QCheckBox::indicator:checked { background: %(accent)s; border-color: %(accent)s; }

QProgressBar {
    background: %(track)s; border: none; border-radius: %(r_pb)dpx;
    height: 8px; text-align: center; color: transparent;
}
QProgressBar::chunk { background: %(chunk)s; border-radius: %(r_pb)dpx; }

QScrollBar:vertical { background: transparent; width: 8px; margin: 2px; }
QScrollBar::handle:vertical { background: %(input_border)s; border-radius: 4px; min-height: 20px; }
QScrollBar::handle:vertical:hover { background: %(accent)s; }
QScrollBar::add-line, QScrollBar::sub-line { height: 0; width: 0; }
QScrollBar::add-page, QScrollBar::sub-page { background: transparent; }
QScrollBar:horizontal { background: transparent; height: 8px; margin: 2px; }
QScrollBar::handle:horizontal { background: %(input_border)s; border-radius: 4px; min-width: 20px; }

QFrame#sep { background: %(panel_border)s; max-height: 1px; border: none; }
""" % dict(s,
           fs_h=s['fs'] + 4, fs_c=s['fs'] - 0.5,
           r_item=max(2, s['r_sm'] - 2), r_pb=4, r_chk=max(2, s['r_sm'] - 3))


def build_palette(s):
    """每个窗口配一份自己的调色板（列表/输入框里有些颜色不走 QSS）。"""
    p = QPalette()
    p.setColor(QPalette.Window, QColor(s['bg']))
    p.setColor(QPalette.WindowText, QColor(s['text']))
    p.setColor(QPalette.Base, QColor(s['panel']))
    p.setColor(QPalette.AlternateBase, QColor(s['panel']))
    p.setColor(QPalette.Text, QColor(s['text']))
    p.setColor(QPalette.Button, QColor(s['btn_bg']))
    p.setColor(QPalette.ButtonText, QColor(s['text']))
    p.setColor(QPalette.Highlight, QColor(s['accent']))
    p.setColor(QPalette.HighlightedText, QColor(s['on_accent']))
    p.setColor(QPalette.ToolTipBase, QColor(s['panel']))
    p.setColor(QPalette.ToolTipText, QColor(s['text']))
    try:
        p.setColor(QPalette.PlaceholderText, QColor(s['dim']))
    except Exception:
        pass
    return p


class StyleWindow(QWidget):
    """一个风格一个窗口；所有窗口的控件内容完全一样，只有设计语言不同。

    尺寸定在 335x372 是为了 8 个能同时在 1366x768 屏幕上排成 4 列 x 2 行对比。
    """

    def __init__(self, s):
        super().__init__()
        self.s = s
        self.setWindowTitle('%s — %s' % (s['name'], s['tag']))
        self.setObjectName('root')
        self.setFixedSize(335, 372)

        v = QVBoxLayout(self)
        v.setContentsMargins(11, 10, 11, 11)
        v.setSpacing(7)

        # 风格名 + 标签
        tag = QLabel(s['tag'])
        tag.setObjectName('tag')
        v.addWidget(tag)
        name = QLabel(s['name'])
        name.setObjectName('name')
        v.addWidget(name)
        desc = QLabel(s['desc'])
        desc.setObjectName('desc')
        desc.setWordWrap(True)
        desc.setFixedHeight(16)
        v.addWidget(desc)

        # 按钮
        row = QHBoxLayout()
        row.setSpacing(6)
        b1 = QPushButton('主要')
        b1.setObjectName('primary')
        b2 = QPushButton('次要')
        b3 = QPushButton('禁用')
        b3.setEnabled(False)
        for b in (b1, b2, b3):
            row.addWidget(b)
        row.addStretch()
        v.addLayout(row)

        # 输入
        e = QLineEdit()
        e.setPlaceholderText('输入点什么…')
        v.addWidget(e)

        # 列表
        lw = QListWidget()
        lw.setFixedHeight(84)
        lw.setVerticalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        for i, t in enumerate(('文件传输', '剪贴板同步 · 已连接', '投屏与反向控制')):
            it = QListWidgetItem(t)
            lw.addItem(it)
            if i == 1:
                lw.setCurrentItem(it)
        v.addWidget(lw)

        # 标签页
        tb = QTabBar()
        for t in ('局域网', 'Cloudflare', '高级'):
            tb.addTab(t)
        tb.setCurrentIndex(0)
        tb.setDrawBase(False)
        v.addWidget(tb)

        # 勾选 + 进度
        ck = QCheckBox('启用自动同步')
        ck.setChecked(True)
        v.addWidget(ck)
        pb = QProgressBar()
        pb.setRange(0, 100)
        pb.setValue(62)
        v.addWidget(pb)

        v.addStretch()
        self.setStyleSheet(build_qss(s))
        self.setPalette(build_palette(s))

    def _sec(self, text):
        lb = QLabel(text.upper())
        lb.setObjectName('sec')
        return lb

    def _sep(self):
        f = QFrame()
        f.setObjectName('sep')
        f.setFixedHeight(1)
        return f


def main():
    app = QApplication(sys.argv)
    app.setFont(QFont('Microsoft YaHei UI', 9))

    wins = []
    for i, s in enumerate(STYLES):
        w = StyleWindow(s)
        # 4 列 x 2 行：1366x768 上一屏铺满 8 个，方便横向对比
        w.move(10 + (i % 4) * 339, 12 + (i // 4) * 378)
        w.show()
        wins.append(w)
    print('已打开 %d 个风格窗口' % len(wins), flush=True)
    sys.exit(app.exec_())


if __name__ == '__main__':
    main()
