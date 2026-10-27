package com.phonehub

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.Manifest
import androidx.core.content.ContextCompat
import android.graphics.Bitmap
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.widget.Toast
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.inputmethod.InputMethodManager
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.appcompat.app.AlertDialog
import android.media.AudioManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.MediaScannerConnection
import io.ktor.client.*
import io.ktor.client.engine.android.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.*
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ConnectionManager {
    internal const val TAG = "PhoneHub"
    internal const val DEFAULT_SECRET_TOKEN = "541881452418845"
    internal const val DEFAULT_PORT = 58627
    internal const val CHUNK_SIZE = 524288  // 512KB，与PC端保持一致，减少HTTP请求数量
    internal const val DEFAULT_PAW_URL = ""  // Cloudflare 隧道地址由用户在设置页手动填写（临时隧道会变动，不写死）
    internal const val DEFAULT_IP = "192.168.3.9"
    /** 电脑声音网页服务端口（HTTP 4598 提供网页 / WS 4599 推音频），见 desktop/audio_web_player */
    internal const val AUDIO_HTTP_PORT = 4598
    /** 移动路线图（LiveMap）电脑端服务端口，见 desktop/livemap/livemap_server.py */
    internal const val LIVEMAP_PORT = 5678

    // 重连参数
    internal const val RECONNECT_FAIL_THRESHOLD = 3
    internal const val ACK_TIMEOUT_MS = 10000L
    /** /api/poll 连续失败多少次即判定电脑端已关闭/掉线（把连接状态改回「未连接」）。
     *  失败退避为 1s/2s/3s…，3 次约 6 秒即可识别，恢复后又自动变回已连接。 */
    internal const val POLL_FAIL_DISCONNECT = 3

    // 剪贴板历史与收藏上限
    internal const val CLIPBOARD_HISTORY_MAX = 500
    internal const val CLIPBOARD_FAVORITE_MAX = 50

    internal const val PREF_NAME = "phonehub_prefs"
    internal const val KEY_CACHED_IP = "cached_pc_ip"
    internal const val KEY_PAW_URL = "paw_url"
    internal const val KEY_PAW_TOKEN = "paw_token"
    // 待确认文件持久化键：进程被杀后单击通知进入文件页仍能恢复"开始下载"状态
    internal const val KEY_PENDING_FILE_ID = "pending_file_id"
    internal const val KEY_PENDING_FILE_NAME = "pending_file_name"
    internal const val KEY_PENDING_FILE_SIZE = "pending_file_size"
    /**
     * 「自动接收」开关（2026-10-20 用户要求，文件传输页有开关）。
     *
     * 语义：管**本机收文件**。开 = 电脑发来的文件直接下载，不再弹「开始下载」；
     * 关 = 先弹通知/显示「开始下载」，用户点了才开始（默认关）。
     * ⚠️ 电脑端也有一个同名开关，管它收手机发过去的文件 —— 两端各自独立。
     */
    internal const val KEY_AUTO_RECEIVE = "auto_receive_files"
    @Volatile
    internal var secretToken: String = DEFAULT_SECRET_TOKEN
    @Volatile
    internal var pawUrl: String = DEFAULT_PAW_URL








    internal var context: Context? = null
    internal var client: HttpClient? = null
    internal val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    internal val mainHandler = Handler(Looper.getMainLooper())

    internal val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState

    internal val _currentChannel = MutableStateFlow(ChannelType.NONE)
    val currentChannel: StateFlow<ChannelType> = _currentChannel

    internal val _phoneMemUsage = MutableStateFlow(0f)
    /** 已废弃：按需求「停止获取手机运行内存」，不再采集/上报/展示。 */
    val phoneMemUsage: StateFlow<Float> = _phoneMemUsage

    /** 电脑端状态（CPU / 内存 / 累计上传 / 累计下载），由电脑端 pc_status 消息驱动。 */
    data class PcStatus(
        val cpu: Float = 0f,
        val mem: Float = 0f,
        val netSent: Long = 0L,
        val netRecv: Long = 0L,
        val at: Long = 0L
    )
    internal val _pcStatus = MutableStateFlow(PcStatus())
    val pcStatus: StateFlow<PcStatus> = _pcStatus

    internal val _connectionMessage = MutableStateFlow("未连接")
    val connectionMessage: StateFlow<String> = _connectionMessage

    @Volatile
    var lastConnectFailReason: String? = null
        internal set

    internal val _connectionLatency = MutableStateFlow(0L)
    val connectionLatency: StateFlow<Long> = _connectionLatency

    internal val _receivedText = MutableSharedFlow<Pair<String, String>>(replay = 1, extraBufferCapacity = 16)
    val receivedText: SharedFlow<Pair<String, String>> = _receivedText
    // 缓存最近一次收到的文字（filename, txt），供通知点击后重新显示 dialog
    @Volatile
    var lastReceivedText: Pair<String, String>? = null
        internal set

    // 电脑推送给手机的 URL（功能：推送网页历史方向标注）
    internal val _receivedUrl = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val receivedUrl: SharedFlow<String> = _receivedUrl

    // 电脑端发来的 URL 历史同步数据（list of {url, direction, timestamp}）
    internal val _urlHistorySync = MutableSharedFlow<List<Map<String, Any>>>(extraBufferCapacity = 4)
    val urlHistorySync: SharedFlow<List<Map<String, Any>>> = _urlHistorySync

    // 电脑端请求切换手机摄像头事件
    internal val _cameraSwitchRequest = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val cameraSwitchRequest: SharedFlow<Unit> = _cameraSwitchRequest

    // S5: 手机投屏命令（启动/停止）- PC→手机方向
    // ip/port 是电脑端随命令带下来的投屏目标（电脑可能不在默认网段），可为空
    // mode: 0=音视频 1=仅音频 2=仅画面；audio: 0=标准48k 1=高96k 2=很高192k（PC 端两个下拉下发）
    data class MirrorCommand(
        val action: String,
        val ip: String? = null,
        val port: Int? = null,
        val mode: Int? = null,
        val audio: Int? = null
    ) // "start" or "stop"

    // S8a: 摄像头推送命令（启动/停止）- PC→手机方向
    data class CameraPushCommand(val action: String) // "start" or "stop"

    // S8b: 电脑摄像头推送命令（启动/停止）- 手机→PC方向  
    data class PcCameraPushCommand(val action: String) // "start" or "stop"

    // S6: 声音传输命令（启动/停止）- PC→手机方向
    data class AudioControlCommand(val action: String) // "start" or "stop"

    // 电脑端请求开始手机投屏（S5）
    internal val _mirrorCommand = MutableSharedFlow<MirrorCommand>(extraBufferCapacity = 1)
    val mirrorCommand: SharedFlow<MirrorCommand> = _mirrorCommand

    // 说明：画质/音质/模式档位、帧/音频上传、反向控制指令解析，原先都在这里实现；
    // 现已按"照原样重移"搬到 PhoneHubMirrorService（引擎来自 cs_apps/Screen_mirroring）。

    // 反向控制：手机端处理 PC 发来的点击/滑动（归一化坐标 + 偏移校准）
    data class RemoteCmd(
        val type: String,
        val fx: Float = 0f, val fy: Float = 0f,
        val fx2: Float = 0f, val fy2: Float = 0f,
        val ms: Int = 400,
        val offx: Int = 0, val offy: Int = 0
    )

    // 电脑端请求开始手机摄像头推流（S8a）
    internal val _cameraPushCommand = MutableSharedFlow<CameraPushCommand>(extraBufferCapacity = 1)
    val cameraPushCommand: SharedFlow<CameraPushCommand> = _cameraPushCommand

    // 手机端请求开始电脑摄像头推流（手机→PC命令）
    internal val _pcCameraPushCommand = MutableSharedFlow<PcCameraPushCommand>(extraBufferCapacity = 1)
    val pcCameraPushCommand: SharedFlow<PcCameraPushCommand> = _pcCameraPushCommand

    // 电脑端请求开始/停止声音传输（S6）
    internal val _audioControl = MutableSharedFlow<AudioControlCommand>(extraBufferCapacity = 1)
    val audioControl: SharedFlow<AudioControlCommand> = _audioControl

    // S4: 待用户确认接收的文件（PC端发送文件时，先通知用户，用户点击"开始下载"后才真正接收）
    // replay=1：通知弹出时 app 可能在后台或页面未创建，保证进入文件传输页时仍能拿到最新待确认状态
    internal val _pendingFileReceive = MutableSharedFlow<PendingFileTransfer?>(replay = 1)
    val pendingFileReceive: SharedFlow<PendingFileTransfer?> = _pendingFileReceive

    internal val _receivedClipboard = MutableStateFlow<String?>(null)
    val receivedClipboard: StateFlow<String?> = _receivedClipboard

    // 电脑端媒体信息
    internal val _mediaInfo = MutableStateFlow("未检测到媒体播放")
    val mediaInfo: StateFlow<String> = _mediaInfo

    // 电脑端媒体封面图（Base64 解码后的字节，null 表示无封面）
    internal val _mediaThumbnail = MutableStateFlow<ByteArray?>(null)
    val mediaThumbnail: StateFlow<ByteArray?> = _mediaThumbnail

    // 截图结果事件（成功/失败消息，供 UI 显示 Toast）
    internal val _screenshotResult = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val screenshotResult: SharedFlow<String> = _screenshotResult

    internal val _fileTransferProgress = MutableStateFlow<TransferProgress?>(null)
    val fileTransferProgress: StateFlow<TransferProgress?> = _fileTransferProgress

    // 传输真正完成标志（区别于取消/异常导致的进度清空）
    internal val _transferCompleted = MutableStateFlow(false)
    val transferCompleted: StateFlow<Boolean> = _transferCompleted

    // 传输完成详情（文件名+方向），供 MainActivity 自动记录历史
    /**
     * 一次传输完成的通知。
     * @param localPath 本地那份文件的路径：发送时是发出的文件，接收时是刚收下的文件；
     *                  接收完成若已发布到系统 Download，这里给的是那份 content:// Uri。
     *                  传输历史用它做缩略图、单击打开、长按重新上传。
     */
    data class CompletedTransfer(
        val fileName: String,
        val sending: Boolean,
        val localPath: String = ""
    )
    internal val _completedTransfer = MutableSharedFlow<CompletedTransfer>(extraBufferCapacity = 4)
    val completedTransfer: SharedFlow<CompletedTransfer> = _completedTransfer

    /**
     * 一次传输失败/被取消的通知。
     * 传输历史要求"不管成功与否都显示"，所以失败也要报一条 —— 否则失败时历史里
     * 什么都没有，反而更难排查（用户反馈过"传输了但历史里没有"）。
     */
    internal val _transferFailed = MutableSharedFlow<CompletedTransfer>(extraBufferCapacity = 4)
    val transferFailed: SharedFlow<CompletedTransfer> = _transferFailed

    // 「下载并打开」：手机点名要的文件，接收完成后自动用系统默认应用打开。
    // 只对"手机主动点名要"的那一次生效（PC 主动推来的文件不会自动弹开，免得打扰）。
    internal var autoOpenAfterReceiveFileId: String? = null
    internal val _autoOpenFile = MutableSharedFlow<android.net.Uri>(extraBufferCapacity = 2)
    val autoOpenFile: SharedFlow<android.net.Uri> = _autoOpenFile


    /** 接收完成后把「要打开的文件」通知给界面（优先系统 Download 里已发布的那份） */
    internal fun emitAutoOpen(fileName: String, localFile: File?) {
        val ctx = context ?: return
        val uri: android.net.Uri? = findPublicDownloadUri(fileName) ?: run {
            val f = localFile?.takeIf { it.exists() } ?: return
            try {
                androidx.core.content.FileProvider.getUriForFile(
                    ctx, "${ctx.packageName}.fileprovider", f)
            } catch (_: Exception) {
                null
            }
        }
        if (uri != null) _autoOpenFile.tryEmit(uri)
    }

    /** PC 发来的传输控制事件（暂停/取消），供 UI 订阅同步按钮状态 */
    internal val _transferPausedFromPc = MutableStateFlow(false)
    val transferPausedFromPc: StateFlow<Boolean> = _transferPausedFromPc
    internal val _transferCancelledFromPc = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val transferCancelledFromPc: SharedFlow<String> = _transferCancelledFromPc

    internal val _notifications = MutableSharedFlow<NotificationItem>(replay = 100, extraBufferCapacity = 32)
    val notifications: SharedFlow<NotificationItem> = _notifications

    internal val _locationPoints = MutableStateFlow<List<LocationPoint>>(emptyList())
    val locationPoints: StateFlow<List<LocationPoint>> = _locationPoints

    internal val _clipboardHistory = MutableStateFlow<List<ClipboardItem>>(emptyList())
    val clipboardHistory: StateFlow<List<ClipboardItem>> = _clipboardHistory

    internal val _clipboardFavorites = MutableStateFlow<List<ClipboardItem>>(emptyList())
    val clipboardFavorites: StateFlow<List<ClipboardItem>> = _clipboardFavorites

    // save.md 功能7：电脑→手机推流帧
    internal val _pcFrame = MutableSharedFlow<ByteArray>(extraBufferCapacity = 4)
    val pcFrame: SharedFlow<ByteArray> = _pcFrame
    internal val _pcCursorPos = MutableSharedFlow<Pair<Float, Float>>(extraBufferCapacity = 4)
    val pcCursorPos: SharedFlow<Pair<Float, Float>> = _pcCursorPos
    internal var pcFrameJob: Job? = null
    @Volatile
    var pcFrameControlMode = false

    // save.md 功能8：电脑摄像头→手机推流帧
    internal val _pcCameraFrame = MutableSharedFlow<ByteArray>(extraBufferCapacity = 4)
    val pcCameraFrame: SharedFlow<ByteArray> = _pcCameraFrame
    internal var pcCameraJob: Job? = null

    @Volatile
    var userConnectedIntent = false

    @Volatile
    var lastPcHeartbeatAt = 0L
        internal set

    @Volatile
    internal var reconnectFailCount = 0

    // 远程控制：记录上次触摸按下位置（归一化坐标→像素坐标后缓存）
    @Volatile
    internal var _lastTouchDownX = -1f
    @Volatile
    internal var _lastTouchDownY = -1f

    @Volatile
    internal var pcIp: String? = null
    @Volatile
    internal var connectPort: Int = DEFAULT_PORT

    fun getPcIp(): String? = pcIp
    internal var statusJob: Job? = null
    internal var msgPollingJob: Job? = null
    internal var statusReportJob: Job? = null
    internal var adbWatchdogJob: Job? = null
    internal var connectJob: Job? = null
    @Volatile
    internal var lastClipboardContent = ""

    // 后台截图：缓存 MediaProjection token (resultCode + Intent data)
    // Android 14+ 同一 token 只能关联一个 MediaProjection 实例，不可复用
    @Volatile
    internal var cachedProjectionResultCode: Int = 0
    @Volatile
    internal var cachedProjectionData: Intent? = null
    internal var projectionManager: MediaProjectionManager? = null
    // 屏幕常亮 WakeLock（never_sleep 指令）：成员持有以便重复指令时先释放再获取，避免无限叠加泄漏
    @Volatile
    internal var pendingWakeLock: PowerManager.WakeLock? = null
    // 使用 WeakReference 避免持有 MediaProjection 强引用导致内存泄漏
    // 分离发送和接收 Job，避免互相 cancel 导致闪退
    internal var sendJob: Job? = null
    internal var receiveJob: Job? = null
    @Volatile
    internal var fileTransferCancel = false
    internal var receiveDir: File? = null
    internal var locationStoreDir: File? = null
    
    // 音量静音状态跟踪
    @Volatile
    internal var isMuted = false
    internal val _mutedState = MutableStateFlow(false)
    val mutedState: StateFlow<Boolean> = _mutedState
    
    // 音量更新防抖：避免音量调节反馈循环
    @Volatile
    internal var lastVolumeSendTime = 0L
    internal const val VOL_UPDATE_DEBOUNCE_MS = 300L
    @Volatile
    internal var userVerifiedConnection = false
    @Volatile
    internal var lastPcCpuAt = 0L

    // 文件接收状态（断点续传）
    internal val fileReceiveState = ConcurrentHashMap<String, FileReceiveState>()
    internal val ackTracker = ConcurrentHashMap<String, Long>()

    // 待发送文件信息：发送 send_file_head 后等待 PC 的 file_accept 才开始上传
    internal data class PendingSendInfo(
        val fileId: String,
        val fileName: String,
        val fileSize: Long,
        val file: File? = null,
        val uri: Uri? = null,
        val resolvedName: String = "",
        val deferred: CompletableDeferred<Boolean>
    )
    @Volatile
    internal var pendingSend: PendingSendInfo? = null
    @Volatile
    internal var transferPaused = false
    // PC→手机下载被提前截断时的自动续传计数（避免直接卡在"已暂停"）
    internal var receiveAutoRetry = 0

    // 暂停后保留的恢复信息（继续时断点续传）
    internal data class ResumeInfo(
        val fileId: String,
        val fileName: String,
        val fileSize: Long,
        val file: File? = null,
        val uri: Uri? = null,
        @Volatile var resumeOffset: Long = 0
    )
    @Volatile
    internal var resumeInfo: ResumeInfo? = null

    /** 本次发送的源（文件路径或 content Uri）；file_accept 时记录，上传完成写进传输历史 */
    @Volatile internal var lastSendSource: String = ""
    @Volatile
    internal var currentConn: HttpURLConnection? = null

    data class FileReceiveState(
        val fileId: String,
        val fileName: String,
        val fileSize: Long,
        @Volatile var received: Long = 0,
        @Volatile var partNum: Int = 0
    )

    data class TransferProgress(
        val fileId: String,
        val fileName: String,
        val sent: Long,
        val total: Long,
        val receiving: Boolean
    )

    data class NotificationItem(
        val packageName: String,
        val title: String,
        val text: String,
        val timestamp: Long,
        val actions: List<NotificationAction> = emptyList(),
        val sbnId: Int = 0,
        val sbnTag: String = "",
        val key: String = "",
        /**
         * 通知缩略图（应用图标 / 图片消息），base64JPEG（2026-10-07 新增）。
         * 手机端压到 96px 长边 + JPEG75，只有几 KB。取不到时是""。
         */
        val thumbnail: String = "",
        /**
         * true = 这条是「通知被移除」的通告（用户在手机上下拉清掉、或应用自己 cancel）。
         *
         * ⚠️ 2026-10-07 加：电脑端 `NotifPanel.on_notification` 一直在等`cleared`
         * 标记来决定删卡片，但手机端从来没发过这个字段 —— 表现为「手机上清掉了、
         * 电脑上面板里还在」。`NotificationListener.onNotificationRemoved` 以前
         * 只打了个日志就完事，现在会走 `reportNotificationRemoved` 发这条通告。
         */
        val cleared: Boolean = false
    )

    data class NotificationAction(
        val title: String,
        val actionIntent: android.app.PendingIntent? = null,
        val pkg: String = "",
        val tag: String = "",
        val id: Int = 0,
        /** 该动作是否接受输入文本（即"快捷回复"类动作）；PC 端据此显示回复输入框 */
        val allowReply: Boolean = false,
        /** 回复输入框的提示文字（取 RemoteInput 的 label） */
        val replyHint: String = "",
        /**
         * 回复动作携带的 RemoteInput 数组。执行时必须把文本填进这些 RemoteInput
         * 再触发 PendingIntent，否则对方应用收到的是空回复。
         */
        val remoteInputs: Array<android.app.RemoteInput>? = null
    ) {
        // data class 带数组字段时 equals/hashCode 用引用比较即可 —— 这些对象只在内存里
        // 按标题查找，不做结构比较；显式覆写避免"数组字段"引发的意外行为。
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is NotificationAction) return false
            return title == other.title && pkg == other.pkg && tag == other.tag && id == other.id
        }

        override fun hashCode(): Int {
            var result = title.hashCode()
            result = 31 * result + pkg.hashCode()
            result = 31 * result + tag.hashCode()
            result = 31 * result + id
            return result
        }
    }


    /** 构造函数及单例初始化... */

    data class LocationPoint(
        val lat: Double,
        val lon: Double,
        val timestamp: Long,
        val uploaded: Boolean = false
    )

    data class ClipboardItem(
        val content: String,
        val source: String,        // phone / pc / unknown
        val timestamp: Long,
        val favorite: Boolean = false
    )

    enum class ConnectionState {
        DISCONNECTED, CONNECTING, CONNECTED
    }

    enum class ChannelType(val priority: Int) {
        NONE(0), ADB(30), WIFI(20), PAW(10);

        companion object {
            fun fromName(s: String?): ChannelType =
                when (s?.lowercase()) {
                    "adb" -> ADB
                    "wifi" -> WIFI
                    "paw" -> PAW
                    else -> NONE
                }
        }
    }

    /** 电脑端是否有 adb（pc_status 下发，2026-10-24） */
    @Volatile
    internal var pcAdbOkState: Boolean = false

    fun isPcAdbOk(): Boolean = pcAdbOkState

    fun init(ctx: Context) {
        context = ctx.applicationContext
        loadPawConfig()
        client = HttpClient(Android) {
            engine {
                // Android 16: 确保使用应用的网络安全配置
                connectTimeout = 10_000
                socketTimeout = 30_000
            }
            install(ContentNegotiation) {
                json(Json {
                    ignoreUnknownKeys = true
                    isLenient = true
                    encodeDefaults = true
                })
            }
            install(HttpTimeout) {
                requestTimeoutMillis = 30000
                connectTimeoutMillis = 10000
            }
            defaultRequest {
                header("Authorization", "Bearer ${this@ConnectionManager.secretToken}")
                // 上报当前通道类型，供桌面端区分 Cloudflare 隧道（本机回环 127.0.0.1 与 ADB 混淆）与 ADB 通道
                header(
                    "X-Channel",
                    when (_currentChannel.value) {
                        ChannelType.PAW -> "cloudflare"
                        ChannelType.ADB -> "adb"
                        else -> "wifi"
                    }
                )
            }
        }
        receiveDir = resolveWritableReceiveDir()
        locationStoreDir = File(ctx.getExternalFilesDir(null), "LocationCache")
        locationStoreDir?.mkdirs()
        loadClipboardStore()
        startClipboardSync()
        startStatusReportLoop()
        startAdbWatchdog()
        // 启动媒体信息监控（定期轮询，尽快反映播放状态变化）
        startMediaMonitoring()
        // 通知监听权限由用户在通知页手动开启，不在启动时自动检查或跳转设置页
        // 不再自动连接：由用户手动点击 WiFi 直连或 PAW 连接，避免 app 启动即抢占连接
    }







    fun hasReceivedPcCpu(): Boolean {
        return userConnectedIntent && lastPcHeartbeatAt > 0L
    }




    /**
     * 是否真的能读公共存储目录（/storage/emulated/0/ 等）。
     *
     * **不要用「查权限声明」来判断，那会骗人**：
     * - `MANAGE_EXTERNAL_STORAGE` 在 Android 10 上根本不存在（Android 11+ 才有），声明了也永远是 false；
     * - `READ_EXTERNAL_STORAGE` 即使 granted，只要 targetSdk≥29 且没开 legacy 存储，
     *   在 Android 10 上仍受 Scoped Storage 限制，裸 File 访问存储根目录照样读不到。
     *
     * 所以这里做「真读一次」的探针：**能列出目录才算有权限**（本项目在写目录那侧也吃过同样的教训）。
     */
    fun hasStoragePermission(): Boolean {
        val ctx = context ?: return false
        // Android 11+ 且已授予「所有文件访问」→ 直接放行
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            try {
                if (Environment.isExternalStorageManager()) return true
            } catch (_: Exception) {
            }
        }
        // 其余情况一律实测：读权限是否已授 + 能否真的列出存储根目录
        if (ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.READ_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) return false
        return try {
            val root = Environment.getExternalStorageDirectory()
            !root?.listFiles().isNullOrEmpty()
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 打开应用的外部存储权限设置页面，引导用户授予 MANAGE_EXTERNAL_STORAGE
     */
    fun openStorageSettings(ctx: Context) {
        try {
            // Android 11+ 使用 ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
            val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            intent.putExtra(Intent.EXTRA_PACKAGE_NAME, ctx.packageName)
            ctx.startActivity(intent)
        } catch (e: Exception) {
            // 备选：打开应用详情页面，用户可手动选择权限
            try {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                intent.data = Uri.fromParts("package", ctx.packageName, null)
                ctx.startActivity(intent)
            } catch (e2: Exception) {
                Log.e(TAG, "openStorageSettings failed", e2)
            }
        }
    }

    // ============================== 连接 ==============================















    // ───────────── 电脑指令回执（2026-10-25，#20 控制面板"点了没反应"的解药）─────────────
    /**
     * 当前正在执行的电脑指令的请求 id（由电脑端随指令下发 `req_id`）。
     * 电脑端用它把回执和"最近一次点击"对上（3 秒收不到回执就显示"无响应"）。
     * 指令是**串行**分发的（都从 /api/poll 的同一协程里来），所以单字段足够。
     */
    @Volatile
    internal var currentPcReqId: Int = -1



    /**
     * 「去授予通知使用权」的节流（Round2 #3 配合，2026-10-26）。
     *
     * 用户报「点刷新闪一堆不知名窗口」：PC 侧已做 3 秒冷却 + 按钮禁用，
     * 手机端这里再兜一道 2 秒节流 —— 同一条指令被连点/重试时只 `startActivity` 一次。
     * 本分支**没有任何 onResume 自动重放**逻辑，只在收到指令时跳一次。
     */
    internal const val NOTIF_PERMISSION_COOLDOWN_MS = 2000L
    @Volatile
    internal var lastNotifPermissionAt = 0L

    /** 只弹一次输入法提示（8 秒冷却），避免电脑连续打字时手机被 Toast 刷屏。 */
    @Volatile
    internal var lastImeHintAt = 0L










    internal const val FILE_TRANSFER_CHANNEL_ID = "phonehub_file_transfer"
    internal const val FILE_TRANSFER_NOTIF_ID = 88881
    internal const val FILE_CONFLICT_NOTIF_ID = 88882
    internal const val PC_MEDIA_NOTIF_ID = 88890  // 电脑声音媒体通知 ID

    // 暂存待下载的文件信息（用户点击"开始下载"后用于触发下载）
    data class PendingFileTransfer(
        val fileId: String,
        val fileName: String,
        val fileSize: Long
    )
    @Volatile
    internal var pendingFileTransfer: PendingFileTransfer? = null

    // 通知进度更新节流（避免高频更新通知导致卡顿）
    @Volatile
    internal var lastNotifUpdateMs: Long = 0L





















    internal var clipboardListenerRegistered = false
    @Volatile
    internal var lastClipboardTimestamp = 0L
    internal var clipboardSyncJob: Job? = null






















    // ============================== 媒体信息监控 ==============================
    internal var mediaMonitorJob: Job? = null






















    // ── 传输中断自愈看门狗 ──
    // 流异常中断被"视为暂停"后，若 30 秒内对端既不 resume 也不 cancel
    // （电脑端崩溃/断网没发消息），自动清状态，避免 UI 永远卡在「已暂停(对端)」。
    internal var transferStallRunnable: Runnable? = null












    internal var pcAudioJob: kotlinx.coroutines.Job? = null
    internal var pcAudioTrack: android.media.AudioTrack? = null
    internal val pcAudioSampleRate = 48000

    // 电脑声音媒体通知状态（media_info 推送时更新）
    @Volatile var pcMediaNotifShown = false
    @Volatile var pcMediaPlaying = true
    internal var pcMediaTitle = "电脑声音"
    internal var pcMediaArtist = "正在播放电脑音频"
    internal var pcMediaCover: ByteArray? = null

    // 封面解码缓存：同一张封面只解码一次。
    // 原先每次刷新通知都重新 decodeByteArray 一张**全尺寸**位图（封面可能有上千像素），
    // 是通知栏封面出现慢、刷新时掉帧的直接原因。这里按内容 hash 判重 + 按需降采样。
    internal var pcMediaCoverBmp: android.graphics.Bitmap? = null
    internal var pcMediaCoverBmpKey = 0









    internal var pcAudioWakeLock: android.os.PowerManager.WakeLock? = null
    internal var pcAudioWifiLock: android.net.wifi.WifiManager.WifiLock? = null

    /**
     * 电脑声音播放期间持有 唤醒锁 + WiFi 锁：
     * 防止切后台/息屏后 CPU 休眠、WiFi 省电导致 WebSocket 断流、音频停播。
     */
    // 手机端「电脑声音实时收听」状态（与投屏互斥，防止扬声器啸叫）
    @Volatile
    internal var pcAudioWebPlaying = false











    /**
     * 文件列表条目。
     * - 真实文件（有 MANAGE_EXTERNAL_STORAGE 时）：`path` 是文件系统绝对路径；
     * - MediaStore 虚拟目录：`path` 形如 `ms:image/DCIM/Camera`；
     * - MediaStore 文件：`path` 形如 `ms:uri:content://media/external/file/1234`，
     *   下载时据此用 ContentResolver 打开，避开 Scoped Storage 对直接路径的限制。
     */
    internal data class FileEntry(
        val name: String,
        val path: String,
        val size: Long,
        val isDir: Boolean,
        val modified: Long
    )
































    // 包名 → 应用显示名缓存。PackageManager 查询不便宜，而通知可能成批上报，
    // 必须缓存；查不到时退回包名末段（比显示一长串 com.xxx.yyy 友好得多）。
    internal val appLabelCache = HashMap<String, String>()




    /**
     * 封面最长边（像素）。**别再降回300**：控制面板的虚化背景要从这张图派生，
     * 300px 铺到几百px 宽的背景上就是明显的糊块（用户实测反馈"封面太模糊"）。
     * 500px 时背景细节才回来，上行 base64 约 67 KB，且封面只在换曲目时发一次。
     */
    internal const val COVER_MAX_PX = 500

    /** 封面 JPEG 质量。q80 的损失其实不大，88 只多花几 KB，换背景虚化后无块状伪影。 */
    internal const val COVER_QUALITY = 88

























    // ==================== PC 端文件访问：走常驻 FTP（5430）====================
    //
    // 以前走 58627 的 /api/pc_files 等接口，两个硬伤：
    //   ① 请求体是**手拼 JSON 字符串**（"{\"path\":\"...\"}"），路径里出现引号或特殊字符就废，
    //      电脑端直接解析失败 → 界面永远停在"正在加载"；
    //   ② 依赖手机↔电脑那条自定义通道 + 电脑端那套接口。
    // 现在统一改用 PC 上**常驻的 pyftpdlib**（F:\python_code\super_island\file_share\ftp_server.pyw）：
    // 协议标准、能直接拉大文件，也不用电脑端配合改任何东西。
    internal const val FTP_PORT = 5430
    internal const val FTP_USER = "duyuzhen"
    internal const val FTP_PASS = "1q2w3e4r5t6y7u8i9o0p"











    data class PcDriveInfo(
        val name: String,
        val label: String,
        val total: Long,
        val used: Long,
        val free: Long
    )

    data class PcFileInfo(
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val modified: Long
    )

    // ============================== 生命周期 ==============================



}
