# -*- coding: utf-8 -*-
"""mirror_server 流控/自救逻辑的离线自测（不需要 GUI、不需要真手机、不需要 ffmpeg）。

做法：直接 import mirror_server，把它外部依赖用桩替换掉，然后用 Flask 的
test_client() 真打 `/upload` 端点 —— 走的是**真实的路由/鉴权/头处理**，
只把"喂 ffmpeg"和"起后台线程"换成桩。

覆盖：
  1. 流纪元（X-Gen）：首个纪元要求 IDR；旧纪元的在途批次被丢弃且不报错
  2. 批次序号（X-Seq）：跳变 → 要求 IDR
  3. 积压水位（X-Queued-Bytes / X-Receiver-Age-Ms）：真按喂进去的字节数涨/清
  4. 解码断供（age ≥ 400ms）→ 要求 IDR
  5. /status 暴露 xfer 诊断块

跑法（必须用装了 flask/opencv 的那个 3.8）：
  "F:\\Program Files\\python38\\python.exe" F:\\refactor_work\\test_mirror_flow.py
"""
import os
import sys
import time

sys.path.insert(0, r"F:\PhoneHub\desktop")
os.environ.setdefault("PHONEHUB_MIRROR_PORT", "5423")

import mirror_server as M   # noqa: E402

TOKEN = "selftest-token"
M.get_secret_token = lambda: TOKEN          # 固定 token，避免读 settings.json
M._ensure_threads = lambda: None            # 不起后台线程
M._ensure_rec_h264_worker = lambda: None
M._drain_remote_cmds = lambda: []
# 自研链路开关：让 /upload 不要走 204 丢弃分支
M.SCRCPY_ONLY = False
M._selfbuilt_video = True
M._capture_video = True
M._chain_probe_reset = lambda: None
M._note_video_frame_arrival = lambda: True
# 别让自测自动弹出「手机屏幕」窗口（_note_client 会触发）
M._open_live_window = lambda *a, **k: None

pushed = {"bytes": 0}


def stub_push(data):
    """替代真 ffmpeg：只记积压（这正是我们要验的账本逻辑）。"""
    pushed["bytes"] += len(data)
    M._flow_note_push(len(data))
    return True, []


M._h264_push = stub_push

app = M.app
app.testing = True
client = app.test_client()
HDR = {"Authorization": f"Bearer {TOKEN}"}

FAILS = []


def check(name, cond, extra=""):
    if cond:
        print(f"  PASS  {name}")
    else:
        print(f"  FAIL  {name}  {extra}")
        FAILS.append(name)


def upload(gen=None, seq=None, body=b"\x00\x00\x00\x01payload", extra_headers=None):
    h = dict(HDR)
    h["X-H264"] = "1"
    h["Content-Type"] = "application/x-ph-h264"
    h["X-Frame-W"] = "540"
    h["X-Frame-H"] = "1168"
    h["X-Key"] = "1"
    if gen is not None:
        h["X-Gen"] = str(gen)
    if seq is not None:
        h["X-Seq"] = str(seq)
    if extra_headers:
        h.update(extra_headers)
    return client.post("/upload", data=body, headers=h)


def reset_flow():
    """把流控状态清成初始值（每个用例之间用，避免限流/纪元互相污染）。"""
    M._phone_gen = -1
    M._phone_seq = -1
    M._h264_inflight_bytes = 0
    M._h264_last_decode_ts = 0.0
    M._h264_need_key = False
    M._h264_need_key_ts = 0.0
    M._ts_min_offset_ms = None
    M._ts_last_offset_ms = None


print("=" * 72)
print("① 流纪元 X-Gen")
reset_flow()
r = upload(gen=1, seq=1)
check("首个纪元返回 200", r.status_code == 200, r.status_code)
check("首个纪元要求 IDR（X-Need-Key: 1）", r.headers.get("X-Need-Key") == "1",
      r.headers.get("X-Need-Key"))
check("响应体带 gen", r.get_json().get("gen") == 1, r.get_json())

