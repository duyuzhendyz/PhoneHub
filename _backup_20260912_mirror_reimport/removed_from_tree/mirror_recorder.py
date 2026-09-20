"""
投屏录屏模块（PC 端，无 Flask 依赖）

移植自 cs_apps/Screen_mirroring/pc/server.py 的录制内核，重构为面向对象的
MirrorRecorder 类，供 ConnectionManager 直接调用：

    rec = MirrorRecorder()
    rec.start()                       # 用户点「● 录制」
    rec.feed_frame(jpeg_bytes, ts)    # 每收到一帧手机画面调用
    rec.feed_audio(pcm_bytes, rate, ch, bits)  # 每收到一段手机音频调用
    rec.stop()                        # 用户点「■ 停止」

核心设计（与测试工程一致，已实测验证）：
  * 录制端"节拍器"：手机在画面静止时不产帧，若"来一帧写一帧"时间轴会出现空洞、
    播放闪烁。开一个节拍器线程按固定 OUTPUT_FPS 把"当前最新一帧"写进视频，
    没有新帧就重复上一帧——时间轴永远被填满，播放连续不闪。
  * 帧按"到达时间戳"排队消费（而非只取最新一帧），成串到达的中间帧不会整串丢失。
  * 音画锚点校正：视频锚点=首帧到达墙钟，音频锚点=音频段开启墙钟，两者相差
    一个"首帧+音频启动"延迟，ffmpeg 合并时按错位方向裁头/推迟对齐。
  * 发送暂停（仅画面/仅音频模式切换）时，音频账本按墙钟补静音，使音画时间轴对齐。
  * 手机端切画质档会重建虚拟屏、帧尺寸变化：连续 5 帧确认后把当前 mp4 分段落盘
    （含音轨合并），再按新尺寸重开一段。

默认【不录制】：只有用户主动 start() 才写文件；未录制时 feed_* 直接返回，
帧/音频实时预览与试听不受影响。

输出目录：~/PhoneHub/data/recordings/ （自动创建）。
"""

import os
import time
import threading
import uuid
from collections import deque
from datetime import datetime
from io import BytesIO

import cv2
import numpy as np
from PIL import Image

# ── 配置 ──────────────────────────────────────────────
OUTPUT_FPS = 60                 # 定帧率输出，与手机产帧速度解耦
FRAME_QUEUE_MAX = 20            # 待写帧队列上限，按到达时刻铺时间轴
MAX_CATCHUP_BURST = 600         # 节拍器单次最多补写帧数（防极端落后独占锁）
IDLE_STOP_SEC = 0.0             # 0 表示关闭空闲自动结束（录屏不限时长）
MAX_RECORD_SEC = 0.0

# ffmpeg 查找：优先本机已知路径，最后退 PATH / 兜底名
_HERE = os.path.dirname(os.path.abspath(__file__))
_FFMPEG_CANDIDATES = [
    "ffmpeg",
    r"D:\Program Files\ffmpeg-master-latest-win64-gpl-shared\bin\ffmpeg.exe",
    r"C:\Program Files\ffmpeg\bin\ffmpeg.exe",
    os.path.join(_HERE, "..", "ffmpeg", "bin", "ffmpeg.exe"),
]


def _find_ffmpeg():
    for c in _FFMPEG_CANDIDATES:
        if c == "ffmpeg":
            return c
        if os.path.exists(c):
            return c
    return "ffmpeg"


FFMPEG = _find_ffmpeg()


