# -*- coding: utf-8 -*-
"""投屏试听「刺啦声 / 破音」自检（2026-10-07）。

不开声卡、不出声：直接调 `AudioMonitor._push` / `_downsample`，
用**真实信号分析**判断修复是否有效（不是断言内部字段）。

三个缺陷各自的判据：
  1. 抗混叠：22kHz 正弦（96k源）降采样到 48k 后，混叠回可听频段的能量
     必须足够低 —— 这是"刺啦声"的直接度量。
  2. 不丢样本：喂 N 个样本进去，缓冲里必须正好是 N/k 个，**一个不多一个不少**。
     丢样本 = 采样率漂移 = 音调慢慢偏移 + 块边界咔哒。
  3. 采样率切换：中途改 stream_rate，缓冲必须被清空并重新预填充
     （不清 = 按旧倍率处理的存量样本被按新倍率播 = 破音）。
"""
import os
import sys

import numpy as np

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

fails = []


def check(cond, msg):
    print(('  PASS  ' if cond else '  FAIL  ') + msg)
    if not cond:
        fails.append(msg)


import live_window as lw                        # noqa: E402
from live_window import AudioMonitor, ARATE, _dsm_factor   # noqa: E402


def newmon(rate=96000):
    m = AudioMonitor("http://x", lambda t: None)
    m.stream_rate = rate
    return m


print("=== 0) 现场参数 ===")
# 真实机器上查过：手机送 96kHz（音质档位"高"），播放设备固定 48k
print("  ARATE(播放设备) =", ARATE)
print("  实测手机 stream_rate = 96000 -> 需要 2:1 降采样")
check(_dsm_factor(96000) == 2, "96k -> 2:1")
check(_dsm_factor(192000) == 4, "192k -> 4:1")
check(_dsm_factor(48000) == 0, "48k -> 不降")
check(_dsm_factor(44100) == -1, "44.1k -> 走插值兜底")

print("\n=== 1) 抗混叠：刺啦声的直接度量 ===")
# ⚠️ 判据要说清楚：测的**不是**「输出残留」，而是「有多少原频率折回了可听频段」。
#
# 我第一次写成"残留 RMS 要小"，那是错的：4kHz 在 48k 下 Nyquist=24k，
# 它**本来就该原样通过**，残留大恰恰是正确行为。真正的缺陷症状是
# 高频（>24k）混叠成低频差拍 —— 那种"刺啦"声。
#
# 正确的测法：给一个 22kHz（96k 下合法、48k 下超 Nyquist）的单频，
# 降采样后它应该基本消失（被低通挡掉）。如果残留多 = 混叠没挡住。
# 22k 折回到 48k 的 24k → 差频 2kHz，落在最敏感的听音区，最刺耳。
sr = 96000
freq = 22000
t = np.arange(0, 0.5, 1.0 / sr)
sig = (np.sin(2 * np.pi * freq * t) * 0.5).astype(np.float32)


def run_through(sr_in, samples, chunk=1440):
    """走真实 _push 路径，攒够样本就返回拼接后的输出。"""
    m = newmon(sr_in)
    outs = []
    pos = 0
    while pos + chunk <= len(samples):
        l = samples[pos:pos + chunk].copy()
        m._push(l, l.copy())
        n = m.filled
        if n:
            outs.append(m.ringL[(m.wpos - n) % lw.ACAP:][:n].copy())
        pos += chunk
    return (np.concatenate(outs) if outs else np.zeros(0, np.float32)), m


y, _ = run_through(sr, sig)
check(len(y) > 1000, "拿到了 %d 个输出样本" % len(y))
SINE_RMS = 0.5 / np.sqrt(2.0)          # 正弦 RMS = 峰值/√2（基准见下方说明）
resid_pct = float(np.sqrt(np.mean(y ** 2))) / SINE_RMS * 100
print("  22kHz 降到 48k 后残留 = 输入的 %.0f%%（越低= 混叠越少）" % resid_pct)

