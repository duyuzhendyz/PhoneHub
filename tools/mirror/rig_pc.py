# -*- coding: utf-8 -*-
"""投屏性能测试台（只在本机跑，给自研链路做可复现测量）。

起两件事：
  · 58627  connection_manager 的 Flask（手机靠它连上、我靠 /api/local_cmd 下发指令）
  · 5423   mirror_server（收手机 H.264 帧 → ffmpeg 解码 → _live_jpeg → /stream）

刻意关掉的（避免污染测量）：
  · 电脑画面推流 start_pc_stream（mss 抓屏，i5-4210U 上很吃 CPU）
  · 电脑声音回环 audio_web_player（同样吃 CPU）
  · live_window 自动弹窗（PHONEHUB_LIVE_WINDOW=0）
  · 各类监控线程（剪贴板/媒体/唤醒探测）—— 手机自己会 poll，够用

对外只有两件事有用：
  GET  http://127.0.0.1:5423/status   （需要 Bearer token）
  POST http://127.0.0.1:58627/api/local_cmd  {"cmd": "...", "extra": {...}}

运行：  python rig_pc.py            （前台，日志打到 stdout）
"""
import os
import sys
import threading
import time

os.environ.setdefault("PHONEHUB_LIVE_WINDOW", "0")      # 不自动弹「手机屏幕」窗口
os.environ.setdefault("PHONEHUB_MIRROR_PORT", "5423")

DESKTOP = r"F:\PhoneHub\desktop"
sys.path.insert(0, DESKTOP)

# ── 先把两个吃 CPU 的可选服务换成空桩（必须在 start_server 之前）──
import types

_audio_stub = types.ModuleType("audio_web_player")
_audio_stub.start_audio_web_player = lambda *a, **k: None
sys.modules["audio_web_player"] = _audio_stub


def _stub_livemap():
    try:
        import livemap  # noqa: F401  先让包本身正常导入
    except Exception:
        pass
    m = types.ModuleType("livemap.livemap_server")
    m.start_livemap_server = lambda *a, **k: None
    m.stop_livemap_server = lambda *a, **k: None
    sys.modules["livemap.livemap_server"] = m


_stub_livemap()

import mirror_server as MS          # noqa: E402
MS.LIVE_AUTO_OPEN = False           # 双保险

from PyQt5.QtCore import QCoreApplication   # noqa: E402
import connection_manager as CM             # noqa: E402

app = QCoreApplication([])


def start_mirror_server():
    from waitress import serve
    # ⚠️ 必须先把 Windows 定时器粒度提到 1ms —— `start_server_thread()` 里会调，
    #    但本测试台是**直接**用 waitress 起 app（绕过了那个函数）；漏调的话
    #    /stream 的 `time.sleep(1/60)` 会被 15.6ms 粗定时器量化成 ~31ms，
    #    帧率被钉在 32fps 以下，测出来的"卡"其实是测试台自己造成的。
    try:
        MS._raise_timer_resolution()
        print("[rig] 已把 Windows 定时器粒度提到 1ms", flush=True)
    except Exception as e:
        print("[rig] 定时器提频失败: %r" % (e,), flush=True)
    print(f"[rig] 5423 启动（LIVE_AUTO_OPEN={MS.LIVE_AUTO_OPEN}）", flush=True)
    serve(MS.app, host="0.0.0.0", port=MS.PORT, threads=8,
          channel_timeout=120, connection_limit=200)


threading.Thread(target=start_mirror_server, daemon=True).start()
time.sleep(1.0)

mgr = CM.ConnectionManager()
mgr.start_pc_stream = lambda *a, **k: None          # 不开电脑画面推流
mgr._start_monitoring = lambda *a, **k: None        # 不跑监控线程
mgr._wait_for_connection = lambda *a, **k: None
mgr._probe_channels = lambda *a, **k: None
mgr._verify_server = lambda *a, **k: None
mgr.start_server()
print("[rig] 58627 启动，等待手机连接…", flush=True)

# ── 周期性打印测量快照（fps / 积压 / 流控 / 解码）──
_last = time.time()


def reporter():
    global _last
    while True:
        time.sleep(5)
        try:
            st = MS._status_snapshot() if hasattr(MS, "_status_snapshot") else None
        except Exception:
            st = None
        try:
            live = MS._live_stats() if hasattr(MS, "_live_stats") else {}
        except Exception:
            live = {}
        try:
            with MS._lock:
                recv = MS._frame_count
                dec = MS._h264_frames_decoded
            q, age, need = MS._flow_snapshot()
            xf = dict(gen=MS._phone_gen, seq=MS._phone_seq,
                      gaps=MS._flow_seq_gaps, stale=MS._flow_stale_gen,
                      queued=q, age=age, need_key=need,
                      key_cnt=MS._flow_need_key_count,
                      one_way=MS._flow_one_way_ms())
            now = time.time()
            dt = now - _last
            _last = now
            print(f"[rig] received={recv} decoded={dec} "
                  f"| queued={q}B age={age}ms need_key={need} "
                  f"| gen={xf['gen']} seq={xf['seq']} gaps={xf['gaps']} stale={xf['stale']} "
                  f"keyreq={xf['key_cnt']} oneway={xf['one_way']} "
                  f"| phone_connected={getattr(mgr, 'phone_connected', None)}"
                  f" channel={getattr(mgr, 'current_channel', None)}", flush=True)
        except Exception as e:
            print(f"[rig] reporter 出错: {e}", flush=True)


threading.Thread(target=reporter, daemon=True).start()

print("[rig] 就绪。Ctrl-C 结束。", flush=True)
app.exec_()
