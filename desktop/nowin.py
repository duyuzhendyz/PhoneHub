# -*- coding: utf-8 -*-
"""全局屏蔽子进程的"黑框闪烁"（Windows）。

【问题】
本工程所有入口都用 pythonw.exe 启动（没有控制台）。此时任何**没有**显式指定
隐藏窗口的子进程（adb / ffmpeg / tasklist / shutdown / ... 都是控制台程序），
Windows 都会为它新建一个控制台窗口 —— 屏幕上就是"黑框一闪"，转瞬消失。

2026-10-20 用户反馈「十几秒闪一个黑框」就是这个问题：
`connection_manager._probe_channels()` 每 5 秒调一次 `adb devices`，而
`_check_adb()` 里的 `subprocess.run()` 没加 CREATE_NO_WINDOW，于是每次调用
都弹一个标题为 `F:\PhoneHub\desktop\adb\adb.exe` 的控制台窗口。

【做法】
不逐处补 `creationflags=CREATE_NO_WINDOW`（全工程 57 个 subprocess 调用点，
漏一个就还会闪，以后新写的调用也照样会闪），而是在**进程入口最早期**把
`subprocess.Popen.__init__` 包一层：调用方没有显式指定窗口标志时，自动补上
CREATE_NO_WINDOW。已经显式给了 DETACHED_PROCESS / CREATE_NEW_CONSOLE 的，
一律尊重，不覆盖。

【为什么不影响功能】
CREATE_NO_WINDOW 只是"给子进程一个不可见的控制台"：stdin/stdout/stderr 重定向、
返回码、环境变量、工作目录、命令行都照旧。本工程没有任何需要让用户看见或
交互的控制台子进程（adb 一律 pipe 取输出，ffmpeg 走管道）。

【用法】
在**进程入口**最上面调用一次（install() 幂等，重复调用无害）：

    try:
        import nowin
        nowin.install()
    except Exception:
        pass
"""
import os
import subprocess

# Python 3.7+ 在 Windows 上都有该常量；老版本用字面量兜底。
CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)

# 这些标志本身已经决定了窗口行为，出现任意一个就别再自作主张。
_KEEP_FLAGS = (CREATE_NO_WINDOW
               | getattr(subprocess, "DETACHED_PROCESS", 0x00000008)
               | getattr(subprocess, "CREATE_NEW_CONSOLE", 0x00000010))

_orig_init = None


def _patched_init(self, *args, **kwargs):
    flags = kwargs.get("creationflags") or 0
    if not flags & _KEEP_FLAGS:
        # creationflags 是 Popen.__init__ 的第 14 个位置参数（self 和 args 之后第 13 个）。
        # 调用方几乎都用关键字传，但位置传参也得兜住，否则补不进去。
        if len(args) > 13:
            args = list(args)
            args[13] = (args[13] or 0) | CREATE_NO_WINDOW
            args = tuple(args)
        else:
            kwargs["creationflags"] = flags | CREATE_NO_WINDOW
    return _orig_init(self, *args, **kwargs)


def install():
    """给 subprocess.Popen 打上"永不显示控制台窗口"的补丁。幂等。"""
    global _orig_init
    if os.name != "nt":
        return False
    if getattr(subprocess.Popen, "_nowin_installed", False):
        return True
    _orig_init = subprocess.Popen.__init__
    subprocess.Popen.__init__ = _patched_init
    subprocess.Popen._nowin_installed = True
    return True


def uninstall():
    """撤销补丁（仅测试/排查用）。"""
    if _orig_init is not None:
        subprocess.Popen.__init__ = _orig_init
        try:
            del subprocess.Popen._nowin_installed
        except AttributeError:
            pass


if __name__ == "__main__":
    # 自检：补丁生效后跑一个必然弹窗的程序，应当看不到任何黑框。
    print("installed:", install())
    r = subprocess.run(["cmd", "/c", "echo nowin-ok"],
                       capture_output=True, text=True)
    print("child output:", (r.stdout or "").strip())
    print("Popen patched:", subprocess.Popen.__init__ is _patched_init)
