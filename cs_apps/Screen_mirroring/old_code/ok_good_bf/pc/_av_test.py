# -*- coding: utf-8 -*-
"""
端到端实测（后台防卡顿版）：
装新 APK → 连接(处理电池优化弹窗) → 投屏 → Poweramp 播放 →
  A) HOME 退后台(亮屏) 消费 /audio_stream 12s → 测到达间隔
  B) 灭屏 消费 12s → 测到达间隔
→ 检查双锁持有 → 停止 → 校验产物。
判定：到达间隔 max 应 < 500ms（旧行为是偶发 ~1s 卡顿）。
"""
import os, re, subprocess, sys, time, urllib.request
import numpy as np
import requests

HERE = os.path.dirname(os.path.abspath(__file__))
# adb 在工程根的 android-sdk 里（相对本脚本三层向上）
ADB = os.path.normpath(os.path.join(HERE, "..", "..", "..", "android-sdk", "platform-tools", "adb.exe"))
OUT = os.path.join(HERE, "output")
PC = "http://127.0.0.1:5423"
PKG = "com.ph.mirror"
POWERAMP = "com.maxmpz.audioplayer"
WATCH_SEC = 12.0
FP = r"D:\Program Files\ffmpeg-master-latest-win64-gpl-shared\bin\ffprobe.exe"


def adb(*args, timeout=30):
    r = subprocess.run([ADB] + list(args), capture_output=True, timeout=timeout)
    return (r.stdout.decode("utf-8", "ignore") + r.stderr.decode("utf-8", "ignore")).replace("\r", "")


