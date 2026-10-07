# -*- coding: utf-8 -*-
"""投屏窗口（Qt 版）实体键盘转发 + 窗口结构自验。

不开真窗口画面、不需要 5423 服务与手机：Qt 窗口在**离屏**平台下也能建，
控件尺寸走的是同一套 layout 计算，够验证接线。

⚠️ `QT_QPA_PLATFORM=offscreen` 下**文字不渲染**（只剩图标/边框），所以这里
   一律断言「控件存在 / 尺寸有效 / 逻辑分支」，不断言像素（那是用户自己看的）。

跑：cd F:/PhoneHub/desktop && "F:/Program Files/python38/python.exe" _smoke_live_kb.py
"""
import os
import sys

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

fails = []


def check(cond, msg):
    print(('  PASS  ' if cond else '  FAIL  ') + msg)
    if not cond:
        fails.append(msg)


print('=== 1) 键盘映射覆盖手机端 performKeyInput 认识的全部特殊键 ===')
# 手机端 special 表（phonehubaccessibilityservice.kt performKeyInput）
PHONE_SPECIAL = {"enter", "backspace", "esc", "tab", "space",
                 "up", "down", "left", "right", "delete", "home", "end"}

from live_window import LiveWindow                        # noqa: E402
import live_window

KT = LiveWindow._KB_KEYMAP
KF = LiveWindow._KB_FKEYS
KB_MAP = dict(KT)
KB_MAP.update(KF)

unknown = [v for v in KB_MAP.values()
           if v not in PHONE_SPECIAL and not (v.startswith("f") and v[1:].isdigit())]
check(not unknown, '映射后的 key 名手机端全部认识（不认识的：%s）' % (unknown or '无'))
missing = [k for k in PHONE_SPECIAL if k not in KB_MAP.values()]
check(not missing, '手机端特殊键全部被覆盖（缺：%s）' % (missing or '无'))

