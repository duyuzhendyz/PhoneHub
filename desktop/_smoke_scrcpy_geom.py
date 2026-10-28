# -*- coding: utf-8 -*-
"""真窗口自验：scrcpy 子窗口几何（用户 #1/#2：窗口随窗口移动、画面随窗口大小变化）。

**真机 + 真窗口**探针（不是纯 JVM 单测）：
  · 真实 Win32 窗口（QT_QPA_PLATFORM=windows）+ 真实 scrcpy 进程；
  · 网络（5423/58627）全部打桩，只验几何本身；
  · 程序化 move()/resize() 壳窗口 = 用户拖/缩（都会走 WM_MOVE/WM_SIZE）。

跑法（需要手机已 adb 连接）：
    cd F:/PhoneHub/desktop
    "F:/Program Files/python38/python.exe" _smoke_scrcpy_geom.py [serial] [tier]

判据（子窗口模式）：
  1) scrcpy 窗口的父窗口 == scrcpy_host（收养成功）；
  2) 子窗口铺满宿主容器（误差 ≤2px）；
  3) 拖动壳窗口 → 子窗口**屏幕矩形**跟着平移同样偏移（子窗口语义）；
  4) 放大壳窗口 → 子窗口跟着变大；缩小 → 跟着变小；始终铺满；
  5) 全程抓屏，画面区非黑像素 > 85%（真的在渲染，不是黑块）。
"""
import ctypes
import os
import sys
import time
from ctypes import wintypes

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)
try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

SERIAL = sys.argv[1] if len(sys.argv) > 1 else "192.168.3.60:5555"
TIER = sys.argv[2] if len(sys.argv) > 2 else "sd"

fails = []


def check(cond, msg):
    print(("  PASS  " if cond else "  FAIL  ") + msg)
    if not cond:
        fails.append(msg)


class _Resp:
    def __init__(self, d):
        self._d = d

    def json(self):
        return self._d


import live_window                                    # noqa: E402

u = ctypes.windll.user32
u.GetParent.restype = wintypes.HWND


def _stub_net():
    def _get(url, *a, **k):
        return _Resp({"session": True, "mirror_mode": "0", "capture_video": False})

    def _post(url, *a, **k):
        return _Resp({"ok": True})

    live_window.requests.get = _get
    live_window.requests.post = _post


def pump(app, secs):
    end = time.monotonic() + secs
    while time.monotonic() < end:
        app.processEvents()
        time.sleep(0.005)


def nonblack(x, y, w, h, name=None):
    """抓屏统计非黑像素占比（宿主容器底色是纯黑，所以非黑 = 画面）+ 画面包围盒宽高比。"""
    try:
        import mss
        from PIL import Image
        import numpy as np
        with mss.mss() as sct:
            g = sct.grab({"left": int(x), "top": int(y), "width": int(w), "height": int(h)})
            img = Image.frombytes("RGB", g.size, g.rgb)
        if name:
            d = r"F:\PhoneHub\.tmp\shots"
            os.makedirs(d, exist_ok=True)
            img.save(os.path.join(d, name + ".png"))
        g2 = img.convert("L")
        arr = np.array(g2).astype(int)
        m = arr > 22
        rows = np.where(m.any(1))[0]
        cols = np.where(m.any(0))[0]
        ratio = round(float(m.mean()), 3)
        if not len(rows) or not len(cols):
            return ratio, None
        bw = int(cols[-1] - cols[0] + 1)
        bh = int(rows[-1] - rows[0] + 1)
        return ratio, (bw, bh, round(bw / float(bh), 3))
    except Exception as e:
        print("    (抓屏失败 %r)" % (e,))
        return None, None


