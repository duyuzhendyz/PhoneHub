"""全项目**唯一**导入 qfluentwidgets 的地方（只为拿图标引擎）。

为什么要有这个文件：`qfluentwidgets/common/config.py` 在**模块级无条件**
`print()` 一段 Pro 版广告（没有开关可关）：

    📢 Tips: QFluentWidgets Pro is now released. Click ... to learn more about it.

每次启动都会打一行，所以在导入期间把 stdout 重定向掉。放在单独模块里做一次，
既避免重复重定向，也方便将来彻底换掉这个依赖（只改这一个文件即可）。
"""
import contextlib
import io

with contextlib.redirect_stdout(io.StringIO()):
    from qfluentwidgets import FluentIcon  # noqa: F401

__all__ = ['FluentIcon']
