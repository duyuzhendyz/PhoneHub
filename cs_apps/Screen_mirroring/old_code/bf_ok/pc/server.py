"""
PC 端屏幕接收 + 录屏服务
端口：5423（可用环境变量 PHONEHUB_MIRROR_PORT 覆盖，便于本机测第二个实例）
功能：接收手机 JPEG 帧，录制成固定帧率 mp4，直到手机调用 /stop 或长时间无帧

核心设计：录制端"节拍器"
  手机在画面静止时不会产帧（MediaProjection 只在画面变化时输出）。
  如果按"来一帧写一帧"的方式写 mp4，时间轴上就会出现空洞，播放时闪烁。
  所以这里开一个节拍器线程，按固定间隔（1/OUTPUT_FPS）把"当前最新一帧"
  写进视频，没有新帧就重复上一帧 —— 时间轴永远被填满，播放连续不闪。
  输出帧率固定 60fps（OUTPUT_FPS），与手机实际产帧速度解耦。

  实测输入帧率只作诊断用，显示在 /status 的 measured_fps 里。

录制结束条件：手机 POST /stop，或 60 秒没收到帧（兜底手机掉线），
或超过 MAX_RECORD_SEC 上限。

历史修复：
  1. 死锁：upload_frame 持锁后再调 _start_recording 会二次加锁，
     threading.Lock 不可重入 → 第一帧就卡死。改用 RLock + _xxx_locked 拆分。
  2. 文件名丢失：原来在 _video_writer 置 None 之后才读它的 fileName。
     改为单独保存 _out_path，release 之前取名字。
  3. 缺 /output/<file> 路由，首页下载链接 404。
  4. 空闲阈值曾是 5s，会在画面静止时把录制掐断 —— 画面静止本来就不产帧，
     已提到 60s。
"""

import os
import time
import threading
import uuid
from collections import deque
from datetime import datetime
from io import BytesIO

from flask import Flask, request, jsonify, send_from_directory

import cv2
import numpy as np
from PIL import Image

# ── 配置 ──────────────────────────────────────────────
PORT = int(os.environ.get("PHONEHUB_MIRROR_PORT", "5423"))

# 输出帧率：固定 60，与手机产帧速度解耦，静止时用重复帧铺满
OUTPUT_FPS = 60

# 画面静止时手机不产帧是正常现象，绝不能因此把录制停掉，
# 这个阈值只用来兜底"手机真的掉线/被杀"的情况
IDLE_STOP_SEC = 60.0
MAX_RECORD_SEC = 1800      # 单次录制上限 30 分钟，防止跑飞

# 节拍器单次最多补写多少帧（600 帧 = 10 秒），只在极端落后时生效
MAX_CATCHUP_BURST = 600

# 待写帧队列上限。手机是成串发帧的，如果只保留"最新一帧"，
# 一串里的中间帧会被整串丢掉，时间轴上的运动会变得一蹦一蹦。
# 这里按到达时间戳排队，逐个按真实时刻铺到时间轴上。
FRAME_QUEUE_MAX = 20

OUTPUT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "output")
os.makedirs(OUTPUT_DIR, exist_ok=True)

# ── Flask ─────────────────────────────────────────────
app = Flask(__name__)

# ── 录制状态 ──────────────────────────────────────────
# 必须可重入：upload_frame 持锁后还要调 _start_recording_locked
_lock = threading.RLock()

_recording = False
_recording_id = None
_video_writer = None
_out_path = None
_out_size = None           # (w, h)，后续帧尺寸不一致时统一缩放
_rec_start = 0.0           # 录制开始（monotonic）
_last_frame_ts = 0.0       # 最后一帧到达时间（monotonic）

_arrivals = deque(maxlen=120)    # 帧到达时间戳，仅用于诊断实测帧率
_frame_queue = deque(maxlen=FRAME_QUEUE_MAX)   # (时间轴时刻, bgr 帧)，按顺序等待铺进时间轴
_current_frame = None            # 时间轴上"当前这一时刻"应该显示的帧
_ts_origin_phone = None          # 手机端 X-Capture-Ts 的基准（第一帧）
_ts_origin_pc = 0.0              # 上面那个基准对应的本机时刻
_last_enqueued_ts = -1.0         # 已入队帧的最大时间轴时刻，保证单调递增

