package com.ph.mirror

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 投屏前台服务：把系统产出的每一帧 HTTP POST 到 PC
 *
 * ── 架构 ────────────────────────────────────────────────
 *
 * 1) 采集与上传**彻底解耦**
 *
 *      采集线程（HandlerThread）            发送线程 x2
 *      onImageAvailable                      poll
 *        → 转换/压缩（不碰网络）                → POST /upload（带 X-Capture-Ts）
 *        → 放入发送队列（满了丢最旧的）          → 统计成功/失败
 *
 *    早期版本在采集回调里同步上传，网络一个来回多久采集就被卡住多久
 *    （帧率上限 = 1/(编解码 + 网络往返)）。拆开后采集只受编解码成本限制，
 *    网络慢只会让队列堆积并丢掉**最旧**的帧，画面始终是"当下"的。
 *
 * 2) **虚拟屏直接建在小尺寸上**（唯一路径，2026-09-10 定稿）
 *
 *    VirtualDisplay / ImageReader 都建在 400 宽（按真机比例算高，dpi 同比缩放）。
 *    AUTO_MIRROR 会把主屏内容缩放输出到 surface，应用布局不受影响，
 *    每帧数据量降到 1/7，CPU 缩放整步省掉。实测比"真机分辨率 + CPU 缩小"快得多。
 *
 *    注意：这条路径会改动显示配置，**必须**配合 AndroidManifest 里 MainActivity 的
 *    `android:configChanges="...|density|screenLayout|smallestScreenSize|..."`，
 *    否则 Activity 会被系统重建，界面状态被清空、看起来像"卡死"。
 *
 * 3) 每帧带 X-Capture-Ts（相对投屏起点的毫秒数），PC 端按这个时间戳铺时间轴，
 *    网络抖动和两个发送线程的乱序都不会让画面忽快忽慢。
 *
 * ── 历史修复 ────────────────────────────────────────────
 *  · imageToBitmap 忽略 rowStride → 荣耀机型斜条纹（现在按 paddedWidth 拷贝再裁剪）。
 *  · 上传失败静默、帧数照加 → 界面"已发 N 帧"是假象（现在统计成功/失败）。
 *  · 停止指令不能用 startForegroundService 发（前台服务契约会违约，App 会崩）。
 *  · stopMirror 里不能有 `if (!isRunning) return`，否则服务卡在非运行态时停不掉。
 */
class MirrorService : Service() {

    companion object {
        const val TAG = "MirrorTest"
        const val ACTION_START_MIRROR = "com.ph.mirror.ACTION_START_MIRROR"
        const val ACTION_STOP_MIRROR = "com.ph.mirror.ACTION_STOP_MIRROR"
        const val ACTION_FPS_UPDATE = "com.ph.mirror.ACTION_FPS_UPDATE"
        const val ACTION_RESULT = "com.ph.mirror.ACTION_RESULT"

        const val EXTRA_PC_IP = "pc_ip"
        const val EXTRA_PC_PORT = "pc_port"

        private const val NOTIFICATION_ID = 9001
        private const val CHANNEL_ID = "mirror_service"

        // 画质不重要 → 把每帧成本压到最低，换取更高的内容帧率
        private const val JPEG_QUALITY = 30
        private const val MAX_FRAME_SIZE = 40_000
        private const val CAPTURE_WIDTH = 400      // 虚拟屏宽度上限

        private const val UPLOAD_THREADS = 2
        private const val SEND_QUEUE_CAP = 8
        private const val MAX_CONSEC_FAIL = 60

        // 启动后这么久还没出帧就在状态栏提示一下，避免"无声地卡住"
        private const val NO_FRAME_NOTICE_MS = 3000L

        @Volatile
        var pendingResultCode: Int = -1
        @Volatile
        var pendingResultData: Intent? = null

        @Volatile
        var heldProjection: MediaProjection? = null

        fun hasProjection(): Boolean = heldProjection != null

        fun setPendingResult(code: Int, data: Intent) {
            pendingResultCode = code
            pendingResultData = data
        }
    }

    private class FramePacket(val seq: Long, val tsMs: Long, val data: ByteArray)

