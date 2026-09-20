# -*- coding: utf-8 -*-
"""
AudioMonitor 引擎实测（不走 GUI）：
手机投屏+放歌 → AudioMonitor.start() → 8s 后检查：状态到「试听中」、
缓冲在填充、字节在到账 → stop() 干净收尾。
"""
import subprocess, sys, time
from _av_test import adb, ui_nodes, find, tap, status, PKG, POWERAMP
from live_window import AudioMonitor

PC = "http://127.0.0.1:5423"
BASE = "http://127.0.0.1:5423"


def main():
    p = lambda m: print(m, flush=True)

    p("=== [1] 启动应用/连接/投屏 ===")
    adb("shell", "pm", "grant", PKG, "android.permission.RECORD_AUDIO")
    adb("shell", "am", "force-stop", PKG); time.sleep(1)
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(4)
    nodes = ui_nodes(); btn = find(nodes, rid="btnConnect")
    if not btn: p("!! 找不到连接按钮"); return 1
    tap(btn[2], btn[3]); time.sleep(2)
    nodes = ui_nodes()
    dlg = find(nodes, rid="android:id/button1", cls="Button")
    if dlg:   # 电池优化弹窗（已白名单则不出现）
        tap(dlg[2], dlg[3]); time.sleep(2)
        nodes = ui_nodes(); btn = find(nodes, rid="btnConnect")
        if btn: tap(btn[2], btn[3]); time.sleep(2)
    st = find(ui_nodes(), rid="tvStatus")
    p(f"  状态: {st[1] if st else '?'}")
    nodes = ui_nodes(); btn = find(nodes, rid="btnStartMirror")
    if not btn: p("!! 找不到开始按钮"); return 1
    tap(btn[2], btn[3]); time.sleep(3)
    dlg = find(ui_nodes(), rid="android:id/button1", cls="Button")
    if dlg: tap(dlg[2], dlg[3]); time.sleep(5)
    s = status()
    p(f"  recording={s['recording']} audio.recording={s['audio']['recording']}")
    if not s["audio"]["recording"]: return 1

    p("=== [2] Poweramp 播放 ===")
    adb("shell", "cmd", "media_session", "volume", "--stream", "3", "--set", "10")
    adb("shell", "monkey", "-p", POWERAMP, "-c", "android.intent.category.LAUNCHER", "1", timeout=40)
    time.sleep(4)
    adb("shell", "input", "keyevent", "126"); time.sleep(3)

    p("=== [3] AudioMonitor.start() ===")
    states = []
    mon = AudioMonitor(BASE, lambda t: (states.append(t), p(f"  [状态] {t}")))
    mon.start()
    time.sleep(8)
    ok_state = any("试听中" in t for t in states)
    p(f"  got_bytes={mon.got_bytes/1024:.0f}KB  filled={mon.filled}  primed={mon.primed}")
    p(f"  状态序列: {states}")

    p("=== [4] stop() 干净收尾 ===")
    mon.stop()
    time.sleep(1)
    p(f"  running={mon.running} stream={mon.stream}")

    # 5) 停止投屏（回 UI 点按钮）
    p("=== [5] 停止投屏 ===")
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(3)
    nodes = ui_nodes(); btn = find(nodes, rid="btnStopMirror")
    if btn: tap(btn[2], btn[3]); time.sleep(4)
    else:
        p("  UI 停不了，force-stop")
        adb("shell", "am", "force-stop", PKG)

    ok = (ok_state and mon.got_bytes > 0 and not mon.running and mon.stream is None)
    p("=== 结论: %s ===" % ("PASS ✓" if ok else "FAIL ✗"))
    return 0 if ok else 2


if __name__ == "__main__":
    sys.exit(main())