_frame_count = 0           # 收到的帧数
_written_count = 0         # 实际写入视频的帧数
_measured_fps = 0.0        # 实测输入帧率（诊断用）
_active_client = None

_recorded_files = []


# ── 内部：均需调用方持锁 ────────────────────────────────
def _start_recording_locked(client_ip: str):
    global _recording, _recording_id, _video_writer, _out_path, _out_size
    global _rec_start, _last_frame_ts
    global _frame_count, _written_count, _measured_fps, _active_client
    global _current_frame

    if _video_writer is not None:
        _finish_recording_locked()

    _recording = True
    _recording_id = str(uuid.uuid4())[:8]
    _frame_count = 0
    _written_count = 0
    _measured_fps = 0.0
    _active_client = client_ip
    _current_frame = None
    _ts_origin_phone = None
    _ts_origin_pc = 0.0
    _last_enqueued_ts = -1.0

    _video_writer = None
    _out_path = None
    _out_size = None
    _arrivals.clear()
    _frame_queue.clear()

    _rec_start = time.monotonic()
    _last_frame_ts = _rec_start

    print(f"[录制] 开始 #{_recording_id}  ← 客户端 {client_ip}（等 /stop 结束）")


def _create_writer_locked(frame):
    """第一帧到达时按固定 OUTPUT_FPS 建 VideoWriter（调用方持锁）"""
    global _video_writer, _out_path, _out_size

    if _video_writer is not None:
        return

    h, w = frame.shape[:2]
    _out_size = (w, h)

    ts = datetime.now().strftime("%Y%m%d_%H%M%S")
    out_path = os.path.join(OUTPUT_DIR, f"mirror_{ts}.mp4")
    writer = cv2.VideoWriter(
        out_path,
        cv2.VideoWriter_fourcc(*"mp4v"),
        OUTPUT_FPS,
        (w, h)
    )
    if not writer.isOpened():
        print("[录制] VideoWriter 打开失败")
        return

    _video_writer = writer
    _out_path = out_path
    print(f"[录制] #{_recording_id} → {out_path}  {w}x{h}@{OUTPUT_FPS}fps（定帧率输出）")


def _finish_recording_locked():
    """收尾并落盘（调用方持锁）"""
    global _recording, _recording_id, _video_writer, _out_path, _out_size
    global _frame_count, _written_count, _current_frame

    if not _recording and _video_writer is None:
        return

    _recording = False
    _current_frame = None
    _frame_queue.clear()

    if _video_writer is None:
        # 一帧都没收到就结束，不留垃圾文件
        _recording_id = None
        _out_path = None
        _out_size = None
        return

    # 先取名再释放，顺序反了就永远拿不到文件名
    filename = os.path.basename(_out_path) if _out_path else "unknown.mp4"
    frames = _written_count
    got = _frame_count
    dur = time.monotonic() - _rec_start

    try:
        _video_writer.release()
    except Exception:
        pass

    _video_writer = None
    _out_path = None
    _out_size = None
    _recording_id = None

    _recorded_files.insert(0, {
        "filename": filename,
        "time": datetime.now().isoformat(),
        "frames": frames,
        "received": got,
        "duration": round(dur, 1),
        "fps": OUTPUT_FPS,
        "measured_fps": _measured_fps,
    })
    print(f"[录制] 结束 {filename}：写入 {frames} 帧 / 收到 {got} 帧 / "
          f"时长 {dur:.1f}s / {OUTPUT_FPS}fps")


def _start_recording(client_ip: str):
    with _lock:
        _start_recording_locked(client_ip)


def _finish_recording():
    with _lock:
        _finish_recording_locked()


def _update_measured_fps_locked():
    """用最近 1 秒的到达时间戳算实测输入帧率（仅诊断）"""
    global _measured_fps
    if len(_arrivals) < 2:
        return
    now = time.monotonic()
    recent = [t for t in _arrivals if now - t <= 1.0]
    if len(recent) >= 2:
        _measured_fps = round(len(recent) / (recent[-1] - recent[0]) if recent[-1] > recent[0] else 0.0, 1)


