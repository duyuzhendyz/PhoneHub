# -*- coding: utf-8 -*-
"""真·自测：验证「手机发帧 + POST /audio_start」时，电脑端会真的拉起「手机屏幕」窗口。
直接检查子进程是否出现，而不是靠肉眼。
"""
import os, sys, threading, time, subprocess
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
os.environ["PHONEHUB_MIRROR_PORT"] = "5498"
import mirror_server as ms
import requests

threading.Thread(target=ms.start_server_thread, daemon=True).start()
base = "http://127.0.0.1:5498"
h = {"Authorization": "Bearer " + (ms.get_secret_token() or "")}
for _ in range(40):
    try:
        requests.get(base + "/status", timeout=1, headers=h); break
    except Exception:
        time.sleep(0.25)

def lw_procs():
    out = subprocess.run(["powershell", "-NoProfile", "-Command",
        "Get-CimInstance Win32_Process -Filter \"Name='pythonw.exe'\" | "
        "Where-Object { $_.CommandLine -like '*live_window.py*' } | "
        "Select-Object -ExpandProperty ProcessId"], capture_output=True, text=True).stdout
    return [x for x in out.split() if x.strip()]

print("开窗前的 live_window 进程:", lw_procs() or "(none)")

# 模拟手机：先连续发帧（把 _note_last_ts 刷热，复现"同一会话"判定），再发明确的开始信号
jpg = b"\xff\xd8\xff\xd9"
for i in range(12):
    requests.post(base + "/upload", data=jpg,
                  headers=dict(h, **{"X-Capture-Ts": str(i), "X-Seq": str(i)}), timeout=3)
    time.sleep(0.03)
r = requests.post(base + "/audio_start", params={"rate": "48000", "ch": "2", "bits": "16", "mode": "0"},
                  timeout=5, headers=h)
print("/audio_start ->", r.status_code)
time.sleep(4)
procs = lw_procs()
print("开窗后的 live_window 进程:", procs or "(none)")
sys.stdout.flush()
if procs:
    print("=== 通过：窗口进程已被拉起 ===")
    for p in procs:
        subprocess.run(["powershell", "-NoProfile", "-Command", "Stop-Process -Id %s -Force" % p],
                       capture_output=True)
    os._exit(0)
print("=== 失败：窗口没被拉起 ===")
os._exit(1)