class MirrorRecorder:
    """投屏录屏器：JPEG 帧 + PCM 音频 → 带音轨的 mp4（外加独立 mp3）。"""

    def __init__(self, output_dir=None):
        self.output_dir = output_dir or os.path.join(
            os.path.expanduser("~"), "PhoneHub", "data", "recordings")
        os.makedirs(self.output_dir, exist_ok=True)

        # 录制状态（需可重入锁：feed_frame 持锁后还可能触发分段重录）
        self._lock = threading.RLock()
        self._recording = False
        self._recording_id = None
        self._video_writer = None
        self._out_path = None
        self._out_size = None            # (w, h)
        self._rec_start = 0.0
        self._last_frame_ts = 0.0
        self._arrivals = deque(maxlen=120)
        self._frame_queue = deque()      # (时间轴时刻, bgr 帧)
        self._current_frame = None
        self._queue_dropped = 0
        self._popped_count = 0
        self._ts_origin_phone = None
        self._ts_origin_pc = 0.0
        self._last_enqueued_ts = -1.0
        self._frame_count = 0
        self._written_count = 0
        self._measured_fps = 0.0
        self._size_change_count = 0
        self._active_client = "pc"

        # 音频状态
        self._audio_lock = threading.Lock()
        self._audio_f = None
        self._audio_pcm_path = ""
        self._audio_active = False
        self._audio_rate = 48000
        self._audio_ch = 2
        self._audio_bits = 16
        self._audio_chunks = 0
        self._audio_bytes = 0
        self._audio_start_ts = 0.0
        self._audio_arrivals = []
        self._audio_last_wav = None
        self._recorded_files = []

        # 状态回调：_emit_status 时调用，参数 (recording: bool, info: dict)
        self.status_callback = None
        self._threads_started = False

    # ── 生命周期 ──────────────────────────────────────
    def _ensure_threads(self):
        if self._threads_started:
            return
        self._threads_started = True
        threading.Thread(target=self._pacer, daemon=True).start()
        threading.Thread(target=self._watchdog, daemon=True).start()

    def is_recording(self):
        return self._recording

    def last_files(self, n=5):
        return self._recorded_files[:n]

    def start(self):
        with self._lock:
            if self._recording:
                return
            self._ensure_threads()
            self._start_recording_locked("pc")
        with self._audio_lock:
            self._open_audio_segment_locked()
        self._emit_status()
        print(f"[录制] 开始（用户点击录制）")

    def stop(self):
        with self._lock:
            if not self._recording and self._video_writer is None:
                return
            self._finish_recording_locked()
        self._emit_status()

    # ── 喂数据（仅在录制时生效）───────────────────────
    def feed_frame(self, jpeg_bytes, capture_ts_ms=None):
        if not self._recording:
            return
        # 解码放在锁外面：高分辨率解码几十毫秒，拿在锁里会挡节拍器
        try:
            pil = Image.open(BytesIO(jpeg_bytes)).convert("RGB")
            bgr = cv2.cvtColor(np.array(pil), cv2.COLOR_RGB2BGR)
        except Exception as e:
            print(f"[录制] 帧解码失败: {e}")
            return
        with self._lock:
            self._on_frame_locked(bgr, capture_ts_ms)

    def feed_audio(self, pcm_bytes, rate, ch, bits):
        if not self._recording:
            return
        with self._audio_lock:
            if self._audio_active and self._audio_f is not None:
                self._audio_f.write(pcm_bytes)
                self._audio_chunks += 1
                self._audio_bytes += len(pcm_bytes)
                self._audio_arrivals.append((time.monotonic(), len(pcm_bytes)))
                if self._audio_chunks % 25 == 0:
                    try:
                        self._audio_f.flush()
                    except Exception:
                        pass

    # ── 内部：均需调用方持锁 ──────────────────────────
    def _start_recording_locked(self, client_ip):
        if self._video_writer is not None:
            self._finish_recording_locked()

        self._recording = True
        self._recording_id = str(uuid.uuid4())[:8]
        self._frame_count = 0
        self._written_count = 0
        self._measured_fps = 0.0
        self._active_client = client_ip
        self._current_frame = None
        self._queue_dropped = 0
        self._popped_count = 0
        self._ts_origin_phone = None
        self._ts_origin_pc = 0.0
        self._last_enqueued_ts = -1.0
        self._video_writer = None
        self._out_path = None
        self._out_size = None
        self._arrivals.clear()
        self._frame_queue.clear()
        self._size_change_count = 0
        self._rec_start = time.monotonic()
        self._last_frame_ts = self._rec_start

    def _create_writer_locked(self, frame):
        if self._video_writer is not None:
            return
        h, w = frame.shape[:2]
        self._out_size = (w, h)
        ts = datetime.now().strftime("%Y%m%d_%H%M%S")
        out_path = os.path.join(self.output_dir, f"mirror_{ts}.mp4")
        writer = cv2.VideoWriter(
            out_path, cv2.VideoWriter_fourcc(*"mp4v"), OUTPUT_FPS, (w, h))
        if not writer.isOpened():
            print("[录制] VideoWriter 打开失败")
            return
        self._video_writer = writer
        self._out_path = out_path
        print(f"[录制] → {out_path}  {w}x{h}@{OUTPUT_FPS}fps（定帧率输出）")

    def _on_frame_locked(self, bgr, capture_ts_ms):
        now = time.monotonic()
        self._last_frame_ts = now
        self._frame_count += 1
        self._arrivals.append(now)
        self._update_measured_fps_locked()

        if self._video_writer is None:
            self._create_writer_locked(bgr)
            self._size_change_count = 0
        elif (bgr.shape[1], bgr.shape[0]) != self._out_size:
            # 画质/分辨率变化：连续 5 帧确认后分段重开
            self._size_change_count += 1
            if self._size_change_count >= 5:
                self._finish_recording_locked()
                self._start_recording_locked(self._active_client)
                with self._audio_lock:
                    self._open_audio_segment_locked()
                self._create_writer_locked(bgr)
                self._size_change_count = 0
                print("[录制] 画质/分辨率变化，已分段重开录制文件")
        else:
            self._size_change_count = 0

        # 换算成"本机时间轴上的时刻"
        if capture_ts_ms is not None:
            phone_ts = capture_ts_ms / 1000.0
            if self._ts_origin_phone is None:
                self._ts_origin_phone = phone_ts
                self._ts_origin_pc = self._rec_start
            frame_time = self._ts_origin_pc + (phone_ts - self._ts_origin_phone)
        else:
            frame_time = now

        # 多上传线程乱序到达：保证时间轴时刻单调不减
        if frame_time < self._last_enqueued_ts:
            frame_time = self._last_enqueued_ts
        self._last_enqueued_ts = frame_time

        if len(self._frame_queue) >= FRAME_QUEUE_MAX:
            self._frame_queue.popleft()
            self._queue_dropped += 1
        self._frame_queue.append((frame_time, bgr))

    def _finish_recording_locked(self):
        if not self._recording and self._video_writer is None:
            return

        self._recording = False
        self._current_frame = None
        self._frame_queue.clear()
        real_dur = time.monotonic() - self._rec_start

        awav = None
        audio_start_ts = 0.0
        with self._audio_lock:
            self._finish_audio_locked()
            awav = self._audio_last_wav
            audio_start_ts = self._audio_start_ts
            self._audio_last_wav = None

        out_path = self._out_path
        if self._video_writer is None:
            # 一帧都没收到就结束：不留垃圾视频（音频已单独保存为 mp3）
            self._recording_id = None
            self._out_path = None
            self._out_size = None
            return

        filename = os.path.basename(out_path) if out_path else "unknown.mp4"
        frames = self._written_count
        got = self._frame_count
        dur = real_dur

        try:
            self._video_writer.release()
        except Exception:
            pass
        self._video_writer = None
        self._out_path = None
        self._out_size = None
        self._recording_id = None

        # 把内部录音合并进 mp4（音画错位校正）
        if awav:
            awav_full = os.path.join(self.output_dir, awav)
            if os.path.exists(awav_full):
                v_only = out_path[:-4] + "_v.mp4"
                av_off = audio_start_ts - self._rec_start
                if av_off < -0.03:
                    audio_in = ["-ss", f"{-av_off:.3f}", "-i", awav_full]
                elif av_off > 0.03:
                    audio_in = ["-itsoffset", f"{av_off:.3f}", "-i", awav_full]
                else:
                    audio_in = ["-i", awav_full]
                try:
                    os.replace(out_path, v_only)
                    r = subprocess_run(
                        [FFMPEG, "-y", "-loglevel", "error", "-i", v_only]
                        + audio_in + ["-c:v", "copy", "-c:a", "aac",
                                     "-b:a", "192k", out_path],
                        timeout=600)
                    if r.returncode == 0 and os.path.exists(out_path):
                        try:
                            os.remove(v_only)
                        except Exception:
                            pass
                        print(f"[录制] 已把内部录音合并进 {filename}"
                              f"（音画错位校正 {av_off:+.3f}s）")
                    else:
                        try:
                            os.replace(v_only, out_path)
                        except Exception:
                            pass
                        print(f"[录制] 音轨合并失败，保留纯视频: "
                              f"{_decode(r.stderr)[:300] if r else 'no ffmpeg'}")
                except Exception as e:
                    print(f"[录制] 音轨合并异常: {e}")

        self._recorded_files.insert(0, {
            "filename": filename,
            "path": out_path,
            "time": datetime.now().isoformat(),
            "frames": frames,
            "received": got,
            "duration": round(dur, 1),
            "fps": OUTPUT_FPS,
            "measured_fps": self._measured_fps,
            "popped": self._popped_count,
            "qdrop": self._queue_dropped,
        })
        print(f"[录制] 结束 {filename}：写入 {frames} 帧 / 收到 {got} 帧 / "
              f"时长 {dur:.1f}s / {OUTPUT_FPS}fps")

    # ── 节拍器 ────────────────────────────────────────
    def _pacer(self):
        while True:
            time.sleep(0.001)
            try:
                with self._lock:
                    if not self._recording or self._video_writer is None:
                        continue
                    now = time.monotonic()
                    if self._out_size is None:
                        continue
                    wrote = False
                    while True:
                        slot_time = self._rec_start + self._written_count / OUTPUT_FPS
                        if slot_time > now:
                            break
                        if self._frame_queue and self._frame_queue[0][0] <= now:
                            self._current_frame = self._frame_queue.popleft()[1]
                            self._popped_count += 1
                        if self._current_frame is None:
                            break
                        frame = self._current_frame
                        if (frame.shape[1], frame.shape[0]) != self._out_size:
                            frame = cv2.resize(frame, self._out_size,
                                              interpolation=cv2.INTER_AREA)
                            self._current_frame = frame
                        self._video_writer.write(frame)
                        self._written_count += 1
                        wrote = True
                        if (self._written_count % MAX_CATCHUP_BURST) == 0:
                            break
                    if not wrote:
                        continue
            except Exception as e:
                print(f"[节拍器] 异常: {e}")

    def _watchdog(self):
        while True:
            time.sleep(0.5)
            try:
                with self._lock:
                    if not self._recording:
                        continue
                    now = time.monotonic()
                    if IDLE_STOP_SEC > 0 and now - self._last_frame_ts >= IDLE_STOP_SEC:
                        print(f"[录制] {IDLE_STOP_SEC}s 无新帧，自动结束")
                        self._finish_recording_locked()
                    elif MAX_RECORD_SEC > 0 and now - self._rec_start >= MAX_RECORD_SEC:
                        print(f"[录制] 达到上限 {MAX_RECORD_SEC}s，自动结束")
                        self._finish_recording_locked()
            except Exception as e:
                print(f"[守卫] 异常: {e}")

    # ── 音频 ──────────────────────────────────────────
    def _open_audio_segment_locked(self):
        if self._audio_f is not None:
            try:
                self._audio_f.close()
            except Exception:
                pass
            self._audio_f = None
        ts = datetime.now().strftime("%Y%m%d_%H%M%S")
        self._audio_pcm_path = os.path.join(self.output_dir, f"audio_{ts}.pcm")
        try:
            self._audio_f = open(self._audio_pcm_path, "wb")
        except Exception as e:
            print(f"[录音] 打开临时文件失败: {e}")
            self._audio_f = None
        self._audio_chunks = 0
        self._audio_bytes = 0
        self._audio_active = True
        self._audio_start_ts = time.monotonic()   # 与视频 _rec_start 同钟
        self._audio_arrivals = []
        self._audio_last_wav = None

    def _finish_audio_locked(self):
        if not self._audio_active:
            return
        self._audio_active = False
        if self._audio_f is not None:
            try:
                self._audio_f.close()
            except Exception:
                pass
            self._audio_f = None

        pcm = self._audio_pcm_path
        self._audio_pcm_path = ""
        if not pcm or not os.path.exists(pcm) or self._audio_bytes == 0:
            return

        bytes_per_sec = self._audio_rate * self._audio_ch * (self._audio_bits // 8)
        ts = datetime.now().strftime("%Y%m%d_%H%M%S")
        wav_path = os.path.join(self.output_dir, f"audio_{ts}.wav")
        mp3_path = os.path.join(self.output_dir, f"audio_{ts}.mp3")

        # PCM → wav，按块到达时刻轴补静音（仅画面/仅音频模式切换对齐音画）
        dur = 0.0
        try:
            import wave
            arrivals = list(self._audio_arrivals)
            self._audio_arrivals = []
            if arrivals:
                t0 = arrivals[0][0] - arrivals[0][1] / float(bytes_per_sec)
                last_end = 0.0
                silence_written = 0.0
                with open(pcm, "rb") as fin, wave.open(wav_path, "wb") as w:
                    w.setnchannels(self._audio_ch)
                    w.setsampwidth(self._audio_bits // 8)
                    w.setframerate(self._audio_rate)
                    for arrival, nbytes in arrivals:
                        data = fin.read(nbytes)
                        if not data:
                            break
                        start = (arrival - nbytes / float(bytes_per_sec)) - t0
                        if start > last_end + 0.25:
                            gap = min(start - last_end, 3600.0)
                            pad = int(gap * bytes_per_sec) // 2 * 2
                            w.writeframes(b"\x00" * pad)
                            last_end += pad / float(bytes_per_sec)
                            silence_written += gap
                        if start < last_end:
                            start = last_end
                        w.writeframes(data)
                        last_end = start + nbytes / float(bytes_per_sec)
                dur = last_end
                if silence_written > 0.5:
                    print(f"[录音] 检测到发送暂停，已补静音 {silence_written:.1f}s")
            else:
                with open(pcm, "rb") as fin, wave.open(wav_path, "wb") as w:
                    w.setnchannels(self._audio_ch)
                    w.setsampwidth(self._audio_bits // 8)
                    w.setframerate(self._audio_rate)
                    while True:
                        buf = fin.read(1 << 20)
                        if not buf:
                            break
                        w.writeframes(buf)
                dur = self._audio_bytes / float(bytes_per_sec)
        except Exception as e:
            print(f"[录音] 写 wav 失败: {e}")
            return

        # 客观音量检测（RMS/峰值）
        try:
            rms2, n, peak = 0.0, 0, 0.0
            with open(pcm, "rb") as fin:
                while True:
                    buf = fin.read(1 << 20)
                    if not buf:
                        break
                    arr = np.frombuffer(buf, dtype="<i2").astype(np.float32) / 32768.0
                    if arr.size:
                        rms2 += float(np.sum(arr * arr))
                        m = float(np.max(np.abs(arr)))
                        if m > peak:
                            peak = m
                        n += arr.size
            rms = float(np.sqrt(rms2 / n)) if n else 0.0
        except Exception:
            rms, peak = -1.0, -1.0
        verdict = "有声" if rms > 0.001 else "疑似静音"

        # wav → mp3（独立保存一份）
        mp3_ok = False
        try:
            r = subprocess_run(
                [FFMPEG, "-y", "-loglevel", "error", "-i", wav_path,
                 "-codec:a", "libmp3lame", "-b:a", "192k", mp3_path],
                timeout=300)
            mp3_ok = (r.returncode == 0) and os.path.exists(mp3_path)
            if not mp3_ok:
                print(f"[录音] ffmpeg 转 mp3 失败: {_decode(r.stderr)[:300] if r else 'no ffmpeg'}")
        except Exception as e:
            print(f"[录音] 调用 ffmpeg 失败: {e}")

        try:
            os.remove(pcm)
        except Exception:
            pass

        self._audio_last_wav = os.path.basename(wav_path)
        print(f"[录音] 结束 audio_{ts}.wav：时长 {dur:.2f}s / {self._audio_rate}Hz "
              f"{self._audio_ch}ch / RMS={rms:.5f} → {verdict}")

    # ── 状态 ──────────────────────────────────────────
    def _emit_status(self):
        if callable(self.status_callback):
            info = {
                "recording": self._recording,
                "last_files": self.last_files(1),
                "output_dir": self.output_dir,
            }
            try:
                self.status_callback(self._recording, info)
            except Exception:
                pass

    def _update_measured_fps_locked(self):
        if len(self._arrivals) < 2:
            return
        now = time.monotonic()
        recent = [t for t in self._arrivals if now - t <= 1.0]
        if len(recent) >= 2:
            self._measured_fps = round(
                len(recent) / (recent[-1] - recent[0])
                if recent[-1] > recent[0] else 0.0, 1)


def _decode(b):
    try:
        return b.decode("utf-8", "ignore")
    except Exception:
        return ""


def subprocess_run(cmd, timeout=300):
    import subprocess
    try:
        return subprocess.run(cmd, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, timeout=timeout)
    except Exception as e:
        print(f"[录制] 调用命令失败: {e}")
        return None
