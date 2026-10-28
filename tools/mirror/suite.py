# -*- coding: utf-8 -*-
"""端到端压测套件：连接 → 授权 → 起服务 → 三场景测量（滚动 / 60fps 视频 / 切应用）。

用法：
  python suite.py eco                 # 省流量档，跑全部场景
  python suite.py native              # 原生档
  python suite.py eco video           # 只跑某个场景

依赖：rig_pc.py 在跑；手机已连 adb（192.168.3.60:5555）。
会改 mirror_prefs（eco/quality_level），跑完不还原（需要还原用 set_tier.py）。
"""
import json
import os
import re
import subprocess
import sys
import time
import urllib.request

ADB = r"F:\PhoneHub\desktop\adb\adb.exe"
DEV = "192.168.3.60:5555"
TOKEN = "541881452418845"
PC_IP = "192.168.3.9"
M_PORT = 5423
C_PORT = 58627
HERE = os.path.dirname(os.path.abspath(__file__))
ENV = {**os.environ, "MSYS_NO_PATHCONV": "1"}
VIDEO = "/sdcard/Movies/test60.mp4"


def sh(*a, timeout=25):
    try:
        r = subprocess.run([ADB, "-s", DEV, "shell"] + list(a),
                           capture_output=True, timeout=timeout, env=ENV)
        return (r.stdout or b"").decode("utf-8", "replace")
    except subprocess.TimeoutExpired:
        return ""


