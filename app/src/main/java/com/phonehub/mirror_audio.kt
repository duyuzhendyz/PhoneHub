package com.phonehub



import com.phonehub.PhoneHubMirrorService.Companion.TAG
import com.phonehub.PhoneHubMirrorService.Companion.AUDIO_QUEUE_CAP
import com.phonehub.PhoneHubMirrorService.Companion.MAX_CONSEC_FAIL
import com.phonehub.PhoneHubMirrorService.Companion.AUDIO_CHANNEL
import com.phonehub.PhoneHubMirrorService.Companion.AUDIO_ENCODING
import com.phonehub.PhoneHubMirrorService.Companion.AUDIO_UPLOAD_TIMEOUT_MS
import com.phonehub.PhoneHubMirrorService.Companion.AUDIO_SILENCE_PEAK
import com.phonehub.PhoneHubMirrorService.Companion.AUDIO_SILENCE_KEEPALIVE_MS
import com.phonehub.PhoneHubMirrorService.Companion.MODE_VIDEO_ONLY
import com.phonehub.PhoneHubMirrorService.Companion.mirrorMode
import com.phonehub.PhoneHubMirrorService.FramePacket
import com.phonehub.PhoneHubMirrorService.TileMeta
import com.phonehub.PhoneHubMirrorService.PcSender
import com.phonehub.PhoneHubMirrorService.AudioChunk
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.Manifest
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

    /**
     * 启动内部录音。
     *
     * 原理（逆向华为系统录屏器 confirmed）：内部录音**不是录"扬声器发出的声音"** —— 那是声波，
     * 只能靠麦克风收。正确做法是 Android 10 的 `AudioPlaybackCapture`：从 AudioFlinger 混音链路
     * 里，把各 App 的音频流在送到扬声器之前"分一路"出来。
     *
     * 关键点：**复用投屏授权拿到的那个 MediaProjection，不需要二次授权。**
     * 参数照抄系统录屏器：48kHz / 立体声 / 16bit。
     */
    @Suppress("DEPRECATION")  // addMatchingUsage 的个别 usage 常量在新 SDK 被标记弃用，语义不变
    internal fun PhoneHubMirrorService.startAudioCapture(mp: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.w(TAG, "Android ${Build.VERSION.SDK_INT} < 29，不支持 AudioPlaybackCapture")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "缺少 RECORD_AUDIO 权限，跳过内部录音")
            sendResult("未授予录音权限，本次只录画面")
            return
        }
        try {
            // 要捕获哪些类型的音频流（usage 白名单）。USAGE_MEDIA 覆盖音乐/视频，
            // GAME 覆盖游戏音效，UNKNOWN 兜住不声明 usage 的 App。
            val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_ALARM)
                .addMatchingUsage(AudioAttributes.USAGE_NOTIFICATION)
                .addMatchingUsage(AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT)
                .addMatchingUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .build()

            // 采样率回退：部分设备的高采样率采集不可用（getMinBufferSize 报错或
            // AudioRecord 初始化失败），自动回退 48000Hz，保证录音功能不失效
            var rate = currentAudioSampleRate
            var chunkBytesActual = 0          // 回退后与原率不同的块字节数
            var minBuf = try {
                AudioRecord.getMinBufferSize(rate, AUDIO_CHANNEL, AUDIO_ENCODING)
            } catch (e: Exception) {
                -1
            }
            if (minBuf <= 0 && rate != 48000) {
                Log.w(TAG, "设备不支持 ${rate}Hz 采集，内部录音回退 48000Hz")
                sendResult("设备不支持 ${rate}Hz，录音回退 48kHz")
                rate = 48000
                currentAudioSampleRate = 48000   // 同步给 postAudioStart，PC 端按实际率处理
                minBuf = AudioRecord.getMinBufferSize(rate, AUDIO_CHANNEL, AUDIO_ENCODING)
            }

            val format = AudioFormat.Builder()
                .setSampleRate(rate)
                .setChannelMask(AUDIO_CHANNEL)
                .setEncoding(AUDIO_ENCODING)
                .build()

            val frames = rate * currentAudioChunkMs / 1000
            val bytesPerFrame = 4                       // 16bit × 2 声道
            val chunkBytes = frames * bytesPerFrame
            // 缓冲给足 8 块：上传线程偶尔被 Wi-Fi 卡一下时，采样在缓冲里排队
            // 等待而不是被覆盖丢失 —— 丢样本会让录音时长变短、音画渐进不同步。
            // 缓冲大小不增加延迟：只要上传跟得上，队列始终接近空。
            val bufSize = maxOf(minBuf, chunkBytes * 8)

            var rec = try {
                AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufSize)
                    .setAudioPlaybackCaptureConfig(cfg)
                    .build()
            } catch (e: Throwable) {
                Log.w(TAG, "${rate}Hz AudioRecord 建立失败: ${e.message}")
                null
            }
            if (rec != null && rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                rec = null
            }
            if (rec == null && rate != 48000) {
                // 高采样率初始化失败，最后回退 48000Hz 再试一次
                Log.w(TAG, "${rate}Hz 初始化失败，内部录音回退 48000Hz")
                sendResult("设备不支持 ${rate}Hz，录音回退 48kHz")
                rate = 48000
                currentAudioSampleRate = 48000
                val fbFrames = rate * currentAudioChunkMs / 1000
                val fbChunk = fbFrames * 4
                val fbBuf = maxOf(
                    AudioRecord.getMinBufferSize(rate, AUDIO_CHANNEL, AUDIO_ENCODING),
                    fbChunk * 8
                )
                rec = try {
                    AudioRecord.Builder()
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(rate)
                                .setChannelMask(AUDIO_CHANNEL)
                                .setEncoding(AUDIO_ENCODING)
                                .build()
                        )
                        .setBufferSizeInBytes(fbBuf)
                        .setAudioPlaybackCaptureConfig(cfg)
                        .build()
                } catch (e: Throwable) {
                    Log.w(TAG, "48000Hz 回退也失败: ${e.message}")
                    null
                }
                if (rec != null) chunkBytesActual = fbChunk
            }
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                rec?.release()
                Log.w(TAG, "AudioRecord 初始化失败（设备不支持或被占用）")
                sendResult("内部录音不可用（本次只录画面）")
                return
            }
            val effectiveChunk = if (chunkBytesActual > 0) chunkBytesActual else chunkBytes

            audioRecord = rec
            audioBytes = 0L
            audioOkCount = 0
            audioFailCount = 0

            // 整个"通知 PC + 开始采集 + 循环推流"都放子线程：
            // postAudioStart 是网络请求，放主线程会抛 NetworkOnMainThreadException
            // （它的 message 是 null，日志里只看到"失败: null"，极难排查）。
            audioThread = Thread({
                try {
                    if (!postAudioStart()) Log.w(TAG, "通知 PC 开始录音失败，仍继续采集")
                    rec.startRecording()
                    audioRunning = true
                    Log.i(TAG, "内部录音已启动 ${currentAudioSampleRate}Hz 立体声 16bit (块 $effectiveChunk 字节)")
                    for (s in senderSnapshot()) {
                        Thread({ audioSenderLoop(s) }, "audio-send-${s.ip}").start()
                    }
                    audioLoop(rec, effectiveChunk)
                } catch (e: Throwable) {
                    Log.e(TAG, "录音线程异常: ${e.javaClass.name}: ${e.message}", e)
                }
            }, "audio-capture").also { it.start() }
        } catch (e: Throwable) {
            Log.e(TAG, "启动内部录音失败: ${e.javaClass.name}: ${e.message}", e)
            sendResult("内部录音启动失败: ${e.javaClass.simpleName}")
        }
    }

    /** 16bit PCM 的峰值（绝对值最大），用于判"这块是不是静音"。按 4 字节跨步抽样，够用且便宜。 */
    internal fun PhoneHubMirrorService.pcmPeak16(buf: ByteArray, n: Int): Int {
        var peak = 0
        var i = 0
        // 只看完整 sample（2 字节一个），跨步 4 字节（= 每两个 sample 取一个）
        while (i + 1 < n) {
            val v = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
            i += 4
        }
        return peak
    }

    internal fun PhoneHubMirrorService.audioLoop(rec: AudioRecord, chunkBytes: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buf = ByteArray(chunkBytes)
        var seq = 0L
        // ── 静音不上传的记账（见 AUDIO_SILENCE_PEAK 注释）──
        var silentSince = 0L          // 本轮静音从何时开始（0 = 当前不静音）
        var lastKeepalive = 0L
        var silentChunks = 0L
        var skippedBytes = 0L
        while (audioRunning && !Thread.currentThread().isInterrupted) {
            val n = try {
                rec.read(buf, 0, chunkBytes, AudioRecord.READ_BLOCKING)
            } catch (e: Throwable) {
                Log.w(TAG, "录音读取异常: ${e.message}")
                -1
            }
            if (n <= 0) {
                if (!audioRunning) break
                continue
            }
            // 仅画面模式：继续读取排空缓冲，但不发送、序号不前进——
            // PC 端会按时间间隔补静音，保证录制文件里音画时间轴对齐
            if (mirrorMode == MODE_VIDEO_ONLY) continue
            // ★ 2026-10-26 用户要求：「当没有音频时就不要发了，没声音发啥啊」。
            //   静音块不发（省掉常年 ~1.54 Mbps 的空转上行），但每秒发 1 块保活，
            //   让 PC 的 /audio_stream 不断流；一出声立刻恢复。
            val peak = pcmPeak16(buf, n)
            val nowMs = System.currentTimeMillis()
            if (peak <= AUDIO_SILENCE_PEAK) {
                if (silentSince == 0L) {
                    silentSince = nowMs
                    silentChunks = 0
                    Log.i(TAG, "检测到静音（峰值=$peak ≤ $AUDIO_SILENCE_PEAK）→ 暂停上传音频块")
                }
                silentChunks++
                if (nowMs - lastKeepalive >= AUDIO_SILENCE_KEEPALIVE_MS) {
                    // 保活：仍然发这一块（下游会按静音处理），只为了不断流
                    lastKeepalive = nowMs
                } else {
                    skippedBytes += n
                    if (silentChunks % 200 == 0L) {
                        Log.i(TAG, "静音中：已跳过 $silentChunks 块 / ${skippedBytes / 1024} KB"
                            + "（${(nowMs - silentSince) / 1000}s）")
                    }
                    continue
                }
            } else if (silentSince != 0L) {
                Log.i(TAG, "检测到声音（峰值=$peak）→ 恢复上传音频块"
                    + "（静音 ${(nowMs - silentSince) / 1000}s，跳过 $silentChunks 块）")
                silentSince = 0L
                silentChunks = 0
                skippedBytes = 0
                lastKeepalive = nowMs
            }
            // 分发到每台 PC 的音频队列（各自线程上传，单台卡顿不拖累其他）
            val chunk = AudioChunk(seq++, buf.copyOf(n))
            var queued = false
            for (s in senderSnapshot()) {
                if (!s.alive) continue
                if (s.audioQ.size >= AUDIO_QUEUE_CAP) s.audioQ.pollFirst()
                if (s.audioQ.offerLast(chunk)) queued = true
            }
            if (queued) {
                audioOkCount++
                audioBytes += n
                if (audioOkCount == 1 || audioOkCount % 25 == 0) {
                    Log.i(TAG, "录音已推 $audioOkCount 块 / ${audioBytes / 1024} KB")
                }
            }
        }
        Log.i(TAG, "录音线程结束 ok=$audioOkCount fail=$audioFailCount bytes=$audioBytes")
    }

    /** 每台 PC 一个音频发送线程：从自己的队列取块上传，失败只影响自己 */
    internal fun PhoneHubMirrorService.audioSenderLoop(s: PcSender) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        while (audioRunning || s.audioQ.isNotEmpty()) {
            val c = try {
                s.audioQ.pollFirst(200, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue
            if (!s.alive) break
            if (postAudioChunk(s, c.data, c.data.size, c.seq)) {
                s.consecFail.set(0)
            } else {
                s.consecFail.incrementAndGet()
                s.fail++
                s.lastErr = lastAudioErr
                val cf = s.consecFail.get()
                Log.w(TAG, "[$s] 音频上传失败($cf): $lastAudioErr")
                if (cf >= MAX_CONSEC_FAIL) {
                    s.alive = false
                    sendResult("[$s] 音频连续失败，已停止向它发送")
                    if (senders.all { !it.alive }) {
                        mainHandler.post { stopMirror() }
                    }
                    break
                }
            }
        }
    }

    internal fun PhoneHubMirrorService.stopAudioCapture() {
        audioRunning = false
        try { audioRecord?.stop() } catch (_: Throwable) {}
        try { audioThread?.interrupt() } catch (_: Throwable) {}
        audioThread = null
        try { audioRecord?.release() } catch (_: Throwable) {}
        audioRecord = null
    }

    // ───────────────────────── 反向控制（PC 鼠标 → 手机点击）─────────────────────

    internal fun PhoneHubMirrorService.postAudioStart(): Boolean {
        // ★ Round2 #1（2026-10-26）：把「手机当前到底在不在采画面 / 有几个帧上传线程」
        //   作为**诊断字段**搭在 /audio_start 的 query 上（只加参数，不改协议语义，
        //   电脑端 Flask 会忽略不认识的参数）。这样用户/PC 侧不用抓包就能确认：
        //     video_capture=1 → 手机在采画面并会上传 /upload
        //     video_capture=0 → 手机端**不产任何视频帧**（仅音频 / scrcpy 链路）
        //     uploaders=N     → 当前帧上传线程数（0 = 不可能有 /upload 流量）
        val videoCapture = if (wantsVideoCapture()) 1 else 0
        val uploaderCount = uploaders.size
        Log.i(TAG, "audio_start 上报诊断: video_capture=$videoCapture uploaders=$uploaderCount mode=$mirrorMode")
        var anyOk = false
        for (s in senderSnapshot()) {
            val ok = try {
                val conn = URL(
                    "${s.base}/audio_start?rate=$currentAudioSampleRate&ch=2&bits=16" +
                        "&mode=$mirrorMode&video_capture=$videoCapture&uploaders=$uploaderCount"
                ).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.setRequestProperty("Authorization", "Bearer ${ConnectionManager.getSecretToken()}")
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.setFixedLengthStreamingMode(0)
                val r = conn.responseCode in 200..299
                conn.disconnect()
                r
            } catch (e: Exception) {
                lastAudioErr = "${e.javaClass.name}: ${e.message}"
                Log.w(TAG, "[${s.ip}] audio_start 失败: $lastAudioErr")
                false
            }
            anyOk = anyOk || ok
        }
        return anyOk
    }

    internal fun PhoneHubMirrorService.postAudioChunk(s: PcSender, data: ByteArray, len: Int, seq: Long): Boolean {
        return try {
            val conn = URL("${s.base}/audio").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 3000
            conn.readTimeout = AUDIO_UPLOAD_TIMEOUT_MS
            conn.setRequestProperty("Authorization", "Bearer ${ConnectionManager.getSecretToken()}")
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setRequestProperty("Connection", "keep-alive")
            conn.setRequestProperty("X-Audio-Seq", seq.toString())
            conn.setFixedLengthStreamingMode(len)
            conn.outputStream.use { it.write(data, 0, len) }
            val ok = conn.responseCode in 200..299
            // 不调 disconnect()：读完响应体让 socket 回到连接池被下一块复用。
            // 每块一次 TCP 握手在 Wi-Fi 上耗时抖动大，是试听卡顿/爆音的来源之一。
            var resp: ByteArray? = null
            try {
                val stream = if (ok) conn.inputStream else conn.errorStream
                resp = stream?.use { it.readBytes() }
            } catch (_: Exception) {
            }
            if (ok) execRemoteCmds(resp)   // 仅音频模式下反向控制也走这里
            ok
        } catch (e: Exception) {
            lastAudioErr = "${e.javaClass.name}: ${e.message}"
            false
        }
    }