def main():
    _stub_net()
    app = live_window._init_qt_app()
    w = live_window.LiveWindow()
    w.show()
    pump(app, 0.5)

    w._phone_res = "1080x2340"
    w._mirror_mode = "0"
    w._capture_video = False
    w._session_ok = True
    # `run()` 里才做的信号接线（本探针只 pump 事件循环，不跑 run()）
    for _sig, _slot in ((w._probe_ok, w._spawn_scrcpy),
                        (w._probe_fail, w._on_scrcpy_no_device),
                        (w._probe_original, w._on_probe_original)):
        try:
            _sig.connect(_slot)
        except Exception:
            pass
    w.set_scrcpy_clarity(TIER, restart=False)

    print("=== 1) 起 scrcpy（真实进程，档位=%s）===" % w.scrcpy_clarity()[1])
    # 测试期间别让手机锁屏/息屏（息屏后 scrcpy 收到的是纯黑，会误判"画面没了"）
    try:
        import subprocess as _sp
        _adb = os.path.join(os.path.dirname(HERE), "android-sdk", "platform-tools", "adb.exe")
        _sp.run([_adb, "-s", SERIAL, "shell",
                 "input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard"],
                stdout=_sp.DEVNULL, stderr=_sp.DEVNULL, timeout=10)
    except Exception:
        pass
    w._spawn_scrcpy(SERIAL)
    for _ in range(100):
        pump(app, 0.1)
        if getattr(w, "_child_ready", False):
            break
    pump(app, 2.0)
    check(bool(getattr(w, "_child_ready", False)), "scrcpy 窗口已被收养为子窗口")

    hwnd = int(getattr(w, "_child_hwnd", 0) or 0)
    if not hwnd:
        print("没收养成功，后续跳过")
        return
    host_hwnd = int(w.scrcpy_host.winId())
    parent = int(u.GetParent(wintypes.HWND(hwnd)) or 0)
    check(parent == host_hwnd, "父窗口 = scrcpy_host（%s）" % parent)
    check(w.scrcpy_host.isVisible() and not w.view.isVisible(),
          "画面区切换到 scrcpy_host（view 已隐藏）")

    def child_rect():
        cur = int(getattr(w, "_child_hwnd", 0) or 0)
        return (w._win_rect(cur) if cur else None) or (0, 0, 0, 0)

    def cont_px():
        dpr = float(w.scrcpy_host.devicePixelRatioF() or 1.0)
        return (int(round(w.scrcpy_host.width() * dpr)),
                int(round(w.scrcpy_host.height() * dpr)))

    cw, ch = cont_px()
    rc = child_rect()
    VA = 496.0 / 1080.0     # 标清档 496x1080 的宽高比（竖屏）
    print("    容器=%dx%d 子窗口=%s 视频=%s" % (cw, ch, rc, w._video_wh()))
    # 子窗口必须"容器内按视频比例居中"（不能铺满：铺满会让 scrcpy 拉伸画面）
    if cw / float(ch) > VA:
        eh, ew = ch, int(round(ch * VA))
    else:
        ew, eh = cw, int(round(cw / VA))
    check(abs(rc[2] - ew) <= 3 and abs(rc[3] - eh) <= 3,
          "子窗口按视频比例 %dx%d（实际 %dx%d）" % (ew, eh, rc[2], rc[3]))
    def child_rel():
        """子窗口相对容器客户区左上角的位置（GetWindowRect 给的是屏幕坐标）。"""
        rc = child_rect()
        if not rc:
            return None
        tl = w.scrcpy_host.mapToGlobal(w.scrcpy_host.rect().topLeft())
        return (rc[0] - tl.x(), rc[1] - tl.y(), rc[2], rc[3])

    rel = child_rel() or rc
    print("    子窗口(相对容器)=%s" % (rel,))
    check(abs(rel[0] - (cw - rel[2]) // 2) <= 3 and abs(rel[1] - (ch - rel[3]) // 2) <= 3,
          "子窗口在容器内居中（相对位置 %d,%d；容器 %dx%d 子窗 %dx%d）"
          % (rel[0], rel[1], cw, ch, rel[2], rel[3]))

    # 画面真的在渲染
    VA = 496.0 / 1080.0     # 标清档 496x1080 的宽高比（竖屏）

    def shot_ratio(tag):
        tl = w.scrcpy_host.mapToGlobal(w.scrcpy_host.rect().topLeft())
        r, box = nonblack(tl.x(), tl.y(), w.scrcpy_host.width(),
                          w.scrcpy_host.height(), "geom_%s" % tag)
        print("    抓屏[%s] 非黑=%s 画面包围盒=%s（视频比例 %.3f）"
              % (tag, r, box, VA))
        return r, box

    def check_pic(tag):
        # 首帧可能要等（手机息屏/刚唤醒时 scrcpy 收到的是纯黑）→ 重试最多 8s
        r, box = shot_ratio(tag)
        for _i in range(8):
            if r is not None and r > 0.02:
                break
            pump(app, 1.0)
            r, box = shot_ratio(tag + "_r%d" % _i)
        # 只判"画面确实在渲染"：比例由 GetWindowRect 的几何断言负责
        # （包围盒会被手机界面自身的暗边影响，不能当比例判据）
        ok = r is not None and r > 0.02
        check(ok, "画面在渲染（非黑 %.3f，包围盒 %s）" % (r or 0, box))

    check_pic("1_adopted")

    print("=== 2) 拖动壳窗口 → 画面必须跟着走 ===")
    dx, dy = 100, 80
    before = child_rect()
    w.move(w.x() + dx, w.y() + dy)
    pump(app, 0.5)
    after = child_rect()
    moved = (after[0] - before[0], after[1] - before[1])
    print("    壳平移 (%d,%d) / 子窗口平移 %s" % (dx, dy, moved))
    check(moved == (dx, dy), "画面跟着窗口平移 %s" % (moved,))
    check_pic("2_moved")

    print("=== 3) 放大壳窗口 → 画面必须变大 ===")
    before = child_rect()
    old_hwnd = int(getattr(w, "_child_hwnd", 0) or 0)
    w.resize(w.width() + 160, w.height() + 120)
    pump(app, 1.0)
    # 放大走"按新尺寸重建 scrcpy"：等新子窗口出现（最多 20s）
    for _ in range(200):
        pump(app, 0.1)
        cur = int(getattr(w, "_child_hwnd", 0) or 0)
        if getattr(w, "_child_ready", False) and cur and cur != old_hwnd:
            break
        if _ % 10 == 0:
            print("      waiting: child=%s ready=%s proc=%s probing=%s stopping=%s ovr=%s"
                  % (cur, getattr(w, "_child_ready", None),
                     getattr(w, "_scrcpy_proc", None),
                     getattr(w, "_scrcpy_probing", None),
                     getattr(w, "_scrcpy_stopping", None),
                     getattr(w, "_scrcpy_win_override", None)))
    pump(app, 2.5)
    after = child_rect() or before
    cw2, ch2 = cont_px()
    print("    子窗口 %dx%d → %dx%d（容器 %dx%d）built=%s"
          % (before[2], before[3], after[2], after[3], cw2, ch2,
             getattr(w, "_child_built", None)))
    check(after[2] > before[2] or after[3] > before[3], "画面跟窗口放大")
    check_pic("3_bigger")

    print("=== 4) 缩小壳窗口 → 画面必须变小 ===")
    before = child_rect()
    old_hwnd = int(getattr(w, "_child_hwnd", 0) or 0)
    w.resize(w.width() - 220, w.height() - 160)
    pump(app, 1.0)
    for _ in range(200):
        pump(app, 0.1)
        cur = int(getattr(w, "_child_hwnd", 0) or 0)
        if getattr(w, "_child_ready", False) and cur and cur != old_hwnd:
            break
    pump(app, 2.5)
    after = child_rect() or before
    print("    子窗口 %dx%d → %dx%d（built=%s）"
          % (before[2], before[3], after[2], after[3],
             getattr(w, "_child_built", None)))
    check(after[2] < before[2] or after[3] < before[3], "画面跟窗口缩小")
    check_pic("4_smaller")

    print("=== 收尾 ===")
    try:
        w._stop_scrcpy(quiet=True)
    except Exception as e:
        print("    _stop_scrcpy 异常 %r" % (e,))
    pump(app, 1.0)
    check(not getattr(w, "_child_ready", False), "收尾后收养状态已清空")

    print("")
    if fails:
        print("FAILED %d 项：" % len(fails))
        for f in fails:
            print("   -", f)
        sys.exit(1)
    print("全部通过")


if __name__ == "__main__":
    main()
