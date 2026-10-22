# -*- coding: utf-8 -*-
"""回归测试：右键「发送到 → PhoneHub 发送到手机」这条功能的两半。

  服务端：/api/local_send_file 路由（鉴权、参数校验、立即发送/排队/未连接）
  客户端：send_to_phone.py 的 helper（文件夹→zip、参数分类、过期包清理）

不依赖手机、不真的发文件。

用法（两份 desktop 副本都要跑）：
    "F:/Program Files/python38/python.exe" desktop/test_sendto_endpoint.py
    "F:/Program Files/python38/python.exe" desktop/test_sendto_endpoint.py ^
        "F:/PhoneHub_backups/PhoneHub_legacy/desktop"
"""
import os
import sys
import tempfile

# 目录从命令行给（默认本文件所在目录）
DESKTOP = sys.argv[1] if len(sys.argv) > 1 else os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, DESKTOP)
print("=== 测试目标: %s ===" % DESKTOP)

import connection_manager as cm  # noqa: E402

m = cm.ConnectionManager()
client = m.app.test_client()
TOKEN = "Bearer " + m.secret_token
URL = "/api/local_send_file"

fails = []


def check(name, cond, detail=""):
    print(("  [OK] " if cond else "  [FAIL] ") + name + (("  <- " + str(detail)) if detail else ""))
    if not cond:
        fails.append(name)


fd, tmp = tempfile.mkstemp(suffix=".txt")
os.write(fd, b"phonehub sendto test")
os.close(fd)

print("1) 鉴权")
r = client.post(URL, json={"paths": [tmp]}, headers={"Authorization": "Bearer wrong"})
check("错误令牌被拒(403)", r.status_code == 403, r.status_code)

print("2) 参数校验")
r = client.post(URL, json={}, headers={"Authorization": TOKEN})
check("缺 paths -> 400", r.status_code == 400, r.get_json())

# ⚠️ 先置"已连接"：路由是**先判连接再校验文件**（fail-fast，错误信息更可操作），
#    不先置上就会拿到 409 而不是这里要测的 400。
m.phone_connected = True
m.current_channel = cm.CHANNEL_WIFI
r = client.post(URL, json={"paths": ["C:/__nope__.txt"]}, headers={"Authorization": TOKEN})
check("文件都不存在 -> 400", r.status_code == 400, r.get_json())

print("3) 手机未连接 -> 409（不能假装成功）")
m.phone_connected = False
m.current_channel = cm.CHANNEL_NONE
r = client.post(URL, json={"paths": [tmp]}, headers={"Authorization": TOKEN})
check("未连接 -> 409", r.status_code == 409, r.get_json())

print("4) 正常路径：空闲时立即发送")
sent = []
m.phone_connected = True
m.current_channel = cm.CHANNEL_WIFI
m.file_transfer_active = False
m._pc_file_queue = []
m.send_file = lambda p, auto_accept=False, open_after=False: (sent.append((p, auto_accept)), True)[1]
r = client.post(URL, json={"paths": [tmp]}, headers={"Authorization": TOKEN})
body = r.get_json()
check("-> 200 ok", r.status_code == 200 and body.get("ok"), body)
check("started=1", body.get("started") == 1, body)
check("真的调了 send_file", len(sent) == 1, sent)
check(
    "auto_accept=False（不替手机做决定，由手机端自己的「自动接收」开关定；"
    "2026-10-20 用户要求：右键发送要和文件传输页同一套规则）",
    sent and sent[0][1] is False, sent)

print("5) 已有传输在进行 -> **仍然先试 send_file**（给它卡死复位的机会），忙才排队")
sent.clear()
m.file_transfer_active = True
m._pc_file_queue = []
# 模拟「真的忙」：send_file 返回 False
_real_sf = m.send_file
m.send_file = lambda p, auto_accept=False, open_after=False: (
    sent.append((p, auto_accept)) or False)
r = client.post(URL, json={"paths": [tmp]}, headers={"Authorization": TOKEN})
body = r.get_json()
check("-> 200 ok", r.status_code == 200 and body.get("ok"), body)
check("queued=1", body.get("queued") == 1, body)
check("进了队列", len(m._pc_file_queue) == 1, m._pc_file_queue)
check("**仍然**试了一次 send_file（2026-10-20 修：先给它卡死复位的机会）",
      len(sent) == 1, sent)
m.send_file = _real_sf

print("5b) 排队但当前没有传输在跑 -> 必须主动推队列（否则永远躺着）")
# 这是 2026-10-20 用户报「点了发送什么也没发生」的根因之一：
# 队列只在"一次传输结束时"被推动，空闲时排进去就再也没人管。
pushed = []
_orig_flush = m._flush_pc_file_queue
m.file_transfer_active = False          # 没有传输在跑
m._pc_file_queue = []
m.send_file = lambda p, auto_accept=False, open_after=False: False   # 第一次必然失败 → 进队列
m._flush_pc_file_queue = lambda: pushed.append(1)
r = client.post(URL, json={"paths": [tmp]}, headers={"Authorization": TOKEN})
body = r.get_json()
check("调了 _flush_pc_file_queue", len(pushed) == 1, pushed)
check("推完仍起不来 → 如实报 409，不假装成功",
      r.status_code == 409 and not body.get("ok"), (r.status_code, body))

