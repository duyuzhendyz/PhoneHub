package com.phonehub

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
class PhoneHubMirrorService : Service() {

    companion object {
        const val TAG = "MirrorSvc"
        const val ACTION_START_MIRROR = "com.phonehub.mirror.ACTION_START_MIRROR"
        const val ACTION_STOP_MIRROR = "com.phonehub.mirror.ACTION_STOP_MIRROR"
        // 运行中按新设置重新投屏（切清晰度/音质/模式后调用）
        const val ACTION_APPLY_SETTINGS = "com.phonehub.mirror.ACTION_APPLY_SETTINGS"

        // 参考工程用 LocalBroadcastManager 把状态广播给界面；搬进主工程后改成
        // StateFlow（主工程本来就用协程流，也省掉一个 androidx 依赖）。
        private val _fpsFlow = MutableStateFlow("")
        val fpsFlow: StateFlow<String> = _fpsFlow
        private val _resultFlow = MutableStateFlow("")
        val resultFlow: StateFlow<String> = _resultFlow

        /** 进程重建时复位静态状态流，避免新会话沿用旧状态（配合 onCreate 调用） */
        fun resetStatus() {
            _fpsFlow.value = ""
            _resultFlow.value = ""
        }

        const val EXTRA_PC_IP = "pc_ip"
        const val EXTRA_PC_PORT = "pc_port"

        private const val NOTIFICATION_ID = 9001
        private const val CHANNEL_ID = "mirror_service"
        private const val PREFS_NAME = "mirror_prefs"

        // 画质设置：4个级别（JPEG质量 + 分辨率宽度 + 单帧大小上限）
        // 帧上限必须跟画质一起升：否则 40/60/80 档的每一帧都会超过 40KB
        // 被强行缩到 70% 再压回 25，画质档位等于没用
        //
        // ⚠️ 2026-10-11 全面上调（用户：「画面太模糊了」）：
        //   旧值 [25,40,60,80] / [400,720,1080,2340] / [40K,160K,500K,1.5M]
        //   问题在最常用的**默认档**：默认 level 0 = 质量 25 + 宽 400px。
        //   400px 宽再压 25% 质量，文字全是糊的 —— 这就是「太模糊」的直接原因。
        //   现在把每一档都往上抬：
        //     · 质量：25→55 起，最高 85（JPEG 85 以上收益极小、体积暴涨）
        //     · 宽度：720 起步（720p 是"看得清文字"的下限），最高给到原生
        //     · 帧上限：跟着放宽，避免刚提的画质又被体积上限压回低质量
        private val QUALITY_LEVELS = intArrayOf(55, 70, 78, 85)  // 从低到高
        private val RESOLUTION_WIDTHS = intArrayOf(720, 1080, 1440, 2340)  // 对应宽度（超过真机宽=原生）
        private val FRAME_SIZE_CAPS = intArrayOf(200_000, 500_000, 900_000, 2_000_000)

        // ── 增量传输（瓦片差分）参数 ──
        /**
         * 瓦片边长（像素）。64 是经验值：
         *   · 太小 → 瓦片数量爆炸（1080p 下 32px 有 2000+ 块），元信息和小 JPEG 头开销盖过收益；
         *   · 太大 → 一个瓦片里改一个像素就要重传整块，局部更新的收益被吃掉。
         * 64×64 在 1080p 下是 17×31 ≈ 527 块，元信息每块十几个字节，可以忽略。
         */
        private const val TILE_SIZE = 64

        /**
         * 判定单个像素"算变了"的通道差阈值（RGB 三通道差值之和，满值 765）。
         * 低于这个值认为是编码/噪声抖动，不计入变化像素。
         */
        private const val PIXEL_DIFF_MIN = 24

        /** 单个像素差到这个程度 → 直接判定整个瓦片变脏（不等计数）。 */
        private const val PIXEL_DIFF_BIG = 120

        /** 一个瓦片里"明显变化"的像素达到这个数才算真的变了。 */
        private const val TILE_DIRTY_PIXELS = 12

        /**
         * 变化瓦片占比超过这个比例就退回整帧。
         *
         * 为什么要有这个阈值：几百张小 JPEG 每张都有自己的头（几百字节）和
         * 独立的熵编码重置，总字节数会**超过**一整张大 JPEG。全屏变化时（比如
         * 播视频、翻页）增量反而更费，这时必须退回整帧。
         */
        private const val FULL_FRAME_TILE_RATIO = 0.55f

        private const val UPLOAD_THREADS = 3          // 每台 PC 的上传线程数
        private const val SEND_QUEUE_CAP = 8
        private const val AUDIO_QUEUE_CAP = 8         // 每台 PC 的音频队列（块）
        private const val MAX_CONSEC_FAIL = 60

        // 启动后这么久还没出帧就在状态栏提示一下，避免"无声地卡住"
        private const val NO_FRAME_NOTICE_MS = 3000L

        // ── 内部录音（AudioPlaybackCapture，Android 10+）──
        // 音频质量设置：3个级别（采样率 + 块大小）
        // 注意：Android AudioFormat 采集路径最高可靠支持 16bit PCM，
        //       24bit 需要用 packed/float 且 AudioPlaybackCapture 不支持，已按用户要求去掉极高档
        private val AUDIO_SAMPLE_RATES = intArrayOf(48000, 96000, 192000)  // 48k, 96k, 192k
        private val AUDIO_CHUNK_MS_LIST = intArrayOf(60, 40, 30)  // 60ms, 40ms, 30ms
        private const val AUDIO_CHANNEL = AudioFormat.CHANNEL_IN_STEREO  // 固定2声道
        private const val AUDIO_ENCODING = AudioFormat.ENCODING_PCM_16BIT  // 固定16bit编码
        private const val AUDIO_UPLOAD_TIMEOUT_MS = 8000

        // ── 投屏模式：运行中可随时无缝切换 ──
        const val MODE_BOTH = 0        // 音视频
        const val MODE_AUDIO_ONLY = 1  // 仅音频：手机端不发送画面
        const val MODE_VIDEO_ONLY = 2  // 仅画面：手机端不发送声音

        @Volatile
        var mirrorMode: Int = MODE_BOTH

        // 运行中的服务实例：设置项改动实时下发（画质/模式），不必重启投屏
        @Volatile
        var instance: PhoneHubMirrorService? = null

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

        /** 清除进程级常驻授权（用户点「清除授权缓存」）：置空后下次投屏需重新授权。
         * 授权凭证（MediaProjection token）无法从 SharedPreferences 还原 —— 序列化恢复
         * 必炸，故这里只走进程内缓存（App 进程被杀即失效，由系统自然回收）。 */
        fun clearHeldProjection() {
            pendingResultCode = -1
            pendingResultData = null
            heldProjection = null
            Log.i(TAG, "已清除进程级 MediaProjection 授权")
        }

        /**
         * 获取画质级别（0-3）。
         *
         * ⚠️ 默认改成 1（1080p / 质量 70）。
         * 原来默认 0 = 最低档（旧值宽 400px + 质量 25），画面糊得看不清文字，
         * 用户第一印象就是「太模糊」。默认档该是「清晰且流畅」的平衡点。
         */
        fun getQualityLevel(context: Context): Int {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getInt("quality_level", 1)
        }

        /** 设置画质级别（运行中即时生效：改 JPEG 质量与帧上限，分辨率变了重建虚拟屏） */
        fun setQualityLevel(context: Context, level: Int) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lv = level.coerceIn(0, QUALITY_LEVELS.size - 1)
            prefs.edit().putInt("quality_level", lv).apply()
            instance?.let { svc ->
                svc.currentJpegQuality = QUALITY_LEVELS[lv]
                svc.currentMaxFrameSize = FRAME_SIZE_CAPS[lv]
                if (svc.isRunning && RESOLUTION_WIDTHS[lv] != svc.appliedTargetWidth) {
                    svc.requestRebuildDisplay()
                }
            }
        }

