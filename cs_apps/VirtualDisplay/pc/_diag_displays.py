# -*- coding: utf-8 -*-
"""诊断当前显示拓扑：几块屏、各自矩形、是否克隆(矩形重叠)/扩展(矩形相邻)、物理屏状态。"""
import os, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import server as S  # noqa: E402

mons = S.list_monitors(force=True)
print("== 已启用显示器 (%d 块) ==" % len(mons))
for m in mons:
    print("  #%d %-28s %dx%d @(%d,%d) primary=%s virtual=%s"
          % (m["index"], m["name"] or "?", m["width"], m["height"],
             m["left"], m["top"], m["primary"], m["virtual"]))

# 克隆判定：两块屏矩形完全一致
rects = [(m["left"], m["top"], m["width"], m["height"]) for m in mons]
def overlap(a, b):
    return not (a[0] + a[2] <= b[0] or b[0] + b[2] <= a[0]
                or a[1] + a[3] <= b[1] or b[1] + b[3] <= a[1])
cloned = any(overlap(rects[i], rects[j]) and rects[i] == rects[j]
             for i in range(len(rects)) for j in range(len(rects)) if i != j)
if len(mons) >= 2 and cloned:
    print("拓扑: 复制(CLONE) —— 至少两块屏矩形完全重合")
elif len(mons) >= 2:
    print("拓扑: 扩展(EXTEND) —— 多块屏矩形不重合")
else:
    print("拓扑: 单屏 (无克隆/扩展)")

# 物理屏状态（含未启用的）
print("== 全部显示适配器(含未启用) ==")
import ctypes
user32 = ctypes.windll.user32
i = 0
while True:
    dd = S._DISPLAY_DEVICEW()
    dd.cb = ctypes.sizeof(S._DISPLAY_DEVICEW)
    if not user32.EnumDisplayDevicesW(None, i, ctypes.byref(dd), 0):
        break
    flags = dd.StateFlags
    active = bool(flags & 1)
    attached = bool(flags & 2)
    print("  %-22s %-40s active=%s attached=%s"
          % (dd.DeviceName, dd.DeviceString, active, attached))
    i += 1

print("== VDD 配置 ==", S.read_vdd_settings())