# 纪元不变 + 序号连续 → 不该再要 IDR（上一响应已消费掉标志）
r = upload(gen=1, seq=2)
check("纪元不变/序号连续 → 不要求 IDR", r.headers.get("X-Need-Key") == "0",
      r.headers.get("X-Need-Key"))

# 旧纪元的在途批次（gen 比当前小）→ 丢弃但不报错
r = upload(gen=0, seq=1)
check("旧纪元批次返回 200（不当失败）", r.status_code == 200, r.status_code)
check("旧纪元批次标记 dropped=stale_gen",
      (r.get_json() or {}).get("dropped") == "stale_gen", r.get_json())

print("② 批次序号跳变 X-Seq → 要求 IDR")
M._h264_need_key_ts = 0.0          # 清限流，让下一次请求能置位
r = upload(gen=1, seq=9)            # 上一个是 2，跳到 9 = 有批次没到
check("序号跳变要求 IDR", r.headers.get("X-Need-Key") == "1",
      r.headers.get("X-Need-Key"))

print("③ 积压水位 X-Queued-Bytes / X-Receiver-Age-Ms")
reset_flow()
M._flow_mark_decoded()              # 模拟刚解出过一帧（age 归零）
M._h264_need_key_ts = 0.0
r = upload(gen=1, seq=1, body=b"x" * 300_000)
q1 = int(r.headers.get("X-Queued-Bytes", -1))
check("积压按写入字节数增长（≈300KB）", 290_000 <= q1 <= 310_000, q1)
r = upload(gen=1, seq=2, body=b"x" * 300_000)
q2 = int(r.headers.get("X-Queued-Bytes", -1))
check("第二批复用累积（≈600KB）", 590_000 <= q2 <= 610_000, q2)
M._flow_mark_decoded()              # 解出一帧 → 积压清零
r = upload(gen=1, seq=3, body=b"z" * 1000)
q3 = int(r.headers.get("X-Queued-Bytes", -1))
check("解出帧后积压清零（只余新写入的 1KB）", q3 <= 2000, q3)

print("④ 解码断供 → 要求 IDR")
reset_flow()
M._flow_mark_decoded()
M._h264_need_key_ts = 0.0
M._h264_last_decode_ts = time.monotonic() - 0.5      # 伪造 500ms 没解出帧
M._h264_inflight_bytes = 100_000                      # 还在喂数据
r = upload(gen=1, seq=1, body=b"x" * 1000)
age = int(r.headers.get("X-Receiver-Age-Ms", -1))
check("age 如实上报（≥400ms）", age >= 400, age)
check("解码断供要求 IDR", r.headers.get("X-Need-Key") == "1",
      r.headers.get("X-Need-Key"))

print("⑤ 单向延迟估计（X-Ts-Us，最小偏移法）")
reset_flow()
phone_us = int(time.monotonic() * 1_000_000)
r = upload(gen=1, seq=1, extra_headers={"X-Ts-Us": str(phone_us)})
st = client.get("/status", headers=HDR).get_json()
xf = (st or {}).get("xfer") or {}
check("/status 有 xfer 块", bool(xf), st.keys())
check("xfer.one_way_ms 已建立且接近 0（同机自测）",
      xf.get("one_way_ms") is not None and xf.get("one_way_ms") < 500, xf.get("one_way_ms"))
check("xfer.gen 跟随手机端", xf.get("gen") == 1, xf.get("gen"))
check("xfer 暴露 seq_gaps 计数", "seq_gaps" in xf and xf["seq_gaps"] >= 1, xf.get("seq_gaps"))
check("xfer 暴露 stale_gen 计数", xf.get("stale_gen", 0) >= 1, xf.get("stale_gen"))

print("⑥ 老客户端兼容（不带 X-Gen/X-Seq）")
reset_flow()
r = upload()                        # 一个头都不带
check("老 APK 不带新头仍返回 200", r.status_code == 200, r.status_code)
check("老 APK 不影响纪元（仍为 -1）", M._phone_gen == -1, M._phone_gen)

print("=" * 72)
if FAILS:
    print(f"❌ {len(FAILS)} 项失败：{FAILS}")
    sys.exit(1)
print("✅ 全部通过")
