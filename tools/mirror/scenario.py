# -*- coding: utf-8 -*-
"""场景压测：在**已经在投屏**的前提下，跑指定场景并测帧率。

用法：
  python scenario.py video 14     # 播视频（抖音）
  python scenario.py switch 14    # 反复切换应用
  python scenario.py scroll 14    # 长列表滚动（设置页）

前提：rig_pc.py 在跑，且手机已在投屏（tune2.py 跑完不会停投屏）。
"""
import json
import os
import subprocess
import sys
import threading
import time
import urllib.request

ADB = r"F:\PhoneHub\desktop\adb\adb.exe"
DEV = "192.168.3.60:5555"
TOKEN = "541881452418845"
ENV = {**os.environ, "MSYS_NO_PATHCONV": "1"}


def sh(*a, timeout=20):
    try:
        r = subprocess.run([ADB, "-s", DEV, "shell"] + list(a),
                           capture_output=True, timeout=timeout, env=ENV)
        return (r.stdout or b"").decode("utf-8", "replace")
    except subprocess.TimeoutExpired:
        return ""


def mstatus():
    req = urllib.request.Request("http://127.0.0.1:5423/status",
                                 headers={"Authorization": "Bearer " + TOKEN})
    with urllib.request.urlopen(req, timeout=6) as r:
        return json.loads(r.read().decode())


def motion(mode):
    if mode == "video":
        sh("am", "start", "-n", "com.ss.android.ugc.aweme/.splash.SplashActivity", timeout=25)
        time.sleep(3)
        script = ("i=0; while [ $i -lt 100000 ]; do input swipe 540 1400 540 500 90; "
                  "sleep 0.4; i=$((i+1)); done")
    elif mode == "switch":
        script = ("i=0; while [ $i -lt 100000 ]; do "
                  "am start -a android.settings.SETTINGS >/dev/null 2>&1; sleep 0.7; "
                  "am start -n com.phonehub/.MainActivity >/dev/null 2>&1; sleep 0.7; "
                  "i=$((i+1)); done")
    else:
        sh("am", "start", "-a", "android.settings.SETTINGS")
        time.sleep(2)
        script = ("i=0; while [ $i -lt 100000 ]; do "
                  "input swipe 540 1750 540 800 80; input swipe 540 800 540 1750 80; "
                  "i=$((i+1)); done")
    try:
        subprocess.run([ADB, "-s", DEV, "shell", script], timeout=900,
                       capture_output=True, env=ENV)
    except Exception:
        pass


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else "scroll"
    secs = int(sys.argv[2]) if len(sys.argv) > 2 else 14
    print("=== 场景: %s  %ds ===" % (mode, secs))
    threading.Thread(target=motion, args=(mode,), daemon=True).start()
    time.sleep(2)

    rows = []
    prev = None
    t0 = time.monotonic()
    while time.monotonic() - t0 < secs:
        try:
            st = mstatus()
        except Exception:
            time.sleep(0.5)
            continue
        live = st.get("live") or {}
        pipe = st.get("pipeline") or {}
        xf = st.get("xfer") or {}
        now = time.monotonic()
        dec = pipe.get("decoded_frames")
        if prev is not None and dec is not None:
            dps = (dec - prev[1]) / max(now - prev[0], 1e-6)
            rows.append(live.get("fps", 0))
            print("  live.fps=%s  解码=%5.1ffps  %sx%s  queued=%s"
                  % (live.get("fps"), dps, live.get("w"), live.get("h"),
                     xf.get("queued_bytes")))
        prev = (now, dec)
        time.sleep(1)
    subprocess.run([ADB, "-s", DEV, "shell", "pkill", "-f", "input swipe"],
                   capture_output=True, env=ENV)
    if rows:
        print("\n结果: 平均 %.1f  最低 %s  最高 %s  低于50fps %d/%d"
              % (sum(rows) / len(rows), min(rows), max(rows),
                 sum(1 for f in rows if f < 50), len(rows)))


if __name__ == "__main__":
    main()
