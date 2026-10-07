"""Windows 进程 / 线程优先级提升 —— 投屏抗 CPU 抢占用。

## 为什么需要这个
这台机器只有 **2 物理核**（i5-4210U）。一旦别的进程把 CPU 占满（用户压缩个文件就够），
PhoneHub 的投屏链路就会被饿死：HTTP 收帧延迟、PIL 解码被推迟、音频块迟到导致声卡欠载。
表现就是用户说的「CPU 一上去，投屏卡顿、音频断断续续」。

提升优先级是**最直接**的手段 —— 不需要改架构，就能让关键链路在争抢中优先拿到时间片。

## 为什么只提到 ABOVE_NORMAL
`HIGH_PRIORITY_CLASS` 会让本程序压过用户自己的前台工作（他正在压缩文件）；
`REALTIME_PRIORITY_CLASS` 更危险，会连系统输入都压住。
ABOVE_NORMAL 只比普通进程高一级：CPU 紧张时优先调度，空闲时无影响 ——
既保住投屏，又不会把用户的活饿死。

用环境变量 `PHONEHUB_NO_PRIORITY_BOOST=1` 可以整体关掉（做对照实验用）。
"""
import os
import sys

_ENABLED = os.environ.get("PHONEHUB_NO_PRIORITY_BOOST", "") not in ("1", "true", "True")

# Win32 常量
_ABOVE_NORMAL_PRIORITY_CLASS = 0x00008000
_THREAD_PRIORITY_ABOVE_NORMAL = 1
_THREAD_PRIORITY_HIGHEST = 2


def _k32():
    """带正确原型的 kernel32。

    ⚠️ 必须显式声明 restype/argtypes：`GetCurrentProcess()` / `GetCurrentThread()`
    返回的是 **64 位 HANDLE**，ctypes 默认按 c_int 处理会把它截断成无效句柄，
    于是 SetPriorityClass/SetPriorityThread 全部静默返回 False（实测踩过）。
    """
    import ctypes
    from ctypes import wintypes

    k = ctypes.WinDLL("kernel32", use_last_error=True)
    k.GetCurrentProcess.restype = wintypes.HANDLE
    k.GetCurrentThread.restype = wintypes.HANDLE
    k.GetPriorityClass.argtypes = [wintypes.HANDLE]
    k.GetPriorityClass.restype = wintypes.DWORD
    k.SetPriorityClass.argtypes = [wintypes.HANDLE, wintypes.DWORD]
    k.SetPriorityClass.restype = wintypes.BOOL
    k.SetThreadPriority.argtypes = [wintypes.HANDLE, ctypes.c_int]
    k.SetThreadPriority.restype = wintypes.BOOL
    return k


def boost_process_priority():
    """把当前**进程**提到 ABOVE_NORMAL。返回 True 表示已生效。

    普通用户权限即可，不需要管理员（只有 REALTIME 才需要提权，我们不用）。
    """
    if not _ENABLED or sys.platform != "win32":
        return False
    try:
        return bool(_k32().SetPriorityClass(_k32().GetCurrentProcess(),
                                            _ABOVE_NORMAL_PRIORITY_CLASS))
    except Exception:
        return False


def boost_current_thread(level="above_normal"):
    """把**当前线程**提优先级。必须在目标线程内部调用。

    level: "above_normal"（一般用这个）或 "highest"（音频搬运这种延迟敏感的）
    """
    if not _ENABLED or sys.platform != "win32":
        return False
    v = _THREAD_PRIORITY_HIGHEST if level == "highest" else _THREAD_PRIORITY_ABOVE_NORMAL
    try:
        return bool(_k32().SetThreadPriority(_k32().GetCurrentThread(), v))
    except Exception:
        return False


def describe():
    """返回一句可写进日志的说明（拿不到就说拿不到，别假装成功）。"""
    if not _ENABLED:
        return "优先级提升：已通过环境变量关闭"
    if sys.platform != "win32":
        return "优先级提升：非 Windows，跳过"
    try:
        p = _k32().GetPriorityClass(_k32().GetCurrentProcess())
        names = {0x00000040: "IDLE", 0x00004000: "BELOW_NORMAL", 0x00000020: "NORMAL",
                 0x00008000: "ABOVE_NORMAL", 0x00000080: "HIGH", 0x00000100: "REALTIME"}
        return "进程优先级：%s" % names.get(p, hex(p))
    except Exception:
        return "进程优先级：读取失败"
