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
import java.util.concurrent.atomic.AtomicInteger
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
        //
        // ⚠️ 2026-10-16 又往下补了一档「省流量」（level 0）：
        //   上调之后最低档变成 720宽/q55，实测整帧 ~156KB（见 compressFrameWithCap 的字节判据），
        //   弱网/慢电脑下偏高。补一个真正低码率的档，但**不是当年那种糊到看不清的 400/q25**：
        //   取 540宽/q40/90KB —— 按真机比例 540×1170 实测约 90KB，文字勉强可辨、体积只有旧最低档一半多。
        //   默认档仍是 index 1（原 720/q55），老用户的观感不变；要省流量才手动选 level 0。
        private val QUALITY_LEVELS = intArrayOf(40, 55, 70, 78, 85)  // 从低到高
        private val RESOLUTION_WIDTHS = intArrayOf(540, 720, 1080, 1440, 2340)  // 对应宽度（超过真机宽=原生）
        private val FRAME_SIZE_CAPS = intArrayOf(90_000, 200_000, 500_000, 900_000, 2_000_000)

        // ── 省带宽档（2026-10-18，目标 3）─────────────────────────
        /**
         * 「抗抖动」档用**独立开关**（isEcoTier）而不是塞进上面的数组，
         * 因为它同时约束"分辨率 + 码率上限"，和按宽度查表的档位语义不同。
         * 详见 [isEcoTier] 的注释。
         */
        /** 省带宽档的目标尺寸：720×1560（竖屏原生比例，无需裁剪）。 */
        private const val ECO_TARGET_W = 720
        private const val ECO_TARGET_H = 1560
        /** 省带宽档的 H.264 码率上限（bps）。 */
        private const val ECO_MAX_BPS = 800_000
        /** 省带宽档的显示名（投屏页清晰度区显示）。 */
        const val ECO_LABEL = "抗抖动 · 720x1560"

        /** 档位显示名（投屏页清晰度下拉框用）。⚠️ 必须与上面三个数组**同序等长**。 */
        val QUALITY_LABELS = arrayOf(
            "省流量 · 540宽",
            "流畅 · 720宽",
            "标清 · 1080宽",
            "高清 · 1440宽",
            "原生 · 2340宽",
        )

        // ── 自适应码率（ABR）参数（2026-10-18，目标 1）───────────────
        /**
         * RTT 阈值（ms）。为什么是这三个值：
         *   · 实测本方案在共享 WiFi 上 ping mdev 9.2ms（B 机）/ 5.4ms（A 机），
         *     所以「好」定在 25ms、「差」定在 45ms；
         *   · 60fps 每帧预算 16.7ms，RTT 超过 ~45ms 说明链路已经在堆积了。
         */
        private const val ABR_RTT_GOOD_MS = 25.0
        private const val ABR_RTT_HIGH_MS = 45.0
        /** 采样不足这个数之前不决策（避免刚连上时的抖动误导）。 */
        private const val ABR_MIN_SAMPLES = 8
        /** 连续这么多次"好"样本才升一档码率（谨慎进攻）。 */
        private const val ABR_UP_STABLE = 12
        /** 降档系数（每次降到 80%）、升档系数（每次升到 110%）。 */
        private const val ABR_DOWN_FACTOR = 0.8
        private const val ABR_UP_FACTOR = 1.1
        /** 两次改码率的最小间隔（ms）。改太频会让画质"呼吸"。 */
        private const val ABR_MIN_INTERVAL_MS = 500L
        /**
         * ABR 的码率上下限。为什么下限是 800k：
         *   540p@60fps 下 800k 实测仍可看清文字（H.264 比 JPEG 省太多），
         *   再低就糊得没法用了。
         *
         * ⚠️ 2026-10-25 修（用户 #4「最高画质依旧糊」）：
         *   原来下限**与分辨率无关**，恒 800k。最高画质档 1080×2340@60 被压到 800kbps
         *   = 0.017 bit/px/帧 → 必然糊成一坨（ABR 一旦降档就再也升不回来）。
         *   现在下限按像素算：`max(800_000, px * 10)`（≈0.17 bit/px/帧），
         *   eco 档仍走 ABR_ECO_MIN_BPS 的 800k 硬顶（那档是刻意省带宽）。
         */
        private const val ABR_MIN_BPS = 800_000
        /** 下限的像素系数：px * 10 ≈ 0.17 bit/px/帧，1080×2340 时约 25M 的 1/4 = 6.3M */
        private const val ABR_MIN_BPS_PER_PX = 10
        /**
         * ABR 上限。原来 6M：1080×2340@60 算出来 8.4M 会被压在 8M 初值之下、
         * 且 ABR 永远升不过 6M。局域网带宽足够，高分辨率档提到 14M
         * （ABR 升档仍是 1.1× 慢速，不会一上来就把链路打爆）。
         */
        private const val ABR_MAX_BPS = 14_000_000
        /** 建屏时的初始码率上限（原来写死 8M，最高画质档一开就被压）。 */
        private const val INITIAL_MAX_BPS = 14_000_000
        /**
         * 抗抖动档的 ABR 下限（P1-3）。
         *
         * 原来抗抖动档把 abrMin 设成 500_000（比通用下限还低 300k）。
         * 但省带宽档的设计目标是「720×1560 @800Kbps 封顶」——
         * 降到 500k 会让这个档位失去"抗抖动"的意义（更糊、且并未省到
         * 更多带宽，H.264 在极低码率下块噪严重）。现在与 [ECO_MAX_BPS]
         * 对齐成同一个 800k：这一档的码率就是**恒定 800k**，
         * 只受 ABR 的升降微调，不会被一路压到 500k。
         */
        private const val ABR_ECO_MIN_BPS = 800_000
        /**
         * RTT 采样的下限（ms）（P1-1）。
         *
         * elapsedRealtime() 是毫秒级时钟，局域网内 32KB 的 POST 常常
         * **不足 1ms** 就完成。老代码把 rtt <= 0 的样本整批丢弃，
         * 结果是"链路越好越采不到样"，EWMA 停在历史高位 → ABR 误判拥塞 →
         * 码率被打到底。见 [measureRtt] 的说明。
         */
        private const val ABR_RTT_FLOOR_MS = 1.0
        /**
         * RTT 采样的上限（ms）。超过视为超时/失败，不进 EWMA。
         * 原来硬编码 2000.0，提成常量便于统一调整。
         */
        private const val ABR_RTT_MAX_MS = 2000.0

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
         * 【优化 #3，2026-10-17】判脏时的采样步长（1=逐像素，2=横竖都隔一个取）。
         *
         * 逐像素比对是过度精确：投屏判脏只要不漏掉明显变化即可；视频/滚动时
         * 整屏都在变，采样也照样判脏。步长 2 → 比对量降到 1/4，实测省 2~4ms/帧。
         * ⚠️ 与 [TILE_DIRTY_PIXELS] 配合：阈值会按 step² 等比缩小（见 [tileDiffers]）。
         */
        private const val PIXEL_SAMPLE_STEP = 2

        /**
         * 变化瓦片占比超过这个比例就退回整帧。
         *
         * 为什么要有这个阈值：几百张小 JPEG 每张都有自己的头（几百字节）和
         * 独立的熵编码重置，总字节数会**超过**一整张大 JPEG。全屏变化时（比如
         * 播视频、翻页）增量反而更费，这时必须退回整帧。
         */
        private const val FULL_FRAME_TILE_RATIO = 0.55f

        /**
         * 【优化 #1，2026-10-17】提前改走整帧的脏块占比阈值（比上面那个更保守）。
         *
         * 上面 0.55 是"编完瓦片后按字节数再判"的兜底；这个是**编码之前**的预判：
         * 脏块占比一超过它就干脆直接编整帧，省掉那段"先编瓦片、发现不划算、再丢弃重编"
         * 的白干开销（原来播视频时几乎每帧都命中，实测手机端只有 11fps）。
         *
         * 取 0.35 的依据：实测 720p 下 20 块（占总数 527 的 3.8%）编出 14.8KB，
         * 已达到整帧 19.4KB 的 76% —— 块数占比远小于字节占比，所以阈值必须往低调。
         */
        private const val EARLY_FULL_FRAME_RATIO = 0.35f

        /**
         * 【优化 #2，2026-10-17】脏瓦片合并时的最大矩形宽度（像素）。
         *
         * 同一行里连续的脏瓦片并成一个宽矩形再编码。限制上限是为了避免
         * "整行都脏"时退化成一个 540 宽的大条 —— 那种情况其实已经接近整帧，
         * 超过上限就切成几段，让每段仍是"局部区域"，编码更省。
         */
        private const val MERGE_MAX_RECT_W = 256

        private const val UPLOAD_THREADS = 3          // 每台 PC 的上传线程数
        private const val SEND_QUEUE_CAP = 8

        /**
         * NAL 批量合并上限（2026-10-18）。
         *
         * 编码器一次 dequeue 常只吐几十~几百字节的小 NAL，逐段发 HTTP 请求时
         * 头开销（几百字节）比数据还大。攒成一批能把它摊薄。
         *
         * ⚠️ 上限不能太大：实测 256KB 时（约 1 秒数据）会让延迟累积、
         *    帧率反而掉到 30 甚至 15fps —— 因为一帧的画面要等攒满才发出去。
         *    现在改成 32KB / 8 段：既摊薄了头开销，又保证最多攒 8 段就发，
         *    配合"队列空立即发"和"关键帧立即发"，延迟基本不受影响。
         */
        private const val BATCH_MAX_BYTES = 32 * 1024
        private const val BATCH_MAX_COUNT = 8

        /**
         * 一批最多攒多久（毫秒）。到点就发，保证延迟上限。
         *
         * 取 4ms：60fps 下每帧间隔 16.7ms，4ms 大约能攒到 1/4 帧的 NAL 段，
         * 既摊薄了 HTTP 头开销，又不会让画面明显滞后。
         * ⚠️ 别调大：实测 12ms 配合长超时轮询会导致帧率崩到 5fps。
         */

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

        // ── 静音不上传（2026-10-26 用户：「当没有音频时就不要发了，没声音发啥啊」）──
        // 背景：AudioPlaybackCapture 在**没有任何声音在播**时照样吐 PCM（全零/近零），
        // 按 48k/2ch/16bit 就是 192 KB/s ≈ 1.54 Mbps **常年空转上传**，用户看网速
        // 以为"投屏在偷跑流量"。实测用户就是靠这个认定"上传网速太快"。
        //
        // 现在：逐块算峰值（16bit PCM 的绝对值最大值），
        //   · 峰值 ≤ AUDIO_SILENCE_PEAK → 判定静音，**不发送**；
        //   · 但每 AUDIO_SILENCE_KEEPALIVE_MS 发 1 块"保活"，让 PC 的音频流不断开
        //     （≈3.8KB/秒 ≈0.03 Mbps，可忽略），恢复出声时能立刻续上；
        //   · 有声音 → 立刻恢复正常逐块上传。
        // 录制不受影响：PC 端 `mirror_server.py` 的录音线程本来就"按块到达时间轴补静音"，
        // 孔洞会被它按墙钟补上（见那边 `silence_written` 逻辑），音画时间轴照样对齐。
        private const val AUDIO_SILENCE_PEAK = 64         // ≈ -54 dBFS（32768 满量程）
        private const val AUDIO_SILENCE_KEEPALIVE_MS = 1000L

        // ── 投屏模式：运行中可随时无缝切换 ──
        const val MODE_BOTH = 0        // 音视频
        const val MODE_AUDIO_ONLY = 1  // 仅音频：手机端不发送画面
        const val MODE_VIDEO_ONLY = 2  // 仅画面：手机端不发送声音

        /**
         * ⛔ 2026-10-23（解决高负载下投屏延迟无上限）：
         * 画面**永远**由电脑端的 scrcpy（走 adb）负责，手机端不再采集/编码/上传任何画面。
         *
         * 之前 mode=音视频 时这里仍然会：建 VirtualDisplay → MediaCodec 硬编 H.264 →
         * 通过 WiFi 往 5423 上传，而服务端已经从 SCRCPY_ONLY 改成直接回 204 丢弃了。
         * 等于白烧一颗大核 + 一直占满 WiFi 上行，scrcpy 的视频流就被挤到排队 ——
         * 这就是「高负载下延迟无上限（>10s）」的主因：TCP 发送缓冲无限堆积，延迟只增不减。
         *
         * 改回 true 才能恢复自研视频链路（仅排障用）。
         */
        /**
         * ⚠️ 2026-10-24 改成**运行时可切**（原来是编译期常量 false）。
         *
         * 两级投屏策略（用户要求）：
         *   1. 默认可画面走电脑端 scrcpy（adb），手机**不采集画面**，只传内录音频；
         *   2. adb/scrcpy 实在连不上时，电脑端发 `mirror_video on=1`，
         *      手机切回**最开始那套自研投屏**（VirtualDisplay → 硬编/JPEG → /upload）。
         *
         * 存 prefs 而不是内存变量：服务可能被系统重启，重启后要沿用上次的模式。
         */
        private const val KEY_CAPTURE_VIDEO = "capture_video"

        fun isCaptureVideo(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean(KEY_CAPTURE_VIDEO, false)
        }

        fun setCaptureVideo(context: Context, on: Boolean) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_CAPTURE_VIDEO, on).apply()
        }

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
         * 获取画质级别（0 ~ QUALITY_LEVELS.size-1，共 5 档）。
         *
         * ⚠️ 默认改成 1（720宽 / 质量 55）。
         * 原来默认 0 = 最低档（旧值宽 400px + 质量 25），画面糊得看不清文字，
         * 用户第一印象就是「太模糊」。默认档该是「清晰且流畅」的平衡点。
         * 2026-10-16 在最前面补了一档「省流量」(level 0 = 540宽/q40)，**默认仍是 index 1**：
         * 老用户的观感不变，要省带宽才手动选 level 0。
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

        /** 获取投屏模式（0=音视频 1=仅音频 2=仅画面）
         *
         * 2026-10-23：恢复成读 prefs（用户要求手机端保留「投屏方式」下拉）。
         * 画面由电脑端 scrcpy 负责，手机端不再采集/上传任何画面；
         * 本值现在只决定**音频**要不要传：MODE_VIDEO_ONLY 不传，其余都传。 */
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

        /**
         * 是否显示投屏**调试信息**（投屏页那行长统计 + "N 秒没出帧"提示）。
         *
         * 2026-10-17 新增：这些信息只在排查卡顿/失败时有用，平时把界面占得很乱，
         * 所以默认**关闭**；想在设置页「显示投屏调试信息」里打开。
         * 另外留一个环境/调试后门：`PHONEHUB_MIRROR_DEBUG=1` 也能强制打开
         * （见 [isDebugInfoEnabled] 的调用方）。
         */
        fun getDebugInfo(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean("show_debug_info", false)   // 默认关
        }

        /**
         * 是否启用 **H.264 硬件编码**（2026-10-18 新增，默认开启）。
         *
         * 开启后投屏走硬件编码器：CPU 占用大幅下降、帧率能到 60fps、
         * 码率远低于逐帧 JPEG。失败会自动回退到 JPEG，不会导致投屏不可用。
         * 设置页留了开关，个别机型编码器异常时可以手动关掉。
         */
        fun isH264Enabled(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean("use_h264", true)   // 默认开
        }

        fun setH264Enabled(context: Context, on: Boolean) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean("use_h264", on).apply()
            // 运行中切换 → 重建虚拟屏（编码路径不同，必须重建）
            instance?.let { svc ->
                if (svc.isRunning) svc.requestRebuildDisplay()
            }
        }

        fun setDebugInfo(context: Context, on: Boolean) {            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean("show_debug_info", on).apply()
            // 同步到正在跑的服务 + 关掉时立刻清空状态行，避免"关了还留着上一帧的字"。
            // ⚠️ _fpsFlow / showDebugInfo 都是**实例**字段，不能在这个 companion 里直接写；
            //    必须经 instance 访问（这里就是踩过一次的 Unresolved reference）。
            instance?.let { svc ->
                svc.showDebugInfo = on
                if (!on) svc.clearStatsLine()
            }
        }

        /** 获取当前画质的JPEG质量 */
        fun getCurrentJpegQuality(context: Context): Int {
            val level = getQualityLevel(context)
            return QUALITY_LEVELS[level]
        }

        /** 获取当前画质的分辨率宽度 */
        fun getCurrentResolutionWidth(context: Context): Int {
            if (isEcoTier(context)) return ECO_TARGET_W
            val level = getQualityLevel(context)
            return RESOLUTION_WIDTHS[level]
        }

        // ── 省带宽档开关（2026-10-18，目标 3）─────────────────────
        /**
         * 「抗抖动」档：固定 **720×1560 @800Kbps**（H.264 路径）。
         *
         * 设计成独立开关而不是塞进 QUALITY 数组，原因：
         *   · 它是**组合**（分辨率 + 码率上限）一起约束，塞进按宽度查表的数组里
         *     会和"1080 宽"这类档位语义混淆；
         *   · 默认关，不影响任何老用户的档位设置（Preferences 里没这个键 = false）。
         *
         * 开启后即便画质选得很高，也只发 720×1560 并以 800Kbps 封顶。
         */
        fun isEcoTier(context: Context): Boolean {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getBoolean("mirror_eco_tier", false)
        }

        fun setEcoTier(context: Context, on: Boolean) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean("mirror_eco_tier", on).apply()
            // 分辨率/码率都变了 → 必须重建虚拟屏
            instance?.let { svc ->
                if (svc.isRunning) svc.requestRebuildDisplay()
            }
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
     *
     * [isH264] 为 true 表示 [data] 是 **H.264 Annex-B 裸流片段**（2026-10-18 新增），
     * 此时 [tiles] 必为 null，电脑端走 ffmpeg 解码而不是 JPEG 解码。
     */
    private class FramePacket(
        val seq: Long,
        val tsMs: Long,
        val data: ByteArray,
        val tiles: TileMeta? = null,
        val isH264: Boolean = false,
        val isKey: Boolean = false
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
    /**
     * 当前虚拟屏**按哪个 H.264 开关建的**（2026-10-25 新增，`applySettingsAndRebuild` 差异判断用）。
     *
     * 为什么不能用 [usingH264]：那是"编码器**实际**跑起来没有"（可能申请 H.264 但回退到 JPEG），
     * 而这里要比较的是"用户**想要**哪条编码路径"。用错的话 H.264 回退机型上会认为
     * "开关没变"，切开关永远不重建。
     */
    @Volatile private var appliedH264Wanted = false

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
    /**
     * 【优化 #2，2026-10-17】最近一帧合并后实际编码的矩形个数。
     * 与 lastDirtyTiles 一起显示，能直接看出"合并"省了多少次 JPEG 编码。
     */
    @Volatile private var lastLastDirtyRects = 0
    /**
     * 【优化 #3】采样比对的像素步长（1=逐像素，2=隔一个取一个）。
     * 见 [PIXEL_SAMPLE_STEP] 的说明。
     */
    private var sampleStep = PIXEL_SAMPLE_STEP

    // ── H.264 硬编码（2026-10-18 新增）──────────────────────────
    /**
     * 硬件 H.264 编码器。非 null 表示当前走**硬编码**路径：
     * VirtualDisplay 直接渲染到编码器的 input Surface，**不经过 Bitmap、不经过 JPEG**。
     *
     * 为什么加它：荣耀 9X（麒麟 810）上软件 JPEG 每帧 60~90ms，只能 11~20fps；
     * 而系统「无线显示器」能 60fps 且不到 1MB/s —— 差别就在它用硬件 H.264。
     * 硬编码走专用芯片、几乎不占 CPU，还有帧间压缩。
     *
     * 失败会自动回退到原来的 JPEG 路径（见 [setupDisplay]），不影响可用性。
     */
    private var h264: H264Encoder? = null
    /** 硬编码是否真的启用（供状态栏/日志显示）。 */
    @Volatile private var usingH264 = false
    /** 硬编码帧计数与字节数（统计用）。 */
    @Volatile private var h264Frames = 0
    @Volatile private var h264Bytes = 0L

    // ── 自适应码率（2026-10-18，目标 1）───────────────────────────
    /**
     * 为什么要自适应：投屏走的是**共享 WiFi 信道**，实测手机 ping B 机
     * mdev 高达 9.2ms —— 而 60fps 每帧预算只有 16.7ms。固定 2.1Mbps 在网络
     * 变差时只会堆积（帧在编码器→网络 这条路上越积越多，表现为"越来越糊+越来越卡"），
     * 不会自己降。所以按 RTT 动态调码率：
     *
     *   · RTT 均值 > [ABR_RTT_HIGH_MS]  → 码率 ×0.8（降，保帧率优先）
     *   · RTT 均值 < [ABR_RTT_GOOD_MS] 且稳定  → 码率 ×1.1（升，画质优先）
     *   · 抖动区间内（GOOD..HIGH）→ 不动，避免来回抖
     *
     * 降是**立即**的（拥塞时不等人），升是**缓慢**的（等 [ABR_UP_STABLE] 次
     * 连续好样本才升一档），这是 ABR 的经典做法：快速退让、谨慎进攻。
     *
     * ⚠️ 只在 H.264 路径生效：JPEG 路径的"码率"由画质档位间接控制，
     *    实时改没有意义（每帧都是独立压缩的）。
     */
    private val abrLock = Object()
    private var abrRttEwma = 0.0            // RTT 指数加权平均（ms）
    private var abrRttCount = 0             // 已累计的样本数（前几个样本不决策）
    private var abrGoodStreak = 0           // 连续"好"样本次数（升档用）
    private var abrBitrate = 0              // 当前码率（bps），0 = 未初始化
    private var abrMin = ABR_MIN_BPS
    private var abrMax = ABR_MAX_BPS
    private var abrLastChangeAt = 0L        // 上次改码率的时刻（限流用）

    /** 记录一次上传请求的 RTT。 */
    /**
     * 记录一次上传请求的 RTT（P1-1：补下限保护）。
     *
     * ⚠️ 为什么必须设下限：`uploadFrame()` 里 t0/t1 都用
     *    `SystemClock.elapsedRealtime()`，而这是**毫秒级**时钟。
     *    局域网内一个 32KB 批次的 POST 常常 **< 1ms**（连接复用 + 本地回环），
     *    于是 elapsedRealtime() 两次读数相等 → rtt == 0.0。
     *    老代码 `if (rtt <= 0.0) return` 把这批样本**整批丢弃**，
     *    后果不是"少几个样本"而是：链路越好、丢得越干净 ——
     *    弱网时反而能正常采样（RTT 大），好链路时一个样本都不进，
     *    EWMA 长期停在很久以前的高位值上 → ABR 永远认为在拥塞 →
     *    码率被打到底（[ABR_MIN_BPS]）且再也升不回来。
     *
     *    现在：0 < rtt < 下限 的样本按 [ABR_RTT_FLOOR_MS] 计入
     *    （它们确实代表"很快"，这正是升档需要的证据），
     *    只有 rtt <= 0（时钟回拨/异常）和 > 上限（超时失败）才丢弃。
     */
    private fun measureRtt(t0: Long, t1: Long) {
        if (!usingH264) return
        var rtt = (t1 - t0).toDouble()
        if (rtt <= 0.0 || rtt > ABR_RTT_MAX_MS) return   // 时钟异常 / 超时失败：丢弃
        // 亚毫秒采样记成下限值（见上面的说明），否则好链路永远采不到样本
        if (rtt < ABR_RTT_FLOOR_MS) rtt = ABR_RTT_FLOOR_MS
        synchronized(abrLock) {
            if (abrRttCount == 0) {
                abrRttEwma = rtt            // 第一个样本直接当基准
            } else {
                abrRttEwma = abrRttEwma * 0.8 + rtt * 0.2
            }
            abrRttCount++
        }
    }

    /**
     * ABR 状态复位（P1-2）。
     *
     * ⚠️ 为什么需要：`abrGoodStreak`（连续"好"样本次数）在**跨投屏会话**
     *    之间不会自动清零。上一次投屏攒到 11 次好样本，用户停止投屏、
     *    换个网络重新开始，第二次第 1 个好样本就让 streak 到 12 →
     *    **立刻升档**，"谨慎进攻"的语义完全失效（网络还没探明白就加码率，
     *    紧接着又拥塞降档，画面质量"呼吸"）。
     *
     *    setupDisplay() 每次建虚拟屏都会调它，所以"重置分辨率/方向/
     *    H.264 开关"这些重建路径也一并覆盖到了。
     */
    /**
     * @param px 本次虚拟屏/编码器的实际像素数（w*h），用来算**与分辨率无关**的码率下限。
     *           2026-10-25（#4）：以前下限恒 800k，1080×2340@60 一旦被 ABR 降到 800k
     *           就是 0.017 bit/px/帧 → 糊成一坨且永远升不回来。现在下限＝max(800k, px*10)
     *           （≈0.17 bit/px/帧），并**夹在码率上限的一半以内**，避免 min>max
     *           让 coerceIn 抛异常（Kotlin 的 coerceIn(min,max) 在 min>max 时会抛）。
     */
    private fun resetAbrState(bps: Int, eco: Boolean, px: Long) {
        synchronized(abrLock) {
            abrBitrate = bps
            if (eco) {
                // 省带宽档是刻意的 800k 硬顶，不参与像素换算
                abrMin = ABR_ECO_MIN_BPS
                abrMax = ECO_MAX_BPS
            } else {
                val pxFloor = (px * ABR_MIN_BPS_PER_PX)
                val safeFloor = minOf(maxOf(ABR_MIN_BPS.toLong(), pxFloor),
                                      (ABR_MAX_BPS / 2).toLong())
                abrMin = safeFloor.toInt()
                abrMax = ABR_MAX_BPS
            }
            abrRttCount = 0
            abrRttEwma = 0.0
            abrGoodStreak = 0
            abrLastChangeAt = 0L
            Log.i("PhoneHubMirror", "abr-reset bitrate=$bps min=$abrMin max=$abrMax px=$px eco=$eco")
        }
    }

    /**
     * 根据 RTT 决定是否改码率。每次上传成功后调用。
     *
     * ⚠️ 限流：两次改码至少隔 [ABR_MIN_INTERVAL_MS]。
     *    编码器 setParameters 不是零成本，且改太频会让画面质量"呼吸"。
     */
    private fun maybeAdaptBitrate() {
        if (!usingH264) return
        val enc = h264 ?: return
        synchronized(abrLock) {
            if (abrRttCount < ABR_MIN_SAMPLES) return     // 样本不够，先攒
            val now = SystemClock.elapsedRealtime()
            if (now - abrLastChangeAt < ABR_MIN_INTERVAL_MS) return

            val rtt = abrRttEwma
            var target = abrBitrate
            if (rtt > ABR_RTT_HIGH_MS) {
                // 拥塞：立即降（0.8），并清零"连续好"计数
                target = (target * ABR_DOWN_FACTOR).toInt()
                abrGoodStreak = 0
            } else if (rtt < ABR_RTT_GOOD_MS) {
                abrGoodStreak++
                if (abrGoodStreak >= ABR_UP_STABLE) {
                    // 连续够多次"好"才升一档（1.1），升完清零重新攒
                    target = (target * ABR_UP_FACTOR).toInt()
                    abrGoodStreak = 0
                }
            } else {
                // 中间区间：不动；同时让好样本计数缓慢回落，
                // 避免"好一下坏一下"也能攒够升档次数
                if (abrGoodStreak > 0) abrGoodStreak--
            }

            // ══════════════════════════════════════════════════════════
            // 【P1-3】抗抖动档必须**硬顶** ECO_MAX_BPS。
            //
            // 老代码只 `coerceIn(abrMin, abrMax)`，而 abrMax 是在
            // setupDisplay() 里按 eco 开关设的。问题是 abrMax/abrMin 是
            // **跨会话残留的实例字段**：用户开着抗抖动档投一次（abrMax=800k），
            // 停止 → 关掉抗抖动档 → 重新开始，setupDisplay() 确实会重设
            // abrMax=6M；但若中途只切了画质档位（走 applySettingsAndRebuild →
            // teardownDisplay → setupDisplay）且此时 eco 仍开着，
            // 那么 abrMax 仍是 800k —— 这是对的。
            //
            // 真正的漏洞在**回退/异常路径**：万一 setupDisplay 没被走到
            // （例如上次投屏以异常收尾、abrMax 停在旧值），或者用户
            // 在 ABR 已经升上去之后才打开抗抖动档，abrBitrate 可能是 6M，
            // 而降档是 ×0.8 逐级往下走 —— 要连续 4~5 次拥塞判定才压到 800k，
            // 这段时间里"抗抖动"档实际跑在 6M/3.8M/2.4M/1.5M，
            // 完全违背这一档"恒定 800k"的设计目标。
            //
            // 现在：除了 coerceIn，再显式取一次 min(ECO_MAX_BPS)，
            // 保证抗抖动档下**任何路径**都不会超过 800k。
            // ══════════════════════════════════════════════════════════
            target = target.coerceIn(abrMin, abrMax)
            if (isEcoTierActive) target = minOf(target, ECO_MAX_BPS)
            if (target == abrBitrate) return
            abrBitrate = target
            abrLastChangeAt = now
            enc.setBitrate(target)
            Log.i(TAG, "[ABR] RTT ewma=%.1fms → 码率 %d kbps%s"
                    .format(rtt, target / 1000,
                            if (isEcoTierActive) "（抗抖动档硬顶 ${ECO_MAX_BPS / 1000}k）" else ""))
        }
    }

    /**
     * 抗抖动档是否处于生效状态（P1-3）。
     *
     * 与 [isEcoTier]（静态读 SharedPreferences）的区别：这里看的是
     * **当前这次投屏**实际生效的档位，由 setupDisplay() 在建虚拟屏时
     * 写入。用它的原因：SharedPreferences 可能在投屏运行中被用户改掉，
     * 而 ABR 决策必须基于"当前编码器实际在跑的档位"，否则会把
     * 用户刚关掉的档位限制继续套在编码器上。
     */
    @Volatile private var isEcoTierActive = false

    // ── NAL 批量合并（2026-10-18）──
    // ⚠️ 批状态**不是**类字段：每个上传线程在 uploadLoop 里各持一份局部变量。
    //    共享类字段会导致多线程互相清空列表 → NoSuchElementException 崩溃（踩过）。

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
        val consecFail = AtomicInteger(0)   // P1-2：3 个 upload 线程 + 音频线程并发 ++，@Volatile 不保证原子性
        @Volatile var lastErr: String? = null
        override fun toString() = "$ip:$port"
    }

    private class AudioChunk(val seq: Long, val data: ByteArray)

    private val senders = mutableListOf<PcSender>()

    /** 取 senders 的**快照**（2026-10-25 审核修 P2-H）。
     *
     * ⚠️ senders 是普通 mutableList：主线程会 clear()/add()，而 notifyPcMode / 音频发送 /
     *   统计等**后台线程**一直在 `for (s in senderSnapshot())` 迭代。两者撞上就抛
     *   ConcurrentModificationException —— Android 默认未捕获异常处理器**直接杀进程**，
     *   表现就是"投屏中莫名闪退"，日志还看不出原因。
     *   所有后台线程一律改用本函数拿快照；写入侧继续用 sendersSync 包着。
     */
    private fun senderSnapshot(): List<PcSender> = synchronized(senders) { ArrayList(senders) }
    private val uploaders = mutableListOf<Thread>()

    @Volatile
    private var uploadersRunning = false
    /** 优化 #4：编码线程来不及处理的帧被丢弃的次数（队列满则丢最旧）。 */
    @Volatile private var encodeDropped = 0

    @Volatile
    private var isRunning = false

    // 已按哪个方向建过虚拟屏（用于检测手机旋转后重建，让电脑端画面跟随横竖屏）
    @Volatile
    private var lastAppliedRotation = -1

    // ── 统计（给界面看，用来定位瓶颈） ──
    // P1-3：以下变量被多个线程读写（upload 线程写 okCount/failCount，
    // drain 线程写 capturedCount，采集线程写 droppedCount，reportStats
    // 在任意线程读全部），缺 @Volatile 会导致可见性缺失 + 脏读。
    @Volatile private var okCount = 0
    @Volatile private var failCount = 0
    @Volatile private var capturedCount = 0
    @Volatile private var droppedCount = 0
    @Volatile private var lastOkSnapshot = 0
    @Volatile private var lastOkSnapshotTs = 0L

    @Volatile private var msConvert = 0L
    @Volatile private var msCompress = 0L
    @Volatile private var msUpload = 0L
    @Volatile private var lastFrameBytes = 0

    /**
     * 统计窗口的起点（**必须用 SystemClock.elapsedRealtime() 绝对时刻**）。
     *
     * ⚠️ 2026-10-17 修的真 bug：这原本叫 fpsWindowStart，被赋成 elapsedRealtime()，
     * 而 reportStats 收到的却是 capturedAt（相对时刻 = elapsedRealtime() - mirrorStartMs），
     * span 算出负数 → `span < 1000` 恒成立 → **整行统计永远不刷新**（状态栏一直空白）。
     * 现在两边统一走绝对时刻，见 [reportStats]。
     */
    @Volatile private var statsWindowStart = 0L
    @Volatile private var windowFrames = 0

    /**
     * 是否显示调试信息（那行长统计 + "3 秒没出帧"提示）。默认关，设置页可开。
     * @Volatile：设置页改了要立刻生效（编码线程/主线程都会读）。
     */
    @Volatile private var showDebugInfo = false

    /** 清空投屏页那行长统计（设置页关掉调试信息时调用，见 setDebugInfo）。 */
    fun clearStatsLine() {
        _fpsFlow.value = ""
    }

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
        capturedCount = 0
        droppedCount = 0
        lastOkSnapshot = 0
        lastOkSnapshotTs = SystemClock.elapsedRealtime()
        windowFrames = 0
        // ⚠️ 必须与 reportStats 收到的时间基准一致（同样的 elapsedRealtime 绝对时刻）：
        // 见 [reportStats] 的说明。这里如果用相对时刻会算出负的 span，状态行永不刷新。
        statsWindowStart = SystemClock.elapsedRealtime()
        seqGen.set(0)

        // 从设置中加载画质和音频参数
        currentJpegQuality = PhoneHubMirrorService.getCurrentJpegQuality(this)
        currentMaxFrameSize = PhoneHubMirrorService.getCurrentMaxFrameSize(this)
        currentAudioSampleRate = PhoneHubMirrorService.getCurrentAudioSampleRate(this)
        currentAudioChunkMs = PhoneHubMirrorService.getCurrentAudioChunkMs(this)
        mirrorMode = PhoneHubMirrorService.getMirrorMode(this)
        showDebugInfo = PhoneHubMirrorService.getDebugInfo(this)   // 调试信息开关（默认关）

        // 目标 PC：**就用 intent 传进来的那一个地址**。
        //
        // 2026-10-06：这里原来会优先用「已保存的电脑列表」（多 PC 同时推流），
        // 但主工程已定案 1:1（多 PC 扇出 CUT），而且那份列表一旦有旧数据，
        // 就会**盖掉**手机端按当前连接方式自动推导出来的地址 ——
        // 表现为「明明连着 WiFi，画面却推去一个早就失效的旧 IP」。
        // 现在地址只有一个来源：连接通道推导 → startMirrorFlow → intent。
        // 2026-10-25（P2-H）：写入加锁；后台线程一律用 senderSnapshot() 读快照，
        // 否则 clear/add 与 for(s in senders) 并发会 CME → 未捕获异常直接杀进程。
        synchronized(senders) {
            senders.clear()
            senders.add(PcSender(pcIp, pcPort))
        }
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
                        // P1-1：系统终止 MediaProjection 时必须完整收尾——只置
                        // isRunning=false 会让 uploadersRunning 仍为 true → upload
                        // 线程 3ms 轮询空队列永不停止、H.264 drain 线程空转、
                        // 虚拟屏/编码器/位图全部泄漏、PC 端收不到 /stop 一直显示
                        // "等待画面"。stopMirror 内部幂等（releaseCapture+stopUploaders
                        // +notifyPcStop 全做完），此处不再单独置 isRunning。
                        heldProjection = null
                        sendResult("系统已终止投屏，需重新授权")
                        stopMirror()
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

            // 2026-10-24：画面要不要采集 = 链路(capture_video) 且 模式(mirror_mode != 仅音频)。
            //   仅音频模式下即使选了「原始投屏」链路也不采集画面（任务要求：由本服务保证）。
            val wantVideo = wantsVideoCapture()
            if (wantVideo) {
                if (!setupDisplay()) {
                    sendResult("投屏异常: 创建虚拟屏失败")
                    finishLoop()
                    return
                }
                // 记住这次按哪个 H.264 开关建的（applySettingsAndRebuild 的差异判断基准）
                appliedH264Wanted = PhoneHubMirrorService.isH264Enabled(this)
            } else {
                // 不采集画面：不建虚拟屏、不起编码器。
                // 两种可能：① scrcpy 链路（画面由电脑端 scrcpy 提供）② 模式=仅音频。
                capW = 0
                capH = 0
                usingH264 = false
                Log.i(TAG, if (PhoneHubMirrorService.isCaptureVideo(this))
                    "仅音频模式：手机不采集画面（只传内录音频）"
                else "画面交给电脑端 scrcpy：手机端跳过画面采集（只传内录音频）")
            }

            acquireKeepAwake()             // 退后台/灭屏防卡顿：CPU + Wi-Fi 双锁
            startRotationWatch()           // 横竖屏切换时自动重建虚拟屏

            // ★ P1-1（2026-10-25 审核确认）：链路必须在**开始上传之前**告诉电脑端。
            //   以前放在 startAudioCapture 之后（整整晚了两步），于是每个原始投屏会话的
            //   前 0.5~2 秒，PC 端的 _capture_video 还是上次 /stop 留下的 False：
            //   /upload 被 204 丢弃（画面丢帧）+ PC 按"scrcpy 链路"去起 scrcpy 窗口。
            //   链路是"开始之前就该知道的事"，不该等上传线程跑起来再报。
            notifyPcMode(PhoneHubMirrorService.getMirrorMode(this))
            // ★ Round2 #1（2026-10-26）：**仅音频时不再启动画面上传线程**。
            //   以前 startUploaders() 无条件执行 → 只传音频时也起 3 个帧上传线程，
            //   它们在 `pollFirst(3ms)` 上空转（3 个线程 × ~333 次/秒唤醒），纯烧 CPU；
            //   虽然队列没帧、不会真的发 /upload，但"看起来像还在上传"且费电。
            //   帧上传线程只服务画面；音频有独立的 `audioSenderLoop`（在 startAudioCapture 里起）。
            if (wantVideo) {
                startUploaders()
                startEncoder()             // 优化 #4：编码独立线程（采集不再被编码阻塞）
            } else {
                uploadersRunning = false   // 防御：上个会话的残留标志
                Log.i(TAG, "仅音频模式：不启动画面上传线程（uploaders=0）")
            }
            startAudioCapture(mp)          // 内部录音：复用同一个 MediaProjection，无需二次授权
            sendResult(
                if (wantVideo) "投屏中 · ${capW}x$capH（采集/发送已解耦）"
                else if (PhoneHubMirrorService.isCaptureVideo(this))
                    "投屏中 · 仅音频（手机不采集画面）"
                else "投屏中 · 仅音频（画面由电脑端 scrcpy 提供）"
            )


            mainHandler.postDelayed({
                // 只在"调试信息开"时提示：这是排查用的话术，平时不该冒出来。
                // 另外**先确认它指的是当前这次投屏**：capturedCount 是本次启动后累计的，
                // 只要期间出过帧就不该再报"没出帧"（否则会留下一条早就过时的错提示）。
                if (isRunning && showDebugInfo && capturedCount == 0) {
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
            // ══════════════════════════════════════════════════════════════
            // 【H.264 硬编码优先，2026-10-18】
            // 让 VirtualDisplay 直接渲染进 MediaCodec 的 input Surface：
            // 屏幕内容 → 硬件编码器（专用芯片）→ H.264 裸流，全程不碰 CPU 的
            // Bitmap 拷贝和 JPEG 压缩。这是把 11~20fps 拉到 60fps 的关键。
            // 失败（机型不支持/被占用）→ 自动回退到下面的 JPEG 路径。
            // ══════════════════════════════════════════════════════════════
            val useH264 = PhoneHubMirrorService.isH264Enabled(this)
            if (useH264) {
                // ⚠️⚠️ 不再预先"收敛"尺寸（2026-10-19 第二次修正）。
                //
                //   上一版在这里查 `MediaCodecInfo.VideoCapabilities` 预判尺寸，
                //   结果**该机能力表不准**：能正常编码的 540x1170 被判成不支持，
                //   于是每次重建都被缩成 484x1052 / 500x1088 这类怪尺寸 →
                //   电脑端窗口按新宽高比反复变形（"窗口乱闪"），重建也变慢（"帧率抖"）。
                //
                //   现在：**原尺寸直接上**，由 H264Encoder.start() 内部逐个候选
                //   真 configure；只有真抛异常才降级。绝大多数重建都能拿到完全一致的
                //   尺寸 → 窗口不再乱闪。
                //
                //   虚拟屏尺寸必须用**编码器实际选中的** outW/outH：
                //   两者不一致时 VirtualDisplay 会把画面缩放后送进 surface（变形/发虚）。
                val px0 = capW.toLong() * capH
                val est0 = (px0 * 60 / 18).toInt()   // 约 0.33 bit/像素/帧 @60fps
                val eco = PhoneHubMirrorService.isEcoTier(this)
                val bps0 = if (eco) ECO_MAX_BPS
                           else est0.coerceIn(800_000, INITIAL_MAX_BPS)
                Log.i(TAG, "[H264] 尝试启动: ${capW}x$capH @60fps ${bps0/1000}kbps"
                        + if (eco) "（抗抖动档）" else "")
                val enc = H264Encoder(
                    width = capW, height = capH, bitrate = bps0, fps = 60,
                    onNal = { data, key, ts, isConfig -> onH264Nal(data, key, ts, isConfig) },
                    onError = { msg -> Log.e(TAG, "H264: $msg") }
                )
                // ══════════════════════════════════════════════════════════
                // 【P0-1】H.264 启动失败必须**干净地**回退，否则全黑屏。
                //  1) configure/createInputSurface/start 抛 CodecException 时
                //     setupDisplay 不能继续往下走 —— 必须把 h264/usingH264 收敛。
                //  2) createVirtualDisplay 失败时不能只 stop()（老实现不幂等，
                //     teardownDisplay() 再 stop 一次会二次 release codec）。
                //  3) 异常从 createVirtualDisplay 抛出时，不能跳到最外层 catch →
                //     teardownDisplay() → return false（那样调用方 startMirror() 判
                //     false 就 finishLoop()，**连 JPEG 回退都不会走**）。
                //
                // 现在：所有失败路径都显式收敛状态（h264=null / usingH264=false /
                // 输出尺寸清 0），并统一从「H.264 分支」内部落到 JPEG 路径。
                // ══════════════════════════════════════════════════════════
                val surface = enc.start()
                if (surface != null) {
                    // 用编码器**真正采用**的尺寸（可能因降级与请求值不同）
                    val encW = enc.alignedOutW()
                    val encH = enc.alignedOutH()
                    val encFps = enc.actualFps()
                    // dpi 同比缩放，保证逻辑尺寸不变（否则内容会被当成另一块屏幕重新布局）
                    val encDpi = if (capW > 0) {
                        (capDpi.toLong() * encW / capW).toInt().coerceAtLeast(1)
                    } else capDpi
                    // 码率按**实际**尺寸重算（降级后尺寸小了，原来的码率偏高）
                    val px = encW.toLong() * encH
                    val bps = if (eco) ECO_MAX_BPS
                              else (px * encFps / 18).toInt().coerceIn(800_000, INITIAL_MAX_BPS)
                    val vd = try {
                        mp.createVirtualDisplay(
                            "mirror-display-h264",
                            encW, encH, encDpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            surface, null, null
                        )
                    } catch (e: Throwable) {
                        Log.w(TAG, "H.264 虚拟屏创建异常，回退 JPEG: ${e.javaClass.simpleName}: ${e.message}")
                        null
                    }
                    if (vd != null) {
                        // 自适应码率的初始状态：以这个档位为起点，运行中按 RTT 上下调。
                        // ⚠️ 走 [resetAbrState] 而不是内联 synchronized：
                        //    P1-2 —— abrGoodStreak / abrRttCount 必须在**每次**建虚拟屏时
                        //    清零。它们是跨投屏会话累积的，不复位会让下一次投屏
                        //    "继承"上一次的好样本计数，第一个好样本就可能凑够升档次数。
                        resetAbrState(bps, eco, px)
                        // P1-3：记住本次投屏实际生效的抗抖动状态，供 maybeAdaptBitrate()
                        //       做硬顶判断（不直接读 SharedPreferences，见 isEcoTierActive）
                        isEcoTierActive = eco
                        virtualDisplay = vd
                        h264 = enc
                        usingH264 = true
                        Log.i(TAG, "虚拟屏 ${encW}x$encH @${encDpi}dpi —— H.264 硬编码 ${bps/1000}kbps")
                        sendResult("投屏中 · ${encW}x$encH（H.264 硬件编码）")
                        return true
                    }
                    // 虚拟屏建失败 → 收掉编码器再回退（releaseQuietly 幂等，重复调用安全）
                    enc.releaseQuietly()
                } else {
                    Log.w(TAG, "H.264 编码器启动失败，回退 JPEG 路径")
                }
                // 收敛状态：宁可之后上报 0 尺寸让 PC 跳过，也不要把上一次的
                // 残留值当成"当前画面尺寸"发出去。
                h264 = null
                usingH264 = false
                Log.w(TAG, "H.264 不可用，回退 JPEG 路径")
            }

            usingH264 = false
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
                // 【优化 #4，2026-10-17】采集与编码解耦：
                // 原来在这里**同步**调 encodeAndEnqueue，编码耗时直接变成产帧间隔
                // （视频场景每帧 60~90ms → 只有 11fps）。现在只把 Image 转成 Bitmap
                // 塞进有界队列（丢弃策略保最新），编码交给独立线程做。
                // 注意：Image 必须在回调里就 close，所以转换必须在这里同步做完
                // （imageToSendBitmap 是内存拷贝，几 ms，可接受）；重活是后面的编码。
                if (mirrorMode != MODE_AUDIO_ONLY) {
                    val capturedAt = SystemClock.elapsedRealtime() - mirrorStartMs
                    val bmp = try {
                        imageToSendBitmap(img)
                    } catch (e: Throwable) {
                        Log.e(TAG, "帧转换失败", e)
                        null
                    }
                    if (bmp != null) encodeQueuePush(bmp, capturedAt)
                }
                img.close()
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
     * 硬件编码器吐出的一段 H.264 数据（Annex-B，含 00 00 00 01 起始码）。
     *
     * 与 JPEG 路径不同：这里**不做任何比对/差分** —— H.264 自己就有帧间压缩
     * （P 帧只描述变化），这正是它比"逐帧 JPEG + 手写瓦片差分"高效得多的原因。
     * 每段数据直接入队发送，电脑端用 ffmpeg 解码。
     *
     * @param key 是否关键帧（I 帧，自带 SPS/PPS，电脑端可从此处起解）
     */
    private fun onH264Nal(data: ByteArray, key: Boolean, ts: Long, isConfig: Boolean) {
        if (!isRunning) return
        // ★ Round2 #1（2026-10-26）第二道保险：**仅音频模式下一律丢弃 H.264 数据**。
        //   为什么需要：JPEG 路径在采集回调 / 编码线程都有 `mirrorMode != MODE_AUDIO_ONLY` 门控，
        //   而 H.264 是「编码器直接往 surface 画」——没有任何 mode 判断，
        //   只要 VirtualDisplay/编码器还活着就会一直出 NAL → /upload 满速上传。
        //   正常路径下切仅音频会 teardownDisplay() 拆掉编码器，但"电脑端改档位没热应用"
        //   （已修）或 teardown 与在途 NAL 的竞态都会漏几帧甚至整段时间。
        //   这里一次 volatile 读的代价，换来「仅音频绝不可能有视频上行」的硬保证。
        if (mirrorMode == MODE_AUDIO_ONLY) return
        val seq = seqGen.incrementAndGet()
        h264Bytes += data.size
        lastFrameBytes = data.size
        capturedCount++
        val capturedAt = SystemClock.elapsedRealtime() - mirrorStartMs
        // ⚠️ SPS/PPS 参数集（isConfig=true）**不是一帧**（2026-10-19）：
        //   它必须照样发给电脑端（ffmpeg 靠它初始化解码器，丢了会一直黑屏/撕裂），
        //   但统计上不能当帧数 —— 原来每个 I 帧前都多算一帧「采集fps」，
        //   于是手机端显示的帧率比实际高出一截（用户反馈「显示帧率高、实际很低」）。
        //   h264Frames 只统计真正的图像帧。
        if (!isConfig) h264Frames++
        enqueue(seq, capturedAt, data, null, isH264 = true, isKey = key)
        // 参数集不计入帧率窗口，其余照常刷新统计
        if (!isConfig) reportStats(capturedAt)
    }

    /**
     * 【优化 #4，2026-10-17】待编码帧队列（采集线程 → 编码线程）。
     *
     * 只在编码忙不过来时堆积；满则丢最旧（保最新），避免延迟越积越大。
     * 深度取 2 就够：投屏要的是"最新画面"，不是"不丢帧"。
     */
    private val encodeQueue = java.util.concurrent.LinkedBlockingDeque<Pair<Bitmap, Long>>(2)
    private var encodeThread: Thread? = null
    @Volatile private var encodeRunning = false

    /** 采集回调调用：把转好的 Bitmap 交给编码线程（满则丢最旧）。 */
    private fun encodeQueuePush(bmp: Bitmap, capturedAt: Long) {
        if (encodeQueue.size >= 2) {
            val old = encodeQueue.pollFirst()
            // 丢掉的帧必须回收，否则每帧一张 540x1170 位图（~2.5MB）会迅速吃爆内存
            old?.first?.let { if (it !== paddedBitmap) it.recycle() }
            encodeDropped++
        }
        encodeQueue.offerLast(bmp to capturedAt)
    }

    private fun startEncoder() {
        if (encodeRunning) return
        encodeRunning = true
        encodeThread = Thread({
            while (encodeRunning || encodeQueue.isNotEmpty()) {
                val item = try {
                    encodeQueue.pollFirst(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    break
                } ?: continue
                val (bmp, ts) = item
                try {
                    if (isRunning && mirrorMode != MODE_AUDIO_ONLY) {
                        encodeAndEnqueue(bmp, ts)
                    } else {
                        if (bmp !== paddedBitmap) bmp.recycle()
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "编码帧失败", e)
                    if (bmp !== paddedBitmap) bmp.recycle()
                }
            }
        }, "mirror-encode")
        encodeThread?.isDaemon = true
        encodeThread?.start()
    }

    private fun stopEncoder() {
        encodeRunning = false
        val t = encodeThread
        encodeThread = null
        if (t != null && t !== Thread.currentThread()) {
            // ⚠️⚠️ 必须 join 等编码线程真正退出（2026-10-19）。
            //   原来只 interrupt 不等它结束：编码线程可能正拿着 `paddedBitmap`
            //   跑 JPEG 编码，而调用方（finishLoop/stopMirror/onDestroy）紧接着就
            //   releaseCapture() → releasePaddedBitmap() 把这块位图的**原生像素内存**
            //   recycle() 掉了 → 编码线程读到已释放内存 →
            //   Fatal signal 11 (SIGSEGV)，进程直接被杀（「切后台就闪退」的另一半原因）。
            //   poll 超时是 200ms，join 给 800ms 有充足余量。
            try { t.interrupt() } catch (_: Throwable) {}
            try { t.join(800) } catch (_: Throwable) {}
        }
        // 清掉还没编码的帧，别让位图泄漏（此时编码线程已退出，recycle 安全）
        while (true) {
            val it = encodeQueue.pollFirst() ?: break
            if (it.first !== paddedBitmap) it.first.recycle()
        }
    }

    /**
     * **瓦片差分** → 压缩 → 入队。在**编码线程**执行（优化 #4），不碰网络。
     *
     * 增量策略（向日葵那套的核心）：
     *   把画面切成 [TILE_SIZE] 见方的瓦片，和**上一帧**逐瓦片比对，
     *   只对"变了"的瓦片做 JPEG 编码和上传；没变的瓦片字节数为 0。
     *   电脑端拿上一帧的帧缓冲当地图，把收到的瓦片贴回去即可。
     *
     * 什么时候退回整帧：
     *   · 首帧（电脑端还没有底图，必须给一张完整的）
     *   · 分辨率变化（底图尺寸对不上）
     *   · 变化瓦片过多（超过 [EARLY_FULL_FRAME_RATIO]）—— 此时增量没有收益，
     *     反而多了一堆小 JPEG（每张小图还有各自的 JPEG 头开销）。
     *
     * 为什么用瓦片而不是精确到矩形：瓦片对齐后拷贝和贴图都是整块内存操作，
     * 不需要处理任意边界，CPU 开销稳定可预测；代价只是略微多传一点边缘像素。
     * （优化 #2 起，编码前会把同一行相邻脏瓦片合并成大矩形，见 [mergeDirtyRects]。）
     */
    private fun encodeAndEnqueue(src: Bitmap, capturedAt: Long) {
        val t0 = SystemClock.elapsedRealtime()
        val t1 = t0      // 转换已在采集回调里做过（优化 #4），这里不再计时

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
            lastLastDirtyRects = 0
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

        // ⚠️ 2026-10-17（优化 #1）：**变化太多就提前走整帧，不要先编瓦片再丢弃**。
        //
        // 原逻辑是"先把所有脏瓦片编完 → 发现合计字节 ≥ 整帧 → 丢掉、重新编码整帧"，
        // 等于**一帧做两遍 JPEG 编码**。播视频/滚动时这个分支几乎每帧都命中，
        // 实测手机端因此只有 11fps（荣耀 9X，540x1170）：
        //   diffTiles 6~12ms + 脏瓦片逐块编码(白干) + 整帧重编码 25~45ms
        // 现在：脏块数超过阈值就直接编整帧，那段"白干的瓦片编码"完全不存在。
        //
        // 阈值用 [FULL_FRAME_TILE_RATIO] 的**更保守**版本（0.35 而不是 0.55）：
        //   实测 720p 下 20 块（占 527 块的 3.8%）编出 14.8KB ≈ 整帧 19.4KB 的 76%，
        //   即"块数占比"远小于"字节占比"。35% 以后增量基本不可能赢，提前放弃最划算。
        val earlyFullFrameLimit = (totalTiles * EARLY_FULL_FRAME_RATIO).toInt().coerceAtLeast(1)
        if (dirty.isEmpty() || dirty.size > earlyFullFrameLimit) {
            val data = compressFrameWithCap(src)
            rememberFrame(src)
            // 变化为空也把快照更新掉（内容其实一样，更新无副作用）
            enqueue(seq, capturedAt, data, null)
            msConvert = t1 - t0
            msCompress = SystemClock.elapsedRealtime() - t3
            lastFrameBytes = data.size
            lastFullFrameBytes = data.size
            lastLastDirtyRects = 0
            capturedCount++
            reportStats(capturedAt)
            if (src !== paddedBitmap) src.recycle()
            return
        }

        // ---- 优化 #2：把脏瓦片**合并成大矩形**再编码 ----
        //
        // 原来每块 64x64 单独 compressJpeg：每块都有自己的 JPEG 头（几百字节）
        // 和独立的熵编码重置，所以"几百块小图"的合计反而**大于**一整张大图
        // （实测 391 块 = 282KB，是整帧的 5.25 倍）—— 这就是增量在视频场景
        // 完全不划算的根因。
        // 现在按行把**相邻的脏瓦片并成一条矩形**（同排连续脏块 → 一个宽矩形），
        // 于是"几百块"变成"几块~几十块"，JPEG 头开销与熵编码重置大幅减少。
        val rects = mergeDirtyRects(dirty, w, h)
        lastLastDirtyRects = rects.size
        val (body, meta) = encodeRects(src, rects)

        // 编完再兜一层：**按实际字节数**比，增量不划算就改发整帧。
        // （合并后很少走到这里；保留是为了防御"整屏渐变"这类特例。）
        if (body.size >= lastFullFrameBytes) {
            val data = compressFrameWithCap(src)
            rememberFrame(src)
            enqueue(seq, capturedAt, data, null)
            msConvert = t1 - t0
            msCompress = SystemClock.elapsedRealtime() - t3
            lastFrameBytes = data.size
            lastFullFrameBytes = data.size
            lastLastDirtyRects = 0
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
     *
     * 【优化 #3，2026-10-17】采样比对：以 [PIXEL_SAMPLE_STEP] 为步长取样，
     * 并把"需要多少个差异像素才算脏"按采样密度等比缩小。
     * 为什么可以这么做：投屏判脏只要"别漏掉明显变化"就够了，逐像素是过度精确；
     * 视频/滚动时几乎整屏都在变，漏掉几个像素也照样判脏。
     * 步长 2 时比对量降到 1/4（横竖都隔一个取），实测省 2~4ms/帧。
     */
    private fun tileDiffers(
        cur: IntArray, old: IntArray, stride: Int,
        x0: Int, y0: Int, tw: Int, th: Int
    ): Boolean {
        val step = sampleStep
        // 采样后"有效像素数"变少，阈值等比缩小（至少 1），避免采样导致漏判
        val need = maxOf(1, TILE_DIRTY_PIXELS / (step * step))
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
                x += step
            }
            y += step
        }
        return changed >= need
    }

    /**
     * 【优化 #2，2026-10-17】把脏瓦片按行合并成**尽量少的矩形**。
     *
     * 背景：原来每个 64x64 脏瓦片单独编码。每张小 JPEG 都有自己的头
     * （几百字节）和独立的熵编码重置，所以"几百块小图"的合计反而**大于**
     * 一整张大图 —— 实测 720p 下 391 块编出 282KB，是整帧的 5.25 倍。
     * 这就是增量传输在视频/滚动场景下完全不划算、被迫退回整帧的根因。
     *
     * 做法：同一行里**连续**的脏瓦片并成一个宽矩形（宽度上限 [MERGE_MAX_RECT_W]，
     * 超过就断开），行与行之间**不做纵向合并**（纵向合并容易退化成整屏矩形，
     * 反而失去局部性）。这样"几十~几百块"通常只剩"几~几十个矩形"，
     * JPEG 头与熵编码重置的开销按矩形个数成比例下降。
     *
     * 输入 dirty 是 (x,y) 像素坐标、已按 TILE_SIZE 对齐（见 [diffTiles]）。
     * 返回 (x, y, w, h) 像素矩形列表，顺序按 y 再按 x。
     */
    private fun mergeDirtyRects(
        dirty: List<Pair<Int, Int>>, frameW: Int, frameH: Int
    ): List<IntArray> {
        if (dirty.isEmpty()) return emptyList()
        // 按 (y, x) 排序，才能顺序扫描出"同一行连续"的块
        val sorted = dirty.sortedWith(compareBy({ it.second }, { it.first }))

        val out = ArrayList<IntArray>(sorted.size)
        var runX = -1            // 当前连续段的起始 x
        var runY = -1
        var runEnd = -1          // 当前连续段的右边界（不含）

        for ((x, y) in sorted) {
            val tw = minOf(TILE_SIZE, frameW - x)
            if (y == runY && x == runEnd && (x + tw - runX) <= MERGE_MAX_RECT_W) {
                // 与上一块同行且紧邻、且没超宽 → 延长当前段
                runEnd = x + tw
                continue
            }
            // 收掉上一段
            if (runX >= 0) {
                val rw = minOf(runEnd, frameW) - runX
                val rh = minOf(TILE_SIZE, frameH - runY)
                if (rw > 0 && rh > 0) out.add(intArrayOf(runX, runY, rw, rh))
            }
            runX = x; runY = y; runEnd = x + tw
        }
        if (runX >= 0) {
            val rw = minOf(runEnd, frameW) - runX
            val rh = minOf(TILE_SIZE, frameH - runY)
            if (rw > 0 && rh > 0) out.add(intArrayOf(runX, runY, rw, rh))
        }
        return out
    }

    /**
     * 把**合并后的矩形**编码成一个 JPEG 拼接体 + 元信息。
     *
     * 与旧的 [encodeTiles] 相比：编码次数从"脏瓦片个数"降到"矩形个数"，
     * 每个矩形的 JPEG 头/熵编码重置开销因此被摊薄。协议格式不变
     * （仍是 `fw,fh,tw,th;x,y,len;...`），电脑端无需区分"瓦片"还是"矩形"。
     */
    private fun encodeRects(src: Bitmap, rects: List<IntArray>): Pair<ByteArray, TileMeta> {
        val w = src.width
        val h = src.height
        val out = java.io.ByteArrayOutputStream(64 * 1024)
        val metas = ArrayList<Triple<Int, Int, Int>>(rects.size)

        for (r in rects) {
            val x = r[0]; val y = r[1]; val rw = r[2]; val rh = r[3]
            // createBitmap 带子区域会新建对象；每帧几次~几十次分配交给 GC 即可，
            // 不做位图池（池化会引入跨帧生命周期 bug，收益也不大）。
            val tile = Bitmap.createBitmap(src, x, y, rw, rh)
            val bytes = compressJpeg(tile, currentJpegQuality)
            tile.recycle()
            out.write(bytes)
            metas.add(Triple(x, y, bytes.size))
        }
        // tileW/tileH 仍写 TILE_SIZE：它只是给电脑端的提示，贴图按 (x,y,len) 定位
        return out.toByteArray() to TileMeta(w, h, TILE_SIZE, TILE_SIZE, metas)
    }

    /**
     * 把变化瓦片编码成**一个** JPEG 拼接体 + 元信息（保留：未合并路径/兼容用）。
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
            val tile = Bitmap.createBitmap(src, x, y, tw, th)
            val bytes = compressJpeg(tile, currentJpegQuality)
            tile.recycle()
            out.write(bytes)
            metas.add(Triple(x, y, bytes.size))
        }
        return out.toByteArray() to TileMeta(w, h, TILE_SIZE, TILE_SIZE, metas)
    }

    /** 统一入队（含丢旧帧策略）。 */
    private fun enqueue(
        seq: Long, capturedAt: Long, data: ByteArray, meta: TileMeta?,
        isH264: Boolean = false, isKey: Boolean = false
    ) {
        for (s in senderSnapshot()) {
            if (!s.alive) continue
            if (s.frameQ.size >= SEND_QUEUE_CAP) {
                // ⚠️ H.264 丢一帧 P 帧 = 电脑端一直撕裂到下一个 I 帧（默认 1 秒）。
                //   单线程保序后队列几乎不会满；万一真满了，立刻请求关键帧，
                //   让编码器马上补一个 I 帧，把撕裂压到一两帧以内。
                if (isH264) h264?.requestKeyFrame()
                s.frameQ.pollFirst()
                droppedCount++
            }
            s.frameQ.offerLast(FramePacket(seq, capturedAt, data, meta, isH264, isKey))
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
                val t = Thread({ uploadLoop(s) }, "mirror-upload-${s.ip}-$i")
                t.isDaemon = true
                t.start()
                uploaders.add(t)
            }
        }
    }

    private fun uploadLoop(s: PcSender) {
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

    /** 把当前攒的 H.264 批合并成**一个**请求发出去（发完清空）。 */
    private fun flushH264Batch(s: PcSender, batch: ArrayList<FramePacket>,
                               bytesRef: IntArray, keyRef: BooleanArray) {
        // ⚠️⚠️ 批次状态必须**按线程**持有（用调用方的 batch/bytesRef/keyRef），
        //    不能共用一个字段 —— 3 个上传线程共享时会出现：
        //    线程 A 刚清空列表，线程 B 紧接着 last() → NoSuchElementException: List is empty
        //    直接崩掉上传线程、进而整个投屏进程（实测崩了三次，见 logcat crash）。
        //    这里同时做一次安全检查，双保险。
        if (batch.isEmpty()) return
        val merged = ArrayList(batch)
        val key = keyRef[0]
        val data = concatNal(merged)
        batch.clear()
        bytesRef[0] = 0
        keyRef[0] = false
        val t0 = SystemClock.elapsedRealtime()
        val err = uploadFrame(s, data, merged[merged.size - 1].tsMs,
                              merged[merged.size - 1].seq, null, true, key)
        handleUploadResult(s, err, SystemClock.elapsedRealtime() - t0)
        // ⚠️ H.264 批上传失败 = 整批（最多 8 帧）丢了，电脑端 ffmpeg 会把后面的
        //    P 帧解成撕裂，一直错到下一个 I 帧（默认 1 秒）。所以失败就立刻请
        //    编码器补一个 I 帧：下一批以关键帧开头，电脑端一两帧内自愈。
        //    （省流量档帧小、批更易攒满，一次失败丢的帧数更多，尤其需要这条。）
        if (err != null) h264?.requestKeyFrame()
    }

    /** 把若干 H.264 片段首尾相接（Annex-B 本身就是可拼接的 NAL 序列）。 */
    private fun concatNal(packets: List<FramePacket>): ByteArray {
        var total = 0
        for (p in packets) total += p.data.size
        val out = ByteArray(total)
        var off = 0
        for (p in packets) {
            System.arraycopy(p.data, 0, out, off, p.data.size)
            off += p.data.size
        }
        return out
    }

    /** 上传结果的统一处理（成功/失败计数、连续失败停机）。 */
    private fun handleUploadResult(s: PcSender, err: String?, dt: Long) {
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
    private fun uploadFrame(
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

    // ───────────────────────── 统计上报 ─────────────────────────

    private fun reportStats(now: Long) {
        // ⚠️ 调试信息默认**关闭**（设置页可开，见 getDebugInfo）：这行长统计只用于
        //    排查卡顿，平时会把投屏页占得很乱。关掉时直接不更新状态行。
        if (!showDebugInfo) return
        windowFrames++
        // ⚠️⚠️ 时间基准必须与 [statsWindowStart] 一致（2026-10-17 修的真 bug）：
        //   原来传进来的 `now` 是 `capturedAt = elapsedRealtime() - mirrorStartMs`
        //   （**相对**时刻，沿投屏起点），而基准是 elapsedRealtime()（**绝对**时刻）。
        //   两者相减得到一个很大的负数 → `span < 1000` 永远成立 → 早年直接 return，
        //   **整行统计信息从来不刷新**，手机投屏页那一栏永远是空白。
        //   现在整函数统一用 elapsedRealtime() 绝对时刻：调用方传 capturedAt 也没关系，
        //   这里自己取一次绝对时刻即可（取一次开销可忽略）。
        val nowAbs = SystemClock.elapsedRealtime()
        val span = nowAbs - statsWindowStart
        if (span < 1000) return

        val captureFps = windowFrames * 1000.0 / span
        windowFrames = 0
        statsWindowStart = nowAbs

        val dt = nowAbs - lastOkSnapshotTs
        val deliverFps = if (dt > 0) (okCount - lastOkSnapshot) * 1000.0 / dt else 0.0
        lastOkSnapshot = okCount
        lastOkSnapshotTs = nowAbs

        // 状态回传界面（替代参考工程的 LocalBroadcastManager 广播）
        // 增量传输时把「变化瓦片/总瓦片 + 合并后矩形数」也显示出来，
        // 一眼能看出省了多少（矩形数远小于脏瓦片数就说明"合并"在起作用）。
        val tileInfo = if (lastTotalTiles > 0) {
            " | 瓦片 $lastDirtyTiles/$lastTotalTiles→${lastLastDirtyRects}块"
        } else ""
        val dropInfo = if (encodeDropped > 0) " 编码丢${encodeDropped}" else ""
        _fpsFlow.value = String.format(
            "采集 %.1f | 送达 %.1f | ok %d / 失败 %d / 丢 %d | 队列 %d | %dx%d | 转换 %d 压缩 %d 上传 %d ms | %.0fKB%s%s",
            captureFps, deliverFps, okCount, failCount, droppedCount,
            senders.sumOf { it.frameQ.size }, capW, capH,
            msConvert, msCompress, msUpload, lastFrameBytes / 1024.0, tileInfo, dropInfo
        )
    }

    // ───────────────────────── 停止 / 释放 ─────────────────────────

    /** 画质档位的分辨率变化时重建虚拟屏（JPEG 质量/帧上限已即时生效，无需重建） */
    fun requestRebuildDisplay() {
        mainHandler.post {
            if (!isRunning) return@post
            // ⚠️ 2026-10-24：不采集画面时（scrcpy 链路 / 仅音频）**绝不能**重建虚拟屏。
            //    这个函数除了改清晰度，还会被**旋转监听**触发（每秒轮询兜底），
            //    以前只判 isRunning，结果 scrcpy 链路上转一下手机就会 teardown+setup，
            //    凭空建出虚拟屏开始上传画面 —— 用户选的 scrcpy 链路被悄悄改回原始投屏。
            if (!wantsVideoCapture()) {
                Log.i(TAG, "当前不采集画面（scrcpy 链路 / 仅音频），跳过重建虚拟屏")
                return@post
            }
            // ⚠️ 串行化（2026-10-19）：重建要几百毫秒（teardown + setup + 编码器 configure），
            //   期间如果又排进来一次（旋转抖动 / 连续改设置），两次 teardown/setup 会交错，
            //   表现为「窗口乱闪、帧率忽高忽低」。这里直接丢弃重叠请求 ——
            //   最后一次请求结束后，状态反正是最新的设置，不会丢配置
            //   （setQualityLevel/setEcoTier 都是先写 SharedPreferences 再请求重建）。
            if (rebuildInFlight) {
                Log.i(TAG, "已有重建在进行，跳过本次请求")
                return@post
            }
            rebuildInFlight = true
            try {
                sendResult("切换分辨率：重建虚拟屏...")
                teardownDisplay()
                if (setupDisplay()) {
                    // ⚠️ 上传线程数必须跟着编码路径重建（2026-10-19，与 applySettingsAndRebuild 同理）：
                    //    旋转/换分辨率后 H.264 可能因新尺寸不支持而回退 JPEG，
                    //    startUploaders() 是按 usingH264 决定起 1 个还是 3 个线程的。
                    //    不重建的话：H.264(1线程) → JPEG 回退后仍只有 1 线程，
                    //    JPEG 路径失去并行上传能力 → 帧率掉一截；
                    //    反过来 JPEG(3线程) → H.264 成功后残留 3 线程 → 帧序被打乱 → 撕裂复现。
                    stopUploaders()
                    startUploaders()
                    startEncoder()
                    // 重建后同步"当前按哪个 H.264 开关建的"，供 applySettingsAndRebuild 做差异判断
                    appliedH264Wanted = PhoneHubMirrorService.isH264Enabled(this)
                    sendResult("投屏中 · ${capW}x$capH（已切换分辨率）")
                } else {
                    sendResult("虚拟屏重建失败，停止投屏")
                    finishLoop()
                }
            } finally {
                rebuildInFlight = false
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

    // ══════════════════════════════════════════════════════════════════
    // 旋转重建：**带稳定确认 + 串行化**（2026-10-19 修「窗口乱闪」）
    //
    // 用户报的「有概率窗口乱闪（横竖屏疯狂切换）」根因有两个：
    //  ① 旋转是**过程量**：手机转动过程中 rotation 会在 0/1/2/3 之间抖动若干次，
    //     每次都触发重建 → 电脑端连续收到几种不同宽高比的画面 → 窗口疯狂变形。
    //  ② 重建本身耗时几百毫秒（teardown+setup+编码器 configure），
    //     上一次还没结束、下一次又被 post 进来 → 多次 teardown/setup 交错，
    //     状态互相踩（画面尺寸、usingH264 都可能错位）。
    //
    // 修法：
    //  · **稳定确认**：读到新方向后不立刻重建，等 ROTATION_SETTLE_MS 再复查一次；
    //    只有复查结果与首次一致（方向已经稳定）才真正重建。抖动期间反复复查，
    //    最终只在"停下来"的那个方向重建一次。
    //  · **串行化**：rebuildInFlight 标志保证同一时刻只有一个重建在跑。
    // ══════════════════════════════════════════════════════════════════

    /** 旋转稳定确认间隔：读到新方向后等这么久再复查，避免旋转过程中的抖动触发重建。 */
    private val ROTATION_SETTLE_MS = 350L

    /** 正在重建虚拟屏（串行化，避免多次 teardown/setup 交错）。 */
    @Volatile private var rebuildInFlight = false

    /** 已经为哪个方向排了"稳定确认"回调（避免同一方向重复排队）。 */
    private var pendingRotation = -1

    /** 稳定确认回调：复查方向是否已经稳定，稳定才真正重建。 */
    private val rotationSettleRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val r = currentRotation()
            if (r != pendingRotation) {
                // 复查发现又变了（还在转）：继续等下一次确认，不重建
                pendingRotation = r
                mainHandler.removeCallbacks(this)
                mainHandler.postDelayed(this, ROTATION_SETTLE_MS)
                return
            }
            pendingRotation = -1
            if (r == lastAppliedRotation) return          // 转了一圈又回到原方向：无需重建
            if (rebuildInFlight) {                        // 有重建在跑：稍后再确认
                mainHandler.postDelayed(this, ROTATION_SETTLE_MS)
                return
            }
            lastAppliedRotation = r
            sendResult("屏幕方向变化，正在重建虚拟屏…")
            requestRebuildDisplay()
        }
    }

    /** 读到（可能还在抖的）新方向：排一次稳定确认。 */
    private fun onRotationMaybeChanged(r: Int) {
        if (r == lastAppliedRotation && pendingRotation == -1) return
        if (r == pendingRotation) return                  // 同一方向已在确认中
        pendingRotation = r
        mainHandler.removeCallbacks(rotationSettleRunnable)
        mainHandler.postDelayed(rotationSettleRunnable, ROTATION_SETTLE_MS)
    }

    private val rotationChangedHandler = object : Runnable {
        override fun run() {
            if (!isRunning) return
            onRotationMaybeChanged(currentRotation())
        }
    }

    /** 轮询兜底：DisplayListener 在该 ROM 上对旋转常常不回调（见 startRotationWatch）。 */
    private val rotationPollRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            onRotationMaybeChanged(currentRotation())
            mainHandler.postDelayed(this, 1000)
        }
    }

    private fun startRotationWatch() {
        // ① 事件驱动（快路径）：旋转后通常立即回调，能省掉最多 1 秒的重建延迟。
        try {
            if (displayListener == null) {
                val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                if (dm != null) {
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
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "注册旋转监听失败，仅用轮询: ${e.message}")
        }
        // ② ⚠️⚠️ 轮询兜底**必须无条件启动**（2026-10-19 修「横屏不自动切换窗口」）。
        //
        //   旧代码把轮询只放在 catch 分支里 —— 假设"注册成功就一定会有回调"。
        //   但华为 EMUI（本机荣耀 9X / Android 10）实测：registerDisplayListener
        //   **不抛异常**，而 onDisplayChanged 对「屏幕旋转」经常不回调
        //   （只有亮度/分辨率/显示模式变化才回调）→ 事件永远不来、轮询又没启动
        //   → 横竖屏切换完全检测不到 → 电脑端窗口永远不变形。
        //   （2026-09-13 这功能本来就是每秒轮询，后来改事件驱动时把兜底一起收窄了。）
        //
        //   现在：事件当快路径，轮询当保底，两者都指向同一个 rotationChangedHandler
        //   且 handler 内部有 `r != lastAppliedRotation` 去重，重复触发不会重建两次。
        //   轮询开销就是每秒读一次 rotation 整数，可忽略。
        mainHandler.removeCallbacks(rotationPollRunnable)
        mainHandler.postDelayed(rotationPollRunnable, 1000)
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
        // 稳定确认回调也要撤掉，否则投屏停了它还会醒来跑一次
        mainHandler.removeCallbacks(rotationSettleRunnable)
        pendingRotation = -1
    }

    /** 公开给界面：投屏是否正在运行（界面自身状态可能不准，以此为准） */
    fun isMirrorRunning(): Boolean = isRunning

    /**
     * 本次是否**真的**要采集画面（2026-10-24，两条正交开关）。
     *
     *   · `capture_video`（**链路**）：true = 原始投屏（手机采集画面 → /upload），
     *     false = scrcpy 投屏（画面由电脑端 scrcpy 提供，手机只传内录音频）。
     *   · `mirror_mode`（**模式**）：0 音视频 / 1 仅音频 / 2 仅画面。
     *
     * 「仅音频」模式下画面本来就不该要 —— 此时链路怎么选都视作**不采集**。
     * 所有"要不要建虚拟屏/起编码器"的地方都必须走这里，别再单独读 isCaptureVideo：
     * 否则 scrcpy 链路下只要转一下屏幕（旋转监听会请求重建虚拟屏），
     * 就会凭空建出虚拟屏开始上传画面，等于把用户选的链路悄悄改回原始投屏。
     */
    private fun wantsVideoCapture(): Boolean =
        PhoneHubMirrorService.isCaptureVideo(this) && mirrorMode != MODE_AUDIO_ONLY

    /**
     * 运行中应用新设置（ACTION_APPLY_SETTINGS）：重读 清晰度、音质、模式、**链路**，
     * **只在真的需要时**重建对应那一路（2026-10-25 二改，用户 #9/#10）。
     *
     * ## 为什么必须"条件化重建"（上一版的错）
     * 上一版对音频/画面都是**无条件 stop + start**：
     *   · 音频：每次切模式都 `stopAudioCapture()+startAudioCapture()` →
     *     #10「音视频→仅音频 声音不能断」直接被违反，而且旧缓冲和新波形接在一起
     *     就是 #1「爆破音」的来源之一；
     *   · 画面：`wantVideo` 为真就 teardown+setup → #9「音视频→仅画面 画面显示不能断」
     *     直接卡 0.5~2 秒。
     *
     * ## 现在的规则（日志 tag `PhoneHubMirror`，关键字 `rebuild-*-*`，便于 logcat 核对）
     *   1. **音频**：只有采集参数（采样率/块大小）真的变了才重建 AudioRecord。
     *      模式切换**不重建** —— `audioLoop` 每块实时读 `mirrorMode` 决定发不发
     *      （MODE_VIDEO_ONLY 不发），缓冲与波形自然延续。
     *   2. **画面**：
     *      · 链路/模式让 `wantVideo` 从 false→true：新建虚拟屏（reason=link-on）；
     *      · true→false：拆掉（reason=link-off，必须真的停止产帧，配合 PC 端清最后一帧）；
     *      · 仍为 true 且**参数变了**（清晰度宽度/H.264 开关/屏幕方向）：拆旧建新（reason=params）；
     *      · 仍为 true 且参数没变（纯模式切换，如 音视频↔仅画面）：**什么都不动**
     *        （reason=not-needed）—— 采集线程继续跑，靠 `mirrorMode` 决定要不要编码/入队。
     *   3. **上传/编码线程**：只有画面真重建时才重建（线程数依赖 usingH264），
     *      否则保持不动，避免中途丢帧。
     */
    private fun applySettingsAndRebuild() {
        if (!isRunning) return
        mainHandler.post {
            if (!isRunning) return@post
            // 先留一份旧值：下面全靠"差异"决定谁需要重建
            val oldRate = currentAudioSampleRate
            val oldChunk = currentAudioChunkMs
            val oldWantVideo = virtualDisplay != null
            val oldWantedH264 = appliedH264Wanted
            val oldRotation = lastAppliedRotation

            sendResult("正在应用新设置…")
            // 重新读取全部设置
            currentJpegQuality = PhoneHubMirrorService.getCurrentJpegQuality(this)
            currentMaxFrameSize = PhoneHubMirrorService.getCurrentMaxFrameSize(this)
            currentAudioSampleRate = PhoneHubMirrorService.getCurrentAudioSampleRate(this)
            currentAudioChunkMs = PhoneHubMirrorService.getCurrentAudioChunkMs(this)
            mirrorMode = PhoneHubMirrorService.getMirrorMode(this)
            showDebugInfo = PhoneHubMirrorService.getDebugInfo(this)   // 调试信息开关（默认关）

            val wantVideo = wantsVideoCapture()
            val hasDisplay = virtualDisplay != null
            val h264Wanted = PhoneHubMirrorService.isH264Enabled(this)
            val resWidth = PhoneHubMirrorService.getCurrentResolutionWidth(this)
            val rotationNow = currentRotation()

            val audioParamsChanged = oldRate != currentAudioSampleRate ||
                oldChunk != currentAudioChunkMs
            val videoParamsChanged = resWidth != appliedTargetWidth ||
                h264Wanted != oldWantedH264 ||
                rotationNow != oldRotation
            Log.i(
                TAG,
                "[应用设置] capture_video=${PhoneHubMirrorService.isCaptureVideo(this)}" +
                    " mode=$mirrorMode → wantVideo=$wantVideo(旧=${oldWantVideo})" +
                    " audio=${oldRate}Hz/${oldChunk}ms→${currentAudioSampleRate}Hz/${currentAudioChunkMs}ms" +
                    " res=${appliedTargetWidth}→$resWidth h264=$h264Wanted(旧=$oldWantedH264)" +
                    " rot=$rotationNow(旧=$oldRotation)"
            )

            // ① 音频：只在采集参数真的变了时重建（模式切换不重启，#10）
            if (audioParamsChanged) {
                Log.i("PhoneHubMirror", "rebuild-audio reason=params old=${oldRate}Hz/${oldChunk}ms" +
                    " new=${currentAudioSampleRate}Hz/${currentAudioChunkMs}ms")
                stopAudioCapture()
                try {
                    mediaProjection?.let { startAudioCapture(it) }
                } catch (e: Throwable) {
                    Log.w(TAG, "重启音频采集失败: ${e.message}")
                }
            } else {
                Log.i("PhoneHubMirror", "rebuild-audio skipped reason=params-unchanged" +
                    "（mode=$mirrorMode，采集通道保持连续，#10）")
            }

            // ② 画面：按"要不要 + 参数有没有变"决定建/拆/不动
            var videoRebuilt = false
            if (wantVideo && !hasDisplay) {
                Log.i("PhoneHubMirror", "rebuild-video reason=link-on（新建虚拟屏）")
                if (!setupDisplay()) {
                    sendResult("重建虚拟屏失败，停止投屏")
                    // P1-4：用 stopMirror 而非 finishLoop——前面已发过帧，
                    // PC 端必须收到 /stop 否则一直显示"等待画面"。
                    stopMirror()
                    return@post
                }
                videoRebuilt = true
            } else if (wantVideo && hasDisplay && videoParamsChanged) {
                Log.i("PhoneHubMirror", "rebuild-video reason=params" +
                    " res=${appliedTargetWidth}→$resWidth h264=$oldWantedH264→$h264Wanted" +
                    " rot=$oldRotation→$rotationNow")
                teardownDisplay()
                if (!setupDisplay()) {
                    sendResult("重建虚拟屏失败，停止投屏")
                    stopMirror()
                    return@post
                }
                videoRebuilt = true
            } else if (!wantVideo && hasDisplay) {
                Log.i("PhoneHubMirror", "rebuild-video reason=link-off（拆虚拟屏，确保手机立刻停止产帧）")
                teardownDisplay()
                capW = 0
                capH = 0
                videoRebuilt = true
            } else {
                Log.i("PhoneHubMirror", "rebuild-video skipped reason=not-needed" +
                    " want=$wantVideo has=$hasDisplay（模式切换不断画面，#9）")
            }
            // 记住"想要"的编码路径，供下次差异判断（不能读 usingH264：它是"实际生效"）
            if (videoRebuilt) appliedH264Wanted = if (wantVideo) h264Wanted else false

            // ③ 上传/编码线程：只有画面重建过才重建（线程数依赖 usingH264）
            //    ★ Round2 #1：切成仅音频时必须**停掉**帧上传线程并**不再重启**，
            //      否则 3 个线程在空队列上 3ms 轮询空转（不是网络流量，但烧 CPU/唤醒，
            //      且让"仅音频还在上传"的怀疑很难排除）。音频发送线程不受影响。
            if (videoRebuilt) {
                stopUploaders()
                if (wantVideo) {
                    startEncoder()
                    startUploaders()
                } else {
                    Log.i(TAG, "仅音频模式：帧上传线程已停且不重启（uploaders=0，audioSender 独立）")
                }
            } else {
                Log.i("PhoneHubMirror", "rebuild-uploaders skipped reason=video-unchanged")
            }

            // ④ 通知电脑端当前**模式 + 链路**（video 由 capture_video 决定，与 mode 正交）：
            //    仅音频 → PC 把残留画面换成占位图；切链路 → PC 据此决定要不要起 scrcpy。
            notifyPcMode(mirrorMode)
            sendResult(
                when {
                    wantVideo -> "已按新设置重新投屏 · ${capW}x$capH"
                    mirrorMode == MODE_AUDIO_ONLY -> "已按新设置重新投屏 · 仅音频（手机不采集画面）"
                    else -> "已按新设置重新投屏 · 仅音频（画面由电脑端 scrcpy 提供）"
                }
            )
        }
    }

    /**
     * 通知每台电脑当前的 **模式 + 链路**（2026-10-24 起两个参数一起上报）。
     *
     *   `mode`  = 0 音视频 / 1 仅音频 / 2 仅画面（=要不要声音/画面）
     *   `video` = 1 原始投屏链路（手机采集画面并上传，PC **不该**起 scrcpy）
     *             0 scrcpy 链路（画面由 PC 端 scrcpy 提供，手机只传内录音频）
     *
     * ⚠️ 两个维度**正交**，不要混、不要把 video 写死：
     *    mode=1（仅音频）时手机不采集画面，但 video 仍要如实上报（原始链路照样是 1），
     *    PC 侧按 mode 决定要不要画面。只报 mode 的话 PC 不知道手机在不在推画面，
     *    就会出现「手机点的是原始投屏、PC 却去起了 scrcpy」。
     */
    private fun notifyPcMode(mode: Int) {
        val video = if (PhoneHubMirrorService.isCaptureVideo(this)) 1 else 0
        // Round2 #1：额外诊断参数（PC 侧 Flask 忽略未知 query 参数，不影响既有解析）：
        //   capture=手机**实际**是否在采画面（=链路 && 模式≠仅音频）; uploaders=帧上传线程数
        //   期望：mode=1 时 capture=0、uploaders=0 → 手机端不可能产生 /upload 视频流量。
        val captureNow = if (wantsVideoCapture()) 1 else 0
        val uploaderCount = uploaders.size
        Log.i(TAG, "[上报 PC] mode=$mode video=$video capture=$captureNow uploaders=$uploaderCount（1=原始链路 0=scrcpy 链路）")
        Thread {
            for (s in senderSnapshot()) {
                try {
                    val conn = URL(
                        "${s.base}/mode?mode=$mode&video=$video" +
                            "&capture=$captureNow&uploaders=$uploaderCount"
                    ).openConnection() as HttpURLConnection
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
        // ① 先摘监听：阻止**新的**采集回调被投递到采集线程。
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        // ② 释放虚拟屏：停止产生新帧。
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null

        // ③ ⚠️⚠️ 必须等采集线程把手上的回调跑完，**然后**才能关 ImageReader（2026-10-19）。
        //
        //   原来的顺序是「先 close(imageReader) 再 quitSafely(captureThread)」，中间有个
        //   致命窗口：mirror-capture 线程可能正在 onImageAvailable 里执行
        //   `imageToSendBitmap()` → `Bitmap.copyPixelsFromBuffer()`，
        //   而主线程这边已经把 ImageReader 关掉、底层 graphic buffer 归还/释放。
        //   于是 copyPixelsFromBuffer 读到已释放的原生内存 →
        //     Fatal signal 11 (SIGSEGV) in tid mirror-capture
        //     #02 libandroid_runtime Bitmap_copyPixelsFromBuffer
        //   这是**原生崩溃**，Java 的 try/catch 拦不住，进程直接被杀
        //   （用户看到的「切后台就闪退」就是它，logcat 已抓到完整 backtrace）。
        //
        //   先 quitSafely 让队列里排着的回调跑完，再 join 等线程真正退出，
        //   此后绝不可能再有人碰 ImageReader，close 才安全。
        val ct = captureThread
        captureHandler = null
        captureThread = null
        if (ct != null && ct !== Thread.currentThread()) {
            try { ct.quitSafely() } catch (_: Throwable) {}
            try { ct.join(800) } catch (_: Throwable) {}
        }
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null

        // H.264 编码器：必须先释放（它持有 input Surface），否则下次重建会拿不到
        // ⚠️ 用 releaseQuietly()（彻底释放）而不是 stop()：
        //    P0-3/P1-4 —— teardownDisplay 之后这个实例再也不会被 start，
        //    只 stop 会留下 codec 句柄（下次 createEncoderByType 失败 → 全黑屏）。
        try { h264?.releaseQuietly() } catch (_: Throwable) {}
        h264 = null
        usingH264 = false
        // P1-3：抗抖动状态随编码器一起失效，避免下次投屏误套硬顶
        isEcoTierActive = false
    }

    private fun releaseCapture() {
        stopAudioCapture()
        // teardownDisplay 现在会 join 采集线程，之后再没人会往 encodeQueue 里推帧
        teardownDisplay()
        // ⚠️ 收尾再清一次编码队列（2026-10-19）：stopEncoder() 之后、采集线程真正
        //    停掉之前，可能又推进来一两帧；这些位图如果不回收会泄漏，
        //    如果留下则在 releasePaddedBitmap() 之后变成悬空引用。
        //    此时编码线程已退出，recycle 安全。
        while (true) {
            val it = encodeQueue.pollFirst() ?: break
            if (it.first !== paddedBitmap) it.first.recycle()
        }
        mediaProjection = null
        // ⚠️ 必须在采集线程 + 编码线程都退出之后才能回收位图（见上面的 SIGSEGV 注释）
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
    private fun pcmPeak16(buf: ByteArray, n: Int): Int {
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

    private fun audioLoop(rec: AudioRecord, chunkBytes: Int) {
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
        // ⚠️ 先停线程再回收位图（2026-10-19，见 finishLoop 里的 SIGSEGV 说明）
        stopUploaders()
        releaseCapture()
        SharedNotificationHelper.setMirror(this, null)   // 常驻通知里清掉投屏状态
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf()

        val tail = if (failCount > 0) "，失败 $failCount 帧" else ""
        sendResult("投屏已停止，共发送 $okCount 帧$tail；下次开始无需再授权")
    }

    private fun notifyPcStop() {
        Thread {
            for (s in senderSnapshot()) {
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
        // ⚠️ 先停线程再回收位图（2026-10-19，见 finishLoop 里的 SIGSEGV 说明）
        stopUploaders()
        releaseCapture()
        if (okCount > 0) {
            notifyPcStop()
        }
        SharedNotificationHelper.setMirror(this, null)   // 常驻通知清投屏状态
        if (instance === this) instance = null
        super.onDestroy()
    }
}
