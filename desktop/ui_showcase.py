"""风格演示窗口 —— 9 套现代界面并排，一次看完（**独立工具，不属于软件本体**）。

⚠️ 软件本体（设置页）现在只提供 `ttk-light` / `ttk-dark` 两套主题。
这里预览的 9 套现代风格取自 `ui/designs.py`，通过 `palette.SHOWCASE` 单独展开，
**不在 `palette.THEMES` 里、也不会出现在设置页下拉框中**。留着它只为对比与参考。

和真程序用的是**同一套 QSS 生成器**（ui/palette.py 的 build_qss/build_palette），
所以窗口里看到的 = 真程序切到该风格后的样子。

用法：
    "F:/Program Files/python38/python.exe" desktop/ui_showcase.py

设计要点：
- 控件内容完全相同，只有设计语言不同，方便公平对比
- 窗口 335x250，3 列 x 3 行，1366x768 一屏铺满 9 套
- 只画纯色 / 渐变 + 1px 描边 + 圆角（无阴影、无模糊、无动画）—— 照顾这台 2014 年的机器
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from PyQt5.QtCore import Qt  # noqa: E402
from PyQt5.QtWidgets import (QApplication, QCheckBox, QHBoxLayout, QLabel,  # noqa: E402
                             QLineEdit, QListWidget, QListWidgetItem,
                             QPushButton, QTabBar, QVBoxLayout, QWidget)

from ui import palette  # noqa: E402


class StyleWindow(QWidget):
    """一个风格一个窗口；所有窗口的控件内容完全一样，只有设计语言不同。"""

    def __init__(self, key):
        super().__init__()
        pal = palette.SHOWCASE[key]
        title = palette.SHOWCASE_LABELS.get(key, key)
        self.setWindowTitle(title)
        self.setFixedSize(335, 250)

        v = QVBoxLayout(self)
        v.setContentsMargins(11, 9, 11, 10)
        v.setSpacing(6)

        name = QLabel(title)
        name.setObjectName('name')
        v.addWidget(name)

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

        e = QLineEdit()
        e.setPlaceholderText('输入点什么…')
        v.addWidget(e)

        lw = QListWidget()
        lw.setFixedHeight(48)
        lw.setVerticalScrollBarPolicy(Qt.ScrollBarAlwaysOff)
        for i, t in enumerate(('文件传输', '剪贴板同步 · 已连接')):
            it = QListWidgetItem(t)
            lw.addItem(it)
            if i == 1:
                lw.setCurrentItem(it)
        v.addWidget(lw)

        tb = QTabBar()
        for t in ('局域网', 'Cloudflare', '高级'):
            tb.addTab(t)
        tb.setCurrentIndex(0)
        tb.setDrawBase(False)
        v.addWidget(tb)

        ck = QCheckBox('启用自动同步')
        ck.setChecked(True)
        v.addWidget(ck)

        v.addStretch()

        # 每个窗口自己的一套：样式表 + 调色板
        self.setStyleSheet(palette.build_qss(pal))
        self.setPalette(palette.build_palette(pal))


def main():
    app = QApplication(sys.argv)
    keys = list(palette.SHOWCASE_ORDER)          # 9 套现代风格（ttk 两套不在其中）
    cols = 3
    wins = []
    for i, key in enumerate(keys):
        w = StyleWindow(key)
        w.move(8 + (i % cols) * 344, 10 + (i // cols) * 258)
        w.show()
        wins.append(w)
    print('已打开 %d 个风格窗口: %s' % (len(wins), ', '.join(keys)), flush=True)
    sys.exit(app.exec_())


if __name__ == '__main__':
    main()
