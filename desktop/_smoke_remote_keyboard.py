# -*- coding: utf-8 -*-
"""遥控页键盘输入离屏自验（2026-10-05）。

不弹窗：离屏建 RemoteControlPage（manager 用假对象），断言
    1) 功能键点击发出的 JSON 字段与手机端 connectionmanager.kt "key" 分支的解析
       逐字段对齐（key=字符串、mods=数组）；
    2) FUNCTION_KEYS 里的每个 key 名都在手机端 special 表 / F1-F12 范围内
       （发错名字手机端会静默丢弃，只打日志「无法识别的输入」）；
    3) 未连接时发送被拦截（不调 send_action）；
    4) 文本框发送走 "key" 字段、mods 为空数组。

跑：cd F:/PhoneHub/desktop && py -3 _smoke_remote_keyboard.py
"""
import os
import sys
import json

os.environ.setdefault('QT_QPA_PLATFORM', 'offscreen')
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from PyQt5.QtWidgets import QApplication
app = QApplication.instance() or QApplication([])

from pages.remote_control import RemoteControlPage, FUNCTION_KEYS

fails = []


def check(cond, msg):
    print(('  PASS  ' if cond else '  FAIL  ') + msg)
    if not cond:
        fails.append(msg)


# ── 手机端能识别的 key 名（phonehubaccessibilityservice.kt performKeyInput）──
PHONE_SPECIAL = {
    "enter", "backspace", "esc", "tab", "space",
    "up", "down", "left", "right", "delete", "home", "end",
}
PHONE_F_KEYS = {"f%d" % i for i in range(1, 13)}


class FakeManager:
    def __init__(self):
        self.phone_connected = True
        self.sent = []

    def send_command(self, cmd, extra=None):
        self.sent.append(("cmd:" + cmd, dict(extra or {})))

    def send_action(self, action, extra=None):
        self.sent.append((action, dict(extra or {})))


print('=== 1) FUNCTION_KEYS 的 key 名手机端都认识 ===')
bad = [k for _, k, _ in FUNCTION_KEYS
       if k not in PHONE_SPECIAL and k not in PHONE_F_KEYS]
check(not bad, '全部 key 名可被手机端识别（不认识的：%s）' % (bad or '无'))

print('\n=== 2) 点功能键 → send_action("key", {key, mods}) ===')
m = FakeManager()
page = RemoteControlPage(m)
# 逐个触发按钮（按钮回调闭包里绑定了 key）
from ui.compat import PushButton
btns = page._key_buttons
check(len(btns) == len(FUNCTION_KEYS), '按钮数量 %d = FUNCTION_KEYS %d'
      % (len(btns), len(FUNCTION_KEYS)))
m.sent.clear()
for btn, (label, key, _s) in zip(btns, FUNCTION_KEYS):
    btn.click()
    ok = (len(m.sent) == 1 and m.sent[0][0] == "cmd:key"
          and m.sent[0][1].get("key") == key and m.sent[0][1].get("mods") == [])
    if not ok:
        check(False, '点 %s（%s）发出 %s' % (label, key, m.sent))
        break
    m.sent.clear()
else:
    check(True, '12 个功能键全部按预期发出 key/mods 字段')

print('\n=== 3) 未连接时拦截发送 ===')
m.phone_connected = False
m.sent.clear()
page._send_key("enter")
check(len(m.sent) == 0, '未连接点功能键：不发出任何 action')
page.text_input.setText("hello")
page._send_text()
check(len(m.sent) == 0, '未连接发文本：不发出任何 action')

print('\n=== 4) 文本框整段发送（含中文）===')
m.phone_connected = True
m.sent.clear()
page.text_input.setText("你好 ABC")
page._send_text()
check(len(m.sent) == 1 and m.sent[0] == ("cmd:key", {"key": "你好 ABC", "mods": []}),
      '文本走 key 字段原样发出: %s' % (m.sent[0] if m.sent else '无',))
check(json.dumps(m.sent[0][1], ensure_ascii=False) is not None,
      'JSON 可序列化（中文不炸）')

print('\n=== 5) 空文本不发 ===')
m.sent.clear()
page.text_input.setText("")
page._send_text()
check(len(m.sent) == 0, '空文本：不发出')

print('\n=== 6) 主题刷新不炸 ===')
try:
    page.refresh_theme()
    check(True, 'refresh_theme() 正常')
except Exception as e:
    check(False, 'refresh_theme() 抛异常: %s' % e)

print('\n' + '=' * 60)
if fails:
    print('FAILED %d 项：' % len(fails))
    for f in fails:
        print('  - ' + f)
    sys.exit(1)
print('ALL PASS')
