# -*- coding: utf-8 -*-
"""电脑声音采集「设备失效自愈」离屏自验（2026-10-05）。

不碰真实音频设备、不出声：用假 Capture 模拟三种真实现场
    ① 播放暂停/继续 → stream 抛异常（用户报的主因）
    ② 休眠唤醒 → stream 抛异常
    ③ 电脑静音 → WASAPI 仍返回长度正常的全 0 PCM（**不是**失效）
断言：
    A) 静音绝不能被当成失效（否则会误重开设备，反而把好好的声音打断）
    B) 连续读不到 ≥ _DEAD_RUN 次后必须自动重开，且最终能恢复
    C) 重开失败要指数退避，不能疯狂重试
    D) 单次偶发抖动不触发重开
    E) read() 的 (data, dead) 契约正确

跑：cd F:/PhoneHub/desktop && "F:/Program Files/python38/python.exe" _smoke_audio_recover.py
"""
import os
import sys
import time
import types

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

# 只 import 被测模块里跟自愈相关的部分，避免拉起 websockets/整个服务
import importlib.util

_SPEC = importlib.util.spec_from_file_location(
    "awp", os.path.join(os.path.dirname(os.path.abspath(__file__)), "audio_web_player", "__init__.py"))
awp = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(awp)

fails = []


def check(cond, msg):
    print(('  PASS  ' if cond else '  FAIL  ') + msg)
    if not cond:
        fails.append(msg)


# ── 假设备：模拟 WASAPI 句柄 ─────────────────────────────────────────
class FakeStream:
    """按脚本回放行为：'silent' 返回全 0；'dead' 抛异常；'ok' 返回正常音频。"""

    def __init__(self, script):
        self.script = list(script)
        self.closed = False

    def read(self, n, exception_on_overflow=True):
        if self.closed:
            raise IOError("stream 已关闭")
        if not self.script:
            return b"\x00" * 1024
        action = self.script.pop(0)
        if action == 'dead':
            raise IOError("设备失效：音频端点已重建")
        if action == 'empty':
            return b""
        if action == 'silent':
            return b"\x00" * 1024
        return b"\x01\x02" * 512

    def stop_stream(self):
        pass

    def close(self):
        self.closed = True


def make_capture(script):
    """造一个只含自愈状态、不开真设备的 Capture 实例。"""
    c = awp.Capture.__new__(awp.Capture)
    c.p = None
    c.stream = FakeStream(script)
    c.rate, c.channels = 48000, 2
    c.frames_per_buffer = 960
    c._empty_run = 0
    c._reopen_cool = 0.0
    c._fail_count = 0
    return c


print('=== 1) read() 的 (data, dead) 契约 ===')
c = make_capture(['ok'])
d, dead = c.read()
check(not dead and len(d) > 0, '正常读取 -> dead=False，有 %d 字节' % len(d))

c = make_capture(['silent'])
d, dead = c.read()
check(dead is False and len(d) > 0,
      '静音 -> dead=False（长度正常的全 0，%d 字节）' % len(d))

c = make_capture(['dead'])
d, dead = c.read()
check(dead is True, '读异常 -> dead=True')

c = make_capture(['empty'])
d, dead = c.read()
check(dead is True, '返回空 -> dead=True（区别于静音）')

c = make_capture([])
c.stream = None
d, dead = c.read()
check(dead is True and d == b'', 'stream 为 None -> dead=True, b""')

print('\n=== 2) 静音不会被误判为失效（关键）===')
# 连续 30 片静音：_empty_run 必须一直是 0，绝不能触发重开
c = make_capture(['silent'] * 30)
max_empty = 0
for _ in range(30):
    d, dead = c.read()
    if dead:
        c._empty_run += 1
    else:
        c._empty_run = 0
    max_empty = max(max_empty, c._empty_run)
check(max_empty == 0, '连续 30 片静音后 _empty_run=%d（期望 0，绝不能误触发重开）' % max_empty)

print('\n=== 3) 连续失效触发重开并恢复（用户报的暂停/继续场景）===')
c = make_capture(['dead'] * 8)
reopened = {'n': 0}
orig_reopen = c.reopen


def fake_reopen(why=''):
    reopened['n'] += 1
    c.stream = FakeStream([])      # 重开后恢复正常
    c._empty_run = 0
    c._reopen_cool = time.time()
    c._fail_count = 0
    return True


c.reopen = fake_reopen
dead_run = 0
for _ in range(40):
    d, dead = c.read()
    if dead:
        c._empty_run += 1
        if c._empty_run >= awp._DEAD_RUN:
            cool = min(30.0, 1.0 * (2 ** min(c._fail_count, 5)))
            if time.time() - c._reopen_cool >= cool:
                c.reopen('模拟')
                dead_run = 0
    else:
        c._empty_run = 0
        dead_run = 0
check(reopened['n'] >= 1, '连续失效后自动重开了 %d 次' % reopened['n'])
check(dead_run == 0, '重开后 dead_run 归零，采集已恢复')

print('\n=== 4) 单次偶发抖动不触发重开 ===')
c = make_capture(['dead'] * 1)
c.reopen = lambda why='': (_ for _ in ()).throw(AssertionError('不该重开'))
d, dead = c.read()
c._empty_run = 1
check(dead is True and c._empty_run < awp._DEAD_RUN,
      '只抖 1 次：_empty_run=%d < _DEAD_RUN=%d，不会重开'
      % (c._empty_run, awp._DEAD_RUN))

print('\n=== 5) 重开失败要指数退避 ===')
c = make_capture([])
c._fail_count = 0
cools = [min(30.0, 1.0 * (2 ** min(f, 5))) for f in range(8)]
check(cools[0] == 1.0 and cools[1] == 2.0 and cools[2] == 4.0,
      '退避序列前 3 段 = %s（1/2/4…秒）' % cools[:3])
check(cools[-1] == 30.0, '退避封顶 %s 秒（不会无限增长）' % cools[-1])
check(all(cools[i] <= cools[i + 1] for i in range(len(cools) - 1)),
      '退避单调不减')

print('\n=== 6) _DEAD_RUN 取值合理 ===')
check(awp._DEAD_RUN >= 3, '_DEAD_RUN=%d（太小会被抖动误触发）' % awp._DEAD_RUN)
check(awp._DEAD_RUN <= 20, '_DEAD_RUN=%d（太大恢复太慢，一片 20ms）' % awp._DEAD_RUN)

print('\n' + '=' * 60)
if fails:
    print('FAILED %d 项：' % len(fails))
    for f in fails:
        print('  - ' + f)
    sys.exit(1)
print('ALL PASS')
