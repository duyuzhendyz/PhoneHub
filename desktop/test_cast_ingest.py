# -*- coding: utf-8 -*-
"""本地自测：Miracast 接收入口能否真的出画面（不启动 Receiver.exe）。

只验一件事：`mirror_server._ingest_cast_bgr(bgr)` 之后，
/stream 与 /frame.jpg 是否拿到刷新中的画面。因为 cast_receive.py 的取流只是
「抓屏 → 转 BGR → 调这个入口」，入口通了整条链就通了。
"""
import os
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)

import numpy as np  # noqa: E402
import requests  # noqa: E402

PORT = 15494
TOKEN = "541881452418845"
BASE = "http://127.0.0.1:%d" % PORT
HDRS = {"Authorization": "Bearer " + TOKEN}


def main():
    os.environ["PHONEHUB_MIRROR_PORT"] = str(PORT)
    import mirror_server as ms

    assert ms.start_server_thread(port=PORT), "服务启动失败"
    time.sleep(2.5)
    print("[1] 服务已启动 :%d" % PORT)

    # 消费 /stream，统计收到的 part 数
    parts = {"n": 0, "stop": False}

    def consume():
        try:
            r = requests.get(BASE + "/stream", headers=HDRS, stream=True,
                             timeout=30)
            n = 0
            for _ in r.iter_content(65536):
                if parts["stop"]:
                    return
                n += 1
                parts["n"] = n
        except Exception as e:
            print("   /stream 异常:", type(e).__name__, e)

    threading.Thread(target=consume, daemon=True).start()
    time.sleep(1.2)
    print("[2] /stream 消费者已接入")

    # 造 3 秒「变化的画面」→ 走 cast 入口
    print("[3] 通过 _ingest_cast_bgr 灌 3 秒...")
    W, H = 540, 1168
    t_end = time.time() + 3
    n = 0
    while time.time() < t_end:
        # 内容每帧都在变（模拟真实屏幕变化）
        v = int((time.time() * 60) % 255)
        img = np.full((H, W, 3), v, np.uint8)
        # 加个随时间移动的小方块，确保 JPEG 字节真的不同
        img[100 + (v % 300):400 + (v % 200), 100:400, 0] = 255
        ms._ingest_cast_bgr(img)
        n += 1
        time.sleep(1.0 / 60)
    print("    灌入 %d 帧" % n)
    time.sleep(1.5)

    # 关键证据：/frame.jpg 两次取样 MD5 不同 = 画面在更新
    import hashlib
    a = requests.get(BASE + "/frame.jpg", headers=HDRS, timeout=5).content
    v2 = (v + 40) % 255
    ms._ingest_cast_bgr(np.full((H, W, 3), v2, np.uint8))
    time.sleep(0.2)
    b = requests.get(BASE + "/frame.jpg", headers=HDRS, timeout=5).content
    print("[4] /frame.jpg  A=%.1fKB  B=%.1fKB" % (len(a) / 1024.0,
                                                 len(b) / 1024.0))
    same = hashlib.md5(a).hexdigest() == hashlib.md5(b).hexdigest()
    print("    画面是否在更新: %s" % ("✗ 否（两张相同）" if same else "✓ 是"))

    # /status 的 live 字段
    s = requests.get(BASE + "/status", headers=HDRS, timeout=3).json()
    print("[5] live: %sx%s  bytes=%s  fps=%s  clients=%s"
          % (s["live"]["w"], s["live"]["h"], s["live"]["bytes"],
             s["live"]["fps"], s["live"]["clients"]))

    parts["stop"] = True
    ok = (not same) and parts["n"] > 50 and s["live"]["w"] > 0
    print("\n==== 结论: %s ====" % ("通过 ✓（Miracast 接收入口可用）" if ok
                                   else "失败 ✗"))
    ms.stop_server()
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
