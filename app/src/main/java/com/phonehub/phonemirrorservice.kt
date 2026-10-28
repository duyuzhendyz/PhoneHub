package com.phonehub


import com.phonehub.core.model.AudioChunk
import com.phonehub.core.model.FramePacket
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
        internal val _fpsFlow = MutableStateFlow("")
        val fpsFlow: StateFlow<String> = _fpsFlow
        internal val _resultFlow = MutableStateFlow("")
        val resultFlow: StateFlow<String> = _resultFlow

        /** 进程重建时复位静态状态流，避免新会话沿用旧状态（配合 onCreate 调用） */
        fun resetStatus() {
            _fpsFlow.value = ""
            _resultFlow.value = ""
        }

        const val EXTRA_PC_IP = "pc_ip"
        const val EXTRA_PC_PORT = "pc_port"

        internal const val NOTIFICATION_ID = 9001
        internal const val CHANNEL_ID = "mirror_service"
        internal const val PREFS_NAME = "mirror_prefs"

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
        internal val QUALITY_LEVELS = intArrayOf(40, 55, 70, 78, 85)  // 从低到高
        internal val RESOLUTION_WIDTHS = intArrayOf(540, 720, 1080, 1440, 2340)  // 对应宽度（超过真机宽=原生）
        internal val FRAME_SIZE_CAPS = intArrayOf(90_000, 200_000, 500_000, 900_000, 2_000_000)

        // ── 省带宽档（2026-10-18，目标 3）─────────────────────────
        /**
         * 「抗抖动」档用**独立开关**（isEcoTier）而不是塞进上面的数组，
         * 因为它同时约束"分辨率 + 码率上限"，和按宽度查表的档位语义不同。
         * 详见 [isEcoTier] 的注释。
         */
        /** 省带宽档的目标尺寸：720×1560（竖屏原生比例，无需裁剪）。 */
        internal const val ECO_TARGET_W = 540
        internal const val ECO_TARGET_H = 1560
        /** 省带宽档的 H.264 码率上限（bps）。 */
        internal const val ECO_MAX_BPS = 3_000_000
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
        internal const val ABR_RTT_GOOD_MS = 25.0
        internal const val ABR_RTT_HIGH_MS = 45.0
        /** 采样不足这个数之前不决策（避免刚连上时的抖动误导）。 */
        internal const val ABR_MIN_SAMPLES = 8
        /** 连续这么多次"好"样本才升一档码率（谨慎进攻）。 */
        internal const val ABR_UP_STABLE = 12
        /** 降档系数（每次降到 80%）、升档系数（每次升到 110%）。 */
        internal const val ABR_DOWN_FACTOR = 0.8
        internal const val ABR_UP_FACTOR = 1.1
        /** 两次改码率的最小间隔（ms）。改太频会让画质"呼吸"。 */
        internal const val ABR_MIN_INTERVAL_MS = 500L

        // ── 积压判据的节流参数（2026-10-28，数值取自 LinkOS 的实测经验）──
        /** 积压判据的采样间隔（ms）。LinkOS 是 1Hz —— 积压抖动大，采样太密会乱跳。 */
        internal const val ABR_BACKLOG_SAMPLE_MS = 1000L
        /**
         * 换档后的**最小驻留时间**（ms）。
         *
         * 为什么需要：积压判据比 RTT 更容易"来回横跳"（积压是瞬时量，RTT 是平滑量）。
         * 换档后 5 秒内不再动，避免码率抖动把画面搞成"呼吸灯"。
         * LinkOS 同款 5s。
         */
        internal const val ABR_MIN_DWELL_MS = 5000L
        /**
         * 积压反馈的**有效期**（ms）。超过就当"没有反馈"退回 RTT 判据 ——
         * PC 端停止推流 / 老版本 PC 不回这个头时必须能自动回退，不能拿旧值一直判。
         */
        internal const val ABR_FLOW_FRESH_MS = 2000L
        /** 请求关键帧的最小间隔（ms）。IDR 比 P 帧大 2~3 倍，请求太频会自己把自己堵死。 */
        internal const val KEY_REQ_MIN_INTERVAL_MS = 1000L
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
        internal const val ABR_MIN_BPS = 800_000
        /** 下限的像素系数：px * 10 ≈ 0.17 bit/px/帧，1080×2340 时约 25M 的 1/4 = 6.3M */
        internal const val ABR_MIN_BPS_PER_PX = 10
        /**
         * ABR 上限。原来 6M：1080×2340@60 算出来 8.4M 会被压在 8M 初值之下、
         * 且 ABR 永远升不过 6M。局域网带宽足够，高分辨率档提到 14M
         * （ABR 升档仍是 1.1× 慢速，不会一上来就把链路打爆）。
         */
        internal const val ABR_MAX_BPS = 14_000_000
        /** 建屏时的初始码率上限（原来写死 8M，最高画质档一开就被压）。 */
        internal const val INITIAL_MAX_BPS = 14_000_000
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
        internal const val ABR_ECO_MIN_BPS = 3_000_000
        /**
         * RTT 采样的下限（ms）（P1-1）。
         *
         * elapsedRealtime() 是毫秒级时钟，局域网内 32KB 的 POST 常常
         * **不足 1ms** 就完成。老代码把 rtt <= 0 的样本整批丢弃，
         * 结果是"链路越好越采不到样"，EWMA 停在历史高位 → ABR 误判拥塞 →
         * 码率被打到底。见 [measureRtt] 的说明。
         */
        internal const val ABR_RTT_FLOOR_MS = 1.0
        /**
         * RTT 采样的上限（ms）。超过视为超时/失败，不进 EWMA。
         * 原来硬编码 2000.0，提成常量便于统一调整。
         */
        internal const val ABR_RTT_MAX_MS = 2000.0

        // ── 增量传输（瓦片差分）参数 ──
        /**
         * 瓦片边长（像素）。64 是经验值：
         *   · 太小 → 瓦片数量爆炸（1080p 下 32px 有 2000+ 块），元信息和小 JPEG 头开销盖过收益；
         *   · 太大 → 一个瓦片里改一个像素就要重传整块，局部更新的收益被吃掉。
         * 64×64 在 1080p 下是 17×31 ≈ 527 块，元信息每块十几个字节，可以忽略。
         */
        internal const val TILE_SIZE = 64

        /**
         * 判定单个像素"算变了"的通道差阈值（RGB 三通道差值之和，满值 765）。
         * 低于这个值认为是编码/噪声抖动，不计入变化像素。
         */
        internal const val PIXEL_DIFF_MIN = 24

        /** 单个像素差到这个程度 → 直接判定整个瓦片变脏（不等计数）。 */
        internal const val PIXEL_DIFF_BIG = 120

        /** 一个瓦片里"明显变化"的像素达到这个数才算真的变了。 */
        internal const val TILE_DIRTY_PIXELS = 12

        /**
         * 【优化 #3，2026-10-17】判脏时的采样步长（1=逐像素，2=横竖都隔一个取）。
         *
         * 逐像素比对是过度精确：投屏判脏只要不漏掉明显变化即可；视频/滚动时
         * 整屏都在变，采样也照样判脏。步长 2 → 比对量降到 1/4，实测省 2~4ms/帧。
         * ⚠️ 与 [TILE_DIRTY_PIXELS] 配合：阈值会按 step² 等比缩小（见 [tileDiffers]）。
         */
        internal const val PIXEL_SAMPLE_STEP = 2

        /**
         * 变化瓦片占比超过这个比例就退回整帧。
         *
         * 为什么要有这个阈值：几百张小 JPEG 每张都有自己的头（几百字节）和
         * 独立的熵编码重置，总字节数会**超过**一整张大 JPEG。全屏变化时（比如
         * 播视频、翻页）增量反而更费，这时必须退回整帧。
         */
        internal const val FULL_FRAME_TILE_RATIO = 0.55f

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
        internal const val EARLY_FULL_FRAME_RATIO = 0.35f

        /**
         * 【优化 #2，2026-10-17】脏瓦片合并时的最大矩形宽度（像素）。
         *
         * 同一行里连续的脏瓦片并成一个宽矩形再编码。限制上限是为了避免
         * "整行都脏"时退化成一个 540 宽的大条 —— 那种情况其实已经接近整帧，
         * 超过上限就切成几段，让每段仍是"局部区域"，编码更省。
         */
        internal const val MERGE_MAX_RECT_W = 256

        internal const val UPLOAD_THREADS = 3          // 每台 PC 的上传线程数
        internal const val SEND_QUEUE_CAP = 60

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
        internal const val BATCH_MAX_BYTES = 48 * 1024
        internal const val BATCH_MAX_COUNT = 12

        /**
         * 一批最多攒多久（毫秒）。到点就发，保证延迟上限。
         *
         * 取 4ms：60fps 下每帧间隔 16.7ms，4ms 大约能攒到 1/4 帧的 NAL 段，
         * 既摊薄了 HTTP 头开销，又不会让画面明显滞后。
         * ⚠️ 别调大：实测 12ms 配合长超时轮询会导致帧率崩到 5fps。
         */

        internal const val AUDIO_QUEUE_CAP = 8         // 每台 PC 的音频队列（块）
        internal const val MAX_CONSEC_FAIL = 60

        // 启动后这么久还没出帧就在状态栏提示一下，避免"无声地卡住"
        internal const val NO_FRAME_NOTICE_MS = 3000L

        // ── 内部录音（AudioPlaybackCapture，Android 10+）──
        // 音频质量设置：3个级别（采样率 + 块大小）
        // 注意：Android AudioFormat 采集路径最高可靠支持 16bit PCM，
        //       24bit 需要用 packed/float 且 AudioPlaybackCapture 不支持，已按用户要求去掉极高档
        internal val AUDIO_SAMPLE_RATES = intArrayOf(48000, 96000, 192000)  // 48k, 96k, 192k
        internal val AUDIO_CHUNK_MS_LIST = intArrayOf(60, 40, 30)  // 60ms, 40ms, 30ms
        internal const val AUDIO_CHANNEL = AudioFormat.CHANNEL_IN_STEREO  // 固定2声道
        internal const val AUDIO_ENCODING = AudioFormat.ENCODING_PCM_16BIT  // 固定16bit编码
        internal const val AUDIO_UPLOAD_TIMEOUT_MS = 8000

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
        internal const val AUDIO_SILENCE_PEAK = 64         // ≈ -54 dBFS（32768 满量程）
        internal const val AUDIO_SILENCE_KEEPALIVE_MS = 1000L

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
        internal const val KEY_CAPTURE_VIDEO = "capture_video"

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

    // ── 采集侧 ──
    internal var mediaProjection: MediaProjection? = null
    internal var virtualDisplay: VirtualDisplay? = null
    internal var imageReader: ImageReader? = null
    internal var captureThread: HandlerThread? = null
    internal var captureHandler: Handler? = null
    internal var paddedBitmap: Bitmap? = null
    internal var mirrorStartMs = 0L
    internal val seqGen = AtomicLong(0)

    // ── 内部录音 ──
    internal var audioRecord: AudioRecord? = null

    // 后台防卡顿双锁：App 退后台/灭屏后，系统会降频、Wi-Fi 进省电（攒包发送），
    // 表现为音乐和画面一起周期性卡 ~1s。PARTIAL_WAKE_LOCK 保 CPU 不睡，
    // LOW_LATENCY WifiLock 让 Wi-Fi 灭屏后仍以低延迟收发包。
    internal var wakeLock: PowerManager.WakeLock? = null
    internal var wifiLock: WifiManager.WifiLock? = null
    internal var audioThread: Thread? = null
    @Volatile internal var audioRunning = false
    @Volatile internal var audioOkCount = 0
    @Volatile internal var audioFailCount = 0
    @Volatile internal var audioBytes = 0L
    @Volatile internal var lastAudioErr: String? = null

    // 当前采集尺寸（虚拟屏 = ImageReader 尺寸）
    @Volatile internal var capW = 0
    @Volatile internal var capH = 0
    @Volatile internal var appliedTargetWidth = 0   // 当前虚拟屏应用的目标宽度（画质档位）
    /**
     * 当前虚拟屏**按哪个 H.264 开关建的**（2026-10-25 新增，`applySettingsAndRebuild` 差异判断用）。
     *
     * 为什么不能用 [usingH264]：那是"编码器**实际**跑起来没有"（可能申请 H.264 但回退到 JPEG），
     * 而这里要比较的是"用户**想要**哪条编码路径"。用错的话 H.264 回退机型上会认为
     * "开关没变"，切开关永远不重建。
     */
    @Volatile internal var appliedH264Wanted = false

    // 当前画质和音频设置
    @Volatile internal var currentJpegQuality = 25
    @Volatile internal var currentMaxFrameSize = 40_000
    @Volatile internal var currentAudioSampleRate = 48000
    @Volatile internal var currentAudioChunkMs = 60

    // ── 增量传输（瓦片差分）──
    /** 上一帧的像素快照（ARGB_8888），用于和当前帧比对出差异的瓦片。 */
    internal var prevFrameBitmap: Bitmap? = null
    /** 上一帧的尺寸，尺寸一变就丢弃快照、退回整帧。 */
    internal var prevFrameW = 0
    internal var prevFrameH = 0
    /** 每个瓦片的复用位图（避免每帧为每个瓦片新建 Bitmap）。 */
    internal var tileScratch: Bitmap? = null    /**
     * 两块像素缓冲，用于快速比对。
     * 直接 getPixels 到 IntArray 再逐像素比较 —— 比逐像素 getPixel() 快两个数量级。
     */
    internal var curPixels: IntArray? = null
    internal var prevPixels: IntArray? = null
    /** 本帧是否已发过整帧（首帧必须发整帧，电脑端才有底图可贴）。 */
    internal var sentFullFrame = false
    /** 上一帧的发送统计，供界面显示增量收益。 */
    @Volatile internal var lastDirtyTiles = 0
    @Volatile internal var lastTotalTiles = 0
    /**
     * 最近一次**整帧**的字节数，作为"增量值不值得"的基准。
     * 增量编码出来后跟它比，更大就丢弃改发整帧（见 [encodeAndEnqueue]）。
     */
    @Volatile internal var lastFullFrameBytes = 0
    /**
     * 【优化 #2，2026-10-17】最近一帧合并后实际编码的矩形个数。
     * 与 lastDirtyTiles 一起显示，能直接看出"合并"省了多少次 JPEG 编码。
     */
    @Volatile internal var lastLastDirtyRects = 0
    /**
     * 【优化 #3】采样比对的像素步长（1=逐像素，2=隔一个取一个）。
     * 见 [PIXEL_SAMPLE_STEP] 的说明。
     */
    internal var sampleStep = PIXEL_SAMPLE_STEP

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
    internal var h264: H264Encoder? = null
    /** 硬编码是否真的启用（供状态栏/日志显示）。 */
    @Volatile internal var usingH264 = false
    /** 硬编码帧计数与字节数（统计用）。 */
    @Volatile internal var h264Frames = 0
    @Volatile internal var h264Bytes = 0L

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
    internal val abrLock = Object()
    internal var abrRttEwma = 0.0            // RTT 指数加权平均（ms）
    internal var abrRttCount = 0             // 已累计的样本数（前几个样本不决策）
    internal var abrGoodStreak = 0           // 连续"好"样本次数（升档用）
    internal var abrBitrate = 0              // 当前码率（bps），0 = 未初始化
    internal var abrMin = ABR_MIN_BPS
    internal var abrMax = ABR_MAX_BPS
    internal var abrLastChangeAt = 0L        // 上次改码率的时刻（限流用）

    // ══════════════════════════════════════════════════════════════════
    // 【流控与自救状态，2026-10-28】借鉴 LinkOS 的 video_feedback / video_keyframe
    // ------------------------------------------------------------------
    // 三个东西：
    //   ① 流纪元 [streamGeneration]：每建一次虚拟屏 +1，随 `X-Gen` 上行。
    //      PC 端据此丢弃"重建前那一刻还在路上的旧帧"（以前会贴在底图上，
    //      表现为切清晰度瞬间画面花一下）。
    //   ② [lastQueuedBytes] / [lastReceiverAgeMs]：PC 端在每个 `/upload` 响应头里
    //      回给我们的积压水位，喂给 AbrPolicy 当判据（不再只看 RTT 猜）。
    //   ③ [lastKeyReqAt] / [lastNeedKeyAt]：PC 说"要关键帧"时的限流时间戳。
    // ══════════════════════════════════════════════════════════════════
    @Volatile internal var streamGeneration = 0        // 流纪元（单调递增）
    @Volatile internal var lastQueuedBytes = -1L       // 最近一次回报的积压字节（-1 = 无反馈）
    @Volatile internal var lastReceiverAgeMs = -1L     // 最近一次回报的接收端延迟
    @Volatile internal var lastFlowAt = 0L             // 上面两个值的采集时刻（elapsedRealtime）
    internal var abrLastBacklogSampleAt = 0L           // 积压判据的采样节流（1Hz）
    internal var lastKeyReqAt = 0L                     // 上次请求 IDR 的时刻（限流）

    // ── 发送侧：支持同时向多台 PC 推流（采集一份，每台 PC 独立队列/独立线程）──
    internal class PcSender(val ip: String, val port: Int) {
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

    internal val senders = mutableListOf<PcSender>()

    internal val uploaders = mutableListOf<Thread>()

    @Volatile
    internal var uploadersRunning = false
    /** 优化 #4：编码线程来不及处理的帧被丢弃的次数（队列满则丢最旧）。 */
    @Volatile internal var encodeDropped = 0

    @Volatile
    internal var isRunning = false

    // 已按哪个方向建过虚拟屏（用于检测手机旋转后重建，让电脑端画面跟随横竖屏）
    @Volatile
    internal var lastAppliedRotation = -1

    // ── 统计（给界面看，用来定位瓶颈） ──
    // P1-3：以下变量被多个线程读写（upload 线程写 okCount/failCount，
    // drain 线程写 capturedCount，采集线程写 droppedCount，reportStats
    // 在任意线程读全部），缺 @Volatile 会导致可见性缺失 + 脏读。
    @Volatile internal var okCount = 0
    @Volatile internal var failCount = 0
    @Volatile internal var capturedCount = 0
    @Volatile internal var droppedCount = 0
    @Volatile internal var lastOkSnapshot = 0
    @Volatile internal var lastOkSnapshotTs = 0L

    @Volatile internal var msConvert = 0L
    @Volatile internal var msCompress = 0L
    @Volatile internal var msUpload = 0L
    @Volatile internal var lastFrameBytes = 0

    /**
     * 统计窗口的起点（**必须用 SystemClock.elapsedRealtime() 绝对时刻**）。
     *
     * ⚠️ 2026-10-17 修的真 bug：这原本叫 fpsWindowStart，被赋成 elapsedRealtime()，
     * 而 reportStats 收到的却是 capturedAt（相对时刻 = elapsedRealtime() - mirrorStartMs），
     * span 算出负数 → `span < 1000` 恒成立 → **整行统计永远不刷新**（状态栏一直空白）。
     * 现在两边统一走绝对时刻，见 [reportStats]。
     */
    @Volatile internal var statsWindowStart = 0L
    @Volatile internal var windowFrames = 0

    /**
     * 是否显示调试信息（那行长统计 + "3 秒没出帧"提示）。默认关，设置页可开。
     * @Volatile：设置页改了要立刻生效（编码线程/主线程都会读）。
     */
    @Volatile internal var showDebugInfo = false

    internal var pcIp = "192.168.3.9"
    internal var pcPort = 5423

    internal val mainHandler = Handler(Looper.getMainLooper())

    // CPU 锁的 acquire 超时与续期间隔。超时是为了"忘了释放也不会永久占着 CPU"，
    // 但超时锁到点会自己失效 —— 长时间投屏（>4h）中途失效就会让 CPU 被允许深睡、
    // 投屏开始卡。所以必须定期续期（原先 `if (wakeLock == null)` 的写法导致永不续期）。
    internal val KEEP_AWAKE_TIMEOUT_MS = 4 * 60 * 60 * 1000L
    internal val KEEP_AWAKE_RENEW_MS = 60 * 60 * 1000L

    internal val keepAwakeRenew = object : Runnable {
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

    internal fun startForegroundCompat() {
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

    /**
     * 【优化 #4，2026-10-17】待编码帧队列（采集线程 → 编码线程）。
     *
     * 只在编码忙不过来时堆积；满则丢最旧（保最新），避免延迟越积越大。
     * 深度取 2 就够：投屏要的是"最新画面"，不是"不丢帧"。
     */
    internal val encodeQueue = java.util.concurrent.LinkedBlockingDeque<Pair<Bitmap, Long>>(2)
    internal var encodeThread: Thread? = null
    @Volatile internal var encodeRunning = false

    /** 物理旋转监听：手机横竖屏切换时重建虚拟屏（电脑端画面/窗口随之转成横屏或竖屏）。
     * 原先每 1s 轮询一次，改成 DisplayManager 事件驱动 —— 只在屏幕方向真变化时才回调，
     * 省掉整段常驻轮询。 */
    internal var displayManager: DisplayManager? = null
    internal var displayListener: DisplayManager.DisplayListener? = null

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
    internal val ROTATION_SETTLE_MS = 350L

    /** 正在重建虚拟屏（串行化，避免多次 teardown/setup 交错）。 */
    @Volatile internal var rebuildInFlight = false

    /** 已经为哪个方向排了"稳定确认"回调（避免同一方向重复排队）。 */
    internal var pendingRotation = -1

    /** 稳定确认回调：复查方向是否已经稳定，稳定才真正重建。 */
    internal val rotationSettleRunnable = object : Runnable {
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

    internal val rotationChangedHandler = object : Runnable {
        override fun run() {
            if (!isRunning) return
            onRotationMaybeChanged(currentRotation())
        }
    }

    /** 轮询兜底：DisplayListener 在该 ROM 上对旋转常常不回调（见 startRotationWatch）。 */
    internal val rotationPollRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            onRotationMaybeChanged(currentRotation())
            mainHandler.postDelayed(this, 1000)
        }
    }

    /** 公开给界面：投屏是否正在运行（界面自身状态可能不准，以此为准） */
    fun isMirrorRunning(): Boolean = isRunning

    /**
     * 停止推帧，并通知 PC 收尾录制文件。
     * 没有 `if (!isRunning) return` 之类的提前返回：收尾逻辑本身幂等，
     * 服务可能因为系统撤销授权等原因已经不在推帧，但通知还挂着，必须照样能收工。
     */
    internal fun stopMirror() {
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

    internal fun notifyPcStop() {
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

    internal fun createNotificationChannel() {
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
