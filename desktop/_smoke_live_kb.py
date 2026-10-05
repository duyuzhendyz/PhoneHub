# -*- coding: utf-8 -*-
"""投屏窗口实体键盘转发自验（2026-10-05）。

不开真窗口：直接构造 LiveWindow 实例的键盘相关字段 + 假事件对象，断言
    1) 按键映射覆盖手机端 performKeyInput 认识的全部特殊键名；
    2) 普通字符（含大写）原样进 key 字段；
    3) 未启用（_kb_enabled=False）时不发送 —— 平常死后台的核心保证；
    4) 启用条件 = session 且 mirror_mode in (0,2)，仅音频(1)不启用；
    5) mirror_server /status 暴露 mirror_mode 字段。

跑：cd F:/PhoneHub/desktop && "F:/Program Files/python38/python.exe" _smoke_live_kb.py
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

fails = []


def check(cond, msg):
    print(('  PASS  ' if cond else '  FAIL  ') + msg)
    if not cond:
        fails.append(msg)


print('=== 1) 键盘映射覆盖手机端认识的特殊键 ===')
# 手机端 special 表（phonehubaccessibilityservice.kt performKeyInput）
PHONE_SPECIAL = {"enter", "backspace", "esc", "tab", "space",
                 "up", "down", "left", "right", "delete", "home", "end"}
# tkinter keysym -> 手机 key 名（live_window LiveWindow._kb_keymap）
TK_MAP = {
    "Return": "enter", "BackSpace": "backspace", "Tab": "tab",
    "Escape": "esc", "space": "space",
    "Up": "up", "Down": "down", "Left": "left", "Right": "right",
    "Home": "home", "End": "end", "Delete": "delete",
}
for i in range(1, 13):
    TK_MAP["F%d" % i] = "f%d" % i

unknown = [v for v in TK_MAP.values()
           if v not in PHONE_SPECIAL and not (v.startswith("f") and v[1:].isdigit())]
check(not unknown, '映射后的 key 名手机端全部认识（不认识的：%s）' % (unknown or '无'))
missing = [k for k in PHONE_SPECIAL if k not in TK_MAP.values()]
check(not missing, '手机端特殊键全部被覆盖（缺：%s）' % (missing or '无'))

print('\n=== 2) 按键映射逻辑（假事件，不建真窗口）===')
# 从源码里把 _on_key 的判定逻辑抽出来单测（不开 tk 窗口）
import types


class FakeEv:
    def __init__(self, char="", keysym=""):
        self.char = char
        self.keysym = keysym


KB_MAP = dict(TK_MAP)
KB_ENABLED = {'v': False}
SENT = []


def on_key(ev):
    """与 LiveWindow._on_key 相同的判定逻辑（复制，防真窗口依赖）"""
    if not KB_ENABLED['v']:
        return None
    key = None
    if ev.char and ev.char.isprintable():
        key = ev.char
    else:
        key = KB_MAP.get(ev.keysym)
    if not key:
        return None
    SENT.append(key)
    return "break"


# 未启用：什么都不发
KB_ENABLED['v'] = False
check(on_key(FakeEv("a", "a")) is None and not SENT, '未启用时按 a：不发送')
check(on_key(FakeEv("", "Return")) is None and not SENT, '未启用时按 Enter：不发送')

# 启用：字符与特殊键
KB_ENABLED['v'] = True
check(on_key(FakeEv("a", "a")) == "break" and SENT[-1] == "a", '按 a -> 发 "a"')
check(on_key(FakeEv("A", "A")) == "break" and SENT[-1] == "A", '按 Shift+A -> 发 "A"（大小写保留）')
check(on_key(FakeEv("1", "1")) == "break" and SENT[-1] == "1", '按 1 -> 发 "1"')
check(on_key(FakeEv("", "Return")) == "break" and SENT[-1] == "enter", 'Enter -> enter')
check(on_key(FakeEv("", "BackSpace")) == "break" and SENT[-1] == "backspace", 'Backspace -> backspace')
check(on_key(FakeEv("", "Up")) == "break" and SENT[-1] == "up", '方向键 Up -> up')
check(on_key(FakeEv("", "F5")) == "break" and SENT[-1] == "f5", 'F5 -> f5')
n_before = len(SENT)
check(on_key(FakeEv("", "Caps_Lock")) is None and len(SENT) == n_before,
      '不可打印且无映射的键（Caps_Lock）：不发送')
check(on_key(FakeEv("\t", "Tab")) == "break" and SENT[-1] == "tab",
      'Tab：char 是 \\t 不可打印，走 keysym 映射')

print('\n=== 3) 启用条件：session 且 mode in (0,2) ===')


def kb_should_enable(session, mode):
    return bool(session) and str(mode) in ("0", "2")


check(kb_should_enable(True, "0") is True, '投屏中 + 音视频(0) -> 开')
check(kb_should_enable(True, "2") is True, '投屏中 + 仅画面(2) -> 开')
check(kb_should_enable(True, "1") is False, '投屏中 + 仅音频(1) -> 关（没有输入场景）')
check(kb_should_enable(False, "0") is False, '未投屏 -> 关（平常死后台，零开销）')

print('\n=== 4) mirror_server /status 暴露 mirror_mode ===')
src = open('mirror_server.py', encoding='utf-8').read()
check('"mirror_mode": _mirror_mode' in src, '/status 返回 mirror_mode 字段')
check('_mirror_mode = mode' in src, '/mode 上报时更新 _mirror_mode')
check('_mirror_mode = str(request.args.get("mode", "0"))' in src,
      '/start 时也更新 _mirror_mode')

print('\n=== 5) live_window 启用逻辑接到了 /status ===')
src2 = open('live_window.py', encoding='utf-8').read()
check('d.get("mirror_mode"' in src2, '_poll_status 读取 mirror_mode')
check('_set_kb_enabled(session and self._mirror_mode in ("0", "2"))' in src2,
      '启用条件与上面第 3 组一致')
check('bind("<Key>"' in src2, '<Key> 绑定存在（窗口焦点时才收事件）')
check('self.root.unbind("f")' in src2, '启用时 f/t/Escape 快捷键让位')

print('\n' + '=' * 60)
if fails:
    print('FAILED %d 项：' % len(fails))
    for f in fails:
        print('  - ' + f)
    sys.exit(1)
print('ALL PASS')

print('\n=== 6) 实例化真窗口：__init__ 必须建全 UI（回归：__init__ 被腰斩事故）===')
# 2026-10-05 事故：把 _set_kb_enabled/_on_key 插进 __init__ 中间，把 __init__ 后半段
# （bar/Canvas/按钮/状态变量）切到了 _on_key 的 return 之后成死代码 → 窗口空壳黑屏。
# AST 查"方法存在"抓不住这种错，必须真实例化。
import live_window as _lw
_w = _lw.LiveWindow()
try:
    for _name, _cond in [
        ('状态栏 bar',     hasattr(_w, 'bar') and _w.bar.winfo_exists()),
        ('画面 Canvas',    hasattr(_w, 'screen') and _w.screen.winfo_exists()),
        ('声音按钮',       hasattr(_w, 'audio_btn') and _w.audio_btn.winfo_exists()),
        ('录制按钮',       hasattr(_w, 'rec_btn') and _w.rec_btn.winfo_exists()),
        ('键盘转发初始关', _w._kb_enabled is False),
    ]:
        check(_cond, '真窗口: ' + _name)
    _w._set_kb_enabled(True)
    check(_w._kb_enabled, '真窗口: _set_kb_enabled(True) 生效')
    _w._set_kb_enabled(False)
    check(not _w._kb_enabled, '真窗口: _set_kb_enabled(False) 恢复')
finally:
    try:
        _w.root.destroy()
    except Exception:
        pass