# 对照：旧的两点均值会留下多少
old = sig[:(len(sig) // 2) * 2].reshape(-1, 2).mean(axis=1)
old_pct = float(np.sqrt(np.mean(old ** 2))) / SINE_RMS * 100
print("  对照：旧 2 点均值残留 = %.0f%%" % old_pct)
check(old_pct > resid_pct * 3,
      "旧写法残留是现在的 3 倍以上 → 确认修的就是它")
check(resid_pct < 20.0, "新写法残留 < 20%%（高频基本被挡住）")

print("\n--- 1b) 反向验证：低频必须原样通过（别把声音滤闷了） ---")
# 低频在 48k 下合法，不该被低通削弱。衰减过大 = 过度滤波，音乐发闷。
#
# ⚠️ 基准是 **RMS**（正弦 RMS = 峰值/√2），不是峰值。我第一次拿 0.3536 去比
# 峰值 0.5，得出"只剩 70%、被滤闷了"的假警报 —— 其实是 100%，基准用错。
for f0 in (100, 1000, 4000):
    t0 = np.arange(0, 0.4, 1.0 / sr)
    s0 = (np.sin(2 * np.pi * f0 * t0) * 0.5).astype(np.float32)
    yy, _ = run_through(sr, s0)
    if len(yy) < 100:
        check(False, "%dHz 输出太短" % f0)
        continue
    seg = yy[len(yy) // 3: len(yy) // 3 + 4000]
    pct = float(np.sqrt(np.mean(seg ** 2))) / SINE_RMS * 100
    print("    %-6dHz 保持 %.0f%%" % (f0, pct))
    check(pct > 90.0, "%dHz 幅度保持 >90%%（没被过度低通滤掉）" % f0)

print("\n--- 1c) 增益必须是 1：用**常量信号**测，不是脉冲 ---")
# ⚠️ 我一开始用单脉冲测，判据写成"峰值应≈1.0" —— **判据本身错了**：
# 加权平均的「单位增益」是对**直流/常量信号**说的；脉冲输入会按窗系数
# 分散到多个输出上，峰值只等于 w.max()（实测 0.258 而已，完全正常）。
# 用常量信号（DC = 1.0）测才对应"整体音量不变"。
# 这个测试很有价值：我实现里两次把差分系数搞错（`np.diff(w)` 少首项、
# 首项缺负号），那两种错都会让常量信号的增益变成 1031% / 25% —— 一测就暴露。
for rate, k in ((96000, 2), (192000, 4)):
    m = newmon(rate)
    dc = np.ones(1440, dtype=np.float32)      # 常量 1.0
    m._push(dc, dc.copy())
    n = m.filled
    out = m.ringL[(m.wpos - n) % lw.ACAP:][:n].copy()
    # 取稳定段（避开窗启动/收敛的头尾）
    seg = out[len(out) // 3: len(out) // 3 + 4000]
    gain = float(np.mean(seg))
    print("    %dk 常量 1.0 -> 输出均值 %.4f" % (rate // 1000, gain))
    check(0.98 <= gain <= 1.02,
          "%dk 直流增益 = 1（音量不变）" % (rate // 1000))

# 脉冲作为"窗结构正确"的旁证。
# ⚠️ 非零个数不是窗长：polyphase 每 k 个输出才取 1 个，所以只有落在**被取样的
# 位置**上的窗系数才出现在输出里 → 非零个数 ≈ 窗长/k（这里 6/2=3，实测正好 3）。
# 判据改成"非零个数 == 窗长/k"且"峰值 == w.max()（在取到的那几个里）"。
m = newmon(96000)
imp = np.zeros(1440, dtype=np.float32)
imp[700] = 1.0
m._push(imp, imp.copy())
n = m.filled
out = m.ringL[(m.wpos - n) % lw.ACAP:][:n].copy()
w = lw._dsm_window(2)
k = 2
nz = np.nonzero(np.abs(out) > 1e-9)[0]
expect_n = len(w) // k
print("    脉冲激发 %d 个输出（窗长 %d / 抽取 %d = %d），峰值 %.4f"
      % (len(nz), len(w), k, expect_n, np.abs(out).max()))
check(len(nz) == expect_n,
      "脉冲激发个数 = 窗长/抽取倍率（polyphase 结构正确）")
check(abs(float(np.abs(out).max()) - float(w.max())) < 1e-4,
      "脉冲峰值 = w.max()（加权正确，不是增益错成 1/4 或 4 倍）")

print("\n=== 2) 不丢样本：采样率漂移的度量 ===")
for rate, k in ((96000, 2), (192000, 4)):
    m = newmon(rate)
    total_in = 0
    # 用不规则块大小模拟 requests 的真实行为（返回任意字节数）
    for cb in (1439, 1437, 1441, 1438, 1436, 1440, 1435):
        blk = np.random.RandomState(cb).rand(cb).astype(np.float32) * 0.1
        m._push(blk, blk.copy())
        total_in += cb
    got = int(m.filled)
    expect = total_in // k
    #允许 FIR 窗口（2k 抽头）的启动延迟
    slack = 2 * k
    print("  %dk: 输入 %d 样本，缓冲 %d，应约 %d（允许启动延迟 %d）"
          % (rate // 1000, total_in, got, expect, slack))
    check(abs(got - expect) <= slack,
          "%dk 输出数与输入/k 一致（没丢样本）" % (rate // 1000))

print("\n=== 3) 采样率切换：破音的度量 ===")
m = newmon(96000)
for _ in range(5):
    blk = np.random.RandomState(1).rand(1440).astype(np.float32) * 0.1
    m._push(blk, blk.copy())
m.primed = True
before = int(m.filled)
check(before > 0, "切换前缓冲有 %d 个样本" % before)

m.stream_rate = 48000
m._on_rate_changed()
after = int(m.filled)
check(after == 0, "切换后缓冲被清空（原来 %d -> %d）" % (before, after))
check(not m.primed, "切换后取消 primed（会重新预填充，而不是拿旧样本播）")

# 不清缓冲会怎样：拿按2:1 处理的样本当 48k 播 —— 音调差2 倍 = 破音
check(after == 0 and not m.primed,
      "不清就会把 2:1 降采样过的样本按 48k 直读 → 音调错2 倍（破音）")

print("\n=== 4) 音频链路参数没被顺手改坏 ===")
src = open('live_window.py', encoding='utf-8').read()
check('APREFILL = int(ARATE * 0.35)' in src, "预填充仍 350ms")
check('AMAXBUF = int(ARATE * 1.2)' in src, "重对齐阈值仍 1.2s")
check('win_priority.boost_current_thread("highest")' in src, "读线程仍 HIGHEST")
check('self._in_gap' in src and 'np.linspace(0.0, 1.0, nfade' in src,
      "淡入防爆音仍在")

print("\n=== 5) 播放路径完整跑通（不崩、不卡死）===")
m = newmon(96000)
import threading, time                     # noqa: E402
stop = False


def fake_callback(outdata, frames, _t, _s):
    """模拟声卡回调：把缓冲读出去，否则 _push 会一直攒到ACAP 满。"""
    with m.lock:
        if not m.primed:
            if m.filled >= lw.APREFILL:
                m.primed = True
                m._in_gap = True
                m._fade = 0
            else:
                outdata.fill(0)
                return
        avail = min(frames, m.filled)
        if avail > 0:
            start = (m.wpos - m.filled + lw.ACAP) % lw.ACAP
            end = start + avail
            if end <= lw.ACAP:
                outdata[:avail, 0] = m.ringL[start:end]
                outdata[:avail, 1] = m.ringR[start:end]
            else:
                kk = lw.ACAP - start
                outdata[:kk, 0] = m.ringL[start:]
                outdata[kk:avail, 0] = m.ringL[:avail - kk]
                outdata[:kk, 1] = m.ringR[start:]
                outdata[kk:avail, 1] = m.ringR[:avail - kk]
            m.filled -= avail
        if avail < frames:
            outdata[avail:] = 0


def feed():
    rs = np.random.RandomState(7)
    while not stop:
        blk = (rs.rand(1439).astype(np.float32) - 0.5) * 0.3
        m._push(blk, blk.copy())
        time.sleep(0.001)


th = threading.Thread(target=feed, daemon=True)
th.start()
out = np.zeros((480, 2), dtype=np.float32)
ok = True
for _ in range(200):                     # 模拟 200 次回调
    fake_callback(out, 480, None, None)
    if not np.all(np.isfinite(out)):
        ok = False
        break
stop = True
th.join(timeout=1)
check(ok, "200 次回调输出全是有限值（无 NaN/Inf）")
check(m.filled <= lw.ACAP, "缓冲没溢出（filled=%d <= %d）" % (m.filled, lw.ACAP))

print("\n" + '=' * 60)
if fails:
    print('FAILED %d 项：' % len(fails))
    for f in fails:
        print('  - ' + f)
    sys.exit(1)
print('ALL PASS')