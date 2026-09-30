# -*- coding: utf-8 -*-
"""
端到端自动化：投屏授权 → 开投屏（含内部录音）→ 播 Poweramp → 录 10 秒 → 停止 → 校验 mp3

用于无人值守验证「手机内部声音能否被正确录制」。
"""
import io
import os
import re
import subprocess
import sys
import time

import numpy as np
import requests

ADB = r"C:\PhoneHub\android-sdk\platform-tools\adb.exe"
PC = "http://127.0.0.1:5423"
PKG = "com.ph.mirror"
POWERAMP = "com.maxmpz.audioplayer"
RECORD_SEC = 10


def sh(args, timeout=30):
    return subprocess.run(args, capture_output=True, timeout=timeout)


def adb(*args, timeout=30):
    r = sh([ADB] + list(args), timeout=timeout)
    out = r.stdout.decode("utf-8", "ignore") + r.stderr.decode("utf-8", "ignore")
    return out.replace("\r", "")


def ui_nodes():
    """dump 当前界面，返回 [(resource_id, text, cx, cy, cls), ...]"""
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml", timeout=40)
    xml = adb("shell", "cat", "/sdcard/ui.xml", timeout=20)
    nodes = []
    for m in re.finditer(r'<node[^>]*>', xml):
        tag = m.group(0)
        rid = re.search(r'resource-id="([^"]*)"', tag)
        txt = re.search(r'text="([^"]*)"', tag)
        cls = re.search(r'class="([^"]*)"', tag)
        bnd = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
        if not bnd:
            continue
        x1, y1, x2, y2 = (int(bnd.group(i)) for i in range(1, 5))
        nodes.append((
            rid.group(1) if rid else "",
            txt.group(1) if txt else "",
            (x1 + x2) // 2,
            (y1 + y2) // 2,
            cls.group(1) if cls else "",
        ))
    return nodes


def find(nodes, rid=None, text=None, exclude_pkg=None, cls=None):
    for r, t, cx, cy, c in nodes:
        if rid and rid not in r:
            continue
        if text and text not in t:
            continue
        if exclude_pkg and exclude_pkg in r:
            continue
        if cls and cls not in c:
            continue
        return (r, t, cx, cy, c)
    return None


def tap(x, y):
    adb("shell", "input", "tap", str(x), str(y))


def status():
    return requests.get(PC + "/status", timeout=5).json()


