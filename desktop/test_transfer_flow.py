# -*- coding: utf-8 -*-
"""回归测试：文件传输的决策流（接收 / 发送 / 自动接收开关）。

**不需要手机** —— 用 Flask test_client 模拟手机发来的 `send_file_head`，
再断言电脑端到底"自动接收"还是"等用户点接收"，以及发送方向该不该弹角标。

覆盖：
  1. 「自动接收」开关的读写与落盘
  2. 关着 → 启动接收 + 发 file_receive_waiting + **不**自动 accept
  3. 开着 → 自动 accept + **不**发 waiting
  4. 一次性标记（文件管理页发起下载）不污染用户设置
  5. 发送方向：file_send_started 只在"用户主动发"时发（手机点名下载不发）

⚠️ 会临时改写 desktop/settings.json（测开关落盘），**测完原样还原**。

用法：
    "F:/Program Files/python38/python.exe" desktop/test_transfer_flow.py
"""
import io
import json
import os
import sys
import tempfile
import time

DESKTOP = sys.argv[1] if len(sys.argv) > 1 else os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, DESKTOP)
print("=== 测试目标: %s ===" % DESKTOP)

import connection_manager as cm  # noqa: E402

cm.ConnectionManager.start_server = lambda self: None
SETTINGS = os.path.join(DESKTOP, "settings.json")

fails = []


def check(name, cond, detail=""):
    print(("  [OK] " if cond else "  [FAIL] ") + name + (("  <- " + str(detail)) if detail else ""))
    if not cond:
        fails.append(name)


# 备份真实设置，最后还原（别把用户的配置改坏）
_orig_settings = None
if os.path.exists(SETTINGS):
    with io.open(SETTINGS, encoding="utf-8") as f:
        _orig_settings = f.read()

m = cm.ConnectionManager()
m.receive_dir = tempfile.mkdtemp(prefix="ph_recv_")
client = m.app.test_client()
TOKEN = "Bearer " + m.secret_token

started, waiting, accepted, sends = [], [], [], []
m.file_receive_started.connect(lambda n, s, i: started.append((n, s, i)))
m.file_receive_waiting.connect(lambda i, n, s: waiting.append((i, n, s)))
m.file_send_started.connect(lambda i, n, s: sends.append((i, n, s)))
m._real_send_file_accept = m.send_file_accept


def _fake_send_file_accept(fid, name=""):
    """既记下 accept 记录，又走**真实**逻辑（否则测不到 2026-10-20 修的
    「点接受后才启动接收」）。"""
    accepted.append((fid, name))
    return m._real_send_file_accept(fid, name)


m.send_file_accept = _fake_send_file_accept


def head(fid, name, size):
    """模拟手机发来一个 send_file_head。"""
    body = {"token": "x", "activate": "send", "source": "phone",
            "data": {"action": "send_file_head", "file_name": name,
                     "file_size": size, "file_id": fid}}
    return client.post("/api/cmd", json=body, headers={"Authorization": TOKEN})


def reset():
    started.clear(); waiting.clear(); accepted.clear()
    m.file_transfer_active = False
    m.transfer_in_progress = False
    m.current_file_id = None
    m.current_receive_file = None
    m._auto_accept_receive = False
    m._auto_accept_receive_at = 0.0
    m._pending_incoming.clear()