    // ── 采集侧 ──
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var paddedBitmap: Bitmap? = null
    private var mirrorStartMs = 0L
    private val seqGen = AtomicLong(0)

    // 当前采集尺寸（虚拟屏 = ImageReader 尺寸）
    @Volatile private var capW = 0
    @Volatile private var capH = 0

    // ── 发送侧 ──
    private val sendQueue = LinkedBlockingDeque<FramePacket>(SEND_QUEUE_CAP * 2)
    private val uploaders = mutableListOf<Thread>()

    @Volatile
    private var uploadersRunning = false

    @Volatile
    private var isRunning = false

    // ── 统计（给界面看，用来定位瓶颈） ──
    private var okCount = 0
    private var failCount = 0
    private var consecFail = 0
    private var capturedCount = 0
    private var droppedCount = 0
    private var lastOkSnapshot = 0
    private var lastOkSnapshotTs = 0L

    @Volatile private var msConvert = 0L
    @Volatile private var msCompress = 0L
    @Volatile private var msUpload = 0L
    @Volatile private var lastFrameBytes = 0

    private var fpsWindowStart = 0L
    private var windowFrames = 0

    private var pcIp = "192.168.3.9"
    private var pcPort = 5423

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundCompat()
    }

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 不管什么指令都先履行前台服务契约，否则 Android 8+ 会抛
        // ForegroundServiceDidNotStartInTimeException（停止指令走的就是这条路）
        startForegroundCompat()

        when (intent?.action) {
            ACTION_START_MIRROR -> {
                pcIp = intent.getStringExtra(EXTRA_PC_IP) ?: "192.168.3.9"
                pcPort = intent.getIntExtra(EXTRA_PC_PORT, 5423)
                startForegroundCompat()
                startMirror()
            }
            ACTION_STOP_MIRROR -> stopMirror()
            else -> {
                Log.w(TAG, "收到空指令，收尾退出")
                finishLoop()
            }
        }
        return START_NOT_STICKY
    }

    private fun startMirror() {
        if (isRunning) return

        val resultCode = pendingResultCode
        val resultData = pendingResultData
        if (resultData == null) {
            sendResult("请先授权屏幕录制（点击'开始投屏录制'）")
            return
        }

        isRunning = true
        okCount = 0
        failCount = 0
        consecFail = 0
        capturedCount = 0
        droppedCount = 0
        lastOkSnapshot = 0
        lastOkSnapshotTs = SystemClock.elapsedRealtime()
        windowFrames = 0
        fpsWindowStart = SystemClock.elapsedRealtime()
        seqGen.set(0)
        sendQueue.clear()

        try {
            val mpMgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            var mp = heldProjection
            if (mp == null) {
                mp = mpMgr.getMediaProjection(resultCode, resultData)
                heldProjection = mp
                mp?.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        heldProjection = null
                        isRunning = false
                        sendResult("系统已终止投屏，需重新授权")
                    }
                }, mainHandler)
            }
            mediaProjection = mp
            if (mp == null) {
                sendResult("投屏异常: 获取 MediaProjection 失败")
                finishLoop()
                return
            }

            mirrorStartMs = SystemClock.elapsedRealtime()
            sendResult("正在启动投屏...")

            if (!setupDisplay()) {
                sendResult("投屏异常: 创建虚拟屏失败")
                finishLoop()
                return
            }

            startUploaders()
            sendResult("投屏中 · ${capW}x$capH（采集/发送已解耦）")

            mainHandler.postDelayed({
                if (isRunning && capturedCount == 0) {
                    sendResult("虚拟屏 ${capW}x$capH 已 3 秒没出帧，可能这个机型不支持该尺寸")
                }
            }, NO_FRAME_NOTICE_MS)
        } catch (e: Throwable) {
            Log.e(TAG, "启动投屏失败", e)
            sendResult("投屏异常: ${e.javaClass.simpleName}: ${e.message}")
            finishLoop()
        }
    }

    /**
     * 建虚拟屏。尺寸直接取压缩后的目标大小（按真机比例算高，dpi 同比缩放），
     * AUTO_MIRROR 会负责把主屏内容缩放到这个 surface 上。
     */
    private fun setupDisplay(): Boolean {
        val mp = mediaProjection ?: return false

        val realW = resources.displayMetrics.widthPixels
        val realH = resources.displayMetrics.heightPixels
        val realDpi = resources.displayMetrics.densityDpi

        if (realW <= CAPTURE_WIDTH) {
            capW = realW
            capH = realH
        } else {
            capW = CAPTURE_WIDTH
            capH = (realH.toLong() * CAPTURE_WIDTH / realW).toInt().coerceAtLeast(1)
        }
        // dpi 同比缩小，保持逻辑尺寸不变，避免内容被当成另一块屏幕重新布局
        val capDpi = if (realW > CAPTURE_WIDTH) {
            (realDpi.toLong() * CAPTURE_WIDTH / realW).toInt().coerceAtLeast(1)
        } else {
            realDpi
        }

        return try {
            val reader = ImageReader.newInstance(capW, capH, android.graphics.PixelFormat.RGBA_8888, 3)
            imageReader = reader

            captureThread = HandlerThread("mirror-capture").apply { start() }
            captureHandler = Handler(captureThread!!.looper)

            // 采集回调里只做"转换+压缩+入队"，绝不碰网络
            reader.setOnImageAvailableListener({ r ->
                if (!isRunning) return@setOnImageAvailableListener
                val capturedAt = SystemClock.elapsedRealtime() - mirrorStartMs
                val img: Image? = try {
                    r.acquireLatestImage()
                } catch (e: Exception) {
                    null
                }
                if (img == null) return@setOnImageAvailableListener
                try {
                    encodeAndEnqueue(img, capturedAt)
                } catch (e: Throwable) {
                    Log.e(TAG, "处理帧失败", e)
                } finally {
                    img.close()
                }
            }, captureHandler)

            virtualDisplay = mp.createVirtualDisplay(
                "mirror-display",
                capW, capH, capDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null, null
            )
            if (virtualDisplay == null) {
                teardownDisplay()
                return false
            }
            Log.i(TAG, "虚拟屏 ${capW}x$capH @${capDpi}dpi（真机 ${realW}x$realH @${realDpi}dpi）")
            true
        } catch (e: Throwable) {
            Log.e(TAG, "创建虚拟屏失败", e)
            teardownDisplay()
            false
        }
    }

    // ───────────────────────── 采集 ─────────────────────────

    /** 转换 → 压缩 → 入队。全部在采集线程完成，不碰网络。 */
    private fun encodeAndEnqueue(img: Image, capturedAt: Long) {
        val t0 = SystemClock.elapsedRealtime()

        val src = imageToSendBitmap(img)
        val t1 = SystemClock.elapsedRealtime()

        var data = compressJpeg(src, JPEG_QUALITY)
        if (data.size > MAX_FRAME_SIZE) {
            val smaller = Bitmap.createScaledBitmap(
                src,
                (src.width * 7 / 10).coerceAtLeast(1),
                (src.height * 7 / 10).coerceAtLeast(1),
                false
            )
            data = compressJpeg(smaller, 25)
            smaller.recycle()
        }
        // 无 padding 的常见路径下 imageToSendBitmap 返回的就是复用的 padded 位图，
        // **不能 recycle**（下一帧还要往里拷）；只有它是新分配出来的才需要回收
        if (src !== paddedBitmap) src.recycle()
        val t2 = SystemClock.elapsedRealtime()

        msConvert = t1 - t0
        msCompress = t2 - t1
        lastFrameBytes = data.size
        capturedCount++

        // 队列满了丢最旧的：宁可掉帧也要保证画面是"当下"的
        if (sendQueue.size >= SEND_QUEUE_CAP) {
            sendQueue.pollFirst()
            droppedCount++
        }
        sendQueue.offerLast(FramePacket(seqGen.incrementAndGet(), capturedAt, data))

        reportStats(capturedAt)
    }

    /**
     * Image → 发送尺寸的 Bitmap（新建，调用方负责 recycle）。
     *
     * 虚拟屏已经建在目标尺寸，所以这里**不需要缩放**，只要处理 rowStride padding：
     * 按 paddedWidth 建一张复用的位图直接拷贝，再裁掉右侧多出来的几列。
     * （1080 宽时 rowStride 常按 64/128 字节对齐，不处理就会出斜条纹。）
     */
    private fun imageToSendBitmap(image: Image): Bitmap {
        val width = image.width
        val height = image.height
        val plane = image.planes[0]
        val buffer: ByteBuffer = plane.buffer
        val pixelStride = plane.pixelStride
        val paddedWidth = if (pixelStride > 0) plane.rowStride / pixelStride else width

        buffer.rewind()

        // 无 padding（400 宽时 400*4=1600 正好是 64 的倍数，通常就是这种情况）：
        // 直接拷进**复用的** padded 位图并返回它。调用方通过 `!== paddedBitmap`
        // 判断不复用，所以这里零新分配、零多余拷贝。
        if (paddedWidth == width && buffer.remaining() >= width * height * 4) {
            val padded = obtainPaddedBitmap(width, height)
            padded.copyPixelsFromBuffer(buffer)
            return padded
        }

        // rowStride 比 width 还小（异常情况）：老老实实新建一张
        if (paddedWidth < width || buffer.remaining() < paddedWidth * height * 4) {
            val b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            b.copyPixelsFromBuffer(buffer)
            return b
        }

        // 有 padding：先拷进复用的 padded 位图，再裁掉右侧多余列（这次必须新分配）
        val padded = obtainPaddedBitmap(paddedWidth, height)
        padded.copyPixelsFromBuffer(buffer)
        return Bitmap.createBitmap(padded, 0, 0, width, height)
    }

    private fun obtainPaddedBitmap(w: Int, h: Int): Bitmap {
        val cur = paddedBitmap
        if (cur != null && !cur.isRecycled && cur.width == w && cur.height == h) return cur
        cur?.recycle()
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        paddedBitmap = b
        return b
    }

    private fun releasePaddedBitmap() {
        try { paddedBitmap?.recycle() } catch (_: Throwable) {}
        paddedBitmap = null
    }

    // ───────────────────────── 发送 ─────────────────────────

    private fun startUploaders() {
        uploadersRunning = true
        for (i in 0 until UPLOAD_THREADS) {
            val t = Thread({ uploadLoop() }, "mirror-upload-$i")
            t.isDaemon = true
            t.start()
            uploaders.add(t)
        }
    }

    private fun uploadLoop() {
        while (uploadersRunning || sendQueue.isNotEmpty()) {
            val p = try {
                sendQueue.pollFirst(200, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue

            val t0 = SystemClock.elapsedRealtime()
            val err = uploadFrame(p.data, p.tsMs, p.seq)
            val dt = SystemClock.elapsedRealtime() - t0
            if (err == null) {
                msUpload = dt
                okCount++
                consecFail = 0
            } else {
                failCount++
                consecFail++
                if (consecFail == 1 || consecFail % 30 == 0) {
                    sendResult("上传失败($consecFail 次): $err")
                }
                if (consecFail >= MAX_CONSEC_FAIL) {
                    sendResult("连续上传失败 $consecFail 次，已停止。最后错误: $err")
                    mainHandler.post { stopMirror() }
                    return
                }
            }
        }
    }

    /**
     * POST 一帧。返回 null 表示成功。
     *
     * 不调用 disconnect()：把响应体读完再关流，让 socket 回到 keep-alive
     * 连接池被下一帧复用，省掉每帧一次 TCP 三次握手。
     * 两个发送线程各占一条连接，互不阻塞。
     */
    private fun uploadFrame(data: ByteArray, tsMs: Long, seq: Long): String? {
        return try {
            val conn = URL("http://$pcIp:$pcPort/upload").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.setRequestProperty("Content-Type", "image/jpeg")
            conn.setRequestProperty("Connection", "keep-alive")
            conn.setRequestProperty("X-Capture-Ts", tsMs.toString())
            conn.setRequestProperty("X-Seq", seq.toString())
            conn.setFixedLengthStreamingMode(data.size)
            conn.outputStream.use { it.write(data) }

            val code = conn.responseCode
            try {
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.use { it.readBytes() }
            } catch (_: Exception) {
            }

            if (code in 200..299) null else "HTTP $code"
        } catch (e: Exception) {
            "${e.javaClass.simpleName}: ${e.message}"
        }
    }

    // ───────────────────────── 统计上报 ─────────────────────────

    private fun reportStats(now: Long) {
        windowFrames++
        val span = now - fpsWindowStart
        if (span < 1000) return

        val captureFps = windowFrames * 1000.0 / span
        windowFrames = 0
        fpsWindowStart = now

        val dt = now - lastOkSnapshotTs
        val deliverFps = if (dt > 0) (okCount - lastOkSnapshot) * 1000.0 / dt else 0.0
        lastOkSnapshot = okCount
        lastOkSnapshotTs = now

        val i = Intent(ACTION_FPS_UPDATE)
        i.putExtra("capfps", captureFps)
        i.putExtra("dlvfps", deliverFps)
        i.putExtra("ok", okCount)
        i.putExtra("failed", failCount)
        i.putExtra("dropped", droppedCount)
        i.putExtra("queue", sendQueue.size)
        i.putExtra("capw", capW)
        i.putExtra("caph", capH)
        i.putExtra("conv", msConvert)
        i.putExtra("comp", msCompress)
        i.putExtra("up", msUpload)
        i.putExtra("bytes", lastFrameBytes)
        LocalBroadcastManager.getInstance(this@MirrorService).sendBroadcast(i)
    }

    // ───────────────────────── 停止 / 释放 ─────────────────────────

    private fun teardownDisplay() {
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null
        captureHandler = null
        try { captureThread?.quitSafely() } catch (_: Throwable) {}
        captureThread = null
    }

    private fun releaseCapture() {
        teardownDisplay()
        mediaProjection = null
        releasePaddedBitmap()
    }

    private fun stopUploaders() {
        uploadersRunning = false
        sendQueue.clear()
        for (t in uploaders) {
            try { t.interrupt() } catch (_: Throwable) {}
        }
        uploaders.clear()
    }

    private fun finishLoop() {
        isRunning = false
        releaseCapture()
        stopUploaders()
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf()
    }

    /**
     * 停止推帧，并通知 PC 收尾录制文件。
     * 没有 `if (!isRunning) return` 之类的提前返回：收尾逻辑本身幂等，
     * 服务可能因为系统撤销授权等原因已经不在推帧，但通知还挂着，必须照样能收工。
     */
    private fun stopMirror() {
        Log.i(TAG, "stopMirror: isRunning=$isRunning, ok=$okCount, fail=$failCount")
        isRunning = false
        notifyPcStop()
        releaseCapture()
        stopUploaders()
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf()

        val tail = if (failCount > 0) "，失败 $failCount 帧" else ""
        sendResult("投屏已停止，共发送 $okCount 帧$tail；下次开始无需再授权")
    }

    private fun notifyPcStop() {
        val ip = pcIp
        val port = pcPort
        Thread {
            try {
                val conn = URL("http://$ip:$port/stop").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 2000
                conn.readTimeout = 2000
                conn.setFixedLengthStreamingMode(0)
                conn.responseCode
                conn.disconnect()
                Log.i(TAG, "已通知 PC 停止录制")
            } catch (e: Exception) {
                Log.w(TAG, "通知 PC 停止失败: ${e.message}")
            }
        }.start()
    }

    private fun compressJpeg(bmp: Bitmap, quality: Int): ByteArray =
        ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
            out.toByteArray()
        }

    private fun sendResult(msg: String) {
        val i = Intent(ACTION_RESULT)
        i.putExtra("msg", msg)
        LocalBroadcastManager.getInstance(this).sendBroadcast(i)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "投屏服务", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("投屏测试运行中")
            .setContentText("正在向 ${pcIp}:${pcPort} 发送画面帧...")
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        releaseCapture()
        stopUploaders()
        if (okCount > 0) {
            notifyPcStop()
        }
        super.onDestroy()
    }
}