def main():
    log = []

    def p(msg):
        print(msg, flush=True)
        log.append(msg)

    # 0) 清掉可能残留的系统录屏授权对话框（它属于系统进程，force-stop 关不掉）
    for _ in range(2):
        nodes = ui_nodes()
        if find(nodes, rid="android:id/button2", cls="Button") or \
           find(nodes, rid="android:id/button1", cls="Button"):
            adb("shell", "input", "keyevent", "4")     # KEYCODE_BACK
            time.sleep(1)

    # 1) 启动应用
    p("=== [1] 启动应用 ===")
    adb("shell", "am", "force-stop", PKG)
    time.sleep(1)
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(4)

    # 2) 连接电脑
    p("=== [2] 点击「连接电脑」 ===")
    nodes = ui_nodes()
    btn = find(nodes, rid="btnConnect")
    if not btn:
        p("  找不到连接按钮，界面文本：" + str([n[1] for n in nodes if n[1]][:8]))
        return 1
    tap(btn[2], btn[3])
    time.sleep(3)

    nodes = ui_nodes()
    st = find(nodes, rid="tvStatus")
    p(f"  状态栏: {st[1] if st else '?'}")

    # 3) 开始投屏（会弹系统授权框）
    p("=== [3] 点击「开始投屏录制」 ===")
    nodes = ui_nodes()
    btn = find(nodes, rid="btnStartMirror")
    if not btn:
        p("  找不到开始按钮")
        return 1
    tap(btn[2], btn[3])
    time.sleep(3)

    # 4) 处理系统授权对话框（文本随 ROM 而异）
    #    注意：对话框标题里也含"允许"二字，只点 Button 控件，别点标题。
    p("=== [4] 处理录屏授权对话框 ===")
    nodes = ui_nodes()
    consent = find(nodes, rid="android:id/button1", cls="Button")   # 正向按钮，最稳
    if consent:
        p(f"  命中 button1: [{consent[1]}] @ ({consent[2]},{consent[3]})")
    else:
        for kw in ("立即开始", "Start now", "START NOW", "开始录制", "允许", "Allow", "确定"):
            consent = find(nodes, text=kw, exclude_pkg=PKG, cls="Button")
            if consent:
                p(f"  命中按钮: [{consent[1]}] @ ({consent[2]},{consent[3]})")
                break
    if consent:
        tap(consent[2], consent[3])
        time.sleep(5)
    else:
        p("  未发现授权框（可能之前已授权），界面文本："
          + str([n[1] for n in nodes if n[1]][:10]))

    # 5) 确认投屏已开始
    p("=== [5] 确认投屏状态 ===")
    nodes = ui_nodes()
    st = find(nodes, rid="tvStatus")
    p(f"  状态栏: {st[1] if st else '?'}")
    s = status()
    p(f"  PC 端 recording={s['recording']} received={s['received']} "
      f"audio.recording={s['audio']['recording']} audio.chunks={s['audio']['chunks']}")

    if not s["audio"]["recording"]:
        p("  !! 内部录音没起来，抓日志排查")
        logs = adb("logcat", "-d", "-s", "MirrorTest:*", timeout=30)
        for line in logs.splitlines()[-25:]:
            p("    " + line)

    # 6) 播放 Poweramp
    p("=== [6] 启动 Poweramp 并播放 ===")
    adb("shell", "cmd", "media_session", "volume", "--stream", "3", "--set", "10")
    adb("shell", "monkey", "-p", POWERAMP, "-c",
        "android.intent.category.LAUNCHER", "1", timeout=40)
    time.sleep(4)
    adb("shell", "input", "keyevent", "126")      # KEYCODE_MEDIA_PLAY
    time.sleep(3)
    sess = adb("shell", "dumpsys", "media_session", timeout=30)
    playing = "state=3" in sess or "PlaybackState {state=3" in sess
    p(f"  Poweramp 播放中: {playing}")
    if not playing:
        for line in sess.splitlines():
            if "state=" in line:
                p("    " + line.strip()[:120])

    # 7) 录 10 秒，每 2 秒采样一次
    p(f"=== [7] 录制 {RECORD_SEC} 秒 ===")
    t0 = time.time()
    while time.time() - t0 < RECORD_SEC:
        time.sleep(2)
        s = status()
        a = s["audio"]
        p(f"  t={time.time()-t0:4.1f}s  音频 {a['seconds']:5.2f}s / "
          f"{a['chunks']:4d} 块 / {a['bytes']/1024:8.1f} KB   视频帧 {s['received']}")

    # 8) 停止投屏（回到界面点按钮，比 startservice 可靠且可验证）
    p("=== [8] 停止投屏 ===")
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(3)
    nodes = ui_nodes()
    btn = find(nodes, rid="btnStopMirror")
    if btn:
        tap(btn[2], btn[3])
        time.sleep(4)
    else:
        p("  找不到停止按钮，改用 startservice")
        adb("shell", "am", "startservice", "-n", f"{PKG}/.MirrorService",
            "-a", f"{PKG}.ACTION_STOP_MIRROR")
        time.sleep(3)
    nodes = ui_nodes()
    st = find(nodes, rid="tvStatus")
    p(f"  状态栏: {st[1] if st else '?'}")

    # 9) 校验产物
    p("=== [9] 校验录音产物 ===")
    s = status()
    files = s["audio"].get("last_files") or []
    if not files:
        p("  !! 没有产出任何音频文件")
        return 1
    info = files[0]
    p(f"  {info}")
    p(f"  判定: {info.get('verdict')}  时长 {info.get('duration')}s  "
      f"RMS={info.get('rms')}  峰值={info.get('peak')}")

    return 0


if __name__ == "__main__":
    sys.exit(main())
