package com.phonehub

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.CountDownTimer
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebSettings
import android.webkit.JavascriptInterface
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.util.Log
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.text.Editable
import android.content.res.Configuration
import java.net.HttpURLConnection
import java.net.URL
import android.text.InputType
import android.text.TextWatcher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.drawerlayout.widget.DrawerLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.Manifest
import android.graphics.Typeface
import com.phonehub.livemap.SyncApi
import com.phonehub.livemap.TrackService
import com.phonehub.livemap.TrackViewActivity
import java.util.Calendar

class MainActivity : AppCompatActivity(), com.phonehub.toolbox.ToolboxHost {
    internal lateinit var setupScreen: LinearLayout
    // 连接页的两种连接方式（局域网/端口 与 Cloudflare 隧道）做成左右两页，见 setupConnectionPager()
    internal lateinit var setupTabs: com.google.android.material.tabs.TabLayout
    internal lateinit var setupSwipe: SwipeFrameLayout
    internal lateinit var setupPageLan: View
    internal lateinit var setupPagePaw: View
    internal var setupPage = 0
    internal lateinit var mainContainer: LinearLayout
    internal lateinit var ipInput: EditText
    internal lateinit var portInput: EditText
    internal lateinit var tokenInput: EditText
    internal lateinit var pawUrlInput: EditText
    internal lateinit var pawTokenInput: EditText
    internal lateinit var connectBtn: Button
    internal lateinit var pawConnectBtn: Button
    internal lateinit var pawLoadingOverlay: FrameLayout
    internal lateinit var connectStatus: TextView

    /**
     * 「首次使用授权」卡片（连接按钮下方）。
     *
     * 需求：第一次进入时判断有没有开无障碍；开了无障碍就**直接跳到通知使用权**那一项。
     * 两项都授权后整张卡片移除，不再占连接页空间。
     */
    internal var permBar: LinearLayout? = null
    internal var permBtnAccessibility: com.google.android.material.button.MaterialButton? = null
    internal var permBtnNotifListen: com.google.android.material.button.MaterialButton? = null

    /** 无障碍是否已开启（服务已连上 = 真正可用，光看设置勾了不够）。 */
    internal val isAccessibilityGranted: Boolean
        get() = PhoneHubAccessibilityService.isEnabled(this)

    /** 通知使用权（通知监听）是否已开启。 */
    internal val isNotifListenGranted: Boolean
        get() = ConnectionManager.isNotificationListenerEnabled()
    internal lateinit var statusText: TextView
    internal lateinit var titleText: TextView
    internal lateinit var pageContainer: FrameLayout
    internal lateinit var drawerLayout: DrawerLayout

    // 截图 Toast 防抖：同一消息 4 秒内只展示一次，避免“电脑截图已保存并发送”连续闪烁
    internal var lastScreenshotToastAtMs = 0L
    internal var lastScreenshotToastMsg = ""
    internal var isKeyboardFullscreen = false
    // 进入键盘全屏前的 requestedOrientation，退出时原样还原（否则会一直停在横屏）
    internal var keyboardPrevOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    internal var savedTab = 0   // Remember previous tab before entering keyboard fullscreen
    internal var currentTab = 0

    // 配置变化（旋转 / 内存回收 / 小窗）导致 Activity 重建时，要恢复到的页签。
    // 清单里已声明 smallestScreenSize|screenLayout，正常进小窗不再重建；这里是兜底。
    internal var restoreTab = 0

    // ===== 自定义界面背景 =====
    /** 选图时是否按「虚化」处理 */
    internal var bgWantBlur = false

