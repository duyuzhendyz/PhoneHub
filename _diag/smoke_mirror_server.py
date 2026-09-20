"""PC 侧冒烟：验证搬进桌面端的 mirror_server 能启停、并按参考协议收帧/收音频/下发反控。

只跑在 PC 上（合成数据），不碰真机。
用法（在 _diag 目录下）：
    PHONEHUB_LIVE_WINDOW=0 "F:/Program Files/python38/python.exe" smoke_mirror_server.py
"""
import os
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
DESKTOP = os.path.normpath(os.path.join(HERE, "..", "desktop"))
sys.path.insert(0, DESKTOP)

os.environ.setdefault("PHONEHUB_LIVE_WINDOW", "0")   # 冒烟时不弹 tkinter 窗口

import numpy as np
import requests

import mirror_server as ms

BASE = "http://127.0.0.1:%d" % ms.PORT


def jpeg(w=400, h=866, seed=0):
    """合成一张带随机噪点的 JPEG，避免画面全黑触发某些缩帧逻辑。"""
    rng = np.random.default_rng(seed)
    img = (rng.random((h, w, 3)) * 60 + 100).astype("uint8")
    ok, buf = ms.cv2.imencode(".jpg", img, [int(ms.cv2.IMWRITE_JPEG_QUALITY), 60])
    assert ok
    return buf.tobytes()


def main():
    print("== 1. 起服务线程 ==")
    assert ms.start_server_thread(), "start_server_thread 返回 False"
    assert ms.is_server_running(), "is_server_running 应为 True"
    time.sleep(0.5)

    print("== 2. /status 初始 ==")
    st = requests.get(BASE + "/status", timeout=5).json()
    print("   recording=%s received=%s out_fps=%s" % (st["recording"], st["received"], st["out_fps"]))
    assert st["received"] == 0, "初始不该有帧"

    print("== 3. PC 端点「开始录制」(/start)，再推 10 帧合成 JPEG 到 /upload ==")
    s0 = requests.post(BASE + "/start", timeout=5).json()
    print("   /start:", s0)
    assert s0.get("status") == "started", "录制没起来"
    jp = jpeg()
    r = None
    for i in range(10):
        r = requests.post(BASE + "/upload", data=jp, headers={
            "Content-Type": "image/jpeg",
            "Connection": "keep-alive",
            "X-Capture-Ts": str(i * 16),
            "X-Seq": str(i),
            "X-Ctrl": "1",
        }, timeout=5).json()
        time.sleep(0.02)
    print("   /upload 响应:", r)
    assert r["received"] >= 10, "帧数没上去"

    print("== 4. 反控入队 + 顺风车下发 ==")
    t = requests.post(BASE + "/remote_tap", params={"fx": 0.5, "fy": 0.5, "offx": 3, "offy": -2}, timeout=5).json()
    print("   /remote_tap:", t)
    assert t.get("ok")
    sw = requests.post(BASE + "/remote_swipe", params={"fx1": 0.1, "fy1": 0.1, "fx2": 0.9, "fy2": 0.9, "ms": 300}, timeout=5).json()
    print("   /remote_swipe:", sw)
    assert sw.get("ok")
    r2 = requests.post(BASE + "/upload", data=jpeg(seed=1), headers={
        "Content-Type": "image/jpeg", "X-Capture-Ts": "100", "X-Ctrl": "1"}, timeout=5).json()
    cmds = r2.get("cmds") or []
    print("   顺风车 cmds:", cmds)
    assert len(cmds) == 2 and cmds[0]["type"] == "tap" and cmds[1]["type"] == "swipe", "反控指令没带出来"

    print("== 5. 音频：/audio_start + /audio ==")
    a = requests.post(BASE + "/audio_start", params={"rate": 48000, "ch": 2, "bits": 16}, timeout=5).json()
    print("   /audio_start:", a)
    pcm = (np.zeros(48000 * 2, dtype="<i2")).tobytes()   # 0.5s 静音
    ab = requests.post(BASE + "/audio", data=pcm,
                       headers={"Content-Type": "application/octet-stream", "X-Audio-Seq": "0"},
                       timeout=5).json()
    print("   /audio:", ab)
    assert ab.get("ok")
    st = requests.get(BASE + "/status", timeout=5).json()
    print("   audio:", st["audio"])

    print("== 6. /stream、/frame.jpg、/live ==")
    fr = requests.get(BASE + "/frame.jpg", timeout=5)
    print("   /frame.jpg -> %s %s bytes" % (fr.status_code, len(fr.content)))
    assert fr.status_code == 200 and len(fr.content) > 0
    lv = requests.get(BASE + "/live", timeout=5)
    print("   /live -> %s %s bytes" % (lv.status_code, len(lv.content)))
    assert lv.status_code == 200 and b"<html" in lv.content.lower()
    with requests.get(BASE + "/stream", stream=True, timeout=5) as s:
        chunk = next(s.iter_content(4096))
    print("   /stream 首包 %d 字节，boundary=%s" % (len(chunk), s.headers.get("Content-Type")))

    print("== 7. /stop 收尾，检查 mp4 ==")
    stop = requests.post(BASE + "/stop", timeout=10).json()
    print("   /stop:", stop)
    time.sleep(6)   # 等录制线程把 mp4 写完

    outdir = ms.OUTPUT_DIR
    files = sorted(os.listdir(outdir)) if os.path.isdir(outdir) else []
    print("   输出目录 %s -> %s" % (outdir, files))
    mp4 = [f for f in files if f.endswith(".mp4")]
    wav_mp3 = [f for f in files if f.endswith((".mp3", ".wav", ".pcm"))]
    print("   mp4=%s  音频=%s" % (mp4, wav_mp3))
    assert mp4, "没产出 mp4"
    st = requests.get(BASE + "/status", timeout=5).json()
    print("   最终 status: received=%s written=%s last_files=%s" % (st["received"], st["written"], len(st["last_files"])))

    print("== 8. 停服务 ==")
    ms.stop_server()
    assert not ms.is_server_running(), "stop_server 之后仍在跑"
    print("\nALL OK ✅  mirror_server 启停/协议冒烟通过")


if __name__ == "__main__":
    main()