print("6) 排队的文件被主动推起来 → 返回成功（而不是躺死）")
m._flush_pc_file_queue = _orig_flush
m.file_transfer_active = False
m._pc_file_queue = []
state = {"n": 0}


def _flaky_send(p, auto_accept=False, open_after=False):
    """第一次失败（模拟并发抢跑）→ 进队列；之后成功。"""
    state["n"] += 1
    if state["n"] == 1:
        return False
    m.file_transfer_active = True
    return True


m.send_file = _flaky_send
r = client.post(URL, json={"paths": [tmp]}, headers={"Authorization": TOKEN})
body = r.get_json()
check("-> 200 ok", r.status_code == 200 and body.get("ok"), (r.status_code, body))
check("文件最终真的发出去了（队列被推动）",
      m.file_transfer_active and state["n"] >= 2, (state, m.file_transfer_active))

print("7) 混合：存在的进队列、不存在的进 rejected")
# 置成"已有传输在跑"，这样存在的文件正常排队（不会被 5b/6 的推动+409 逻辑干扰），
# 本节只关心 rejected 的分离是否正确。
m.file_transfer_active = True
m._pc_file_queue = []
m.send_file = lambda p, auto_accept=False, open_after=False: False
r = client.post(URL, json={"paths": [tmp, "C:/__nope__.txt"]},
                headers={"Authorization": TOKEN})
body = r.get_json()
check("queued=1 且 rejected 有 1 个",
      body.get("queued") == 1 and len(body.get("rejected") or []) == 1, body)

print("8) 客户端 helper：文件夹 → zip（send_to_phone.py）")
import shutil  # noqa: E402
import time  # noqa: E402
import zipfile  # noqa: E402

import send_to_phone as stp  # noqa: E402

# 8a) 压缩包目录必须是**绝对路径**，且**不能在程序目录里**
#     （2026-10-20 实测：TEMP/TMP 取不到时 tempfile.gettempdir() 会回退到 CWD，
#      而右键快捷方式的起始位置就是 desktop\ → zip 掉进工程目录，污染了仓库）
_zr = stp._zip_root()
check("压缩目录是绝对路径", os.path.isabs(_zr), _zr)
check("压缩目录不在程序目录/工程里",
      not os.path.abspath(_zr).lower().startswith(os.path.abspath(DESKTOP).lower()),
      _zr)
check("压缩目录不在当前工作目录下",
      not os.path.abspath(_zr).lower().startswith(os.path.abspath(os.getcwd()).lower() + os.sep),
      (_zr, os.getcwd()))

src_root = tempfile.mkdtemp(prefix="ph_zip_src_")
os.makedirs(os.path.join(src_root, "sub"))
os.makedirs(os.path.join(src_root, "empty_dir"))          # 空目录也要在 zip 里留条目
with open(os.path.join(src_root, "a.txt"), "w", encoding="utf-8") as f:
    f.write("x")
with open(os.path.join(src_root, "空 格.txt"), "w", encoding="utf-8") as f:
    f.write("cn")                                          # 中文 + 空格文件名
with open(os.path.join(src_root, "sub", "b.txt"), "w", encoding="utf-8") as f:
    f.write("y")

zip_path = stp._zip_dir(src_root, progress=False)   # progress=False：无界面，测试才不会被窗口阻塞
check("生成了 zip", zip_path and os.path.isfile(zip_path), zip_path)
check("zip 放在临时目录、不污染源目录",
      os.path.dirname(zip_path) != os.path.dirname(src_root), zip_path)
with zipfile.ZipFile(zip_path) as zf:
    names = zf.namelist()
base_name = os.path.basename(src_root)
check("zip 内保留一层目录名（解压出来是个文件夹）",
      any(n.startswith(base_name + "/") for n in names), names[:5])
check("子目录里的文件也在", any(n.endswith("sub/b.txt") for n in names), names)
check("文件名里的中文/空格没被弄坏", any(n.endswith("空 格.txt") for n in names), names)

files, dirs = stp._collect([os.path.join(src_root, "a.txt"), src_root, "C:/__nope__.txt"])
check("_collect 正确分离 文件/文件夹/不存在",
      len(files) == 1 and len(dirs) == 1, (files, dirs))

# 过期压缩包要被自动清掉，否则临时目录会无限膨胀
stale = os.path.join(stp._zip_root(), "stale_test.zip")
with open(stale, "w", encoding="utf-8") as f:
    f.write("z")
