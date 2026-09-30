# -*- coding: utf-8 -*-
"""帧率诊断：高动态内容下测 画质1(400宽) vs 画质4(原生) 的实际采集帧率，
顺带验证运行中切画质档（虚拟屏重建 + PC 分段）可用。"""
import time, sys
from _av_test import adb, ui_nodes, find, tap, status, PKG


def wait_ready():
    for _ in range(12):
        st = find(ui_nodes(), rid="tvStatus")
        if st and "投屏中" in st[1]:
            return st[1]
        time.sleep(1)
    st = find(ui_nodes(), rid="tvStatus")
    return st[1] if st else "?"


def start_mirror():
    adb("shell", "am", "force-stop", PKG); time.sleep(1)
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(4)
    nodes = ui_nodes(); btn = find(nodes, rid="btnConnect")
    if not btn: print("!! 找不到连接按钮"); sys.exit(1)
    tap(btn[2], btn[3]); time.sleep(2)
    dlg = find(ui_nodes(), rid="android:id/button1", cls="Button")
    if dlg:
        tap(dlg[2], dlg[3]); time.sleep(2)
        nodes = ui_nodes(); btn = find(nodes, rid="btnConnect")
        if btn: tap(btn[2], btn[3]); time.sleep(2)
    nodes = ui_nodes(); btn = find(nodes, rid="btnStartMirror")
    if not btn: print("!! 找不到开始按钮"); sys.exit(1)
    tap(btn[2], btn[3]); time.sleep(3)
    dlg = find(ui_nodes(), rid="android:id/button1", cls="Button")
    if dlg: tap(dlg[2], dlg[3]); time.sleep(5)
    print("  状态:", wait_ready(), flush=True)


def set_quality(idx):
    nodes = ui_nodes()
    sp = find(nodes, rid="spinnerQuality")
    if not sp:
        print("  !! 找不到画质下拉框"); return
    tap(sp[2], sp[3]); time.sleep(1.5)
    nodes = ui_nodes()
    want = f"画质{idx}"
    cands = [(cx, cy) for r, t, cx, cy, c in nodes
             if t.startswith(want) and abs(cy - sp[3]) > 60]
    if not cands:
        print(f"  !! 下拉项 画质{idx} 未找到"); return
    tap(cands[0][0], cands[0][1]); time.sleep(3)
    print("  已切到", want, "；状态:", wait_ready(), flush=True)


def measure(label, sec=12):
    adb("shell", "am", "start", "-a", "android.settings.SETTINGS"); time.sleep(2)
    t0 = time.time(); s = None
    while time.time() - t0 < sec:
        adb("shell", "input", "swipe", "540", "1700", "540", "500", "120")
        if s is None and time.time() - t0 > sec * 0.6:
            s = status()          # 滑动进行中采样，避免静止段拉低数值
        time.sleep(0.25)
    if s is None:
        s = status()
    print(f"[{label}] 手机采集帧率={s['measured_fps']}fps  "
          f"live显示={s['live']['fps']}fps  分辨率={s['live']['w']}x{s['live']['h']}  "
          f"已收帧={s['received']}", flush=True)


def stop():
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(3)
    nodes = ui_nodes(); btn = find(nodes, rid="btnStopMirror")
    if btn: tap(btn[2], btn[3]); time.sleep(4)
    else: adb("shell", "am", "force-stop", PKG)


def main():
    print("=== 启动并开始投屏（先归位到画质1·流畅）===", flush=True)
    start_mirror()
    set_quality(1)
    print("=== A) 画质1 高动态测帧 ===", flush=True)
    measure("画质1·400宽")
    print("=== B) 运行中切画质4 ===", flush=True)
    set_quality(4)
    print("=== C) 画质4 高动态测帧 ===", flush=True)
    measure("画质4·原生")
    set_quality(1)
    print("=== 停止 ===", flush=True)
    stop()
    print("DONE", flush=True)


if __name__ == "__main__":
    main()
