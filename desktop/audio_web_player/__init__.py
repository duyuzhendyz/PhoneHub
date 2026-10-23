#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
PhoneHub · 电脑声音 → 手机 实时收听（已内嵌进桌面端）
====================================================
彻底绕开安卓端 AudioTrack/轮询那套（之前一直卡顿）。
PC 端直接抓「系统正在播放的声音」(WASAPI loopback)，
通过 WebSocket 把原始 PCM 推给手机网页，手机端用 Web Audio 播放。

  - 网页  : http://<本机局域网IP>:4598/   → 手机（浏览器或 App 内 WebView）打开即自动收听
  - 音频WS: ws://<本机局域网IP>:4599/audio → 网页内部自动连接（无需手动）

由 desktop/connection_manager.py 在启动时调用 start_audio_web_player() 拉起，
不再作为独立脚本运行。
"""
import os
import sys
import json
import time
import socket
import queue
import base64
import asyncio
import threading
import websockets
import http.server

HTTP_PORT = 4598
WS_PORT = 4599
FRAME_MS = 20          # 每片时长，约 20ms 一片

# 连续多少次读不到音频才判定设备失效（2026-10-05）。
# 一片 20ms，5 次 ≈ 100ms；调太大恢复慢，太小会被偶发抖动误触发。
_DEAD_RUN = 5

# ----------------------------------------------------------------------------
# 0) 低带宽模式（Cloudflare 隧道 / 弱网）
# ----------------------------------------------------------------------------
# 原始格式 48000Hz 立体声 int16 = 1536 kbps，手机流量走隧道时根本喂不动（卡成一片）。
# 隧道通道自动切成「单声道 24kHz」= 384 kbps（降到 1/4），局域网/ADB 保持原始格式不变。
LOW_BW_RATE = 24000
LOW_BW_CHANNELS = 1
low_bw = False

HERE = os.path.dirname(os.path.abspath(__file__))

# 与桌面端主服务共用同一份落盘日志（connection_manager 的 RotatingFileHandler 也写它）
_LOG_PATH = os.path.join(os.path.expanduser("~"), "PhoneHub", "log_desktop.txt")


def _log(msg):
    """同时打到控制台和落盘日志。

    ⚠️ 只 print 是不够的：用户在 `log_desktop.txt` 里什么都看不到 —— 而排查
    「手机到底有没有请求到电脑」恰恰只能靠这份日志（2026-09-25 踩过：
    诊断信息全在控制台，用户贴日志时一条都看不到，白加）。
    """
    try:
        sys.stdout.write(str(msg) + "\n")
        sys.stdout.flush()
    except Exception:
        pass
    try:
        import datetime
        os.makedirs(os.path.dirname(_LOG_PATH), exist_ok=True)
        with open(_LOG_PATH, "a", encoding="utf-8") as f:
            f.write("%s  %s\n" % (datetime.datetime.now().strftime("%H:%M:%S"), msg))
    except Exception:
        pass

# 封面压缩+缓存（与 58627 主通道共用同一份实现）。
# 桌面端以 desktop/ 为工作目录运行，直接 import；被当作包导入时退回 desktop.media_cover。
try:
    from media_cover import cover_data_url as _cover_data_url
except Exception:
    try:
        from desktop.media_cover import cover_data_url as _cover_data_url
    except Exception:
        _cover_data_url = None


# ----------------------------------------------------------------------------
# 1) 采集 PC 系统声（WASAPI loopback，pyaudiowpatch，写法与桌面端一致）
# ----------------------------------------------------------------------------
class Capture:
    def __init__(self):
        self.p = None
        self.stream = None
        self.rate = 48000
        self.channels = 2
        self.frames_per_buffer = int(self.rate * FRAME_MS / 1000)
        # 自愈状态（2026-10-05 加）
        # _empty_run: 连续读到「空」的次数。注意**空 ≠ 失效**：电脑静音时 WASAPI
        #   照样按 20ms 一片返回全 0 的 PCM，那是有数据的（长度对）。
        #   真正读不到东西（返回 b''）才是设备层面的问题。
        self._empty_run = 0
        self._reopen_cool = 0.0      # 上次重开时刻，用于退避
        self._fail_count = 0         # 连续重开失败次数
        self._open()

    def _open(self):
        try:
            import pyaudiowpatch as pyaudio
        except Exception as e:
            _log(f"[audio_web_player] pyaudiowpatch 不可用: {e}")
            self.stream = None
            return False
        try:
            self.p = pyaudio.PyAudio()
        except Exception as e:
            _log(f"[audio_web_player] PyAudio 初始化失败: {e}")
            self.stream = None
            return False

        try:
            try:
                dev = self.p.get_default_wasapi_loopback()
            except Exception:
                dev = self._scan_loopback(self.p)
            if dev is None:
                raise RuntimeError("找不到 WASAPI loopback 设备")

            want_rate, want_ch = 48000, 2
            try:
                self.stream = self.p.open(
                    format=pyaudio.paInt16, channels=want_ch, rate=want_rate,
                    input=True, input_device_index=dev["index"],
                    frames_per_buffer=self.frames_per_buffer)
                self.rate, self.channels = want_rate, want_ch
            except Exception:
                self.rate = int(dev["defaultSampleRate"])
                self.channels = int(dev["maxInputChannels"]) or 2
                self.frames_per_buffer = int(self.rate * FRAME_MS / 1000)
                self.stream = self.p.open(
                    format=pyaudio.paInt16, channels=self.channels, rate=self.rate,
                    input=True, input_device_index=dev["index"],
                    frames_per_buffer=self.frames_per_buffer)
            _log(f"[audio_web_player] loopback: {self.rate}Hz / {self.channels}ch  ({dev.get('name')})")
            self._fail_count = 0
            return True
        except Exception as e:
            _log(f"[audio_web_player] 采集不可用: {e}（网页仍可用，但不会出声）")
            self.stream = None
            return False

    def reopen(self, why=""):
        """丢弃旧句柄并重新打开 loopback 设备。返回是否成功。"""
        self._empty_run = 0
        # 先把旧句柄拆干净：PyAudio 对象残留会占住设备，导致重开失败
        try:
            if self.stream:
                self.stream.stop_stream()
                self.stream.close()
        except Exception:
            pass
        self.stream = None
        try:
            if self.p:
                self.p.terminate()
        except Exception:
            pass
        self.p = None
        self._reopen_cool = time.time()
        ok = self._open()
        if ok:
            _log("[audio_web_player] 采集已恢复%s" % ("（%s）" % why if why else ""))
        else:
            self._fail_count += 1
            _log("[audio_web_player] 采集重开失败（第 %d 次）%s"
                 % (self._fail_count, why))
        return ok

    @staticmethod
    def _scan_loopback(p):
        try:
            wasapi = p.get_host_api_info_by_type(pyaudio.paWASAPI)
            for i in range(wasapi["deviceCount"]):
                d = p.get_device_info_by_index(i)
                if int(d.get("maxInputChannels", 0)) > 0 and \
                   "loopback" in str(d.get("name", "")).lower():
                    return d
        except Exception:
            pass
        return None

    def read(self):
        """返回一片原始 PCM(int16) 字节。

        ⚠️ **返回 b'' 表示"设备层面读不到"**（失效），不是"这一片是静音"。
        静音时返回的是长度正常的全 0 数据。调用方据此判断要不要重开设备 ——
        以前这两种情况都返回 b''，上层分不出来，一旦设备失效就是**永久静音到重启**。

        返回 (data, dead)：
          data — PCM 字节，空则无数据可推
          dead — True 表示这次是读取异常（stream 可能已失效）
        """
        if self.stream is None:
            return b"", True
        try:
            data = self.stream.read(self.frames_per_buffer,
                                    exception_on_overflow=False)
            if not isinstance(data, (bytes, bytearray)) or len(data) == 0:
                return b"", True
            return bytes(data), False
        except Exception as e:
            _log(f"[audio_web_player] read 异常: {e}")
            # 立刻让 stream 失效，避免下一轮继续在坏句柄上空转
            try:
                if self.stream:
                    self.stream.close()
            except Exception:
                pass
            self.stream = None
            return b"", True

    def close(self):
        try:
            if self.stream:
                self.stream.stop_stream()
                self.stream.close()
        except Exception:
            pass
        try:
            if self.p:
                self.p.terminate()
        except Exception:
            pass


# ----------------------------------------------------------------------------
# 2) 广播：采集线程 → 线程安全队列 → asyncio 分发给各 WS 订阅者
# ----------------------------------------------------------------------------
audio_q = queue.Queue(maxsize=40)     # 采集线程写入（封顶≈0.8s，避免延迟累积）
subscribers = set()                    # 每个 WS 客户端一个 asyncio.Queue
running = True
capture = None
_loop = None                           # 音频服务的事件循环（供跨线程投递用）
_channel_hint = "?"                    # 桌面端当前认定的通道（connection_manager 写入）

# HTTP 拉流的广播缓冲。给「代理不支持 WebSocket」兜底：
# 用户那侧的隧道（Cloudflare 本地端口代理）能转发普通 HTTP，但 WS 升级连不上 ——
# 实测页面能打开、日志里却没有「客户端接入」。所以音频再提供一条纯 HTTP 的拉流端点，
# 只走 4598 这一个已被证明可用的端口。
_http_lock = threading.Lock()
_http_buf = bytearray()
_HTTP_BUF_MAX = 48000 * 2 * 2 * 3      # 约 3 秒（按最高格式 48k 立体声估）
_active_stream = None                 # 当前唯一"活着"的流式连接（手机重连产生的旧连接要被顶掉）


def set_channel_hint(ch):
    """由 connection_manager 在通道变化时写入，供「手机开启接收」那条日志标注当前通道。

    排查「手机到底走哪个通道」时这一项最关键：手机若以为自己在 WiFi，
    它会去连 <电脑局域网IP>:4598，而手机在外网 → 请求根本到不了电脑
    （日志里就只有采集行、没有任何 HTTP GET / 客户端接入）。
    """
    global _channel_hint
    _channel_hint = str(ch or "?")


def log_listen(on):
    """手机端开启/关闭「接收电脑声音」时记一条。

    由 connection_manager 在收到 pc_audio_listen 上报时调用，且只在开关真正变化时调用，
    所以每个收听会话在日志里就只有这一头一尾两条（原先每 5 秒一条的采集统计已去掉）。
    """
    if on:
        _log("[audio_web_player] 手机开启接收电脑声音（通道=%s）" % _channel_hint)
    else:
        _log("[audio_web_player] 手机关闭接收电脑声音")


def capture_thread():
    """采集循环，**带设备自愈**（2026-10-05 加）。

    ## 为什么要自愈
    用户反馈「电脑端音频暂停再继续就失效，休眠醒来也失效，表现为已连接但没声」。
    根因：WASAPI loopback 的端点会随播放状态/电源状态变化而失效，而这里原来
    只是个 `except: return b''` 的裸循环 —— 设备一挂就**永久静音到重启程序**。

    典型触发（都是「有概率」的）：
      - 播放器暂停/继续 → 音频端点重建，旧 stream 句柄作废
      - 笔记本休眠/唤醒 → 默认输出设备变更
      - 插拔耳机/外接显示器 → 默认设备索引变了
      - 音频服务被别的程序短暂独占

    ## 判定「失效」而不是「静音」
    静音时 WASAPI 照样按 20ms 一片返回**长度正常的全 0 PCM**，那是有数据的；
    只有 `read()` 报 dead（异常 / 返回空）才是设备层面出了问题。
      - 连续 dead ≥ `_DEAD_RUN` 次 → 判定失效，重开设备
      - 重开失败 → **指数退避**（1/2/4/8…秒，上限 30s），避免疯狂重试拖死这台 8G 的机器
    """
    global capture
    if capture is None:
        return
    while running:
        data, dead = capture.read()

        if dead:
            capture._empty_run += 1
            # 只在连续多次读不到时才动手，滤掉偶发的一次抖动
            if capture._empty_run >= _DEAD_RUN:
                # 退避：离上次重开不够久就再等等，别把 CPU 烧在重试上
                cool = min(30.0, 1.0 * (2 ** min(capture._fail_count, 5)))
                if time.time() - capture._reopen_cool >= cool:
                    capture.reopen("连续 %d 次读不到音频" % capture._empty_run)
            time.sleep(0.05)
            continue

        capture._empty_run = 0
        if not data:
            time.sleep(0.01)
            continue
        if low_bw:
            data = _to_low_bw(data, capture.rate, capture.channels)
            if not data:
                continue
        try:
            audio_q.put_nowait(data)
        except queue.Full:
            pass


def out_format():
    """当前**实际推给手机**的格式。

    低带宽模式下是转换后的格式（单声道 24kHz），不是采集设备的原始格式 ——
    config 帧必须报这个，否则网页会按错误的采样率/声道数去解。
    """
    if low_bw:
        return LOW_BW_RATE, LOW_BW_CHANNELS
    if capture is None:
        return 48000, 2
    return capture.rate, capture.channels


def _to_low_bw(data, src_rate, src_ch):
    """采集的原始 PCM(int16) → 单声道 24kHz int16。

    先按声道下混，再重采样。48000→24000 是整数倍，用相邻样本平均做抗混叠抽取
    （直接丢点会把高频折叠成刺耳噪声）。没有 numpy 就原样返回，宁可不降也不要出声变味。
    """
    try:
        import numpy as np
    except Exception:
        return data
    try:
        a = np.frombuffer(data, dtype="<i2")
        if a.size < src_ch:
            return b""
        frames = a.size // src_ch
        a = a[:frames * src_ch].reshape(frames, src_ch)
        mono = a.mean(axis=1) if src_ch > 1 else a[:, 0].astype(np.float32)
        if src_rate != LOW_BW_RATE and frames > 0:
            if src_rate % LOW_BW_RATE == 0:
                k = src_rate // LOW_BW_RATE
                n = frames // k
                if n > 0:
                    mono = mono[:n * k].reshape(n, k).mean(axis=1)
            else:
                n = int(frames * LOW_BW_RATE / src_rate)
                if n > 0:
                    idx = (np.arange(n) * (src_rate / float(LOW_BW_RATE))).astype(np.int64)
                    mono = mono[np.clip(idx, 0, frames - 1)]
        return np.clip(mono, -32768, 32767).astype("<i2").tobytes()
    except Exception:
        return data


# 低带宽模式防抖：通道判定有时会在 Cloudflare↔ADB/WiFi 之间抖（隧道转发到本机 127.0.0.1 的
# 某次请求没带 X-Channel 被误判），若每次抖动都立刻切音频格式，客户端缓冲被反复清空 → 静音。
# 目标状态稳定保持 5 秒才真正切换，抖动被吸收。
_low_bw_req = None
_low_bw_timer = None
_low_bw_initialized = False   # 首次通道判定：立即生效，不做 5s 防抖


def set_low_bandwidth(on):
    """由 connection_manager 在通道切换时调用（Cloudflare 隧道 → True）。

    已连上的 WS 客户端会立刻收到一帧新的 config，网页侧 ensureCtx/setupGraph 会按新格式
    重建音频图，不需要断开重连。

    注意「首次判定立即生效」：避免启动期出现 48k↔24k 的格式切换。那种切换会让网页
    在「用户手势窗口之外」重建 AudioContext，新 context 无法 resume() → 永久静音
    （2026-09-25 实测：加了 5s 防抖后，启动先 48k 后 24k，手机端从第二次 config 起就再没声）。
    后续的真实抖动仍走 5s 防抖吸收。
    """
    global low_bw, _low_bw_req, _low_bw_timer, _low_bw_initialized
    on = bool(on)
    if _low_bw_req == on:
        return
    if not _low_bw_initialized:
        # 首次确定通道：立刻生效，给手机一个稳定的初始格式（不再有启动期 48k→24k 切换）
        _low_bw_initialized = True
        _low_bw_req = on
        _apply_low_bw(on)
        return
    _low_bw_req = on
    if _low_bw_timer is not None:
        try:
            _low_bw_timer.cancel()
        except Exception:
            pass
    _low_bw_timer = threading.Timer(5.0, _apply_low_bw, args=(on,))
    try:
        _low_bw_timer.daemon = True
    except Exception:
        pass
    _low_bw_timer.start()


def _apply_low_bw(on):
    global low_bw, _low_bw_req
    try:
        if _low_bw_req != on:
            return   # 防抖窗口内又有新请求，等新的定时器
    except Exception:
        pass
    if on == low_bw:
        return
    low_bw = on
    _log("[audio_web_player] 低带宽模式: %s"
          % ("开（单声道 24kHz，约 384 kbps）" if on else "关（原始格式）"))

    def _notify():
        try:
            rate, ch = out_format()
            frame = json.dumps({"type": "config", "rate": rate, "channels": ch, "fmt": "int16"})
            for q in list(subscribers):
                try:
                    q.put_nowait(frame)
                except asyncio.QueueFull:
                    pass
        except Exception:
            pass

    try:
        if _loop is not None and not _loop.is_closed():
            _loop.call_soon_threadsafe(_notify)
    except Exception:
        pass


async def pump():
    loop = asyncio.get_event_loop()
    while running:
        data = await loop.run_in_executor(None, audio_q.get)
        for q in list(subscribers):
            try:
                q.put_nowait(data)
            except asyncio.QueueFull:
                pass
        # 同时喂给 HTTP 拉流缓冲（隧道下 WebSocket 不可用时走这条路）
        try:
            with _http_lock:
                _http_buf.extend(data)
                if len(_http_buf) > _HTTP_BUF_MAX:
                    del _http_buf[:len(_http_buf) - _HTTP_BUF_MAX]
        except Exception:
            pass


# ----------------------------------------------------------------------------
# 2.5) 当前播放媒体信息（winsdk，写法与桌面端 connection_manager 一致）
# ----------------------------------------------------------------------------
latest_media = {}
media_dirty = False      # 曲目内容（标题/艺术家/专辑/封面）变化 → 推完整帧
status_dirty = False     # 仅播放状态(playing/paused/stopped)变化 → 推轻量帧
last_status = None
_media_lock = threading.Lock()


def _img_mime(b):
    if b[:3] == b"\xff\xd8\xff":
        return "image/jpeg"
    if b[:8] == b"\x89PNG\r\n\x1a\n":
        return "image/png"
    if b[:4] == b"RIFF" and b[8:12] == b"WEBP":
        return "image/webp"
    return "image/jpeg"


def get_media_info():
    try:
        import asyncio
        import winsdk.windows.media.control as wmc
        from winsdk.windows.storage.streams import DataReader

        async def _get():
            sessions = await wmc.GlobalSystemMediaTransportControlsSessionManager.request_async()
            session = sessions.get_current_session()
            if not session:
                return None
            props = await session.try_get_media_properties_async()
            thumb_url = ""
            if props.thumbnail:
                try:
                    stream = await props.thumbnail.open_read_async()
                    if stream.size > 0:
                        reader = DataReader(stream)
                        await reader.load_async(stream.size)
                        # 用 unconsumed_buffer_length 取实际可读字节，避免 size 误报导致读空
                        data = bytearray(reader.unconsumed_buffer_length)
                        reader.read_bytes(data)
                        reader.detach_stream()
                        reader.close()
                        stream.close()
                        data = bytes(data)
                        # 统一走 media_cover：压缩到 256px 长边 + 按曲目缓存。
                        # 原先每次都把封面原图 base64 编码后整段推送，同一首歌每 2 秒重编一次，
                        # 是「封面加载慢」的主因之一。
                        if _cover_data_url is not None:
                            thumb_url = _cover_data_url(
                                data, props.title or "", props.artist or "",
                                props.album_title or "")
                        if not thumb_url:
                            mime = _img_mime(data)
                            thumb_url = "data:%s;base64,%s" % (
                                mime, base64.b64encode(data).decode("ascii"))
                except Exception:
                    pass
            status = ("playing"
                      if session.get_playback_info().playback_status
                      == wmc.GlobalSystemMediaTransportControlsSessionPlaybackStatus.PLAYING
                      else "paused")
            return {
                "title": props.title or "",
                "artist": props.artist or "",
                "album": props.album_title or "",
                "thumbnail": thumb_url,
                "status": status,
            }
        return asyncio.run(_get())
    except Exception as e:
        _log(f"[audio_web_player] 获取媒体信息失败: {e}")
        return None


def media_thread():
    last_core = None   # (title, artist, album, thumbnail) 用于判断是否换曲
    global media_dirty, status_dirty, last_status
    import concurrent.futures as _cf
    while running:
        info = None
        try:
            with _cf.ThreadPoolExecutor(max_workers=1) as _ex:
                info = _ex.submit(get_media_info).result(timeout=3)
        except Exception:
            info = None
        if info is None:
            info = {"title": "未检测到媒体播放", "artist": "", "album": "",
                    "thumbnail": "", "status": "stopped"}
        with _media_lock:
            core = (info.get("title"), info.get("artist"),
                    info.get("album"), info.get("thumbnail"))
            if core != last_core:            # 换曲 → 推完整帧（含封面）
                latest_media.clear()
                latest_media.update(info)
                media_dirty = True
                last_core = core
            if info.get("status") != last_status:   # 仅状态变化 → 推轻量帧
                status_dirty = True
                last_status = info.get("status")
        time.sleep(2)


async def media_pump():
    global media_dirty, status_dirty, last_status
    while running:
        with _media_lock:
            md = media_dirty
            media_dirty = False
            sd = status_dirty
            status_dirty = False
            full = dict(latest_media) if latest_media else None
            st = last_status
        if md and full:                       # 换曲：完整帧（带封面）
            try:
                payload = json.dumps({"type": "media_info", **full}, ensure_ascii=False)
            except Exception:
                payload = None
            if payload:
                for q in list(subscribers):
                    try:
                        q.put_nowait(payload)
                    except asyncio.QueueFull:
                        pass
        elif sd:                              # 仅状态变化：极轻量帧，不附带封面
            try:
                payload = json.dumps({"type": "media_status", "status": st}, ensure_ascii=False)
            except Exception:
                payload = None
            if payload:
                for q in list(subscribers):
                    try:
                        q.put_nowait(payload)
                    except asyncio.QueueFull:
                        pass
        await asyncio.sleep(0.3)


# ----------------------------------------------------------------------------
# 3) WebSocket 推流（端口 4599）
# ----------------------------------------------------------------------------
async def ws_handler(websocket, path=None):
    _rate, _ch = out_format()
    cfg = json.dumps({
        "type": "config",
        "rate": _rate,
        "channels": _ch,
        "fmt": "int16",
    })
    await websocket.send(cfg)
    q = asyncio.Queue(maxsize=60)
    subscribers.add(q)
    # 新客户端连上立即补发当前已知媒体信息（避免错过首推 / 曲目未变时看不到）
    with _media_lock:
        if latest_media:
            try:
                await websocket.send(
                    json.dumps({"type": "media_info", **latest_media}, ensure_ascii=False))
            except Exception:
                pass
    # 记下 path 与来源：隧道若把端口前缀带进来（/4599/audio），这里能直接看出来
    try:
        _peer = websocket.remote_address
    except Exception:
        _peer = None
    _log(f"[audio_web_player] 客户端接入（path={path} 来自 {_peer} 当前 {len(subscribers)}）")
    try:
        while True:
            try:
                data = await asyncio.wait_for(q.get(), timeout=3.0)
            except asyncio.TimeoutError:
                # 电脑静音/采集端暂时无块时也发心跳：否则手机端 8s 看门狗会把
                # 正常空闲连接误判为断线，每 10s 新建一个 WS，旧连接还留在 subscribers。
                await websocket.send('{"type":"heartbeat"}')
                continue
            await websocket.send(data)        # 二进制 PCM
    except websockets.ConnectionClosed:
        pass
    finally:
        subscribers.discard(q)
        _log(f"[audio_web_player] 客户端断开（剩余 {len(subscribers)}）")


# ----------------------------------------------------------------------------
# 4) HTTP 提供网页（端口 4598）
# ----------------------------------------------------------------------------
class HttpHandler(http.server.BaseHTTPRequestHandler):
    # HTTP/1.1 + chunked 是流式传输的关键：HTTP/1.0 无 Content-Length 时，
    # 某些代理会等连接结束才把响应交给手机，页面就会"一坨一坨"收到。
    protocol_version = "HTTP/1.1"

    def do_GET(self):
        # 关键诊断：手机那边到底有没有请求到这台电脑。
        # 以前这里完全静音，导致"没声音"分不清是【网页没连上来】还是【连上了但没声】。
        # 隧道是「本地端口代理」形式时 PC 应该看到 GET /；若看到 GET /4598/ 说明
        # 代理没剥掉端口前缀（下面顺带兼容这种情况）。
        raw_path = self.path.split('?')[0]
        _query = self.path[len(raw_path):]      # 查询串（含前导 ?），/audio?ms= 用得上
        try:
            _log(f"[audio_web_player] HTTP GET {self.path} ← {self.client_address[0]}")
        except Exception:
            pass
        # 兼容「端口前缀没被剥掉」的代理：/4598、/4598/、/4598/audio → /、/、/audio
        path = raw_path.rstrip('/') or '/'
        if path == '/4598' or path.startswith('/4598/'):
            path = path[len('/4598'):] or '/'
        if path in ("", "/", "/index.html"):
            try:
                with open(os.path.join(HERE, "index.html"), "rb") as f:
                    body = f.read()
            except Exception:
                self.send_error(404, "index.html not found")
                return
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        elif path in ("/config", "/audio/config"):
            # HTTP 拉流模式下网页拿不到 WS 的 config 帧，用它问格式
            rate, ch = out_format()
            body = json.dumps({"type": "config", "rate": rate,
                               "channels": ch, "fmt": "int16"}).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)
        elif path in ("/audio", "/audio/chunk"):
            self._serve_audio(_query)
        elif path == "/audio/stream":
            self._serve_audio_stream()
        else:
            self.send_error(404)

    def _serve_audio(self, query=""):
        """HTTP 拉流端点：攒够约 1.2 秒音频就返回，网页侧用 fetch 循环拉。

        只走 4598 一个端口 —— 代理不支持 WebSocket 时的唯一出路。
        块不能太小：隧道下每次往返几百毫秒，块越小 RTT 吃掉的吞吐比例越大（会一卡一卡）。
        （与 WS 客户端共用同一条采集流；两种客户端同时连会各拿到一部分数据，属预期。）
        """
        try:
            rate, ch = out_format()
            ms = 1200
            if "ms=" in query:
                try:
                    ms = max(200, min(4000, int(query.split("ms=")[1].split("&")[0])))
                except Exception:
                    pass
            want = max(4096, int(rate * (ms / 1000.0) * ch * 2))
        except Exception:
            want = 57600
        deadline = time.time() + 2.5
        body = b""
        while time.time() < deadline:
            with _http_lock:
                if len(_http_buf) >= want:
                    body = bytes(_http_buf[:want])
                    del _http_buf[:want]
                    break
            time.sleep(0.03)
        if not body:
            with _http_lock:
                if _http_buf:
                    body = bytes(_http_buf)
                    _http_buf.clear()
        if not body:
            self.send_response(204)
            self.send_header("Content-Length", "0")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def _serve_audio_stream(self):
        """持续流式下发 PCM：**一条长连接，不再一问一答**（首选方案）。

        按块拉取时，每一次 HTTP 往返（隧道下常常几百毫秒）都是一段「没有数据的空档」，
        缓冲一空就卡 —— 用户实测就是"一卡一卡"。改成一条连接连续下发，间隙消失。
        不设 Content-Length，浏览器会边收边给（HTTP/1.0 以连接关闭表示结束）。
        网页侧用 `response.body.getReader()` 逐块读；读不到就退回 `_serve_audio` 轮询。
        """
        try:
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Cache-Control", "no-store, no-transform")
            self.send_header("X-Accel-Buffering", "no")   # 有的代理默认缓冲，显式关掉
            self.send_header("Connection", "keep-alive")
            self.send_header("Transfer-Encoding", "chunked")
            self.end_headers()
            # ⚠️ 关键：wfile 是带缓冲的，end_headers() 只把响应头写进缓冲区，
            # 不 flush 的话头会一直卡着，直到第一个音频块被写出才跟着发出去。
            # 流启动时 _http_buf 通常是空的（最多攒 3 秒），于是头永远发不出去 →
            # 浏览器 fetch 的 promise 永远不 resolve → 手机端没声音且无法回退。
            # 必须在 end_headers 之后立刻 flush，让响应头第一时间出去。
            self.wfile.flush()
        except Exception:
            return
        _log("[audio_web_player] 流式音频客户端接入")
        global _active_stream
        # 只保留最新一条流式连接：手机重连/切后台会再发一条 /audio/stream，
        # 旧的那条若不退出会和新的抢同一份 _http_buf，把活连接饿死 → 没声。
        # 新连接接入时把 _active_stream 指向自己，旧连接的循环下一轮看到
        # 「self 已不是最新」就主动退出。
        # 给连接加写超时：正常流式客户端每 10~40ms 就读，绝不会触发；
        # 只有"僵尸连接写不出去"（对端不再读、缓冲写满）才会超时 —— 那时
        # write 抛异常 → 退出，守卫才能真正生效（否则会卡在 write 里回不到循环判断）。
        try:
            self.connection.settimeout(4.0)
        except Exception:
            pass
        _active_stream = self
        try:
            while running and _active_stream is self:
                body = None
                with _http_lock:
                    if _http_buf:
                        # 固定小块 + chunked：避免一次写几百 KB，代理/手机只在攒满后才交付。
                        body = bytes(_http_buf[:4096])
                        del _http_buf[:len(body)]
                if body:
                    try:
                        self.wfile.write(("%x\r\n" % len(body)).encode("ascii"))
                        self.wfile.write(body)
                        self.wfile.write(b"\r\n")
                        self.wfile.flush()
                    except Exception:
                        # 客户端断开（写不进去了）→ 直接退出，别空转占着缓冲
                        break
                    # 384kbps 时 4096B 约 85ms，连续小块能把抖动压下去。
                    time.sleep(0.01)
                else:
                    time.sleep(0.04)
        except Exception:
            pass
        finally:
            if _active_stream is self:
                _active_stream = None
            _log("[audio_web_player] 流式音频客户端断开")

    def log_message(self, *args):
        pass


# ----------------------------------------------------------------------------
# 5) 启动
# ----------------------------------------------------------------------------
def lan_ips():
    ips = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ips.append(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    return ips


async def main():
    global capture, _loop
    _loop = asyncio.get_event_loop()
    capture = Capture()
    # 启动期就采集不到也要说出来（以前只有「读的时候」才有机会打日志，
    # 结果是「手机一直连着但没声」时日志里一片空白，根本看不出断在哪一环）
    if capture.stream is None:
        _log("[audio_web_player] ⚠️ 启动时未能打开音频采集，将持续重试"
             "（手机会显示已连接但没声音）")
    threading.Thread(target=capture_thread, daemon=True).start()
    asyncio.ensure_future(pump())
    threading.Thread(target=media_thread, daemon=True).start()
    asyncio.ensure_future(media_pump())

    # 网页服务（线程）
    httpd = http.server.ThreadingHTTPServer(("0.0.0.0", HTTP_PORT), HttpHandler)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()

    _log("=" * 50)
    _log("电脑声音 → 手机 网页服务已启动（内嵌）")
    for ip in lan_ips():
        _log(f"  手机打开: http://{ip}:{HTTP_PORT}/")
    _log(f"  本机调试      : http://127.0.0.1:{HTTP_PORT}/")
    _log(f"  (音频 WS 在端口 {WS_PORT})")
    # 有这行才说明跑的是「隧道下走 HTTP 拉流」这版；看不到就是旧代码没重启
    _log(f"  拉流端点      : /config 与 /audio（隧道下 WebSocket 不通时走这条）")
    _log("=" * 50)

    async with websockets.serve(ws_handler, "0.0.0.0", WS_PORT):
        await asyncio.Future()      # 永久运行


def start_audio_web_player():
    """在独立守护线程中拉起「电脑声音→手机」网页服务（HTTP 4598 / WS 4599）。

    由 desktop/connection_manager.py 启动时调用，替代原先独立的测试脚本。
    """
    t = threading.Thread(target=_serve, daemon=True)
    t.start()


def _serve():
    try:
        asyncio.run(main())
    except Exception as e:
        _log(f"[audio_web_player] 启动失败: {e}")