old_ts = time.time() - 2 * 24 * 3600
os.utime(stale, (old_ts, old_ts))
stp._cleanup_old_zips(stp._zip_root())
check("过期 zip 被清理", not os.path.exists(stale))
check("刚生成的 zip 不会被误删（24h 内）", os.path.isfile(zip_path))

print("9) 主程序没在运行 → 静默退出，**不弹窗**（用户明确要求）")
import urllib.error  # noqa: E402
import urllib.request  # noqa: E402

lone = os.path.join(src_root, "a.txt")          # 普通文件，且不含文件夹 → 不会触发压缩询问
pops = []
toasts = []
_orig_box = stp._message_box
_orig_toast = stp._toast
_orig_urlopen = urllib.request.urlopen
stp._message_box = lambda text, title="PhoneHub", flags=0: (pops.append(text), 0)[1]
stp._toast = lambda text, ms=2800: toasts.append(text)


def _refused(*_a, **_k):
    raise urllib.error.URLError("connection refused")


urllib.request.urlopen = _refused
try:
    rc = stp.main(["send_to_phone.py", lone])
finally:
    urllib.request.urlopen = _orig_urlopen
    stp._message_box = _orig_box
    stp._toast = _orig_toast
check("返回码 4", rc == 4, rc)
check("一个弹窗都没有", pops == [], pops)
check("没启动时也不弹成功提示", toasts == [], toasts)

print("9b) 发送成功 → 必须弹一个短提示（用户反馈「点了没反应」就是缺这个）")
ok_toasts = []
stp._toast = lambda text, ms=2800: ok_toasts.append(text)
try:
    import json as _json

    class _Resp:
        def __init__(self, payload):
            self._p = _json.dumps(payload).encode("utf-8")

        def read(self):
            return self._p

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

    urllib.request.urlopen = lambda *a, **k: _Resp(
        {"ok": True, "started": 1, "queued": 0, "rejected": []})
    rc_ok = stp.main(["send_to_phone.py", lone])
finally:
    urllib.request.urlopen = _orig_urlopen
    stp._message_box = _orig_box
    stp._toast = _orig_toast
check("返回码 0", rc_ok == 0, rc_ok)
check("弹了成功提示", len(ok_toasts) == 1, ok_toasts)
check("提示里带文件名", ok_toasts and "a.txt" in ok_toasts[0], ok_toasts)

print("10) 用户选「不压缩」且没有普通文件 → 静默收工")
pops2 = []
_ask = stp._ask_yes_no
stp._ask_yes_no = lambda text, title="PhoneHub": False
stp._message_box = lambda text, title="PhoneHub", flags=0: (pops2.append(text), 0)[1]
try:
    rc2 = stp.main(["send_to_phone.py", src_root])       # 只给文件夹
finally:
    stp._ask_yes_no = _ask
    stp._message_box = _orig_box
check("返回码 0", rc2 == 0, rc2)
check("没有多余的弹窗", pops2 == [], pops2)

print("11) 压缩引擎：暂停要能继续、取消要能中止（进度窗背后的逻辑）")
import threading  # noqa: E402

import sendto_zip_ui as szu  # noqa: E402

ent, tot, _bn = szu._scan(src_root)

# 11a) 暂停：先清掉「继续」事件，0.4 秒后由另一个线程置位。
#      能完成且耗时 >= 0.4s，说明它真的"停住等了"，而不是把暂停当空气。
ev_pause = threading.Event()
ev_pause.clear()
threading.Timer(0.4, ev_pause.set).start()
st_p = szu._State()
out_p = os.path.join(tempfile.mkdtemp(), "p.zip")
_t0 = time.time()
ok_p = szu._write_zip(ent, tot, out_p, st_p, ev_pause)
_dt = time.time() - _t0
check("暂停期间停住、继续后完成", ok_p and _dt >= 0.4, (ok_p, round(_dt, 2)))
check("完成后进度到 100%", st_p.progress >= 1.0, st_p.progress)
check("暂停不影响内容完整", zipfile.ZipFile(out_p).testzip() is None, out_p)

# 11b) 取消：立刻中止，不产出可用 zip
st_c = szu._State()
st_c.cancelled = True
ev_c = threading.Event()
ev_c.set()
out_c = os.path.join(tempfile.mkdtemp(), "c.zip")
ok_c = szu._write_zip(ent, tot, out_c, st_c, ev_c)
check("取消时返回 False", ok_c is False, ok_c)

for p in (zip_path, src_root):
    try:
        os.remove(p) if os.path.isfile(p) else shutil.rmtree(p, ignore_errors=True)
    except OSError:
        pass

try:
    os.remove(tmp)
except OSError:
    pass

print()
if fails:
    print("FAILED: %d 项 -> %s" % (len(fails), fails))
    sys.exit(1)
print("ALL PASS")