def _pacer():
    """
    节拍器：把每一帧铺到它**真实到达的时刻**上，两帧之间用上一帧重复填满。

    两个要点：

    1. 时间轴用**墙钟锚定**：目标写入帧数 = (now - 录制起点) × OUTPUT_FPS。
       落后了就一次性把欠的帧补齐，**绝不跳帧**。
       （早期版本"落后超过 0.25s 就把时间基准对齐到当前"，等于把欠的帧丢掉，
       录得越久丢得越多，视频时长比真实录制时间短 → 播放时明显快放。）

    2. 帧按**到达时间戳排队**消费，而不是只取"最新一帧"。
       手机是成串发帧的，只取最新会把一串里的中间帧整串丢掉，
       时间轴上的运动就变得一蹦一蹦（卡顿）。
    """
    global _written_count, _current_frame

    while True:
        time.sleep(0.001)
        try:
            with _lock:
                if not _recording or _video_writer is None:
                    continue

                now = time.monotonic()
                if _out_size is None:
                    continue

                wrote = False
                # 逐帧槽推进：第 k 帧代表时刻 _rec_start + k/OUTPUT_FPS。
                # 每到这个时刻，就把"截至此刻最新到达的那帧"显示出来。
                while True:
                    slot_time = _rec_start + _written_count / OUTPUT_FPS
                    if slot_time > now:
                        break

                    # 把所有"已经到达"的帧收进来，最后一帧就是此刻应显示的画面
                    while _frame_queue and _frame_queue[0][0] <= slot_time:
                        _current_frame = _frame_queue.popleft()[1]

                    if _current_frame is None:
                        break

                    frame = _current_frame
                    if (frame.shape[1], frame.shape[0]) != _out_size:
                        frame = cv2.resize(frame, _out_size, interpolation=cv2.INTER_AREA)
                        _current_frame = frame   # 只缩一次，后面复用

                    _video_writer.write(frame)
                    _written_count += 1
                    wrote = True

                    if _written_count > 0 and (_written_count % MAX_CATCHUP_BURST) == 0:
                        break   # 极端落后时让出锁，下一轮继续补

                if not wrote:
                    continue
        except Exception as e:
            print(f"[节拍器] 异常: {e}")


def _watchdog():
    """收尾守卫：长时间无帧 / 超过上限时兜底结束"""
    while True:
        time.sleep(0.5)
        try:
            with _lock:
                if not _recording:
                    continue
                now = time.monotonic()
                if now - _last_frame_ts >= IDLE_STOP_SEC:
                    print(f"[录制] {IDLE_STOP_SEC}s 无新帧，自动结束")
                    _finish_recording_locked()
                elif now - _rec_start >= MAX_RECORD_SEC:
                    print(f"[录制] 达到上限 {MAX_RECORD_SEC}s，自动结束")
                    _finish_recording_locked()
        except Exception as e:
            print(f"[守卫] 异常: {e}")


_started = False


def _ensure_threads():
    global _started
    if _started:
        return
    _started = True
    threading.Thread(target=_pacer, daemon=True).start()
    threading.Thread(target=_watchdog, daemon=True).start()


# ── 路由 ──────────────────────────────────────────────
@app.route("/start", methods=["POST"])
def api_start():
    """手机主动触发录制开始（也可以不发，首帧到达会自动开始）"""
    _ensure_threads()
    _start_recording(request.remote_addr)
    return jsonify({"status": "started", "recording_id": _recording_id})


@app.route("/stop", methods=["POST"])
def api_stop():
    """手机点击"停止投屏"时调用"""
    _ensure_threads()
    with _lock:
        was = _recording
        _finish_recording_locked()
    return jsonify({"stopped": was})


