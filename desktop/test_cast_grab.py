# -*- coding: utf-8 -*-
"""实测：CastReceiver 抓屏线程能否真的抓到帧（不需要手机投过来）。

做法：在 Receiver 窗口所在的屏幕区域**放一个自己控制的窗口**
（一个 PyQt5 offscreen 里的纯色动画窗 → 但 offscreen 抓不到，
所以这里直接在 mss 抓到的原图上验证「区域里有变化 → 帧就进队列」）。

更直接：在同一块屏幕区域上开一个**真实可见**的动画窗口（tk/PyQt 都行），
然后跑 CastReceiver，看 self.frames 和 /frame.jpg 是否在动。
"""
import os
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)

PORT = 15492
TOKEN = "541881452418845"
BASE = "http://127.0.0.1:%d" % PORT
HDRS = {"Authorization": "Bearer " + TOKEN}


def main():
    os.environ["PHONEHUB_MIRROR_PORT"] = str(PORT)
    import mirror_server as ms
    assert ms.start_server_thread(port=PORT)
    time.sleep(2.0)
    print("[1] 服务 :%d" % PORT)

    import cast_receive

    # 先起系统接收端（它会在屏幕中央开一个 1366x728 的窗口）
    ok, msg = cast_receive.start_receiver()
    print("[2] 系统接收端:", ok, msg)
    rect = cast_receive.find_receiver_window()
    print("    窗口区域:", rect)
    if not rect:
        print("    ✗ 拿不到窗口区域，无法继续")
        ms.stop_server()
        return 1

    L, T, W, H = rect

    # 在同一个区域上放一个**动画窗口**（内容持续变化 → 帧必须持续变化）
    from PyQt5.QtCore import QTimer, Qt
    from PyQt5.QtGui import QColor, QPainter
    from PyQt5.QtWidgets import QApplication, QWidget
    app = QApplication.instance() or QApplication([])

    class Swatch(QWidget):
        def __init__(self):
            super().__init__()
            self.setWindowFlags(Qt.FramelessWindowHint | Qt.WindowStaysOnTopHint
                                | Qt.Tool)
            self.move(L + 60, T + 60)
            self.resize(W - 120, H - 120)
            self.show()
            self.hue = 0
            self.timer = QTimer(self)
            self.timer.timeout.connect(self.tick)
            self.timer.start(1000 // 24)

        def tick(self):
            self.hue = (self.hue + 7) % 360
            self.update()

        def paintEvent(self, _):
            p = QPainter(self)
            p.fillRect(self.rect(), QColor.fromHsv(self.hue, 200, 200))
            p.end()

    sw = Swatch()
    print("[3] 动画窗口已放在接收端区域内")

    # 消费者
    import requests
    parts = {"n": 0, "stop": False}

    def consume():
        try:
            r = requests.get(BASE + "/stream", headers=HDRS, stream=True,
                             timeout=60)
            for _ in r.iter_content(65536):
                if parts["stop"]:
                    return
                parts["n"] += 1
        except Exception as e:
            print("   /stream 异常", type(e).__name__, e)

    threading.Thread(target=consume, daemon=True).start()
    time.sleep(1.0)

    # 启动接收
    cr = cast_receive.CastReceiver(ms)
    st = threading.Thread(target=lambda: cr.start(), daemon=True)
    # start() 里会再拉一次系统接收端；这里直接要它的抓屏能力
    cr.running = True
    cr.started_at = time.time()
    cr._fps_t0 = time.time()
    cr._tid = threading.Thread(target=cr._grab_loop, daemon=True,
                              name="t-grab")
    cr._tid.start()
    print("[4] 抓屏线程已启动")

    # 让它跑 6 秒
    time.sleep(6)
    f1 = cr.frames
    print("[5] 抓到的帧数:", f1, " fps:", round(cr.fps_measured, 1))
    time.sleep(1.0)
    a = requests.get(BASE + "/frame.jpg", headers=HDRS, timeout=5).content
    time.sleep(1.5)
    b = requests.get(BASE + "/frame.jpg", headers=HDRS, timeout=5).content
    import hashlib
    ma, mb = hashlib.md5(a).hexdigest()[:10], hashlib.md5(b).hexdigest()[:10]
    print("[6] /frame.jpg 二次采样 MD5: %s vs %s → %s"
          % (ma, mb, "画面在更新 ✓" if ma != mb else "画面没动 ✗"))
    s = requests.get(BASE + "/status", headers=HDRS, timeout=3).json()
    print("[7] live: %sx%s bytes=%s fps=%s"
          % (s["live"]["w"], s["live"]["h"], s["live"]["bytes"],
             s["live"]["fps"]))
    print("[8] /stream part 数:", parts["n"])

    cr.running = False
    parts["stop"] = True
    sw.close()
    # ⚠️ 别写成 cast_receive.stop_all() —— 那个函数**不存在**（2026-10-18 修）。
    #    cast_receive 只提供 CastReceiver.stop()（它内部负责 taskkill 掉
    #    Receiver.exe，见该方法的实现）。原来的写法会在这里抛
    #    AttributeError，把下面那句 ms.stop_server() 一起跳掉 —— 服务进程
    #    残留在 15492 上，下一次跑这个脚本就 bind 失败。
    #    先让抓屏循环退出，再收 Receiver.exe，最后才停服务。
    cr.stop()
    ms.stop_server()
    ok = f1 > 20 and ma != mb
    print("\n==== 结论: %s ====" % ("通过 ✓" if ok else "失败 ✗"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
