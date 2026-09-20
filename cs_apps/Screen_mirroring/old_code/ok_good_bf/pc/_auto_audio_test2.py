# -*- coding: utf-8 -*-
"""
对照实验：证明录到的确实是"手机内部播放的声音"，而不是麦克风/环境噪音/白噪声。

流程：投屏+录音 → Poweramp 播放 6s → 暂停 6s → 再播放 6s → 停止
预期：逐秒能量呈现  有声 / 静音 / 有声  三段。
"""
import os
import re
import subprocess
import sys
import time
import wave

import numpy as np
import requests

ADB = r"C:\PhoneHub\android-sdk\platform-tools\adb.exe"
PC = "http://127.0.0.1:5423"
PKG = "com.ph.mirror"
POWERAMP = "com.maxmpz.audioplayer"
SEG = 6          # 每段秒数


def adb(*args, timeout=40):
    r = subprocess.run([ADB] + list(args), capture_output=True, timeout=timeout)
    return (r.stdout + r.stderr).decode("utf-8", "ignore").replace("\r", "")


def ui_nodes():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    xml = adb("shell", "cat", "/sdcard/ui.xml")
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
        nodes.append((rid.group(1) if rid else "", txt.group(1) if txt else "",
                      (x1 + x2) // 2, (y1 + y2) // 2, cls.group(1) if cls else ""))
    return nodes


def find(nodes, rid=None, cls=None):
    for r, t, cx, cy, c in nodes:
        if rid and rid not in r:
            continue
        if cls and cls not in c:
            continue
        return (r, t, cx, cy, c)
    return None


def tap(x, y):
    adb("shell", "input", "tap", str(x), str(y))


def status():
    return requests.get(PC + "/status", timeout=5).json()


def p(msg):
    print(msg, flush=True)


def main():
    # 清残留对话框
    for _ in range(2):
        if find(ui_nodes(), rid="android:id/button1", cls="Button"):
            adb("shell", "input", "keyevent", "4")
            time.sleep(1)

    p("=== [1] 启动应用并开始投屏 ===")
    adb("shell", "am", "force-stop", PKG)
    time.sleep(1)
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(4)
    b = find(ui_nodes(), rid="btnConnect")
    tap(b[2], b[3]); time.sleep(3)
    b = find(ui_nodes(), rid="btnStartMirror")
    tap(b[2], b[3]); time.sleep(3)
    c = find(ui_nodes(), rid="android:id/button1", cls="Button")
    if c:
        p(f"  授权: [{c[1]}]")
        tap(c[2], c[3]); time.sleep(5)

    s = status()
    p(f"  投屏={s['recording']}  内部录音={s['audio']['recording']}")
    if not s["audio"]["recording"]:
        p("  !! 内部录音没起来")
        return 1

    base = s["audio"]["seconds"]      # 录音起点（用于切片）

    # 确保 Poweramp 在播
    p("=== [2] 确保 Poweramp 播放中 ===")
    adb("shell", "cmd", "media_session", "volume", "--stream", "3", "--set", "10")
    adb("shell", "monkey", "-p", POWERAMP, "-c", "android.intent.category.LAUNCHER", "1")
    time.sleep(4)
    adb("shell", "input", "keyevent", "126")       # MEDIA_PLAY
    time.sleep(3)
    p(f"  media_session: {'state=3' in adb('shell','dumpsys','media_session')}")

    marks = []
    t0 = status()["audio"]["seconds"]
    marks.append(("播放", t0))

    p(f"=== [3] 播放 {SEG}s ===")
    time.sleep(SEG)

    p(f"=== [4] 暂停 {SEG}s（此时录音应是静音）===")
    adb("shell", "input", "keyevent", "127")       # MEDIA_PAUSE
    time.sleep(1)
    marks.append(("暂停", status()["audio"]["seconds"]))
    time.sleep(SEG)

    p(f"=== [5] 恢复播放 {SEG}s ===")
    adb("shell", "input", "keyevent", "126")
    time.sleep(1)
    marks.append(("恢复", status()["audio"]["seconds"]))
    time.sleep(SEG)
    marks.append(("结束", status()["audio"]["seconds"]))

    p("=== [6] 停止投屏 ===")
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(3)
    b = find(ui_nodes(), rid="btnStopMirror")
    if b:
        tap(b[2], b[3])
    time.sleep(4)

    p("=== [7] 分析结果 ===")
    s = status()
    files = s["audio"].get("last_files") or []
    if not files:
        p("  !! 无产物")
        return 1
    info = files[0]
    p(f"  {info['wav']}  时长 {info['duration']}s")
    p(f"  标记点（录音内部秒）: {[(n, round(v-base,1)) for n, v in marks]}")

    # 逐秒 RMS
    wav = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                       "output", info["wav"])
    w = wave.open(wav, "rb")
    n = w.getnframes(); rate = w.getframerate(); ch = w.getnchannels()
    pcm = np.frombuffer(w.readframes(n), dtype="<i2").astype(np.float32) / 32768.0
    w.close()
    if ch == 2:
        pcm = pcm.reshape(-1, 2).mean(axis=1)

    p("")
    p("  秒   阶段      RMS      判定")
    off = base
    marks_rel = [(n_, v - base) for n_, v in marks]
    for s_i in range(int(len(pcm) / rate)):
        seg = pcm[s_i * rate:(s_i + 1) * rate]
        if not len(seg):
            break
        r = float(np.sqrt(np.mean(seg * seg)))
        phase = ""
        for idx, (nm, mv) in enumerate(marks_rel):
            nxt = marks_rel[idx + 1][1] if idx + 1 < len(marks_rel) else 1e9
            if mv <= s_i < nxt:
                phase = nm
                break
        verdict = "有声" if r > 0.01 else "静音"
        p(f"  {s_i:3d}  {phase:6s}  {r:.5f}   {verdict}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
