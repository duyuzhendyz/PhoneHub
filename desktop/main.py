# -*- coding: utf-8 -*-
"""兼容入口：真正的主程序已经改成 `main.pyw`（2026-10-20 用户要求）。

为什么保留这个文件：
    · 资源管理器双击 / 旧的快捷方式 / 部分脚本仍然按 `main.py` 找程序；
    · `.pyw` 用 python 直接跑也不会弹控制台问题（只是会多一个窗口）。

所以这里只做一件事：**原样执行 main.pyw**，行为完全一致。
需要改业务逻辑请去 main.pyw（或它 import 的模块），不要改这里。
"""

import os
import sys
import runpy

_HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, _HERE)

# ⚠️⚠️ 必须包在 if __name__ == "__main__" 里（2026-10-22 血泪教训）：
#    本文件是「兼容垫片」。之前这行是**模块级无条件执行**的，于是任何
#    `import main`（例如 live_window.py 里的 `from main import _fix_qt_plugin_path`）
#    都会**把整个 PhoneHub 桌面端又启动一遍**！
#    现象：手机屏幕窗口永远不出来、stderr 里冒出主程序的「已有一个实例」、
#    卡在 Qt 初始化 —— 查了很久才发现是这里。
if __name__ == "__main__":
    runpy.run_path(os.path.join(_HERE, "main.pyw"), run_name="__main__")