        /** 获取音频质量级别（0-2） */
        fun getAudioLevel(context: Context): Int {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getInt("audio_level", 0).coerceIn(0, AUDIO_SAMPLE_RATES.size - 1)
        }

        /** 设置音频质量级别（采样率/块大小在下次开始投屏时生效） */
        fun setAudioLevel(context: Context, level: Int) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putInt("audio_level", level.coerceIn(0, AUDIO_SAMPLE_RATES.size - 1)).apply()
        }

        /** 获取投屏模式（0=音视频 1=仅音频 2=仅画面） */
        fun getMirrorMode(context: Context): Int {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getInt("mirror_mode", MODE_BOTH).coerceIn(0, 2)
        }

        /** 设置投屏模式（运行中即时生效） */
        fun setMirrorMode(context: Context, mode: Int) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val m = mode.coerceIn(0, 2)
            prefs.edit().putInt("mirror_mode", m).apply()
            mirrorMode = m   // @Volatile，采集/音频循环每帧每块都会读到
        }

        /** 获取当前画质的JPEG质量 */
        fun getCurrentJpegQuality(context: Context): Int {
            val level = getQualityLevel(context)
            return QUALITY_LEVELS[level]
        }

        /** 获取当前画质的分辨率宽度 */
        fun getCurrentResolutionWidth(context: Context): Int {
            val level = getQualityLevel(context)
            return RESOLUTION_WIDTHS[level]
        }

        /** 获取当前档位的单帧大小上限 */
        fun getCurrentMaxFrameSize(context: Context): Int {
            val level = getQualityLevel(context)
            return FRAME_SIZE_CAPS[level]
        }

        /** 获取当前音频的采样率 */
        fun getCurrentAudioSampleRate(context: Context): Int {
            val level = getAudioLevel(context)
            return AUDIO_SAMPLE_RATES[level]
        }

        /** 获取当前音频的块大小（毫秒） */
        fun getCurrentAudioChunkMs(context: Context): Int {
            val level = getAudioLevel(context)
            return AUDIO_CHUNK_MS_LIST[level]
        }
    }

    /**
     * 一帧待发送的数据。
     *
     * [tiles] 为 null 表示**整帧**（老格式：body 就是一张完整 JPEG）——
     * 首帧、尺寸变化、以及任何拿不到上一帧可比较的场景都走这条。
     * 非 null 时 body 是**瓦片包**，由 [TilePacket] 打包，电脑端按坐标贴回帧缓冲。
     */
    private class FramePacket(
        val seq: Long,
        val tsMs: Long,
        val data: ByteArray,
        val tiles: TileMeta? = null
    )

    /**
     * 瓦片包的元信息（随 `X-Tiles` 头一起发）。
     *
     * 格式（都走 ASCII，逗号/分号分隔，避免引入 JSON 解析开销）：
     *   `fw,fh,tw,th,[x,y,len];[x,y,len];...`
     * 电脑端据此把每个瓦片 JPEG 贴到 (x,y)。
     */
    private class TileMeta(
        val frameW: Int,
        val frameH: Int,
        val tileW: Int,
        val tileH: Int,
        /** 每个元素 = (x, y, byteLen)，顺序与 body 里拼接的瓦片一致 */
        val tiles: List<Triple<Int, Int, Int>>
    ) {
        fun headerValue(): String {
            val sb = StringBuilder(64 + tiles.size * 16)
            sb.append(frameW).append(',').append(frameH).append(',')
                .append(tileW).append(',').append(tileH)
            for ((x, y, len) in tiles) {
                sb.append(';').append(x).append(',').append(y).append(',').append(len)
            }
            return sb.toString()
        }
    }

    // ── 采集侧 ──
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var paddedBitmap: Bitmap? = null
    private var mirrorStartMs = 0L
    private val seqGen = AtomicLong(0)

    // ── 内部录音 ──
    private var audioRecord: AudioRecord? = null

    // 后台防卡顿双锁：App 退后台/灭屏后，系统会降频、Wi-Fi 进省电（攒包发送），
    // 表现为音乐和画面一起周期性卡 ~1s。PARTIAL_WAKE_LOCK 保 CPU 不睡，
    // LOW_LATENCY WifiLock 让 Wi-Fi 灭屏后仍以低延迟收发包。
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var audioThread: Thread? = null
    @Volatile private var audioRunning = false
    @Volatile private var audioOkCount = 0
    @Volatile private var audioFailCount = 0
    @Volatile private var audioBytes = 0L
    @Volatile private var lastAudioErr: String? = null

    // 当前采集尺寸（虚拟屏 = ImageReader 尺寸）
    @Volatile private var capW = 0
    @Volatile private var capH = 0
    @Volatile private var appliedTargetWidth = 0   // 当前虚拟屏应用的目标宽度（画质档位）

    // 当前画质和音频设置
    @Volatile private var currentJpegQuality = 25
    @Volatile private var currentMaxFrameSize = 40_000
    @Volatile private var currentAudioSampleRate = 48000
    @Volatile private var currentAudioChunkMs = 60

    // ── 增量传输（瓦片差分）──
    /** 上一帧的像素快照（ARGB_8888），用于和当前帧比对出差异的瓦片。 */
    private var prevFrameBitmap: Bitmap? = null
    /** 上一帧的尺寸，尺寸一变就丢弃快照、退回整帧。 */
    private var prevFrameW = 0
    private var prevFrameH = 0
    /** 每个瓦片的复用位图（避免每帧为每个瓦片新建 Bitmap）。 */
    private var tileScratch: Bitmap? = null    /**
     * 两块像素缓冲，用于快速比对。
     * 直接 getPixels 到 IntArray 再逐像素比较 —— 比逐像素 getPixel() 快两个数量级。
     */
    private var curPixels: IntArray? = null
    private var prevPixels: IntArray? = null
    /** 本帧是否已发过整帧（首帧必须发整帧，电脑端才有底图可贴）。 */
    private var sentFullFrame = false
    /** 上一帧的发送统计，供界面显示增量收益。 */
    @Volatile private var lastDirtyTiles = 0
    @Volatile private var lastTotalTiles = 0
    /**
     * 最近一次**整帧**的字节数，作为"增量值不值得"的基准。
     * 增量编码出来后跟它比，更大就丢弃改发整帧（见 [encodeAndEnqueue]）。
     */
    @Volatile private var lastFullFrameBytes = 0

    // ── 发送侧：支持同时向多台 PC 推流（采集一份，每台 PC 独立队列/独立线程）──
    private class PcSender(val ip: String, val port: Int) {
        /**
         * 上传/控制请求的基地址。
         *
         * ip 既可能是局域网地址（"192.168.3.9"），也可能是 Cloudflare 隧道根
         * （"https://xxx.trycloudflare.com"）。后者必须拼成 `<隧道根>/<端口>` ——
         * 电脑那侧是「本地端口代理」，路径里的端口决定转发到本机哪个端口。
         */
        val base: String
            get() = if (ip.startsWith("http://") || ip.startsWith("https://"))
                "${ip.trimEnd('/')}/$port"
            else
                "http://$ip:$port"
        val frameQ = LinkedBlockingDeque<FramePacket>(SEND_QUEUE_CAP * 2)
        val audioQ = LinkedBlockingDeque<AudioChunk>(AUDIO_QUEUE_CAP)
        @Volatile var alive = true
        @Volatile var ok = 0L
        @Volatile var fail = 0
        @Volatile var consecFail = 0
        @Volatile var lastErr: String? = null
        override fun toString() = "$ip:$port"
    }

    private class AudioChunk(val seq: Long, val data: ByteArray)

    private val senders = mutableListOf<PcSender>()
    private val uploaders = mutableListOf<Thread>()

    @Volatile
    private var uploadersRunning = false

    @Volatile
    private var isRunning = false

    // 已按哪个方向建过虚拟屏（用于检测手机旋转后重建，让电脑端画面跟随横竖屏）
    @Volatile
    private var lastAppliedRotation = -1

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

    // CPU 锁的 acquire 超时与续期间隔。超时是为了"忘了释放也不会永久占着 CPU"，
    // 但超时锁到点会自己失效 —— 长时间投屏（>4h）中途失效就会让 CPU 被允许深睡、
    // 投屏开始卡。所以必须定期续期（原先 `if (wakeLock == null)` 的写法导致永不续期）。
    private val KEEP_AWAKE_TIMEOUT_MS = 4 * 60 * 60 * 1000L
    private val KEEP_AWAKE_RENEW_MS = 60 * 60 * 1000L

    private val keepAwakeRenew = object : Runnable {
        override fun run() {
            try {
                // 只有 CPU 锁是超时锁；Wi-Fi 锁是无超时的 acquire()，不需要续。
                // 非引用计数锁：release + acquire 等于把超时重新计时。
                // 锁已被释放（投屏已停）时这里什么都不做，不会误持锁。
                val wl = wakeLock
                if (wl != null && wl.isHeld) {
                    wl.release()
                    wl.acquire(KEEP_AWAKE_TIMEOUT_MS)
                    Log.i(TAG, "防卡顿 CPU 锁已续期")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "续期 CPU 锁失败: ${e.message}")
            }
            mainHandler.postDelayed(this, KEEP_AWAKE_RENEW_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 静态 StateFlow 在进程重建后会残留上次会话的值，这里复位，避免新会话沿用旧状态
        PhoneHubMirrorService.resetStatus()
        instance = this
        createNotificationChannel()
        startForegroundCompat()
        LogUtil.scrI("[投屏][MIR] 投屏服务已创建")
    }

    private fun startForegroundCompat() {
        // ⚠️ 常驻通知整合：不再自建"PhoneHub 投屏运行中"一条（ID 9001 旧路已废），
        // 与保活/轨迹共用 SharedNotificationHelper 的**同一条**常驻通知（ID 1001）——
        // 多个前台服务 startForeground 用同一个 ID，通知栏才只有一条
        //（2026-10-05 用户要求：常驻不分条）。
        SharedNotificationHelper.ensurePersistChannel(
            getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
        SharedNotificationHelper.setMirror(this, mirrorStatusText(), forcePost = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this, SharedNotificationHelper.PERSIST_NOTIFICATION_ID,
                SharedNotificationHelper.buildPersist(this),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(
                SharedNotificationHelper.PERSIST_NOTIFICATION_ID,
                SharedNotificationHelper.buildPersist(this))
        }
    }

    /** 常驻通知里的投屏状态文案 */
    private fun mirrorStatusText(): String =
        if (senders.isEmpty()) "投屏已就绪（未连接电脑）"
        else "正在向 ${senders.size} 台电脑发送画面帧: ${senders.joinToString("、") { it.ip }}"

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 不管什么指令都先履行前台服务契约，否则 Android 8+ 会抛
        // ForegroundServiceDidNotStartInTimeException（停止指令走的就是这条路）
        startForegroundCompat()

        when (intent?.action) {
            ACTION_START_MIRROR -> {
                pcIp = intent.getStringExtra(EXTRA_PC_IP) ?: "192.168.3.9"
                pcPort = intent.getIntExtra(EXTRA_PC_PORT, 5423)
                LogUtil.scrI("[投屏][MIR] 开始投屏 → $pcIp:$pcPort")
                startForegroundCompat()
                startMirror()
            }
            ACTION_STOP_MIRROR -> {
                LogUtil.scrI("[投屏][MIR] 收到停止投屏指令")
                stopMirror()
            }
            ACTION_APPLY_SETTINGS -> {
                LogUtil.scrI("[投屏][MIR] 收到重新应用设置指令")
                applySettingsAndRebuild()
            }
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
            LogUtil.scrE("[投屏][MIR] 没有 MediaProjection 授权，无法开始投屏")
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

        // 从设置中加载画质和音频参数
        currentJpegQuality = PhoneHubMirrorService.getCurrentJpegQuality(this)
        currentMaxFrameSize = PhoneHubMirrorService.getCurrentMaxFrameSize(this)
        currentAudioSampleRate = PhoneHubMirrorService.getCurrentAudioSampleRate(this)
        currentAudioChunkMs = PhoneHubMirrorService.getCurrentAudioChunkMs(this)
        mirrorMode = PhoneHubMirrorService.getMirrorMode(this)

        // 目标 PC：**就用 intent 传进来的那一个地址**。
        //
        // 2026-10-06：这里原来会优先用「已保存的电脑列表」（多 PC 同时推流），
        // 但主工程已定案 1:1（多 PC 扇出 CUT），而且那份列表一旦有旧数据，
        // 就会**盖掉**手机端按当前连接方式自动推导出来的地址 ——
        // 表现为「明明连着 WiFi，画面却推去一个早就失效的旧 IP」。
        // 现在地址只有一个来源：连接通道推导 → startMirrorFlow → intent。
        senders.clear()
        senders.add(PcSender(pcIp, pcPort))
        Log.i(TAG, "目标 PC: $senders")
        // senders 就位后刷新常驻通知文案（"正在向 N 台电脑发送画面帧: …"）
        SharedNotificationHelper.setMirror(this, mirrorStatusText())

        Log.i(TAG, "当前设置: 画质级别=${PhoneHubMirrorService.getQualityLevel(this)} (JPEG质量=$currentJpegQuality, 分辨率宽度=${PhoneHubMirrorService.getCurrentResolutionWidth(this)}), 音频级别=${PhoneHubMirrorService.getAudioLevel(this)} (采样率=$currentAudioSampleRate, 块大小=${currentAudioChunkMs}ms)")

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

            acquireKeepAwake()             // 退后台/灭屏防卡顿：CPU + Wi-Fi 双锁
            startRotationWatch()           // 横竖屏切换时自动重建虚拟屏

            startUploaders()
            startAudioCapture(mp)          // 内部录音：复用同一个 MediaProjection，无需二次授权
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
     * 建虚拟屏。尺寸从设置中读取（按真机比例算高，dpi 同比缩放），
     * AUTO_MIRROR 会负责把主屏内容缩放到这个 surface 上。
     */
    private fun setupDisplay(): Boolean {
        val mp = mediaProjection ?: return false

        val dm = resources.displayMetrics
        var realW = dm.widthPixels
        var realH = dm.heightPixels
        val realDpi = dm.densityDpi

        // 横竖屏：以物理旋转为准（服务里的 displayMetrics 可能滞后），保证采集方向跟随手机
        val rot = currentRotation()
        val landscape = (rot == android.view.Surface.ROTATION_90 ||
                         rot == android.view.Surface.ROTATION_270)
        if (landscape != (realW > realH)) {
            val t = realW; realW = realH; realH = t
        }
        lastAppliedRotation = rot

        // 从设置中读取目标分辨率宽度
        val targetWidth = PhoneHubMirrorService.getCurrentResolutionWidth(this)

        if (realW <= targetWidth) {
            capW = realW
            capH = realH
        } else {
            capW = targetWidth
            capH = (realH.toLong() * targetWidth / realW).toInt().coerceAtLeast(1)
        }
        appliedTargetWidth = targetWidth
        // dpi 同比缩小，保持逻辑尺寸不变，避免内容被当成另一块屏幕重新布局
        val capDpi = if (realW > targetWidth) {
            (realDpi.toLong() * targetWidth / realW).toInt().coerceAtLeast(1)
        } else {
            realDpi
        }

        return try {
            val reader = ImageReader.newInstance(capW, capH, android.graphics.PixelFormat.RGBA_8888, 3)
            imageReader = reader

            captureThread = HandlerThread("mirror-capture").apply { start() }
            captureHandler = Handler(captureThread!!.looper)

            // 采集回调里只做"转换+压缩+入队"，绝不碰网络。
            // 关键：即使"仅音频"模式也要先把图像取出来再立刻关闭（只是不编码）——
            // 否则 ImageReader 的 3 个缓冲会被占满、之后彻底不再回调，
            // 切回"音视频"时画面就永远卡住出不来。
            reader.setOnImageAvailableListener({ r ->
                if (!isRunning) return@setOnImageAvailableListener
                val img: Image? = try {
                    r.acquireLatestImage()
                } catch (e: Exception) {
                    null
                }
                if (img == null) return@setOnImageAvailableListener
                try {
                    if (mirrorMode != MODE_AUDIO_ONLY) {
                        val capturedAt = SystemClock.elapsedRealtime() - mirrorStartMs
                        encodeAndEnqueue(img, capturedAt)
                    }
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

    /**
     * 转换 → **瓦片差分** → 压缩 → 入队。全部在采集线程完成，不碰网络。
     *
     * 增量策略（向日葵那套的核心）：
     *   把画面切成 [TILE_SIZE] 见方的瓦片，和**上一帧**逐瓦片比对，
     *   只对"变了"的瓦片做 JPEG 编码和上传；没变的瓦片字节数为 0。
     *   电脑端拿上一帧的帧缓冲当地图，把收到的瓦片贴回去即可。
     *
     * 什么时候退回整帧：
     *   · 首帧（电脑端还没有底图，必须给一张完整的）
     *   · 分辨率变化（底图尺寸对不上）
     *   · 变化瓦片过多（超过 [FULL_FRAME_TILE_RATIO]）—— 此时增量没有收益，
     *     反而多了一堆小 JPEG（每张小图还有各自的 JPEG 头开销）。
     *
     * 为什么用瓦片而不是精确到矩形：瓦片对齐后拷贝和贴图都是整块内存操作，
     * 不需要处理任意边界，CPU 开销稳定可预测；代价只是略微多传一点边缘像素。
     */
    private fun encodeAndEnqueue(img: Image, capturedAt: Long) {
        val t0 = SystemClock.elapsedRealtime()

        val src = imageToSendBitmap(img)
        val t1 = SystemClock.elapsedRealtime()

        val w = src.width
        val h = src.height
        val seq = seqGen.incrementAndGet()

        // 需要整帧的情况：首帧 / 尺寸变化 / 上一帧快照丢了
        val sizeChanged = (w != prevFrameW || h != prevFrameH)
        if (!sentFullFrame || sizeChanged || prevFrameBitmap == null) {
            val data = compressFrameWithCap(src)
            rememberFrame(src)
            sentFullFrame = true
            lastDirtyTiles = 0
            lastTotalTiles = 0
            lastFullFrameBytes = data.size
            enqueue(seq, capturedAt, data, null)
            msConvert = t1 - t0
            msCompress = SystemClock.elapsedRealtime() - t1
            lastFrameBytes = data.size
            capturedCount++
            reportStats(capturedAt)
            if (src !== paddedBitmap) src.recycle()
            return
        }

        // ---- 逐瓦片比对，挑出变化块 ----
        val t2 = SystemClock.elapsedRealtime()
        val dirty = diffTiles(src)
        val t3 = SystemClock.elapsedRealtime()

        val totalTiles = ((w + TILE_SIZE - 1) / TILE_SIZE) * ((h + TILE_SIZE - 1) / TILE_SIZE)
        lastDirtyTiles = dirty.size
        lastTotalTiles = totalTiles

        // 变化太多 → 增量不划算，直接整帧（一张大 JPEG 比几百张小 JPEG 省得多）
        if (dirty.isEmpty() || dirty.size > (totalTiles * FULL_FRAME_TILE_RATIO).toInt()) {
            val data = compressFrameWithCap(src)
            rememberFrame(src)
            // 变化为空也把快照更新掉（内容其实一样，更新无副作用）
            enqueue(seq, capturedAt, data, null)
            msConvert = t1 - t0
            msCompress = SystemClock.elapsedRealtime() - t3
            lastFrameBytes = data.size
            lastFullFrameBytes = data.size
            capturedCount++
            reportStats(capturedAt)
            if (src !== paddedBitmap) src.recycle()
            return
        }

        // ---- 只编码变化的瓦片 ----
        val (body, meta) = encodeTiles(src, dirty)

        // ⚠️ 编完再判一次：**按实际字节数**和整帧比，增量不划算就丢掉重发整帧。
        //
        // 为什么不能只靠前面的"瓦片数量占比"：
        //   每张小 JPEG 都有自己的头（几百字节）和独立的熵编码重置。实测 720p 下
        //   20 个小瓦片编出来 14.8KB，而一整帧只要 19.4KB —— 数量占比才 8%，
        //   字节数却已经到 76%，省不下多少。全屏滚动时更夸张：391 块编出来
        //   282KB，是整帧的 **5.25 倍**（数量占比 62%）。
        //   所以真正的判据是字节数：只要比整帧大，就整帧发，绝不发更贵的增量包。
        if (body.size >= lastFullFrameBytes) {
            val data = compressFrameWithCap(src)
            rememberFrame(src)
            enqueue(seq, capturedAt, data, null)
            msConvert = t1 - t0
            msCompress = SystemClock.elapsedRealtime() - t3
            lastFrameBytes = data.size
            lastFullFrameBytes = data.size
            capturedCount++
            reportStats(capturedAt)
            if (src !== paddedBitmap) src.recycle()
            return
        }

        rememberFrame(src)
        enqueue(seq, capturedAt, body, meta)

        msConvert = t1 - t0
        msCompress = SystemClock.elapsedRealtime() - t3
        lastFrameBytes = body.size
        capturedCount++
        reportStats(capturedAt)

        // 无 padding 的常见路径下 imageToSendBitmap 返回的就是复用的 padded 位图，
        // **不能 recycle**（下一帧还要往里拷）；只有它是新分配出来的才需要回收
        if (src !== paddedBitmap) src.recycle()
        // 让编译器/读者都看见这几个时刻都被用到了
        if (t2 < 0) Log.d(TAG, "unreachable")
    }

    /** 压缩整帧，并在超过帧上限时降级（沿用原来的两段式策略）。 */
    private fun compressFrameWithCap(src: Bitmap): ByteArray {
        var data = compressJpeg(src, currentJpegQuality)
        if (data.size > currentMaxFrameSize) {
            val smaller = Bitmap.createScaledBitmap(
                src,
                (src.width * 7 / 10).coerceAtLeast(1),
                (src.height * 7 / 10).coerceAtLeast(1),
                false
            )
            data = compressJpeg(smaller, 25)
            smaller.recycle()
        }
        return data
    }

    /** 把当前帧留作下一帧的比对基准。 */
    private fun rememberFrame(src: Bitmap) {
        val cur = prevFrameBitmap
        if (cur == null || cur.isRecycled || cur.width != src.width || cur.height != src.height) {
            cur?.recycle()
            prevFrameBitmap = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        }
        // 用 copyPixelsToBuffer 走整块内存拷贝，比逐像素 setPixel 快得多
        val px = IntArray(src.width * src.height)
        src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)
        prevFrameBitmap!!.setPixels(px, 0, src.width, 0, 0, src.width, src.height)
        prevFrameW = src.width
        prevFrameH = src.height
        prevPixels = px
    }

    /**
     * 找出和上一帧不同的瓦片，返回 (x, y) 列表（像素坐标，已按 [TILE_SIZE] 对齐）。
     *
     * 逐像素比较两个 IntArray。用 `getPixels` 一次性取整帧到 IntArray，
     * 而不是嵌套调用 `getPixel()` —— 后者每次都有 JNI 跨层开销，1080p 下慢到不可用。
     */
    private fun diffTiles(src: Bitmap): List<Pair<Int, Int>> {
        val prev = prevFrameBitmap ?: return emptyList()
        val w = src.width
        val h = src.height
        val cur = curPixels?.takeIf { it.size == w * h } ?: IntArray(w * h).also { curPixels = it }
        src.getPixels(cur, 0, w, 0, 0, w, h)
        val old = prevPixels?.takeIf { it.size == w * h } ?: IntArray(w * h).also { prevPixels = it }
        prev.getPixels(old, 0, w, 0, 0, w, h)

        val out = ArrayList<Pair<Int, Int>>(64)
        var ty = 0
        while (ty < h) {
            val th = minOf(TILE_SIZE, h - ty)
            var tx = 0
            while (tx < w) {
                val tw = minOf(TILE_SIZE, w - tx)
                if (tileDiffers(cur, old, w, tx, ty, tw, th)) out.add(tx to ty)
                tx += TILE_SIZE
            }
            ty += TILE_SIZE
        }
        return out
    }

    /**
     * 一个瓦片是否「有实质变化」。
     *
     * 不是「有任何一个像素不同」就算变 —— JPEG 本身有损、屏幕也有噪声，
     * 那样会导致整屏永远被判为"脏"。这里要求：差异明显的像素达到一定数量，
     * 或者出现单个差异极大的像素（比如一行新文字）。
     */
    private fun tileDiffers(
        cur: IntArray, old: IntArray, stride: Int,
        x0: Int, y0: Int, tw: Int, th: Int
    ): Boolean {
        var changed = 0
        var y = y0
        while (y < y0 + th) {
            val row = y * stride
            var x = x0
            while (x < x0 + tw) {
                val a = cur[row + x]
                val b = old[row + x]
                if (a != b) {
                    // 分通道算差值，避免把「颜色微抖」误判成变化
                    val dr = kotlin.math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
                    val dg = kotlin.math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
                    val db = kotlin.math.abs((a and 0xFF) - (b and 0xFF))
                    val d = dr + dg + db
                    if (d >= PIXEL_DIFF_BIG) return true      // 一个像素差很多 → 立刻判脏
                    if (d >= PIXEL_DIFF_MIN) changed++
                }
                x++
            }
            y++
        }
        return changed >= TILE_DIRTY_PIXELS
    }

    /**
     * 把变化瓦片编码成**一个** JPEG 拼接体 + 元信息。
     *
     * 为什么把瓦片拼成一个 body 而不是每个瓦片一个 HTTP 请求：
     * 一次请求省掉 N 次 TCP/HTTP 往返和 N 份请求头，小图尤其明显。
     */
    private fun encodeTiles(src: Bitmap, dirty: List<Pair<Int, Int>>): Pair<ByteArray, TileMeta> {
        val w = src.width
        val h = src.height
        val out = java.io.ByteArrayOutputStream(64 * 1024)
        val metas = ArrayList<Triple<Int, Int, Int>>(dirty.size)

        for ((x, y) in dirty) {
            val tw = minOf(TILE_SIZE, w - x)
            val th = minOf(TILE_SIZE, h - y)
            // createBitmap 带子区域会新建对象；每帧几十次分配交给 GC 即可，
            // 不做位图池（池化会引入跨帧生命周期 bug，收益也不大）。
            val tile = Bitmap.createBitmap(src, x, y, tw, th)
            val bytes = compressJpeg(tile, currentJpegQuality)
            tile.recycle()
            out.write(bytes)
            metas.add(Triple(x, y, bytes.size))
        }
        return out.toByteArray() to TileMeta(w, h, TILE_SIZE, TILE_SIZE, metas)
    }

    /** 统一入队（含丢旧帧策略）。 */
    private fun enqueue(seq: Long, capturedAt: Long, data: ByteArray, meta: TileMeta?) {
        for (s in senders) {
            if (!s.alive) continue
            if (s.frameQ.size >= SEND_QUEUE_CAP) {
                s.frameQ.pollFirst()
                droppedCount++
            }
            s.frameQ.offerLast(FramePacket(seq, capturedAt, data, meta))
        }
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
        // 增量传输的帧快照也要一起释放：虚拟屏重建后尺寸可能变，旧快照没用
        // 还占着几 MB（1080p 一张就 ~8MB），留着纯浪费。
        try { prevFrameBitmap?.recycle() } catch (_: Throwable) {}
        prevFrameBitmap = null
        try { tileScratch?.recycle() } catch (_: Throwable) {}
        tileScratch = null
        prevPixels = null
        curPixels = null
        prevFrameW = 0
        prevFrameH = 0
        sentFullFrame = false
        lastDirtyTiles = 0
        lastTotalTiles = 0
        lastFullFrameBytes = 0
    }

    // ───────────────────────── 发送 ─────────────────────────

    private fun startUploaders() {
        uploadersRunning = true
        for (s in senders) {
            for (i in 0 until UPLOAD_THREADS) {
                val t = Thread({ uploadLoop(s) }, "mirror-upload-${s.ip}-$i")
                t.isDaemon = true
                t.start()
                uploaders.add(t)
            }
        }
    }

    private fun uploadLoop(s: PcSender) {
        while (uploadersRunning || s.frameQ.isNotEmpty()) {
            val p = try {
                s.frameQ.pollFirst(200, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue

            val t0 = SystemClock.elapsedRealtime()
            val err = uploadFrame(s, p.data, p.tsMs, p.seq, p.tiles)
            val dt = SystemClock.elapsedRealtime() - t0
            if (err == null) {
                msUpload = dt
                okCount++
                s.ok++
                s.consecFail = 0
            } else {
                failCount++
                s.fail++
                s.consecFail++
                s.lastErr = err
                if (s.consecFail == 1 || s.consecFail % 30 == 0) {
                    sendResult("[$s] 上传失败(${s.consecFail} 次): $err")
                }
                if (s.consecFail >= MAX_CONSEC_FAIL) {
                    s.alive = false
                    sendResult("[$s] 连续失败 ${s.consecFail} 次，已停止向它发送")
                    if (senders.all { !it.alive }) {
                        sendResult("所有电脑都失联，停止投屏。最后错误: $err")
                        mainHandler.post { stopMirror() }
                    }
                    return   // 该 PC 的发送线程退出，其余 PC 不受影响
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
    private fun uploadFrame(
        s: PcSender, data: ByteArray, tsMs: Long, seq: Long, tiles: TileMeta?
    ): String? {
        return try {
            val conn = URL("${s.base}/upload").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            // 5423 已加鉴权：与主服务同一个 token
            conn.setRequestProperty("Authorization", "Bearer ${ConnectionManager.getSecretToken()}")
            conn.setRequestProperty("Content-Type", "image/jpeg")
            conn.setRequestProperty("Connection", "keep-alive")
            conn.setRequestProperty("X-Capture-Ts", tsMs.toString())
            conn.setRequestProperty("X-Seq", seq.toString())
            conn.setRequestProperty("X-Ctrl", if (ctrlReady()) "1" else "0")
            // 增量帧：带上瓦片布局。头长度有限（几百块 → 几 KB），远小于 body，安全。
            if (tiles != null) {
                conn.setRequestProperty("X-Tiles", tiles.headerValue())
                conn.setRequestProperty("X-Tile-Format", "jpeg")
            }
            conn.setFixedLengthStreamingMode(data.size)
            conn.outputStream.use { it.write(data) }

            val code = conn.responseCode
            var resp: ByteArray? = null
            try {
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                resp = stream?.use { it.readBytes() }
            } catch (_: Exception) {
            }
            if (code in 200..299) {
                execRemoteCmds(resp)   // 反向控制命令搭响应的顺风车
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

        // 状态回传界面（替代参考工程的 LocalBroadcastManager 广播）
        // 增量传输时把「变化瓦片/总瓦片」也显示出来，一眼能看出省了多少
        val tileInfo = if (lastTotalTiles > 0) {
            " | 瓦片 $lastDirtyTiles/$lastTotalTiles"
        } else ""
        _fpsFlow.value = String.format(
            "采集 %.1f | 送达 %.1f | ok %d / 失败 %d / 丢 %d | 队列 %d | %dx%d | 转换 %d 压缩 %d 上传 %d ms | %.0fKB%s",
            captureFps, deliverFps, okCount, failCount, droppedCount,
            senders.sumOf { it.frameQ.size }, capW, capH,
            msConvert, msCompress, msUpload, lastFrameBytes / 1024.0, tileInfo
        )
    }

    // ───────────────────────── 停止 / 释放 ─────────────────────────

    /** 画质档位的分辨率变化时重建虚拟屏（JPEG 质量/帧上限已即时生效，无需重建） */
    fun requestRebuildDisplay() {
        mainHandler.post {
            if (!isRunning) return@post
            sendResult("切换分辨率：重建虚拟屏...")
            teardownDisplay()
            if (setupDisplay()) {
                sendResult("投屏中 · ${capW}x$capH（已切换分辨率）")
            } else {
                sendResult("虚拟屏重建失败，停止投屏")
                finishLoop()
            }
        }
    }

    /** 当前物理旋转（服务里拿不到 Activity 的 configChanges，直接读 Display） */
    @Suppress("DEPRECATION")
    private fun currentRotation(): Int = try {
        (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager)
            .defaultDisplay.rotation
    } catch (_: Throwable) { android.view.Surface.ROTATION_0 }

    /** 物理旋转监听：手机横竖屏切换时重建虚拟屏（电脑端画面/窗口随之转成横屏或竖屏）。
     * 原先每 1s 轮询一次，改成 DisplayManager 事件驱动 —— 只在屏幕方向真变化时才回调，
     * 省掉整段常驻轮询。 */
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    private val rotationChangedHandler = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val r = currentRotation()
            if (r != lastAppliedRotation) {
                lastAppliedRotation = r
                sendResult("屏幕方向变化，正在重建虚拟屏…")
                requestRebuildDisplay()
            }
        }
    }

    // DisplayListener 注册失败的兜底：退回 1s 轮询
    private val rotationPollRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val r = currentRotation()
            if (r != lastAppliedRotation) {
                lastAppliedRotation = r
                sendResult("屏幕方向变化，正在重建虚拟屏…")
                requestRebuildDisplay()
            }
            mainHandler.postDelayed(this, 1000)
        }
    }

    private fun startRotationWatch() {
        try {
            if (displayListener != null) return
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
            displayManager = dm
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {}
                override fun onDisplayRemoved(displayId: Int) {}
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == android.view.Display.DEFAULT_DISPLAY) {
                        // DisplayListener 可能在任意线程回调，回主线程统一处理
                        mainHandler.post(rotationChangedHandler)
                    }
                }
            }
            displayListener = listener
            dm.registerDisplayListener(listener, mainHandler)
        } catch (e: Exception) {
            // 个别 ROM 注册失败：退回 1s 轮询，保证旋转重建不失效
            mainHandler.removeCallbacks(rotationPollRunnable)
            mainHandler.postDelayed(rotationPollRunnable, 1500)
        }
    }

    private fun stopRotationWatch() {
        try {
            displayManager?.let { dm ->
                displayListener?.let { dm.unregisterDisplayListener(it) }
            }
        } catch (_: Exception) {
        }
        displayManager = null
        displayListener = null
        mainHandler.removeCallbacks(rotationPollRunnable)
        mainHandler.removeCallbacks(rotationChangedHandler)
    }

    /** 公开给界面：投屏是否正在运行（界面自身状态可能不准，以此为准） */
    fun isMirrorRunning(): Boolean = isRunning

    /**
     * 运行中按新设置"重新开始投屏"：重读 清晰度/音质/模式，重建虚拟屏、重启音频采集。
     * 不销毁服务、复用 MediaProjection 授权，但效果等同重新开始，
     * 电脑端会按新的参数重新接收（仅音频时还会把残留画面换成占位图）。
     */
    private fun applySettingsAndRebuild() {
        if (!isRunning) return
        mainHandler.post {
            if (!isRunning) return@post
            sendResult("正在按新设置重新投屏…")
            // 重新读取全部设置
            currentJpegQuality = PhoneHubMirrorService.getCurrentJpegQuality(this)
            currentMaxFrameSize = PhoneHubMirrorService.getCurrentMaxFrameSize(this)
            currentAudioSampleRate = PhoneHubMirrorService.getCurrentAudioSampleRate(this)
            currentAudioChunkMs = PhoneHubMirrorService.getCurrentAudioChunkMs(this)
            mirrorMode = PhoneHubMirrorService.getMirrorMode(this)

            // 重启音频采集（音质在启动时读取，必须重启才生效）
            stopAudioCapture()
            // 重建虚拟屏（清晰度/分辨率/屏幕方向可能都变了）
            teardownDisplay()
            if (!setupDisplay()) {
                sendResult("重建虚拟屏失败，停止投屏")
                finishLoop()
                return@post
            }
            // 重启音频（仅画面模式也保持与原来一致：照常启动，只是不发送）
            try {
                mediaProjection?.let { startAudioCapture(it) }
            } catch (e: Throwable) {
                Log.w(TAG, "重启音频采集失败: ${e.message}")
            }
            // 通知电脑端当前模式（仅音频 → 它会把残留画面换成占位图）
            notifyPcMode(mirrorMode)
            sendResult("已按新设置重新投屏 · ${capW}x$capH")
        }
    }

    /** 通知每台电脑当前投屏模式（0=音视频 1=仅音频 2=仅画面） */
    private fun notifyPcMode(mode: Int) {
        Thread {
            for (s in senders) {
                try {
                    val conn = URL("${s.base}/mode?mode=$mode")
                        .openConnection() as HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Authorization", "Bearer ${ConnectionManager.getSecretToken()}")
                    conn.connectTimeout = 2000
                    conn.readTimeout = 2000
                    conn.setFixedLengthStreamingMode(0)
                    conn.responseCode
                    conn.disconnect()
                } catch (e: Exception) {
                    Log.w(TAG, "通知 $s 模式失败: ${e.message}")
                }
            }
        }.start()
    }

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
        stopAudioCapture()
        teardownDisplay()
        mediaProjection = null
        releasePaddedBitmap()
        releaseKeepAwake()
    }

    /** 投屏期间持有 CPU 唤醒锁 + 低延迟 Wi-Fi 锁，防退后台/灭屏后周期性卡顿 */
    private fun acquireKeepAwake() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneHub:MirrorCpu")
                    .apply { setReferenceCounted(false); acquire(KEEP_AWAKE_TIMEOUT_MS) } // 4h 兜底
                // 启动续期，避免 4 小时后超时失效（长时间投屏）
                mainHandler.removeCallbacks(keepAwakeRenew)
                mainHandler.postDelayed(keepAwakeRenew, KEEP_AWAKE_RENEW_MS)
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (wifiLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY      // API29+：灭屏低延迟
                else
                    @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wm.createWifiLock(mode, "PhoneHub:MirrorWifi")
                    .apply { setReferenceCounted(false); acquire() }
            }
            Log.i(TAG, "防卡顿双锁已持有 (CPU + Wi-Fi LowLatency)")
        } catch (e: Throwable) {
            Log.w(TAG, "持有双锁失败: ${e.message}")
        }
    }

    private fun releaseKeepAwake() {
        try { mainHandler.removeCallbacks(keepAwakeRenew) } catch (_: Throwable) {}
        try { wakeLock?.release() } catch (_: Throwable) {}
        wakeLock = null
        try { wifiLock?.release() } catch (_: Throwable) {}
        wifiLock = null
    }

    private fun stopUploaders() {
        uploadersRunning = false
        for (s in senders) {
            s.frameQ.clear()
            s.audioQ.clear()
        }
        for (t in uploaders) {
            try { t.interrupt() } catch (_: Throwable) {}
        }
        uploaders.clear()
    }

    // ══════════════ 内部录音（AudioPlaybackCapture，Android 10+）══════════════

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
    private fun startAudioCapture(mp: MediaProjection) {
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
                    for (s in senders) {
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

    private fun audioLoop(rec: AudioRecord, chunkBytes: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buf = ByteArray(chunkBytes)
        var seq = 0L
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
            // 分发到每台 PC 的音频队列（各自线程上传，单台卡顿不拖累其他）
            val chunk = AudioChunk(seq++, buf.copyOf(n))
            var queued = false
            for (s in senders) {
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
    private fun audioSenderLoop(s: PcSender) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        while (audioRunning || s.audioQ.isNotEmpty()) {
            val c = try {
                s.audioQ.pollFirst(200, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue
            if (!s.alive) break
            if (postAudioChunk(s, c.data, c.data.size, c.seq)) {
                s.consecFail = 0
            } else {
                s.consecFail++
                s.fail++
                s.lastErr = lastAudioErr
                Log.w(TAG, "[$s] 音频上传失败(${s.consecFail}): $lastAudioErr")
                if (s.consecFail >= MAX_CONSEC_FAIL) {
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

    private fun stopAudioCapture() {
        audioRunning = false
        try { audioRecord?.stop() } catch (_: Throwable) {}
        try { audioThread?.interrupt() } catch (_: Throwable) {}
        audioThread = null
        try { audioRecord?.release() } catch (_: Throwable) {}
        audioRecord = null
    }

    // ───────────────────────── 反向控制（PC 鼠标 → 手机点击）─────────────────────

    private fun ctrlReady(): Boolean {
        return PhoneHubAccessibilityService.instance != null &&
            android.provider.Settings.canDrawOverlays(this)
    }

    /**
     * 解析 PC 响应里捎带的命令并执行。
     * PC 把待执行命令排在 /upload、/audio 的响应里带回（延迟 ≤ 一帧间隔）。
     */
    private fun execRemoteCmds(body: ByteArray?) {
        if (body == null || body.size < 8) return
        try {
            val s = String(body, Charsets.UTF_8)
            if (!s.contains("\"cmds\"")) return
            val arr = org.json.JSONObject(s).optJSONArray("cmds") ?: return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val offx = o.optInt("offx", 0)
                val offy = o.optInt("offy", 0)
                when (o.optString("type")) {
                    "tap" -> handleRemoteTap(
                        o.optDouble("fx", -1.0).toFloat(),
                        o.optDouble("fy", -1.0).toFloat(),
                        offx, offy
                    )
                    "swipe" -> handleRemoteSwipe(
                        o.optDouble("fx1", -1.0).toFloat(),
                        o.optDouble("fy1", -1.0).toFloat(),
                        o.optDouble("fx2", -1.0).toFloat(),
                        o.optDouble("fy2", -1.0).toFloat(),
                        o.optInt("ms", 300), offx, offy
                    )
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** 真实物理屏尺寸。不能用 resources.displayMetrics —— 建了 400 宽虚拟屏后，
     * 部分 ROM 的 displayMetrics 会被配置变更污染成虚拟屏尺寸，坐标被缩到角落。 */
    @Suppress("DEPRECATION")
    private fun realScreenSize(): Pair<Int, Int> {
        val dm = android.util.DisplayMetrics()
        (applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.getRealMetrics(dm)
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    /** 归一化坐标 (0..1，相对镜像画面) → 真实屏幕坐标：悬浮标记 + 无障碍注入点击 */
    private fun handleRemoteTap(fx: Float, fy: Float, offx: Int = 0, offy: Int = 0) {
        if (fx.isNaN() || fy.isNaN()) return
        val dm = realScreenSize()
        val x = (fx.coerceIn(0f, 1f) * dm.first).toInt() + offx
        val y = (fy.coerceIn(0f, 1f) * dm.second).toInt() + offy
        showTapMarker(x.toFloat(), y.toFloat())
        // 主工程的无障碍服务由 PhoneHubAccessibilityService 提供（原参考工程是自带的
        // MirrorAccessibilityService，已废掉，全 app 只保留一个无障碍服务）
        val acc = PhoneHubAccessibilityService.instance
        if (acc == null) {
            Log.w(TAG, "点击注入失败：无障碍服务未开启（设置→辅助功能→PhoneHub）")
            sendResult("点击注入失败：请开启 PhoneHub 无障碍服务")
        } else {
            acc.performTap(x.toFloat(), y.toFloat())
        }
    }

    /** 归一化起止坐标 → 真实屏幕坐标：标记起止点 + 无障碍注入直线滑动 */
    private fun handleRemoteSwipe(fx1: Float, fy1: Float, fx2: Float, fy2: Float,
                                  ms: Int, offx: Int = 0, offy: Int = 0) {
        if (fx1.isNaN() || fy1.isNaN() || fx2.isNaN() || fy2.isNaN()) return
        val dm = realScreenSize()
        val x1 = (fx1.coerceIn(0f, 1f) * dm.first).toInt() + offx
        val y1 = (fy1.coerceIn(0f, 1f) * dm.second).toInt() + offy
        val x2 = (fx2.coerceIn(0f, 1f) * dm.first).toInt() + offx
        val y2 = (fy2.coerceIn(0f, 1f) * dm.second).toInt() + offy
        showTapMarker(x1.toFloat(), y1.toFloat())
        mainHandler.postDelayed({ showTapMarker(x2.toFloat(), y2.toFloat()) }, ms.toLong().coerceAtMost(3000))
        val acc = PhoneHubAccessibilityService.instance
        if (acc == null) {
            Log.w(TAG, "滑动注入失败：无障碍服务未开启（设置→辅助功能→PhoneHub）")
            sendResult("滑动注入失败：请开启 PhoneHub 无障碍服务")
        } else {
            acc.performSwipe(
                x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(),
                ms.toLong().coerceIn(150, 3000))
        }
    }

    /** 悬浮窗标记点击位置：绿色圆圈闪现 ~450ms（需悬浮窗权限） */
    private fun showTapMarker(x: Float, y: Float) {
        mainHandler.post {
            try {
                val wm = applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val size = 56
                val v = android.view.View(this).apply {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(0x3300E676)
                        setStroke(4, 0xFF7BD88F.toInt())
                    }
                }
                val lp = android.view.WindowManager.LayoutParams(
                    size, size,
                    android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    android.graphics.PixelFormat.TRANSLUCENT
                )
                lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
                // ⚠️ 必须加这两个 flag，否则 (x, y) 的原点不是屏幕左上角：
                // TYPE_APPLICATION_OVERLAY 默认被系统栏内缩（状态栏/导航栏），
                // 于是绿圈会比真实注入点**低一个状态栏的高度** —— 看起来就是"点击位置有偏移"，
                // 但实际 dispatchGesture 用的是真实屏幕坐标、点的位置是对的。
                // 加上之后绿圈和注入点才在同一个坐标系里，能直接对照。
                lp.flags = lp.flags or
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                lp.x = (x - size / 2).toInt().coerceAtLeast(0)
                lp.y = (y - size / 2).toInt().coerceAtLeast(0)
                wm.addView(v, lp)
                mainHandler.postDelayed({
                    try { wm.removeView(v) } catch (_: Throwable) {}
                }, 450)
            } catch (e: Throwable) {
                Log.w(TAG, "悬浮标记失败: ${e.message}")
            }
        }
    }

    private fun postAudioStart(): Boolean {
        var anyOk = false
        for (s in senders) {
            val ok = try {
                val conn = URL("${s.base}/audio_start?rate=$currentAudioSampleRate&ch=2&bits=16&mode=$mirrorMode")
                    .openConnection() as HttpURLConnection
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

    private fun postAudioChunk(s: PcSender, data: ByteArray, len: Int, seq: Long): Boolean {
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

    private fun finishLoop() {
        isRunning = false
        stopRotationWatch()
        releaseCapture()
        stopUploaders()
        SharedNotificationHelper.setMirror(this, null)   // 常驻通知里清掉投屏状态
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
        stopRotationWatch()
        notifyPcStop()
        releaseCapture()
        stopUploaders()
        SharedNotificationHelper.setMirror(this, null)   // 常驻通知里清掉投屏状态
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf()

        val tail = if (failCount > 0) "，失败 $failCount 帧" else ""
        sendResult("投屏已停止，共发送 $okCount 帧$tail；下次开始无需再授权")
    }

    private fun notifyPcStop() {
        Thread {
            for (s in senders) {
                try {
                    val conn = URL("${s.base}/stop").openConnection() as HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Authorization", "Bearer ${ConnectionManager.getSecretToken()}")
                    conn.connectTimeout = 2000
                    conn.readTimeout = 2000
                    conn.setFixedLengthStreamingMode(0)
                    conn.responseCode
                    conn.disconnect()
                    Log.i(TAG, "已通知 $s 停止录制")
                } catch (e: Exception) {
                    Log.w(TAG, "通知 $s 停止失败: ${e.message}")
                }
            }
        }.start()
    }

    private fun compressJpeg(bmp: Bitmap, quality: Int): ByteArray =
        ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
            out.toByteArray()
        }

    private fun sendResult(msg: String) {
        _resultFlow.value = msg
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "PhoneHub 投屏", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }

    // buildNotification 已删：常驻通知统一走 SharedNotificationHelper.buildPersist
    //（"PhoneHub 投屏运行中"并进全 app 唯一的 ID=1001 常驻通知，2026-10-05）

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        releaseCapture()
        stopUploaders()
        if (okCount > 0) {
            notifyPcStop()
        }
        SharedNotificationHelper.setMirror(this, null)   // 常驻通知清投屏状态
        if (instance === this) instance = null
        super.onDestroy()
    }
}