def ui_nodes():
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
        nodes.append((rid.group(1) if rid else "", txt.group(1) if txt else "",
                      (x1 + x2) // 2, (y1 + y2) // 2, cls.group(1) if cls else ""))
    return nodes


def find(nodes, rid=None, text=None, exclude_pkg=None, cls=None):
    for r, t, cx, cy, c in nodes:
        if rid and rid not in r: continue
        if text and text not in t: continue
        if exclude_pkg and exclude_pkg in r: continue
        if cls and cls not in c: continue
        return (r, t, cx, cy, c)
    return None


def tap(x, y): adb("shell", "input", "tap", str(x), str(y))
def status(): return requests.get(PC + "/status", timeout=5).json()


def consume_stream(sec, label):
    """消费 /audio_stream sec 秒，返回 (max_gap_ms, median_gap_ms, rms, bytes)"""
    req = urllib.request.Request(PC + "/audio_stream")
    resp = urllib.request.urlopen(req, timeout=60)
    arrivals, pcm = [], bytearray()
    t0 = time.time()
    while time.time() - t0 < sec:
        chunk = resp.read(11520)
        arrivals.append(time.time() - t0)
        pcm.extend(chunk)
    resp.close()
    arr = np.array(arrivals)
    gaps = np.diff(arr) * 1000 if len(arr) > 1 else np.array([0.0])
    dat = np.frombuffer(bytes(pcm), dtype="<i2").astype(np.float32) / 32768.0
    rms = float(np.sqrt(np.mean(dat * dat))) if dat.size else 0.0
    print(f"  [{label}] 收到 {len(arrivals)} 块 / {len(pcm)/1024:.0f}KB / "
          f"覆盖 {len(pcm)/192000.0:.2f}s")
    print(f"  [{label}] 间隔: 中位 {np.median(gaps):.0f}ms  p95 {np.percentile(gaps,95):.0f}ms  "
          f"MAX {gaps.max():.0f}ms")
    print(f"  [{label}] RMS={rms:.4f} → {'有声' if rms > 0.001 else '静音'}")
    return gaps.max(), np.median(gaps), rms, len(pcm)


def main():
    p = lambda m: print(m, flush=True)

    # 0) 清残留对话框
    for _ in range(2):
        nodes = ui_nodes()
        if find(nodes, rid="android:id/button1", cls="Button") or \
           find(nodes, rid="android:id/button2", cls="Button"):
            adb("shell", "input", "keyevent", "4"); time.sleep(1)

    # 1) 授权 + 启动应用
    p("=== [1] 启动应用 ===")
    adb("shell", "pm", "grant", PKG, "android.permission.RECORD_AUDIO")
    adb("shell", "am", "force-stop", PKG); time.sleep(1)
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(4)

    # 2) 连接电脑（可能先弹电池优化确认框，允许后重按连接）
    p("=== [2] 连接电脑（含电池优化弹窗处理）===")
    nodes = ui_nodes(); btn = find(nodes, rid="btnConnect")
    if not btn: p("  !! 找不到连接按钮"); return 1
    tap(btn[2], btn[3]); time.sleep(2)
    nodes = ui_nodes()
    dlg = find(nodes, rid="android:id/button1", cls="Button")
    if dlg and ("电池" in "".join(n[1] for n in nodes) or "后台" in "".join(n[1] for n in nodes)
                or "battery" in "".join(n[1] for n in nodes).lower()):
        p(f"  电池优化弹窗: [{dlg[1]}] → 允许")
        tap(dlg[2], dlg[3]); time.sleep(2)
        nodes = ui_nodes(); btn = find(nodes, rid="btnConnect")
        if btn: tap(btn[2], btn[3]); time.sleep(2)
    st = find(ui_nodes(), rid="tvStatus")
    p(f"  状态: {st[1] if st else '?'}")
    if not st or "已连接" not in st[1]:
        p("  !! 未连接成功"); return 1

    # 3) 开始投屏（系统授权框）
    p("=== [3] 开始投屏 ===")
    nodes = ui_nodes(); btn = find(nodes, rid="btnStartMirror")
    if not btn: p("  !! 找不到开始按钮"); return 1
    tap(btn[2], btn[3]); time.sleep(3)
    nodes = ui_nodes()
    consent = find(nodes, rid="android:id/button1", cls="Button")
    if consent:
        p(f"  授权框: [{consent[1]}] → 允许")
        tap(consent[2], consent[3]); time.sleep(5)
    s = status()
    p(f"  recording={s['recording']} audio.recording={s['audio']['recording']}")
    if not s["audio"]["recording"]: p("  !! 录音没起来"); return 1

    # 4) Poweramp 播放
    p("=== [4] Poweramp 播放 ===")
    adb("shell", "cmd", "media_session", "volume", "--stream", "3", "--set", "10")
    adb("shell", "monkey", "-p", POWERAMP, "-c", "android.intent.category.LAUNCHER", "1", timeout=40)
    time.sleep(4)
    adb("shell", "input", "keyevent", "126"); time.sleep(3)
    sess = adb("shell", "dumpsys", "media_session", timeout=30)
    p(f"  播放中: {'state=3' in sess}")

    # 5) 双锁检查
    p("=== [5] 双锁持有检查 ===")
    pw = adb("shell", "dumpsys", "power", timeout=30)
    wf = adb("shell", "dumpsys", "wifi", timeout=30)
    p(f"  CPU WakeLock (PhoneHub:MirrorCpu): {'PhoneHub:MirrorCpu' in pw}")
    p(f"  WifiLock (PhoneHub:MirrorWifi):    {'PhoneHub:MirrorWifi' in wf}")

    # 6) A 阶段：HOME 退后台（亮屏）
    p(f"=== [6] A阶段：HOME 退后台，消费 {WATCH_SEC:.0f}s ===")
    adb("shell", "input", "keyevent", "3"); time.sleep(2)
    maxA, medA, rmsA, _ = consume_stream(WATCH_SEC, "A退后台")

    # 7) B 阶段：灭屏
    p(f"=== [7] B阶段：灭屏，消费 {WATCH_SEC:.0f}s ===")
    adb("shell", "input", "keyevent", "26"); time.sleep(2)
    maxB, medB, rmsB, _ = consume_stream(WATCH_SEC, "B灭屏")
    adb("shell", "input", "keyevent", "26"); time.sleep(2)   # 亮屏

    # 8) 停止投屏
    p("=== [8] 停止投屏 ===")
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(3)
    nodes = ui_nodes(); btn = find(nodes, rid="btnStopMirror")
    if btn: tap(btn[2], btn[3]); time.sleep(4)
    else: p("  !! 找不到停止按钮")

    # 9) 产物校验 + 结论
    p("=== [9] 产物校验 ===")
    time.sleep(3)
    files = status()["audio"].get("last_files") or []
    if files:
        i = files[0]
        p(f"  音频: verdict={i.get('verdict')} dur={i.get('duration')}s rms={i.get('rms')}")
    vids = sorted([f for f in os.listdir(OUT) if f.endswith(".mp4")],
                  key=lambda f: os.path.getmtime(os.path.join(OUT, f)))
    if vids:
        mp4 = os.path.join(OUT, vids[-1])
        out = subprocess.run([FP, "-v", "error", "-show_entries",
                              "stream=index,codec_type", "-of", "csv", mp4],
                             capture_output=True).stdout.decode()
        p(f"  mp4: {vids[-1]} → " + out.strip().replace("\n", " | "))

    worst = max(maxA, maxB)
    p("=== 结论 ===")
    p(f"  两阶段最大到达间隔 = {worst:.0f}ms → "
      + ("无卡顿 ✓ (旧问题为偶发 ~1000ms)" if worst < 500 else "仍有卡顿风险 ✗"))
    return 0 if worst < 500 else 2


if __name__ == "__main__":
    sys.exit(main())
