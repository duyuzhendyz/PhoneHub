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
    private const val TAG = "PhoneHub"
    private const val DEFAULT_SECRET_TOKEN = "541881452418845"
    private const val DEFAULT_PORT = 58627
    private const val CHUNK_SIZE = 524288  // 512KB，与PC端保持一致，减少HTTP请求数量
    private const val DEFAULT_PAW_URL = ""  // Cloudflare 隧道地址由用户在设置页手动填写（临时隧道会变动，不写死）
    private const val DEFAULT_IP = "192.168.3.9"
    /** 电脑声音网页服务端口（HTTP 4598 提供网页 / WS 4599 推音频），见 desktop/audio_web_player */
    private const val AUDIO_HTTP_PORT = 4598
    /** 移动路线图（LiveMap）电脑端服务端口，见 desktop/livemap/livemap_server.py */
    private const val LIVEMAP_PORT = 5678

    // 重连参数
    private const val RECONNECT_FAIL_THRESHOLD = 3
    private const val ACK_TIMEOUT_MS = 10000L
    /** /api/poll 连续失败多少次即判定电脑端已关闭/掉线（把连接状态改回「未连接」）。
     *  失败退避为 1s/2s/3s…，3 次约 6 秒即可识别，恢复后又自动变回已连接。 */
    private const val POLL_FAIL_DISCONNECT = 3

    // 剪贴板历史与收藏上限
    private const val CLIPBOARD_HISTORY_MAX = 500
    private const val CLIPBOARD_FAVORITE_MAX = 50

    private const val PREF_NAME = "phonehub_prefs"
    private const val KEY_CACHED_IP = "cached_pc_ip"
    private const val KEY_PAW_URL = "paw_url"
    private const val KEY_PAW_TOKEN = "paw_token"
    // 待确认文件持久化键：进程被杀后单击通知进入文件页仍能恢复"开始下载"状态
    private const val KEY_PENDING_FILE_ID = "pending_file_id"
    private const val KEY_PENDING_FILE_NAME = "pending_file_name"
    private const val KEY_PENDING_FILE_SIZE = "pending_file_size"
    /**
     * 「自动接收」开关（2026-10-20 用户要求，文件传输页有开关）。
     *
     * 语义：管**本机收文件**。开 = 电脑发来的文件直接下载，不再弹「开始下载」；
     * 关 = 先弹通知/显示「开始下载」，用户点了才开始（默认关）。
     * ⚠️ 电脑端也有一个同名开关，管它收手机发过去的文件 —— 两端各自独立。
     */
    private const val KEY_AUTO_RECEIVE = "auto_receive_files"
    @Volatile
    private var secretToken: String = DEFAULT_SECRET_TOKEN
    @Volatile
    private var pawUrl: String = DEFAULT_PAW_URL

    fun getPawUrl(): String = pawUrl
    fun getSecretToken(): String = secretToken

    fun setPawConfig(url: String, token: String) {
        pawUrl = url
        secretToken = token
        val ctx = context ?: return
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_PAW_URL, url)
            .putString(KEY_PAW_TOKEN, token)
            .apply()
    }

    /**
     * 把令牌写入统一存储键（KEY_PAW_TOKEN）。
     * 直连页 / 隧道页都是同一个 secretToken，所以只保留这一份，避免多处副本不同步。
     */
    private fun persistSecretToken(token: String) {
        if (token.isBlank()) return
        secretToken = token
        val ctx = context ?: return
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_PAW_TOKEN, token)
            .apply()
    }

    /**
     * 把「隧道地址」根拼上本机端口，得到真正可用的 base：
     *   <隧道地址>/<端口>   →  反代转发到本机 <端口>
     * 若用户已经粘了带端口结尾的地址，就不再重复拼接。
     */
    private fun pawBaseWithPort(): String {
        val root = pawRoot()
        if (root.isEmpty()) return ""
        if (root.substringAfterLast('/') == connectPort.toString()) return root
        return "$root/$connectPort"
    }

    /** 用户填的隧道根地址（不带末尾斜杠），如 https://xxx.trycloudflare.com */
    private fun pawRoot(): String = pawUrl.trim().trimEnd('/')

    /** 当前生效的隧道 base = <隧道根>/<端口>（地址已带该端口结尾则不重复拼）。 */
    private fun pawBase(): String = pawBaseWithPort()

    private fun loadPawConfig() {
        val ctx = context ?: return
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()

        // 兼容旧版本：早期隧道配置分散在 cached_paw_url / cached_paw_token 里（UI 写，
        // 本类读不到），现在统一为 KEY_PAW_URL / KEY_PAW_TOKEN。首次启动迁移一次。
        if (!prefs.contains(KEY_PAW_URL)) {
            prefs.getString("cached_paw_url", null)?.takeIf { it.isNotBlank() }
                ?.let { editor.putString(KEY_PAW_URL, it) }
        }
        if (!prefs.contains(KEY_PAW_TOKEN)) {
            prefs.getString("cached_paw_token", null)?.takeIf { it.isNotBlank() }
                ?.let { editor.putString(KEY_PAW_TOKEN, it) }
        }

        // 读取（迁移后的）配置。
        // 注意两个曾经的 bug：
        //  1) 旧版读完 KEY_PAW_TOKEN 后又把它 remove 掉（当成"旧缓存"清理），而它正是存储键本身，
        //     导致自定义 token 只能活一个进程，再启动就回落默认值 → 认证 403 且没有提示；
        //  2) 旧版从不回读 KEY_PAW_URL，重启后 pawUrl 变空字符串 → PAW 通道地址为空。
        pawUrl = prefs.getString(KEY_PAW_URL, DEFAULT_PAW_URL) ?: DEFAULT_PAW_URL
        secretToken = prefs.getString(KEY_PAW_TOKEN, DEFAULT_SECRET_TOKEN) ?: DEFAULT_SECRET_TOKEN

        // 清掉历史遗留键，避免以后又读出旧值
        for (legacy in listOf("cached_paw_url", "cached_paw_token", "cached_token")) {
            if (prefs.contains(legacy)) editor.remove(legacy)
        }
        editor.apply()
    }

    private var context: Context? = null
    private var client: HttpClient? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState

    private val _currentChannel = MutableStateFlow(ChannelType.NONE)
    val currentChannel: StateFlow<ChannelType> = _currentChannel

    private val _phoneMemUsage = MutableStateFlow(0f)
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
    private val _pcStatus = MutableStateFlow(PcStatus())
    val pcStatus: StateFlow<PcStatus> = _pcStatus

    private val _connectionMessage = MutableStateFlow("未连接")
    val connectionMessage: StateFlow<String> = _connectionMessage

    @Volatile
    var lastConnectFailReason: String? = null
        private set

    private val _connectionLatency = MutableStateFlow(0L)
    val connectionLatency: StateFlow<Long> = _connectionLatency

    private val _receivedText = MutableSharedFlow<Pair<String, String>>(replay = 1, extraBufferCapacity = 16)
    val receivedText: SharedFlow<Pair<String, String>> = _receivedText
    // 缓存最近一次收到的文字（filename, txt），供通知点击后重新显示 dialog
    @Volatile
    var lastReceivedText: Pair<String, String>? = null
        private set

    // 电脑推送给手机的 URL（功能：推送网页历史方向标注）
    private val _receivedUrl = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val receivedUrl: SharedFlow<String> = _receivedUrl

    // 电脑端发来的 URL 历史同步数据（list of {url, direction, timestamp}）
    private val _urlHistorySync = MutableSharedFlow<List<Map<String, Any>>>(extraBufferCapacity = 4)
    val urlHistorySync: SharedFlow<List<Map<String, Any>>> = _urlHistorySync

    // 电脑端请求切换手机摄像头事件
    private val _cameraSwitchRequest = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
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
    private val _mirrorCommand = MutableSharedFlow<MirrorCommand>(extraBufferCapacity = 1)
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
    private val _cameraPushCommand = MutableSharedFlow<CameraPushCommand>(extraBufferCapacity = 1)
    val cameraPushCommand: SharedFlow<CameraPushCommand> = _cameraPushCommand

    // 手机端请求开始电脑摄像头推流（手机→PC命令）
    private val _pcCameraPushCommand = MutableSharedFlow<PcCameraPushCommand>(extraBufferCapacity = 1)
    val pcCameraPushCommand: SharedFlow<PcCameraPushCommand> = _pcCameraPushCommand

    // 电脑端请求开始/停止声音传输（S6）
    private val _audioControl = MutableSharedFlow<AudioControlCommand>(extraBufferCapacity = 1)
    val audioControl: SharedFlow<AudioControlCommand> = _audioControl

    // S4: 待用户确认接收的文件（PC端发送文件时，先通知用户，用户点击"开始下载"后才真正接收）
    // replay=1：通知弹出时 app 可能在后台或页面未创建，保证进入文件传输页时仍能拿到最新待确认状态
    private val _pendingFileReceive = MutableSharedFlow<PendingFileTransfer?>(replay = 1)
    val pendingFileReceive: SharedFlow<PendingFileTransfer?> = _pendingFileReceive

    private val _receivedClipboard = MutableStateFlow<String?>(null)
    val receivedClipboard: StateFlow<String?> = _receivedClipboard

    // 电脑端媒体信息
    private val _mediaInfo = MutableStateFlow("未检测到媒体播放")
    val mediaInfo: StateFlow<String> = _mediaInfo

    // 电脑端媒体封面图（Base64 解码后的字节，null 表示无封面）
    private val _mediaThumbnail = MutableStateFlow<ByteArray?>(null)
    val mediaThumbnail: StateFlow<ByteArray?> = _mediaThumbnail

    // 截图结果事件（成功/失败消息，供 UI 显示 Toast）
    private val _screenshotResult = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val screenshotResult: SharedFlow<String> = _screenshotResult

    private val _fileTransferProgress = MutableStateFlow<TransferProgress?>(null)
    val fileTransferProgress: StateFlow<TransferProgress?> = _fileTransferProgress

    // 传输真正完成标志（区别于取消/异常导致的进度清空）
    private val _transferCompleted = MutableStateFlow(false)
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
    private val _completedTransfer = MutableSharedFlow<CompletedTransfer>(extraBufferCapacity = 4)
    val completedTransfer: SharedFlow<CompletedTransfer> = _completedTransfer

    /**
     * 一次传输失败/被取消的通知。
     * 传输历史要求"不管成功与否都显示"，所以失败也要报一条 —— 否则失败时历史里
     * 什么都没有，反而更难排查（用户反馈过"传输了但历史里没有"）。
     */
    private val _transferFailed = MutableSharedFlow<CompletedTransfer>(extraBufferCapacity = 4)
    val transferFailed: SharedFlow<CompletedTransfer> = _transferFailed

    // 「下载并打开」：手机点名要的文件，接收完成后自动用系统默认应用打开。
    // 只对"手机主动点名要"的那一次生效（PC 主动推来的文件不会自动弹开，免得打扰）。
    private var autoOpenAfterReceiveFileId: String? = null
    private val _autoOpenFile = MutableSharedFlow<android.net.Uri>(extraBufferCapacity = 2)
    val autoOpenFile: SharedFlow<android.net.Uri> = _autoOpenFile

    /**
     * 请求电脑把指定文件发到手机（「远程文件管理」页的下载/下载并打开用）。
     *
     * 走**文件传输通道**而不是 FTP 直连：这样才能有进度、有传输历史、支持断点续传，
     * 也才能拿到正确的文件类型去打开。电脑端收到后会带 auto_accept 发回来，
     * 手机端自动接收，不需要用户再点一次「开始下载」。
     *
     * @param openAfter 收到后自动用系统默认应用打开（「下载并打开」）
     */
    fun requestPcFile(pcPath: String, openAfter: Boolean = false) {
        if (pcPath.isEmpty()) return
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "request_pc_file")
                put("path", pcPath)
                put("open_after", openAfter)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /** 接收完成后把「要打开的文件」通知给界面（优先系统 Download 里已发布的那份） */
    private fun emitAutoOpen(fileName: String, localFile: File?) {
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
    private val _transferPausedFromPc = MutableStateFlow(false)
    val transferPausedFromPc: StateFlow<Boolean> = _transferPausedFromPc
    private val _transferCancelledFromPc = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val transferCancelledFromPc: SharedFlow<String> = _transferCancelledFromPc

    private val _notifications = MutableSharedFlow<NotificationItem>(replay = 100, extraBufferCapacity = 32)
    val notifications: SharedFlow<NotificationItem> = _notifications

    private val _locationPoints = MutableStateFlow<List<LocationPoint>>(emptyList())
    val locationPoints: StateFlow<List<LocationPoint>> = _locationPoints

    private val _clipboardHistory = MutableStateFlow<List<ClipboardItem>>(emptyList())
    val clipboardHistory: StateFlow<List<ClipboardItem>> = _clipboardHistory

    private val _clipboardFavorites = MutableStateFlow<List<ClipboardItem>>(emptyList())
    val clipboardFavorites: StateFlow<List<ClipboardItem>> = _clipboardFavorites

    // save.md 功能7：电脑→手机推流帧
    private val _pcFrame = MutableSharedFlow<ByteArray>(extraBufferCapacity = 4)
    val pcFrame: SharedFlow<ByteArray> = _pcFrame
    private val _pcCursorPos = MutableSharedFlow<Pair<Float, Float>>(extraBufferCapacity = 4)
    val pcCursorPos: SharedFlow<Pair<Float, Float>> = _pcCursorPos
    private var pcFrameJob: Job? = null
    @Volatile
    var pcFrameControlMode = false

    // save.md 功能8：电脑摄像头→手机推流帧
    private val _pcCameraFrame = MutableSharedFlow<ByteArray>(extraBufferCapacity = 4)
    val pcCameraFrame: SharedFlow<ByteArray> = _pcCameraFrame
    private var pcCameraJob: Job? = null

    @Volatile
    var userConnectedIntent = false

    @Volatile
    var lastPcHeartbeatAt = 0L
        private set

    @Volatile
    private var reconnectFailCount = 0

    // 远程控制：记录上次触摸按下位置（归一化坐标→像素坐标后缓存）
    @Volatile
    private var _lastTouchDownX = -1f
    @Volatile
    private var _lastTouchDownY = -1f

    @Volatile
    private var pcIp: String? = null
    @Volatile
    private var connectPort: Int = DEFAULT_PORT

    fun getPcIp(): String? = pcIp
    private var statusJob: Job? = null
    private var msgPollingJob: Job? = null
    private var statusReportJob: Job? = null
    private var adbWatchdogJob: Job? = null
    private var connectJob: Job? = null
    @Volatile
    private var lastClipboardContent = ""

    // 后台截图：缓存 MediaProjection token (resultCode + Intent data)
    // Android 14+ 同一 token 只能关联一个 MediaProjection 实例，不可复用
    @Volatile
    private var cachedProjectionResultCode: Int = 0
    @Volatile
    private var cachedProjectionData: Intent? = null
    private var projectionManager: MediaProjectionManager? = null
    // 屏幕常亮 WakeLock（never_sleep 指令）：成员持有以便重复指令时先释放再获取，避免无限叠加泄漏
    @Volatile
    private var pendingWakeLock: PowerManager.WakeLock? = null
    // 使用 WeakReference 避免持有 MediaProjection 强引用导致内存泄漏
    // 分离发送和接收 Job，避免互相 cancel 导致闪退
    private var sendJob: Job? = null
    private var receiveJob: Job? = null
    @Volatile
    private var fileTransferCancel = false
    private var receiveDir: File? = null
    private var locationStoreDir: File? = null
    
    // 音量静音状态跟踪
    @Volatile
    private var isMuted = false
    private val _mutedState = MutableStateFlow(false)
    val mutedState: StateFlow<Boolean> = _mutedState
    
    // 音量更新防抖：避免音量调节反馈循环
    @Volatile
    private var lastVolumeSendTime = 0L
    private const val VOL_UPDATE_DEBOUNCE_MS = 300L
    @Volatile
    private var userVerifiedConnection = false
    @Volatile
    private var lastPcCpuAt = 0L

    // 文件接收状态（断点续传）
    private val fileReceiveState = ConcurrentHashMap<String, FileReceiveState>()
    private val ackTracker = ConcurrentHashMap<String, Long>()

    // 待发送文件信息：发送 send_file_head 后等待 PC 的 file_accept 才开始上传
    private data class PendingSendInfo(
        val fileId: String,
        val fileName: String,
        val fileSize: Long,
        val file: File? = null,
        val uri: Uri? = null,
        val resolvedName: String = "",
        val deferred: CompletableDeferred<Boolean>
    )
    @Volatile
    private var pendingSend: PendingSendInfo? = null
    @Volatile
    private var transferPaused = false
    // PC→手机下载被提前截断时的自动续传计数（避免直接卡在"已暂停"）
    private var receiveAutoRetry = 0

    // 暂停后保留的恢复信息（继续时断点续传）
    private data class ResumeInfo(
        val fileId: String,
        val fileName: String,
        val fileSize: Long,
        val file: File? = null,
        val uri: Uri? = null,
        @Volatile var resumeOffset: Long = 0
    )
    @Volatile
    private var resumeInfo: ResumeInfo? = null

    /** 本次发送的源（文件路径或 content Uri）；file_accept 时记录，上传完成写进传输历史 */
    @Volatile private var lastSendSource: String = ""
    @Volatile
    private var currentConn: HttpURLConnection? = null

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
    private var pcAdbOkState: Boolean = false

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

    /**
     * 选一个「确实可写」的接收目录。
     *
     * 为什么需要探测：应用 targetSdk=36，在 Android 10+ 强制 Scoped Storage，
     * 直接用 File 往公共 Download 目录写会抛 EACCES。这正是此前「电脑发文件到手机，
     * 手机一直卡在暂停中、电脑端只发出 64KB」的根因——接收端一创建文件就失败、
     * 立刻断开连接，服务端只来得及把第一块（65536 字节）写进 socket。
     *
     * 顺序：公共 Download（能写才用，覆盖 Android 11+ 已授「所有文件访问」的情况）
     *      → 应用专属外部目录（无需任何权限，Scoped Storage 下必然可写）
     *      → 应用内部目录（兜底）。
     */
    private fun resolveWritableReceiveDir(): File {
        val candidates = listOfNotNull(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            context?.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
            context?.let { File(it.filesDir, "Download") }
        )
        for (dir in candidates) {
            if (isDirWritable(dir)) return dir
        }
        return File(context?.filesDir ?: File("/data/local/tmp"), "Download").apply { mkdirs() }
    }

    /** 目录是否真的可写：创建目录 + 写一个探针文件再删除（不靠权限声明猜） */
    private fun isDirWritable(dir: File): Boolean {
        return try {
            if (!dir.isDirectory && !dir.mkdirs()) return false
            val probe = File(dir, ".ph_write_probe")
            FileOutputStream(probe, false).use { it.write(0x31) }
            probe.delete()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 目录是否就是系统公共 Download（是的话无需再发布，避免自我拷贝） */
    private fun isPublicDownloadDir(dir: File): Boolean {
        val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return try {
            dir.canonicalPath == pub.canonicalPath
        } catch (_: Exception) {
            dir.absolutePath == pub.absolutePath
        }
    }

    /**
     * 把接收完成的文件发布到「系统 Download 文件夹」。
     *
     * 为什么必须走 MediaStore：应用 targetSdk=36，在 Android 10+ 强制 Scoped Storage，
     * 裸 File 往 /sdcard/Download 写会抛 EACCES（这正是之前「只传 64KB 就卡暂停」的根因）。
     * MediaStore 是官方通道，**不需要申请任何存储权限**，写入的文件所有文件管理器都能看到——
     * 项目里「文件管理→下载电脑文件」用的就是同一套路。Android 9 及以下没有 Scoped Storage，
     * 直接复制文件即可。
     *
     * @return 成功返回最终文件名（重名时系统会自动改名），失败返回 null
     */
    private fun publishToPublicDownload(src: File, displayName: String): String? {
        val ctx = context ?: return null
        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val resolver = ctx.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, guessMimeType(displayName))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                try {
                    src.inputStream().use { ins ->
                        val os = resolver.openOutputStream(uri)
                            ?: throw java.io.IOException("MediaStore openOutputStream 返回 null")
                        os.use { out -> ins.copyTo(out, 256 * 1024) }
                    }
                    resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null, null
                    )
                } catch (e: Exception) {
                    // 别留一个半截的隐藏条目
                    try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                    throw e
                }
                resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else displayName } ?: displayName
            } else {
                @Suppress("DEPRECATION")
                val destDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                destDir.mkdirs()
                var target = File(destDir, displayName)
                val base = displayName.substringBeforeLast('.', displayName)
                val ext = displayName.substringAfterLast('.', "")
                var i = 1
                while (target.exists()) {
                    target = File(destDir, if (ext.isEmpty()) "$base($i)" else "$base($i).$ext")
                    i++
                }
                src.inputStream().use { ins ->
                    target.outputStream().use { out -> ins.copyTo(out, 256 * 1024) }
                }
                target.name
            }
        } catch (e: Exception) {
            Log.w(TAG, "publishToPublicDownload 失败: ${e.message}")
            null
        }
    }

    private fun guessMimeType(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    /** 在系统 Download（MediaStore）里按文件名找回已发布的文件，供传输历史「打开」使用 */
    fun findPublicDownloadUri(fileName: String): Uri? {
        val ctx = context ?: return null
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return null
        return try {
            ctx.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(fileName),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { c ->
                if (c.moveToFirst()) android.content.ContentUris.withAppendedId(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)
                ) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun hasReceivedPcCpu(): Boolean {
        return userConnectedIntent && lastPcHeartbeatAt > 0L
    }

    /**
     * 检查通知监听权限是否已开启
     */
    fun isNotificationListenerEnabled(): Boolean {
        val ctx = context ?: return false
        val flat = android.provider.Settings.Secure.getString(
            ctx.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        if (flat.isEmpty()) return false
        val target = android.content.ComponentName(ctx, NotificationListener::class.java).flattenToString()
        return flat.split(":").any { it == target }
    }

    /**
     * 尝试触发 NotificationListener 重新连接（不自动跳转设置页）
     * - 权限未开启：直接返回，由用户在通知页手动点击按钮开启
     * - 权限已开启但服务未连接：尝试反射自动重绑
     * - 服务已连接：请求当前所有活动通知
     */
    fun requestNotificationListenerRebind() {
        val ctx = context ?: return
        try {
            if (!isNotificationListenerEnabled()) {
                // 权限未开启：不自动跳转设置页，等用户手动开启
                return
            }
            // 权限已开启但服务可能未连接：引导用户到设置页重新开关
            if (NotificationListener.instance == null) {
                Log.i(TAG, "通知权限已开启但服务未运行，引导用户到设置页")
                NotificationListener.toggleNotificationAccess(ctx)
            }
            // 服务已连接：请求当前所有活动通知
            NotificationListener.instance?.reportAllActiveNotifications()
        } catch (e: Exception) {
            Log.e(TAG, "requestNotificationListenerRebind failed", e)
        }
    }

    private fun openNotificationSettings(ctx: Context) {
        try {
            val intent = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "openNotificationSettings failed", e)
        }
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

    fun connect(ip: String = DEFAULT_IP, port: Int = DEFAULT_PORT, token: String = DEFAULT_SECRET_TOKEN) {
        userConnectedIntent = true
        lastConnectFailReason = null
        // 持久化令牌（统一键 paw_token）：否则用户在连接页输入的自定义 token 只活在内存里，
        // 重启后回落默认值，直连/隧道都会 403。
        persistSecretToken(token)
        _connectionState.value = ConnectionState.CONNECTING
        _connectionMessage.value = "正在连接..."
        Log.i(TAG, "connect() called with ip=$ip, port=$port, adbAvailable=${isAdbAvailable()}")
        pcIp = ip
        connectPort = port
        // save.md 规则：本地缓存的电脑IP仅在直连成功时更新，失败不缓存
        // 因此此处不预先 cacheIp，等 testConnection 成功后再缓存

        connectJob?.cancel()
        connectJob = scope.launch {
            if (isAdbAvailable()) {
                _connectionMessage.value = "检测到 ADB 通道，尝试通过 ADB 连接..."
                val adbSuccess = testConnection("127.0.0.1", port)
                if (adbSuccess) {
                    _connectionMessage.value = "ADB 连接成功"
                    // ADB 直连成功，缓存局域网IP（便于 ADB 丢失后降级 WiFi）
                    cacheIp(ip)
                    startChannel(ChannelType.ADB)
                } else {
                    _connectionMessage.value = "ADB 连接失败，尝试 WiFi 直连..."
                    val wifiSuccess = testConnection(ip, port)
                    if (wifiSuccess) {
                        _connectionMessage.value = "WiFi 直连成功"
                        // WiFi 直连成功才缓存 IP（save.md：仅在直连成功时更新）
                        cacheIp(ip)
                        startChannel(ChannelType.WIFI)
                    } else {
                        val reason = lastConnectFailReason ?: "未知错误"
                        _connectionMessage.value = "WiFi 连接失败: $reason"
                        if (isActive && _currentChannel.value == ChannelType.NONE) {
                            _connectionState.value = ConnectionState.DISCONNECTED
                        }
                    }
                }
            } else {
                val success = testConnection(ip, port)
                if (success) {
                    _connectionMessage.value = "WiFi 直连成功"
                    // WiFi 直连成功才缓存 IP
                    cacheIp(ip)
                    startChannel(ChannelType.WIFI)
                } else {
                    val reason = lastConnectFailReason ?: "未知错误"
                    _connectionMessage.value = "WiFi 连接失败: $reason"
                    // 尝试 Cloudflare 隧道
                    _connectionMessage.value = "直连失败，尝试 Cloudflare 隧道..."
                    val pawSuccess = testPawConnection()
                    if (pawSuccess) {
                        _connectionMessage.value = "Cloudflare 隧道连接成功"
                        startChannel(ChannelType.PAW)
                    } else {
                        if (isActive && _currentChannel.value == ChannelType.NONE) {
                            _connectionState.value = ConnectionState.DISCONNECTED
                        }
                    }
                }
            }
        }
    }

    private suspend fun testConnection(ip: String, port: Int = DEFAULT_PORT): Boolean {
        return try {
            val response = client?.get("http://$ip:$port/api/status") {
                timeout { requestTimeoutMillis = 5000 }
            }
            response?.status == HttpStatusCode.OK
        } catch (e: Exception) {
            Log.e(TAG, "Test connection failed to $ip:$port: ${e.javaClass.simpleName}: ${e.message}", e)
            lastConnectFailReason = e.message ?: e.javaClass.simpleName
            false
        }
    }

    // ============================== ADB 检测 ==============================

    fun isAdbAvailable(): Boolean {
        // 先检查 ADB server 端口 5037（PC 端检测用）
        val serverAvailable = try {
            val s = java.net.Socket()
            s.connect(java.net.InetSocketAddress("127.0.0.1", 5037), 300)
            s.close()
            true
        } catch (e: Exception) {
            Log.w(TAG, "ADB server 5037 检测失败: ${e.message}")
            false
        }
        if (serverAvailable) return true
        // 手机端：通过实际 HTTP 请求判断 ADB reverse 转发是否可用
        return try {
            val url = java.net.URL("http://127.0.0.1:$connectPort/api/status")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 1000
            conn.readTimeout = 1000
            conn.setRequestProperty("Authorization", "Bearer $secretToken")
            val ok = conn.responseCode == 200
            conn.disconnect()
            ok
        } catch (e: Exception) {
            Log.w(TAG, "ADB 通道状态探测失败: ${e.message}")
            false
        }
    }

    private fun startAdbWatchdog() {
        adbWatchdogJob?.cancel()
        adbWatchdogJob = scope.launch {
            while (isActive) {
                delay(5000)
                if (!userConnectedIntent) continue
                val adb = isAdbAvailable()
                val cur = _currentChannel.value
                // PAW（Cloudflare 隧道）是用户手动选择的异地通道，不能被 ADB 自动抢走：
                // 同一局域网下 adb 往往可用，但改道后请求会打到 127.0.0.1，异地直接失效。
                if (adb && cur != ChannelType.ADB && cur != ChannelType.PAW) {
                    switchChannelImmediate(ChannelType.ADB)
                } else if (!adb && cur == ChannelType.ADB) {
                    downgradeFromAdb()
                }
            }
        }
    }

    private fun downgradeFromAdb() {
        scope.launch {
            val ip = pcIp ?: DEFAULT_IP
            if (testConnection(ip)) {
                switchChannelImmediate(ChannelType.WIFI)
            } else {
                // switchChannelImmediate(ChannelType.PAW)  // 【禁止删除】PAW 降级
            }
        }
    }

    // ============================== 通道管理 ==============================

    private fun startChannel(channel: ChannelType) {
        // 连接已通过 testConnection 验证成功，立即置为 CONNECTED 并设置对应通道
        when (channel) {
            ChannelType.ADB -> {
                _currentChannel.value = ChannelType.ADB
                _connectionState.value = ConnectionState.CONNECTED
                _connectionMessage.value = "已连接 - adb通道"
                startStatusPolling(ChannelType.ADB)
            }
            ChannelType.WIFI -> {
                _currentChannel.value = ChannelType.WIFI
                _connectionState.value = ConnectionState.CONNECTED
                _connectionMessage.value = "已连接 - WiFi 直连"
                startStatusPolling(ChannelType.WIFI)
            }
            ChannelType.PAW -> {
                _currentChannel.value = ChannelType.PAW
                _connectionState.value = ConnectionState.CONNECTED
                _connectionMessage.value = "已连接 - Cloudflare 隧道"
                startStatusPolling(ChannelType.PAW)
            }
            else -> {}
        }
        // 连接成功后发送剪贴板历史
        scope.launch {
            delay(500)
            sendClipboardHistoryToPc()
        }
    }

    /**
     * 立即切换通道（降级用）。升级请走 watchdog 累计确认。
     */
    private fun switchChannelImmediate(target: ChannelType) {
        if (sendJob?.isActive == true || receiveJob?.isActive == true) {
            Log.i(TAG, "传输中，暂缓通道切换到 $target")
            return
        }
        val cur = _currentChannel.value
        if (cur == target) return
        Log.i(TAG, "通道切换: $cur -> $target")
        statusJob?.cancel()
        _currentChannel.value = target
        startChannel(target)
    }

    private fun startStatusPolling(channel: ChannelType) {
        statusJob?.cancel()
        msgPollingJob?.cancel()
        statusJob = scope.launch {
            _currentChannel.value = channel
            var failCount = 0
            while (isActive) {
                try {
                    val baseUrl = getBaseUrl()
                    // 合并轮询：一次请求同时获取状态和消息，减轻网络负担
                    val t0 = System.currentTimeMillis()
                    val response = client?.get("$baseUrl/api/poll") {
                        timeout { requestTimeoutMillis = 8000 }
                    }
                    val rtt = System.currentTimeMillis() - t0
                    if (response?.status == HttpStatusCode.OK) {
                        val body = response.bodyAsText()
                        val json = Json.parseToJsonElement(body).jsonObject
                        // 处理状态信息
                        val statusInfo = json["status_info"]?.jsonObject
                        if (statusInfo != null) {
                            lastPcHeartbeatAt = System.currentTimeMillis()
                            _connectionState.value = ConnectionState.CONNECTED
                            _connectionLatency.value = rtt
                            _connectionMessage.value = "已连接 - ${channelName(channel)} (${rtt}ms)"
                            // 状态上报由 5 秒周期的 startStatusReportLoop 统一负责；
                            // 这里不再每次轮询都重复上报（避免 2Hz 全量电量/存储/序列化开销）
                            reconnectFailCount = 0
                        }
                        // 处理消息（兼容旧版 msg 单条和新版 msgs 数组）
                        val msgsArray = json["msgs"]?.jsonArray
                        if (msgsArray != null && msgsArray.isNotEmpty()) {
                            for (m in msgsArray) {
                                val msgObj = m.jsonObject
                                if (msgObj["activate"]?.jsonPrimitive?.contentOrNull != "ping") {
                                    handlePcMessage(msgObj)
                                }
                            }
                            // 有消息时立即再次轮询，快速处理堆积
                            continue
                        } else {
                            // 兼容旧版单条 msg
                            val msg = json["msg"]?.jsonObject
                            if (msg != null && msg["activate"]?.jsonPrimitive?.contentOrNull != "ping") {
                                handlePcMessage(msg)
                                continue
                            }
                        }
                        failCount = 0
                    } else {
                        failCount++
                        Log.w(TAG, "轮询失败 HTTP ${response?.status}, failCount=$failCount")
                    }
                } catch (e: Exception) {
                    failCount++
                    Log.w(TAG, "轮询异常: ${e.message}, failCount=$failCount")
                }
                // 连续失败达到阈值 → 判定电脑端已关闭/掉线，把状态改回「未连接」。
                // （原来失败只计数、从不改状态，电脑端退出后手机一直显示「已连接」。）
                // 电脑端恢复后，下一轮轮询成功会在此分支之后自动置回 CONNECTED。
                if (failCount >= POLL_FAIL_DISCONNECT &&
                    _connectionState.value != ConnectionState.DISCONNECTED
                ) {
                    LogUtil.connI("连续 $failCount 次轮询失败，判定电脑端已断开")
                    _connectionState.value = ConnectionState.DISCONNECTED
                    _connectionMessage.value = "未连接（电脑端无响应）"
                }
                // 锁屏/Doze 模式下网络受限，失败时退避等待再重试，而不是直接退出
                if (failCount >= 5) {
                    Log.w(TAG, "连续失败 $failCount 次，退避 5 秒后重试")
                    failCount = 0
                    delay(5000)
                } else if (failCount > 0) {
                    delay(1000L * failCount)  // 递增退避: 1s, 2s, 3s, 4s, 5s
                } else {
                    delay(500)
                }
            }
        }
    }

    private fun startMsgPolling(@Suppress("UNUSED_PARAMETER") channel: ChannelType) {
        // 已合并到 startStatusPolling 的 /api/poll 轮询中，不再单独启动
        msgPollingJob?.cancel()
    }

    private suspend fun handlePollFailure(channel: ChannelType, scope: CoroutineScope) {
        reconnectFailCount++
        if (reconnectFailCount >= RECONNECT_FAIL_THRESHOLD) {
            reconnectFailCount = 0
            when (channel) {
                ChannelType.ADB -> downgradeFromAdb()
                ChannelType.WIFI -> {
                    _connectionMessage.value = "WiFi 重连失败，尝试 Cloudflare 隧道..."
                    if (testPawConnection()) {
                        startChannel(ChannelType.PAW)
                    } else {
                        _connectionMessage.value = "Cloudflare 隧道连接失败"
                    }
                }
                else -> {}
            }
        } else {
            _connectionMessage.value = "通道 $channel 失败，重试 $reconnectFailCount/$RECONNECT_FAIL_THRESHOLD..."
            delay(2000)
            // 重新启动当前通道轮询
            if (scope.isActive) startStatusPolling(channel)
        }
    }

    private fun handlePcMessage(msg: JsonObject) {
        val data = msg["data"]?.jsonObject ?: return
        val action = data["action"]?.jsonPrimitive?.contentOrNull ?: return
        val source = msg["source"]?.jsonPrimitive?.contentOrNull ?: ""

        when (action) {
            "pc_status" -> {
                // 2026-10-24：电脑端是否具备 adb（决定手机页「scrcpy 投屏」按钮能否点）
                try {
                    data["adb_ok"]?.jsonPrimitive?.booleanOrNull?.let { pcAdbOkState = it }
                } catch (_: Exception) {
                }
                // 电脑端状态：CPU / 内存 / 累计上传 / 累计下载。
                // 手机端主页「电脑状态」四宫格消费 _pcStatus 这个流。
                val cpu = data["cpu"]?.jsonPrimitive?.floatOrNull ?: 0f
                val mem = data["memory"]?.jsonPrimitive?.floatOrNull ?: 0f
                val sent = data["net_sent"]?.jsonPrimitive?.longOrNull ?: 0L
                val recv = data["net_recv"]?.jsonPrimitive?.longOrNull ?: 0L
                _pcStatus.value = PcStatus(cpu, mem, sent, recv, System.currentTimeMillis())
                lastPcCpuAt = System.currentTimeMillis()
            }
            "clipboard" -> {
                if (source == "phone") {
                    Log.i(TAG, "忽略本机回环剪贴板")
                    return
                }
                val txt = data["txt"]?.jsonPrimitive?.contentOrNull ?: ""
                if (txt.isNotEmpty()) {
                    // 防止电脑旧内容覆盖手机新复制的内容：
                    // 读取当前手机剪贴板，如果与 lastClipboardContent 不同，说明用户在手机上复制了新内容
                    val currentPhoneClip = try {
                        val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                    } catch (e: Exception) { null }
                    if (currentPhoneClip != null && currentPhoneClip != lastClipboardContent) {
                        // 用户在手机上复制了新内容，不覆盖；同步追踪值避免后续推送全部被拒
                        Log.d(TAG, "手机剪贴板有新内容，忽略电脑推送: lastKnown=$lastClipboardContent, current=$currentPhoneClip")
                        lastClipboardContent = currentPhoneClip
                        lastClipboardTimestamp = System.currentTimeMillis()
                        return
                    }
                    if (txt != lastClipboardContent) {
                        setClipboardContent(txt)
                        _receivedClipboard.value = txt
                        addClipboardHistory(txt, "pc")
                    }
                }
            }
            "clipboard_favorite" -> {
                // save.md 功能23：电脑端收藏变更同步到手机
                val content = data["content"]?.jsonPrimitive?.contentOrNull ?: ""
                val favorite = data["favorite"]?.jsonPrimitive?.booleanOrNull ?: false
                if (content.isNotEmpty()) {
                    applySyncedFavorite(content, favorite)
                }
            }
            "txt" -> {
                val txt = data["txt"]?.jsonPrimitive?.contentOrNull ?: ""
                val filename = data["filename"]?.jsonPrimitive?.contentOrNull ?: ""
                if (txt.isNotEmpty()) {
                    lastReceivedText = Pair(filename, txt)
                    scope.launch { _receivedText.emit(Pair(filename, txt)) }
                    // Task 12: 如果应用不在前台，发送系统通知提示用户
                    val ctx = context
                    if (ctx != null && !isAppInForeground(ctx)) {
                        showTextReceivedNotification(ctx, filename, txt)
                    }
                }
            }
            "cmd" -> {
                val cmd = data["cmd"]?.jsonPrimitive?.contentOrNull ?: ""
                handleCommand(cmd, data)
            }
            "pc_audio_conflict" -> {
                // 与电脑端「试听手机声音」互斥（同时开会啸叫）：电脑端否决，停止手机端收听
                MainActivity.instance?.stopPcAudioListening()
                context?.let {
                    Toast.makeText(it, "电脑端正在试听手机声音，已停止电脑声音收听（避免啸叫）", Toast.LENGTH_LONG).show()
                }
            }
            "send_file_head" -> {
                val fileName = data["file_name"]?.jsonPrimitive?.contentOrNull ?: "unknown"
                val fileSize = data["file_size"]?.jsonPrimitive?.longOrNull ?: 0L
                val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
                Log.i(TAG, "收到send_file_head: name=$fileName, size=$fileSize, id=$fileId, channel=${_currentChannel.value}")
                LogUtil.connI("收到 send_file_head: $fileName($fileSize B) id=$fileId ch=${_currentChannel.value}")
                // 新传输开始：清掉上一次传输遗留的暂停/取消状态，
                // 否则上次"暂停后没恢复"会把这次 UI 永久卡在「已暂停(对端)」
                cancelTransferStallWatchdog()   // 旧传输的自愈 watchdog 别残留
                transferPaused = false
                fileTransferCancel = false
                _transferPausedFromPc.value = false
                receiveAutoRetry = 0   // 新文件：复位自动续传计数
                // 手机自己点名要的文件（远程文件管理 → 下载/下载并打开）：电脑端带了 auto_accept，
                // 直接开始接收，不再弹确认 —— 否则用户要切到文件传输页再点一次「开始下载」
                val autoAccept = data["auto_accept"]?.jsonPrimitive?.contentOrNull == "true"
                val openAfter = data["open_after"]?.jsonPrimitive?.contentOrNull == "true"
                // ⚠️ 2026-10-20：再加上**本机自己的「自动接收」开关**。
                //    两个来源取或：电脑端明确要求（auto_accept，仅"手机点名下载"用）
                //    + 用户在文件传输页开的自动接收。
                //    电脑端右键「发送到手机」现在不再强行带 auto_accept，
                //    所以要不要点「开始下载」完全由本机这个开关决定。
                val autoReceive = autoAccept || isAutoReceiveEnabled()
                if (autoReceive) {
                    if (openAfter) autoOpenAfterReceiveFileId = fileId
                    Log.i(TAG, "自动接收（auto_accept=$autoAccept / 本机开关=${isAutoReceiveEnabled()}）: $fileName")
                    startReceiveFile(fileId, fileName, fileSize)
                } else {
                    // S4: 先显示通知（带"开始下载"按钮），不自动开始下载
                    showFileReceiveNotification(fileId, fileName, fileSize)
                    // 同时发射 pending 事件，通知 app UI 更新
                    _pendingFileReceive.tryEmit(PendingFileTransfer(fileId, fileName, fileSize))
                }
            }
            "file_complete" -> {
                val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
                ackTracker.remove(fileId)
                completeFileReceive(fileId)
            }
            "app_list_request" -> {
                handleAppListRequest()
            }
            "file_list_request" -> {
                val path = data["path"]?.jsonPrimitive?.contentOrNull ?: "/"
                handleFileListRequest(path)
            }
            "open_storage_settings" -> {
                // PC 端用户手动点击「授予存储权限」时才跳转，绝不自动跳转
                val ctx = context
                if (ctx != null) {
                    Log.i(TAG, "收到 open_storage_settings，跳转存储权限设置页")
                    openStorageSettings(ctx)
                }
            }
            "file_delete" -> {
                val path = data["path"]?.jsonPrimitive?.contentOrNull ?: return
                val isDir = data["is_dir"]?.jsonPrimitive?.booleanOrNull ?: false
                handleFileDelete(path, isDir)
            }
            "file_rename" -> {
                val oldPath = data["old_path"]?.jsonPrimitive?.contentOrNull ?: return
                val newPath = data["new_path"]?.jsonPrimitive?.contentOrNull ?: return
                handleFileRename(oldPath, newPath)
            }
            "file_mkdir" -> {
                val path = data["path"]?.jsonPrimitive?.contentOrNull ?: return
                handleFileMkdir(path)
            }
            "file_copy" -> {
                val src = data["src"]?.jsonPrimitive?.contentOrNull ?: return
                val dst = data["dst"]?.jsonPrimitive?.contentOrNull ?: return
                val isDir = data["is_dir"]?.jsonPrimitive?.booleanOrNull ?: false
                handleFileCopy(src, dst, isDir)
            }
            "send_file_request" -> {
                val path = data["path"]?.jsonPrimitive?.contentOrNull ?: return
                handleSendFileRequest(path)
            }
            "screenshot_request" -> {
                triggerScreenshot()
            }
            "app_uninstall_request" -> {
                val pkg = data["package"]?.jsonPrimitive?.contentOrNull ?: return
                handleAppUninstallRequest(pkg)
            }
            "app_apk_request" -> {
                val pkg = data["package"]?.jsonPrimitive?.contentOrNull ?: return
                handleAppApkRequest(pkg)
            }
            "open_url" -> {
                val url = data["url"]?.jsonPrimitive?.contentOrNull ?: ""
                val openInVia = data["open_in_via"]?.jsonPrimitive?.booleanOrNull ?: false
                // Task 4.3：收到电脑推送的 URL 时，发射到 receivedUrl 流，供 UI 加入历史记录
                if (url.isNotEmpty()) {
                    scope.launch { _receivedUrl.emit(url) }
                }
                openUrlOnDevice(url, openInVia)
            }
            "url_history_sync" -> {
                // 电脑端发来 URL 历史用于同步
                val historyArr = data["history"]?.jsonArray
                if (historyArr != null) {
                    val historyList = mutableListOf<Map<String, Any>>()
                    for (item in historyArr) {
                        val obj = item.jsonObject
                        val url = obj["url"]?.jsonPrimitive?.contentOrNull ?: ""
                        val direction = obj["direction"]?.jsonPrimitive?.contentOrNull ?: ""
                        val timestamp = obj["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L
                        if (url.isNotEmpty()) {
                            historyList.add(mapOf("url" to url, "direction" to direction, "timestamp" to timestamp))
                        }
                    }
                    if (historyList.isNotEmpty()) {
                        scope.launch { _urlHistorySync.emit(historyList) }
                    }
                }
            }
            "screenshot_saved" -> {
                val screenshotMsg = data["message"]?.jsonPrimitive?.contentOrNull ?: "截图已保存到电脑"
                scope.launch { _screenshotResult.emit(screenshotMsg) }
            }
            "camera_switch" -> {
                // 电脑端请求切换手机前后摄像头
                scope.launch { _cameraSwitchRequest.emit(Unit) }
            }
            // ===== 电脑端以顶层 action 发送的投屏/摄像头控制指令（S5/S8a/S8c）=====
            // 与 handleCommand 中的 cmd 处理对齐，保证 send_action 与 send_command 两种编码都能触发
            "mirror_start" -> {
                // 电脑端点「手机投屏到电脑」：把电脑自己的投屏地址一起带下来
                _mirrorCommand.tryEmit(MirrorCommand(
                    "start",
                    data["mirror_ip"]?.jsonPrimitive?.contentOrNull,
                    data["mirror_port"]?.jsonPrimitive?.intOrNull,
                    // 2026-10-23：电脑端两个下拉（投屏方式 / 音频质量）随命令下发，
                    // 手机端收到后先写进 prefs，再按新档位启动投屏。
                    data["mode"]?.jsonPrimitive?.intOrNull,
                    data["audio"]?.jsonPrimitive?.intOrNull
                ))
            }
            "mirror_set_video" -> {
                // 2026-10-24（两级回退）：adb/scrcpy 连不上时，电脑端发这个让手机
                // **恢复画面采集**，退回最开始那套自研投屏（VirtualDisplay → 硬编/JPEG → /upload）。
                // 只写 prefs；如果服务在跑，再发 restart 让它重建虚拟屏。
                val on = (data["on"]?.jsonPrimitive?.intOrNull ?: 0) == 1
                try {
                    context?.let { PhoneHubMirrorService.setCaptureVideo(it, on) }
                    android.util.Log.i("PhoneHubMirror", "[投屏] 画面采集(自研回退) = " + on)
                } catch (_: Exception) {
                }
                // 不管服务是否在跑都发 restart：MainActivity 那边会按真实状态决定
                // "重启服务"还是"直接开始"，这样切换画面采集一定能生效。
                try {
                    _mirrorCommand.tryEmit(MirrorCommand("restart"))
                } catch (_: Exception) {
                }
            }
            "mirror_stop" -> {
                _mirrorCommand.tryEmit(MirrorCommand("stop"))
            }
            "camera_start" -> {
                _cameraPushCommand.tryEmit(CameraPushCommand("start"))
            }
            "camera_stop" -> {
                _cameraPushCommand.tryEmit(CameraPushCommand("stop"))
            }
            // ===== 声音传输控制（S6）：电脑端"开始/停止声音传输"按钮 ====
            // 电脑端点击后通知手机端双向启动声音（手机→电脑上传 + 电脑→手机拉取播放）
            "audio_start" -> {
                _audioControl.tryEmit(AudioControlCommand("start"))
            }
            "audio_stop" -> {
                _audioControl.tryEmit(AudioControlCommand("stop"))
            }
            // ===== 电脑→手机画面推流控制（功能7）：电脑端点「推流电脑画面到手机」后通知手机拉取 ====
            "pc_stream_start" -> {
                // 手机端启动轮询拉取电脑画面 JPEG（save.md 功能7），controlMode=true 支持反向点击
                startPcFramePolling(controlMode = true)
            }
            "pc_stream_stop" -> {
                stopPcFramePolling()
            }
            "screen_touch" -> {
                // 电脑端远程控制手机屏幕（归一化坐标）
                val x = data["x"]?.jsonPrimitive?.floatOrNull
                if (x == null) {
                    LogUtil.connE("screen_touch 缺少 x 坐标，跳过处理")
                } else {
                    val y = data["y"]?.jsonPrimitive?.floatOrNull
                    if (y == null) {
                        LogUtil.connE("screen_touch 缺少 y 坐标，跳过处理")
                    } else {
                        val op = data["op"]?.jsonPrimitive?.contentOrNull ?: "click"
                        val offx = data["offx"]?.jsonPrimitive?.intOrNull ?: 0
                        val offy = data["offy"]?.jsonPrimitive?.intOrNull ?: 0
                        LogUtil.connI("收到screen_touch命令: x=$x, y=$y, op=$op, off=($offx,$offy), 通道=$currentChannel")
                        performScreenTouch(x, y, op, offx = offx, offy = offy)
                    }
                }
            }
            "screen_swipe2" -> {
                // 两点滑动：PC 右键点两个位置 = 从第一点滑到第二点
                val x1 = data["x1"]?.jsonPrimitive?.floatOrNull
                val y1 = data["y1"]?.jsonPrimitive?.floatOrNull
                val x2 = data["x2"]?.jsonPrimitive?.floatOrNull
                val y2 = data["y2"]?.jsonPrimitive?.floatOrNull
                if (x1 == null || y1 == null || x2 == null || y2 == null) {
                    LogUtil.connE("screen_swipe2 缺少坐标，跳过")
                } else {
                    val ms = data["ms"]?.jsonPrimitive?.intOrNull ?: 400
                    val offx = data["offx"]?.jsonPrimitive?.intOrNull ?: 0
                    val offy = data["offy"]?.jsonPrimitive?.intOrNull ?: 0
                    performScreenTouch(x1, y1, "swipe2", x2, y2, ms, offx, offy)
                }
            }
            "media_info" -> {
                val title = data["title"]?.jsonPrimitive?.contentOrNull ?: ""
                val artist = data["artist"]?.jsonPrimitive?.contentOrNull ?: ""
                val thumbnailB64 = data["thumbnail"]?.jsonPrimitive?.contentOrNull ?: ""
                _mediaInfo.value = if (artist.isNotEmpty()) "$title - $artist" else title.ifEmpty { "未检测到媒体播放" }
                // 供电脑声音媒体通知使用
                pcMediaTitle = title.ifEmpty { "未检测到媒体播放" }
                pcMediaArtist = if (artist.isNotEmpty()) artist else "电脑声音播放"
                // 注意：pcMediaPlaying 表示「手机端是否正在收听」，由用户在网页/通知里控制，
                // 不随电脑端媒体自身的播放/暂停状态改变，避免退出界面后通知按钮含义错乱。
                // 解析封面图 Base64
                if (thumbnailB64.isNotEmpty()) {
                    try {
                        val coverBytes = android.util.Base64.decode(thumbnailB64, android.util.Base64.DEFAULT)
                        _mediaThumbnail.value = coverBytes
                        pcMediaCover = coverBytes
                    } catch (e: Exception) {
                        _mediaThumbnail.value = null
                        pcMediaCover = null
                    }
                } else {
                    _mediaThumbnail.value = null
                    pcMediaCover = null
                }
                if (pcMediaNotifShown) updatePcMediaNotification()
            }
            "install_apk" -> {
                // 电脑端发送APK安装命令，手机自动安装
                val path = data["path"]?.jsonPrimitive?.contentOrNull ?: ""
                if (path.isNotEmpty()) {
                    autoInstallApk(path)
                }
            }
            "notification_action" -> {
                // 执行通知功能按钮（通过PendingIntent发送）
                val pkg = data["package"]?.jsonPrimitive?.contentOrNull ?: return
                val actionTitle = data["action_title"]?.jsonPrimitive?.contentOrNull ?: ""
                // 快捷回复：电脑端把输入的文字带过来（reply_text）
                val replyText = data["reply_text"]?.jsonPrimitive?.contentOrNull
                // 查找缓存的通知actions，找到匹配的PendingIntent并send
                val notif = _notifications.replayCache.findLast {
                    it.packageName == pkg && it.actions.any { a -> a.title == actionTitle }
                }
                val foundAction = notif?.actions?.find { it.title == actionTitle }
                if (foundAction?.actionIntent != null) {
                    try {
                        val ris = foundAction.remoteInputs
                        if (!replyText.isNullOrEmpty() && !ris.isNullOrEmpty()) {
                            // 快捷回复必须把文本塞进 RemoteInput 再 send，否则对方收到的是空回复。
                            // 用 RemoteInput.addResultsToIntent 构造结果 Intent，再随 PendingIntent 发出。
                            val fillIn = Intent()
                            val bundle = android.os.Bundle()
                            for (ri in ris) {
                                bundle.putCharSequence(ri.resultKey, replyText)
                            }
                            android.app.RemoteInput.addResultsToIntent(ris, fillIn, bundle)
                            foundAction.actionIntent.send(context, 0, fillIn)
                            LogUtil.connI("通知快捷回复已发送: pkg=$pkg action=$actionTitle 文本长度=${replyText.length}")
                        } else {
                            foundAction.actionIntent.send()
                            Log.i(TAG, "通知快捷操作已执行: pkg=$pkg action=$actionTitle")
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "notification action send failed", e)
                        LogUtil.connE("通知快捷操作失败: pkg=$pkg action=$actionTitle", e)
                        // 回退：打开应用
                        val launchIntent = context?.packageManager?.getLaunchIntentForPackage(pkg)
                        if (launchIntent != null) {
                            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context?.startActivity(launchIntent)
                        }
                    }
                } else {
                    Log.w(TAG, "未找到通知快捷操作: pkg=$pkg action=$actionTitle, cache size=${_notifications.replayCache.size}")
                    // 回退到打开应用
                    val launchIntent = context?.packageManager?.getLaunchIntentForPackage(pkg)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context?.startActivity(launchIntent)
                    }
                }
            }
            "file_accept" -> {
                // PC 确认接收文件，触发待发送文件实际上传
                val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
                val resolvedName = data["resolved_name"]?.jsonPrimitive?.contentOrNull ?: ""
                Log.i(TAG, "收到 file_accept: fileId=$fileId, resolvedName=$resolvedName")
                val pending = pendingSend
                if (pending != null && pending.fileId == fileId) {
                    // 记下发送源（文件路径或 content Uri）：上传完成发射 CompletedTransfer 时
                    // resumeInfo 只在续传场景非空，普通发送从这里补 —— 否则传输历史里
                    // 发送记录 localPath 恒为空，缩略图/长按重传全废（2026-10-05 修）
                    lastSendSource = pending.file?.absolutePath ?: pending.uri?.toString() ?: ""
                    pending.deferred.complete(true)
                } else {
                    Log.w(TAG, "file_accept: 没有匹配的 pendingSend (fileId=$fileId)")
                }
            }
            "file_reject" -> {
                // PC 拒绝接收文件（重名跳过等），取消待发送
                val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
                val reason = data["reason"]?.jsonPrimitive?.contentOrNull ?: ""
                Log.i(TAG, "收到 file_reject: fileId=$fileId, reason=$reason")
                val pending = pendingSend
                if (pending != null && pending.fileId == fileId) {
                    pending.deferred.complete(false)
                }
                _fileTransferProgress.value = null
            }
            "file_conflict" -> {
                // 电脑检测到文件冲突，请手机端弹窗询问用户如何处理 - 按S3要求
                val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
                val fileName = data["file_name"]?.jsonPrimitive?.contentOrNull ?: ""
                val fileSize = data["file_size"]?.jsonPrimitive?.longOrNull ?: 0L
                val existingFile = data["existing_file"]?.jsonPrimitive?.contentOrNull ?: ""
                Log.i(TAG, "收到文件冲突通知: fileId=$fileId, fileName=$fileName, existing=$existingFile")
                
                // S3: 同时显示通知和软件内弹窗（双重通知）
                showFileConflictNotification(fileId, fileName, fileSize, existingFile)
                
                // 在主线程显示对话框
                val ctx = context ?: run {
                    Log.w(TAG, "无上下文，无法显示冲突对话框")
                    return@handlePcMessage
                }
                val handler = android.os.Handler(Looper.getMainLooper())
                handler.post {
                    try {
                        val alertBuilder = androidx.appcompat.app.AlertDialog.Builder(ctx)
                        alertBuilder.setTitle("文件冲突")
                        alertBuilder.setMessage("接收目录已存在同名文件:\n$existingFile\n\n请选择处理方式:")
                        
                        // S3选项：覆盖原有文件、添加编号接收、取消接收
                        var choiceSelected = false
                        val choices = arrayOf("覆盖原有文件", "添加编号接收", "取消接收")
                        alertBuilder.setItems(choices) { _, which ->
                            when (which) {
                                0 -> { // 覆盖原有文件
                                    sendConflictResponse(fileId, "overwrite", "")
                                    choiceSelected = true
                                }
                                1 -> { // 添加编号接收
                                    // 自动添加编号后缀，如 a_1.txt
                                    val newFileName = generateNumberedFileName(fileName, existingFile)
                                    sendConflictResponse(fileId, "rename", newFileName)
                                    choiceSelected = true
                                }
                                2 -> { // 取消接收
                                    sendConflictResponse(fileId, "skip", "")
                                    choiceSelected = true
                                }
                            }
                            if (choiceSelected) {
                                cancelFileConflictNotification(fileId)
                            }
                        }
                        val dialog = alertBuilder.create()
                        // 设置取消按钮行为 - 取消则视为跳过
                        dialog.setOnCancelListener {
                            if (!choiceSelected) {
                                sendConflictResponse(fileId, "skip", "")
                                cancelFileConflictNotification(fileId)
                            }
                        }
                        dialog.show()
                    } catch (e: Exception) {
                        Log.e(TAG, "显示冲突对话框失败", e)
                        // 超时或错误时默认跳过
                        CoroutineScope(Dispatchers.IO).launch {
                            sendConflictResponse(fileId, "skip", "")
                            cancelFileConflictNotification(fileId)
                        }
                    }
                }
            }
            "transfer_control" -> {
                // PC 发来的传输控制（pause/resume/cancel）
                val ctrl = data["ctrl"]?.jsonPrimitive?.contentOrNull ?: ""
                val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
                Log.i(TAG, "收到 transfer_control: ctrl=$ctrl, fileId=$fileId")
                when (ctrl) {
                    "pause" -> {
                        cancelTransferStallWatchdog()   // 用户主动暂停，停掉自愈 watchdog
                        fileTransferCancel = true
                        transferPaused = true
                        try { currentConn?.disconnect() } catch (e: Exception) {}
                        _transferPausedFromPc.value = true
                    }
                    "resume" -> {
                        cancelTransferStallWatchdog()   // 对端主动恢复，停掉自愈 watchdog（防止 30s 后误杀新传输）
                        transferPaused = false
                        fileTransferCancel = false
                        // 断点续传：用 resumeInfo 中保存的信息和 offset 继续传输
                        val info = resumeInfo
                        if (info != null) {
                            Log.i(TAG, "transfer_control resume: 断点续传 offset=${info.resumeOffset}")
                            scope.launch {
                                when {
                                    info.file != null -> sendFileWifi(info.fileId, info.file, info.fileSize)
                                    info.uri != null -> sendFileWifiFromUri(info.fileId, info.uri, info.fileName, info.fileSize)
                                    else -> {
                                        // PC→手机方向：重新触发下载（会从 .progress 读取 offset）
                                        startReceiveFile(info.fileId, info.fileName, info.fileSize)
                                    }
                                }
                            }
                        } else {
                            Log.w(TAG, "transfer_control resume: 没有 resumeInfo，无法恢复")
                        }
                        _transferPausedFromPc.value = false
                    }
                    "cancel" -> {
                        cancelTransferStallWatchdog()   // 对端取消，停掉自愈 watchdog
                        fileTransferCancel = true
                        transferPaused = false
                        _transferPausedFromPc.value = false
                        try { currentConn?.disconnect() } catch (e: Exception) {}
                        sendJob?.cancel()
                        receiveJob?.cancel()
                        resumeInfo = null
                        pendingSend = null
                        _fileTransferProgress.value = null
                        cancelFileTransferNotification()
                        scope.launch { _transferCancelledFromPc.emit(fileId) }
                    }
                }
            }
        }
    }

    /**
     * 测试用户手填的公网地址是否可用。
     *
     * 地址完全由用户填写，本类**不做任何自动获取/自动改写**：只在必要时补上端口段
     * （用户那侧是「本地端口代理」，`<隧道地址>/<端口>/<路径>` 才会转发到本机该端口；
     * 若用户已经填了以该端口结尾的完整地址，则原样使用）。
     */
    private suspend fun testPawConnection(): Boolean {
        lastConnectFailReason = null
        if (pawUrl.isBlank()) {
            lastConnectFailReason = "未填写公网地址"
            return false
        }
        val code = probePawStatus(pawBaseWithPort())
        return when (code) {
            200 -> true
            403 -> {
                lastConnectFailReason = "令牌不匹配（HTTP 403）—— 手机与电脑端 token 要一致"
                false
            }
            // 反代会把 403 改写成 404，所以 404 既可能是地址错、也可能是 token 不一致
            404 -> {
                lastConnectFailReason = "地址或令牌不对（HTTP 404）—— 地址可能填错/已失效，或 token 不一致"
                false
            }
            -1 -> {
                lastConnectFailReason = "连不上（网络不通或地址不对）"
                false
            }
            else -> {
                lastConnectFailReason = "电脑端返回 HTTP $code"
                false
            }
        }
    }

    /**
     * 探测一次隧道 `/api/status`，返回：
     *   200 = 真的打到了电脑端服务；403 = 路由对但令牌不对；404 = 路由/地址不对；-1 = 连不上。
     *
     * 两个坑必须处理（实测于用户那侧的「本地端口代理」）：
     *  1) 它会把后端的 403 改写成 404，所以"令牌不对"看起来也像 404；
     *  2) 路径不对时它返回 **200 + 一个 HTML「无法访问」页**，纯看状态码会被当成成功。
     * 所以 200 必须再确认响应体是真正的 API JSON，否则按"路由不对"处理。
     */
    private fun probePawStatus(base: String): Int {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL("$base/api/status").openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", "Bearer $secretToken")
            // 必须带 X-Channel：桌面端用它与「adb reverse 的 127.0.0.1」区分隧道请求
            // （两者 remote_addr 都是 127.0.0.1，桌面端有 adb 设备时会误判成 USB 通道）
            conn.setRequestProperty("X-Channel", "cloudflare")
            conn.readTimeout = 5000
            conn.connectTimeout = 5000
            val code = conn.responseCode
            if (code != 200) {
                code
            } else {
                val body = try {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } catch (_: Exception) { "" }
                if (body.contains("\"status\"")) 200 else 404   // 200 但不是真服务 → 当作走错路由
            }
        } catch (e: Exception) {
            Log.e(TAG, "PAW probe failed ($base): ${e.message}", e)
            -1
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun channelName(c: ChannelType): String = when (c) {
        ChannelType.WIFI -> "WiFi 直连"
        ChannelType.PAW -> "Cloudflare 隧道"
        ChannelType.ADB -> "adb通道"
        ChannelType.NONE -> "无"
    }

    // ───────────── 电脑指令回执（2026-10-25，#20 控制面板"点了没反应"的解药）─────────────
    /**
     * 当前正在执行的电脑指令的请求 id（由电脑端随指令下发 `req_id`）。
     * 电脑端用它把回执和"最近一次点击"对上（3 秒收不到回执就显示"无响应"）。
     * 指令是**串行**分发的（都从 /api/poll 的同一协程里来），所以单字段足够。
     */
    @Volatile
    private var currentPcReqId: Int = -1

    /**
     * 把一条电脑指令的执行结果回执给电脑（#20）。
     *
     * **只走一条**已有上行路径：捎在 `action=phone_status` 的 `cmd_result` 字段里。
     * 为什么不再另发一条独立 `action=cmd_result`（2026-10-25 二次简化，media-panel 预审指出）：
     *   · 电脑端 `/api/cmd` 目前**没有** `cmd_result` 分支，独立消息会落到末尾 200、无人消费；
     *   · 控制面板早已连着 `phone_status_received`，piggyback 立刻生效，还省一半 HTTP 请求。
     * 若将来 bg-panel 在 connection_manager 里加了 `cmd_result_received` 信号 + 分支，
     * 只要在下面再补一条独立消息即可（结构就是 `{id,cmd,ok,msg}`）。
     *
     * @param reqId 请求 id。默认取当前指令的 id；异步重试路径要**显式传入进入时的快照**，
     *              否则期间若有新指令进来，id 会被覆盖 → PC 端把回执配到别的按钮上。
     */
    private fun reportCmdResult(cmd: String, ok: Boolean, msg: String = "",
                                reqId: Int = currentPcReqId) {
        val id = reqId
        LogUtil.connI("[cmd_result] cmd=$cmd id=$id ok=$ok" + if (msg.isEmpty()) "" else " msg=$msg")
        val piggyback = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "phone_status")
                putJsonObject("cmd_result") {
                    put("id", id)
                    put("cmd", cmd)
                    put("ok", ok)
                    if (msg.isNotEmpty()) put("msg", msg)
                    put("ts", System.currentTimeMillis())
                }
            }
        }
        scope.launch { sendRaw(piggyback.toString()) }
    }

    /**
     * 执行一条「只有无障碍服务能做」的指令，并把结果回执给电脑。
     * 无障碍没连接时不再静默吞掉 —— 这是控制面板"点了没反应"的第一大来源。
     */
    private fun runAccessibilityCmd(
        cmd: String,
        action: (PhoneHubAccessibilityService) -> Unit
    ) {
        val acc = PhoneHubAccessibilityService.instance
        if (acc == null) {
            LogUtil.connW("$cmd 失败：无障碍服务未连接")
            reportCmdResult(cmd, false, "无障碍服务未开启（手机设置→无障碍→PhoneHub）")
            return
        }
        try {
            action(acc)
            reportCmdResult(cmd, true)
        } catch (e: Throwable) {
            LogUtil.connW("$cmd 异常: ${e.javaClass.simpleName}: ${e.message}")
            reportCmdResult(cmd, false, e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 「去授予通知使用权」的节流（Round2 #3 配合，2026-10-26）。
     *
     * 用户报「点刷新闪一堆不知名窗口」：PC 侧已做 3 秒冷却 + 按钮禁用，
     * 手机端这里再兜一道 2 秒节流 —— 同一条指令被连点/重试时只 `startActivity` 一次。
     * 本分支**没有任何 onResume 自动重放**逻辑，只在收到指令时跳一次。
     */
    private const val NOTIF_PERMISSION_COOLDOWN_MS = 2000L
    @Volatile
    private var lastNotifPermissionAt = 0L

    /** 只弹一次输入法提示（8 秒冷却），避免电脑连续打字时手机被 Toast 刷屏。 */
    @Volatile
    private var lastImeHintAt = 0L
    private fun hintImeOnce(ctx: Context, msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastImeHintAt < 8000) return
        lastImeHintAt = now
        try {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        } catch (_: Throwable) {
        }
    }

    /** 走 PhoneHub 输入法提交（特殊键/普通字符/整段文本）。返回 false = 输入法没绑定输入框。 */
    private fun tryCommitViaIme(key: String): Boolean {
        val k = key.lowercase()
        val fNum = if (k.length == 2 && k[0] == 'f') k.substring(1).toIntOrNull() else null
        return when {
            fNum != null && fNum in 1..12 -> PhoneHubIME.commitFunctionKey(fNum)
            PhoneHubIME.commitKey(key) -> true
            PhoneHubIME.commitText(key) -> true
            else -> false
        }
    }

    /** 旧的无障碍兜底（只对原生 EditText 有效；微信 X5 WebView 等自绘框无效）。 */
    private fun legacyKeyFallback(key: String, data: JsonObject) {
        val mods = data["mods"]?.jsonArray?.map { it.jsonPrimitive.contentOrNull ?: "" } ?: emptyList()
        PhoneHubAccessibilityService.instance?.performKeyInput(key, mods)
    }

    /**
     * 电脑键盘输入（#19 的核心）：**一律优先走自研 PhoneHub 输入法**，无论哪条投屏链路。
     *
     * 顺序：
     *   ① 输入法已绑定当前输入框 → 直接 commitText（全场景通用，含微信/浏览器）；
     *   ② 没绑定 → 幂等把 PhoneHubIME 设为默认输入法（需装机后 `pm grant WRITE_SECURE_SETTINGS`）：
     *        · 切成功/本来就是 → 等 150ms 让 InputConnection 重绑 → 重试 commitText；
     *        · 没权限 → 弹一次系统输入法选择器 + Toast 提示，并**回执 ok=false**（电脑端能看到原因）；
     *   ③ 仍不行 → 回落无障碍 SET_TEXT（原生输入框还能用），并把失败原因回执给电脑。
     * 全程不静默：每种结局都写日志 + 回执。
     */
    private fun handleKeyInputFromPc(key: String, data: JsonObject) {
        // 异步重试路径要用"进入时"的 req_id 快照：期间若有新指令进来，
        // 共享字段 currentPcReqId 会被覆盖 → 回执会配到别的按钮上（media-panel 预审 P3-2）。
        val reqId = currentPcReqId
        // ① 输入法已绑定：直接提交
        if (tryCommitViaIme(key)) {
            reportCmdResult("key", true, "ime", reqId)
            return
        }
        val ctx = context
        if (ctx == null) {
            legacyKeyFallback(key, data)
            reportCmdResult("key", false, "context 为空，已回落无障碍", reqId)
            return
        }
        when (PhoneHubIME.ensureDefault(ctx)) {
            PhoneHubIME.Companion.EnsureResult.ALREADY -> {
                // ★ Round2 #5（2026-10-26）：已经是默认输入法但**当前没绑定输入框**时，
                //   以前第一拍就判失败。但用户实测"等 0.4s 再发一次就成功" →
                //   说明只是 InputConnection 重绑慢，不是真的不可用。
                //   现在：① 先请求系统重新绑定（requestShowSelf 会触发 onStartInput）
                //        ② 再走指数退避重试（150/300/600ms，总预算 ~1.05s）
                //        ③ 全部失败才回落无障碍 + 报错，并在 msg 里写清尝试次数与耗时。
                PhoneHubIME.tryRequestRebind()
                retryCommitViaImeAsync(
                    key, data, reqId, reason = "ime_default_not_bound",
                    firstDelayMs = 150L, maxRetries = 3
                )
            }
            PhoneHubIME.Companion.EnsureResult.SWITCHED -> {
                // 刚切过去：系统要重新绑定 IME，通常 150ms 起步、抖动时更久 → 同样走退避重试
                retryCommitViaImeAsync(
                    key, data, reqId, reason = "ime_switched",
                    firstDelayMs = 150L, maxRetries = 3
                )
            }
            PhoneHubIME.Companion.EnsureResult.NO_PERMISSION -> {
                hintImeOnce(ctx, "电脑键盘需要「PhoneHub 输入法」：请在弹出的列表里选它")
                PhoneHubIME.showPicker(ctx)
                legacyKeyFallback(key, data)
                // 2026-10-26（bg-panel P3 R6）：不再写死"已弹选择器" ——
                // showInputMethodPicker() 在 Service 上下文/无前台焦点时可能返回 true 但**什么都没弹**，
                // 写死会让用户以为是自己没看见。改成"已请求 + 手动兜底路径"。
                reportCmdResult(
                    "key", false,
                    "no_permission：未授予 WRITE_SECURE_SETTINGS，已请求弹出选择器；" +
                        "若没看到请到 设置 → 系统和更新 → 语言和输入法 里把「PhoneHub 输入法」设为默认"
                )
            }
            PhoneHubIME.Companion.EnsureResult.FAILED -> {
                hintImeOnce(ctx, "切换「PhoneHub 输入法」失败，请在系统设置里手动选择")
                legacyKeyFallback(key, data)
                reportCmdResult("key", false, "switch_failed：写默认输入法失败（个别 ROM 加固），已弹提示", reqId)
            }
        }
    }

    /**
     * ★ Round2 #5（2026-10-26）：**指数退避**重试 `commitText`。
     *
     * 为什么需要：切输入法后 `InputConnection` 重绑不是瞬时的（用户实测 0.4s 后重发就成功）：
     *   · 第 1 次等 150ms（覆盖常见机型）
     *   · 第 2 次再等 300ms（累计 450ms，覆盖用户实测的 0.4s）
     *   · 第 3 次再等 600ms（累计 1050ms，覆盖慢机/冷启动）
     * 总预算 ≈1.05s，仍在电脑端 3 秒"无响应"阈值内。全部失败才回落无障碍 + 报错。
     *
     * @param reason 进回执，便于区分"刚切过去"与"已是默认但没绑定"两种成因。
     */
    private fun retryCommitViaImeAsync(
        key: String,
        data: JsonObject,
        reqId: Int,
        reason: String,
        firstDelayMs: Long,
        maxRetries: Int
    ) {
        scope.launch {
            var waitedMs = 0L
            var delayMs = firstDelayMs
            var attempt = 0
            while (attempt < maxRetries) {
                delay(delayMs)
                waitedMs += delayMs
                attempt++
                // 每一拍都顺手再请求一次重绑（幂等；某些 ROM 第一次 requestShowSelf 会被丢弃）
                if (attempt > 1) PhoneHubIME.tryRequestRebind()
                if (tryCommitViaIme(key)) {
                    Log.i("PhoneHubInput", "commit 成功: reason=$reason 第${attempt}次重试 累计${waitedMs}ms")
                    reportCmdResult(
                        "key", true,
                        "$reason：第${attempt}次重试成功（累计 ${waitedMs}ms）",
                        reqId
                    )
                    return@launch
                }
                delayMs *= 2   // 150 → 300 → 600
            }
            legacyKeyFallback(key, data)
            Log.w("PhoneHubInput", "commit 失败: reason=$reason 尝试${attempt}次 累计${waitedMs}ms")
            reportCmdResult(
                "key", false,
                "$reason：已重试 ${attempt} 次 / 共 ${waitedMs}ms 仍未绑定输入框" +
                    "（先在手机上点一下输入框，或确认「PhoneHub 输入法」是当前输入法）",
                reqId
            )
        }
    }

    private fun handleCommand(cmd: String, data: JsonObject) {
        // 电脑端随指令下发的请求 id（控制面板「3 秒无回执」关联用；老版本电脑端不带 → -1）
        currentPcReqId = data["req_id"]?.jsonPrimitive?.intOrNull ?: -1
        when (cmd) {
            "media_play_pause", "media_prev", "media_next",
            "vol_up", "vol_down", "vol_mute" -> {
                val ok = sendMediaKey(cmd)
                reportCmdResult(
                    cmd, ok,
                    if (ok) "" else "手机没有可控制的媒体会话/音量通道（媒体键需要手机正在播放）"
                )
            }
            "set_volume" -> {
                val vol = data["volume"]?.jsonPrimitive?.intOrNull
                if (vol == null) {
                    reportCmdResult("set_volume", false, "缺少 volume 参数")
                } else {
                    val ok = setVolume(vol)
                    reportCmdResult("set_volume", ok, if (ok) "" else "设置媒体音量失败（AudioManager 拒绝）")
                }
            }
            "back" -> runAccessibilityCmd("back") { it.performBack() }
            "home" -> runAccessibilityCmd("home") { it.performHome() }
            "recents" -> runAccessibilityCmd("recents") { it.performRecents() }
            "cancel_notification" -> {
                // 电脑端右键菜单「在手机上删除」：功能10。
                // ⚠️ 这个分支**必须放在 handleCommand 里**（电脑端 send_command
                // 发的是 action="cmd"，由 handlePcMessage 转到这里）。
                // 我上一版误放在 handlePcMessage 的另一套 when(cmd) 里 ——
                // Kotlin 照样编译通过，但运行时永远走不到，表现为"点了没反应"。
                val key = data["key"]?.jsonPrimitive?.contentOrNull ?: ""
                val pkg = data["pkg"]?.jsonPrimitive?.contentOrNull ?: ""
                val tag = data["tag"]?.jsonPrimitive?.contentOrNull ?: ""
                val id = data["id"]?.jsonPrimitive?.intOrNull ?: 0
                LogUtil.connI("cancel_notification: pkg=$pkg key=$key id=$id")
                if (key.isNotEmpty()) {
                    NotificationListener.instance?.cancelNotificationByKey(key)
                } else if (pkg.isNotEmpty()) {
                    NotificationListener.instance?.cancelNotificationByKey("$pkg|$tag|$id")
                }
            }
            "open_notification" -> {
                // 电脑端单击通知卡片：语义与手机上下拉点通知一致 ——
                // **优先展开通知**（走 contentIntent 跳到对应页面），无则退回打开应用。
                val pkg = data["pkg"]?.jsonPrimitive?.contentOrNull ?: ""
                val key = data["key"]?.jsonPrimitive?.contentOrNull ?: ""
                LogUtil.connI("open_notification: pkg=$pkg key=$key")
                NotificationListener.instance?.openNotification(pkg, key)
                reportCmdResult(
                    "open_notification",
                    NotificationListener.instance != null,
                    if (NotificationListener.instance != null) "" else "通知使用权未开启"
                )
            }
            "get_now_playing" -> {
                // 电脑端控制面板打开时主动要一次（不等被动上报）——
                // 手机只在曲目/播放态变化时上报，可能几十秒都没有新消息。
                MediaWatcher.reportNow(force = true)
                reportCmdResult("get_now_playing", true)
            }
            "get_active_notifications" -> {
                // 电脑端「刷新」按钮：主动拉手机当前所有活动通知。
                // ⚠️ 2026-10-25 改（#20）：**无权限时不再自作主张跳到系统设置页** ——
                //    以前用户点"刷新"会被弹到设置页，看着像"面板把我踢走了"。
                //    现在回执 ok=false + 原因，由用户自己点「去授予」时才跳转。
                LogUtil.connI("get_active_notifications")
                val enabled = isNotificationListenerEnabled()
                if (enabled) {
                    NotificationListener.instance?.reportAllActiveNotifications()
                    reportCmdResult("get_active_notifications", true)
                } else {
                    LogUtil.connW("通知监听权限未开启，回执 no_notif_access（不再自动跳设置页）")
                    reportCmdResult("get_active_notifications", false, "no_notif_access：手机未授予通知使用权")
                }
            }
            "request_notif_permission" -> {
                // 电脑端「去授予」明确要求 → 跳转系统授权页（用户要求：直接跳过去）
                // ★ Round2 #3 配合（2026-10-26，bg-panel 反馈"闪一堆不知名窗口"）：
                //   PC 侧已做 3 秒冷却，手机端这里再加一道**2 秒节流**做双保险 ——
                //   同一条指令被连点/重试时只 startActivity 一次，避免反复弹系统设置页。
                //   （本分支没有任何"onResume 自动重放"逻辑：只在收到指令时跳一次。）
                val now = System.currentTimeMillis()
                val ctx = context
                if (ctx == null) {
                    reportCmdResult("request_notif_permission", false, "context 为空")
                } else if (now - lastNotifPermissionAt < NOTIF_PERMISSION_COOLDOWN_MS) {
                    val age = now - lastNotifPermissionAt
                    LogUtil.connI("request_notif_permission 已节流（${age}ms 内刚跳过），不重复弹设置页")
                    reportCmdResult(
                        "request_notif_permission", true,
                        "已跳过：${age}ms 前刚跳转过通知设置页（2 秒内不重复弹，避免「闪窗口」）"
                    )
                } else {
                    lastNotifPermissionAt = now
                    openNotificationSettings(ctx)
                    reportCmdResult("request_notif_permission", true, "已跳转手机的通知使用权设置页")
                }
            }
            "open_notifications_panel" -> runAccessibilityCmd("open_notifications_panel") {
                it.openNotifications()
            }
            "control_center" -> runAccessibilityCmd("control_center") {
                it.openQuickSettings()
            }
            "lock" -> runAccessibilityCmd("lock") { it.performGlobalLock() }
            "wake" -> runAccessibilityCmd("wake") { it.performWake() }
            "ime_switch" -> {
                // ★ Round2 #4（2026-10-26）：语义从「幂等切到 PhoneHubIME」改成**两态切换**。
                //   当前是 PhoneHubIME → 切回「切过来之前」的输入法（prefs 里记着）；
                //   当前不是           → 记住当前默认，再切到 PhoneHubIME。
                //   回执带 `to="phonehub"|"prev"` 和 `prev="<id>"`，电脑端据此把按钮文字改成
                //   「切换回原有输入法」/「切换到 PhoneHub 输入法」。
                //   失败仍不崩：no_permission / no_prev_ime / switch_failed 都给结构化原因 + 弹选择器。
                val ctx = context
                if (ctx == null) {
                    reportCmdResult("ime_switch", false, "context 为空")
                } else {
                    val r = PhoneHubIME.toggleDefault(ctx)
                    val prevPart = r.prev?.let { ";prev=$it" } ?: ""
                    when (r.error) {
                        null -> reportCmdResult(
                            "ime_switch", true,
                            "to=${r.to}$prevPart" +
                                if (r.to == "prev") "（已切回原有输入法）" else "（已切到 PhoneHub 输入法）"
                        )
                        "no_prev_ime" -> {
                            // 没有历史记录：不弹选择器（用户点一下"切换输入法"按钮再点一次即可），
                            // 但要给一句人话，否则 PC 只能显示一个错误码。
                            reportCmdResult(
                                "ime_switch", false,
                                "no_prev_ime：没有记录到切换前的输入法。请先在手机设置里选一次别的输入法，" +
                                    "再点一次本按钮（之后就能来回切了）$prevPart"
                            )
                        }
                        "no_permission" -> {
                            hintImeOnce(ctx, "请在列表里选择「PhoneHub 输入法」")
                            PhoneHubIME.showPicker(ctx)
                            reportCmdResult(
                                "ime_switch", false,
                                "no_permission：未授予 WRITE_SECURE_SETTINGS，已请求弹出选择器；" +
                                    "若没看到请到 设置 → 系统和更新 → 语言和输入法 里手动设置" +
                                    "（to=${r.to}$prevPart）"
                            )
                        }
                        else -> {
                            PhoneHubIME.showPicker(ctx)
                            reportCmdResult(
                                "ime_switch", false,
                                "${r.error}：写默认输入法失败（个别 ROM 加固），已请求弹出选择器；" +
                                    "若没看到请到 设置 → 系统和更新 → 语言和输入法 里手动选择" +
                                    "（to=${r.to}$prevPart）"
                            )
                        }
                    }
                }
            }
            "screenshot" -> {
                // 无投影时 triggerScreenshot 会在手机上拉起 ScreenshotActivity（用户会看到授权页），
                // 这里如实回执，避免"点了截图手机没反应"的错觉。
                val hasProj = getCachedMediaProjection() != null
                triggerScreenshot()
                reportCmdResult(
                    "screenshot", true,
                    if (hasProj) "" else "手机没有投屏授权，已弹出截图授权页（请在手机上确认）"
                )
            }
            "get_volume" -> {
                sendCurrentVolume()
                reportCmdResult("get_volume", true)
            }
            "key" -> {
                val key = data["key"]?.jsonPrimitive?.contentOrNull
                if (key == null) {
                    reportCmdResult("key", false, "缺少 key 参数")
                } else {
                    // #19：一律优先自研 PhoneHub 输入法（含自动切默认输入法 + 失败回执）
                    handleKeyInputFromPc(key, data)
                }
            }
            "camera_start" -> {
                // S8a: 请求开始摄像头推流（手机自动开始推送画面给电脑）
                _cameraPushCommand.tryEmit(CameraPushCommand("start"))
            }
            "camera_stop" -> {
                // S8a: 请求停止摄像头推流
                _cameraPushCommand.tryEmit(CameraPushCommand("stop"))
            }
            "mirror_start" -> {
                // S5: 电脑端请求开始手机投屏 — 手机自动进入权限授予界面并开始投屏
                // 电脑端会带上自己的投屏地址（mirror_ip / mirror_port）
                _mirrorCommand.tryEmit(MirrorCommand(
                    "start",
                    data["mirror_ip"]?.jsonPrimitive?.contentOrNull,
                    data["mirror_port"]?.jsonPrimitive?.intOrNull,
                    // 2026-10-23：电脑端两个下拉（投屏方式 / 音频质量）随命令下发，
                    // 手机端收到后先写进 prefs，再按新档位启动投屏。
                    data["mode"]?.jsonPrimitive?.intOrNull,
                    data["audio"]?.jsonPrimitive?.intOrNull
                ))
            }
            "mirror_set_video" -> {
                // 2026-10-24（两级回退）：adb/scrcpy 连不上时，电脑端发这个让手机
                // **恢复画面采集**，退回最开始那套自研投屏（VirtualDisplay → 硬编/JPEG → /upload）。
                // 只写 prefs；如果服务在跑，再发 restart 让它重建虚拟屏。
                val on = (data["on"]?.jsonPrimitive?.intOrNull ?: 0) == 1
                try {
                    context?.let { PhoneHubMirrorService.setCaptureVideo(it, on) }
                    android.util.Log.i("PhoneHubMirror", "[投屏] 画面采集(自研回退) = " + on)
                } catch (_: Exception) {
                }
                // 不管服务是否在跑都发 restart：MainActivity 那边会按真实状态决定
                // "重启服务"还是"直接开始"，这样切换画面采集一定能生效。
                try {
                    _mirrorCommand.tryEmit(MirrorCommand("restart"))
                } catch (_: Exception) {
                }
            }
            "mirror_stop" -> {
                // S5: 电脑端请求停止手机投屏
                _mirrorCommand.tryEmit(MirrorCommand("stop"))
            }
            "screen_click" -> {
                val x = data["x"]?.jsonPrimitive?.floatOrNull ?: return
                val y = data["y"]?.jsonPrimitive?.floatOrNull ?: return
                val op = data["op"]?.jsonPrimitive?.contentOrNull ?: "click"
                val offx = data["offx"]?.jsonPrimitive?.intOrNull ?: 0
                val offy = data["offy"]?.jsonPrimitive?.intOrNull ?: 0
                performScreenTouch(x, y, op, offx = offx, offy = offy)
            }
            "screen_swipe2" -> {
                val x1 = data["x1"]?.jsonPrimitive?.floatOrNull ?: return
                val y1 = data["y1"]?.jsonPrimitive?.floatOrNull ?: return
                val x2 = data["x2"]?.jsonPrimitive?.floatOrNull ?: return
                val y2 = data["y2"]?.jsonPrimitive?.floatOrNull ?: return
                val ms = data["ms"]?.jsonPrimitive?.intOrNull ?: 400
                val offx = data["offx"]?.jsonPrimitive?.intOrNull ?: 0
                val offy = data["offy"]?.jsonPrimitive?.intOrNull ?: 0
                performScreenTouch(x1, y1, "swipe2", x2, y2, ms, offx, offy)
            }
            "open_app" -> {
                val pkg = data["package"]?.jsonPrimitive?.contentOrNull ?: ""
                if (pkg.isEmpty()) {
                    Log.w(TAG, "open_app: 缺少 package 参数，忽略")
                    reportCmdResult("open_app", false, "缺少 package 参数")
                    context?.let {
                        Toast.makeText(it, "电脑端未告知要打开哪个应用", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    val launchIntent = context?.packageManager?.getLaunchIntentForPackage(pkg)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context?.startActivity(launchIntent)
                        reportCmdResult("open_app", true, pkg)
                    } else {
                        Log.w(TAG, "open_app: 手机上找不到应用 $pkg")
                        reportCmdResult("open_app", false, "手机上找不到应用：$pkg")
                        context?.let {
                            Toast.makeText(it, "手机上没有找到应用：$pkg", Toast.LENGTH_LONG).show()
                        }
                    }
                }
                // 桌面通知页的「打开应用并投屏」：先跳转，再（必要时）改成音视频，最后才开始投屏
                val wantMirror = data["mirror"]?.jsonPrimitive?.booleanOrNull ?: false
                if (wantMirror) {
                    val ctx = context
                    if (ctx != null) {
                        // 仅当当前是「仅音频」时才改成音视频：仅画面 / 已经是音视频都保持原样
                        val currentMode = PhoneHubMirrorService.getMirrorMode(ctx)
                        if (currentMode == PhoneHubMirrorService.MODE_AUDIO_ONLY) {
                            PhoneHubMirrorService.setMirrorMode(ctx, PhoneHubMirrorService.MODE_BOTH)
                            Log.i(TAG, "通知点击打开应用并投屏：仅音频 → 自动切为音视频")
                        } else {
                            Log.i(TAG, "通知点击打开应用并投屏：保持当前模式 mode=$currentMode")
                        }
                    }
                    // 稍等一下再起投屏：让目标 App 先切到前台，避免录到的是本应用/桌面
                    scope.launch {
                        delay(700)
                        _mirrorCommand.tryEmit(MirrorCommand("start"))
                    }
                }
            }
            "notification_delete" -> {
                // save.md 功能10：电脑端可删除手机上的通知
                val key = data["key"]?.jsonPrimitive?.contentOrNull ?: ""
                if (key.isNotEmpty()) {
                    try {
                        NotificationListener.instance?.cancelNotification(key)
                    } catch (e: Exception) {
                        Log.e(TAG, "cancelNotification failed", e)
                    }
                } else {
                    // 兼容：无 key 时取消所有通知
                    try {
                        NotificationListener.instance?.cancelAllNotifications()
                    } catch (e: Exception) {
                        Log.e(TAG, "cancelAllNotifications failed", e)
                    }
                }
            }
            "never_sleep" -> {
                val enabled = data["enabled"]?.jsonPrimitive?.booleanOrNull ?: false
                if (enabled) {
                    @Suppress("DEPRECATION")
                    context?.let {
                        val pm = it.getSystemService(Context.POWER_SERVICE) as? PowerManager
                        // 成员变量持有：重复指令先释放旧锁再获取，避免 WakeLock 无限叠加
                        try {
                            pendingWakeLock?.let { if (it.isHeld) it.release() }
                        } catch (_: Exception) {}
                        val lock = pm?.newWakeLock(
                            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                            "PhoneHub::NeverSleep"
                        )
                        // 屏幕常亮带超时（30 分钟），防止一次性指令导致屏幕永久无法熄灭
                        lock?.acquire(30 * 60 * 1000L)
                        pendingWakeLock = lock
                    }
                } else {
                    try {
                        pendingWakeLock?.let { if (it.isHeld) it.release() }
                    } catch (_: Exception) {}
                    pendingWakeLock = null
                }
            }
            // 2026-10-26（bg-panel P3 R5）：未知指令不再静默丢弃。
            // 以前没有 else → PC 点了一条手机端没实现的命令只能干等 3 秒超时显示"无响应"，
            // 分不清"没收到"还是"收到了但不认识"。现在立刻回执 unknown_command。
            else -> reportCmdResult(cmd, false, "unknown_command（手机端没有这条指令）")
        }
    }

    // ============================== S8b: 电脑摄像头控制（手机→PC） ==============================

    /**
     * S8b: 请求开始电脑摄像头推流（手机主动请求，将启动PC摄像头并推送画面到手机）
     */
    fun startPcCameraPush() {
        // 发射本地事件，供UI或其他组件监听
        _pcCameraPushCommand.tryEmit(PcCameraPushCommand("start"))
        // 通过HTTP向PC发送命令
        sendPcCameraCommand("start")
    }

    /**
     * S8b: 停止电脑摄像头推流
     */
    fun stopPcCameraPush() {
        // 发射本地事件，供UI或其他组件监听
        _pcCameraPushCommand.tryEmit(PcCameraPushCommand("stop"))
        // 通过HTTP向PC发送命令
        sendPcCameraCommand("stop")
    }

    /**
     * S8b: 获取电脑摄像头当前推流状态（通过订阅pcCameraPushCommand流）
     */
    // ============================== Task 12: 文字接收通知 ==============================

    /**
     * 检查应用是否在前台
     */
    private fun isAppInForeground(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val runningAppProcesses = am?.runningAppProcesses ?: return false
            val packageName = ctx.packageName
            // runningAppProcesses 在 Android 5.0+ 仅返回自己的进程，但足以判断前台状态
            runningAppProcesses.any {
                it.processName == packageName &&
                it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 发送系统通知提示用户收到文字（应用不在前台时调用）
     * 点击通知打开 MainActivity
     */
    private fun showTextReceivedNotification(ctx: Context, filename: String, txt: String) {
        try {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // 创建通知渠道
            val channel = NotificationChannel(
                "phonehub_text",
                "文字消息",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "接收电脑端发送的文字消息"
            }
            mgr.createNotificationChannel(channel)
            // 点击通知打开 MainActivity，并通过 extra 标记触发显示最近一次收到的文字
            val intent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("show_text_dialog", true)
            }
            val pi = PendingIntent.getActivity(
                ctx, System.currentTimeMillis().toInt(), intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            // 复制按钮
            val copyIntent = Intent(ctx, TextNotificationReceiver::class.java).apply {
                action = TextNotificationReceiver.ACTION_COPY
                putExtra(TextNotificationReceiver.EXTRA_TEXT, txt)
            }
            val copyPi = PendingIntent.getBroadcast(
                ctx, System.currentTimeMillis().toInt() + 1, copyIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            // 保存按钮
            val saveIntent = Intent(ctx, TextNotificationReceiver::class.java).apply {
                action = TextNotificationReceiver.ACTION_SAVE
                putExtra(TextNotificationReceiver.EXTRA_TEXT, txt)
            }
            val savePi = PendingIntent.getBroadcast(
                ctx, System.currentTimeMillis().toInt() + 2, saveIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            // 通知内容截断预览
            val preview = if (txt.length > 100) txt.substring(0, 100) + "..." else txt
            val title = if (filename.isNotEmpty()) "收到文字: $filename" else "收到文字"
            val notification = NotificationCompat.Builder(ctx, "phonehub_text")
                .setContentTitle(title)
                .setContentText(preview)
                .setStyle(NotificationCompat.BigTextStyle().bigText(txt))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .addAction(android.R.drawable.ic_menu_send, "复制", copyPi)
                .addAction(android.R.drawable.ic_menu_save, "保存", savePi)
                .build()
            mgr.notify(System.currentTimeMillis().toInt(), notification)
        } catch (e: Exception) {
            Log.e(TAG, "显示文字接收通知失败", e)
        }
    }

    // ============================== Task: 文件接收通知（PC→手机） ==============================

    private const val FILE_TRANSFER_CHANNEL_ID = "phonehub_file_transfer"
    private const val FILE_TRANSFER_NOTIF_ID = 88881
    private const val FILE_CONFLICT_NOTIF_ID = 88882
    private const val PC_MEDIA_NOTIF_ID = 88890  // 电脑声音媒体通知 ID

    // 暂存待下载的文件信息（用户点击"开始下载"后用于触发下载）
    data class PendingFileTransfer(
        val fileId: String,
        val fileName: String,
        val fileSize: Long
    )
    @Volatile
    private var pendingFileTransfer: PendingFileTransfer? = null

    // 通知进度更新节流（避免高频更新通知导致卡顿）
    @Volatile
    private var lastNotifUpdateMs: Long = 0L

    /**
     * 显示文件接收通知（不自动下载，等待用户点击"开始下载"）
     * - 通知为 ongoing，切换到其他应用时持续显示
     * - 通知主体点击 → 打开 MainActivity 并跳到文件传输页
     * - 通知"开始下载"按钮 → 触发 FileTransferReceiver 开始下载
     * - 通知"取消"按钮 → 取消传输并移除通知
     */
    fun showFileReceiveNotification(fileId: String, fileName: String, fileSize: Long) {
        val ctx = context ?: run {
            Log.w(TAG, "showFileReceiveNotification: context 为 null，跳过")
            return
        }
        // 暂存文件信息，供点击"开始下载"时使用
        pendingFileTransfer = PendingFileTransfer(fileId, fileName, fileSize)
        try {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // 创建通知渠道
            val channel = NotificationChannel(
                FILE_TRANSFER_CHANNEL_ID,
                "文件接收",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "接收电脑端发送的文件"
            }
            mgr.createNotificationChannel(channel)

            // 点击通知主体 → 打开 MainActivity 并跳到文件传输页
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_tab", 1)  // 点击直达文件传输页
            }
            val openPi = PendingIntent.getActivity(
                ctx, 1001, openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            // "开始下载"按钮 → FileTransferReceiver
            val startIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                action = FileTransferReceiver.ACTION_START_DOWNLOAD
                putExtra(FileTransferReceiver.EXTRA_FILE_ID, fileId)
                putExtra(FileTransferReceiver.EXTRA_FILE_NAME, fileName)
                putExtra(FileTransferReceiver.EXTRA_FILE_SIZE, fileSize)
            }
            val startPi = PendingIntent.getBroadcast(
                ctx, 1, startIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            // "取消"按钮 → FileTransferReceiver
            val cancelIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                action = FileTransferReceiver.ACTION_CANCEL_DOWNLOAD
                putExtra(FileTransferReceiver.EXTRA_FILE_ID, fileId)
            }
            val cancelPi = PendingIntent.getBroadcast(
                ctx, 2, cancelIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val sizeText = formatFileSize(fileSize)
            val notification = NotificationCompat.Builder(ctx, FILE_TRANSFER_CHANNEL_ID)
                .setContentTitle("收到文件: $fileName")
                .setContentText("大小: $sizeText — 点击「开始下载」接收")
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)  // 持续显示，不可滑动清除
                .setOnlyAlertOnce(true)
                .setContentIntent(openPi)
                .addAction(android.R.drawable.stat_sys_download, "开始下载", startPi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", cancelPi)
                .setProgress(0, 0, false)
                .build()
            mgr.notify(FILE_TRANSFER_NOTIF_ID, notification)
            Log.i(TAG, "已显示文件接收通知: $fileName ($sizeText)")
        } catch (e: Exception) {
            Log.e(TAG, "显示文件接收通知失败", e)
        }
    }

    /**
     * 显示文件冲突通知（S3）：通知中出现"覆盖原有文件"、"添加编号接收"、"取消接收"三个选项
     */
    private fun showFileConflictNotification(fileId: String, fileName: String, fileSize: Long, existingFile: String) {
        val ctx = context ?: return
        try {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // 确保通知渠道存在
            val channel = NotificationChannel(
                FILE_TRANSFER_CHANNEL_ID,
                "文件接收",
                NotificationManager.IMPORTANCE_HIGH
            ).apply { description = "接收电脑端发送的文件" }
            mgr.createNotificationChannel(channel)

            // 点击通知主体 → 打开 MainActivity 并跳到文件传输页
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_tab", 1)  // 点击直达文件传输页
            }
            val openPi = PendingIntent.getActivity(ctx, 1002, openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

            // "覆盖原有文件"按钮
            val overwriteIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                action = FileTransferReceiver.ACTION_CONFLICT_OVERWRITE
                putExtra(FileTransferReceiver.EXTRA_FILE_ID, fileId)
                putExtra(FileTransferReceiver.EXTRA_FILE_NAME, fileName)
                putExtra(FileTransferReceiver.EXTRA_FILE_SIZE, fileSize)
            }
            val overwritePi = PendingIntent.getBroadcast(ctx, 3, overwriteIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

            // "添加编号接收"按钮
            val renameIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                action = FileTransferReceiver.ACTION_CONFLICT_RENAME
                putExtra(FileTransferReceiver.EXTRA_FILE_ID, fileId)
                putExtra(FileTransferReceiver.EXTRA_FILE_NAME, fileName)
                putExtra(FileTransferReceiver.EXTRA_FILE_SIZE, fileSize)
                putExtra("existing_file", existingFile)
            }
            val renamePi = PendingIntent.getBroadcast(ctx, 4, renameIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

            // "取消接收"按钮
            val skipIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                action = FileTransferReceiver.ACTION_CONFLICT_SKIP
                putExtra(FileTransferReceiver.EXTRA_FILE_ID, fileId)
            }
            val skipPi = PendingIntent.getBroadcast(ctx, 5, skipIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

            val notification = NotificationCompat.Builder(ctx, FILE_TRANSFER_CHANNEL_ID)
                .setContentTitle("文件冲突: $fileName")
                .setContentText("接收目录已存在同名文件，请选择处理方式")
                .setSmallIcon(android.R.drawable.ic_menu_help)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPi)
                .addAction(android.R.drawable.ic_menu_edit, "覆盖原有文件", overwritePi)
                .addAction(android.R.drawable.ic_menu_add, "添加编号接收", renamePi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消接收", skipPi)
                .build()
            mgr.notify(FILE_CONFLICT_NOTIF_ID, notification)
            Log.i(TAG, "已显示文件冲突通知: $fileName")
        } catch (e: Exception) {
            Log.e(TAG, "显示文件冲突通知失败", e)
        }
    }

    /** 取消文件冲突通知 */
    fun cancelFileConflictNotification(@Suppress("UNUSED_PARAMETER") fileId: String) {
        val ctx = context ?: return
        try {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.cancel(FILE_CONFLICT_NOTIF_ID)
        } catch (_: Exception) {}
    }

    /**
     * 用户在通知中点击"开始下载"后触发（由 FileTransferReceiver 调用）
     */
    fun startFileDownloadFromNotification(fileId: String, fileName: String, fileSize: Long) {
        Log.i(TAG, "用户点击通知开始下载: $fileName")
        showToast("开始下载: $fileName")
        // 清除待确认状态（含持久化），让文件传输页同步隐藏"开始下载"按钮
        pendingFileTransfer = null
        clearPersistedPendingFile()
        _pendingFileReceive.tryEmit(null)
        startReceiveFile(fileId, fileName, fileSize)
    }

    /** 当前待确认接收的文件（进程被杀后重启时从持久化恢复），供文件传输页同步渲染 */
    fun getPendingFileTransfer(): PendingFileTransfer? {
        pendingFileTransfer?.let { return it }
        return getPersistedPendingFile()
    }

    // ─────────────────── 「自动接收」开关（2026-10-20）───────────────────

    /**
     * 「自动接收」是否开启（默认关）。
     *
     * 开 = 电脑发来的文件**直接下载**，不再弹「开始下载」；
     * 关 = 先弹通知 + 文件页显示「开始下载」，用户点了才开始。
     * 与电脑端那个同名开关各自独立（各管自己收文件）。
     */
    fun isAutoReceiveEnabled(): Boolean {
        val ctx = context ?: return false
        return try {
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_RECEIVE, false)
        } catch (e: Exception) {
            Log.w(TAG, "读取「自动接收」失败: ${e.message}")
            false
        }
    }

    /** 设置「自动接收」并落盘。 */
    fun setAutoReceiveEnabled(ctx: Context?, on: Boolean) {
        val c = ctx ?: return
        try {
            c.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_AUTO_RECEIVE, on)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "保存「自动接收」失败: ${e.message}")
        }
    }

    /** 持久化待确认文件（进程被杀后仍能恢复"开始下载"状态） */
    private fun persistPendingFile(info: PendingFileTransfer) {
        val ctx = context ?: return
        try {
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_PENDING_FILE_ID, info.fileId)
                .putString(KEY_PENDING_FILE_NAME, info.fileName)
                .putLong(KEY_PENDING_FILE_SIZE, info.fileSize)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "持久化待确认文件失败: ${e.message}")
        }
    }

    /** 读取持久化的待确认文件；返回时清理，避免陈旧状态残留 */
    private fun getPersistedPendingFile(): PendingFileTransfer? {
        val ctx = context ?: return null
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val id = prefs.getString(KEY_PENDING_FILE_ID, "") ?: ""
        val name = prefs.getString(KEY_PENDING_FILE_NAME, "") ?: ""
        val size = prefs.getLong(KEY_PENDING_FILE_SIZE, 0L)
        if (id.isEmpty() || name.isEmpty()) return null
        clearPersistedPendingFile()
        return PendingFileTransfer(id, name, size)
    }

    /** 清除持久化的待确认文件 */
    fun clearPersistedPendingFile() {
        val ctx = context ?: return
        try {
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .remove(KEY_PENDING_FILE_ID)
                .remove(KEY_PENDING_FILE_NAME)
                .remove(KEY_PENDING_FILE_SIZE)
                .apply()
        } catch (_: Exception) {}
    }

    /**
     * 更新通知为下载中（带进度条）
     * 节流：间隔 ≥ 400ms 才更新一次，避免拖慢传输
     */
    fun updateFileTransferNotification(fileName: String, received: Long, total: Long, paused: Boolean = false, force: Boolean = false) {
        val now = System.currentTimeMillis()
        // 节流 400ms（暂停/强制时不受限）。
        // ⚠️ 2026-10-20 用户实测「小文件传完了进度条才 30% 多」：
        //    就是这个节流把**最后一次 100% 更新**吞掉了 —— 所以完成时必须 force=true 补一刀。
        if (!force && now - lastNotifUpdateMs < 400 && !paused) return
        lastNotifUpdateMs = now
        val ctx = context ?: return
        try {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val pct = if (total > 0) ((received * 100) / total).toInt() else 0
            val sizeText = "${formatFileSize(received)} / ${formatFileSize(total)}"
            val savePath = getReceiveDirPath() ?: ""
            val pathText = if (savePath.isNotEmpty()) "\n保存路径: $savePath" else ""

            val builder = NotificationCompat.Builder(ctx, FILE_TRANSFER_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, pct, false)
                .setContentTitle(if (paused) "已暂停: $fileName" else "下载中: $fileName")
                .setContentText(if (paused) sizeText + pathText else "$sizeText ($pct%)$pathText")

            val pendingFileId = pendingFileTransfer?.fileId ?: ""

            // 暂停/继续按钮（根据当前状态显示）
            if (paused) {
                val resumeIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                    action = FileTransferReceiver.ACTION_RESUME_DOWNLOAD
                    putExtra(FileTransferReceiver.EXTRA_FILE_ID, pendingFileId)
                }
                val resumePi = PendingIntent.getBroadcast(
                    ctx, 3, resumeIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.addAction(android.R.drawable.ic_media_play, "继续", resumePi)
            } else {
                val pauseIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                    action = FileTransferReceiver.ACTION_PAUSE_DOWNLOAD
                    putExtra(FileTransferReceiver.EXTRA_FILE_ID, pendingFileId)
                }
                val pausePi = PendingIntent.getBroadcast(
                    ctx, 4, pauseIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.addAction(android.R.drawable.ic_media_pause, "暂停", pausePi)
            }

            // 取消按钮
            val cancelIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                action = FileTransferReceiver.ACTION_CANCEL_DOWNLOAD
                putExtra(FileTransferReceiver.EXTRA_FILE_ID, pendingFileId)
            }
            val cancelPi = PendingIntent.getBroadcast(
                ctx, 2, cancelIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", cancelPi)

            // 点击主体仍可打开文件传输页
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_tab", 1)  // 点击直达文件传输页
            }
            val openPi = PendingIntent.getActivity(
                ctx, 1003, openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.setContentIntent(openPi)

            mgr.notify(FILE_TRANSFER_NOTIF_ID, builder.build())
        } catch (e: Exception) {
            Log.w(TAG, "更新文件传输通知失败: ${e.message}")
        }
    }

    /**
     * 下载完成：通知变为可清除，显示"完成"
     */
    fun completeFileTransferNotification(fileName: String) {
        val ctx = context ?: return
        try {
            val savePath = getReceiveDirPath() ?: ""
            val pathInfo = if (savePath.isNotEmpty()) "\n保存路径: $savePath" else ""
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_tab", 1)  // 点击直达文件传输页
            }
            val openPi = PendingIntent.getActivity(
                ctx, 1004, openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(ctx, FILE_TRANSFER_CHANNEL_ID)
                .setContentTitle("下载完成: $fileName")
                .setContentText("文件已保存到接收目录$pathInfo")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setAutoCancel(true)  // 点击后自动消失
                .setOngoing(false)    // 不再持续显示
                .setOnlyAlertOnce(true)
                // ⚠️ 必须显式清掉进度条（2026-10-20 用户实测「完成后进度条卡死 100%」）：
                //    同一个 notify id 的更新是**合并**的，不写 setProgress 的话
                //    Android 会沿用上一版通知里的进度值，于是永远停在 100%。
                .setProgress(0, 0, false)
                .setContentIntent(openPi)
                .build()
            mgr.notify(FILE_TRANSFER_NOTIF_ID, notification)
            // 5 秒后自动移除完成通知
            scope.launch {
                delay(5000)
                try { mgr.cancel(FILE_TRANSFER_NOTIF_ID) } catch (_: Exception) {}
            }
            pendingFileTransfer = null
            clearPersistedPendingFile()
            _pendingFileReceive.tryEmit(null)
        } catch (e: Exception) {
            Log.w(TAG, "显示完成通知失败: ${e.message}")
        }
    }

    /**
     * 取消下载：移除通知
     */
    fun cancelFileTransferNotification() {
        val ctx = context ?: return
        try {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.cancel(FILE_TRANSFER_NOTIF_ID)
        } catch (_: Exception) {}
        pendingFileTransfer = null
        clearPersistedPendingFile()
        _pendingFileReceive.tryEmit(null)
    }

    /** 格式化文件大小（用于通知显示） */
    private fun formatFileSize(b: Long): String {
        return when {
            b >= 1024L * 1024 * 1024 -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
            b >= 1024L * 1024 -> "%.1f MB".format(b / (1024.0 * 1024))
            b >= 1024L -> "%.0f KB".format(b / 1024.0)
            else -> "$b B"
        }
    }

    // ============================== 状态上报 ==============================

    private fun startStatusReportLoop() {
        statusReportJob?.cancel()
        statusReportJob = scope.launch {
            while (isActive) {
                if (userConnectedIntent && _connectionState.value == ConnectionState.CONNECTED) {
                    sendStatusReport()
                }
                delay(5000)
            }
        }
    }

    private fun sendStatusReport() {
        val ctx = context ?: return
        try {
            val battery = getBatteryStatus(ctx)
            val temp = getBatteryTemperature(ctx)
            val net = getNetworkType(ctx)
            val storage = getStorageInfo()
            // 需求：停止获取手机运行内存 —— 连采集都不做（原来这里还调了一次 getMemUsage()，
            // 值虽然没上报，但「获取」本身就该停掉）。手机 CPU 采集与显示也已整体移除。

            // 确保静音状态是最新的（根据当前音量）
            isMuted = (getCurrentMusicVolume() == 0)

            val msg = buildJsonMessage {
                put("source", "phone")
                putJsonObject("data") {
                    put("action", "status")
                    put("battery", battery)
                    put("temperature", temp)
                    put("network", net)
                    put("storage_total", storage.first)
                    put("storage_free", storage.second)
                    // 需求：不再上报手机运行内存给电脑端
                    put("device_model", android.os.Build.MODEL)
                    put("android_version", android.os.Build.VERSION.RELEASE)
                    put("volume", getCurrentMusicVolume())
                    // #20：媒体音量满格值（电脑控制面板的滑块量程用它，别写死 15）
                    put("volume_max", getMaxMusicVolume())
                    // 添加静音状态信息
                    put("muted", isMuted)
                    // 通知使用权是否已开：控制面板据此决定要不要提示"去授予权限"
                    // （2026-10-07 加；不开的话面板永远收不到通知，用户不知道差在哪）
                    put("notif_access", isNotificationListenerEnabled())
                }
            }
            scope.launch { sendRaw(msg.toString()) }
        } catch (e: Exception) {
            Log.e(TAG, "Status report failed", e)
        }
    }

    private fun getBatteryStatus(ctx: Context): Int {
        return try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        } catch (e: Exception) { -1 }
    }

    private fun getBatteryTemperature(ctx: Context): Float {
        return try {
            val filter = android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
            val intent = if (android.os.Build.VERSION.SDK_INT >= 34) {
                ctx.registerReceiver(null, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(null, filter)
            }
            intent?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, -1)?.div(10f) ?: -1f
        } catch (e: Exception) { -1f }
    }

    private fun getNetworkType(ctx: Context): String {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val nw = cm?.activeNetwork ?: return "none"
            val cap = cm.getNetworkCapabilities(nw) ?: return "none"
            when {
                cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                cap.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
        } catch (e: Exception) { "unknown" }
    }

    private fun getStorageInfo(): Pair<Long, Long> {
        return try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val total = stat.totalBytes
            val free = stat.availableBytes
            Pair(total, free)
        } catch (e: Exception) { Pair(0L, 0L) }
    }

    // 需求：停止获取手机运行内存 —— getMemUsage() 已整体删除（连采集都不做）。
    // 手机端主页「电脑状态」展示的是电脑端 CPU / 内存 / 上传 / 下载，与手机内存无关。

    // ============================== 剪贴板 ==============================

    private var clipboardListenerRegistered = false
    @Volatile
    private var lastClipboardTimestamp = 0L
    private var clipboardSyncJob: Job? = null

    /**
     * 剪贴板自动同步（手机→电脑）：与电脑端行为对齐，手机上一复制就推给电脑。
     * Android 10+ 只有前台应用能读剪贴板——用户复制时本应用正在前台，满足条件；
     * 后台时读取会失败/为空，静默忽略即可。回环由 lastClipboardContent 抑制
     * （电脑端同步回来的内容 setClipboardContent 已记录，不会再外发）。
     * 
     * 实时推送：如果当前剪贴板内容的时间戳新于上一条，则直接推送
     * 周期性检查：每2秒检查一次手机剪贴板，确保与PC同步
     */
    fun startClipboardSync() {
        if (clipboardListenerRegistered) return
        val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        try {
            cm.addPrimaryClipChangedListener {
                try {
                    val currentTimestamp = System.currentTimeMillis()
                    val mgr = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clip = mgr?.primaryClip ?: return@addPrimaryClipChangedListener
                    if (clip.itemCount <= 0) return@addPrimaryClipChangedListener
                    val text = clip.getItemAt(0)?.coerceToText(context)?.toString() ?: return@addPrimaryClipChangedListener
                    if (text.isEmpty()) return@addPrimaryClipChangedListener

                    // 内容与上一条相同 → 不推。
                    // 注意：这里不能只用时间戳判断 —— 电脑端同步回来的内容由 setClipboardContent
                    // 写入，它的时间戳必然更新，按"时间更新就推"会把同一条内容原样推回电脑形成回环。
                    if (text == lastClipboardContent) return@addPrimaryClipChangedListener

                    // 内容变了（或首次拿到）→ 认为是最新的，立即推给电脑
                    lastClipboardContent = text
                    lastClipboardTimestamp = currentTimestamp
                    sendClipboard(text)
                } catch (_: Exception) {
                }
            }
            clipboardListenerRegistered = true
            
            // 启动周期性剪贴板同步检查（每2秒）
            clipboardSyncJob?.cancel()
            clipboardSyncJob = scope.launch {
                while (isActive) {
                    delay(2000)
                    try {
                        val mgr = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = mgr?.primaryClip
                        if (clip != null && clip.itemCount > 0) {
                            val text = clip.getItemAt(0)?.coerceToText(context)?.toString()
                            if (!text.isNullOrEmpty() && text != lastClipboardContent) {
                                // 发现新内容，立即推送
                                lastClipboardContent = text
                                lastClipboardTimestamp = System.currentTimeMillis()
                                sendClipboard(text)
                            }
                        }
                    } catch (_: Exception) {
                        // 后台读取剪贴板可能失败，静默忽略
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "注册剪贴板监听失败", e)
        }
    }

    fun setClipboardContent(text: String) {
        try {
            val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("PhoneHub", text))
            lastClipboardContent = text
            lastClipboardTimestamp = System.currentTimeMillis()
        } catch (e: Exception) {
            Log.e(TAG, "Set clipboard failed", e)
        }
    }

    fun sendClipboard(text: String) {
        val ts = System.currentTimeMillis()
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "clipboard")
                put("txt", text)
                put("timestamp", ts)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 主动读一次手机剪贴板并按需推送给电脑。
     *
     * 监听回调只在剪贴板变化时触发，而 Android 10+ 限制后台读剪贴板 ——
     * 如果用户在别的应用里复制、回到本应用时监听没触发（或读取被拒），
     * 就会漏掉这一条。所以在 onResume 等时机主动补一次：
     * 读到内容且与上一条不同（即时间上更新）就直接推送。
     *
     * @param force true = 即使内容与上一条相同也重推（一般不用）
     */
    fun checkClipboardNow(force: Boolean = false) {
        if (_connectionState.value != ConnectionState.CONNECTED) return
        try {
            val mgr = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = mgr?.primaryClip ?: return
            if (clip.itemCount <= 0) return
            val text = clip.getItemAt(0)?.coerceToText(context)?.toString() ?: return
            if (text.isEmpty()) return
            if (!force && text == lastClipboardContent) return
            lastClipboardContent = text
            lastClipboardTimestamp = System.currentTimeMillis()
            sendClipboard(text)
        } catch (_: Exception) {
            // 后台/无权限时读取会失败，静默忽略
        }
    }

    fun sendText(text: String, filename: String? = null) {
        val actualName = filename ?: "text_${System.currentTimeMillis()}.txt"
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "txt")
                put("txt", text)
                put("filename", actualName)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    fun sendMediaCommand(cmd: String) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "cmd")
                put("cmd", cmd)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 把一整段文本发送到电脑并粘贴（远程控制键盘用）。
     *
     * 与逐键 [sendMediaCommand] 的区别：文本走独立 action，电脑端用「写剪贴板 + Ctrl+V」落地，
     * 因此支持中文、emoji 等 `_send_keys` 无法用虚拟键码表达的字符。
     * 一次请求发完整段文本，也避免了逐字敲键盘的高延迟。
     */
    fun sendTextInput(text: String) {
        if (text.isEmpty()) return
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "text_input")
                put("text", text)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 请求电脑端截图当前界面并传回手机（Task 15.3）。
     * 电脑端收到后应截取当前屏幕并以 JPEG 帧推送回手机显示。
     */
    fun requestPcScreenshot() {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "pc_screenshot_request")
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 通知电脑端手机摄像头已切换（前后置）（Task 20.3）。
     * @param facing 当前镜头方向，"back" 或 "front"
     */
    fun sendCameraSwitch(facing: String = "back") {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "camera_switch")
                put("facing", facing)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 媒体/音量键。返回 true = 确实执行了（控制面板据此回执；#20）。
     *
     * ① 优先走 MediaController 的 transportControls —— **这才是真正有效的路径**。
     *    原来只走下面的 AudioManager，而 dispatchMediaKeyEvent 从 API 21 起废弃、
     *    多数 ROM 上需要系统签名，实际是空操作（用户 2026-10-07 报「无法正常暂停」）。
     * ② 拿不到媒体会话时才回退旧路径（部分 ROM 上无效，但聊胜于无）。
     */
    private fun sendMediaKey(cmd: String): Boolean {
        val action = when (cmd) {
            "media_play_pause" -> "play_pause"
            "media_prev" -> "prev"
            "media_next" -> "next"
            else -> null
        }
        if (action != null && MediaWatcher.sendTransport(action)) return true

        val acc = PhoneHubAccessibilityService.instance
        return when (cmd) {
            "media_play_pause" -> {
                acc?.performMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); acc != null
            }
            "media_prev" -> {
                acc?.performMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS); acc != null
            }
            "media_next" -> {
                acc?.performMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_NEXT); acc != null
            }
            "vol_up" -> adjustVolume(true)
            "vol_down" -> adjustVolume(false)
            "vol_mute" -> toggleMute()
            else -> false
        }
    }

    /** @return true = 调整成功（控制面板回执用） */
    private fun adjustVolume(up: Boolean): Boolean {
        return try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return false
            val dir = if (up) android.media.AudioManager.ADJUST_RAISE else android.media.AudioManager.ADJUST_LOWER
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, dir, 0)
            true
        } catch (e: Exception) {
            Log.e(TAG, "adjustVolume failed (up=$up)", e)
            false
        }
    }

    /** @return true = 切换成功（控制面板回执用） */
    private fun toggleMute(): Boolean {
        return try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return false
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_TOGGLE_MUTE, 0)
            // 更新静音状态：检查当前音量是否为0
            val currentVol = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            isMuted = (currentVol == 0)
            _mutedState.value = isMuted
            // 向PC发送最新的音量状态（包含mute标志）
            sendCurrentVolumeWithMuteStatus()
            true
        } catch (e: Exception) {
            Log.e(TAG, "toggleMute failed", e)
            false
        }
    }

    /** @return true = 设置成功（控制面板回执用） */
    private fun setVolume(vol: Int): Boolean {
        return try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return false
            val maxVol = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) ?: 15
            val clamped = vol.coerceIn(0, maxVol)
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, clamped, 0)
            Log.i(TAG, "setVolume: $clamped (max=$maxVol)")
            // 更新静音状态
            isMuted = (clamped == 0)
            _mutedState.value = isMuted
            // 向PC发送最新的音量状态（包含mute标志）
            sendCurrentVolumeWithMuteStatus()
            true
        } catch (e: Exception) {
            Log.e(TAG, "setVolume failed", e)
            false
        }
    }

    private fun sendCurrentVolumeWithMuteStatus() {
        val now = System.currentTimeMillis()
        // 防抖：如果距离上次发送时间不足，则跳过本次发送
        if (now - lastVolumeSendTime < VOL_UPDATE_DEBOUNCE_MS) return
        
        val volume = getCurrentMusicVolume()
        // 根据当前音量更新静音状态
        isMuted = (volume == 0)
        _mutedState.value = isMuted
        lastVolumeSendTime = now  // 记录最近发送时间
        
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "volume_changed")
                put("volume", volume)
                // 2026-10-25（#20）：把**媒体音量满格值**一起上报。
                // 电脑控制面板原来把滑块写死 0..15，而本机可能是 15/25/30 步 →
                // 拖动位置和手机实际音量对不上（拖到中间手机已经最大/才一半）。
                put("volume_max", getMaxMusicVolume())
                put("muted", isMuted)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /** 媒体音量满格值（拿不到时按 15 兜底，与老版本行为一致）。 */
    private fun getMaxMusicVolume(): Int {
        return try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            am?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) ?: 15
        } catch (_: Exception) { 15 }
    }

    private fun getCurrentMusicVolume(): Int {
        return try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return 7
            am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        } catch (_: Exception) { 7 }
    }

    private fun sendCurrentVolume() {
          val vol = getCurrentMusicVolume()
          val msg = buildJsonMessage {
              put("source", "phone")
              putJsonObject("data") {
                  put("action", "volume_changed")
                  put("volume", vol)
                  // #20：一起回满格值，电脑端滑块量程才对
                  put("volume_max", getMaxMusicVolume())
                  put("muted", (vol == 0))
              }
          }
          scope.launch { sendRaw(msg.toString()) }
      }

      /**
       * Public volume sender for BroadcastReceiver and internal use.
       */
      fun sendVolumeChanged(volume: Int, muted: Boolean = false) {
          val msg = buildJsonMessage {
              put("source", "phone")
              putJsonObject("data") {
                  put("action", "volume_changed")
                  put("volume", volume)
                  if (muted) put("muted", muted)
              }
          }
          scope.launch { sendRaw(msg.toString()) }
      }

      /** 上报手机亮/灭屏状态：电脑端「手机屏幕」窗口标题要显示"正常/锁屏" */
      fun sendPhoneScreenState(locked: Boolean) {
          val msg = buildJsonMessage {
              put("source", "phone")
              putJsonObject("data") {
                  put("action", "phone_screen_state")
                  put("locked", locked)
              }
          }
          scope.launch { sendRaw(msg.toString()) }
      }

      /**
     * 生成带编号的文件名，例如 "test.txt" -> "test (1).txt", "test (1).txt" -> "test (2).txt"
     */
    fun generateNumberedFileName(originalFileName: String, existingFileName: String): String {
        // 分离文件名和扩展名
        val dot = originalFileName.lastIndexOf('.')
        val namePart = if (dot > 0) originalFileName.substring(0, dot) else originalFileName
        val extPart = if (dot > 0) originalFileName.substring(dot) else ""
        
        var attempt = 1
        var newName: String
        do {
            newName = "$namePart ($attempt)$extPart"
            attempt++
        } while (newName == existingFileName && attempt < 100)
        
        return newName
    }

    /**
     * 发送文件冲突响应给电脑：覆盖/重命名/跳过
     */
    fun sendConflictResponse(fileId: String, choice: String, newFileName: String?) {
          val msg = buildJsonMessage {
              put("source", "phone")
              putJsonObject("data") {
                  put("action", "file_conflict_response")
                  put("file_id", fileId)
                  put("choice", choice)
                  if (!newFileName.isNullOrEmpty()) {
                      put("new_name", newFileName)
                  }
              }
          }
          scope.launch { sendRaw(msg.toString()) }
          Log.i(TAG, "发送文件冲突响应: fileId=$fileId, choice=$choice, new_name=${newFileName ?: "N/A"}")
      }

    // ============================== 媒体信息监控 ==============================
    private var mediaMonitorJob: Job? = null

    /**
     * 启动媒体信息周期性监控：每 2 秒查询当前播放媒体的标题，如有变化则上报给 PC
     */
    fun startMediaMonitoring() {
        mediaMonitorJob?.cancel()
        mediaMonitorJob = scope.launch {
            while (isActive) {
                delay(2000) // 2 秒间隔
                val currentTitle = getCurrentMediaTitle()
                if (!currentTitle.isNullOrBlank() && currentTitle != _mediaInfo.value.split(" - ").first()) {
                    _mediaInfo.value = currentTitle
                    sendMediaCommand("media_update")
                }
            }
        }
    }

    /**
     * 停止媒体信息监控
     */
    fun stopMediaMonitoring() {
        mediaMonitorJob?.cancel()
        mediaMonitorJob = null
    }

    /**
     * 尝试从 AudioManager 获取当前正在播放媒体的标题（通过 RemoteControlClient 元数据）
     * 简化实现：目前仅作为框架预留，实际开发中需适配不同 Android 版本的媒体会话 API
     */
    private fun getCurrentMediaTitle(): String? {
        // 简化占位：暂时不实现复杂的媒体标题获取逻辑，返回 null 由上层决定
        // 实际完整方案可使用 MediaSessionCompat.Callback 或广播监听
        return null
    }

    // ============================== 文件传输 ==============================

    // Task 10: 使用 sendJob 替代 fileTransferJob，不再 cancel receiveJob
    fun sendFile(file: File) {
        if (!file.exists()) return
        // 自动重置卡死状态：如果 sendJob 不再活跃但仍有传输在进行
        if (sendJob?.isActive == true) {
            // 检查 ackTracker 中是否有卡住超过 60 秒的任务，如果有则取消
            val now = System.currentTimeMillis()
            val stuckFileId = ackTracker.entries.firstOrNull { now - it.value > 60000 }?.key
            if (stuckFileId != null) {
                Log.w(TAG, "sendFile: 检测到卡死任务 $stuckFileId，强制取消 sendJob")
                sendJob?.cancel()
                ackTracker.remove(stuckFileId)
            } else {
                Log.w(TAG, "sendFile: 上次发送任务仍在进行，忽略新请求")
                return
            }
        }
        sendJob = scope.launch {
            try {
                val fileId = UUID.randomUUID().toString()
                val fileSize = file.length()
                fileTransferCancel = false
                transferPaused = false

                val headMsg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "send_file_head")
                        put("file_name", file.name)
                        put("file_size", fileSize)
                        put("file_id", fileId)
                    }
                }
                sendRaw(headMsg.toString())

                // 两阶段握手：等待 PC 的 file_accept 后才开始上传
                val deferred = CompletableDeferred<Boolean>()
                pendingSend = PendingSendInfo(
                    fileId = fileId,
                    fileName = file.name,
                    fileSize = fileSize,
                    file = file,
                    deferred = deferred
                )
                Log.i(TAG, "sendFile: 已发送 head, 等待 PC 确认 fileId=$fileId")

                val accepted = withTimeoutOrNull(120000) { deferred.await() }
                pendingSend = null
                if (accepted != true) {
                    Log.w(TAG, "sendFile: PC 未确认或拒绝，取消发送 fileId=$fileId")
                    _transferFailed.tryEmit(CompletedTransfer(file.name, true))
                    return@launch
                }

                when (_currentChannel.value) {
                    // ADB / WiFi / Cloudflare 现在都走同一套流式 HTTP 接口（/api/upload_file），
                    // 只有 base 地址不同（见 uploadStreamInternal → getBaseUrl()）。
                    // 旧版 PAW 分支被注释掉，落到 else -> {} 静默丢弃文件（电脑端一直等上传）。
                    ChannelType.ADB, ChannelType.WIFI, ChannelType.PAW ->
                        sendFileWifi(fileId, file, fileSize)
                    else -> {}
                }
            } catch (e: Exception) {
                Log.e(TAG, "Send file failed", e)
            } finally {
                pendingSend = null
            }
        }
    }

    /**
     * 依次发送多个文件（供「系统分享」用）。
     *
     * sendFile 同一时刻只允许一个 sendJob，直接循环调用后面的会被丢弃，
     * 所以这里发一个、join 等它传完再发下一个。
     */
    fun sendFilesSequentially(items: List<Pair<android.net.Uri, String?>>) {
        if (items.isEmpty()) return
        scope.launch {
            for ((uri, name) in items) {
                try {
                    sendFile(uri, name)
                    sendJob?.join()      // 等这次传完（sendFile 内部会赋值 sendJob）
                    delay(300)
                } catch (e: Exception) {
                    Log.w(TAG, "分享发送失败: ${e.message}")
                }
            }
        }
    }

    /**
     * Task 10: 通过 Uri 发送文件（用于文件选择器 SAF 返回的 content:// Uri）
     * 使用 ContentResolver.openInputStream(uri) 而非直接 File(path)，防止闪退
     */
    fun sendFile(uri: android.net.Uri, displayName: String? = null) {
        if (sendJob?.isActive == true) {
            val now = System.currentTimeMillis()
            val stuckFileId = ackTracker.entries.firstOrNull { now - it.value > 60000 }?.key
            if (stuckFileId != null) {
                Log.w(TAG, "sendFile(Uri): 检测到卡死任务 $stuckFileId，强制取消 sendJob")
                sendJob?.cancel()
                ackTracker.remove(stuckFileId)
            } else {
                Log.w(TAG, "sendFile(Uri): 上次发送任务仍在进行，忽略新请求")
                return
            }
        }
        val ctx = context ?: return
        sendJob = scope.launch {
            try {
                val fileId = UUID.randomUUID().toString()
                fileTransferCancel = false
                transferPaused = false

                // 通过 ContentResolver 查询文件名和大小
                val cr = ctx.contentResolver
                var fileName = displayName ?: "file_${System.currentTimeMillis()}"
                var fileSize = 0L
                try {
                    cr.query(uri, null, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (nameIdx >= 0) {
                                cursor.getString(nameIdx)?.takeIf { it.isNotEmpty() }?.let { fileName = it }
                            }
                            val sizeIdx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                            if (sizeIdx >= 0) {
                                fileSize = cursor.getLong(sizeIdx)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "查询 Uri 元数据失败", e)
                }

                val headMsg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "send_file_head")
                        put("file_name", fileName)
                        put("file_size", fileSize)
                        put("file_id", fileId)
                    }
                }
                sendRaw(headMsg.toString())

                // 立即显示初始进度，让用户知道正在等待电脑确认
                _fileTransferProgress.value = TransferProgress(fileId, fileName, 0, fileSize, false)
                _transferCompleted.value = false

                // 两阶段握手：等待 PC 的 file_accept 后才开始上传
                val deferred = CompletableDeferred<Boolean>()
                pendingSend = PendingSendInfo(
                    fileId = fileId,
                    fileName = fileName,
                    fileSize = fileSize,
                    uri = uri,
                    deferred = deferred
                )
                Log.i(TAG, "sendFile(Uri): 已发送 head, 等待 PC 确认 fileId=$fileId")

                val accepted = withTimeoutOrNull(120000) { deferred.await() }
                pendingSend = null
                if (accepted != true) {
                    Log.w(TAG, "sendFile(Uri): PC 未确认或拒绝，取消发送 fileId=$fileId")
                    _transferFailed.tryEmit(CompletedTransfer(fileName, true))
                    showToast("发送失败: 电脑未确认")
                    _fileTransferProgress.value = null
                    return@launch
                }

                when (_currentChannel.value) {
                    // 同 sendFile：Cloudflare 通道也走同一套流式上传
                    ChannelType.ADB, ChannelType.WIFI, ChannelType.PAW ->
                        sendFileWifiFromUri(fileId, uri, fileName, fileSize)
                    else -> {}
                }
            } catch (e: Exception) {
                Log.e(TAG, "Send file (Uri) failed", e)
                showToast("发送异常: ${e.message}")
                _fileTransferProgress.value = null
            } finally {
                pendingSend = null
            }
        }
    }

    /**
     * 通用流式上传核心逻辑（sendFileWifi / sendFileWifiFromUri 共用）
     * @param fileId 文件ID
     * @param displayName 显示用文件名
     * @param fileSize 文件总大小
     * @param inputStream 输入流（已 skip 到 resumeOffset）
     * @param resumeOffset 断点续传偏移量
     */
    private suspend fun uploadStreamInternal(
        fileId: String,
        displayName: String,
        fileSize: Long,
        inputStream: java.io.InputStream,
        resumeOffset: Long
    ) {
        // 统一用 getBaseUrl()：ADB→127.0.0.1、WiFi→电脑IP、Cloudflare→隧道地址。
        // 旧写法只特判了 ADB，Cloudflare 会误用局域网 IP（异地不可达）。
        val base = getBaseUrl()
        Log.i(TAG, "uploadStreamInternal: 开始上传 $fileId, size=$fileSize, base=$base, offset=$resumeOffset")
        _transferCompleted.value = false
        var conn: HttpURLConnection? = null
        var uploadInterrupted = false
        try {
            val url = URL("$base/api/upload_file")
            conn = url.openConnection() as HttpURLConnection
            currentConn = conn
            conn.connectTimeout = 5000
            conn.readTimeout = 120000
            conn.doOutput = true
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer $secretToken")
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setRequestProperty("X-File-Id", fileId)
            conn.setRequestProperty("X-File-Name", java.net.URLEncoder.encode(displayName, "UTF-8"))
            conn.setRequestProperty("X-File-Size", fileSize.toString())
            if (resumeOffset > 0) {
                conn.setRequestProperty("X-Resume-Offset", resumeOffset.toString())
            }
            val remaining = fileSize - resumeOffset
            if (remaining > 0) conn.setFixedLengthStreamingMode(remaining)
            ackTracker[fileId] = System.currentTimeMillis()
            try {
                inputStream.use { fis ->
                    @Suppress("UNNECESSARY_NOT_NULL_ASSERTION")
                    conn!!.outputStream.use { os ->
                        val buffer = ByteArray(65536)
                        var sent: Long = resumeOffset
                        var bytes: Int
                        while (fis.read(buffer).also { bytes = it } != -1 && !fileTransferCancel) {
                            os.write(buffer, 0, bytes)
                            sent += bytes
                            resumeInfo?.resumeOffset = sent
                            _fileTransferProgress.value = TransferProgress(fileId, displayName, sent, fileSize, false)
                            ackTracker[fileId] = System.currentTimeMillis()
                        }
                        os.flush()
                    }
                }
            } catch (e: Exception) {
                uploadInterrupted = true
                Log.w(TAG, "uploadStreamInternal: 上传流中断 sent=${resumeInfo?.resumeOffset}/$fileSize, cancel=$fileTransferCancel, paused=$transferPaused, err=${e.message}")
            }

            if (transferPaused) {
                Log.i(TAG, "uploadStreamInternal: 上传已暂停，保留进度")
                _fileTransferProgress.value = TransferProgress(fileId, displayName, resumeInfo?.resumeOffset ?: resumeOffset, fileSize, false)
            } else if (fileTransferCancel) {
                Log.w(TAG, "uploadStreamInternal: 上传被取消")
                _fileTransferProgress.value = null
            } else if (!uploadInterrupted) {
                val respCode = conn.responseCode
                if (respCode == 200) {
                    sendFileComplete(fileId)
                    startAckWait(fileId)
                    resumeInfo = null
                    Log.i(TAG, "uploadStreamInternal: 上传完成, respCode=$respCode")
                    _transferCompleted.value = true
                    // 本地路径：文件发送给文件路径，分享/SAF 发送给 content:// Uri
                    // （缩略图生成两种都支持，见 MainActivity.makeHistoryThumb）。
                    // resumeInfo 只在续传场景非空；普通发送用 file_accept 时记下的 lastSendSource
                    _completedTransfer.tryEmit(CompletedTransfer(
                        displayName, true,
                        resumeInfo?.file?.absolutePath ?: resumeInfo?.uri?.toString()
                            ?: lastSendSource
                    ))
                    lastSendSource = ""
                    _fileTransferProgress.value = null
                } else {
                    Log.e(TAG, "uploadStreamInternal: 上传失败 respCode=$respCode")
                    showToast("上传失败: HTTP $respCode")
                    _fileTransferProgress.value = null
                }
            } else {
                showToast("上传中断: $displayName")
                _fileTransferProgress.value = null
            }
        } catch (e: Exception) {
            if (uploadInterrupted || transferPaused || fileTransferCancel) {
                Log.w(TAG, "uploadStreamInternal interrupted (paused/cancelled): ${e.message}")
            } else {
                Log.e(TAG, "uploadStreamInternal failed", e)
                showToast("上传异常: ${e.message}")
                _fileTransferProgress.value = null
            }
        } finally {
            try { conn?.disconnect() } catch (e: Exception) {}
            currentConn = null
        }
    }

    // 改为流式上传：单次 HTTP POST 请求上传整个文件，支持断点续传
    private suspend fun sendFileWifi(fileId: String, file: File, fileSize: Long) {
        val resumeOffset = resumeInfo?.resumeOffset ?: 0L
        if (resumeInfo == null) {
            resumeInfo = ResumeInfo(fileId, file.name, fileSize, file = file)
        }
        val fis = FileInputStream(file)
        if (resumeOffset > 0) {
            val skipped = fis.skip(resumeOffset)
            Log.i(TAG, "sendFileWifi: 跳过 $skipped 字节 (offset=$resumeOffset)")
        }
        uploadStreamInternal(fileId, file.name, fileSize, fis, resumeOffset)
    }

    /**
     * 改为流式上传（通过 Uri）：单次 HTTP POST 请求上传整个文件
     */
    private suspend fun sendFileWifiFromUri(fileId: String, uri: android.net.Uri, fileName: String, fileSize: Long) {
        val ctx = context ?: return
        val resumeOffset = resumeInfo?.resumeOffset ?: 0L
        if (resumeInfo == null) {
            resumeInfo = ResumeInfo(fileId, fileName, fileSize, uri = uri)
        }
        val fis = ctx.contentResolver.openInputStream(uri) ?: return
        if (resumeOffset > 0) {
            val skipped = fis.skip(resumeOffset)
            Log.i(TAG, "sendFileWifiFromUri: 跳过 $skipped 字节 (offset=$resumeOffset)")
        }
        uploadStreamInternal(fileId, fileName, fileSize, fis, resumeOffset)
    }

    // private suspend fun sendFilePaw(fileId: String, file: File, fileSize: Long) {  // 【禁止删除】PAW 文件发送
    //     // PAW 通道下用 upload_chunk 二进制接口（PAW 同样提供 /api/upload_chunk 路由）
    //     try {
    //         FileInputStream(file).use { fis ->
    //             var partNum = 0
    //             var sent: Long = 0
    //             val buffer = ByteArray(CHUNK_SIZE)
    //             var bytes: Int
    //             ackTracker[fileId] = System.currentTimeMillis()
    //
    //             while (fis.read(buffer).also { bytes = it } != -1 && !fileTransferCancel) {
    //                 val chunk = if (bytes < CHUNK_SIZE) buffer.copyOf(bytes) else buffer
    //                 val url = URL("$pawUrl/api/upload_chunk/$fileId/$partNum")
    //                 val conn = url.openConnection() as HttpURLConnection
    //                 conn.doOutput = true
    //                 conn.requestMethod = "POST"
    //                 conn.setRequestProperty("Authorization", "Bearer $secretToken")
    //                 conn.setRequestProperty("Content-Type", "application/octet-stream")
    //                 conn.outputStream.use { os -> os.write(chunk) }
    //                 conn.responseCode
    //                 conn.disconnect()
    //
    //                 sent += bytes
    //                 _fileTransferProgress.value = TransferProgress(fileId, file.name, sent, fileSize, false)
    //                 ackTracker[fileId] = System.currentTimeMillis()
    //                 partNum++
    //             }
    //         }
    //
    //         if (!fileTransferCancel) {
    //             sendFileComplete(fileId)
    //             startAckWait(fileId)
    //         }
    //     } catch (e: Exception) {
    //         Log.e(TAG, "PAW file send failed", e)
    //     }
    // }

    private fun sendFileComplete(fileId: String) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "file_complete")
                put("file_id", fileId)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 10 秒未收到 ack 则重发 file_complete。
     */
    private fun startAckWait(fileId: String) {
        scope.launch {
            var retries = 0
            while (isActive && retries < 3) {
                delay(ACK_TIMEOUT_MS)
                if (!ackTracker.containsKey(fileId)) return@launch  // 已收到 ack
                retries++
                Log.i(TAG, "ACK 超时重发 file_complete ($retries) for $fileId")
                sendFileComplete(fileId)
            }
            // 仍然失败：放弃
            ackTracker.remove(fileId)
        }
    }

    // Task 10: 使用 receiveJob，不再 cancel sendJob，避免发送和接收互相 cancel
    // 改为流式下载：单次 HTTP GET 请求下载整个文件，支持断点续传
    private fun startReceiveFile(fileId: String, fileName: String, fileSize: Long) {
        receiveJob?.cancel()
        fileReceiveState[fileId] = FileReceiveState(fileId, fileName, fileSize)
        Log.i(TAG, "startReceiveFile(流式): fileId=$fileId, name=$fileName, size=$fileSize, receiveDir=$receiveDir")
        // 立即设置初始进度(0%)，让UI马上显示"接收中"状态（不依赖pageCache是否已创建）
        _fileTransferProgress.value = TransferProgress(fileId, fileName, 0, fileSize, true)
        _transferCompleted.value = false
        receiveJob = scope.launch {
            var conn: HttpURLConnection? = null
            try {
                fileTransferCancel = false
                transferPaused = false
                _transferPausedFromPc.value = false   // 清掉对端暂停显示，避免卡在「已暂停(对端)」
                // 保存恢复信息（PC→手机方向暂停后继续时断点续传）
                resumeInfo = ResumeInfo(fileId, fileName, fileSize)
                // 确保接收目录「可写」：Scoped Storage 下公共 Download 目录可能存在但不可写，
                // 只判 exists() 会误以为可用，导致后面 FileOutputStream 直接 EACCES。
                // 每次接收都实测一次，不可写就切换到应用专属外部目录。
                val cachedDir = receiveDir
                if (cachedDir == null || !isDirWritable(cachedDir)) {
                    receiveDir = resolveWritableReceiveDir()
                    Log.w(TAG, "startReceiveFile: 原接收目录不可写，改用 $receiveDir")
                }
                val dir = receiveDir
                if (dir == null) {
                    Log.e(TAG, "startReceiveFile: 找不到可写接收目录，放弃本次接收")
                    _transferFailed.tryEmit(CompletedTransfer(fileName, false))
                    showToast("接收失败：找不到可写的存储目录")
                    _fileTransferProgress.value = null
                    return@launch
                }
                dir.mkdirs()
                val outFile = File(dir, fileName)
                val progressFile = File(dir, "$fileName.progress")
                Log.i(TAG, "startReceiveFile: outFile=${outFile.absolutePath}, progressFile=${progressFile.absolutePath}")
                // 读取已接收的字节数（断点续传）
                var resumeOffset = 0L
                if (progressFile.exists()) {
                    try {
                        resumeOffset = progressFile.readText().trim().toLong()
                        if (resumeOffset > 0 && resumeOffset < fileSize && outFile.exists() && outFile.length() >= resumeOffset) {
                            Log.i(TAG, "startReceiveFile: 断点续传 offset=$resumeOffset")
                        } else {
                            resumeOffset = 0
                            progressFile.delete()
                            if (outFile.exists()) outFile.delete()
                        }
                    } catch (e: Exception) {
                        resumeOffset = 0
                        progressFile.delete()
                        if (outFile.exists()) outFile.delete()
                    }
                } else {
                    if (outFile.exists()) outFile.delete()
                }

                // 同 uploadStreamInternal：统一走 getBaseUrl()，
                // 否则 Cloudflare 通道会去连局域网 IP（异地取不到文件）。
                val base = getBaseUrl()
                val url = URL("$base/api/download_file/$fileId")
                Log.i(TAG, "startReceiveFile: 开始下载 $url, offset=$resumeOffset")
                LogUtil.connI("PC→手机 接收开始: $fileName($fileSize B) → ${dir.absolutePath}, offset=$resumeOffset")
                conn = url.openConnection() as HttpURLConnection
                currentConn = conn
                @Suppress("UNNECESSARY_NOT_NULL_ASSERTION")
                val c = conn!!
                c.connectTimeout = 5000
                c.readTimeout = 300000  // 5分钟，大文件需要长超时
                c.setRequestProperty("Authorization", "Bearer $secretToken")
                c.setRequestProperty("Connection", "close")  // 禁用keep-alive，避免流式传输卡死
                if (resumeOffset > 0) {
                    c.setRequestProperty("Range", "bytes=$resumeOffset-")
                }

                val code = c.responseCode
                Log.i(TAG, "startReceiveFile: responseCode=$code, channel=${_currentChannel.value}, contentLength=${c.contentLength}")
                if (code == 200 || code == 206) {
                    val state = fileReceiveState[fileId]
                    if (state == null) {
                        Log.e(TAG, "startReceiveFile: fileReceiveState[$fileId] 为 null，退出")
                        showToast("接收文件失败: 内部状态错误")
                        _fileTransferProgress.value = null
                        return@launch
                    }
                    Log.i(TAG, "startReceiveFile: 开始读取数据流")
                    var received = if (code == 206) resumeOffset else 0L
                    // 206 时追加写入，200 时覆盖写入
                    val fosMode = if (code == 206) true else false
                    var streamBroken = false
                    var lastProgressSave = 0L
                    try {
                        FileOutputStream(outFile, fosMode).use { fos ->
                            @Suppress("UNNECESSARY_NOT_NULL_ASSERTION")
                            conn!!.inputStream.use { ins ->
                                val buffer = ByteArray(65536)
                                var bytes: Int
                                while (ins.read(buffer).also { bytes = it } != -1 && !fileTransferCancel) {
                                    fos.write(buffer, 0, bytes)
                                    received += bytes
                                    state.received = received
                                    _fileTransferProgress.value = TransferProgress(fileId, fileName, received, fileSize, true)
                                    // 进度文件按 500ms 节流写入（每 64KB 全量重写会放大磁盘 IO）
                                    val nowMs = System.currentTimeMillis()
                                    if (nowMs - lastProgressSave >= 500 || received >= fileSize) {
                                        lastProgressSave = nowMs
                                        try { progressFile.writeText(received.toString()) } catch (_: Exception) {}
                                    }
                                    // 同步更新通知中的进度条（节流在 updateFileTransferNotification 内部）
                                    updateFileTransferNotification(fileName, received, fileSize)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        // 流中断（暂停/取消/网络异常）：记录状态，不当作错误
                        streamBroken = true
                        Log.w(TAG, "startReceiveFile: 流中断 received=$received/$fileSize, cancel=$fileTransferCancel, paused=$transferPaused, err=${e.message}")
                        LogUtil.connW("PC→手机 流中断: received=$received/$fileSize err=${e.message}")
                        // 确保已接收字节写入 .progress 供断点续传
                        try { progressFile.writeText(received.toString()) } catch (_: Exception) {}
                        // 一个字节都没收到 → 失败在「创建/写入文件」阶段（例如目录不可写），
                        // 这不是暂停。直接把原因说出来，避免又被误显示成「已暂停」而查不出病因。
                        if (received == 0L) {
                            showToast("接收失败：${e.message ?: "无法写入 ${dir.absolutePath}"}")
                        }
                    }
                    Log.i(TAG, "startReceiveFile: 数据流结束, received=$received/$fileSize, cancel=$fileTransferCancel, paused=$transferPaused, streamBroken=$streamBroken")
                    LogUtil.connI("PC→手机 数据流结束: received=$received/$fileSize cancel=$fileTransferCancel paused=$transferPaused broken=$streamBroken")

                    if (fileTransferCancel && !transferPaused) {
                        // 真正取消（非暂停）：清空进度，删除不完整的文件
                        Log.w(TAG, "startReceiveFile: 传输被取消，删除不完整文件")
                        _transferFailed.tryEmit(CompletedTransfer(fileName, false))
                        try {
                            if (outFile.exists()) outFile.delete()
                            if (progressFile.exists()) progressFile.delete()
                        } catch (e: Exception) {
                            Log.w(TAG, "删除不完整文件失败: ${e.message}")
                        }
                        _fileTransferProgress.value = null
                        cancelFileTransferNotification()
                    } else if (transferPaused) {
                        // 暂停：保留进度状态和 resumeInfo，UI 显示"已暂停"，不清空进度
                        Log.i(TAG, "startReceiveFile: 传输已暂停，保留进度 received=$received/$fileSize")
                        // 更新 resumeInfo 的 offset 供继续时使用
                        resumeInfo?.resumeOffset = received
                        // 确保进度显示当前已接收量
                        _fileTransferProgress.value = TransferProgress(fileId, fileName, received, fileSize, true)
                        // 通知显示"已暂停"状态（仍 ongoing）
                        updateFileTransferNotification(fileName, received, fileSize, paused = true)
                    } else if (received >= fileSize) {
                        // 正常完成。分两步：先落到「可写的暂存目录」（保证断点续传能随机写），
                        // 收完后再发布到系统 Download（走 MediaStore），然后删掉暂存副本——
                        // 这样文件在系统 Download 里任何文件管理器都能看到，又不长期占两份空间。
                        progressFile.delete()
                        resumeInfo = null
                        sendAck(fileId)
                        Log.i(TAG, "startReceiveFile: 下载完成, received=$received")
                        LogUtil.connI("PC→手机 接收完成: $fileName ($received B)")
                        val published: String? =
                            if (isPublicDownloadDir(dir)) null else publishToPublicDownload(outFile, fileName)
                        if (published != null) {
                            try { outFile.delete() } catch (_: Exception) {}
                            try { progressFile.delete() } catch (_: Exception) {}
                            LogUtil.connI("PC→手机 已发布到系统 Download: $published")
                            showToast("已保存到 Download: $published")
                        } else {
                            showToast("文件接收完成: $fileName → ${outFile.absolutePath}")
                        }
                        _transferCompleted.value = true
                        // 本地那份文件：已发布到系统 Download 就给 content:// Uri（暂存副本已删），
                        // 否则给暂存文件路径。传输历史用它做缩略图 / 单击打开 / 长按重新上传。
                        val localForHistory = if (published == null) {
                            outFile.absolutePath
                        } else {
                            findPublicDownloadUri(published)?.toString() ?: ""
                        }
                        _completedTransfer.tryEmit(
                            CompletedTransfer(published ?: fileName, false, localForHistory)
                        )
                        // 「下载并打开」：这次是手机自己点名要的文件 → 收完自动打开
                        if (autoOpenAfterReceiveFileId == fileId) {
                            autoOpenAfterReceiveFileId = null
                            // published 非空说明已发布到系统 Download（名字可能被改成 xxx(1).ext），
                            // 这时按发布后的名字去 MediaStore 找；否则直接用刚收下的本地文件
                            emitAutoOpen(published ?: fileName, if (published == null) outFile else null)
                        }
                        _fileTransferProgress.value = null
                        // ⚠️ 完成前**强制**补一次 100% 的通知更新（2026-10-20）：
                        //    updateFileTransferNotification 有 400ms 节流，小文件会在
                        //    最后一次常规更新之前就传完 → 通知栏进度条停在 30% 之类的值。
                        try {
                            updateFileTransferNotification(fileName, fileSize, fileSize, paused = false, force = true)
                        } catch (_: Exception) {}
                        // M1/S4: 只在应用不在前台时显示系统通知，前台仅用Toast即可
                        val ctx = context
                        if (ctx != null && !isAppInForeground(ctx)) {
                            completeFileTransferNotification(fileName)
                        }
                    } else {
                        // 流提前结束（对端截断/网络异常）：先自动断点续传重试，别直接卡「已暂停」
                        if (!fileTransferCancel && !transferPaused && receiveAutoRetry < 3 && received > 0) {
                            receiveAutoRetry++
                            Log.w(TAG, "下载提前结束，自动续传 $receiveAutoRetry/3 received=$received/$fileSize")
                            try { progressFile.writeText(received.toString()) } catch (_: Exception) {}
                            resumeInfo = ResumeInfo(fileId, fileName, fileSize).apply { resumeOffset = received }
                            showToast("连接中断，正在自动续传… ($receiveAutoRetry/3)")
                            mainHandler.postDelayed({
                                if (!fileTransferCancel && !transferPaused) {
                                    startReceiveFile(fileId, fileName, fileSize)
                                }
                            }, 600)
                            return@launch
                        }
                        // 流中断但未取消/暂停（可能是对端暂停但消息未到达，或网络异常）
                        // 视为暂停处理：保留进度和 resumeInfo，等待对端的 resume/cancel 消息
                        // 不弹"中断"Toast，避免暂停被误显示为中断
                        Log.w(TAG, "startReceiveFile: 流中断未取消/暂停，视为暂停 received=$received/$fileSize")
                        resumeInfo?.resumeOffset = received
                        _fileTransferProgress.value = TransferProgress(fileId, fileName, received, fileSize, true)
                        updateFileTransferNotification(fileName, received, fileSize, paused = true)
                        armTransferStallWatchdog()   // 30s 后对端仍无动作则自动判定中断
                    }
                } else {
                    Log.e(TAG, "startReceiveFile: 下载失败 responseCode=$code")
                    showToast("接收文件失败: HTTP $code")
                    _fileTransferProgress.value = null
                    cancelFileTransferNotification()
                }
            } catch (e: Exception) {
                // 暂停/取消导致的 Socket closed 等异常不算错误
                if (transferPaused || fileTransferCancel) {
                    Log.w(TAG, "File receive interrupted (paused/cancelled): ${e.message}")
                } else {
                    Log.e(TAG, "File receive failed", e)
                    showToast("接收文件异常: ${e.message}")
                    _fileTransferProgress.value = null
                    cancelFileTransferNotification()
                }
            } finally {
                try { conn?.disconnect() } catch (e: Exception) {}
                currentConn = null
                fileReceiveState.remove(fileId)
            }
        }
    }

    /** 在主线程显示Toast */
    private fun showToast(msg: String) {
        val ctx = context ?: return
        mainHandler.post {
            android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    // downloadChunk 已废弃（改为流式下载），保留空函数避免编译错误
    @Suppress("UNUSED_PARAMETER")
    private suspend fun downloadChunk(fileId: String, partNum: Int): ByteArray? {
        return null
    }

    private fun completeFileReceive(fileId: String) {
        cancelTransferStallWatchdog()
        _fileTransferProgress.value = null
        fileReceiveState.remove(fileId)
    }

    /**
     * sendAck 改为发送 file_complete（与协议一致）。
     */
    private fun sendAck(fileId: String) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "file_complete")
                put("file_id", fileId)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /** 向 PC 发送传输控制消息（pause/resume/cancel） */
    private fun sendTransferControl(ctrl: String) {
        // 待确认接收阶段也要能带上 file_id（否则 PC 端收不到"手机拒绝了哪个文件"）
        val fileId = resumeInfo?.fileId ?: pendingSend?.fileId
            ?: pendingFileTransfer?.fileId ?: ""
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "transfer_control")
                put("ctrl", ctrl)
                put("file_id", fileId)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
        Log.i(TAG, "发送 transfer_control: ctrl=$ctrl, fileId=$fileId")
    }

    fun cancelTransfer() {
        cancelTransferStallWatchdog()
        fileTransferCancel = true
        transferPaused = false
        _transferPausedFromPc.value = false
        _transferCompleted.value = false
        // 强制中断当前 HTTP 连接
        try { currentConn?.disconnect() } catch (e: Exception) {}
        // 通知 PC 取消
        sendTransferControl("cancel")
        // Task 10: 分别 cancel 发送和接收 Job
        sendJob?.cancel()
        receiveJob?.cancel()
        resumeInfo = null
        pendingSend = null
        _fileTransferProgress.value = null
        // 同步移除文件接收通知
        cancelFileTransferNotification()
    }

    /** 暂停当前传输（中断HTTP连接，流式循环会检测 fileTransferCancel 并退出） */
    fun pauseTransfer() {
        fileTransferCancel = true
        transferPaused = true
        _transferPausedFromPc.value = true
        // 强制中断当前 HTTP 连接，避免缓冲区继续传输导致速度还在变
        try { currentConn?.disconnect() } catch (e: Exception) {}
        // 通知 PC 暂停
        sendTransferControl("pause")
    }

    /** 继续暂停的传输：通知 PC resume 后重新发起上传/下载（从头重发） */
    fun resumeTransfer() {
        cancelTransferStallWatchdog()
        transferPaused = false
        fileTransferCancel = false
        _transferPausedFromPc.value = false
        // 通知 PC resume（PC 端会重置 file_transfer_cancel）
        sendTransferControl("resume")
        // 用 resumeInfo 重新发起传输
        val info = resumeInfo
        if (info != null) {
            scope.launch {
                // 延迟 500ms，确保 PC 端先收到 resume 消息并重置 file_transfer_cancel
                delay(500)
                when {
                    info.file != null -> sendFileWifi(info.fileId, info.file, info.fileSize)
                    info.uri != null -> sendFileWifiFromUri(info.fileId, info.uri, info.fileName, info.fileSize)
                    else -> {
                        // PC→手机方向：重新触发下载
                        startReceiveFile(info.fileId, info.fileName, info.fileSize)
                    }
                }
            }
        } else {
            Log.w(TAG, "resumeTransfer: 没有 resumeInfo，无法恢复")
        }
    }

    /** 当前是否处于暂停状态（供 UI 查询） */
    fun isTransferPaused(): Boolean = transferPaused

    // ── 传输中断自愈看门狗 ──
    // 流异常中断被"视为暂停"后，若 30 秒内对端既不 resume 也不 cancel
    // （电脑端崩溃/断网没发消息），自动清状态，避免 UI 永远卡在「已暂停(对端)」。
    private var transferStallRunnable: Runnable? = null

    private fun cancelTransferStallWatchdog() {
        transferStallRunnable?.let { mainHandler.removeCallbacks(it) }
        transferStallRunnable = null
    }

    private fun armTransferStallWatchdog() {
        cancelTransferStallWatchdog()
        val r = Runnable {
            transferStallRunnable = null
            if (fileTransferCancel || transferPaused) return@Runnable   // 真暂停/取消由对端消息管理
            Log.w(TAG, "传输中断自愈: 30s 无对端恢复，清除暂停状态")
            transferPaused = false
            _transferPausedFromPc.value = false
            resumeInfo = null
            _fileTransferProgress.value = null
            cancelFileTransferNotification()
            showToast("传输已中断，请在电脑端重新发送")
        }
        transferStallRunnable = r
        mainHandler.postDelayed(r, 30_000L)
    }

    /** 重置取消标志，供继续传输前调用 */
    fun resetTransferCancel() {
        fileTransferCancel = false
    }

    /** 获取接收目录路径（用于通知显示） */
    fun getReceiveDirPath(): String? {
        return receiveDir?.absolutePath
    }

    private fun autoInstallApk(path: String) {
        scope.launch {
            try {
                val file = java.io.File(path)
                if (!file.exists()) {
                    // 尝试在 Received 目录查找
                    val receivedFile = java.io.File(receiveDir, path.substringAfterLast("/"))
                    if (receivedFile.exists()) {
                        doInstallApk(receivedFile)
                    } else {
                        Log.e(TAG, "APK file not found: $path")
                    }
                } else {
                    doInstallApk(file)
                }
            } catch (e: Exception) {
                Log.e(TAG, "autoInstallApk failed", e)
            }
        }
    }

    /**
     * 安装已传完的 APK。
     *
     * 需求：**「扔给系统安装器」** —— 主体走系统安装器（`ACTION_VIEW`），
     * 不再拿 `pm install` 去静默装。
     *
     * 为什么改（原来先试 pm 静默、失败才回退）：
     *   · `pm install` 要 root 或 shell 权限，普通手机上基本必然失败，
     *     白等一次 `waitFor()`（阻塞在 IO 线程上）才回退，用户感觉"点了半天没反应"；
     *   · 更要紧的是**静默安装绕过用户的知情与确认**，装了什么、要什么权限用户都看不到。
     *     交给系统安装器才有正常的权限列表和「安装」确认。
     * 所以顺序反过来：先系统安装器；只有在**确实装不了**（没有安装器 Activity）时，
     * 才退回去试一次 pm 静默装，尽量别让这一步彻底没结果。
     */
    private fun doInstallApk(file: java.io.File) {
        val ctx = context ?: return
        mainHandler.post {
            val handedOff = try {
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    ctx, "${ctx.packageName}.fileprovider", file
                )
                intent.setDataAndType(uri, "application/vnd.android.package-archive")
                intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                Log.i(TAG, "APK handed to system installer: ${file.name}")
                android.widget.Toast.makeText(
                    ctx, "开始安装: ${file.name}\n请在系统安装器中确认", android.widget.Toast.LENGTH_LONG
                ).show()
                true
            } catch (e: Exception) {
                // 没有可处理 apk 的 Activity（精简系统 / 厂商裁剪）才会走到这里
                Log.e(TAG, "system installer unavailable, falling back to pm install", e)
                false
            }
            if (!handedOff) installApkViaPm(ctx, file)
        }
    }

    /** 兜底：系统安装器起不来时，尽量用 pm 静默装一次（多数机器会失败，仅作最后手段）。 */
    private fun installApkViaPm(ctx: android.content.Context, file: java.io.File) {
        scope.launch {
            try {
                if (!isAdbAvailable()) {
                    android.widget.Toast.makeText(
                        ctx, "无法拉起系统安装器，请手动安装: ${file.name}",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                val result = Runtime.getRuntime()
                    .exec(arrayOf("sh", "-c", "pm install -r -t ${file.absolutePath}")).waitFor()
                mainHandler.post {
                    if (result == 0) {
                        android.widget.Toast.makeText(ctx, "已安装: ${file.name}", android.widget.Toast.LENGTH_SHORT).show()
                    } else {
                        android.widget.Toast.makeText(
                            ctx, "安装失败，请手动安装: ${file.name}", android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "pm install fallback failed", e)
                mainHandler.post {
                    android.widget.Toast.makeText(
                        ctx, "安装失败，请手动安装: ${file.name}", android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * 通用 action 发送方法（save.md 功能18 等）
     * @param action action 名称，如 "run_as_admin"
     * @param extra 额外字段
     */
    fun sendAction(action: String, extra: Map<String, Any> = emptyMap()) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", action)
                for ((k, v) in extra) {
                    when (v) {
                        is String -> put(k, v)
                        is Number -> put(k, v)
                        is Boolean -> put(k, v)
                    }
                }
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    // ============================== 电脑画面拉取（save.md 功能7 电脑→手机）==============================

    /**
     * 启动轮询拉取电脑画面 JPEG 帧
     * @param controlMode true=操控模式（点击发送指令），false=预览模式
     */
    fun startPcFramePolling(controlMode: Boolean) {
        pcFrameControlMode = controlMode
        pcFrameJob?.cancel()
        pcFrameJob = scope.launch {
            val baseUrl = getBaseUrl()
            while (isActive) {
                try {
                    val resp = client?.get("$baseUrl/api/frame") {
                        timeout { requestTimeoutMillis = 3000 }
                    }
                    if (resp?.status == HttpStatusCode.OK) {
                        val bytes = resp.readBytes()
                        if (bytes.isNotEmpty()) {
                            _pcFrame.emit(bytes)
                        }
                        // 解析电脑鼠标归一化坐标
                        try {
                            val cx = resp.headers["X-Cursor-X"]?.toFloatOrNull()
                            val cy = resp.headers["X-Cursor-Y"]?.toFloatOrNull()
                            if (cx != null && cy != null) {
                                _pcCursorPos.emit(Pair(cx, cy))
                            }
                        } catch (_: Exception) {}
                    }
                } catch (e: Exception) {
                    // 超时或错误，继续轮询
                }
                // 60fps轮询间隔
                delay(16)
            }
        }
    }

    fun stopPcFramePolling() {
        pcFrameJob?.cancel()
        pcFrameJob = null
    }

    /** 判断电脑画面拉取是否正在进行 */
    fun isPcFramePolling(): Boolean = pcFrameJob?.isActive == true

    // ============================== 电脑音频拉取与播放 ===============================

    private var pcAudioJob: kotlinx.coroutines.Job? = null
    private var pcAudioTrack: android.media.AudioTrack? = null
    private val pcAudioSampleRate = 48000

    // 电脑声音媒体通知状态（media_info 推送时更新）
    @Volatile var pcMediaNotifShown = false
    @Volatile var pcMediaPlaying = true
    private var pcMediaTitle = "电脑声音"
    private var pcMediaArtist = "正在播放电脑音频"
    private var pcMediaCover: ByteArray? = null

    // 封面解码缓存：同一张封面只解码一次。
    // 原先每次刷新通知都重新 decodeByteArray 一张**全尺寸**位图（封面可能有上千像素），
    // 是通知栏封面出现慢、刷新时掉帧的直接原因。这里按内容 hash 判重 + 按需降采样。
    private var pcMediaCoverBmp: android.graphics.Bitmap? = null
    private var pcMediaCoverBmpKey = 0

    /** 解码通知栏封面：命中缓存直接复用；未命中则降采样解码（最长边 ≤512px）。 */
    private fun decodePcMediaCover(): android.graphics.Bitmap? {
        val data = pcMediaCover ?: return null
        if (data.isEmpty()) return null
        val key = data.contentHashCode()
        pcMediaCoverBmp?.let { if (pcMediaCoverBmpKey == key && !it.isRecycled) return it }
        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            var sample = 1
            var longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest / sample > 512) sample *= 2
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, opts)
            if (bmp != null) {
                pcMediaCoverBmp?.recycle()
                pcMediaCoverBmp = bmp
                pcMediaCoverBmpKey = key
            }
            bmp
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 启动轮询拉取电脑音频 PCM 数据并播放
     */
    fun startPcAudioPolling() {
        stopPcAudioPolling()
        // 开始播放电脑声音时弹出媒体样式通知（显示电脑当前曲目，可控制播放/暂停/切歌）
        showPcMediaNotification()
        // 初始化 AudioTrack 用于播放
        val bufSize = android.media.AudioTrack.getMinBufferSize(
            pcAudioSampleRate, android.media.AudioFormat.CHANNEL_OUT_STEREO,
            android.media.AudioFormat.ENCODING_PCM_16BIT
        )
        try {
            pcAudioTrack = android.media.AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAudioFormat(android.media.AudioFormat.Builder()
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(pcAudioSampleRate)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_STEREO)
                    .build())
                .setBufferSizeInBytes(maxOf(bufSize, 4096))
                .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                .build()
            pcAudioTrack?.play()
        } catch (e: Exception) {
            Log.e(TAG, "AudioTrack init failed", e)
        }
        pcAudioJob = scope.launch {
            // 电脑→手机声音传输走独立端口 5435（与 58627 主服务解耦）
            val audioBaseUrl = getBaseUrl().replace(Regex("(?<=:)58627"), "5435")
            while (isActive) {
                try {
                    val resp = client?.get("$audioBaseUrl/api/audio") {
                        timeout { requestTimeoutMillis = 2000 }
                    }
                    if (resp?.status == HttpStatusCode.OK) {
                        val bytes = resp.readBytes()
                        if (bytes.isNotEmpty()) {
                            // 电脑已发送立体声 48k int16，直接写入 AudioTrack（不再做单声道→双声道复制）
                            pcAudioTrack?.write(bytes, 0, bytes.size, android.media.AudioTrack.WRITE_NON_BLOCKING)
                        }
                    }
                } catch (e: Exception) {
                    // 超时或错误，继续轮询
                }
                delay(30)
            }
        }
    }

    fun stopPcAudioPolling() {
        pcAudioJob?.cancel()
        pcAudioJob = null
        try {
            pcAudioTrack?.stop()
            pcAudioTrack?.release()
        } catch (_: Exception) {}
        pcAudioTrack = null
        cancelPcMediaNotification()
    }

    fun isPcAudioPolling(): Boolean = pcAudioJob?.isActive == true

    // ============================== 电脑声音媒体通知 ==============================

    private fun buildPcMediaNotification(ctx: Context): android.app.Notification {
        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            ctx, 88890, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        fun mediaPi(action: String, code: Int): PendingIntent {
            val i = Intent(ctx, MediaNotificationReceiver::class.java).apply { this.action = action }
            return PendingIntent.getBroadcast(
                ctx, code, i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        // 干净的标准音乐通知（无大图专辑封面，仅左侧小缩略图）：标题 + 艺术家 + 三个控制按钮
        val b = NotificationCompat.Builder(ctx, "phonehub_pc_media")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(pcMediaTitle)
            .setContentText(pcMediaArtist)
            .setContentIntent(contentPi)
            .setShowWhen(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setPriority(NotificationCompat.PRIORITY_MAX)   // 强制置顶
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        // 有封面时显示为左侧小缩略图（非展开大图，保持简洁样式）
        // 走 decodePcMediaCover()：同一张封面复用已解码位图，避免每次 notify 都全尺寸重解码
        decodePcMediaCover()?.let { bmp ->
            try { b.setLargeIcon(bmp) } catch (_: Exception) {}
        }
        b.addAction(android.R.drawable.ic_media_previous, "上一曲",
            mediaPi(MediaNotificationReceiver.ACTION_PREV, 88891))
        // 播放/暂停：与「远程控制」页同一个逻辑（发 media_play_pause 控制电脑端媒体）
        b.addAction(
            if (pcMediaPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            if (pcMediaPlaying) "暂停" else "播放",
            mediaPi(MediaNotificationReceiver.ACTION_TOGGLE, 88892))
        b.addAction(android.R.drawable.ic_media_next, "下一曲",
            mediaPi(MediaNotificationReceiver.ACTION_NEXT, 88893))
        // 停止/开启播放：控制手机端是否收听电脑声音（与页面大按钮一致），电脑端音乐不受影响
        b.addAction(android.R.drawable.ic_media_pause, "停止播放",
            mediaPi(MediaNotificationReceiver.ACTION_STOP_LISTEN, 88894))
        b.addAction(android.R.drawable.ic_media_play, "开启播放",
            mediaPi(MediaNotificationReceiver.ACTION_START_LISTEN, 88895))
        return b.build()
    }

    /** 开始播放电脑声音时弹出媒体通知（IMPORTANCE_LOW，不打扰） */
    fun showPcMediaNotification() {
        try {
            val ctx = context ?: return
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                "phonehub_pc_media", "电脑声音播放", NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "播放电脑声音时显示当前曲目，可控制播放/暂停/切歌"
                // 高重要度用于置顶/悬浮，但关闭声音与震动避免打扰
                setSound(null, null)
                enableVibration(false)
            }
            mgr.createNotificationChannel(channel)
            pcMediaNotifShown = true
            mgr.notify(PC_MEDIA_NOTIF_ID, buildPcMediaNotification(ctx))
        } catch (e: Exception) {
            Log.e(TAG, "显示电脑声音媒体通知失败", e)
        }
    }

    /** media_info 推送后刷新通知内容（曲目/封面/播放状态） */
    fun updatePcMediaNotification() {
        if (!pcMediaNotifShown) return
        try {
            val ctx = context ?: return
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.notify(PC_MEDIA_NOTIF_ID, buildPcMediaNotification(ctx))
        } catch (e: Exception) {
            Log.e(TAG, "更新电脑声音媒体通知失败", e)
        }
    }

    fun cancelPcMediaNotification() {
        pcMediaNotifShown = false
        try {
            val ctx = context ?: return
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(PC_MEDIA_NOTIF_ID)
        } catch (_: Exception) {}
    }

    // ============================== 电脑声音后台保活锁 ==============================

    private var pcAudioWakeLock: android.os.PowerManager.WakeLock? = null
    private var pcAudioWifiLock: android.net.wifi.WifiManager.WifiLock? = null

    /**
     * 电脑声音播放期间持有 唤醒锁 + WiFi 锁：
     * 防止切后台/息屏后 CPU 休眠、WiFi 省电导致 WebSocket 断流、音频停播。
     */
    // 手机端「电脑声音实时收听」状态（与投屏互斥，防止扬声器啸叫）
    @Volatile
    private var pcAudioWebPlaying = false

    fun isPcAudioWebPlaying(): Boolean = pcAudioWebPlaying

    fun setPcAudioWebPlaying(on: Boolean) {
        pcAudioWebPlaying = on
    }

    @Suppress("DEPRECATION")
    fun setPcAudioKeepAlive(active: Boolean) {
        try {
            if (active) {
                val ctx = context ?: return
                if (pcAudioWakeLock?.isHeld != true) {
                    val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                    val wl = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "PhoneHub:PcAudio")
                    wl.setReferenceCounted(false)
                    wl.acquire()
                    pcAudioWakeLock = wl
                }
                if (pcAudioWifiLock?.isHeld != true) {
                    val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE)
                        as android.net.wifi.WifiManager
                    val lock = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        wm.createWifiLock(
                            android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "PhoneHub:PcAudioWifi")
                    } else {
                        wm.createWifiLock(
                            android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PhoneHub:PcAudioWifi")
                    }
                    lock.setReferenceCounted(false)
                    lock.acquire()
                    pcAudioWifiLock = lock
                }
            } else {
                try { if (pcAudioWakeLock?.isHeld == true) pcAudioWakeLock?.release() } catch (_: Exception) {}
                pcAudioWakeLock = null
                try { if (pcAudioWifiLock?.isHeld == true) pcAudioWifiLock?.release() } catch (_: Exception) {}
                pcAudioWifiLock = null
            }
        } catch (e: Exception) {
            Log.e(TAG, "电脑声音保活锁设置失败", e)
        }
    }

    /** 网页实时媒体信息 → 刷新电脑声音通知（标题/艺术家/封面），使通知跟随当前播放的歌曲 */
    @Suppress("UNUSED_PARAMETER")  // album/status 为 JS 桥接契约保留，暂未被消费
    fun updatePcMediaFromWeb(title: String, artist: String, album: String,
                             coverDataUrl: String, status: String) {
        val displayTitle = title.ifEmpty { "未检测到媒体播放" }
        val displayArtist = if (artist.isNotEmpty()) artist else "电脑声音播放"
        pcMediaTitle = displayTitle
        pcMediaArtist = displayArtist

        // 音频 WebView 是电脑声音的另一条媒体信息来源。合并页面后，
        // 这里不能只更新通知栏字段，还必须同步远程控制页使用的 StateFlow；
        // 否则 JS 桥收到了封面，原生 ImageView 永远拿不到。
        _mediaInfo.value = if (artist.isNotEmpty()) {
            if (album.isNotEmpty()) "$title - $artist · $album" else "$title - $artist"
        } else {
            displayTitle
        }
        if (coverDataUrl.isNotEmpty()) {
            try {
                val comma = coverDataUrl.indexOf(',')
                val b64 = if (comma >= 0) coverDataUrl.substring(comma + 1) else coverDataUrl
                val coverBytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                pcMediaCover = coverBytes
                _mediaThumbnail.value = coverBytes
            } catch (_: Exception) {
                pcMediaCover = null
                _mediaThumbnail.value = null
            }
        } else {
            pcMediaCover = null
            _mediaThumbnail.value = null
        }
        if (pcMediaNotifShown) updatePcMediaNotification()
    }

    // ============================== 电脑摄像头画面拉取（save.md 功能8）==============================

    /**
     * 启动轮询拉取电脑摄像头 JPEG 帧
     */
    fun startPcCameraPolling() {
        pcCameraJob?.cancel()
        pcCameraJob = scope.launch {
            val ip = pcIp ?: DEFAULT_IP
            val baseUrl = if (isAdbAvailable() && _currentChannel.value == ChannelType.ADB) {
                "http://127.0.0.1:$connectPort"
            } else {
                "http://$ip:$connectPort"
            }
            // 帧序号：带上 ?since= 让电脑端在没有新帧时直接回 204。
            // 原先固定 10fps 轮询且每轮都重发整帧 —— 手机端最多只能看到 10fps（很卡），
            // 而且同一帧被反复下载。现在可以高频轮询，只在真有新帧时才收数据。
            var lastSeq = -1
            var seqSupported = true
            while (isActive) {
                try {
                    val resp = client?.get("$baseUrl/api/camera_frame?since=$lastSeq") {
                        timeout { requestTimeoutMillis = 3000 }
                    }
                    if (resp?.status == HttpStatusCode.OK) {
                        val seqHeader = resp.headers["X-Frame-Seq"]
                        if (seqHeader != null) {
                            seqHeader.toIntOrNull()?.let { lastSeq = it }
                        } else {
                            // 电脑端是旧版本（不带序号）→ 退回慢轮询，避免反复下载同一帧
                            seqSupported = false
                        }
                        val bytes = resp.readBytes()
                        if (bytes.isNotEmpty()) {
                            // tryEmit 而不是 emit：消费端（解码+显示）偶尔慢时宁可丢掉这一帧，
                            // 也不要阻塞轮询协程导致后续帧一起变旧 —— 实时预览里"新"比"全"重要。
                            _pcCameraFrame.tryEmit(bytes)
                        }
                    }
                    // 204 = 没有比 lastSeq 更新的帧，什么都不用做
                } catch (e: Exception) {
                    // 超时或错误，继续轮询
                }
                // 约 25fps 轮询（新帧到得更及时、画面更顺）；旧版电脑端退回 10fps
                delay(if (seqSupported) 40 else 100)
            }
        }
    }

    fun stopPcCameraPolling() {
        pcCameraJob?.cancel()
        pcCameraJob = null
    }

    /** 判断电脑摄像头拉取是否正在进行 */
    fun isPcCameraPolling(): Boolean = pcCameraJob?.isActive == true

    // ============================== 应用列表 ==============================

    private fun handleAppListRequest() {
        scope.launch {
            try {
                val pm = context?.packageManager ?: return@launch
                val infos = pm.getInstalledApplications(0)
                val arr = buildJsonArray {
                    for (info in infos) {
                        addJsonObject {
                            put("name", pm.getApplicationLabel(info).toString())
                            put("package", info.packageName)
                            put("system", (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
                            // 有没有启动入口。控制面板的「应用启动器」只列能启动的 ——
                            // getInstalledApplications 会把没有 Activity 的系统服务也带出来，
                            // 那些点了没反应。电脑端据此过滤（2026-10-07 加）。
                            put("launchable",
                                pm.getLaunchIntentForPackage(info.packageName) != null)
                            put("version", try {
                                pm.getPackageInfo(info.packageName, 0).versionName ?: ""
                            } catch (e: Exception) { "" })
                            // APK 大小（字节）
                            put("size", try {
                                java.io.File(info.sourceDir).length()
                            } catch (e: Exception) { 0L })
                            // 安装时间（毫秒时间戳）
                            put("install_time", try {
                                pm.getPackageInfo(info.packageName, 0).firstInstallTime
                            } catch (e: Exception) { 0L })
                        }
                    }
                }
                val msg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "app_list")
                        put("apps", arr)
                    }
                }
                sendRaw(msg.toString())
            } catch (e: Exception) {
                Log.e(TAG, "App list failed", e)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun handleAppUninstallRequest(pkg: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val intent = android.content.Intent(android.content.Intent.ACTION_DELETE,
                    android.net.Uri.parse("package:$pkg"))
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context?.startActivity(intent)
                sendAction("app_uninstall_result", mapOf("package" to pkg, "success" to true))
            } catch (e: Exception) {
                sendAction("app_uninstall_result", mapOf("package" to pkg, "success" to false, "error" to (e.message ?: "")))
            }
        }
    }

    private fun handleAppApkRequest(pkg: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val pm = context?.packageManager ?: return@launch
                val appInfo = pm.getApplicationInfo(pkg, 0)
                val apkPath = appInfo.sourceDir
                if (apkPath != null && File(apkPath).exists()) {
                    sendFile(File(apkPath))
                } else {
                    sendAction("app_apk_result", mapOf("package" to pkg, "success" to false, "error" to "APK not found"))
                }
            } catch (e: Exception) {
                sendAction("app_apk_result", mapOf("package" to pkg, "success" to false, "error" to (e.message ?: "")))
            }
        }
    }

    // ============================== 文件管理 ==============================

    /**
     * 文件列表条目。
     * - 真实文件（有 MANAGE_EXTERNAL_STORAGE 时）：`path` 是文件系统绝对路径；
     * - MediaStore 虚拟目录：`path` 形如 `ms:image/DCIM/Camera`；
     * - MediaStore 文件：`path` 形如 `ms:uri:content://media/external/file/1234`，
     *   下载时据此用 ContentResolver 打开，避开 Scoped Storage 对直接路径的限制。
     */
    private data class FileEntry(
        val name: String,
        val path: String,
        val size: Long,
        val isDir: Boolean,
        val modified: Long
    )

    /** MediaStore 虚拟根：图片 / 视频 / 音频 / 下载 / 文档。零权限即可枚举。 */
    private fun mediaStoreRoots(): List<FileEntry> = listOf(
        FileEntry("图片", "ms:image", 0, true, 0),
        FileEntry("视频", "ms:video", 0, true, 0),
        FileEntry("音频", "ms:audio", 0, true, 0),
        FileEntry("下载", "ms:download", 0, true, 0),
        FileEntry("文档 / 其他", "ms:doc", 0, true, 0)
    )

    /** 是否是存储根目录（电脑端默认就是打开这里）。 */
    private fun isStorageRootPath(path: String): Boolean {
        val p = path.trim().trimEnd('/')
        if (p.isEmpty()) return true
        val roots = listOf(
            "/storage/emulated/0", "/sdcard",
            Environment.getExternalStorageDirectory()?.absolutePath?.trimEnd('/') ?: ""
        )
        return roots.any { it.isNotEmpty() && it == p }
    }

    /**
     * 用 MediaStore 枚举某一层目录。
     *
     * 路径形态：`ms:<bucket>` 或 `ms:<bucket>/<相对路径>`，bucket ∈ image/video/audio/download/doc。
     * 语义刻意做得很简单，避免出现「同一条目既像目录又像文件」的歧义：
     * - 在分类根（`ms:image`）：只列出下一级**目录**（来自 RELATIVE_PATH 的首段，如 DCIM、Pictures）；
     * - 在子目录（`ms:image/DCIM/Camera`）：列出该目录下的**文件**，以及更深一级的子目录。
     */
    private fun queryMediaStore(path: String): List<FileEntry> {
        val ctx = context ?: return emptyList()
        val out = ArrayList<FileEntry>()
        val body = path.removePrefix("ms:")
        val slash = body.indexOf('/')
        val bucket = if (slash >= 0) body.substring(0, slash) else body
        val sub = if (slash >= 0) body.substring(slash + 1).trim('/') else ""

        val collection = android.provider.MediaStore.Files.getContentUri("external")
        val proj = arrayOf(
            android.provider.MediaStore.MediaColumns._ID,
            android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
            android.provider.MediaStore.MediaColumns.SIZE,
            android.provider.MediaStore.MediaColumns.DATE_MODIFIED,
            android.provider.MediaStore.MediaColumns.RELATIVE_PATH
        )
        // 注意：MediaStore.Files.FileColumns 是 Java 嵌套接口，Kotlin 里不能把它当值赋给变量，
        // 只能逐处用全限定名访问其静态常量。
        val selection: String
        val selectionArgs: Array<String>
        when (bucket) {
            "image" -> {
                selection = "media_type=?"
                selectionArgs = arrayOf(
                    android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString())
            }
            "video" -> {
                selection = "media_type=?"
                selectionArgs = arrayOf(
                    android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString())
            }
            "audio" -> {
                selection = "media_type=?"
                selectionArgs = arrayOf(
                    android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO.toString())
            }
            "download" -> {
                selection = "relative_path LIKE ?"
                selectionArgs = arrayOf("Download%")
            }
            "doc" -> {
                selection = "media_type=?"
                selectionArgs = arrayOf(
                    android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE_NONE.toString())
            }
            else -> return emptyList()
        }

        val dirs = LinkedHashSet<String>()
        var cursor: android.database.Cursor? = null
        try {
            cursor = ctx.contentResolver.query(
                collection, proj, selection, selectionArgs,
                android.provider.MediaStore.MediaColumns.DATE_MODIFIED + " DESC"
            )
            while (cursor != null && cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val name = cursor.getString(1) ?: continue
                val size = cursor.getLong(2)
                val modified = cursor.getLong(3) * 1000L
                val rel = (cursor.getString(4) ?: "").trim('/')
                if (sub.isEmpty()) {
                    val seg = rel.substringBefore('/')
                    if (seg.isNotEmpty()) dirs.add(seg)
                } else if (rel == sub) {
                    val uri = android.content.ContentUris.withAppendedId(collection, id).toString()
                    out.add(FileEntry(name, "ms:uri:$uri", size, false, modified))
                } else if (rel.startsWith("$sub/")) {
                    val seg = rel.removePrefix("$sub/").substringBefore('/')
                    if (seg.isNotEmpty()) dirs.add(seg)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "queryMediaStore failed: $path", e)
        } finally {
            try {
                cursor?.close()
            } catch (_: Exception) {
            }
        }

        // 目录在前，文件在后（按修改时间倒序），与真实文件系统浏览的观感一致
        val result = ArrayList<FileEntry>()
        for (d in dirs.sorted()) {
            val childPath = if (sub.isEmpty()) "ms:$bucket/$d" else "ms:$bucket/$sub/$d"
            result.add(FileEntry(d, childPath, 0, true, 0))
        }
        result.addAll(out.sortedByDescending { it.modified })
        return result
    }

    /** 发送文件列表（通用条目版）。 */
    private fun sendFileListEntries(path: String, entries: List<FileEntry>) {
        scope.launch {
            try {
                val arr = buildJsonArray {
                    for (e in entries) {
                        addJsonObject {
                            put("name", e.name)
                            put("path", e.path)
                            put("size", e.size)
                            put("is_dir", e.isDir)
                            put("modified", e.modified)
                        }
                    }
                }
                val msg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "file_list")
                        put("path", path)
                        put("files", arr)
                    }
                }
                sendRaw(msg.toString())
            } catch (e: Exception) {
                Log.e(TAG, "sendFileListEntries failed", e)
            }
        }
    }

    /**
     * 处理来自PC端的文件列表请求。根据通道类型和权限状态，返回适当的结果：
     * - ADB通道：直接使用adb shell ls，不受存储权限限制
     * - MediaStore 虚拟路径（ms:…）：用 MediaStore 枚举，Android 10 零权限可用
     * - 真实路径 + 有 MANAGE_EXTERNAL_STORAGE：按文件系统浏览
     */
    private fun handleFileListRequest(path: String) {
        scope.launch {
            try {
                if (context == null) {
                    sendEmptyFileList(path, false)
                    return@launch
                }

                // 如果是ADB通道，直接使用shell命令，不受存储权限限制
                if (ConnectionManager._currentChannel.value == ChannelType.ADB) {
                    // ADB模式：可通过shell访问，不检查权限
                    val files = try {
                        // 通过adb shell获取文件列表
                        val output = execAdbShellCommand("ls -la ${path.replace(" ", "\\")}")
                        if (output.isNullOrEmpty()) emptyArray() else parseAdbOutput(output)
                    } catch (e: Exception) {
                        Log.w(TAG, "ADB shell list failed, trying Java File: ${e.message}")
                        // 回退到Java File（可能受权限限制）
                        File(path).listFiles() ?: emptyArray()
                    }
                    sendFileList(path, files)
                    return@launch
                }

                // WIFI/PAW 通道：
                // ① 虚拟根 / MediaStore 路径 → 走 MediaStore 枚举。
                //    为什么必须这样：Android 10 + targetSdk 36 强制 Scoped Storage，而
                //    MANAGE_EXTERNAL_STORAGE 是 Android 11+ 才存在的权限，本机恒为 false，
                //    旧逻辑只能降级去列公共 Download，目录一空电脑端就「看不到手机文件」。
                //    MediaStore 零权限、Android 10 可用，覆盖图片/视频/音频/下载/文档。
                if (path.isEmpty() || path == "/" || path == "ms:" || path == "ms:/") {
                    sendFileListEntries("ms:", mediaStoreRoots())
                    return@launch
                }
                if (path.startsWith("ms:")) {
                    sendFileListEntries(path, queryMediaStore(path))
                    return@launch
                }

                // ② 能真的读到公共存储（有 legacy 存储或 Android 11+ 的「所有文件访问」）
                //    → 按真实文件系统路径浏览，电脑端默认就是 /storage/emulated/0/
                var files: Array<File>? = null
                var usedPath = path

                if (hasStoragePermission()) {
                    val dir = File(path)
                    if (dir.exists() && dir.isDirectory) {
                        files = dir.listFiles()
                    } else {
                        Log.w(TAG, "Path $path exists/isDirectory false, trying fallback")
                    }
                }

                // 如果没有权限或路径无效，尝试公共目录作为降级方案
                if (files == null || files.isEmpty()) {
                    // 尝试使用标准的Download目录（不需要特殊权限即可访问公共媒体）
                    val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    if (downloadDir.exists() && downloadDir.isDirectory) {
                        Log.i(TAG, "Using fallback DOWNLOAD directory due to storage permission")
                        files = downloadDir.listFiles()
                        usedPath = downloadDir.absolutePath
                    }
                }

                if (files == null || files.isEmpty()) {
                    // 存储根目录也读不到（例如设备不支持 legacy 存储、又没有「所有文件访问」）
                    // → 降级为 MediaStore 媒体库，至少让电脑端看得到内容，而不是一片空白。
                    if (isStorageRootPath(path)) {
                        Log.i(TAG, "存储根目录不可读，降级为 MediaStore 媒体库")
                        sendFileListEntries("ms:", mediaStoreRoots())
                        return@launch
                    }
                    // 不再自动跳转系统设置页（避免每次连接都被弹到应用详情/设置页）
                    // 改为上报 need_storage_permission，由 PC 端显示「授予存储权限」按钮，用户点按才跳转
                    val needPerm = !hasStoragePermission()
                    sendEmptyFileList(usedPath, needPerm)
                    return@launch
                }

                sendFileList(usedPath, files)
            } catch (e: Exception) {
                    Log.e(TAG, "File list failed", e)
                    // 错误时也尝试发送空列表避免死锁
                    sendEmptyFileList(path, false)
                }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun execAdbShellCommand(command: String): String {
        // 简化的ADB shell命令执行，实际实现可能需要通过ADB连接
        // 这里作为一个stub，实际应与ADB通道集成
        return ""
    }

    private fun parseAdbOutput(@Suppress("UNUSED_PARAMETER") output: String): Array<File> {
        // 解析ls -la输出，返回File对象数组
        // 由于在协程中，实际应创建虚拟文件信息而非真实File对象
        return emptyArray()
    }

    private fun sendFileList(path: String, files: Array<File>) {
        scope.launch {
            try {
                val arr = buildJsonArray {
                    for (f in files) {
                        addJsonObject {
                            put("name", f.name)
                            put("path", f.absolutePath)
                            put("size", f.length())
                            put("is_dir", f.isDirectory)
                            put("modified", f.lastModified())
                        }
                    }
                }
                val msg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "file_list")
                        put("path", path)
                        put("files", arr)
                    }
                }
                sendRaw(msg.toString())
            } catch (e: Exception) {
                Log.e(TAG, "sendFileList failed", e)
            }
        }
    }

    private fun sendEmptyFileList(path: String, needStoragePermission: Boolean = false) {
        scope.launch {
            try {
                val msg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "file_list")
                        put("path", path)
                        put("files", buildJsonArray {})
                        put("need_storage_permission", needStoragePermission)
                    }
                }
                sendRaw(msg.toString())
            } catch (e: Exception) {
                Log.e(TAG, "sendEmptyFileList failed", e)
            }
        }
    }

    // Note: The original handleFileListRequest has been replaced with the above implementation that includes
    // permission checking, ADB channel handling, and fallback to public directories.

    private fun handleFileDelete(path: String, isDir: Boolean) {
        scope.launch {
            try {
                val f = File(path)
                if (isDir) f.deleteRecursively() else f.delete()
            } catch (e: Exception) {
                Log.e(TAG, "File delete failed", e)
            }
        }
    }

    private fun handleFileRename(oldPath: String, newPath: String) {
        scope.launch {
            try {
                File(oldPath).renameTo(File(newPath))
            } catch (e: Exception) {
                Log.e(TAG, "File rename failed", e)
            }
        }
    }

    private fun handleFileMkdir(path: String) {
        scope.launch {
            try {
                File(path).mkdirs()
            } catch (e: Exception) {
                Log.e(TAG, "File mkdir failed", e)
            }
        }
    }

    private fun handleFileCopy(src: String, dst: String, isDir: Boolean) {
        scope.launch {
            try {
                val srcFile = File(src)
                val dstFile = File(dst)
                if (isDir) {
                    srcFile.copyRecursively(dstFile, overwrite = true)
                } else {
                    srcFile.copyTo(dstFile, overwrite = true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "File copy failed", e)
            }
        }
    }

    private fun handleSendFileRequest(path: String) {
        scope.launch {
            try {
                // MediaStore 条目：path 形如 ms:uri:<contentUri>，用 ContentResolver 打开。
                // Scoped Storage 下公共目录里的非媒体文件不允许按真实路径读取，
                // 必须走 URI，否则会 EACCES（这也是「下载手机文件失败」的常见原因）。
                if (path.startsWith("ms:uri:")) {
                    val uriStr = path.removePrefix("ms:uri:")
                    if (uriStr.isNotEmpty()) {
                        sendFile(android.net.Uri.parse(uriStr), null)
                        return@launch
                    }
                }
                sendFile(File(path))
            } catch (e: Exception) {
                Log.e(TAG, "Send file request failed", e)
            }
        }
    }

    // ============================== 截图 ==============================

    /**
     * 缓存 MediaProjection token，供后台静默截图复用
     * 在 MainActivity/ScreenshotActivity 获取到授权后调用
     */
    fun cacheMediaProjectionToken(resultCode: Int, data: Intent) {
        cachedProjectionResultCode = resultCode
        // Intent 可安全持有，不会因 Activity 销毁而失效
        cachedProjectionData = data
        val ctx = context ?: return
        if (projectionManager == null) {
            projectionManager = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        }
        Log.d(TAG, "MediaProjection token 已缓存，可后台静默截图")
    }

    /**
     * Android 10+：授权后启动 mediaProjection 类型前台服务，再由服务创建 MediaProjection。
     * 只等待服务就绪；创建失败立即上报，不反复消费同一个授权 Intent（Android 14+ 仅限一次）。
     * 就绪与失败回调均在主线程执行。
     */
    fun attachScreenCaptureService(ctx: Context, resultCode: Int, data: Intent,
                                   onProjectionReady: () -> Unit,
                                   onFailure: ((String) -> Unit)? = null) {
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        if (ScreenCaptureService.isRunning && ScreenCaptureService.instance?.getProjection() != null) {
            mainHandler.post(onProjectionReady)
            return
        }
        // 注意：服务已存在时 start() 会重申前台状态而不是直接返回（见 ScreenCaptureService.start）。
        ScreenCaptureService.start(ctx)
        val maxAttempts = 25   // 最多等待 5 秒，仅等待前台服务启动。
        val retry = object : Runnable {
            var attempts = 0
            override fun run() {
                attempts++
                val startupFailure = ScreenCaptureService.startupFailure
                if (startupFailure != null) {
                    LogUtil.connE("ScreenCaptureService 启动失败: $startupFailure")
                    onFailure?.invoke(startupFailure)
                    return
                }
                val svc = ScreenCaptureService.instance
                // 不再用 foregroundStarted 当作放行条件：它只是本地标志位，
                // 能否通过由 startProjection 内部重申前台状态来决定。
                if (svc != null && ScreenCaptureService.isRunning) {
                    try {
                        svc.startProjection(resultCode, data)
                        check(svc.getProjection() != null) { "MediaProjection 创建失败" }
                    } catch (e: RuntimeException) {
                        LogUtil.connE("startProjection failed", e)
                        onFailure?.invoke(e.message ?: "MediaProjection 创建失败")
                        return
                    }
                    mainHandler.post(onProjectionReady)
                    return
                }
                if (attempts < maxAttempts) {
                    mainHandler.postDelayed(this, 200L)
                } else {
                    val reason = "屏幕采集前台服务未能在限定时间内就绪"
                    LogUtil.connE("attachScreenCaptureService 失败: $reason")
                    onFailure?.invoke(reason)
                }
            }
        }
        mainHandler.post(retry)
    }

    /**
     * 是否已缓存可用的 MediaProjection token
     */
    fun hasCachedProjectionToken(): Boolean {
        return cachedProjectionData != null && cachedProjectionResultCode != 0
    }

    /**
     * Android 10+ 只借用已就绪前台服务持有的投影，不能用缓存 token 绕过服务另建实例。
     * 低于 API 29 的系统保留原有 token 创建方式。
     */
    fun getCachedMediaProjection(): MediaProjection? {
        val ctx = context ?: return null
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            if (ScreenCaptureService.isRunning && ScreenCaptureService.foregroundStarted) {
                return ScreenCaptureService.instance?.getProjection()
            }
            Log.d(TAG, "getCachedMediaProjection: 投屏前台服务未就绪，返回 null")
            return null
        }

        val pm = projectionManager
            ?: (ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager)?.also { projectionManager = it }
            ?: return null
        val data = cachedProjectionData ?: return null
        return try {
            pm.getMediaProjection(cachedProjectionResultCode, data)
        } catch (e: RuntimeException) {
            Log.e(TAG, "getCachedMediaProjection failed", e)
            null
        }
    }

    fun triggerScreenshot() {
        val ctx = context ?: return
        // API 29+ 只能复用正在运行的投影；仅保存了旧授权不代表可以在后台重建服务。
        val canCapture = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            getCachedMediaProjection() != null
        } else {
            hasCachedProjectionToken()
        }
        if (canCapture) {
            scope.launch(Dispatchers.IO) {
                if (!performBackgroundScreenshot()) {
                    Log.w(TAG, "后台截图失败，回退到 Activity 授权截图")
                    launchScreenshotActivity(ctx)
                }
            }
        } else {
            launchScreenshotActivity(ctx)
        }
    }

    private fun launchScreenshotActivity(ctx: Context) {
        val intent = Intent(ctx, ScreenshotActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        ctx.startActivity(intent)
    }

    /**
     * 后台截图：API 29+ 借用服务中已有的投影，低版本使用缓存授权。
     * 保存到相册 + 临时文件 + 发送给电脑；缺少投影时回到 Activity 请求授权。
     * @return true 成功，false 失败（token 失效、设备锁定等）
     */
    private suspend fun performBackgroundScreenshot(): Boolean {
        return withContext(Dispatchers.IO) {
            val ctx = context ?: return@withContext false
            
            // API 29+ 仅借用已就绪的前台服务会话，不在后台尝试复用旧 token 新建会话。
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
                && (!ScreenCaptureService.isRunning || !ScreenCaptureService.foregroundStarted)) {
                Log.w(TAG, "ScreenCaptureService 未就绪，无法后台截图")
                scope.launch { _screenshotResult.emit("截图服务未就绪") }
                return@withContext false
            }

            // 检查设备是否解锁且处于可交互状态
            val powerManager = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!powerManager.isInteractive) {
                // 设备锁屏或休眠，无法截图
                Log.w(TAG, "设备锁屏，无法静默截图")
                scope.launch { _screenshotResult.emit("手机当前状态不允许截屏") }
                return@withContext false
            }

            var projection: MediaProjection? = null
            var projectionService: ScreenCaptureService? = null
            val projectionOwner = Any()
            var imageReader: ImageReader? = null
            var virtualDisplay: android.hardware.display.VirtualDisplay? = null
            try {
                projection = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    ScreenCaptureService.instance?.also { projectionService = it }
                        ?.acquireProjection(projectionOwner)
                } else {
                    getCachedMediaProjection()
                }
                if (projection == null) {
                    Log.w(TAG, "无可用 MediaProjection")
                    scope.launch { _screenshotResult.emit("需要先授权屏幕录制权限") }
                    return@withContext false
                }

                val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val metrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(metrics)
                val w = metrics.widthPixels
                val h = metrics.heightPixels
                val dpi = metrics.densityDpi

                imageReader = ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, 2)
                virtualDisplay = projection.createVirtualDisplay(
                    "PhoneHubBgScreenshot", w, h, dpi,
                    android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.surface, null, null
                )

                var captured: Bitmap? = null
                val latch = CountDownLatch(1)

                imageReader.setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage()
                    if (image != null) {
                        try {
                            val planes = image.planes
                            val buffer = planes[0].buffer
                            val pixelStride = planes[0].pixelStride
                            val rowStride = planes[0].rowStride
                            val rowPadding = rowStride - pixelStride * w
                            val bmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
                            buffer.rewind()
                            bmp.copyPixelsFromBuffer(buffer)
                            captured = Bitmap.createBitmap(bmp, 0, 0, w, h)
                        } catch (e: Exception) {
                            Log.e(TAG, "后台截图 Image 处理失败", e)
                        } finally {
                            image.close()
                        }
                        latch.countDown()
                    }
                }, Handler(Looper.getMainLooper()))

                latch.await(3, TimeUnit.SECONDS)

                val bmp = captured ?: run {
                    Log.w(TAG, "截图超时，未获取到图像")
                    scope.launch { _screenshotResult.emit("截图超时，请重试") }
                    return@withContext false
                }

                // 保存到相册 + 临时文件 + 发送给电脑
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                val fileName = "screenshot_${ts}.png"

                saveBitmapToGallery(ctx, bmp, fileName)

                val outFile = File(ctx.getExternalFilesDir(null), fileName)
                FileOutputStream(outFile).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
                sendFile(outFile)

                Log.d(TAG, "后台静默截图成功: $fileName")
                scope.launch { _screenshotResult.emit("截图已保存到手机相册: $fileName") }
                true
            } catch (e: Exception) {
                Log.e(TAG, "performBackgroundScreenshot failed", e)
                scope.launch { _screenshotResult.emit("截图失败: ${e.message ?: "未知错误"}") }
                false
            } finally {
                try { virtualDisplay?.release() } catch (_: RuntimeException) {}
                try { imageReader?.close() } catch (_: RuntimeException) {}
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    projectionService?.releaseProjection(projectionOwner)
                } else {
                    try { projection?.stop() } catch (_: RuntimeException) {}
                }
            }
        }
    }

    /**
     * 保存 Bitmap 到系统相册的 PhoneHub 子目录
     */
    private fun saveBitmapToGallery(ctx: Context, bmp: Bitmap, fileName: String) {
        try {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Computer")
            }
            val uri: Uri? = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            uri?.let {
                resolver.openOutputStream(it)?.use { os -> bmp.compress(Bitmap.CompressFormat.PNG, 100, os) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "saveBitmapToGallery failed", e)
        }
    }

    // ============================== 网页推送 ==============================

    fun openUrlOnDevice(url: String, forceVia: Boolean = false) {
        // save.md 功能J：电脑端发给手机
        // 若手机应用在前台：直接打开（不复制剪贴板）；若不在前台：仅复制剪贴板
        try {
            val ctx = context ?: return
            val isInForeground = isAppInForeground(ctx)
            val isAdb = _currentChannel.value == ChannelType.ADB

            // 只有应用不在前台时才复制剪贴板（前台直接打开，无需剪贴板）
            if (!isInForeground) {
                setClipboardContent(url)
            }

            // 仅在ADB连接或显式标志时尝试自动打开
            if (isAdb || forceVia) {
                // 尝试用Via浏览器打开
                val viaPackages = listOf("mark.via", "mark.via.gp")
                var opened = false
                for (pkg in viaPackages) {
                    try {
                        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                            setPackage(pkg)
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                        ctx.startActivity(intent)
                        opened = true
                        break
                    } catch (e: Exception) {
                        // Via未安装，继续下一个包名
                    }
                }
                if (!opened) {
                    // Via未安装，回退到默认浏览器
                    val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    ctx.startActivity(intent)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Open URL failed", e)
        }
    }

    /**
     * 推送 URL 到电脑打开。
     * @param useEdge 是否用 Edge 自动打开（否则由电脑端默认浏览器打开）
     */
    fun pushUrlToPc(url: String, useEdge: Boolean = true) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "open_url")
                put("url", url)
                put("use_edge", useEdge)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 发送 URL 历史给电脑端同步
     * @param history 历史列表，每个元素为 {url, direction, timestamp}
     */
    fun sendUrlHistorySync(history: List<Triple<String, String, Long>>) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "url_history_sync")
                putJsonArray("history") {
                    for (item in history) {
                        addJsonObject {
                            put("url", item.first)
                            put("direction", item.second)
                            put("timestamp", item.third)
                        }
                    }
                }
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    // ============================== 电源指令 ==============================

    fun sendPowerCommand(cmd: String, delay: Long = 0L) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "power")
                put("cmd", cmd)
                put("delay", delay)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    // ============================== 位置数据 ==============================

    fun reportLocation(loc: Location) {
        scope.launch {
            try {
                val msg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "location")
                        put("lat", loc.latitude)
                        put("lon", loc.longitude)
                        put("timestamp", System.currentTimeMillis())
                        put("speed", loc.speed)
                        put("accuracy", loc.accuracy)
                    }
                }
                sendRaw(msg.toString())
            } catch (e: Exception) {
                Log.e(TAG, "Report location failed", e)
            }
        }
    }

    /**
     * 批量补传本地缓存的位置点（用于离线期间产生的位置，由 TrackService 的补传逻辑触发）。
     * @param arr JSONArray，元素为 {lat,lon,timestamp,uploaded}
     */
    fun uploadLocationBatch(arr: org.json.JSONArray) {
        scope.launch {
            try {
                val elements = mutableListOf<JsonElement>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    elements.add(buildJsonObject {
                        put("lat", o.getDouble("lat"))
                        put("lon", o.getDouble("lon"))
                        put("timestamp", o.getLong("timestamp"))
                        put("uploaded", o.optBoolean("uploaded", true))
                    })
                }
                val msg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "location_batch")
                        put("points", JsonArray(elements))
                    }
                }
                sendRaw(msg.toString())
            } catch (e: Exception) {
                Log.e(TAG, "uploadLocationBatch failed", e)
            }
        }
    }

    fun addLocationPoint(p: LocationPoint) {
        val list = _locationPoints.value.toMutableList()
        list.add(p)
        if (list.size > 5000) list.removeAt(0)
        _locationPoints.value = list
    }

    // ============================== 远程控制（归一化坐标→像素坐标）==============================

    /**
     * 将归一化坐标 (0-1) 转为像素坐标并执行触摸操作
     * @param normX2/normY2/ms 用于两点滑动（swipe2）
     * @param offx/offy 桌面端校准偏移（方向键微调），单位像素
     */
    private fun performScreenTouch(
        normX: Float, normY: Float, op: String,
        normX2: Float = 0f, normY2: Float = 0f, ms: Int = 0,
        offx: Int = 0, offy: Int = 0
    ) {
        LogUtil.connI("收到屏幕操控指令: op=$op, norm=($normX, $normY)")
        
        val ctx = context ?: run {
            LogUtil.connE("context 为空，无法执行操控")
            return
        }
        
        val metrics = android.util.DisplayMetrics()
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(metrics)
        
        val screenWidth = metrics.widthPixels
        val screenHeight = metrics.heightPixels
        LogUtil.connD("屏幕尺寸: ${screenWidth}x${screenHeight}")
        
        val px = (normX * screenWidth).toInt() + offx
        val py = (normY * screenHeight).toInt() + offy
        LogUtil.connI("归一化坐标 (${normX}, ${normY}) +偏移($offx,$offy) -> 像素坐标 ($px, $py)")
        
        val acc = PhoneHubAccessibilityService.instance
        if (acc == null) {
            LogUtil.connE("无障碍服务未连接！用户需要在 设置→无障碍 中开启 PhoneHub")
            showToast("无障碍服务未开启，无法操控。请在设置→无障碍中开启 PhoneHub")
            return
        }
        LogUtil.connI("无障碍服务已连接，准备执行操作")

        // dispatchGesture/performGlobalAction 必须在主线程调用（framework 内部 Handler 检查），
        // performScreenTouch 由 IO 轮询协程触发，因此整体切到主线程执行
        runOnUiThread {
            when (op) {
            "click" -> {
                LogUtil.connD("执行点击操作")
                acc.performTap(px.toFloat(), py.toFloat())
                showTapMarker(px.toFloat(), py.toFloat())
            }
            "down" -> {
                _lastTouchDownX = px.toFloat()
                _lastTouchDownY = py.toFloat()
                LogUtil.connD("触摸按下: ($px, $py)")
            }
            "move" -> {
                val lastX = _lastTouchDownX
                val lastY = _lastTouchDownY
                LogUtil.connD("触摸移动: ($lastX,$lastY) -> ($px,$py)")
                if (lastX >= 0 && lastY >= 0) {
                    acc.performSwipe(lastX, lastY, px.toFloat(), py.toFloat(), 50)
                } else {
                    LogUtil.connW("没有有效的按下位置，跳过移动")
                }
                _lastTouchDownX = px.toFloat()
                _lastTouchDownY = py.toFloat()
            }
            "up" -> {
                val lastX = _lastTouchDownX
                val lastY = _lastTouchDownY
                LogUtil.connD("触摸抬起: ($lastX,$lastY) -> ($px,$py)")
                if (lastX >= 0 && lastY >= 0) {
                    val dx = Math.abs(px - lastX)
                    val dy = Math.abs(py - lastY)
                    LogUtil.connD("移动距离: dx=$dx, dy=$dy")
                    if (dx < 10 && dy < 10) {
                        LogUtil.connI("移动距离小于10像素，执行点击")
                        acc.performTap(px.toFloat(), py.toFloat())
                        showTapMarker(px.toFloat(), py.toFloat())
                    } else {
                        LogUtil.connI("移动距离大于10像素，执行滑动")
                        acc.performSwipe(lastX, lastY, px.toFloat(), py.toFloat(), 100)
                        showTapMarker(px.toFloat(), py.toFloat())
                    }
                } else {
                    LogUtil.connW("没有有效的按下位置")
                }
                _lastTouchDownX = -1f
                _lastTouchDownY = -1f
            }
            "swipe2" -> {
                // 两点滑动：从 (normX,normY) 滑到 (normX2,normY2)
                val x2 = (normX2 * screenWidth).toInt() + offx
                val y2 = (normY2 * screenHeight).toInt() + offy
                val dur = ms.toLong().coerceIn(150, 1200)
                LogUtil.connI("两点滑动: ($px,$py) -> ($x2,$y2), ${dur}ms")
                acc.performSwipe(px.toFloat(), py.toFloat(), x2.toFloat(), y2.toFloat(), dur)
                showTapMarker(px.toFloat(), py.toFloat())
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    showTapMarker(x2.toFloat(), y2.toFloat())
                }, dur.coerceAtMost(800))
            }
            "right" -> {
                LogUtil.connI("执行右键（返回键）操作")
                acc.performBack()
            }
            else -> {
                LogUtil.connW("未知操作类型: $op，默认执行点击")
                acc.performTap(px.toFloat(), py.toFloat())
                showTapMarker(px.toFloat(), py.toFloat())
            }
            }
        }
        LogUtil.connI("屏幕操控指令执行完毕: $op ($px, $py)")
    }

    /**
     * 在手机屏幕上叠加一个绿色圆形标记，提示 PC 端点击/滑动的落点（约 450ms 后消失）。
     * 需 SYSTEM_ALERT_WINDOW 权限（Manifest 已声明）。
     */
    @Suppress("DEPRECATION")  // TYPE_PHONE 是 O 以下旧系统的兜底类型，新系统走 TYPE_APPLICATION_OVERLAY
    private fun showTapMarker(x: Float, y: Float) {
        val ctx = context ?: return
        try {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager ?: return
            val size = 56
            val v = android.view.View(ctx).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(0x3300E676)
                    setStroke(4, 0xFF7BD88F.toInt())
                }
            }
            val lp = android.view.WindowManager.LayoutParams(
                size, size,
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                    android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    android.view.WindowManager.LayoutParams.TYPE_PHONE,
                android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                android.graphics.PixelFormat.TRANSLUCENT
            )
            lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
            lp.x = (x - size / 2).toInt().coerceAtLeast(0)
            lp.y = (y - size / 2).toInt().coerceAtLeast(0)
            wm.addView(v, lp)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try { wm.removeView(v) } catch (_: Throwable) {}
            }, 450)
        } catch (e: Throwable) {
            LogUtil.connW("悬浮标记失败: ${e.message}")
        }
    }

    // 说明：搭帧/音频响应顺风车下发的反向控制指令（execRemoteCmds）已随投屏一起
    // 搬到 PhoneHubMirrorService —— 那套协议由参考工程自己解析执行。

    // ============================== 通知监听 ===============================

    // 包名 → 应用显示名缓存。PackageManager 查询不便宜，而通知可能成批上报，
    // 必须缓存；查不到时退回包名末段（比显示一长串 com.xxx.yyy 友好得多）。
    private val appLabelCache = HashMap<String, String>()

    fun appLabel(pkg: String): String {
        if (pkg.isEmpty()) return ""
        appLabelCache[pkg]?.let { return it }
        val name = try {
            val ctx = context ?: return pkg.substringAfterLast('.')
            val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
            ctx.packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            pkg.substringAfterLast('.')
        }
        appLabelCache[pkg] = name
        return name
    }

    fun reportNotification(item: NotificationItem) {
        scope.launch {
            _notifications.emit(item)
            val msg = buildJsonMessage {
                put("source", "phone")
                putJsonObject("data") {
                    put("action", "notification")
                    put("package", item.packageName)
                    // 应用显示名：两端都拿它做展示与搜索，免得界面上一堆 com.xxx.yyy
                    put("app_name", appLabel(item.packageName))
                    put("title", item.title)
                    put("text", item.text)
                    put("timestamp", item.timestamp)
                    // save.md 功能10：发送通知的所有功能按钮标题
                    // allow_reply=true 的动作表示它接受文本输入（快捷回复），
                    // 电脑端据此显示回复框并把文本随 notification_action 回传。
                    if (item.actions.isNotEmpty()) {
                        putJsonArray("actions") {
                            for (a in item.actions) {
                                addJsonObject {
                                    put("title", a.title)
                                    put("allow_reply", a.allowReply)
                                    if (a.replyHint.isNotEmpty()) put("reply_hint", a.replyHint)
                                }
                            }
                        }
                    }
                    // 用于通知删除
                    put("sbn_id", item.sbnId)
                    put("sbn_tag", item.sbnTag)
                    put("key", item.key)
                    // 移除通告：电脑端据此删掉面板里那张卡片。
                    // ⚠️ 必须显式带上（哪怕是 false）—— 电脑端要能区分
                    // "这是一条新通知" 和 "这是某条通知被删了"。
                    put("cleared", item.cleared)
                    // 通知缩略图：电脑端在卡片左侧显示 32px 小图
                    if (item.thumbnail.isNotEmpty()) put("thumbnail", item.thumbnail)
                }
            }
            sendRaw(msg.toString())
        }
    }

    /**
     * 通知被移除时给电脑发一条删除通告（2026-10-07 新增）。
     *
     * 以前 `NotificationListener.onNotificationRemoved` 只打了个日志就完事，
     * 电脑端的面板永远收不到"这条没了"的通知 —— 用户在手机上清掉通知后，
     * 面板里的卡片还挂着。现在补上这条通路。
     *
     * @param key `StatusBarNotification.key`，与上报时用的同一个，电脑端据此对号入座
     */
    fun reportNotificationRemoved(sbnKey: String, pkg: String, sbnId: Int, sbnTag: String) {
        scope.launch {
            val msg = buildJsonMessage {
                put("source", "phone")
                putJsonObject("data") {
                    put("action", "notification")
                    put("package", pkg)
                    put("app_name", appLabel(pkg))
                    put("cleared", true)
                    // 这三个字段是电脑端匹配 key 的依据，必须和上报时完全一致
                    put("key", sbnKey)
                    put("sbn_id", sbnId)
                    put("sbn_tag", sbnTag)
                    // title/text 留空：电脑端按 key 删卡片，不需要内容
                    put("title", "")
                    put("text", "")
                    put("timestamp", System.currentTimeMillis())
                }
            }
            sendRaw(msg.toString())
        }
    }

    // ============================== 正在播放上报 ==============================

    /**
     * 封面最长边（像素）。**别再降回300**：控制面板的虚化背景要从这张图派生，
     * 300px 铺到几百px 宽的背景上就是明显的糊块（用户实测反馈"封面太模糊"）。
     * 500px 时背景细节才回来，上行 base64 约 67 KB，且封面只在换曲目时发一次。
     */
    private const val COVER_MAX_PX = 500

    /** 封面 JPEG 质量。q80 的损失其实不大，88 只多花几 KB，换背景虚化后无块状伪影。 */
    private const val COVER_QUALITY = 88

    /**
     * 把手机当前在放的音乐报给电脑（Qt 控制面板的播放器组件用）。
     *
     * ⚠️ 与 media_info 方向相反：media_info 是**电脑**把自己的媒体会话推给手机；
     * 这个是**手机**把自己在放什么告诉电脑 —— 控制面板上的⏮⏯⏭ 也是下发给手机的，
     * 所以显示的就该是手机的曲目。
     *
     * ## 封面压缩参数（2026-10-07 按实测重定，原来 300px/q80 太糊）
     *
     * 实测（真机 Music 目录下 mp3 的内嵌 APIC，源 640x640 / 50981 字节）：
     * ```
     *   源 640x640                        → b64 68 KB
     *   BOX->300 + q80（旧）→ 13384 字节  → b64 18 KB   ← 当时判定"够 72px 显示"
     *   BOX->500 + q88（新）→ 50171 字节  → b64 67 KB
     * ```
     * 旧参数的问题不是"字节太多"，而是**300px 这个上限本身**：
     * 控制面板的封面控件只有 72px，可那张**虚化背景**是从同一份图派生的，
     * 300px 铺到几百px 宽的背景上就是明显的糊块（这才是用户看到的"封面模糊"）。
     * 提到 500px 后背景的细节才回来。
     *
     * ### 为什么缩放要走"两步"
     * `Bitmap.createScaledBitmap(..., filter=true)` 内部是 **BILINEAR**，
     * 大比例缩小（640→300，约2.1x）时会**欠采样**：高频细节直接被丢掉，
     * 实测清晰度比 BOX 低一截。Android 没有 PIL 的 BOX/面积平均，
     * 这里用两步逼近：先无滤波缩到接近目标，再带滤波收尾 —— 第二步倍率接近 1，
     * 欠采样就发生不了，等效于面积平均。
     *
     * ### 为什么质量给到 88
     * q80 在这种平滑封面上的损失其实不大（实测锐度只掉 1.6%），
     * 但 88 只多花几 KB，换来的是背景虚化后不出现块状伪影。
     */
    fun reportNowPlaying(title: String, artist: String, album: String,
                         playing: Boolean, art: android.graphics.Bitmap?) {
        scope.launch {
            val b64 = try {
                if (art == null) {
                    ""
                } else {
                    val scaled = shrinkCover(art, COVER_MAX_PX)
                    val bos = java.io.ByteArrayOutputStream()
                    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, COVER_QUALITY, bos)
                    android.util.Base64.encodeToString(bos.toByteArray(),
                        android.util.Base64.NO_WRAP)
                }
            } catch (e: Exception) {
                Log.w(TAG, "封面编码失败", e)
                ""
            }
            val msg = buildJsonMessage {
                put("source", "phone")
                putJsonObject("data") {
                    put("action", "now_playing")
                    put("title", title)
                    put("artist", artist)
                    put("album", album)
                    put("playing", playing)
                    put("thumbnail", b64)
                }
            }
            sendRaw(msg.toString())
        }
    }

    /**
     * 封面等效"面积平均"缩小：先无滤波缩到接近目标，再用滤波收尾。
     *
     * 为什么要两步：`createScaledBitmap(..., filter=true)` 是 BILINEAR，
     * 640→300 这种 2 倍以上的缩小会**欠采样**（细节被直接丢弃，糊）。
     * 先用 `filter=false` 快速落到目标的 ~1.15 倍，剩余那一小步用滤波，
     * 倍率接近 1 就不会欠采样了 —— 等效面积平均，Android 上没有 PIL 的 BOX 也能做到。
     */
    private fun shrinkCover(src: android.graphics.Bitmap, maxPx: Int): android.graphics.Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= maxPx) return src
        // 统一按最长边算目标，保留原始宽高比
        val scale = maxPx.toDouble() / longest
        val tw = (src.width * scale).toInt().coerceAtLeast(1)
        val th = (src.height * scale).toInt().coerceAtLeast(1)

        val longEdge = maxOf(tw, th)
        if (longEdge * 1.15 >= maxPx) {
            // 还差得不够多，一次滤波缩到位即可（大倍率才需要两步）
            return android.graphics.Bitmap.createScaledBitmap(src, tw, th, true)
        }
        val cw = (tw * 1.15).toInt().coerceAtLeast(1)
        val ch = (th * 1.15).toInt().coerceAtLeast(1)
        val coarse = android.graphics.Bitmap.createScaledBitmap(src, cw, ch, false)
        // ⚠️ 不要 recycle(coarse)：Android 8+ 起Bitmap 存在 native堆，recycle() 已废弃，
        //    误 recycle 还在用的图会直接抛 IllegalStateException（而且 createScaledBitmap
        //    在某些实现下会返回入参本身，`coarse !== src` 也拦不住所有情况）。
        //    这里只是个几十 KB 的中间图，交给 GC 就行。
        return android.graphics.Bitmap.createScaledBitmap(coarse, tw, th, true)
    }

    // ============================== 剪贴板历史 / 收藏 ==============================

    private fun loadClipboardStore() {
        val ctx = context ?: return
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val histStr = prefs.getString("clipboard_history", null)
        val favStr = prefs.getString("clipboard_favorites", null)
        try {
            if (histStr != null) {
                val arr = Json.parseToJsonElement(histStr).jsonArray
                _clipboardHistory.value = arr.map { it.jsonObject.toClipboardItem() }
            }
            if (favStr != null) {
                val arr = Json.parseToJsonElement(favStr).jsonArray
                _clipboardFavorites.value = arr.map { it.jsonObject.toClipboardItem() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Load clipboard store failed", e)
        }
    }

    private fun saveClipboardStore() {
        val ctx = context ?: return
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putString("clipboard_history", Json.encodeToString(JsonArray.serializer(),
                buildJsonArray { _clipboardHistory.value.forEach { add(it.toJsonObject()) } }))
            putString("clipboard_favorites", Json.encodeToString(JsonArray.serializer(),
                buildJsonArray { _clipboardFavorites.value.forEach { add(it.toJsonObject()) } }))
            apply()
        }
    }

    fun addClipboardHistory(text: String, source: String) {
        val item = ClipboardItem(text, source, System.currentTimeMillis(), false)
        val list = _clipboardHistory.value.toMutableList()
        
        // Check if same content with same source already exists at top of list (avoid duplicates)
        val existingIdx = list.indexOfFirst { it.content == text && it.source == source }
        if (existingIdx >= 0) {
            // Move existing item to front instead of adding duplicate
            val existingItem = list.removeAt(existingIdx)
            list.add(0, existingItem)
            // No need to save as we didn't change the list size
            _clipboardHistory.value = list
            return
        }
        
        // Add new item at the beginning
        list.add(0, item)
        while (list.size > CLIPBOARD_HISTORY_MAX) list.removeAt(list.size - 1)
        _clipboardHistory.value = list
        saveClipboardStore()
    }

    fun toggleFavorite(item: ClipboardItem) {
        val item2 = item.copy(favorite = !item.favorite)
        val hist = _clipboardHistory.value.toMutableList()
        val idx = hist.indexOfFirst { it.content == item.content && it.timestamp == item.timestamp }
        if (idx >= 0) {
            hist[idx] = item2
            _clipboardHistory.value = hist
        }
        val fav = _clipboardFavorites.value.toMutableList()
        if (item2.favorite) {
            fav.add(0, item2)
            while (fav.size > CLIPBOARD_FAVORITE_MAX) fav.removeAt(fav.size - 1)
        } else {
            fav.removeAll { it.content == item.content && it.timestamp == item.timestamp }
        }
        _clipboardFavorites.value = fav
        saveClipboardStore()
        // 同步给对端（save.md 功能23）
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "clipboard_favorite")
                put("content", item2.content)
                put("favorite", item2.favorite)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 应用电脑端同步过来的收藏变更（save.md 功能23 双向同步）。
     * 不再回发，避免回环。
     */
    private fun applySyncedFavorite(content: String, favorite: Boolean) {
        val fav = _clipboardFavorites.value.toMutableList()
        if (favorite) {
            if (fav.none { it.content == content }) {
                fav.add(0, ClipboardItem(content, "pc", System.currentTimeMillis(), true))
                while (fav.size > CLIPBOARD_FAVORITE_MAX) fav.removeAt(fav.size - 1)
                _clipboardFavorites.value = fav
                saveClipboardStore()
            }
        } else {
            _clipboardFavorites.value = fav.filterNot { it.content == content }
            saveClipboardStore()
        }
    }

    fun searchClipboardHistory(query: String): List<ClipboardItem> {
        val q = query.lowercase()
        return _clipboardHistory.value.filter { it.content.lowercase().contains(q) }
    }

    fun searchClipboardFavorites(query: String): List<ClipboardItem> {
        val q = query.lowercase()
        return _clipboardFavorites.value.filter { it.content.lowercase().contains(q) }
    }

    private fun sendClipboardHistoryToPc() {
        scope.launch {
            // 增量同步：仅发送最近 50 条，减少网络开销
            val recentItems = _clipboardHistory.value.take(50)
            val arr = buildJsonArray {
                for (item in recentItems) {
                    addJsonObject {
                        put("content", item.content)
                        put("source", item.source)
                        put("timestamp", item.timestamp)
                        put("favorite", item.favorite)
                    }
                }
            }
            val msg = buildJsonMessage {
                put("source", "phone")
                putJsonObject("data") {
                    put("action", "clipboard_history")
                    put("items", arr)
                }
            }
            sendRaw(msg.toString())
        }
    }

    private fun ClipboardItem.toJsonObject(): JsonObject = buildJsonObject {
        put("content", content)
        put("source", source)
        put("timestamp", timestamp)
        put("favorite", favorite)
    }

    private fun JsonObject.toClipboardItem(): ClipboardItem = ClipboardItem(
        content = this["content"]?.jsonPrimitive?.contentOrNull ?: "",
        source = this["source"]?.jsonPrimitive?.contentOrNull ?: "unknown",
        timestamp = this["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L,
        favorite = this["favorite"]?.jsonPrimitive?.booleanOrNull ?: false
    )

    // ============================== IP 缓存 ==============================

    /** 获取文件接收目录（供 MainActivity 检查文件是否存在） */
    fun getReceiveDir(): File? = receiveDir

    private fun cacheIp(ip: String) {
        val ctx = context ?: return
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_CACHED_IP, ip).apply()
    }

    fun getCachedIp(): String? {
        val ctx = context ?: return null
        return ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CACHED_IP, null)
    }

    // ============================== 底层发送 ==============================

    private suspend fun sendRaw(payload: String) {
        try {
            when (_currentChannel.value) {
                ChannelType.ADB -> {
                    client?.post("http://127.0.0.1:$connectPort/api/cmd") {
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                    }
                }
                ChannelType.WIFI -> {
                    val ip = pcIp ?: DEFAULT_IP
                    client?.post("http://$ip:$connectPort/api/cmd") {
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                    }
                }
                ChannelType.PAW -> {
                    // Cloudflare 隧道：与 WiFi 直连一致，指令直接发给电脑 /api/cmd（不再走中继邮箱）
                    client?.post("${getBaseUrl()}/api/cmd") {
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                    }
                }
                else -> {}
            }
        } catch (e: Exception) {
            Log.e(TAG, "sendRaw failed", e)
        }
    }

    private fun buildJsonMessage(block: JsonObjectBuilder.() -> Unit): JsonObject {
        return buildJsonObject {
            put("token", secretToken)
            put("activate", "send")
            block()
        }
    }

    // ============================== 自研投屏/音频传输 ==============================

    private fun getBaseUrl(): String {
        return when (_currentChannel.value) {
            ChannelType.ADB -> "http://127.0.0.1:$connectPort"
            // PAW = Cloudflare 隧道。注意电脑那侧是「本地端口代理」：
            //   <隧道地址>/<端口>/<路径> → 本机 <端口>/<路径>
            // 所以 base 必须带上端口（<隧道地址>/<端口>），见 pawBase()。
            ChannelType.PAW -> pawBase()
            else -> "http://${pcIp ?: DEFAULT_IP}:$connectPort"
        }
    }

    fun getBaseUrlPublic(): String = getBaseUrl()

    /**
     * 手机端「电脑声音」WebView 页要加载的网址。
     * 把主通道地址（58627）的 host 换成音频网页端口 4598：
     *   - ADB 通道：adb reverse 已把 4598→4598 转好，用 http://127.0.0.1:4598/
     *   - LAN/WiFi 直连：http://<电脑IP>:4598/
     *   - PAW 隧道：隧道只转发 58627，音频页不可达（本地收听特性，远端无意义）
     */
    fun getPcAudioWebUrl(): String? {
        // 隧道访问：用户那侧是「本地端口代理」，任意端口都能按 <隧道地址>/<端口>/ 访问，
        // 所以音频网页就是 <隧道根>/4598/（页面里的 WebSocket 会自己拼 /4599/audio）。
        if (_currentChannel.value == ChannelType.PAW) {
            val root = pawRoot()
            return if (root.isEmpty()) null else "$root/$AUDIO_HTTP_PORT/"
        }
        return try {
            val u = java.net.URL(getBaseUrl())
            "${u.protocol}://${u.host}:$AUDIO_HTTP_PORT/"
        } catch (_: Exception) {
            "http://127.0.0.1:$AUDIO_HTTP_PORT/"
        }
    }

    /**
     * 手机端「移动路线图（LiveMap）」要连的电脑端地址（LiveMap 服务在电脑端 5678）。
     *
     * 与「电脑声音」同一套逻辑：隧道访问时电脑那侧是「本地端口代理」，
     * 必须用 <隧道根>/<端口> 的形式 —— 否则 LiveMap 页里那个写死的局域网默认地址
     * 在外网根本到不了电脑，表现就是「只能用局域网，切不到 Cloudflare」。
     *   - ADB 通道：http://127.0.0.1:5678
     *   - LAN/WiFi ：http://<电脑IP>:5678
     *   - PAW 隧道 ：<隧道根>/5678
     */
    fun getLiveMapBaseUrl(): String {
        return when (_currentChannel.value) {
            ChannelType.PAW -> {
                val root = pawRoot()
                if (root.isEmpty()) "http://${pcIp ?: DEFAULT_IP}:$LIVEMAP_PORT"
                else "$root/$LIVEMAP_PORT"
            }
            ChannelType.ADB -> "http://127.0.0.1:$LIVEMAP_PORT"
            else -> "http://${pcIp ?: DEFAULT_IP}:$LIVEMAP_PORT"
        }
    }

    /**
     * 投屏引擎（参考工程那套）要用的电脑地址。
     *
     * 只有 LAN/WiFi 直连时才有真实的电脑 IP 可用：ADB 通道下 pcIp 是 adb forward 的
     * 127.0.0.1（只有本 app 的 HTTP 请求有意义，投屏的 /upload 走不通），PAW 是云端隧道
     * 地址，二者都不适用 —— 这时返回 null，让投屏页用参考工程的默认地址（用户自己填）。
     */
    fun getPcHostForMirror(): String? {
        return when (_currentChannel.value) {
            // ADB 的 127.0.0.1 只是 adb forward 出来的本机 HTTP 通道，投屏的 /upload 走不通。
            // 投屏要的是真实局域网地址 → 退回「上次直连成功时缓存的局域网 IP」
            // （缓存只在直连成功时写入，见 connect() 里 cacheIp 的调用点）。
            // 2026-10-06：原来这里直接返回 null，导致 ADB 通道下投屏页只能退回硬编码 IP；
            // 改成用缓存兜底后，投屏地址在三种通道下都能自动推导。
            ChannelType.ADB -> getCachedIp()?.takeIf { it.isNotBlank() }
            // Cloudflare 隧道：返回隧道根，投屏服务会拼成 <隧道根>/<端口> 上传
            // （电脑那侧是本地端口代理，需要 cloudflared 里加一条 <隧道根>/5423 → 本机 5423）
            ChannelType.PAW -> pawRoot().takeIf { it.isNotBlank() }
            // WiFi 直连：pcIp 就是真实局域网 IP；断线后仍可用缓存兜底
            else -> (pcIp ?: getCachedIp())?.takeIf { it.isNotBlank() }
        }
    }

    fun sendFrameToPc(frameData: ByteArray, type: String = "camera") {
        try {
            val url = URL("${getBaseUrl()}/api/phone_frame?type=$type")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer $secretToken")
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setRequestProperty("Connection", "keep-alive")
            conn.doOutput = true
            conn.connectTimeout = 1000
            conn.readTimeout = 1000
            conn.useCaches = false
            conn.setFixedLengthStreamingMode(frameData.size)
            conn.outputStream.write(frameData)
            conn.outputStream.flush()
            conn.outputStream.close()
            conn.responseCode  // trigger request
            // 关键：读完响应体且**不调 disconnect()**，socket 才会回连接池被下一帧复用。
            // 逐帧新建 TCP 在摄像头这种高频推送下，握手/挥手的开销非常可观（投屏侧同样处理）。
            try {
                conn.inputStream?.use { it.readBytes() }
            } catch (_: Exception) {}
        } catch (e: Exception) {
            // ignore
        }
    }

    // 说明：手机→电脑的帧/音频上传（sendFrameToPc 的 mirror 分支、sendAudioToPc）
    // 已随投屏搬到 PhoneHubMirrorService：它直接按参考工程协议 POST 电脑的 5423
    // （/upload、/audio_start、/audio）。摄像头预览帧仍走 sendFrameToPc(type="camera")。

    // S8b: 发送电脑摄像头推流控制命令（start/stop）- 手机→PC方向
    fun sendPcCameraCommand(action: String) {
        try {
            val url = URL("${getBaseUrl()}/api/pc_camera_command")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer $secretToken")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.connectTimeout = 2000
            conn.readTimeout = 2000
            
            // 发送JSON命令
            val command = """{"action":"$action"}"""
            conn.outputStream.write(command.toByteArray(Charsets.UTF_8))
            conn.outputStream.flush()
            conn.outputStream.close()
            conn.responseCode
            conn.disconnect()
            Log.i(TAG, "Sent PC camera command: $action")
        } catch (e: Exception) {
            Log.e(TAG, "sendPcCameraCommand failed", e)
        }
    }

    // ============================== PC 文件浏览 ==============================

    // ==================== PC 端文件访问：走常驻 FTP（5430）====================
    //
    // 以前走 58627 的 /api/pc_files 等接口，两个硬伤：
    //   ① 请求体是**手拼 JSON 字符串**（"{\"path\":\"...\"}"），路径里出现引号或特殊字符就废，
    //      电脑端直接解析失败 → 界面永远停在"正在加载"；
    //   ② 依赖手机↔电脑那条自定义通道 + 电脑端那套接口。
    // 现在统一改用 PC 上**常驻的 pyftpdlib**（F:\python_code\super_island\file_share\ftp_server.pyw）：
    // 协议标准、能直接拉大文件，也不用电脑端配合改任何东西。
    private const val FTP_PORT = 5430
    private const val FTP_USER = "duyuzhen"
    private const val FTP_PASS = "1q2w3e4r5t6y7u8i9o0p"

    /**
     * FTP 目标主机：优先当前 PC 地址；ADB(adb reverse) 通道下 pcIp 会是 127.0.0.1，
     * 而 FTP 走不了 reverse 转发，这种情况退回缓存的局域网 IP（FTP 只在局域网可用）。
     */
    private fun ftpHost(): String {
        val p = pcIp
        if (!p.isNullOrBlank() && p != "127.0.0.1" && p != "localhost") return p
        val cached = getCachedIp()
        if (!cached.isNullOrBlank()) return cached
        return DEFAULT_IP
    }

    /** Windows 路径 → FTP 路径："C:\\Windows\\x" → "/C:/Windows/x"（服务端虚拟根用带冒号的盘符） */
    private fun toFtpPath(winPath: String): String {
        val p = winPath.trim().replace('\\', '/')
        if (p.isEmpty()) return "/"
        val withSlash = if (p.startsWith("/")) p else "/$p"
        return withSlash.replace("//", "/")
    }

    /** 开一条 FTP 连接跑一段逻辑，用完即关（LAN 握手很快，不做连接池） */
    private fun <T> withFtp(block: (FtpClient) -> T): T {
        val c = FtpClient(ftpHost(), FTP_PORT, FTP_USER, FTP_PASS)
        try {
            c.connect()
            return block(c)
        } finally {
            c.closeQuietly()
        }
    }

    /** 下载 PC 文件写进 out（供手机保存到 Download 目录）。 */
    fun ftpDownload(path: String, out: java.io.OutputStream): Long =
        withFtp { it.retrieve(toFtpPath(path), out) }

    /** 列磁盘：FTP 虚拟根 "/" 就是各盘符。FTP 拿不到容量，total/free 记 0（界面按 0 不显示容量）。 */
    fun fetchPcDrives(callback: (List<PcDriveInfo>) -> Unit) {
        scope.launch {
            val drives = withContext(Dispatchers.IO) {
                try {
                    withFtp { c ->
                        c.list("/")
                            .filter { it.isDir }
                            .map { e ->
                                val letter = e.name.trim().trimEnd(':')
                                PcDriveInfo(
                                    name = "$letter:\\", label = "FTP",
                                    total = 0L, used = 0L, free = 0L
                                )
                            }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "FTP 列磁盘失败", e)
                    emptyList()
                }
            }
            withContext(Dispatchers.Main) { callback(drives) }
        }
    }

    fun fetchPcFiles(path: String, callback: (List<PcFileInfo>, String) -> Unit) {
        scope.launch {
            val files = withContext(Dispatchers.IO) {
                try {
                    withFtp { c ->
                        c.list(toFtpPath(path)).map { e ->
                            PcFileInfo(
                                name = e.name, isDir = e.isDir,
                                size = e.size, modified = e.modified
                            )
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "FTP 列目录失败: $path", e)
                    emptyList()
                }
            }
            withContext(Dispatchers.Main) { callback(files, path) }
        }
    }

    // W1: 电脑文件操作（属性/删除/重命名/复制）—— 同样全部改走 FTP
    fun pcFileInfo(path: String, callback: (Map<String, String>?) -> Unit) {
        scope.launch {
            val map = withContext(Dispatchers.IO) {
                try {
                    withFtp { c ->
                        val e = c.stat(toFtpPath(path)) ?: return@withFtp null
                        mutableMapOf(
                            "name" to e.name,
                            "is_dir" to e.isDir.toString(),
                            "size" to e.size.toString(),
                            // 界面按「秒」再乘 1000 格式化，这里统一给秒
                            "created" to "0",
                            "modified" to (e.modified / 1000).toString(),
                            "ext" to e.name.substringAfterLast('.', "")
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "FTP 属性失败: $path", e)
                    null
                }
            }
            withContext(Dispatchers.Main) { callback(map) }
        }
    }

    fun pcFileDelete(path: String, callback: (Boolean, String) -> Unit) {
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                try {
                    withFtp { it.delete(toFtpPath(path)) }
                    Pair(true, "")
                } catch (e: Exception) {
                    Log.e(TAG, "FTP 删除失败: $path", e)
                    Pair(false, e.message ?: "删除失败")
                }
            }
            withContext(Dispatchers.Main) { callback(r.first, r.second) }
        }
    }

    fun pcFileRename(path: String, newName: String, callback: (Boolean, String) -> Unit) {
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                try {
                    // FTP 的重命名要给"新路径"，所以拼上原目录
                    val sep = if (path.contains('\\')) "\\" else "/"
                    val parent = path.substringBeforeLast(sep, "")
                    val target = if (parent.isEmpty()) newName else "$parent$sep$newName"
                    withFtp { it.rename(toFtpPath(path), toFtpPath(target)) }
                    Pair(true, "")
                } catch (e: Exception) {
                    Log.e(TAG, "FTP 重命名失败: $path", e)
                    Pair(false, e.message ?: "重命名失败")
                }
            }
            withContext(Dispatchers.Main) { callback(r.first, r.second) }
        }
    }

    /**
     * 复制：FTP 协议没有服务端复制，这里"下载到手机临时文件再传回去"。
     * 大文件会慢（等于走了一遍来回），但功能是对的；失败会明确报错。
     */
    fun pcFileCopy(path: String, destDir: String, callback: (Boolean, String) -> Unit) {
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                var tmpFile: java.io.File? = null
                try {
                    val name = path.substringAfterLast('\\').substringAfterLast('/')
                    val cacheDir = context?.cacheDir
                        ?: return@withContext Pair(false, "没有可用的缓存目录")
                    val tmp = java.io.File(cacheDir, "ftp_copy_${System.currentTimeMillis()}_$name")
                    tmpFile = tmp
                    java.io.FileOutputStream(tmp).use { fos ->
                        withFtp { it.retrieve(toFtpPath(path), fos) }
                    }
                    val sep = if (destDir.contains('\\')) "\\" else "/"
                    val target = destDir.trimEnd('\\', '/') + sep + name
                    java.io.FileInputStream(tmp).use { fis ->
                        withFtp { it.store(toFtpPath(target), fis) }
                    }
                    Pair(true, "复制成功")
                } catch (e: Exception) {
                    Log.e(TAG, "FTP 复制失败: $path", e)
                    Pair(false, e.message ?: "复制失败")
                } finally {
                    try { tmpFile?.delete() } catch (_: Exception) {}
                }
            }
            withContext(Dispatchers.Main) { callback(r.first, r.second) }
        }
    }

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

    fun disconnect() {
        userConnectedIntent = false
        lastPcHeartbeatAt = 0L
        statusJob?.cancel()
        msgPollingJob?.cancel()
        statusReportJob?.cancel()
        // 停止其余后台轮询/监控，避免"断开"后仍持续空转探测、采集与推流
        adbWatchdogJob?.cancel()
        mediaMonitorJob?.cancel()
        pcFrameJob?.cancel()
        pcAudioJob?.cancel()
        pcCameraJob?.cancel()
        // 释放屏幕常亮唤醒锁
        try {
            pendingWakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {}
        pendingWakeLock = null
        // Task 10: 分别 cancel 发送和接收 Job
        sendJob?.cancel()
        receiveJob?.cancel()
        ackTracker.clear()
        fileReceiveState.clear()
        // 断连时清除待确认的接收状态，避免重连后页面残留"开始下载"
        pendingFileTransfer = null
        clearPersistedPendingFile()
        _pendingFileReceive.tryEmit(null)
        _connectionState.value = ConnectionState.DISCONNECTED
        _currentChannel.value = ChannelType.NONE
        _connectionMessage.value = "未连接"
        _fileTransferProgress.value = null
    }

    /**
     * 通过 Cloudflare 隧道连接
     */
    fun connectPaw() {
        userConnectedIntent = true
        lastConnectFailReason = null
        // 取消正在进行的自动连接，防止其失败后覆盖隧道的 CONNECTED 状态
        connectJob?.cancel()
        connectJob = scope.launch {
            // 记下当前通道：隧道失败时若原本还有可用通道，要恢复成"已连接"，
            // 否则状态会永久停在 CONNECTING（旧逻辑只在 currentChannel == NONE 时才改回未连接）。
            val prevChannel = _currentChannel.value
            _connectionState.value = ConnectionState.CONNECTING
            _connectionMessage.value = "正在通过 Cloudflare 隧道连接..."
            Log.i(TAG, "connectPaw() called")
            if (testPawConnection()) {
                _connectionMessage.value = "Cloudflare 隧道连接成功"
                startChannel(ChannelType.PAW)
            } else {
                val reason = lastConnectFailReason ?: "未知错误"
                showToast("Cloudflare 隧道连接失败：$reason")
                if (isActive && prevChannel != ChannelType.NONE) {
                    _connectionState.value = ConnectionState.CONNECTED
                    _connectionMessage.value =
                        "已连接 - ${channelName(prevChannel)}（隧道失败：$reason）"
                } else if (isActive) {
                    _connectionState.value = ConnectionState.DISCONNECTED
                    _connectionMessage.value = "隧道连接失败：$reason"
                }
            }
        }
    }

    fun runOnUiThread(block: () -> Unit) {
        mainHandler.post(block)
    }
}