@app.route("/upload", methods=["POST"])
def upload_frame():
    """接收 JPEG 帧"""
    global _last_frame_ts, _frame_count
    global _ts_origin_phone, _ts_origin_pc, _last_enqueued_ts

    _ensure_threads()
    ip = request.remote_addr
    t_recv = time.monotonic()

    data = request.get_data()
    if not data:
        return jsonify({"error": "empty"}), 400

    # 解码放在锁外面做：PIL 解码 + 色彩转换在高分辨率下要几十毫秒，
    # 拿在锁里会把节拍器挡在门外，导致时间轴出现缺口
    try:
        pil_img = Image.open(BytesIO(data)).convert("RGB")
        bgr = cv2.cvtColor(np.array(pil_img), cv2.COLOR_RGB2BGR)
    except Exception as e:
        return jsonify({"error": f"bad image: {e}"}), 400

    # 手机带上来的采集时刻（相对投屏起点的毫秒数）。用它来铺时间轴，
    # 这样网络抖动、两个发送线程的乱序都不会让画面变得忽快忽慢。
    phone_ts = None
    raw_ts = request.headers.get("X-Capture-Ts")
    if raw_ts:
        try:
            phone_ts = int(raw_ts) / 1000.0
        except (TypeError, ValueError):
            phone_ts = None

    with _lock:
        if not _recording:
            _start_recording_locked(ip)

        now = time.monotonic()
        _last_frame_ts = now
        _frame_count += 1
        _arrivals.append(now)
        _update_measured_fps_locked()

        # 第一帧就把 writer 建起来，之后全部交给节拍器
        if _video_writer is None:
            _create_writer_locked(bgr)

        # 换算成"本机时间轴上的时刻"
        if phone_ts is not None:
            if _ts_origin_phone is None:
                _ts_origin_phone = phone_ts
                _ts_origin_pc = _rec_start
            frame_time = _ts_origin_pc + (phone_ts - _ts_origin_phone)
        else:
            frame_time = t_recv

        # 两个发送线程可能让帧乱序到达；这里保证时间轴时刻单调不减
        if frame_time < _last_enqueued_ts:
            frame_time = _last_enqueued_ts
        _last_enqueued_ts = frame_time

        _frame_queue.append((frame_time, bgr))

    return jsonify({
        "received": _frame_count,
        "written": _written_count,
        "out_fps": OUTPUT_FPS,
        "measured_fps": _measured_fps,
    })


@app.route("/status", methods=["GET"])
def api_status():
    with _lock:
        return jsonify({
            "recording": _recording,
            "recording_id": _recording_id,
            "received": _frame_count if _recording else 0,
            "written": _written_count if _recording else 0,
            "out_fps": OUTPUT_FPS,
            "measured_fps": _measured_fps,
            "elapsed": round(time.monotonic() - _rec_start, 1) if _recording else 0,
            "active_client": _active_client,
            "queue": len(_frame_queue),
            "last_files": _recorded_files[:5],
        })


@app.route("/output/<path:filename>", methods=["GET"])
def api_output(filename):
    return send_from_directory(OUTPUT_DIR, filename, as_attachment=False)


@app.route("/", methods=["GET"])
def index():
    banner = f"端口 {PORT} &nbsp;|&nbsp; 录制到点击停止 &nbsp;|&nbsp; 固定 {OUTPUT_FPS}fps 输出"
    return """<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>投屏录屏 PC 端</title>
<style>body{font-family:monospace;background:#111;color:#0f0;padding:40px}
h1{color:#0f0}.ok{color:#0f0}.err{color:#f55}</style>
</head><body>
<h1>PhoneHub 投屏录屏 - PC 端</h1>
<p>""" + banner + """</p>
<pre id="log"></pre>
<script>
function refresh(){
  fetch('/status').then(r=>r.json()).then(function(d){
    var el=document.getElementById('log');
    var status=(d.recording)?('<span class="ok">[REC] 录制中 #'+d.recording_id+'</span>')
                            :('<span class="err">o 待机</span>');
    el.innerHTML='状态：'+status
      +'<br>收到帧：'+d.received+'  写入帧：'+d.written
      +'<br>输出帧率：'+d.out_fps+' fps（固定）  实测输入：'+(d.measured_fps||'-')+' fps'
      +'<br>已录制：'+d.elapsed+'s  客户端：'+(d.active_client||'-');
    if(d.last_files.length){
      var list='<br><br>最近录制:<br>';
      d.last_files.forEach(function(f){
        list+='<a href="/output/'+f.filename+'" target="_blank" style="color:#0ff">'
              +f.filename+'</a> ('+f.frames+'帧, '+f.duration+'s, '+f.fps+'fps)<br>';
      });
      el.innerHTML+=list;
    }
  });
}
refresh();
setInterval(refresh, 1000);
</script></body></html>"""


if __name__ == "__main__":
    _ensure_threads()
    print("=" * 50)
    print("  PhoneHub 投屏录屏 PC 端")
    print(f"  监听端口: {PORT}")
    print(f"  录制时长: 直到手机调用 /stop（无帧 {IDLE_STOP_SEC}s 自动结束）")
    print(f"  输出帧率: 固定 {OUTPUT_FPS} fps")
    print(f"  输出目录: {os.path.abspath(OUTPUT_DIR)}")
    print("=" * 50)
    app.run(host="0.0.0.0", port=PORT, threaded=True)