print('\n=== 2) 实例化真窗口：__init__ 必须建全 UI ===')
# 2026-10-05 事故（tkinter 版）：把 _set_kb_enabled/_on_key 插进 __init__ 中间，
# 把 __init__ 后半段切成了永远执行不到的死代码 → 窗口空壳黑屏。
# 光查"方法存在"抓不住，必须真实例化。
#
# ⚠️ 必须先建 QApplication：Qt 版窗口是真 QWidget，没有 app 直接构造会崩
#    （PyQt 在 Qt 槽里抛异常 = abort，exit 127，什么日志都没有）。
_app = live_window._init_qt_app()
w = LiveWindow()
try:
    for name, cond in [
        ('状态栏 bar',       w.bar is not None),
        ('画面区 view',      w.view is not None),
        ('声音按钮',         w.audio_btn is not None),
        ('录制按钮',         w.rec_btn is not None),
        ('两点滑动按钮',     w.swipe_btn is not None),
        ('控制面板按钮',     w.ctrl_btn is not None),
        ('置顶按钮',         w.pin_btn is not None),
        ('键盘转发初始关',   w._kb_enabled is False),
        ('视图尺寸有效',     w.view.width() > 0 and w.view.height() > 0),
    ]:
        check(cond, '真窗口: ' + name)

    check(w.rec_btn.objectName() == 'liveRec', '录制按钮默认样式 liveRec')
    check(w.swipe_btn.objectName() == 'liveBtn', '滑动按钮默认样式 liveBtn')

    w._set_kb_enabled(True)
    check(w._kb_enabled, '_set_kb_enabled(True) 生效')
    w._set_kb_enabled(False)
    check(not w._kb_enabled, '_set_kb_enabled(False) 恢复')

    print('\n=== 3) 启用条件：session 且 mirror_mode in (0,2) ===')
    class _Resp:
        def __init__(self, d):
            self._d = d
        def json(self):
            return self._d

    cases = [
        ({'session': True, 'mirror_mode': '0'}, True, '投屏中 + 音视频(0) -> 开'),
        ({'session': True, 'mirror_mode': '2'}, True, '投屏中 + 仅画面(2) -> 开'),
        ({'session': True, 'mirror_mode': '1'}, False, '投屏中 + 仅音频(1) -> 关'),
        ({'session': False, 'mirror_mode': '0'}, False, '未投屏 -> 关（零开销）'),
    ]
    _lw = live_window
    for body, want, msg in cases:
        _lw.requests.get = lambda *a, **k: _Resp(body)
        w._kb_enabled = not want               # 强制翻转，才能看出变化
        w._poll_status()
        check(w._kb_enabled is want, msg)

    print('\n=== 4) 后台线程不碰控件：提示走信号 ===')
    # 子线程只能 emit，不能直接 setText —— 这是迁移到 Qt 后的硬纪律
    import inspect
    src = inspect.getsource(live_window.LiveWindow._apply_toast)
    check('self._toast =' in src, '_apply_toast 只写状态，不碰控件')
    check(inspect.getsource(live_window.LiveWindow._show_toast).count('setText') == 0,
          '_show_toast 不碰控件')
    check(hasattr(LiveWindow, 'toast_msg') and hasattr(LiveWindow, 'audio_msg'),
          'toast_msg / audio_msg 信号存在（子线程 → 主线程通道）')
    check('_restyle' not in inspect.getsource(live_window.LiveWindow._poll_status),
          '_poll_status 里没有 UI 操作')

    print('\n=== 5) 坐标换算 _norm ===')
    w.photo = None
    check(w._norm(10, 10) is None, '还没有画面时 _norm 返回 None')
    from PyQt5.QtGui import QPixmap
    pm = QPixmap(100, 200)
    pm.fill()
    w.view.set_pixmap(pm)
    # ⚠️ Qt 里 resize 只是"请求"，布局要跑一次事件循环才落到 widget 上；
    #    直接读 width()/height() 拿到的是旧值（离屏时尤其明显）。
    w.view.resize(300, 300)
    _app.processEvents()
    lw_, lh_ = w.view.width(), w.view.height()
    iw, ih = w.view.pix_size()
    cx, cy = (lw_ - iw) // 2, (lh_ - ih) // 2
    check(w._norm(cx + iw // 2, cy + ih // 2) is not None, '画面正中 → 有坐标')
    check(w._norm(0, 0) is None, '画面外左上角 → None')
    got = w._norm(cx + iw // 2, cy + ih // 2)
    check(abs(got[0] - 0.5) < 0.02 and abs(got[1] - 0.5) < 0.02,
          '正中算出来约 (0.5, 0.5)，实得 %s' % (str(tuple(round(v, 3) for v in got)),))

    print('\n=== 6) mirror_server 契约没被破坏 ===')
    msrc = open('mirror_server.py', encoding='utf-8').read()
    check('endswith("live_window.py")' in msrc, '孤儿窗口清理仍按 live_window.py 结尾匹配')
    check('env["PHONEHUB_MIRROR_TOKEN"]' in msrc, '令牌仍经环境变量递给子进程')
    check('env["PHONEHUB_MIRROR_PORT"]' in msrc, '端口仍经环境变量递给子进程')
    check('[exe, script, str(PORT)]' in msrc, '命令行第一个参数仍是端口')
    lsrc = open('live_window.py', encoding='utf-8').read()
    check('PHONEHUB_MIRROR_TOKEN' in lsrc, 'live_window 仍读 PHONEHUB_MIRROR_TOKEN')
    check('os.environ.get("PHONEHUB_MIRROR_PORT", "5423")' in lsrc,
          'live_window 仍读 PHONEHUB_MIRROR_PORT')
    check('import tkinter' not in lsrc and 'ImageTk' not in lsrc,
          'Tkinter / ImageTk 已彻底移除')

    print('\n=== 7) 音频链路没被顺手改掉 ===')
    check('APREFILL = int(ARATE * 0.35)' in lsrc, '预填充仍是 350ms')
    check('AMAXBUF = int(ARATE * 1.2)' in lsrc, '重对齐阈值仍是 1.2s')
    check('win_priority.boost_current_thread("highest")' in lsrc,
          '音频读线程仍提 HIGHEST 优先级')
    check('img.draft("RGB", (tw, th))' in lsrc, 'draft() 缩放策略保留')
finally:
    try:
        w.close()
    except Exception:
        pass

print('\n' + '=' * 60)
if fails:
    print('FAILED %d 项：' % len(fails))
    for f in fails:
        print('  - ' + f)
    sys.exit(1)
print('ALL PASS')