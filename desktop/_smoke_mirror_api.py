# -*- coding: utf-8 -*-
"""真·集成自测：在独立端口起 mirror_server，把手机实际会打的每个路由都打一遍。
这类 UnboundLocalError / NameError 只有真跑一次路由才抓得到。
"""
import os, sys, threading, time, io, json
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
os.environ["PHONEHUB_MIRROR_PORT"] = "5499"

import mirror_server as ms
import requests

def start():
    t = threading.Thread(target=ms.start_server_thread, daemon=True)
    t.start()

start()
base = "http://127.0.0.1:5499"
hdr = {"Authorization": "Bearer " + (ms.get_secret_token() or "")}

# 等端口起来
ok = False
for _ in range(40):
    try:
        requests.get(base + "/status", timeout=1, headers=hdr)
        ok = True
        break
    except Exception:
        time.sleep(0.25)
print("server up:", ok)
if not ok:
    sys.stdout.flush(); os._exit(1)

fails = []
def hit(name, fn):
    try:
        r = fn()
        print("OK   %-22s -> %s" % (name, r.status_code))
        if r.status_code >= 500:
            fails.append(name)
    except Exception as e:
        print("FAIL %-22s -> %r" % (name, e))
        fails.append(name)

# 1x1 JPEG
jpg = bytes.fromhex(
    "ffd8ffe000104a46494600010100000100010000ffdb004300ffffffffffffff"
    "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"
    "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffc0001108"
    "0001000103012200021101031101ffc4001f0000010501010101010100000000"
    "000000000102030405060708090a0bffc4001410010000000000000000000000"
    "000000000000ffda0008010100013f10")
if len(jpg) < 10:
    jpg = b"\xff\xd8\xff\xd9"

hit("POST /upload (jpeg)", lambda: requests.post(base + "/upload", data=jpg,
        headers=dict(hdr, **{"X-Capture-Ts": "1", "X-Seq": "1", "X-Ctrl": "1"}), timeout=5))
hit("POST /upload (h264)", lambda: requests.post(base + "/upload", data=b"\x00\x00\x00\x01\x67" * 5,
        headers=dict(hdr, **{"X-H264": "1", "X-Key": "1", "X-Frame-W": "540", "X-Frame-H": "1168"}), timeout=5))
hit("POST /mode?mode=0", lambda: requests.post(base + "/mode", params={"mode": "0"}, timeout=5, headers=hdr))
hit("POST /mode?mode=1", lambda: requests.post(base + "/mode", params={"mode": "1"}, timeout=5, headers=hdr))
hit("POST /audio_start", lambda: requests.post(base + "/audio_start",
        params={"rate": "48000", "ch": "2", "bits": "16", "mode": "0"}, timeout=5, headers=hdr))
hit("POST /audio (pcm)", lambda: requests.post(base + "/audio", data=b"\x00\x01" * 1920,
        headers=dict(hdr, **{"X-Audio-Seq": "1"}), timeout=5))
hit("POST /start", lambda: requests.post(base + "/start", params={"mode": "0"}, timeout=5, headers=hdr))
hit("GET  /status", lambda: requests.get(base + "/status", timeout=5, headers=hdr))
hit("GET  /frame.jpg", lambda: requests.get(base + "/frame.jpg", timeout=5, headers=hdr))
hit("POST /request_full", lambda: requests.post(base + "/request_full", timeout=5, headers=hdr))
hit("POST /remote_tap", lambda: requests.post(base + "/remote_tap", params={"fx": "0.5", "fy": "0.5"}, timeout=5, headers=hdr))
hit("POST /record/start", lambda: requests.post(base + "/record/start", timeout=15, headers=hdr))
hit("POST /record/stop", lambda: requests.post(base + "/record/stop", timeout=15, headers=hdr))
hit("POST /audio_stop", lambda: requests.post(base + "/audio_stop", timeout=5, headers=hdr))
hit("POST /stop", lambda: requests.post(base + "/stop", timeout=5, headers=hdr))

print("\n=== %s ===" % ("全部通过" if not fails else "失败: %s" % fails))
sys.stdout.flush()
os._exit(0 if not fails else 1)
