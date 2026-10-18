# -*- coding: utf-8 -*-
"""Report active Windows displays and adapter state; writes UTF-8 _state.txt."""
import ctypes
import os
from ctypes import wintypes

HERE = os.path.dirname(os.path.abspath(__file__))
user32 = ctypes.WinDLL("user32", use_last_error=True)

class RECT(ctypes.Structure):
    _fields_ = [("left", wintypes.LONG), ("top", wintypes.LONG),
                ("right", wintypes.LONG), ("bottom", wintypes.LONG)]

class MONITORINFOEXW(ctypes.Structure):
    _fields_ = [("cbSize", wintypes.DWORD), ("rcMonitor", RECT), ("rcWork", RECT),
                ("dwFlags", wintypes.DWORD), ("szDevice", wintypes.WCHAR * 32)]

class DISPLAY_DEVICEW(ctypes.Structure):
    _fields_ = [("cb", wintypes.DWORD), ("DeviceName", wintypes.WCHAR * 32),
                ("DeviceString", wintypes.WCHAR * 128), ("StateFlags", wintypes.DWORD),
                ("DeviceID", wintypes.WCHAR * 128), ("DeviceKey", wintypes.WCHAR * 128)]

MONITORENUMPROC = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HANDLE, wintypes.HDC,
                                    ctypes.POINTER(RECT), wintypes.LPARAM)
user32.EnumDisplayMonitors.argtypes = [wintypes.HDC, ctypes.POINTER(RECT), MONITORENUMPROC, wintypes.LPARAM]
user32.EnumDisplayMonitors.restype = wintypes.BOOL
user32.GetMonitorInfoW.argtypes = [wintypes.HANDLE, ctypes.POINTER(MONITORINFOEXW)]
user32.GetMonitorInfoW.restype = wintypes.BOOL
user32.EnumDisplayDevicesW.argtypes = [wintypes.LPCWSTR, wintypes.DWORD,
                                       ctypes.POINTER(DISPLAY_DEVICEW), wintypes.DWORD]
user32.EnumDisplayDevicesW.restype = wintypes.BOOL
user32.GetSystemMetrics.argtypes = [ctypes.c_int]
user32.GetSystemMetrics.restype = ctypes.c_int
kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
kernel32.GetTickCount64.restype = ctypes.c_ulonglong

active = []

@MONITORENUMPROC
def callback(hmon, hdc, rect, data):
    info = MONITORINFOEXW()
    info.cbSize = ctypes.sizeof(info)
    if user32.GetMonitorInfoW(hmon, ctypes.byref(info)):
        r = info.rcMonitor
        active.append((info.szDevice, r.left, r.top, r.right - r.left,
                       r.bottom - r.top, bool(info.dwFlags & 1)))
    return True

user32.EnumDisplayMonitors(None, None, callback, 0)
lines = ["=== 活动显示器数 = %d ===" % len(active)]
for i, (name, x, y, w, h, primary) in enumerate(active, 1):
    lines.append("  #%d %s %dx%d @(%d,%d)%s" %
                 (i, name, w, h, x, y, " PRIMARY" if primary else ""))
lines.append("")
lines.append("=== 所有显示适配器（0x1=已挂桌面 0x4=主屏）===")
i = 0
while True:
    dev = DISPLAY_DEVICEW()
    dev.cb = ctypes.sizeof(dev)
    if not user32.EnumDisplayDevicesW(None, i, ctypes.byref(dev), 0):
        break
    lines.append("  [%2d] %-16s %-32s flags=0x%X" %
                 (i, dev.DeviceName, dev.DeviceString, dev.StateFlags))
    i += 1
lines.append("")
lines.append("主屏(GetSystemMetrics) = %dx%d" %
             (user32.GetSystemMetrics(0), user32.GetSystemMetrics(1)))
lines.append("虚拟桌面 = %dx%d" %
             (user32.GetSystemMetrics(78), user32.GetSystemMetrics(79)))
lines.append("开机秒数 = %d" % (kernel32.GetTickCount64() // 1000))
text = "\n".join(lines) + "\n"
with open(os.path.join(HERE, "_state.txt"), "w", encoding="utf-8-sig") as f:
    f.write(text)
print(text, end="")
