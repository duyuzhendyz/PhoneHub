# -*- coding: utf-8 -*-
"""离屏自验：scrcpy 命令行拼装（2026-10-28 用户给定三档）。

不需要手机、不需要窗口：把 `subprocess.Popen` 打桩，检查 `_spawn_scrcpy()` 到底要起什么。
跑法：cd desktop && "F:/Program Files/python38/python.exe" _smoke_scrcpy_tiers.py
"""
import os
import sys

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)
try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

fails = []


def check(cond, msg):
    print(("  PASS  " if cond else "  FAIL  ") + msg)
    if not cond:
        fails.append(msg)


class _Resp:
    def json(self):
        return {"ok": True}


import live_window                                    # noqa: E402


live_window.requests.get = lambda *a, **k: _Resp()
live_window.requests.post = lambda *a, **k: _Resp()

app = live_window._init_qt_app()
w = live_window.LiveWindow()
w.show()

captured = []


class _FakeProc:
    returncode = None

    def poll(self):
        return None

    def terminate(self):
        pass

    def wait(self, timeout=None):
        return 0

    def kill(self):
        pass


def _fake_popen(args, *a, **k):
    captured.append(list(args))
    return _FakeProc()


live_window.subprocess.Popen = _fake_popen

WANT = {
    # key: (必含参数列表)
    "sd": ["-m", "1080", "-b", "4M", "--video-codec=h264", "--stay-awake",
           "-K", "--no-clipboard-autosync"],
    "hd": ["-m", "1920", "-b", "8M", "--video-codec=h264", "--stay-awake",
           "-K", "--no-clipboard-autosync"],
    "native": ["-m", "2340", "-b", "8M", "--video-codec=h264", "--stay-awake",
               "-K", "--no-clipboard-autosync",
               "--video-encoder=c2.android.avc.encoder"],
}

w._phone_res = "1080x2340"
w._mirror_mode = "0"
w._capture_video = False

print("=== 三档命令行 ===")
for key, must in WANT.items():
    captured.clear()
    w._scrcpy_clarity = key
    # _spawn_scrcpy 会从磁盘重读清晰度 → 这里直接打桩，避免测试写用户的 prefs
    w._load_scrcpy_clarity = lambda k=key: k
    w._scrcpy_proc = None
    w._scrcpy_stopping = False
    w._spawn_scrcpy("192.168.3.60:5555")
    if not captured:
        check(False, "%s 档没有起进程" % key)
        continue
    args = captured[0]
    line = " ".join(args[1:])
    print("  [%s] %s" % (key, line))
    ok = True
    for i, tok in enumerate(must):
        if tok in ("-m", "-b"):
            idx = args.index(tok) if tok in args else -1
            if idx < 0 or args[idx + 1] != must[i + 1]:
                ok = False
                print("     缺少 %s %s" % (tok, must[i + 1]))
        elif tok not in args:
            ok = False
            print("     缺少 %s" % tok)
    # 不该出现的：H.265 / 固定 keyboard=disabled / 少了 -s 序列号
    for bad in ("--video-codec=h265",):
        if bad in args:
            ok = False
            print("     不该出现 %s" % bad)
    if "-s" not in args:
        ok = False
        print("     缺少 -s <serial>")
    check(ok, "%s 档参数正确" % key)

print("=== 键盘模式可被环境变量覆盖（uhid=默认 -K）===")
os.environ["PHONEHUB_SCRCPY_KEYBOARD"] = "disabled"
captured.clear()
w._scrcpy_proc = None
w._spawn_scrcpy("192.168.3.60:5555")
args = captured[0] if captured else []
print("  %s" % (" ".join(args[1:]) if args else "(没起进程)"))
check("--keyboard=disabled" in args and "-K" not in args,
      "PHONEHUB_SCRCPY_KEYBOARD=disabled → --keyboard=disabled")
del os.environ["PHONEHUB_SCRCPY_KEYBOARD"]

print("=== 清晰度 key 的兼容与迁移 ===")
for raw, want in (("low", "sd"), ("medium", "sd"), ("high", "hd"),
                  ("标清", "sd"), ("高清", "hd"), ("原生", "native"),
                  ("native", "native"), ("800", None)):
    got = w._norm_clarity(raw)
    check(got == want, "_norm_clarity(%r) = %r（应 %r）" % (raw, got, want))

print("")
if fails:
    print("FAILED %d 项：" % len(fails))
    for f in fails:
        print("   -", f)
    sys.exit(1)
print("全部通过")