def api(path, body):
    req = urllib.request.Request("http://127.0.0.1:%d%s" % (C_PORT, path),
                                 data=json.dumps(body).encode(),
                                 headers={"Authorization": "Bearer " + TOKEN,
                                          "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=8) as r:
            return r.read()
    except Exception as e:
        print("   api 失败:", e)
        return b""


def mstatus():
    req = urllib.request.Request("http://127.0.0.1:%d/status" % M_PORT,
                                 headers={"Authorization": "Bearer " + TOKEN})
    with urllib.request.urlopen(req, timeout=6) as r:
        return json.loads(r.read().decode())


def nodes():
    sh("uiautomator", "dump", "/sdcard/ui_suite.xml")
    xml = sh("cat", "/sdcard/ui_suite.xml")
    out = []
    for m in re.finditer(r'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
        t, x1, y1, x2, y2 = m.group(1), *map(int, m.groups()[1:])
        out.append((t, (x1 + x2) // 2, (y1 + y2) // 2))
    return out


def tap(t):
    for name, x, y in nodes():
        if name == t:
            sh("input", "tap", str(x), str(y))
            return True
    return False


def service_running():
    out = sh("dumpsys", "activity", "services", "com.phonehub")
    return "PhoneHubMirrorService" in out


def polling_ok():
    """手机是否在轮询：发一条无害命令，4 秒后看队列是否被取走。"""
    api("/api/local_cmd", {"cmd": "get_volume"})
    time.sleep(4)
    try:
        req = urllib.request.Request("http://127.0.0.1:%d/api/poll" % C_PORT,
                                     headers={"Authorization": "Bearer " + TOKEN})
        with urllib.request.urlopen(req, timeout=6) as r:
            d = json.loads(r.read().decode())
        return len(d.get("msgs") or []) == 0
    except Exception:
        return False


def dialog_up():
    out = sh("dumpsys", "activity", "activities")
    return "MediaProjectionPermissionActivity" in out


def connect_and_start(tier):
    """force-stop → 起 App → 盲点「连接」(540,1269) → 用 dumpsys 判断授权框 → 点「允许」(774,2184)。

    不用 uiautomator：这台机器上界面动画常驻，uiautomator 一直报
    "could not get idle state"，dump 出来的还是旧文件（踩过）。
    改法：连接按钮用图像实测坐标；授权框用 dumpsys activity 判断是否在前台
    （不需要 idle），确认在前台再点，避免误点「禁止」。
    """
    for attempt in range(3):
        sh("am", "force-stop", "com.phonehub")
        time.sleep(1)
        sh("am", "start", "-n", "com.phonehub/.MainActivity")
        time.sleep(7)
        for k in range(3):
            if polling_ok():
                print("   已连接（轮询正常）")
                break
            sh("input", "tap", "540", "1269")
            time.sleep(5)
        else:
            print("   第 %d 次连接失败" % (attempt + 1))
            continue
        api("/api/local_cmd", {"cmd": "mirror_stop"})
        time.sleep(1)
        api("/api/local_cmd", {"cmd": "mirror_start",
                               "extra": {"mirror_ip": PC_IP, "mirror_port": M_PORT,
                                         "mode": 2, "audio": 0}})
        for _ in range(14):
            time.sleep(1)
            if dialog_up():
                sh("input", "tap", "774", "2184")
                print("   授权框在前台 → 已点「允许」")
                time.sleep(4)
                if service_running():
                    print("   服务已启动")
                    return True
            if service_running():
                print("   服务已启动（无需授权框）")
                return True
        print("   第 %d 次起服务失败" % (attempt + 1))
    return False


def measure(secs, label):
    """采样窗口内的帧率。同时给出两个口径：

      · 平均帧率：整窗口（含**静止画面**——静止时 MediaProjection 本来就不产帧，
        这段时间不该被算成掉帧，所以这个数对切换应用/看静态页面是偏低的）；
      · 活跃帧率：只统计**有帧到达**的区间（画面正在变化时），这才是用户能感知的流畅度。
    """
    rows = []
    prev = None
    active_frames = 0
    active_time = 0.0
    t0 = time.monotonic()
    while time.monotonic() - t0 < secs:
        try:
            st = mstatus()
        except Exception:
            time.sleep(0.5)
            continue
        live = st.get("live") or {}
        pipe = st.get("pipeline") or {}
        now = time.monotonic()
        dec = pipe.get("decoded_frames")
        if prev is not None and dec is not None:
            dt = max(now - prev[0], 1e-6)
            delta = max(dec - prev[1], 0)
            if delta > 0:
                active_frames += delta
                active_time += dt
            rows.append((live.get("fps", 0), delta / dt, live.get("w"), live.get("h")))
        prev = (now, dec)
        time.sleep(1)
    if rows:
        fps = [r[0] for r in rows]
        act = (active_frames / active_time) if active_time > 0.3 else 0.0
        print("   %-8s 平均 %5.1f  活跃 %5.1f  最低 %5.1f  最高 %5.1f  %sx%s"
              % (label, sum(fps) / len(fps), act, min(fps), max(fps),
                 rows[-1][2], rows[-1][3]))
        return {"avg": sum(fps) / len(fps), "active": act,
                "min": min(fps), "max": max(fps), "n": len(fps)}
    print("   %-8s 无样本" % label)
    return None


def run_scroll(secs):
    sh("am", "start", "-a", "android.settings.SETTINGS")
    time.sleep(2)
    script = ("i=0; while [ $i -lt 100000 ]; do "
              "input swipe 540 1750 540 800 80; input swipe 540 800 540 1750 80; i=$((i+1)); done")
    subprocess.Popen([ADB, "-s", DEV, "shell", script], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env=ENV)
    rows = measure(secs, "滚动")
    sh("pkill", "-f", "input swipe")
    return rows


def run_video(secs):
    sh("am", "start", "-a", "android.intent.action.VIEW",
       "-d", "file://" + VIDEO, "-t", "video/mp4")
    time.sleep(3)
    rows = measure(secs, "60fps视频")
    sh("input", "keyevent", "KEYCODE_BACK")
    return rows


def run_switch(secs):
    script = ("i=0; while [ $i -lt 100000 ]; do "
              "am start -a android.settings.SETTINGS >/dev/null 2>&1; sleep 2.6; "
              "am start -a android.intent.action.MAIN -c android.intent.category.HOME >/dev/null 2>&1; sleep 2.6; "
              "i=$((i+1)); done")
    subprocess.Popen([ADB, "-s", DEV, "shell", script], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, env=ENV)
    rows = measure(secs, "切应用")
    sh("pkill", "-f", "am start")
    return rows


def main():
    tier = sys.argv[1] if len(sys.argv) > 1 else "eco"
    only = sys.argv[2] if len(sys.argv) > 2 else None
    print("=== 套件: tier=%s ===" % tier)
    subprocess.run([sys.executable, os.path.join(HERE, "set_tier.py"), tier],
                   capture_output=True, timeout=60)
    print("   prefs:", " ".join(sh("run-as", "com.phonehub", "grep", "-oE",
                                   'name="(mirror_eco_tier|quality_level)" value="[^"]*"',
                                   "shared_prefs/mirror_prefs.xml").split()))

    if not connect_and_start(tier):
        print("!! 起投屏失败，终止")
        return

    # 等首帧
    for _ in range(10):
        time.sleep(1)
        try:
            if (mstatus().get("xfer") or {}).get("gen", -1) >= 1:
                break
        except Exception:
            pass

    order = [only] if only else ["scroll", "video", "switch"]
    results = {}
    for sc in order:
        if sc == "scroll":
            results[sc] = run_scroll(14)
        elif sc == "video":
            results[sc] = run_video(14)
        elif sc == "switch":
            results[sc] = run_switch(14)
        time.sleep(1.5)

    print("\n================ 汇总（%s） ================" % tier)
    for sc, r in results.items():
        if r:
            print("%-10s 平均 %5.1f  活跃 %5.1f  最低 %5.1f  最高 %5.1f"
                  % (sc, r["avg"], r["active"], r["min"], r["max"]))


if __name__ == "__main__":
    main()