    /** 相册选图回调：注册在字段初始化期，满足 registerForActivityResult 的调用时机 */
    internal val bgImagePicker = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri: android.net.Uri? ->
        if (uri != null) {
            val path = AppBackground.importImage(this, uri)
            if (path != null) {
                AppBackground.imagePath = path
                AppBackground.mode = if (bgWantBlur) "blur" else "image"
                AppBackground.save(this)
                refreshBackground()
                Toast.makeText(this, "背景已更新", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "读取图片失败", Toast.LENGTH_SHORT).show()
            }
        }
    }






    internal var volumeReceiver: BroadcastReceiver? = null  // 音量变化广播接收器（onDestroy 注销防泄漏）
    internal val pageCache = HashMap<Int, View>()

    // 电脑声音：常驻 WebView（退出界面后仍在后台播放），以及其后台容器
    internal var pcAudioWebView: WebView? = null
    // 「电脑声音」网页是否真的加载成功过。
    // 关键：enablePcAudio() 原来只在**首次创建** WebView 时调 loadUrl，
    // 一旦第一次没加载成功（隧道没通/页面被回收），之后把开关关掉再打开也永远不会重载 ——
    // 这正是 2026-09-25「手机端啥也听不到、桌面日志里连 HTTP 请求都没有」的根因。
    internal var pcAudioPageLoaded = false
    internal var pcAudioHost: FrameLayout? = null
    // 「电脑声音」页已并入「远程控制」页：收听开关在远程控制页里，
    // 这里记住开关状态与控件引用，好让通知栏的停止动作也能把开关同步回关闭。
    internal var pcAudioListening = false
    internal var pcAudioSwitchRef: com.google.android.material.materialswitch.MaterialSwitch? = null
    internal var pcAudioSwitchGuard = false   // 防止程序改 isChecked 时递归触发监听器
    internal var rootFrame: FrameLayout? = null
    // 「系统分享」进来的文件：还没连上电脑时先存这里，连上后自动补发
    internal var pendingShareFiles: List<Pair<android.net.Uri, String?>> = emptyList()

    companion object {
        // 供电脑声音媒体通知的「播放/暂停」按钮回调到当前 Activity
        var instance: MainActivity? = null

        // 系统「开始录制/投屏」授权框上"授权"按钮的坐标（用户实测：1080x2340 屏幕）。
        // 换机型/分辨率对不上时改这两个数即可；无障碍没授权时根本不会用到它。
        internal const val MIRROR_CONSENT_TAP_X = 792f
        internal const val MIRROR_CONSENT_TAP_Y = 2199f
        /**
         * 授权框弹出来需要一点时间，点太早会点空。
         * 实测 0.1s 太短（系统对话框还没画出来就点了 → 白点一下）；
         * 1 秒又太拖（用户要求更快），取 0.3s：对话框通常已经画好，等待感也基本没有。
         */
        internal const val MIRROR_CONSENT_TAP_DELAY_MS = 300L

        /** 电脑画面变换（铺满/缩放）的诊断日志 tag，排查「填不满」时用 logcat 过滤它。 */
        internal const val TAG_MIRROR_TF = "PhoneHubMirrorTf"

        // Activity 重建时用于恢复状态的键（见 onSaveInstanceState）
        internal const val STATE_CURRENT_TAB = "phonehub_current_tab"
        internal const val STATE_PC_AUDIO_LISTENING = "phonehub_pc_audio_listening"

        /**
         * 权限申请流程的版本号。**改了「要申请的权限集合」就把它 +1**：
         * 老安装里存着 `permissions_requested=true`，只改 Manifest 的话新权限永远不会被申请，
         * 靠版本号才能让升级安装也重跑一次申请。
         * v2：补上 Manifest 里漏声明的 READ_PHONE_STATE / CALL_PHONE / ACTIVITY_RECOGNITION /
         *     REQUEST_INSTALL_PACKAGES（详见 AndroidManifest.xml 对应注释）。
         */
        internal const val PERM_REQUEST_VERSION = 2
        internal const val KEY_PERM_REQUEST_VERSION = "permissions_requested_version"
    }
    internal var mirrorImageView: android.widget.ImageView? = null  // save.md 功能7 电脑画面显示
    internal var cameraImageView: android.widget.ImageView? = null  // save.md 功能8 电脑摄像头显示

    // 摄像头画面超时清理：2秒无新帧则清空画面
    internal val frameTimeoutHandler = android.os.Handler(android.os.Looper.getMainLooper())
    internal var mirrorFrameTimeoutRunnable: Runnable? = null
    internal var cameraFrameTimeoutRunnable: Runnable? = null

    // ───────────── 手机→电脑投屏（引擎整段来自 cs_apps/Screen_mirroring，端口 5423）─────────────
    // 采集/上传/内录/反向控制全在 PhoneHubMirrorService 里；这里只留界面用的状态。
    @Volatile internal var mirrorRunning = false
    internal var mirrorPendingIp = ""            // 授权回来后要用的目标地址
    internal var mirrorPendingPort = 5423
    internal var mirrorUiStatus: TextView? = null
    internal var mirrorUiBtn: android.widget.Button? = null
    /** 右侧「scrcpy 投屏」按钮（2026-10-24 双按钮方案） */
    internal var mirrorScrcpyBtn: android.widget.Button? = null
    /** 投屏「模式」下拉（0 音视频 / 1 仅音频 / 2 仅画面）。
     *  ⚠️ 2026-10-24：与「链路」（capture_video）**正交**，任何链路下都可切换，不再禁用。 */
    internal var mirModeSpinner: android.widget.Spinner? = null
    /** 电脑端是否具备 adb（由 pc_status 下发；false 时禁用 scrcpy 按钮） */
    @Volatile internal var pcAdbOk: Boolean = false
    /** 刷新两个投屏按钮的文案/可用状态 */
    internal var mirrorButtonsRefresh: (() -> Unit)? = null
    /** adb 状态轮询器（2026-10-24） */
    internal var mirrorAdbPoller: Runnable? = null
    internal val mainUiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    internal var mirrorUiFps: TextView? = null

    // 电脑画面的双指缩放/平移（相对"自适应铺满"基准的额外缩放与位移）
    internal var mirrorZoom = 1f
    internal var mirrorPanX = 0f
    internal var mirrorPanY = 0f
    internal val mirrorMatrix = android.graphics.Matrix()   // 当前生效的变换（用于坐标反算）
    internal var mirrorImgW = 0f
    internal var mirrorImgH = 0f
    // 鼠标最后位置（单击画面只是移动鼠标，左右键按钮用它作为点击位置）
    internal var mirrorMouseX = 0.5f
    internal var mirrorMouseY = 0.5f
    internal var mirrorPcStreamOn = true          // 电脑画面推流开关的乐观状态

    internal var isMirrorFullscreen = false
    internal var mirrorFullscreenComponents: List<View?>? = null

    /**
     * 进全屏前各控件**原本的可见性**快照，退出全屏时按原样还原。
     *
     * 为什么需要：退出时如果一律 `visibility = VISIBLE`，会把本该隐藏的控件
     * （底栏、页面内本来就 GONE 的按钮）点亮 —— 用户看到的「底部栏有概率蹦到顶端」
     * 就是底栏在不该出现的时候被点亮、又因 LinearLayout 排列被顶到上面。
     */
    internal var mirrorFullscreenPrevVisibility: HashMap<View, Int>? = null

    /**
     * 进全屏前投屏页根布局的 padding（left/top/right/bottom）。
     * 全屏时清零以做到真正贴边，退出时按原值恢复。
     */
    internal var mirrorOriginalPagePadding: IntArray? = null

    /** 上一帧打过的变换签名（见 applyMirrorTransform），用于抑制重复日志。 */
    internal var lastMirrorTfSig: String? = null

    /**
     * 进入投屏全屏时从 pageContainer 里摘掉的其它页面（缓存页，退出时再装回去）。
     * 不摘掉的话，背景透明的其它页面会叠在投屏页下面，电脑又没推流时就能看见它们。
     */
    internal var mirrorFullscreenHiddenPages: List<View>? = null

    /**
     * 进全屏前 mirrorFrame 的四个边距（left/top/right/bottom）。
     *
     * ⚠️ 只存**数值**，不存 LayoutParams 对象：全屏时会就地改那个对象，
     *    存对象等于存了改后的值，"还原"就是自欺欺人。
     */
    internal var mirrorOriginalFrameMargins: IntArray? = null

    // CameraX 实时摄像头预览
    internal var cameraProvider: androidx.camera.lifecycle.ProcessCameraProvider? = null
    internal var cameraInstance: androidx.camera.core.Camera? = null
    internal var cameraLensFacing = androidx.camera.core.CameraSelector.LENS_FACING_BACK
    @Volatile internal var cameraPreviewRunning = false
    internal var cameraExecutor: java.util.concurrent.ExecutorService? = null
    internal var cameraPreviewView: androidx.camera.view.PreviewView? = null
    // 摄像头帧上传的「单飞」闸门：同一时刻只允许一帧在传，传不完就丢新帧。
    // 之前每帧都 launch(Dispatchers.IO) 无上限并发，弱网下会堆积几十个请求互相拖慢，
    // 表现为画面越来越滞后（延迟累积）。丢帧保实时是这类实时流的标准取舍。
    internal val cameraUploadInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    // 摄像头采集目标分辨率。原先写死 1920x1080：手机端要为每帧做 RGBA 转换 + 旋转/镜像 +
    // JPEG 压缩，1080p 下这条链路成本很高，帧率上不去（用户反馈「两端都卡」）。
    // 降到 720p 后帧率明显更稳，画面在电脑窗口里看也足够清晰。
    // 摄像头推流分辨率：原来 1280x720。
    // 每帧要「整帧像素拷贝 → 旋转/镜像 → 720p JPEG 编码」，手机上太重 → 用户反馈"画面太太太卡"。
    // 降到 960x540：单帧成本大约砍一半（像素数少 44%），清晰度依然够看，优先保证流畅。
    // 想更清晰就把这两个值调大，但卡顿会回来。
    internal val CAMERA_TARGET_W = 960
    internal val CAMERA_TARGET_H = 540

    internal val SELECT_FILE_CODE = 1001
    internal val SELECT_APK_CODE = 1002

    // 推送网页 URL 历史条目（url + 方向标签 + 时间戳），持久化到 SharedPreferences
    internal data class UrlHistoryItem(val url: String, val direction: String, val timestamp: Long)
    internal val urlHistory = mutableListOf<UrlHistoryItem>()
    // 文字消息去重：已处理内容 → 处理时间戳，5秒内相同内容不再弹窗
    internal val handledTextContents = mutableMapOf<String, Long>()




    // 权限请求
    internal val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 结果忽略 */ }

    internal val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) Toast.makeText(this, "摄像头权限已授予", Toast.LENGTH_SHORT).show()
    }

    internal val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Toast.makeText(this, "录音权限已授予", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "录音权限被拒绝：投屏只能传画面，声音不可用", Toast.LENGTH_SHORT).show()
        }
    }

    internal val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* 结果忽略 */ }

    internal val allPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* 结果忽略 */ }

    // ============================== 手机 → 电脑投屏（参考工程引擎）==============================
    // 引擎整段来自 cs_apps/Screen_mirroring：手机把画面/内录推到电脑 5423 端口
    // （POST /upload、/audio_start、/audio、/stop），协议与端口与参考工程完全一致。
    // 这里只做四件事：连接探测、档位设置、屏幕录制授权、启停服务与状态显示。

    /** 屏幕录制授权回调：拿到 token 后交给 PhoneHubMirrorService 起投屏 */
    internal val mirrorConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            try {
                ConnectionManager.cacheMediaProjectionToken(result.resultCode, result.data!!)
                PhoneHubMirrorService.setPendingResult(result.resultCode, result.data!!)
                launchMirrorService(mirrorPendingIp, mirrorPendingPort)
            } catch (e: RuntimeException) {
                LogUtil.scrE("[投屏] 授权结果处理失败", e)
                setMirrorStatus("授权结果处理失败: ${e.message}")
            }
        } else {
            setMirrorStatus("屏幕录制授权被拒绝，可再点「开始投屏」重试")
        }
    }











    // 文字保存：用系统文件选择器（ACTION_CREATE_DOCUMENT）选择保存路径
    internal var pendingSaveText: String = ""
    internal val saveTextLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            val textToSave = pendingSaveText
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    contentResolver.openOutputStream(uri, "w")?.use { os ->
                        os.write(textToSave.toByteArray(Charsets.UTF_8))
                        os.flush()
                    }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "已保存", Toast.LENGTH_SHORT).show()
                    }
                } catch (e: Exception) {
                    Log.e("MainActivity", "保存文字失败", e)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "保存失败: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 不再无条件常亮：屏幕常亮只在投屏/观看电脑画面期间按需设置，避免正常使用时长亮耗电

        // 背景**必须在 setContentView 之前**加载并预热。
        // 否则首帧先用默认深灰画一帧，等 applyTo() 解码图片/做模糊时背景才换成用户设的那张 ——
        // 表现出来就是「图标闪一下之后背景又跳一次」。
        // 这里提前把 drawable 备好，setContentView 后第一帧就是最终背景。
        try {
            AppBackground.load(this)
            AppBackground.warmUp(this)
        } catch (_: Exception) {
        }
        setContentView(R.layout.activity_main)

        // Activity 重建（旋转 / 被系统回收 / 某些机型进小窗）时恢复状态：
        // 不恢复的话会「跳回首页 + 正在收听的电脑声音被自动关掉」。
        if (savedInstanceState != null) {
            restoreTab = savedInstanceState.getInt(STATE_CURRENT_TAB, 0)
            pcAudioListening = savedInstanceState.getBoolean(STATE_PC_AUDIO_LISTENING, false)
        }

        setupScreen = findViewById(R.id.setupScreen)
        mainContainer = findViewById(R.id.mainContainer)
        ipInput = findViewById(R.id.ipInput)
        portInput = findViewById(R.id.portInput)
        tokenInput = findViewById(R.id.tokenInput)
        pawUrlInput = findViewById(R.id.pawUrlInput)
        pawTokenInput = findViewById(R.id.pawTokenInput)
        connectBtn = findViewById(R.id.connectBtn)
        connectStatus = findViewById(R.id.connectStatus)
        statusText = findViewById(R.id.statusText)
        titleText = findViewById(R.id.titleText)
        pageContainer = findViewById(R.id.pageContainer)
        // 首页 ↔ 设置 支持左右滑动切换（其余页面不拦截手势，交给子 View 自己滚）。
        // 跟手拖动：按下后两页直接跟着手指走，抬手过半程或甩得够快才切页，否则弹回。
        (pageContainer as? SwipeFrameLayout)?.let { sw ->
            sw.onDragStart = { dir -> beginPageDrag(dir) }
            sw.onDrag = { dx -> updatePageDrag(dx) }
            sw.onDragEnd = { dx, v -> endPageDrag(dx, v) }
            sw.onDragCancel = { cancelPageDrag() }
        }
        rootFrame = findViewById(R.id.rootFrame)
        instance = this
        AppBackground.load(this)

        // M3 左侧抽屉：菜单键打开，条目由全部功能列表生成
        drawerLayout = findViewById(R.id.drawerLayout)
        findViewById<android.widget.ImageButton>(R.id.menuButton)?.setOnClickListener {
            drawerLayout.openDrawer(androidx.core.view.GravityCompat.START)
        }
        buildDrawerMenu()
        buildBottomBar()

        // 按设置应用「是否出现在最近任务卡片堆叠里」（清单默认排除，这里按用户设置覆盖）
        applyRecentsVisibility()

        // IP/端口/Token 缓存
        val prefs = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        ConnectionManager.getCachedIp()?.let { ipInput.setText(it) }
        if (ipInput.text.isBlank()) ipInput.setText("192.168.3.9")
        val cachedPort = prefs.getInt("cached_port", 0)
        if (cachedPort > 0) portInput.setText(cachedPort.toString()) else portInput.setText("58627")
        // 令牌统一从 ConnectionManager 读（唯一存储键 paw_token），不再另存 cached_token
        tokenInput.setText(ConnectionManager.getSecretToken())

        // Cloudflare 隧道配置（临时隧道地址每次会变，交给用户手动填写）。
        // 统一从 ConnectionManager 读取——它负责持久化并做旧键(cached_paw_*)迁移，
        // 之前这里另存一套 cached_paw_url/cached_paw_token，两边容易不同步。
        val cachedPawUrl = ConnectionManager.getPawUrl()
        if (cachedPawUrl.isNotBlank()) pawUrlInput.setText(cachedPawUrl)
        if (pawUrlInput.text.isBlank()) {
            pawUrlInput.setText("")
            pawUrlInput.hint = "例如 https://xxx.trycloudflare.com"
        }
        pawTokenInput.setText(ConnectionManager.getSecretToken())

        // Cloudflare 配置保存按钮
        findViewById<Button>(R.id.savePawBtn)?.setOnClickListener {
            val url = pawUrlInput.text.toString().trim()
            val token = pawTokenInput.text.toString().trim()
            if (url.isNotEmpty() && token.isNotEmpty()) {
                // setPawConfig 内部已持久化到统一键，这里不再另存 cached_paw_*
                ConnectionManager.setPawConfig(url, token)
                Toast.makeText(this, "Cloudflare 隧道设置已保存", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "隧道地址和令牌不能为空", Toast.LENGTH_SHORT).show()
            }
        }

        // Cloudflare 隧道连接按钮
        pawConnectBtn = findViewById(R.id.pawConnectBtn)
        pawLoadingOverlay = findViewById(R.id.pawLoadingOverlay)
        pawConnectBtn.setOnClickListener {
            val url = pawUrlInput.text.toString().trim()
            val token = pawTokenInput.text.toString().trim()
            if (url.isEmpty() || token.isEmpty()) {
                Toast.makeText(this, "请先填写隧道地址和 Token 并保存", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ConnectionManager.setPawConfig(url, token)
            // 显示加载遮罩，隐藏表单
            pawLoadingOverlay.visibility = View.VISIBLE
            findViewById<TextView>(R.id.pawLoadingText).text = "正在通过 Cloudflare 隧道连接..."
            ConnectionManager.connectPaw()
        }

        // Token 显示/隐藏切换
        val toggleBtn = findViewById<TextView>(R.id.toggleTokenVisibility)
        toggleBtn.setOnClickListener {
            if (tokenInput.inputType == (android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD)) {
                tokenInput.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                toggleBtn.text = "隐藏"
            } else {
                tokenInput.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                toggleBtn.text = "显示"
            }
            tokenInput.setSelection(tokenInput.text.length)
        }

        connectBtn.applyDarkTheme(primary = true)
        connectBtn.setOnClickListener { attemptConnect() }

        // 两种连接方式（局域网/端口 ↔ Cloudflare 隧道）拆成左右两页，不再平铺
        setupConnectionPager()

        // 首次使用授权卡片：绑定按钮 + 首次进入判断（无障碍已开就直接跳通知使用权）
        setupFirstRunPermissions()

        // 启动时自动请求所有权限（先弹说明弹窗，用户点"确定"后才发起授权跳转）
        promptAndRequestAllPermissions()

        setupTabs()
        // 防止 SharedFlow replay 导致重启后重复弹窗：把上次收到的文字标记为已处理
        ConnectionManager.lastReceivedText?.let { (fn, txt) ->
            handledTextContents["$fn|$txt"] = System.currentTimeMillis()
        }
        setupFlows()
        updateSetupVisibility()

        // 重建后恢复「接收电脑声音」：音频 WebView 已在 onDestroy 里销毁，
        // 光把开关设成选中是不够的（会变成"开关开着但没声音"），必须等界面就绪后重新拉起。
        if (pcAudioListening) {
            setupScreen.post {
                if (ConnectionManager.connectionState.value ==
                    ConnectionManager.ConnectionState.CONNECTED) {
                    enablePcAudio()
                } else {
                    pcAudioListening = false
                    syncPcAudioSwitch()
                }
            }
        }

        // 处理从通知启动的情况（应用被杀后重启）
        handleTextNotificationIntent(intent)
        handleFileTransferNotificationIntent(intent)
        handleShareIntent(intent)

        // 实时同步手机媒体音量变化到电脑端
        volumeReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    ConnectionManager.sendVolumeChanged(vol)
                } catch (_: Exception) {}
            }
        }
        // 防止 Activity 重建时残留旧注册导致重复注册：先尝试注销再注册
        try {
            unregisterReceiver(volumeReceiver)
        } catch (_: Exception) {}
        // targetSdk 34+ 动态注册广播必须指定 RECEIVER_EXPORTED/NOT_EXPORTED，否则抛 SecurityException
        val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(volumeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(volumeReceiver, filter)
        }

        // 使用 OnBackPressedDispatcher 替代已废弃的 onBackPressed()
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isKeyboardFullscreen) {
                    exitKeyboardFullscreen()
                    return
                }
                if (isMirrorFullscreen) {
                    exitMirrorFullscreen()
                    return
                }
                // 远程文件管理页（11）：系统返回先回上一级目录，到"我的电脑"再按才离开页面
                if (currentTab == 11 && pcNavUpAction?.invoke() == true) return
                // 工具箱里正在运行应用：返回键先交给 WebView（后退），没历史才退出应用
                if (currentTab == 18 && toolboxPage?.handleBack() == true) return
                if (currentTab != 0) {
                    switchTab(0, forward = false)
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })

        // 运行时自动启动轨迹记录：打开 App 即自动尝试连接电脑并上传（除非已运行）
        autoStartTrackService()

        // 启动画面由系统启动窗口承担（AppThemeStarting 的 windowBackground =
        // 纯黑 + 居中 160dp 图标），Activity 内不再叠一层 splash ——
        // 那样反而会在启动窗口之上再盖一层，图标偏小、还多一次淡入淡出。
    }


    override fun onDestroy() {
        // 投屏（手机→电脑）跑在 PhoneHubMirrorService 前台服务里，退出界面不停它；
        // 需要停的时候点页面上的「停止投屏」。
        // 注销音量广播接收器，防止 Activity 内存泄漏
        try {
            volumeReceiver?.let { unregisterReceiver(it) }
        } catch (_: IllegalArgumentException) {}
        volumeReceiver = null
        // 电脑声音 WebView 随 Activity 销毁；销毁前取消媒体通知，避免残留「正在播放」
        try { pcAudioWebView?.destroy() } catch (_: Exception) {}
        pcAudioWebView = null
        ConnectionManager.cancelPcMediaNotification()
        ConnectionManager.setPcAudioKeepAlive(false)
        // 工具箱运行中的应用：释放 WebView，避免泄漏
        try { toolboxPage?.destroy() } catch (_: Exception) {}
        instance = null
        super.onDestroy()
    }

    /**
     * 保存「当前页签」与「是否在收听电脑声音」。
     *
     * 用途：Activity 因配置变化重建时（旋转、被系统回收、个别机型进小窗），
     * 不保存就会跳回首页、收听开关还被自动关掉。真正的修复在清单的 configChanges，
     * 这里只是兜底。
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_CURRENT_TAB, currentTab)
        outState.putBoolean(STATE_PC_AUDIO_LISTENING, pcAudioListening)
    }









    /**
     * 左右滑动切页：只在**首页(0) 与 设置(16)** 之间生效，和底栏那两个入口一致。
     *
     * 现在是**跟手拖动**：[beginPageDrag] 在手势判定成立那一刻把目标页拉进容器摆到屏幕边，
     * [updatePageDrag] 每个 MOVE 让两页跟着手指走，[endPageDrag] 抬手时过半程（或甩得够快）
     * 才真正切页，否则弹回。[cancelPageDrag] 处理手势被打断。
     */
    internal class PageDrag(
        val oldView: View,
        val newView: View,
        val fromLeft: Boolean,
        val width: Float,
        val fromTab: Int,
        val target: Int
    ) {
        val oldEndX: Float get() = (if (fromLeft) width else -width) * 0.30f
        /** 最近一次的水平位移：手势被打断时按它弹回。 */
        var lastDx = 0f
    }

    internal var pageDrag: PageDrag? = null

    /**
     * 三页链（**视觉从左到右**的顺序）：主页(0) | 工具箱(18) | 设置(16)。
     * 注意 tab 序号不是单调的（18 > 16），所以「目标在左还是在右」必须按链条位置判断，
     * 不能看序号大小，否则工具箱(18)→设置(16) 会被误判成「从左边进」—— 那样新页摆错边、
     * 跟手进度恒为 0，就划不过去。
     */
    internal val swipeChain = listOf(0, 18, 16)














    /**
     * 工具箱主界面。需求见仓库根目录 `news.md`，实现全在 `com.phonehub.toolbox` 包里。
     * 宿主这边只负责：给它一个 View 位、提供它要的 4 个能力（见 [com.phonehub.toolbox.ToolboxHost]）。
     */
    internal var toolboxPage: com.phonehub.toolbox.ToolboxPage? = null

    internal fun getToolboxPage(): View =
        toolboxPage ?: com.phonehub.toolbox.ToolboxPage(this).also { toolboxPage = it }

    // ---- ToolboxHost 实现（工具箱要宿主提供的能力，就这 4 个）----

    internal var toolboxPickCallback: ((Uri) -> Unit)? = null

    /**
     * ⚠️ 文件选择器必须**在这里**注册：工具箱页面是懒加载的（用户第一次点底栏才创建），
     * 那一刻 Activity 早过了 onStart，再 registerForActivityResult 会抛
     * "LifecycleOwner is attempting to register while current state is RESUMED"。
     */
    internal val toolboxPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val cb = toolboxPickCallback
        toolboxPickCallback = null
        if (uri != null) cb?.invoke(uri)
    }

    override fun pickToolboxPtim(onPicked: (Uri) -> Unit) {
        toolboxPickCallback = onPicked
        try {
            // `.ptim` 没有注册的 MIME 类型，只能宽匹配
            toolboxPicker.launch(arrayOf("*/*"))
        } catch (e: Exception) {
            toolboxPickCallback = null
            Toast.makeText(this, "无法打开文件选择器：${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    internal var toolboxProjectionCallback: ((Int, Intent?) -> Unit)? = null

    /** 同上：Activity result 只能在 onCreate 之前注册，所以放在宿主这边。 */
    internal val toolboxProjection = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = toolboxProjectionCallback
        toolboxProjectionCallback = null
        cb?.invoke(result.resultCode, result.data)
    }

    override fun requestToolboxMediaProjection(
        onResult: (resultCode: Int, data: Intent?) -> Unit
    ) {
        toolboxProjectionCallback = onResult
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                as android.media.projection.MediaProjectionManager
            toolboxProjection.launch(mpm.createScreenCaptureIntent())
        } catch (e: Exception) {
            toolboxProjectionCallback = null
            onResult(Activity.RESULT_CANCELED, null)
        }
    }

    override fun setHostTopBarVisible(visible: Boolean) {
        // mainContainer 的子 View 顺序：顶栏(0) / pageContainer(1) / bottomBar(2)
        mainContainer.getChildAt(0)?.visibility = if (visible) View.VISIBLE else View.GONE
    }

    override fun showSoftKeyboard(view: View) {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(view, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        } catch (_: Exception) {
        }
    }

    override fun hideSoftKeyboard(view: View) {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    // ============================== 首页 ==============================

    // 首页功能项定义：name=显示名，icon=颜文字图标，tabIndex=对应tab索引（-1=文字弹窗）
    internal data class FuncInfo(val name: String, val icon: String, val tabIndex: Int)

    // 全部功能列表（每行3个，颜文字作为图标）
    internal val allFuncList: List<FuncInfo> = listOf(
        // 按需求「所有功能菜单、导航项中不要出现“首页”」——首页不再是可点击的菜单项，
        // 只通过底部栏图标 / 返回键回到首页。
        FuncInfo("文件传输", "📁", 1),
        FuncInfo("剪贴板", "📋", 4),
        FuncInfo("文字互传", "💬", -1),
        FuncInfo("媒体控制", "🎮", 2),
        // 投屏页：手机→电脑(5423) 与 电脑→手机(58627) 双向都在本页；电脑→手机进页自动拉取显示
        FuncInfo("投屏", "🖥️", 8),
        FuncInfo("摄像头", "📷", 9),
        FuncInfo("通知", "🔔", 10),
        FuncInfo("路线图", "🗺️", 6),
        FuncInfo("文件管理", "📂", 11),
        FuncInfo("电源管理", "⚡", 14),
        FuncInfo("推送网页", "🌐", 15),
        // 「电脑声音」已并入「远程控制」页（收听开关在那里），不再单独占一个入口
        FuncInfo("设置", "⚙️", 16)
    )

    /** dp 转 px */
    /**
     * 电脑端网卡累计流量 → 人类可读速率文本。
     *
     * 电脑端上报的是 `psutil.net_io_counters()` 的**累计字节数**（不是瞬时速率），
     * 所以这里用两次采样的差值 / 时间差算出瞬时速率。第一次采样只做基准，返回 "--"。
     */
    internal var lastNetSent = 0L
    internal var lastNetRecv = 0L
    internal var lastNetAtSent = 0L
    internal var lastNetAtRecv = 0L








    internal val REVEAL_MS get() = animMs(780L)
    internal val SLIDE_MS get() = animMs(400L)

    /**
     * 交错进入的起始时刻：揭示动画的**覆盖率过 85%** 之后才开始逐项淡入。
     *
     * 揭示用的是 DecelerateInterpolator(1.6)，半径占比 f(t) = 1-(1-t)^3.2；
     * 圆面积覆盖率 ≈ (r/R)²，要求 ≥0.85 → r/R ≥ 0.922 → 解出 t ≈ 0.549，
     * 取 55% 的时长。
     */
    internal val STAGGER_START_MS get() = REVEAL_MS * 55 / 100

    /** 交错进入的总时长上限：项数多时压缩每项间隔，避免整页要等一秒多才出现。 */
    internal val STAGGER_BUDGET_MS get() = animMs(1000L)

    /** 单页参与交错渐显的最大项数。放宽收集范围后，16 项容易在长页面上被截断。 */
    internal val STAGGER_MAX_ITEMS = 28

    /**
     * 左右滑动切页的防抖窗口（一次滑动手势只触发一次切换）。
     * ⚠️ 底栏**点击**不再用它 —— 连点要能打断正在播的转场。
     */
    internal val SWIPE_DEBOUNCE_MS get() = animMs(460L)

    /** 当前正在播放的揭示动画；切换时先 cancel，避免并发导致闪退。 */
    internal var revealAnimator: android.animation.Animator? = null

    /**
     * 当前圆形揭示的「进度快照」，用来在被打断时把**此刻的半径**反推出来。
     *
     * 为什么需要：官方 `ViewAnimationUtils.createCircularReveal` 返回的是 final 的
     * `RevealAnimator`，**读不到当前半径、也改不了剩余时长** —— 动画一开跑就只能
     * 等它播完、或者 cancel 掉让页面「啪」地全显，做不出打断。
     * 这里自己按「起始半径 + 时长 + 插值器」反推当前半径，打断时新页面就以这个半径、
     * 同一个圆心接着扩散，视觉上是一个圈换了内容继续长，既不回跳也不闪。
     *
     * ⚠️ 插值公式必须与 [revealCircle] 里用的 `DecelerateInterpolator(1.6f)` 一致：
     *    f(t) = 1 - (1-t)^(2 × 1.6) = 1 - (1-t)^3.2
     */
    internal class RevealSnapshot(
        val fromR: Float,
        val toR: Float,
        val durationMs: Long,
        val startedAt: Long
    ) {
        fun radiusAt(now: Long): Float {
            if (durationMs <= 0L) return toR
            val t = ((now - startedAt).toFloat() / durationMs).coerceIn(0f, 1f)
            val f = 1f - Math.pow((1f - t).toDouble(), 3.2).toFloat()
            return fromR + (toR - fromR) * f
        }
    }

    internal var activeReveal: RevealSnapshot? = null

    /** 平移转场里正在动的两页（滑出的 [out] / 滑入的 [inn]）与滑出终点，打断时要把它们快速走完。 */
    internal class SlideSnapshot(val out: View, val inn: View, val outEndX: Float)

    internal var activeSlide: SlideSnapshot? = null

    /**
     * 被打断的转场「收尾」用的时长。
     *
     * 原来 140ms：短到几乎看不见过程，一帧一晃就完了，观感是「硬切」而不是「收住」。
     * 打断要读得出来是**一次有方向的收尾**，得给足一个能看清的弧线；
     * 同时又要明显短于正常转场（SLIDE_MS），否则新页面会等它，手感变粘。
     * 取 220ms：约为正常平移的 55%，配合 DecelerateInterpolator 是一条干净的减速尾巴。
     */
    internal val RUSH_MS get() = animMs(220L)


    /**
     * 上一次「开启页面」时用的揭示圆心（**屏幕坐标**）。
     *
     * 需求「关闭动画是反向的开启动画」：关闭时必须沿原路收回**同一个**圆心，
     * 所以开启时把圆心记下来，关闭时复用。存屏幕坐标而不是 View 引用 ——
     * 开启时的那个按钮（首页网格/抽屉里的）在关闭时可能已经不可见或位置变了。
     */
    internal var lastRevealCenter: android.graphics.PointF? = null





















    /**
     * 底栏专用的「回首页」入口。
     * 全局规则要求菜单 / 导航项里不出现「首页」文字，而底栏单元格只绘制图标、不绘制文字，
     * 所以这里单独建一个 FuncInfo，不放进 allFuncList（抽屉菜单与首页网格都不会出现它）。
     */
    internal val homeFunc = FuncInfo("首页", "", 0)

    /**
     * 底栏「工具」入口（tabIndex = 18）。
     * 和 homeFunc 一样单独建一个 FuncInfo，不放进 allFuncList —— 抽屉菜单与首页网格都不会出现它。
     * ⚠️ 当前只是**占位**：页面内容待定，先保证点击不崩、底栏高亮能正常同步。
     */
    internal val toolsFunc = FuncInfo("工具", "🛠️", 18)

    /** 底部栏放的高频入口（按 tabIndex 挑选；其余功能仍可从首页网格/抽屉进入） */
    internal val bottomBarFuncs: List<FuncInfo> by lazy {
        listOf(homeFunc, toolsFunc) + allFuncList.filter { it.tabIndex == 16 }
    }
    internal var bottomSelected = 0


    /** 底部栏防抖时间戳：快速连点保护，避免并发切页闪退 */
    internal var lastBottomSwitchAt = 0L







    // 文件传输历史条目，持久化到 SharedPreferences。
    // 比早期版本多了：成功与否、本地路径、电脑侧路径（供「重新下载」）、缩略图文件名。
    internal data class FileHistoryItem(
        val time: Long,
        val text: String,
        val direction: String,
        val success: Boolean = true,
        val localPath: String = "",
        val pcPath: String = "",
        val thumb: String = ""
    )
    internal val fileHistory = mutableListOf<FileHistoryItem>()






    /**
     * 缩略图内存缓存。
     *
     * ⚠️ 原来是 [refreshFileHistoryList] 里的**局部** HashMap，每次刷新列表都重建。
     * 后果正是用户报的「传输历史的缩略图失常消失」：
     *   · ListView 复用行，getView 再次调用时缓存已空 → 又同步解码一次；
     *   · 解码要读盘 + 解大图，放在 getView 里做，卡住主线程，滑动/刷新时上一帧的图
     *     被 [ImageView.setImageDrawable] 清掉却还没能设上新的 → 那一格就是**空白**，
     *     而文件明明还在。
     * 提到字段里跨刷新复用，命中即秒设，不会再闪。
     */
    internal val thumbCache = HashMap<String, android.graphics.Bitmap?>()

    /** 正在后台生成缩略图的路径，避免同一张图被反复起线程。 */
    internal val thumbPending = HashSet<String>()




















    // 剪贴板页内 历史/收藏 切换状态
    internal var clipViewMode = "history"  // history / favorite


    // ============================== 移动路线图（LiveMap 控制台）==============================
    internal var locationUiHandler: Handler? = null
    internal var locationRefresh: Runnable? = null
    internal var locationBaseEt: EditText? = null
    internal var locationStatusTv: TextView? = null
    internal var locationStartBtn: Button? = null
    internal var locationD1Et: EditText? = null
    internal var locationD2Et: EditText? = null

    /** 定位权限回调：仅用于「开始记录」时申请前台定位权限 */
    internal val routeMapPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { res ->
        if (res[android.Manifest.permission.ACCESS_FINE_LOCATION] == true) doStartLocation()
        else Toast.makeText(this, "没有定位权限，无法记录轨迹", Toast.LENGTH_LONG).show()
    }










    // 绘图操作数据类（顶层定义，Kotlin 1.8 内部类不支持 data class）
    internal class BrushOp(val path: android.graphics.Path, val color: Int, val width: Float)
    internal class ArrowOp(val sx: Float, val sy: Float, var ex: Float, var ey: Float, val color: Int, val width: Float)
    internal class RectOp(val rect: android.graphics.RectF, val color: Int, val width: Float)
    internal class TextOp(val text: String, val x: Float, val y: Float, val color: Int, val size: Float)
    internal class MosaicOp(val points: MutableList<Pair<Float, Float>>)

    inner class AnnotationOverlayView(ctx: Context, val srcBitmap: android.graphics.Bitmap) : View(ctx) {
        internal val operations = mutableListOf<Any>()
        internal var currentOp: Any? = null
        var currentTool = "brush"
        internal var scale = 1f
        internal var offsetX = 0f
        internal var offsetY = 0f
        internal var mosaicBmp: android.graphics.Bitmap? = null

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0 && srcBitmap.width > 0) {
                scale = minOf(w.toFloat() / srcBitmap.width, h.toFloat() / srcBitmap.height)
                offsetX = (w - srcBitmap.width * scale) / 2f
                offsetY = (h - srcBitmap.height * scale) / 2f
                // 生成马赛克用的像素化位图
                val smallW = (srcBitmap.width / 15).coerceAtLeast(1)
                val smallH = (srcBitmap.height / 15).coerceAtLeast(1)
                val small = android.graphics.Bitmap.createScaledBitmap(srcBitmap, smallW, smallH, false)
                mosaicBmp = android.graphics.Bitmap.createScaledBitmap(small, srcBitmap.width, srcBitmap.height, false)
            }
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            canvas.save()
            canvas.translate(offsetX, offsetY)
            canvas.scale(scale, scale)
            canvas.drawBitmap(srcBitmap, 0f, 0f, null)
            for (op in operations) drawOp(canvas, op)
            currentOp?.let { drawOp(canvas, it) }
            canvas.restore()
        }

        internal fun drawOp(canvas: android.graphics.Canvas, op: Any) {
            when (op) {
                is BrushOp -> {
                    val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                    p.color = op.color; p.style = android.graphics.Paint.Style.STROKE
                    p.strokeWidth = op.width; p.strokeCap = android.graphics.Paint.Cap.ROUND
                    p.strokeJoin = android.graphics.Paint.Join.ROUND
                    canvas.drawPath(op.path, p)
                }
                is ArrowOp -> {
                    val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                    p.color = op.color; p.style = android.graphics.Paint.Style.STROKE
                    p.strokeWidth = op.width; p.strokeCap = android.graphics.Paint.Cap.ROUND
                    canvas.drawLine(op.sx, op.sy, op.ex, op.ey, p)
                    val angle = Math.atan2((op.ey - op.sy).toDouble(), (op.ex - op.sx).toDouble())
                    val len = 40f
                    canvas.drawLine(op.ex, op.ey,
                        (op.ex - len * Math.cos(angle - Math.PI / 6)).toFloat(),
                        (op.ey - len * Math.sin(angle - Math.PI / 6)).toFloat(), p)
                    canvas.drawLine(op.ex, op.ey,
                        (op.ex - len * Math.cos(angle + Math.PI / 6)).toFloat(),
                        (op.ey - len * Math.sin(angle + Math.PI / 6)).toFloat(), p)
                }
                is RectOp -> {
                    val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                    p.color = op.color; p.style = android.graphics.Paint.Style.STROKE
                    p.strokeWidth = op.width
                    canvas.drawRect(op.rect, p)
                }
                is TextOp -> {
                    val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                    p.color = op.color; p.textSize = op.size
                    p.typeface = android.graphics.Typeface.DEFAULT_BOLD
                    canvas.drawText(op.text, op.x, op.y, p)
                }
                is MosaicOp -> {
                    mosaicBmp?.let { mb ->
                        val radius = 25f
                        for ((x, y) in op.points) {
                            val srcLeft = (x - radius).toInt().coerceAtLeast(0)
                            val srcTop = (y - radius).toInt().coerceAtLeast(0)
                            val srcRight = (x + radius).toInt().coerceAtMost(srcBitmap.width)
                            val srcBottom = (y + radius).toInt().coerceAtMost(srcBitmap.height)
                            if (srcRight > srcLeft && srcBottom > srcTop) {
                                val srcRect = android.graphics.Rect(srcLeft, srcTop, srcRight, srcBottom)
                                val dstRect = android.graphics.RectF(srcLeft.toFloat(), srcTop.toFloat(), srcRight.toFloat(), srcBottom.toFloat())
                                canvas.drawBitmap(mb, srcRect, dstRect, null)
                            }
                        }
                    }
                }
            }
        }

        fun toBitmapX(viewX: Float) = (viewX - offsetX) / scale
        fun toBitmapY(viewY: Float) = (viewY - offsetY) / scale

        fun undo() { if (operations.isNotEmpty()) { operations.removeAt(operations.lastIndex); invalidate() } }
        fun hasOperations() = operations.isNotEmpty()

        fun exportBitmap(): android.graphics.Bitmap {
            val result = android.graphics.Bitmap.createBitmap(srcBitmap.width, srcBitmap.height, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(result)
            canvas.drawBitmap(srcBitmap, 0f, 0f, null)
            for (op in operations) drawOp(canvas, op)
            return result
        }

        override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
            val bx = toBitmapX(event.x)
            val by = toBitmapY(event.y)
            val sw = 6f / scale  // 统一笔宽（适应缩放）
            when (currentTool) {
                "brush" -> when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> { currentOp = BrushOp(android.graphics.Path().apply { moveTo(bx, by) }, 0xFFFF0000.toInt(), sw) }
                    android.view.MotionEvent.ACTION_MOVE -> { (currentOp as? BrushOp)?.path?.lineTo(bx, by); invalidate() }
                    android.view.MotionEvent.ACTION_UP -> { (currentOp as? BrushOp)?.path?.lineTo(bx, by); currentOp?.let { operations.add(it) }; currentOp = null; invalidate() }
                }
                "arrow" -> when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> { currentOp = ArrowOp(bx, by, bx, by, 0xFFFF0000.toInt(), sw) }
                    android.view.MotionEvent.ACTION_MOVE -> { (currentOp as? ArrowOp)?.let { it.ex = bx; it.ey = by }; invalidate() }
                    android.view.MotionEvent.ACTION_UP -> { (currentOp as? ArrowOp)?.let { it.ex = bx; it.ey = by }; currentOp?.let { operations.add(it) }; currentOp = null; invalidate() }
                }
                "rect" -> when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> { currentOp = RectOp(android.graphics.RectF(bx, by, bx, by), 0xFFFF0000.toInt(), sw) }
                    android.view.MotionEvent.ACTION_MOVE -> { (currentOp as? RectOp)?.rect?.apply { left = minOf(left, bx); top = minOf(top, by); right = maxOf(right, bx); bottom = maxOf(bottom, by) }; invalidate() }
                    android.view.MotionEvent.ACTION_UP -> { currentOp?.let { operations.add(it) }; currentOp = null; invalidate() }
                }
                "mosaic" -> when (event.action) {
                    android.view.MotionEvent.ACTION_DOWN -> { currentOp = MosaicOp(mutableListOf(bx to by)) }
                    android.view.MotionEvent.ACTION_MOVE -> { (currentOp as? MosaicOp)?.points?.add(bx to by); invalidate() }
                    android.view.MotionEvent.ACTION_UP -> { (currentOp as? MosaicOp)?.points?.add(bx to by); currentOp?.let { operations.add(it) }; currentOp = null; invalidate() }
                }
                "text" -> if (event.action == android.view.MotionEvent.ACTION_DOWN) {
                    val input = android.widget.EditText(this@MainActivity)
                    // 弹窗跟随主题：改用 MaterialAlertDialogBuilder（原来是平台对话框）
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(
                        this@MainActivity,
                        com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog
                    )
                        .setTitle("输入文字").setView(input)
                        .setPositiveButton("确定") { _, _ ->
                            val text = input.text.toString()
                            if (text.isNotEmpty()) { operations.add(TextOp(text, bx, by, 0xFFFF0000.toInt(), 40f)); invalidate() }
                        }.setNegativeButton("取消", null).show()
                }
            }
            return true
        }
    }

    internal fun showScreenshotViewer(file: File) {
        val v = LayoutInflater.from(this).inflate(R.layout.dialog_screenshot_viewer, null)
        v.findViewById<Button>(R.id.btnAnnotate).applyDarkTheme()
        v.findViewById<Button>(R.id.btnUndo).applyDarkTheme()
        v.findViewById<Button>(R.id.btnSavePng).applyDarkTheme(primary = true)
        v.findViewById<Button>(R.id.btnSendToPc).applyDarkTheme()
        v.findViewById<Button>(R.id.btnClose).applyDarkTheme()
        v.findViewById<Button>(R.id.toolBrush).applyDarkTheme()
        v.findViewById<Button>(R.id.toolText).applyDarkTheme()
        v.findViewById<Button>(R.id.toolArrow).applyDarkTheme()
        v.findViewById<Button>(R.id.toolRect).applyDarkTheme()
        v.findViewById<Button>(R.id.toolMosaic).applyDarkTheme()

        val img = v.findViewById<android.widget.ImageView>(R.id.screenshotImage)
        val originalBmp = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
        if (originalBmp != null) img.setImageBitmap(originalBmp)

        val overlayPlaceholder = v.findViewById<View>(R.id.annotationOverlay)
        val toolbar = v.findViewById<android.widget.LinearLayout>(R.id.annotationToolbar)
        val frameParent = overlayPlaceholder.parent as android.widget.FrameLayout

        // 创建批注视图（替换占位 View）
        var annotationView: AnnotationOverlayView? = null
        var annotationMode = false
        val toolButtons = mapOf(
            "brush" to v.findViewById<Button>(R.id.toolBrush),
            "text" to v.findViewById<Button>(R.id.toolText),
            "arrow" to v.findViewById<Button>(R.id.toolArrow),
            "rect" to v.findViewById<Button>(R.id.toolRect),
            "mosaic" to v.findViewById<Button>(R.id.toolMosaic)
        )

        fun selectTool(tool: String) {
            toolButtons.forEach { (name, btn) ->
                // 同通知页筛选条：MaterialButton 的 backgroundTint 会盖掉
                // setBackgroundColor/setBackgroundResource，选中态看不出区别。统一走 backgroundTintList。
                if (name == tool) {
                    btn.applySolidStyle(0xFFA9C7FF.toInt(), 0xFF000000.toInt())
                } else {
                    btn.applySolidStyle(
                        resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh),
                        resolveAttrColor(android.R.attr.textColorPrimary)
                    )
                }
            }
            annotationView?.currentTool = tool
        }

        fun setAnnotationMode(on: Boolean) {
            annotationMode = on
            toolbar.visibility = if (on) View.VISIBLE else View.GONE
            if (on && annotationView == null && originalBmp != null) {
                frameParent.removeView(overlayPlaceholder)
                annotationView = AnnotationOverlayView(this, originalBmp).apply {
                    visibility = View.VISIBLE
                    layoutParams = android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                frameParent.addView(annotationView)
                selectTool("brush")
            }
            annotationView?.visibility = if (on) View.VISIBLE else View.GONE
            v.findViewById<Button>(R.id.btnAnnotate).text = if (on) "退出批注" else "批注"
        }

        v.findViewById<Button>(R.id.btnAnnotate).setOnClickListener { setAnnotationMode(!annotationMode) }
        toolButtons.forEach { (tool, btn) -> btn.setOnClickListener { selectTool(tool) } }

        v.findViewById<Button>(R.id.btnUndo).setOnClickListener {
            annotationView?.undo()
            if (annotationView?.hasOperations() != true) {
                Toast.makeText(this, "无可撤销操作", Toast.LENGTH_SHORT).show()
            }
        }

        v.findViewById<Button>(R.id.btnSavePng).setOnClickListener {
            val bmpToSave = if (annotationView != null && annotationView!!.hasOperations()) {
                annotationView!!.exportBitmap()
            } else {
                originalBmp
            }
            if (bmpToSave != null) {
                try {
                    val saveName = if (annotationView?.hasOperations() == true) {
                        file.nameWithoutExtension + "_annotated.png"
                    } else { file.name }
                    val saveDir = File(getExternalFilesDir(null), "Received")
                    val saveFile = File(saveDir, saveName)
                    val fos = java.io.FileOutputStream(saveFile)
                    bmpToSave.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos)
                    fos.close()
                    Toast.makeText(this, "已保存: ${saveFile.absolutePath}", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(this, "保存失败: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        v.findViewById<Button>(R.id.btnSendToPc).setOnClickListener {
            val sendFile = if (annotationView != null && annotationView!!.hasOperations()) {
                try {
                    val tmpFile = File(getExternalFilesDir(null), "annotated_tmp.png")
                    val fos = java.io.FileOutputStream(tmpFile)
                    annotationView!!.exportBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos)
                    fos.close()
                    tmpFile
                } catch (e: Exception) { file }
            } else { file }
            ConnectionManager.sendFile(sendFile)
            Toast.makeText(this, "已开始回传", Toast.LENGTH_SHORT).show()
        }

        val dialog = AlertDialog.Builder(this).setView(v).setCancelable(true).create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()
        v.findViewById<Button>(R.id.btnClose).setOnClickListener { dialog.dismiss() }
    }

    // ============================== 投屏 ==============================





















    internal val activeNotifItems = mutableListOf<ConnectionManager.NotificationItem>()
    internal val notifHistoryItems = mutableListOf<ConnectionManager.NotificationItem>()




    internal var pcCurPath = "C:\\"
    internal var pcInDrives = true
    // 远程文件管理页的「返回上一级」实现（页面构建时赋值）。
    // 返回 true = 已在本页内处理，系统返回键不该退出页面。
    internal var pcNavUpAction: (() -> Boolean)? = null
    // 「手机点名下载电脑文件」时记下 文件名 → 电脑侧路径，传输完成后写进历史，
    // 供长按记录「重新下载」用（PC 发文件只带文件名，不带路径）。
    internal val pendingPcPaths = HashMap<String, String>()
    internal var currentPcDrives = listOf<ConnectionManager.PcDriveInfo>()






















    /** 网页 ↔ 原生 桥：网页按钮调用，用于同步播放状态与控制电脑媒体键 */
    internal class PcAudioBridge : Any() {
        @JavascriptInterface
        fun setPlaying(playing: Boolean) {
            // 同步收听状态（投屏启动前用它做互斥检查）
            ConnectionManager.setPcAudioWebPlaying(playing)
            // 手机端是否在收听 → 播放期间持有唤醒/WiFi 锁，保证切后台/息屏后仍在收听
            ConnectionManager.setPcAudioKeepAlive(playing)
            // 上报给电脑端做互斥仲裁：若电脑端正在「试听手机声音」，会否决并让手机停止收听
            ConnectionManager.sendAction("pc_audio_listen", mapOf("on" to playing))
        }

        @JavascriptInterface
        fun setPcPlaying(playing: Boolean) {
            // 电脑端是否在放声音 → 通知栏「播放/暂停」按钮图标
            ConnectionManager.pcMediaPlaying = playing
            ConnectionManager.updatePcMediaNotification()
        }

        @JavascriptInterface
        fun setMedia(title: String, artist: String, album: String, cover: String, status: String) {
            ConnectionManager.updatePcMediaFromWeb(title, artist, album, cover, status)
        }

        @JavascriptInterface
        fun prev() {
            ConnectionManager.sendMediaCommand("media_prev")
        }

        @JavascriptInterface
        fun next() {
            ConnectionManager.sendMediaCommand("media_next")
        }
    }



    /** 「在后台任务中显示本应用」的设置键。默认 false —— 与原来 excludeFromRecents 的行为一致。 */
    internal val KEY_SHOW_IN_RECENTS = "show_in_recents"

    // ============================== 动画速度 ==============================

    /** 动画速度倍率（存 SharedPreferences，float）。默认 1.0×。 */
    internal val KEY_ANIM_SCALE = "anim_scale"
    internal val MIN_ANIM_SCALE = 0.5f
    internal val MAX_ANIM_SCALE = 2.0f







    internal fun attemptConnect() {
        val ip = ipInput.text.toString().trim()
        if (ip.isEmpty()) {
            Toast.makeText(this, "请输入IP地址", Toast.LENGTH_SHORT).show()
            return
        }
        val portStr = portInput.text.toString().trim()
        val port = if (portStr.isNotEmpty()) portStr.toIntOrNull() ?: 58627 else 58627
        val token = tokenInput.text.toString().trim().ifEmpty { "541881452418845" }

        // 只缓存端口；令牌由 ConnectionManager.connect() 统一持久化到 paw_token
        val prefs = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putInt("cached_port", port)
            .apply()

        connectBtn.isEnabled = false
        connectStatus.text = "正在连接..."
        ConnectionManager.connect(ip, port, token)
    }

    // ============================== Flow 收集 ==============================

    internal fun setupFlows() {
        // 传输完成 → 写传输历史。**必须全局监听**：以前这段在文件传输页的构建函数里，
        // 页面没创建过就不注册，于是"在别的页面收到的文件"不会进历史
        // （典型表现：远程控制里点截图、文件收下了，但文件传输页的历史里没有）。
        lifecycleScope.launch {
            ConnectionManager.completedTransfer.collect { transfer ->
                val direction = if (transfer.sending) "发送" else "接收"
                // 手机点名下载的文件记下了电脑侧路径 → 一起写进历史，供长按「重新下载」
                val pcPath = pendingPcPaths.remove(transfer.fileName) ?: ""
                addFileHistory(
                    transfer.fileName, direction,
                    success = true,
                    localPath = transfer.localPath,
                    pcPath = pcPath
                )
            }
        }

        // 「下载并打开」：文件收完后自动用系统默认应用打开（同样要全局，否则页面没打开就不生效）
        lifecycleScope.launch {
            ConnectionManager.autoOpenFile.collect { uri ->
                openReceivedFile(uri)
            }
        }

        // 传输失败/取消也记一条（用户要求"不管成功与否都显示在传输历史里"）
        lifecycleScope.launch {
            ConnectionManager.transferFailed.collect { transfer ->
                val direction = if (transfer.sending) "发送" else "接收"
                val pcPath = pendingPcPaths.remove(transfer.fileName) ?: ""
                addFileHistory(
                    transfer.fileName, direction,
                    success = false,
                    localPath = transfer.localPath,
                    pcPath = pcPath
                )
            }
        }
        lifecycleScope.launch {
            ConnectionManager.connectionState.collect { state ->
                when (state) {
                    ConnectionManager.ConnectionState.DISCONNECTED -> {
                        connectBtn.isEnabled = true
                        pawLoadingOverlay.visibility = View.GONE
                        val msg = ConnectionManager.connectionMessage.value
                        connectStatus.text = if (msg.startsWith("WiFi 连接失败") || msg.startsWith("ADB 连接失败")) msg else "未连接"
                        statusText.text = "未连接"
                        statusText.setTextColor(0xFFF2B8B5.toInt())
                        // 清除首页缓存，下次进入时重建
                        pageCache.remove(0)
                        // 更新设置页连接信息
                        pageCache[16]?.findViewById<TextView>(R.id.infoStatus)?.text = "状态: 未连接"
                        pageCache[16]?.findViewById<TextView>(R.id.infoStatus)?.setTextColor(0xFFF2B8B5.toInt())
                        pageCache[16]?.findViewById<TextView>(R.id.infoChannel)?.text = "通道: 无"
                        pageCache[16]?.findViewById<TextView>(R.id.infoIp)?.text = "IP: 未知"
                        updateSetupVisibility()
                    }
                    ConnectionManager.ConnectionState.CONNECTING -> {
                        connectBtn.isEnabled = false
                        val msg = ConnectionManager.connectionMessage.value
                        connectStatus.text = if (msg.startsWith("检测到 ADB 通道") || msg.startsWith("ADB 连接失败")) msg else "连接中..."
                        statusText.text = "连接中..."
                        statusText.setTextColor(0xFFFFB900.toInt())
                        pageCache.remove(0)
                        pageCache[16]?.findViewById<TextView>(R.id.infoStatus)?.text = "状态: 连接中..."
                        pageCache[16]?.findViewById<TextView>(R.id.infoStatus)?.setTextColor(0xFFFFB900.toInt())
                    }
                    ConnectionManager.ConnectionState.CONNECTED -> {
                        connectBtn.isEnabled = true
                        pawLoadingOverlay.visibility = View.GONE
                        connectStatus.text = "已连接"
                        statusText.text = "已连接"
                        statusText.setTextColor(0xFF7BD88F.toInt())
                        // 清除首页缓存，让首页重建时显示最新连接状态/通道
                        pageCache.remove(0)
                        // 更新设置页连接信息
                        pageCache[16]?.findViewById<TextView>(R.id.infoStatus)?.text = "状态: 已连接"
                        pageCache[16]?.findViewById<TextView>(R.id.infoStatus)?.setTextColor(0xFF7BD88F.toInt())
                        pageCache[16]?.findViewById<TextView>(R.id.infoIp)?.text = "IP: ${ConnectionManager.getPcIp() ?: "未知"}"
                        updateSetupVisibility()
                        // 连接成功后发送本地 URL 历史给电脑端同步
                        if (urlHistory.isEmpty()) loadUrlHistory()
                        ConnectionManager.sendUrlHistorySync(
                            urlHistory.map { Triple(it.url, it.direction, it.timestamp) }
                        )
                        try { ConnectionManager.sendAction("get_volume") } catch (_: Exception) {}

                        // 连上之前用「系统分享」发进来的文件，这时补发
                        if (pendingShareFiles.isNotEmpty()) {
                            val pending = pendingShareFiles
                            pendingShareFiles = emptyList()
                            sendSharedFiles(pending)
                        }
                    }
                }
            }
        }

        lifecycleScope.launch {
            ConnectionManager.connectionMessage.collect { msg ->
                val state = ConnectionManager.connectionState.value
                if (state == ConnectionManager.ConnectionState.DISCONNECTED && msg == "未连接") {
                    connectStatus.text = "未连接"
                } else {
                    connectStatus.text = msg
                }
            }
        }

        // 收集截图结果事件，显示 Toast 提示
        lifecycleScope.launch {
            ConnectionManager.screenshotResult.collect { msg ->
                val now = System.currentTimeMillis()
                if (msg == lastScreenshotToastMsg && now - lastScreenshotToastAtMs < 4000) return@collect
                lastScreenshotToastMsg = msg
                lastScreenshotToastAtMs = now
                android.widget.Toast.makeText(this@MainActivity, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }

        // 全局监听电脑端发来的摄像头切换请求
        lifecycleScope.launch {
            ConnectionManager.cameraSwitchRequest.collect {
                performCameraSwitch(cameraPreviewRunning)
            }
        }

        // 全局监听电脑端发来的摄像头推流命令（S8a）。
        // 电脑端点「查看手机摄像头」会直接下发 camera_start，此时手机很可能从未打开过摄像头页，
        // 所以先切到该页把视图建出来（switchTab 会同步创建并缓存 pageCache[9]）再启动推流；
        // 整个过程不需要用户在手机上做任何确认 —— 与「电脑端可直接查看」的诉求一致。
        lifecycleScope.launch {
            ConnectionManager.cameraPushCommand.collect { command ->
                when (command.action) {
                    "start" -> {
                        if (!cameraPreviewRunning) {
                            if (cameraPreviewView == null) {
                                getPageView(9)   // 先把视图建出来（会设置 cameraPreviewView）
                                switchTab(9)     // 再切到该页：CameraX 预览需要 PreviewView 真正上屏
                            }
                            startCameraPush()
                        }
                    }
                    "stop" -> stopCameraPush()
                }
            }
        }

        // 全局监听电脑端发来的投屏命令（S5）
        lifecycleScope.launch {
            ConnectionManager.mirrorCommand.collect { cmd ->
                when (cmd.action) {
                    "start" -> {
                        // 电脑端请求开始投屏：和手机端点「开始投屏」走同一条路
                        // （没有授权时手机会弹系统授权框，地址由电脑端随命令带下来）
                        //
                        // 2026-10-23：电脑端那两个下拉（投屏方式 / 音频质量）随命令下发，
                        // 这里先写进 prefs 并同步手机上对应的下拉，再按新档位启动。
                        try {
                            cmd.mode?.let {
                                PhoneHubMirrorService.setMirrorMode(this@MainActivity, it)
                                (findViewById<android.widget.Spinner>(R.id.mirMode))
                                    ?.setSelection(it.coerceIn(0, 2))
                            }
                            cmd.audio?.let {
                                PhoneHubMirrorService.setAudioLevel(this@MainActivity, it)
                                (findViewById<android.widget.Spinner>(R.id.mirAudio))
                                    ?.setSelection(it.coerceIn(0, 2))
                            }
                        } catch (_: Exception) {
                        }
                        // ★ Round2 #1 真因（2026-10-26）：电脑在**投屏中**改「投屏方式」时，
                        //   以前这里只写 prefs、然后 `if (!mirrorRunning)` 直接跳过 → **服务没收到任何动作**。
                        //   于是手机 prefs 已是「仅音频」但虚拟屏/H.264 编码器还在跑：
                        //   JPEG 路径靠采集回调的 mode 门控确实不发帧，但 **H.264 路径没有 mode 门控**，
                        //   编码器继续出 NAL → /upload 继续满速上传 = 用户报的「切仅音频还在发画面」。
                        //   现在：已在投屏 → 热应用新档位（会按 wantVideo 拆屏/停编码器/停帧上传线程）。
                        if (isMirrorRunningActual()) {
                            LogUtil.scrI("[投屏] 电脑端改档位（mode=${cmd.mode} audio=${cmd.audio}），热应用")
                            applyMirrorSettingsIfRunning()
                            mirrorButtonsRefresh?.invoke()
                        } else {
                            if (PhoneHubAccessibilityService.instance == null) {
                                Toast.makeText(this@MainActivity, "无障碍服务未开启，正在引导开启...", Toast.LENGTH_LONG).show()
                                try {
                                    startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                } catch (_: Exception) {}
                            }
                            startMirrorFlow(cmd.ip, cmd.port)
                        }
                    }
                    "stop" -> {
                        // 用**服务真实状态**判断：Activity 重建后 mirrorRunning 字段是 false，
                        // 用字段会漏掉电脑端的停止指令（手机继续投屏/上传）。
                        if (isMirrorRunningActual()) stopMirrorFlow()
                    }
                    "restart" -> {
                        // 2026-10-24：画面采集开关变了（例如电脑端 adb 连不上、
                        // 要回退到自研投屏）。现在是**热应用**：只发 ACTION_APPLY_SETTINGS，
                        // 由服务按新的 capture_video 按需建/拆虚拟屏 —— 不再
                        // "停服务 + 900ms + 起服务"，避免断流重连、电脑端窗口重开。
                        // （prefs 里的 capture_video 由 ConnectionManager 收到命令时已写好）
                        applyMirrorSettingsIfRunning()
                        mirrorButtonsRefresh?.invoke()
                    }
                }
            }
        }

        // 画质/音质/模式不再由电脑端下发：档位存在 PhoneHubMirrorService 里，
        // 由本页的三个下拉框直接写入（参考工程的做法）。

        lifecycleScope.launch {
            ConnectionManager.currentChannel.collect { channel ->
                val channelName = when (channel) {
                    ConnectionManager.ChannelType.WIFI -> "WiFi 直连"
                    // ConnectionManager.ChannelType.PAW -> "Cloudflare 隧道"  // 【禁止删除】PAW 通道显示
                    ConnectionManager.ChannelType.ADB -> "adb通道"
                    else -> "无"
                }
                pageCache[0]?.findViewById<TextView>(R.id.channelHome)?.text = "通道: $channelName"
                // 设置页是 index 17（非 16），修正后才能正常更新设置页连接信息
                pageCache[16]?.findViewById<TextView>(R.id.infoChannel)?.text = "通道: $channelName"
            }
        }

        // S6: 全局监听电脑端发来的声音传输控制指令（开始/停止「电脑声音→手机」）
        lifecycleScope.launch {
            ConnectionManager.audioControl.collect { cmd ->
                when (cmd.action) {
                    "start" -> {
                        ConnectionManager.startPcAudioPolling()
                        ConnectionManager.sendMediaCommand("audio_start")
                    }
                    "stop" -> {
                        ConnectionManager.stopPcAudioPolling()
                        ConnectionManager.sendMediaCommand("audio_stop")
                    }
                }
            }
        }

        lifecycleScope.launch {
            ConnectionManager.phoneMemUsage.collect { mem ->
                // 需求：停止获取手机运行内存 —— 不再刷新手机内存指标
            }
        }

        lifecycleScope.launch {
            ConnectionManager.receivedClipboard.collect { text ->
                if (text != null) {
                    pageCache[4]?.findViewById<TextView>(R.id.currentClipText)?.text = text
                }
            }
        }

        // 电脑端 CPU / 内存 / 上传 / 下载：由 pcStatus 状态流统一刷新到主页「电脑状态」四宫格
        lifecycleScope.launch {
            ConnectionManager.pcStatus.collect { st ->
                val p = pageCache[0] ?: return@collect
                fillHomePcStats(p, st)
            }
        }

        // 电脑端媒体信息更新
        lifecycleScope.launch {
            ConnectionManager.mediaInfo.collect { info ->
                pageCache[2]?.findViewById<TextView>(R.id.mediaInfoText)?.text = info
            }
        }

        // collect receivedText 流，显示接收到的文字（基于内容去重，5秒内相同内容不重复弹窗）
        lifecycleScope.launch {
            ConnectionManager.receivedText.collect { (filename, text) ->
                val key = "$filename|$text"
                val lastHandled = handledTextContents[key]
                if (lastHandled != null && System.currentTimeMillis() - lastHandled < 5000) {
                    return@collect  // 5秒内已处理过，跳过
                }
                showReceivedTextDialog(filename, text)
            }
        }

        // 文件传输进度收集：包含速度采样（最近 4 秒）、UI 状态切换、完成按钮
        lifecycleScope.launch {
            // 手机端速度采样：(ts_ms, sent_bytes)，用于平滑速度显示
            val speedSamples = ArrayDeque<Pair<Long, Long>>()
            var lastTransferDir = "" // 记录"发送中"/"接收中"用于完成时区分
            ConnectionManager.fileTransferProgress.collect { progress ->
                val v = pageCache[1] ?: return@collect
                if (progress != null) {
                    // 传输开始：显示进度条容器和按钮容器
                    v.findViewById<LinearLayout>(R.id.fileProgressContainer)?.visibility = View.VISIBLE
                    v.findViewById<LinearLayout>(R.id.fileTransferBtnContainer)?.visibility = View.VISIBLE
                    v.findViewById<TextView>(R.id.fileNameText)?.text = progress.fileName
                    val pct = if (progress.total > 0) ((progress.sent * 100) / progress.total).toInt() else 0
                    v.findViewById<ProgressBar>(R.id.fileProgress)?.progress = pct
                    // 智能格式化大小
                    fun fmtSize(b: Long): String {
                        return when {
                            b >= 1024L * 1024 * 1024 -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
                            b >= 1024L * 1024 -> "%.1f MB".format(b / (1024.0 * 1024))
                            b >= 1024L -> "%.0f KB".format(b / 1024.0)
                            else -> "$b B"
                        }
                    }
                    v.findViewById<TextView>(R.id.fileProgressText)?.text = "${fmtSize(progress.sent)} / ${fmtSize(progress.total)}"
                    v.findViewById<Button>(R.id.cancelFileBtn)?.isEnabled = true
                    v.findViewById<Button>(R.id.pauseFileBtn)?.isEnabled = true
                    v.findViewById<Button>(R.id.pauseFileBtn)?.text = "暂停"
                    v.findViewById<Button>(R.id.selectFileBtn)?.isEnabled = false
                    v.findViewById<Button>(R.id.doneFileBtn)?.visibility = View.GONE
                    v.findViewById<Button>(R.id.doneFileBtn)?.isEnabled = false
                    // 记录方向标记以便完成时区分
                    if (progress.receiving) {
                        lastTransferDir = "接收"
                    } else {
                        lastTransferDir = "发送"
                    }
                    // 采样（仅有效进度）
                    if (progress.sent > 0) {
                        val now = System.currentTimeMillis()
                        speedSamples.addLast(now to progress.sent)
                        // 仅保留 4 秒内的样本
                        while (speedSamples.isNotEmpty() && now - speedSamples.first().first > 4000) {
                            speedSamples.removeFirst()
                        }
                        // 计算速度（需要至少 2 个样本）
                        if (speedSamples.size >= 2) {
                            val first = speedSamples.first()
                            val last = speedSamples.last()
                            val dt = (last.first - first.first).coerceAtLeast(100L)
                            val speedBps = ((last.second - first.second) * 1000L / dt).toDouble()
                            // 暂停期间不计算速度和剩余时间
                            if (ConnectionManager.transferPausedFromPc.value) {
                                v.findViewById<TextView>(R.id.fileSpeedText)?.text = "已暂停"
                            } else if (speedBps > 0) {
                                val speedText = if (speedBps >= 1024.0 * 1024) {
                                    "%.2f MB/s".format(speedBps / (1024.0 * 1024.0))
                                } else {
                                    "%.0f KB/s".format(speedBps / 1024.0)
                                }
                                // 计算剩余时间
                                val remaining = progress.total - progress.sent
                                val etaSec: Double = if (speedBps > 0) remaining / speedBps else 0.0
                                val etaStr = if (etaSec > 0 && remaining > 0) {
                                    val sec = etaSec.toInt()
                                    if (sec < 60) "${sec}秒"
                                    else if (sec < 3600) "${sec / 60}分${sec % 60}秒"
                                    else "${sec / 3600}时${(sec % 3600) / 60}分"
                                } else ""
                                v.findViewById<TextView>(R.id.fileSpeedText)?.text = if (etaStr.isNotEmpty()) "$speedText · 剩余 $etaStr" else speedText
                            }
                        }
                    }
                } else {
                    // 进度被清空 - 区分完成/取消/中断
                    speedSamples.clear()
                    if (ConnectionManager.transferCompleted.value) {
                        // 真正完成：**不再要用户点「完成」**（2026-10-20 用户要求去掉这一步）。
                        // 以前这里亮出 doneFileBtn，用户必须点一下才写历史 + 复位；
                        // 现在直接自动归档 + 复位，页面立刻回到空闲。
                        // ⚠️ 这和「角标等 30 秒再关」是两回事，那个不动。
                        v.findViewById<ProgressBar>(R.id.fileProgress)?.progress = 100
                        val nameView = v.findViewById<TextView>(R.id.fileNameText)
                        val raw = nameView?.text?.toString() ?: ""
                        nameView?.text = "${lastTransferDir}完成: $raw"
                        val record = raw
                            .removePrefix("发送中: ").removePrefix("接收中: ")
                            .removePrefix("发送完成: ").removePrefix("接收完成: ")
                        if (record.isNotEmpty() && record != "等待传输..." && record != "已取消") {
                            addFileHistory(record, lastTransferDir)
                        }
                        resetFileTransferUi(v)
                    } else {
                        // 取消/中断：重置界面到空闲状态，允许选择新文件
                        v.findViewById<ProgressBar>(R.id.fileProgress)?.progress = 0
                        v.findViewById<TextView>(R.id.fileProgressText)?.text = ""
                        v.findViewById<TextView>(R.id.fileSpeedText)?.text = ""
                        v.findViewById<Button>(R.id.cancelFileBtn)?.isEnabled = false
                        v.findViewById<Button>(R.id.pauseFileBtn)?.isEnabled = false
                        v.findViewById<Button>(R.id.pauseFileBtn)?.text = "暂停"
                        v.findViewById<Button>(R.id.selectFileBtn)?.isEnabled = true
                        v.findViewById<Button>(R.id.doneFileBtn)?.visibility = View.GONE
                        v.findViewById<Button>(R.id.doneFileBtn)?.isEnabled = false
                        v.findViewById<LinearLayout>(R.id.fileProgressContainer)?.visibility = View.GONE
                        v.findViewById<LinearLayout>(R.id.fileTransferBtnContainer)?.visibility = View.GONE
                    }
                }
            }
        }

        // 订阅 PC 发来的暂停事件，同步手机端按钮文字
        lifecycleScope.launch {
            ConnectionManager.transferPausedFromPc.collect { paused ->
                val v = pageCache[1] ?: return@collect
                val btn = v.findViewById<Button>(R.id.pauseFileBtn) ?: return@collect
                if (paused) {
                    btn.text = "继续"
                    v.findViewById<TextView>(R.id.fileSpeedText)?.text = "已暂停(对端)"
                } else {
                    btn.text = "暂停"
                    v.findViewById<TextView>(R.id.fileSpeedText)?.text = "继续传输..."
                }
            }
        }

        // 订阅 PC 发来的取消事件，重置手机端界面并提示用户
        lifecycleScope.launch {
            ConnectionManager.transferCancelledFromPc.collect { _ ->
                val v = pageCache[1] ?: return@collect
                v.findViewById<TextView>(R.id.fileNameText)?.text = "对端已取消"
                v.findViewById<ProgressBar>(R.id.fileProgress)?.progress = 0
                v.findViewById<TextView>(R.id.fileProgressText)?.text = ""
                v.findViewById<TextView>(R.id.fileSpeedText)?.text = ""
                v.findViewById<Button>(R.id.cancelFileBtn)?.isEnabled = false
                v.findViewById<Button>(R.id.pauseFileBtn)?.isEnabled = false
                v.findViewById<Button>(R.id.pauseFileBtn)?.text = "暂停"
                v.findViewById<Button>(R.id.selectFileBtn)?.isEnabled = true
                v.findViewById<Button>(R.id.doneFileBtn)?.visibility = View.GONE
                v.findViewById<Button>(R.id.doneFileBtn)?.isEnabled = false
                v.findViewById<LinearLayout>(R.id.fileProgressContainer)?.visibility = View.GONE
                v.findViewById<LinearLayout>(R.id.fileTransferBtnContainer)?.visibility = View.GONE
                // Toast 提示用户
                android.widget.Toast.makeText(this@MainActivity, "电脑端已取消文件传输", android.widget.Toast.LENGTH_SHORT).show()
            }
        }

        lifecycleScope.launch {
            ConnectionManager.clipboardHistory.collect {
                // 剪贴板历史已合并到剪贴板页（index 4），清缓存让下次重建
                pageCache.remove(4)
            }
        }
        lifecycleScope.launch {
            ConnectionManager.clipboardFavorites.collect {
                pageCache.remove(4)
            }
        }
        // save.md 功能7：收集电脑画面帧并显示（2秒无新帧则清空）
        lifecycleScope.launch(Dispatchers.IO) {
            ConnectionManager.pcFrame.collect { jpegBytes ->
                val bmp = android.graphics.BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                if (bmp != null) {
                    withContext(Dispatchers.Main) {
                        // ⚠️ 这里**不再**把 mirrorFrame 设成 VISIBLE。
                        // 需求（用户 2026-10-11）：「投屏里的预览去掉，只留下全屏按钮」——
                        // mirrorFrame 现在只在全屏时才显示（由 enterMirrorFullscreen 打开）。
                        // 原来这里收到第一帧就点亮它，等于绕过全屏又冒出一块预览区。
                        mirrorImageView?.setImageBitmap(bmp)
                        // 新帧尺寸可能变了（切画质/转屏），重新套一遍缩放平移
                        applyMirrorTransform()
                        // 重置超时计时
                        mirrorFrameTimeoutRunnable?.let { frameTimeoutHandler.removeCallbacks(it) }
                        mirrorFrameTimeoutRunnable = Runnable {
                            if (isMirrorFullscreen) {
                                exitMirrorFullscreen()
                            }
                            mirrorImageView?.setImageBitmap(null)
                            // 没有画面：只清 bitmap，**不再把预览区设 GONE**。
                            // 预览区现在常驻可见（对齐摄像头页），它靠 weight=1 占满剩余空间，
                            // 设 GONE 会让整个画面区消失、下面按钮顶上来，而且下次有帧时
                            // 才切回 VISIBLE，中途整页高度会跳一下。
                            // 空画面时就显示一层黑底 + 中间的状态文字，观感与摄像头页一致。
                            pageCache[8]?.findViewById<TextView>(R.id.mirrorStatus)?.apply {
                                text = "未收到电脑画面"
                                visibility = View.VISIBLE
                            }
                            ConnectionManager.sendMediaCommand("pc_stream_stop")
                            ConnectionManager.stopPcFramePolling()
                        }.also { frameTimeoutHandler.postDelayed(it, 2000) }
                    }
                }
            }
        }
        // save.md 功能8：收集电脑摄像头帧并显示（2秒无新帧则清空）
        // 解码放在 IO 线程（原先主线程解码会卡界面），只解码一次；空帧直接忽略。
        lifecycleScope.launch(Dispatchers.IO) {
            ConnectionManager.pcCameraFrame.collect { jpegBytes ->
                if (jpegBytes.isEmpty()) return@collect
                val bmp = android.graphics.BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                if (bmp != null) {
                    withContext(Dispatchers.Main) {
                        cameraImageView?.setImageBitmap(bmp)
                        // 有画面了才显示（视图初始为 GONE）
                        cameraImageView?.visibility = View.VISIBLE
                        // 重置超时计时
                        cameraFrameTimeoutRunnable?.let { frameTimeoutHandler.removeCallbacks(it) }
                        cameraFrameTimeoutRunnable = Runnable {
                            cameraImageView?.setImageBitmap(null)
                            cameraImageView?.visibility = android.view.View.GONE
                            ConnectionManager.stopPcCameraPush()
                            pageCache[9]?.findViewById<TextView>(R.id.cameraStatus)?.text = "电脑摄像头已断开"
                        }.also { frameTimeoutHandler.postDelayed(it, 2000) }
                    }
                }
            }
        }
    }

    /**
     * 收到电脑端发送的文字后的弹窗：
     * - 显示标题和内容（深色模式）
     * - "复制"按钮：复制内容到系统剪贴板
     * - "保存"按钮：先输入文件后缀（默认留空=txt），再用系统文件选择器选择保存路径写入文件
     * - "关闭"按钮
     */
    internal fun showReceivedTextDialog(filename: String, textContent: String) {
        if (isFinishing) return
        val v = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 32)
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
        }
        val title = TextView(this).apply {
            text = "收到文字: $filename"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            setPadding(0, 0, 0, 24)
        }
        val content = TextView(this).apply {
            this.text = textContent
            setTextColor(0xFFffffff.toInt())
            textSize = 14f
            setPadding(24, 24, 24, 24)
            roundedBg(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            minLines = 3
        }
        // 复制按钮
        val copyBtn = Button(this).apply { text = "复制" }
        copyBtn.applyDarkTheme()
        // 保存按钮（原"保存为 .txt"改为"保存"）
        val saveBtn = Button(this).apply { text = "保存" }
        saveBtn.applyDarkTheme(primary = true)
        val closeBtn = Button(this).apply { text = "关闭" }
        closeBtn.applyDarkTheme()
        v.addView(title)
        v.addView(content)
        v.addView(copyBtn)
        v.addView(saveBtn)
        v.addView(closeBtn)

        val dialog = AlertDialog.Builder(this).setView(v).setCancelable(true).create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.setOnDismissListener {
            val key = "$filename|$textContent"
            handledTextContents[key] = System.currentTimeMillis()
        }
        dialog.show()

        closeBtn.setOnClickListener {
            val key = "$filename|$textContent"
            handledTextContents[key] = System.currentTimeMillis()
            dialog.dismiss()
        }

        // 复制内容到系统剪贴板
        copyBtn.setOnClickListener {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("PhoneHub", textContent))
                Toast.makeText(this, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
                val key = "$filename|$textContent"
                handledTextContents[key] = System.currentTimeMillis()
            } catch (e: Exception) {
                Toast.makeText(this, "复制失败: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        // 保存：自动检测文件名中的后缀，有则直接用，无则弹输入框
        saveBtn.setOnClickListener {
            // 如果 filename 已包含后缀，直接使用
            val hasExtension = filename.contains('.') && !filename.endsWith('.') && filename.substringAfterLast('.', "").isNotEmpty()
            if (hasExtension) {
                pendingSaveText = textContent
                saveTextLauncher.launch(filename)
            } else {
                val extInput = EditText(this).apply {
                    hint = "文件后缀（留空为 txt）"
                    setTextColor(0xFFFFFFFF.toInt())
                    setHintTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
                    inputType = InputType.TYPE_CLASS_TEXT
                }
                AlertDialog.Builder(this)
                    .setTitle("输入文件后缀")
                    .setView(extInput)
                    .setPositiveButton("下一步") { _, _ ->
                        var ext = extInput.text.toString().trim().trimStart('.')
                        if (ext.isEmpty()) ext = "txt"
                        pendingSaveText = textContent
                        val baseName = if (filename.isBlank()) {
                            "received_${System.currentTimeMillis()}"
                        } else {
                            filename.substringBeforeLast('.', filename)
                        }
                        saveTextLauncher.launch("$baseName.$ext")
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    /**
     * 连接页渐显是否「待播」。
     *
     * `updateSetupVisibility()` 会被连接状态 polling 反复调用，每次都进这个分支，
     * 所以不能靠它自己触发动画 —— 用这个标记做一次性闸门，
     * 保证「一次显示只播一次」，不会连着闪。
     */
    internal var setupStaggerPending = false

    // ============================== 首次使用授权（无障碍 / 通知使用权）=============================









    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTextNotificationIntent(intent)
        handleFileTransferNotificationIntent(intent)
        handleShareIntent(intent)
    }






    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return
        when (requestCode) {
            SELECT_FILE_CODE -> {
                data?.data?.let { uri ->
                    ConnectionManager.sendFile(uri)
                    // 尝试获取文件名用于提示
                    val cr = contentResolver
                    var name = "file"
                    try {
                        cr.query(uri, null, null, null, null)?.use { cursor ->
                            if (cursor.moveToFirst()) {
                                val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                                if (idx >= 0) cursor.getString(idx)?.let { name = it }
                            }
                        }
                    } catch (_: Exception) {}
                    Toast.makeText(this, "开始发送: $name", Toast.LENGTH_SHORT).show()
                }
            }
            SELECT_APK_CODE -> {
                data?.data?.let { uri ->
                    // 复制整个 APK 到缓存目录移入 IO 线程，避免大文件主线程复制导致 ANR
                    lifecycleScope.launch {
                        val file = withContext(Dispatchers.IO) { uriToFile(uri) }
                        if (file != null && file.exists()) {
                            installApk(file)
                        }
                    }
                }
            }
        }
    }


    override fun onResume() {
        super.onResume()
        updateSetupVisibility()
        // 启动画面延续层的兜底：正常由连接页渐显（或已连接分支）负责淡出，
        // 但若那条路径异常没跑到（doOnPreDraw 与 post 都落空、或中途抛异常），
        // 这一层会永久盖住整个界面、App 直接不可用。
        // 延时一拍再查：此时该走的路径已经走完了，仍是 VISIBLE 才说明漏掉了。
        rootFrame?.postDelayed({
            if (findViewById<FrameLayout>(R.id.zVSplashScreen)?.visibility == View.VISIBLE) {
                fadeOutSplashContinuation()
            }
        }, 1200L)
        // 从系统设置页返回时刷新授权卡片状态。
        // autoJump=false：刚才就是从本卡片跳过去的，再自动跳一次会形成
        // 「刚回来又被踢回设置页」的循环。
        refreshFirstRunPermissions(autoJump = false)
        // 更新剪贴板页面当前内容
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
        pageCache[4]?.findViewById<TextView>(R.id.currentClipText)?.text = text
        // 回前台时补推一次：用户在别的应用里复制的内容，回到本应用时才推给电脑
        ConnectionManager.checkClipboardNow()
    }

    // ============================== 投屏页的档位与连接（UI 逻辑来自参考工程）==============================


}
