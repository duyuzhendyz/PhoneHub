package com.phonehub



import com.phonehub.PhoneHubMirrorService.Companion.TAG
import com.phonehub.PhoneHubMirrorService.Companion._resultFlow
import com.phonehub.PhoneHubMirrorService.Companion.UPLOAD_THREADS
import com.phonehub.PhoneHubMirrorService.Companion.BATCH_MAX_BYTES
import com.phonehub.PhoneHubMirrorService.Companion.BATCH_MAX_COUNT
import com.phonehub.PhoneHubMirrorService.Companion.MAX_CONSEC_FAIL
import com.phonehub.core.model.FramePacket
import com.phonehub.core.model.TileMeta
import com.phonehub.PhoneHubMirrorService.PcSender
import com.phonehub.core.model.AudioChunk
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

    internal fun PhoneHubMirrorService.startUploaders() {
        uploadersRunning = true
        // ⚠️⚠️ H.264 必须**单线程按序**发送（2026-10-19，修「省流量档+开 H.264 画面严重撕裂」）。
        //
        // 根因：H.264 是**时间维度**有状态编码（P 帧引用前面的帧），而这里原来为 JPEG
        // 起的 UPLOAD_THREADS=3 个线程是**并发**的，每个线程各自攒批、各自 POST。
        //   · 线程 A 从队列取出第 N 帧，线程 B 同时取出第 N+1 帧；
        //   · 两个请求并发发出，谁先到电脑端取决于网络 → **帧到达顺序被破坏**；
        //   · ffmpeg 收到一个「引用帧还没到」的 P 帧 → 解出来的就是撕裂/花屏，
        //     一直错到下一个 I 帧（默认 1 秒）才恢复。
        // JPEG 每帧独立、乱序无害，所以多线程并行是划算的；H.264 乱序是**硬伤**。
        //
        // 省流量档帧极小（约 13KB/帧），3 个线程几乎每帧都各抢一帧、竞争最激烈，
        // 所以撕裂在这个档位表现得最严重（实测 27fps 但画面稀烂）。
        //
        // 修法：H.264 只起 **1 个**上传线程，帧严格按队列顺序出网，顺序天然守恒。
        val threadsPerPc = if (usingH264) 1 else UPLOAD_THREADS
        Log.i(TAG, "上传线程/台 PC = $threadsPerPc" + if (usingH264) "（H.264 单线程保序）" else "（JPEG 多线程并行）")
        for (s in senderSnapshot()) {
            for (i in 0 until threadsPerPc) {
                val t = Thread({
                    // ★ 2026-10-28：上传线程也提优先级。
                    //   切应用/播视频时系统抢占 CPU，上传线程拿不到时间片 →
                    //   发送队列（SEND_QUEUE_CAP）堆满 → **丢帧**（表现为 fps 掉到 20~30）。
                    //   网络 IO 本身不费 CPU，这里要的是"及时被调度去发"。
                    try {
                        android.os.Process.setThreadPriority(
                            android.os.Process.THREAD_PRIORITY_DISPLAY)
                    } catch (_: Exception) {
                    }
                    uploadLoop(s)
                }, "mirror-upload-${s.ip}-$i")
                t.isDaemon = true
                t.start()
                uploaders.add(t)
            }
        }
    }

    internal fun PhoneHubMirrorService.uploadLoop(s: PcSender) {
        // ⚠️⚠️ 批状态必须**每个上传线程各有一份**（局部变量）。
        //    原来用类字段共享，3 个线程互相清空对方正在用的列表，
        //    触发 `NoSuchElementException: List is empty` 直接把进程崩掉
        //    （实测挂了三次，见 logcat crash）。局部变量天然线程安全。
        val batch = ArrayList<FramePacket>(BATCH_MAX_COUNT)
        val bytesRef = IntArray(1)
        val keyRef = BooleanArray(1)

        while (uploadersRunning || s.frameQ.isNotEmpty()) {
            val p = try {
                // ⚠️ 超时必须很短（2026-10-18 踩坑）：
                // 原来用 200ms，配合"攒批"会变成**每 200ms 才发一批**
                // → 实测帧率崩到 5.4fps。改成 3ms：队列空时快速返回。
                s.frameQ.pollFirst(3, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            }
            if (p == null) {
                // 队列空了：手上还有攒的批就发出去（避免画面停住）
                if (batch.isNotEmpty()) {
                    flushH264Batch(s, batch, bytesRef, keyRef)
                    if (!s.alive) return
                }
                continue
            }

            // ══════════════════════════════════════════════════════════
            // 【NAL 批量合并，2026-10-18】
            // 编码器一次 dequeue 常常只吐出一小段 NAL（几十~几百字节），
            // 如果每段都发一个 HTTP 请求，请求头（几百字节）开销比数据本身还大，
            // 实测每帧 110~135KB 里绝大部分是这种开销。
            //
            // 做法：H.264 片段先攒进 batch，把**队列里已经现成的**数据顺手合并，
            // 攒够上限就合成**一个**请求发出。⚠️ 绝不主动等待（见下面的实现注释）。
            //   · 攒够 BATCH_MAX_BYTES（够大能摊薄头开销）
            //   · 攒够 BATCH_MAX_COUNT 段
            //   · 队列空了 / 遇关键帧 → 立刻发（保证低延迟与快速起解）
            //   · 这批含关键帧（必须尽快送达，电脑端才能起解）
            // ⚠️ 不能用"队列空了就发"：60fps 下队列几乎总是空的，
            //    那样等于没批量，回到每段一个请求的老问题。
            if (p.isH264) {
                // ══════════════════════════════════════════════════════════
                // 【P0-4】X-Key 必须按**批次首帧**的真实 isKeyFrame 上报。
                //
                // 老代码：`if (p.isKey) keyRef[0] = true` —— 这是个「只置不清」
                // 的粘滞开关。而 keyRef 是**跨批次**复用的同一个数组（在
                // uploadLoop 开头声明，flushH264Batch 里才清零）：
                //   · 批 A 含一个关键帧 → keyRef[0]=true，flush 时清零；
                //   · 但若批 A 因为某种原因没走 flush（例如中途 return），
                //     或首帧就是关键帧、后续追加的 P 帧把 keyRef 留在 true，
                //     下一批全 P 帧的请求也会带 X-Key: 1。
                //
                // 后果（PC 端 ffmpeg）：收到重复的 SPS/PPS + 声称是关键帧的
                // P 帧，`_h264_start_locked` 认为「分辨率/参数集变化」而重建
                // 解码进程，已经缓冲的帧全部作废 → 表现为周期性丢帧、画面
                // 一顿一顿，/status 的 live.fps 系统性偏低。
                //
                // 现在：keyRef[0] 只在**批次为空时**（即首帧）按首帧真实值
                // 初始化，追加帧一律不再改写；flush 后清零的语义不变。
                // 这样「本批是否含关键帧」= 首帧是否为关键帧，与
                // 「关键帧单独发」的合并规则自洽（合并只在遇关键帧时 break，
                // 所以一个批次里最多只有首帧可能是关键帧）。
                // ══════════════════════════════════════════════════════════
                val isFirstInBatch = batch.isEmpty()
                batch.add(p)
                bytesRef[0] += p.data.size
                if (isFirstInBatch) {
                    // 首帧决定本批的 X-Key（关键帧自带 SPS/PPS，必须尽快送达）
                    keyRef[0] = p.isKey
                }

                // ══════════════════════════════════════════════════════
                // 攒批策略（2026-10-18 二次修正）
                //
                // 第一版靠"等 4ms"攒批 → 实测帧率反而掉到 9.8fps：
                // 因为每个上传线程都在**串行等待**，攒批时间直接变成了发送间隔。
                //
                // 现在的做法：**永不主动等待**，只把"已经躺在队列里"的数据顺带合并。
                //   · 队列里还有货 → 继续合并（不花额外时间，本来就该发）
                //   · 队列空了      → 立刻把手上这批发出去
                // 这样批量只是"顺手多拿几段"，不会给发送路径增加任何延迟。
                // 只有攒够上限或遇关键帧时才提前结束合并。
                while (batch.size < BATCH_MAX_COUNT && bytesRef[0] < BATCH_MAX_BYTES) {
                    val nx = s.frameQ.peekFirst() ?: break
                    if (!nx.isH264) break          // 后面是 JPEG 帧，留给下一轮
                    if (nx.isKey) break            // 关键帧单独发，尽快送达
                    s.frameQ.pollFirst() ?: break
                    batch.add(nx)
                    bytesRef[0] += nx.data.size
                }
                // ⚠️ 不用等：上面要么队列已空、要么已达上限，现在发都是最优时机
                if (batch.isNotEmpty()) {
                    flushH264Batch(s, batch, bytesRef, keyRef)
                    if (!s.alive) return
                }
                continue
            }

            val t0 = SystemClock.elapsedRealtime()
            val err = uploadFrame(s, p.data, p.tsMs, p.seq, p.tiles, false, false)
            handleUploadResult(s, err, SystemClock.elapsedRealtime() - t0)
            if (!s.alive) return
        }
    }

    /** 上传结果的统一处理（成功/失败计数、连续失败停机）。 */
    internal fun PhoneHubMirrorService.handleUploadResult(s: PcSender, err: String?, dt: Long) {
        if (err == null) {
            msUpload = dt
            okCount++
            s.ok++
            s.consecFail.set(0)
        } else {
            failCount++
            s.fail++
            s.consecFail.incrementAndGet()
            s.lastErr = err
            val cf = s.consecFail.get()
            if (cf == 1 || cf % 30 == 0) {
                sendResult("[$s] 上传失败($cf 次): $err")
            }
            if (cf >= MAX_CONSEC_FAIL) {
                s.alive = false
                sendResult("[$s] 连续失败 $cf 次，已停止向它发送")
                if (senders.all { !it.alive }) {
                    sendResult("所有电脑都失联，停止投屏。最后错误: $err")
                    mainHandler.post { stopMirror() }
                }
            }
        }
    }

    /**
     * POST 一帧到指定 PC。返回 null 表示成功。
     *
     * [tiles] 非 null 表示 body 是**瓦片包**（只含变化区域），此时带上 `X-Tiles`
     * 元信息头，电脑端据此把瓦片贴回它自己的帧缓冲；为 null 则是整帧 JPEG（老行为）。
     *
     * 不调用 disconnect()：把响应体读完再关流，让 socket 回到 keep-alive
     * 连接池被下一帧复用，省掉每帧一次 TCP 三次握手。
     */
    internal fun PhoneHubMirrorService.uploadFrame(
        s: PcSender, data: ByteArray, tsMs: Long, seq: Long, tiles: TileMeta?,
        isH264: Boolean = false, isKey: Boolean = false
    ): String? {
        val t0 = SystemClock.elapsedRealtime()      // RTT 起点（自适应码率用）
        return try {
            val conn = URL("${s.base}/upload").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            // 5423 已加鉴权：与主服务同一个 token
            conn.setRequestProperty("Authorization", "Bearer ${ConnectionManager.getSecretToken()}")
            conn.setRequestProperty("Connection", "keep-alive")
            conn.setRequestProperty("X-Capture-Ts", tsMs.toString())
            conn.setRequestProperty("X-Seq", seq.toString())
            conn.setRequestProperty("X-Ctrl", if (ctrlReady()) "1" else "0")
            // ★ 2026-10-28：流纪元 + 单调微秒（借鉴 LinkOS 的 generation / timeUs）。
            //   · X-Gen：每建一次虚拟屏 +1。PC 端据此丢弃"重建前那一刻还在路上"的旧帧，
            //     否则切清晰度瞬间会把旧帧贴到新底图上（画面花一下）。
            //   · X-Ts-Us：用 elapsedRealtimeNanos（**开机以来单调**），不是墙钟 ——
            //     墙钟会被 NTP 校时拉跳，算单向延迟会算出负数。X-Capture-Ts 保留给老 PC 端。
            conn.setRequestProperty("X-Gen", streamGeneration.toString())
            conn.setRequestProperty("X-Ts-Us",
                (SystemClock.elapsedRealtimeNanos() / 1000L).toString())
            if (isH264) {
                // H.264 裸流片段（Annex-B）。电脑端据此走 ffmpeg 解码。
                // X-Key=1 表示这段是关键帧（自带 SPS/PPS，可从它起解）。
                conn.setRequestProperty("Content-Type", "application/x-ph-h264")
                conn.setRequestProperty("X-H264", "1")
                conn.setRequestProperty("X-Key", if (isKey) "1" else "0")
                // ══════════════════════════════════════════════════════════
                // 【P0-5】X-Frame-W/H 必须报**编码器实际输出**尺寸。
                //
                // 老代码用的是 `H264Encoder.alignedW(capW)` —— 静态按采集尺寸
                // 算 4 对齐。方向是对的（AGENTS.md 硬性要求：540x1170 必须报
                // 540x1168），但有两个隐患：
                //  · capW/capH 是**采集**尺寸，编码器实例重建/回退后可能与
                //    真实输出不一致（例如上一次投屏的残留值、或 teardown 之后
                //    还残留一个帧在队列里被发出）；
                //  · 它拿不到「编码器到底有没有成功 configure」这个事实 ——
                //    编码器没起来时也会报一个看似合法的尺寸。
                //
                // 现在：优先从**存活的编码器实例**取 configure 时记下的对齐值
                // （h264 != null 时一定非 0，因为 outW/outH 在 configure 成功后才赋值）；
                // 取不到才回退到静态 alignedW/H，最后兜底采集尺寸。
                // 三选一保证永不为 0 —— 报 0 会让 PC 端 _h264_push 直接跳过
                // （没有分辨率信息，先跳过），表现为"有数据没画面"。
                // ══════════════════════════════════════════════════════════
                val encW = h264?.alignedOutW() ?: 0
                val encH = h264?.alignedOutH() ?: 0
                val frameW = if (encW > 0 && encH > 0) encW else H264Encoder.alignedW(capW)
                val frameH = if (encW > 0 && encH > 0) encH else H264Encoder.alignedH(capH)
                conn.setRequestProperty("X-Frame-W", frameW.toString())
                conn.setRequestProperty("X-Frame-H", frameH.toString())
            } else {
                conn.setRequestProperty("Content-Type", "image/jpeg")
                // 增量帧：带上瓦片布局。头长度有限（几百块 → 几 KB），远小于 body，安全。
                if (tiles != null) {
                    conn.setRequestProperty("X-Tiles", tiles.headerValue())
                    conn.setRequestProperty("X-Tile-Format", "jpeg")
                }
            }
            conn.setFixedLengthStreamingMode(data.size)
            conn.outputStream.use { it.write(data) }

            val code = conn.responseCode
            val t1 = SystemClock.elapsedRealtime()
            // ★ 2026-10-28：先把流控头读掉（积压水位 / 是否需要关键帧）。
            //   必须在读 body 之前拿头：HttpURLConnection 读流之后部分头仍可读，
            //   但先读语义更清楚，也不受 body 是否为空影响。
            applyFlowFeedback(conn)
            var resp: ByteArray? = null
            try {
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                resp = stream?.use { it.readBytes() }
            } catch (_: Exception) {
            }
            if (code in 200..299) {
                execRemoteCmds(resp)   // 反向控制命令搭响应的顺风车
                // ═══ 自适应码率的探针（2026-10-18）═══
                // measureRtt() 记录这一次请求的 RTT；
                // maybeAdaptBitrate() 据此加减码率。拆成两步是为了"测量"和"决策"
                // 可以分别观察（出问题一眼看出是哪一环）。
                measureRtt(t0, t1)
                maybeAdaptBitrate()
                null
            } else if (code == 409) {
                // 电脑端说"没有底图可贴"（它刚起来 / 尺寸对不上）。
                // 这不是失败：把 sentFullFrame 清掉，下一帧就会发整帧把底图建起来。
                // 返回 null 让统计里不算失败，避免界面上一片红字。
                sentFullFrame = false
                Log.i(TAG, "PC 缺少底图，下一帧改发整帧")
                null
            } else "HTTP $code"
        } catch (e: Exception) {
            "${e.javaClass.simpleName}: ${e.message}"
        }
    }

    /**
     * 解析 PC 端在 `/upload` 响应头里回的流控信息（2026-10-28，借鉴 LinkOS 的 video_feedback）。
     *
     * 三个头：
     *   · `X-Queued-Bytes`     积压代理量（喂进解码器但还没解出的字节数）
     *   · `X-Receiver-Age-Ms`  距 PC 上次成功解出帧的毫秒数
     *   · `X-Need-Key`         "1" = 请立刻编一个 IDR
     *
     * 前两个存成 [lastQueuedBytes]/[lastReceiverAgeMs]，由
     * [maybeAdaptBitrate] 交给 `AbrPolicy.decide(flow=…)` 当判据。
     *
     * ⚠️ 老 PC 端不带这些头 → 全部跳过，ABR 自动退回纯 RTT 判据（行为与以前一致）。
     *    这个回退是刻意的：手机端和 PC 端不保证同时升级。
     */
    private fun PhoneHubMirrorService.applyFlowFeedback(conn: java.net.HttpURLConnection) {
        try {
            val q = conn.getHeaderField("X-Queued-Bytes")?.toLongOrNull()
            val a = conn.getHeaderField("X-Receiver-Age-Ms")?.toLongOrNull()
            if (q != null && a != null && q >= 0 && a >= 0) {
                lastQueuedBytes = q
                lastReceiverAgeMs = a
                lastFlowAt = SystemClock.elapsedRealtime()
            }
            if (conn.getHeaderField("X-Need-Key") == "1") {
                maybeRequestKeyFrame("PC 回报解码断供或批次序号跳变")
            }
        } catch (_: Exception) {
            // 头解析失败绝不能影响主链路（投屏继续，只是这次没有反馈）
        }
    }

    // ───────────────────────── 统计上报 ─────────────────────────

    internal fun PhoneHubMirrorService.stopUploaders() {
        stopEncoder()                   // 优化 #4：编码线程也要收掉（否则位图泄漏）
        uploadersRunning = false
        for (s in senderSnapshot()) {
            s.frameQ.clear()
            s.audioQ.clear()
        }
        for (t in uploaders) {
            try { t.interrupt() } catch (_: Throwable) {}
        }
        uploaders.clear()
    }

    // ══════════════ 内部录音（AudioPlaybackCapture，Android 10+）══════════════

    internal fun PhoneHubMirrorService.finishLoop() {
        isRunning = false
        stopRotationWatch()
        // ⚠️ 顺序不能反（2026-10-19）：必须先停编码/上传线程，再 releaseCapture()
        //    回收 paddedBitmap。反过来的话编码线程还在用那块位图编 JPEG，
        //    主线程已经把它的原生内存 recycle 了 → SIGSEGV（切后台闪退的另一半原因）。
        stopUploaders()
        releaseCapture()
        SharedNotificationHelper.setMirror(this, null)   // 常驻通知里清掉投屏状态
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf()
    }

    internal fun PhoneHubMirrorService.sendResult(msg: String) {
        _resultFlow.value = msg
    }
