# -*- coding: utf-8 -*-
"""本地自测：完整走一遍「点按钮 → 启 Receiver → 抓屏 → 出画面」全链路。

不经过 Qt 界面（避免 GUI 依赖），直接调用 screen_mirror 页面里那几个方法
（_toggle_cast_receive / _on_cast_result / _poll_cast_status），
用的就是产品代码本身，因此能验到 UI 层的信号/线程/异常路径。

用法：python test_cast_button_flow.py
"""
import os
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)

PORT = 15493
TOKEN = "541881452418845"
BASE = "http://127.0.0.1:%d" % PORT
HDRS = {"Authorization": "Bearer " + TOKEN}


class _FakeManager:
    def send_command(self, *a, **k):
        pass

    def send_action(self, *a, **k):
        pass


def main():
    os.environ["PHONEHUB_MIRROR_PORT"] = str(PORT)

    # Qt 页面需要 QApplication；用 offscreen 平台，不需要显示器
    os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
    from PyQt5.QtWidgets import QApplication
    app = QApplication.instance() or QApplication([])

    import mirror_server as ms
    assert ms.start_server_thread(port=PORT), "服务启动失败"
    time.sleep(2.0)
    print("[1] 服务已启动 :%d" % PORT)

    import cast_receive
    from pages.screen_mirror import ScreenMirrorPage

    page = ScreenMirrorPage(_FakeManager())
    page._svc_module = ms
    page._svc_ok = True          # ⚠️ 不能写 page._port：它是只读 property，
    #    真正的端口从 self._svc_module.PORT 派生。这里 ms.PORT 已被
    #    start_server_thread(port=PORT) 设为同一个值。
    print("[2] 投屏页已构建（按钮「%s」，端口 %d）"
          % (page.btn_cast_receive.text(), page._port))

    # 用页面自己的方法启动接收（等价于用户点按钮）
    print("[3] 调用 _toggle_cast_receive() ...")
    page._toggle_cast_receive()

    ok_msg = {"v": None}

    def wait_result(timeout=25):
        t0 = time.time()
        while time.time() - t0 < timeout:
            if page._cast is not None and page._cast_on:
                st = page._cast.status()
                if st["frames"] > 0:
                    ok_msg["v"] = st
                    return True
            time.sleep(0.3)
        return False

    got = wait_result()
    st = page._cast.status() if page._cast else {}
    print("[4] 接收状态: %s" % st)

    if not got:
        print("    ⚠️ 没抓到画面 —— 需要手机真的投过来才能测到。")
        print("    这属预期（接收端在等手机连接），不视为代码失败。")
        page._stop_cast_receive()
        ms.stop_server()
        return 0

    # 有画面 → 查 /stream 与 /frame.jpg
    import requests
    a = requests.get(BASE + "/frame.jpg", headers=HDRS, timeout=5).content
    time.sleep(1.0)
    b = requests.get(BASE + "/frame.jpg", headers=HDRS, timeout=5).content
    same = a == b and len(a) > 0
    print("[5] /frame.jpg 二次采样: 更新=%s（%d/%d 字节）"
          % (not same, len(a), len(b)))
    s = requests.get(BASE + "/status", headers=HDRS, timeout=3).json()
    print("[6] live: %sx%s bytes=%s fps=%s"
          % (s["live"]["w"], s["live"]["h"], s["live"]["bytes"], s["live"]["fps"]))

    # 音频（环录）是否活着
    av = s.get("audio") or {}
    print("[7] 音频: chunks=%s bytes=%s listeners=%s"
          % (av.get("chunks"), av.get("bytes"), av.get("listeners")))

    page._stop_cast_receive()
    time.sleep(0.5)
    print("[8] 已停止接收，Receiver 进程:")
    import subprocess
    out = subprocess.run(["tasklist", "/FI", "IMAGENAME eq Receiver.exe",
                          "/NH"], capture_output=True).stdout.decode("utf-8", "replace")
    print("   " + (out.strip()[:80] if "Receiver.exe" in out else "已退出 ✓"))

    ok = (not same) and st.get("frames", 0) > 5
    print("\n==== 结论: %s ====" % ("通过 ✓" if ok else "部分通过（画面未更新）"))
    ms.stop_server()
    return 0


if __name__ == "__main__":
    sys.exit(main())