try:
    print("1) 「自动接收」开关：读写 + 落盘")
    reset()
    m.auto_accept_receive = False
    m.set_auto_accept_receive(True)
    check("开 → 字段为 True", m.auto_accept_receive is True, m.auto_accept_receive)
    with io.open(SETTINGS, encoding="utf-8") as f:
        saved = json.load(f)
    check("开 → 已落盘", saved.get("auto_accept_receive") is True, saved)
    m.set_auto_accept_receive(False)
    with io.open(SETTINGS, encoding="utf-8") as f:
        saved = json.load(f)
    check("关 → 已落盘", saved.get("auto_accept_receive") is False, saved)
    check("别的设置没被冲掉（secret_token 还在）",
          bool(saved.get("secret_token")), list(saved))

    print("2) 关着自动接收 → 启动接收 + 通知等待确认 + **不**自动 accept")
    reset()
    m.auto_accept_receive = False
    r = head("fid-off", "photo.jpg", 2048)
    check("接口 200", r.status_code == 200, r.status_code)
    # 2026-10-20 修：没点「接受」前**绝不**启动接收（否则手机开传块就会被照收）
    check("没自动启动接收（等用户点「接受」）", started == [], started)
    check("发了 file_receive_waiting（角标要显示 接收/拒绝）",
          waiting == [("fid-off", "photo.jpg", 2048)], waiting)
    check("**没有**自动 accept（要用户点）", accepted == [], accepted)
    check("**还没**标记为接收中（关键：没点也不会照收）", m.file_transfer_active is False)
    check("还没写接收目标", not m.current_receive_file)
    # 用户在角标里点「接收」之后才真正启动
    m.send_file_accept("fid-off", "photo.jpg")
    check("点「接受」后 → 启动接收", len(started) == 1 and started[0][0] == "photo.jpg", started)
    check("点「接受」后 → 接收状态置位", m.file_transfer_active is True)
    check("点「接受」后 → 接收目标 = 接收目录 + 文件名",
          m.current_receive_file == os.path.join(m.receive_dir, "photo.jpg"),
          m.current_receive_file)

    print("3) 开着自动接收 → 直接 accept + **不**发 waiting")
    reset()
    m.auto_accept_receive = True
    head("fid-on", "auto.jpg", 4096)
    check("自动 accept 了", accepted == [("fid-on", "auto.jpg")], accepted)
    check("**没有**发 waiting", waiting == [], waiting)
    check("仍然启动了接收", len(started) == 1, started)

    print("4) 一次性标记（文件管理页发起下载）→ 自动接收，但**不动**用户设置")
    reset()
    m.auto_accept_receive = True               # 用户设置：开
    m._auto_accept_receive = True              # 一次性标记
    m._auto_accept_receive_at = time.time()    # request_phone_file 里会打这个点
    head("fid-once", "once.bin", 64)
    check("自动 accept 了", accepted == [("fid-once", "once.bin")], accepted)
    check("一次性标记被清掉", m._auto_accept_receive is False, m._auto_accept_receive)
    check("**用户设置没被清掉**（这是最容易写错的地方）",
          m.auto_accept_receive is True, m.auto_accept_receive)

    print("5) 用户设置关 + 一次性标记开 → 还是自动接收（取或）")
    reset()
    m.auto_accept_receive = False
    m._auto_accept_receive = True
    m._auto_accept_receive_at = time.time()
    head("fid-or", "or.bin", 8)
    check("自动 accept 了（标记生效）", accepted == [("fid-or", "or.bin")], accepted)
    check("用户设置仍为关", m.auto_accept_receive is False, m.auto_accept_receive)

    print("5b) 一次性标记**会过期**（2026-10-20 用户反馈：开关开了没开一个样）")
    reset()
    m.auto_accept_receive = False
    m._auto_accept_receive = True
    m._auto_accept_receive_at = time.time() - 60          # 60 秒前打的点，超过 30s TTL
    head("fid-exp", "expired.bin", 8)
    check("过期的标记**不再**生效 → 走等确认", accepted == [], accepted)
    check("发了 file_receive_waiting", waiting[-1][0] == "fid-exp", waiting)
    check("过期的标记已被作废（不再粘住开关）", m._auto_accept_receive is False)

    print("6) 发送方向：用户主动发 → 发 file_send_started；手机点名下载 → 不发")
    reset()
    m.auto_accept_receive = False
    tmpf = os.path.join(tempfile.mkdtemp(prefix="ph_send_"), "报表.xlsx")
    with io.open(tmpf, "wb") as f:
        f.write(b"x" * 100)
    m.current_channel = cm.CHANNEL_WIFI
    m.file_transfer_active = False
    m._send_file_wifi = lambda *a, **k: None          # 不真发
    sends.clear()
    ok = m.send_file(tmpf, auto_accept=False)
    check("send_file 返回 True", ok is True, ok)
    check("发了 file_send_started（左下角要弹）",
          len(sends) == 1 and sends[0][1].endswith("报表.xlsx") and sends[0][2] == 100,
          sends)
    # 清干净再试"手机点名下载"
    m.file_transfer_active = False
    m.outgoing_file_id = None
    sends.clear()
    ok2 = m.send_file(tmpf, auto_accept=True)
    check("手机点名下载也算发出", ok2 is True, ok2)
    check("但**不**弹左下角角标（那是手机的操作）", sends == [], sends)

    print("7) 右键端点传的 auto_accept 必须是 False（不替手机做决定）")
    reset()
    m.phone_connected = True
    m.current_channel = cm.CHANNEL_WIFI
    m.file_transfer_active = False
    got = []
    _orig_send = m.send_file
    m.send_file = lambda p, auto_accept=False, open_after=False: (
        got.append(auto_accept), True)[1]
    r = client.post("/api/local_send_file", json={"paths": [tmpf]},
                    headers={"Authorization": TOKEN})
    m.send_file = _orig_send
    check("端点 200", r.status_code == 200, r.get_json())
    check("auto_accept=False", got == [False], got)

finally:
    # 还原用户的 settings.json
    try:
        if _orig_settings is not None:
            with io.open(SETTINGS, "w", encoding="utf-8", newline="") as f:
                f.write(_orig_settings)
            print("\n(已还原 desktop/settings.json)")
    except Exception as e:
        print("\n!! 还原 settings.json 失败: %r" % (e,))

print()
if fails:
    print("FAILED: %d 项 -> %s" % (len(fails), fails))
    sys.exit(1)
print("ALL PASS")
