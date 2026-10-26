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
    private lateinit var setupScreen: LinearLayout
    // 连接页的两种连接方式（局域网/端口 与 Cloudflare 隧道）做成左右两页，见 setupConnectionPager()
    private lateinit var setupTabs: com.google.android.material.tabs.TabLayout
    private lateinit var setupSwipe: SwipeFrameLayout
    private lateinit var setupPageLan: View
    private lateinit var setupPagePaw: View
    private var setupPage = 0
    private lateinit var mainContainer: LinearLayout
    private lateinit var ipInput: EditText
    private lateinit var portInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var pawUrlInput: EditText
    private lateinit var pawTokenInput: EditText
    private lateinit var connectBtn: Button
    private lateinit var pawConnectBtn: Button
    private lateinit var pawLoadingOverlay: FrameLayout
    private lateinit var connectStatus: TextView

    /**
     * 「首次使用授权」卡片（连接按钮下方）。
     *
     * 需求：第一次进入时判断有没有开无障碍；开了无障碍就**直接跳到通知使用权**那一项。
     * 两项都授权后整张卡片移除，不再占连接页空间。
     */
    private var permBar: LinearLayout? = null
    private var permBtnAccessibility: com.google.android.material.button.MaterialButton? = null
    private var permBtnNotifListen: com.google.android.material.button.MaterialButton? = null

    /** 无障碍是否已开启（服务已连上 = 真正可用，光看设置勾了不够）。 */
    private val isAccessibilityGranted: Boolean
        get() = PhoneHubAccessibilityService.isEnabled(this)

    /** 通知使用权（通知监听）是否已开启。 */
    private val isNotifListenGranted: Boolean
        get() = ConnectionManager.isNotificationListenerEnabled()
    private lateinit var statusText: TextView
    private lateinit var titleText: TextView
    private lateinit var pageContainer: FrameLayout
    private lateinit var drawerLayout: DrawerLayout

    // 截图 Toast 防抖：同一消息 4 秒内只展示一次，避免“电脑截图已保存并发送”连续闪烁
    private var lastScreenshotToastAtMs = 0L
    private var lastScreenshotToastMsg = ""
    private var isKeyboardFullscreen = false
    // 进入键盘全屏前的 requestedOrientation，退出时原样还原（否则会一直停在横屏）
    private var keyboardPrevOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var savedTab = 0   // Remember previous tab before entering keyboard fullscreen
    private var currentTab = 0

    // 配置变化（旋转 / 内存回收 / 小窗）导致 Activity 重建时，要恢复到的页签。
    // 清单里已声明 smallestScreenSize|screenLayout，正常进小窗不再重建；这里是兜底。
    private var restoreTab = 0

    // ===== 自定义界面背景 =====
    /** 选图时是否按「虚化」处理 */
    private var bgWantBlur = false

    /** 相册选图回调：注册在字段初始化期，满足 registerForActivityResult 的调用时机 */
    private val bgImagePicker = registerForActivityResult(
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

    /** 把背景和强调色重新刷到当前所有已建页面（包括缓存页）。 */
    private fun refreshBackground() {
        try {
            AppBackground.applyTo(rootFrame)
            for (i in 0 until pageContainer.childCount) {
                AppBackground.applyTo(pageContainer.getChildAt(i))
            }
            for (vv in pageCache.values) AppBackground.applyTo(vv)
            refreshAccentWidgets(rootFrame)
            for (vv in pageCache.values) refreshAccentWidgets(vv)
            // 上面的通用刷新会把按钮配色重置成单值（投屏页两个链路按钮的**禁用态灰**会丢），
            // 所以这里按当前配色再套一次（2026-10-24）。
            mirrorButtonsRefresh?.invoke()
            buildBottomBar()
        } catch (e: Exception) {
        }
    }

    /**
     * 调色板变化后同步已创建控件，而不是只刷新背景和底栏。
     * 旧实现只重刷 AppBackground + bottomBar，缓存页里的主按钮、开关、Spinner、进度条仍留着旧色。
     */
    /**
     * 按当前背景自动反色：把**直接画在大背景上**的文字与图标改成前景色。
     *
     * 需求：「UI 和图标都做上按照背景颜色自动反色」。
     * 背景色由用户任意指定（纯色 / 渐变 / 图片），固定白字在浅色背景上会糊掉。
     *
     * 只处理「祖先里没有自带背景容器」的控件 —— 一旦某个祖先有卡片背景
     * （bg_card / roundedBg / MaterialCardView），那里的底色是主题 surface，
     * 文字应按 surface 反色而不是按大背景反色，否则浅色背景下卡片里会变成深字压深底。
     */
    private fun autoInvertFg(root: View) {
        val bg = AppBackground.effectiveBgColor(this)
        val fg = AppBackground.autoFg(bg)
        val fgMuted = AppBackground.autoFgMuted(bg)
        applyAutoInvert(root, fg, fgMuted, onCard = false)
    }

    /** 祖先链里是否存在「自带背景的容器」（卡片 / 圆角面板）。 */
    private fun isInsideCard(v: View): Boolean {
        var p = v.parent as? View ?: return false
        while (p != null) {
            if (p is com.google.android.material.card.MaterialCardView) return true
            // roundedBg 生成的 GradientDrawable 卡片、以及 @drawable/bg_card
            if (p.background is android.graphics.drawable.GradientDrawable) return true
            p = p.parent as? View ?: break
        }
        return false
    }

    private fun applyAutoInvert(v: View, fg: Int, fgMuted: Int, onCard: Boolean) {
        // 已在卡片里的一律不动，保持卡片自身的主题配色。
        // 递归时把「是否在卡片里」往下传，避免每个节点都重走一遍祖先链（O(n²)）。
        val inCard = onCard || isInsideCard(v)
        if (!inCard) {
            when (v) {
                is android.widget.TextView -> {
                    // 只改「普通正文/说明文字」：当前颜色等于 M3 主题文字色时换成自动前景色；
                    // 强调色/状态色（按钮文字、错误红等）保持原样，否则语义就丢了。
                    val cur = v.currentTextColor
                    val themed = resolveAttrColor(android.R.attr.textColorPrimary)
                    val secondary = resolveAttrColor(android.R.attr.textColorSecondary)
                    if (cur == themed || cur == secondary) {
                        v.setTextColor(fg)
                    } else if (android.graphics.Color.alpha(cur) in 1..250) {
                        v.setTextColor(fgMuted)
                    }
                }
                is android.widget.ImageView -> {
                    // 只染色矢量图标，位图/照片不动
                    if (v.drawable is android.graphics.drawable.VectorDrawable) {
                        v.setColorFilter(fg)
                    }
                }
            }
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                applyAutoInvert(v.getChildAt(i), fg, fgMuted, inCard)
            }
        }
    }

    private fun refreshAccentWidgets(root: View?) {
        root ?: return
        if (root is Button) root.refreshPhoneHubButtonTheme()
        // ===== 自动反色：文字/图标跟随当前背景亮暗 =====
        // 需求：「UI 和图标都做上按照背景颜色自动反色」。
        // 用户可以任意换背景（纯色/渐变/图片），固定的白字在浅色背景上会看不见。
        // 这里只处理**直接画在大背景上**的 TextView / ImageView；
        // 卡片内部（自带 bg_card 背景）的控件不碰 —— 那里的底色仍是主题 surface，
        // 由 refreshPhoneHubButtonTheme 之类按固定规则处理，动它反而会弄错对比度。
        autoInvertFg(root)
        when (root) {
            is com.google.android.material.materialswitch.MaterialSwitch -> {
                // Material You（M3）开关：造型（轨道描边、滑块缩放动画）由 MaterialSwitch 自己负责，
                // 这里只按 M3 语义给两态配色 —— 选中=主题色轨道 + 深色滑块，
                // 未选中=surfaceContainerHighest 轨道 + outline 滑块，跟 M3 深色主题一致。
                // 未选中态不再用 colorOnSurfaceVariant 当滑块色（那是文字色，偏亮，像被选中的半态）。
                val accent = AppBackground.accent
                val onAccent = 0xFF10131A.toInt()   // 浅色轨道上的滑块：取背景同色阶的深色，对比度最高
                val trackOff = resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHighest)
                val thumbOff = resolveAttrColor(com.google.android.material.R.attr.colorOutline)
                root.thumbTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(onAccent, thumbOff)
                )
                root.trackTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(accent, trackOff)
                )
                // 轨道描边也走 M3 语义色，否则默认描边会跟自定义主题色打架
                root.trackDecorationTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(accent, thumbOff)
                )
            }
            is android.widget.Spinner -> {
                root.backgroundTintList = android.content.res.ColorStateList.valueOf(AppBackground.accent)
                // 用显式 setter：Kotlin 把 popupBackground 解析成只读属性（赋值会报 Val cannot be reassigned），
                // 对应的写入方法是 setPopupBackgroundDrawable。
                root.setPopupBackgroundDrawable(android.graphics.drawable.ColorDrawable(
                    resolveAttrColor(com.google.android.material.R.attr.colorSurface)
                ))
            }
            is android.widget.SeekBar -> {
                // ⚠️ 之前完全没给 SeekBar 配色。
                // AppTheme 走 Theme.Material3，滑块拿到的是 M3 默认 track/progress 色，
                // 在深色卡片上那条轨道只剩一根几乎看不见的细横线 —— 就是用户报的
                // 「显示设置里有一条横向的细横线」。这里按 M3 语义补上：
                //   已走过的部分 = 主题色；未走过 = surfaceContainerHighest（暗但可见）。
                val accent = AppBackground.accent
                val track = resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHighest)
                root.progressTintList = android.content.res.ColorStateList.valueOf(accent)
                root.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(track)
                root.thumbTintList = android.content.res.ColorStateList.valueOf(accent)
                // 涟漪/波纹也跟主题（不设的话是旧的绿色高光）
                root.backgroundTintList = android.content.res.ColorStateList.valueOf(track)
            }
            is android.widget.ProgressBar -> {
                root.progressTintList = android.content.res.ColorStateList.valueOf(AppBackground.accent)
                root.indeterminateTintList = android.content.res.ColorStateList.valueOf(AppBackground.accent)
            }
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) refreshAccentWidgets(root.getChildAt(i))
        }
    }

    private var volumeReceiver: BroadcastReceiver? = null  // 音量变化广播接收器（onDestroy 注销防泄漏）
    private val pageCache = HashMap<Int, View>()

    // 电脑声音：常驻 WebView（退出界面后仍在后台播放），以及其后台容器
    private var pcAudioWebView: WebView? = null
    // 「电脑声音」网页是否真的加载成功过。
    // 关键：enablePcAudio() 原来只在**首次创建** WebView 时调 loadUrl，
    // 一旦第一次没加载成功（隧道没通/页面被回收），之后把开关关掉再打开也永远不会重载 ——
    // 这正是 2026-09-25「手机端啥也听不到、桌面日志里连 HTTP 请求都没有」的根因。
    private var pcAudioPageLoaded = false
    private var pcAudioHost: FrameLayout? = null
    // 「电脑声音」页已并入「远程控制」页：收听开关在远程控制页里，
    // 这里记住开关状态与控件引用，好让通知栏的停止动作也能把开关同步回关闭。
    private var pcAudioListening = false
    private var pcAudioSwitchRef: com.google.android.material.materialswitch.MaterialSwitch? = null
    private var pcAudioSwitchGuard = false   // 防止程序改 isChecked 时递归触发监听器
    private var rootFrame: FrameLayout? = null
    // 「系统分享」进来的文件：还没连上电脑时先存这里，连上后自动补发
    private var pendingShareFiles: List<Pair<android.net.Uri, String?>> = emptyList()

    companion object {
        // 供电脑声音媒体通知的「播放/暂停」按钮回调到当前 Activity
        var instance: MainActivity? = null

        // 系统「开始录制/投屏」授权框上"授权"按钮的坐标（用户实测：1080x2340 屏幕）。
        // 换机型/分辨率对不上时改这两个数即可；无障碍没授权时根本不会用到它。
        private const val MIRROR_CONSENT_TAP_X = 792f
        private const val MIRROR_CONSENT_TAP_Y = 2199f
        /**
         * 授权框弹出来需要一点时间，点太早会点空。
         * 实测 0.1s 太短（系统对话框还没画出来就点了 → 白点一下）；
         * 1 秒又太拖（用户要求更快），取 0.3s：对话框通常已经画好，等待感也基本没有。
         */
        private const val MIRROR_CONSENT_TAP_DELAY_MS = 300L

        /** 电脑画面变换（铺满/缩放）的诊断日志 tag，排查「填不满」时用 logcat 过滤它。 */
        private const val TAG_MIRROR_TF = "PhoneHubMirrorTf"

        // Activity 重建时用于恢复状态的键（见 onSaveInstanceState）
        private const val STATE_CURRENT_TAB = "phonehub_current_tab"
        private const val STATE_PC_AUDIO_LISTENING = "phonehub_pc_audio_listening"

        /**
         * 权限申请流程的版本号。**改了「要申请的权限集合」就把它 +1**：
         * 老安装里存着 `permissions_requested=true`，只改 Manifest 的话新权限永远不会被申请，
         * 靠版本号才能让升级安装也重跑一次申请。
         * v2：补上 Manifest 里漏声明的 READ_PHONE_STATE / CALL_PHONE / ACTIVITY_RECOGNITION /
         *     REQUEST_INSTALL_PACKAGES（详见 AndroidManifest.xml 对应注释）。
         */
        private const val PERM_REQUEST_VERSION = 2
        private const val KEY_PERM_REQUEST_VERSION = "permissions_requested_version"
    }
    private var mirrorImageView: android.widget.ImageView? = null  // save.md 功能7 电脑画面显示
    private var cameraImageView: android.widget.ImageView? = null  // save.md 功能8 电脑摄像头显示

    // 摄像头画面超时清理：2秒无新帧则清空画面
    private val frameTimeoutHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var mirrorFrameTimeoutRunnable: Runnable? = null
    private var cameraFrameTimeoutRunnable: Runnable? = null

    // ───────────── 手机→电脑投屏（引擎整段来自 cs_apps/Screen_mirroring，端口 5423）─────────────
    // 采集/上传/内录/反向控制全在 PhoneHubMirrorService 里；这里只留界面用的状态。
    @Volatile private var mirrorRunning = false
    private var mirrorPendingIp = ""            // 授权回来后要用的目标地址
    private var mirrorPendingPort = 5423
    private var mirrorUiStatus: TextView? = null
    private var mirrorUiBtn: android.widget.Button? = null
    /** 右侧「scrcpy 投屏」按钮（2026-10-24 双按钮方案） */
    private var mirrorScrcpyBtn: android.widget.Button? = null
    /** 投屏「模式」下拉（0 音视频 / 1 仅音频 / 2 仅画面）。
     *  ⚠️ 2026-10-24：与「链路」（capture_video）**正交**，任何链路下都可切换，不再禁用。 */
    private var mirModeSpinner: android.widget.Spinner? = null
    /** 电脑端是否具备 adb（由 pc_status 下发；false 时禁用 scrcpy 按钮） */
    @Volatile private var pcAdbOk: Boolean = false
    /** 刷新两个投屏按钮的文案/可用状态 */
    private var mirrorButtonsRefresh: (() -> Unit)? = null
    /** adb 状态轮询器（2026-10-24） */
    private var mirrorAdbPoller: Runnable? = null
    private val mainUiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var mirrorUiFps: TextView? = null

    // 电脑画面的双指缩放/平移（相对"自适应铺满"基准的额外缩放与位移）
    private var mirrorZoom = 1f
    private var mirrorPanX = 0f
    private var mirrorPanY = 0f
    private val mirrorMatrix = android.graphics.Matrix()   // 当前生效的变换（用于坐标反算）
    private var mirrorImgW = 0f
    private var mirrorImgH = 0f
    // 鼠标最后位置（单击画面只是移动鼠标，左右键按钮用它作为点击位置）
    private var mirrorMouseX = 0.5f
    private var mirrorMouseY = 0.5f
    private var mirrorPcStreamOn = true          // 电脑画面推流开关的乐观状态

    private var isMirrorFullscreen = false
    private var mirrorFullscreenComponents: List<View?>? = null

    /**
     * 进全屏前各控件**原本的可见性**快照，退出全屏时按原样还原。
     *
     * 为什么需要：退出时如果一律 `visibility = VISIBLE`，会把本该隐藏的控件
     * （底栏、页面内本来就 GONE 的按钮）点亮 —— 用户看到的「底部栏有概率蹦到顶端」
     * 就是底栏在不该出现的时候被点亮、又因 LinearLayout 排列被顶到上面。
     */
    private var mirrorFullscreenPrevVisibility: HashMap<View, Int>? = null

    /**
     * 进全屏前投屏页根布局的 padding（left/top/right/bottom）。
     * 全屏时清零以做到真正贴边，退出时按原值恢复。
     */
    private var mirrorOriginalPagePadding: IntArray? = null

    /** 上一帧打过的变换签名（见 applyMirrorTransform），用于抑制重复日志。 */
    private var lastMirrorTfSig: String? = null

    /**
     * 进入投屏全屏时从 pageContainer 里摘掉的其它页面（缓存页，退出时再装回去）。
     * 不摘掉的话，背景透明的其它页面会叠在投屏页下面，电脑又没推流时就能看见它们。
     */
    private var mirrorFullscreenHiddenPages: List<View>? = null

    /**
     * 进全屏前 mirrorFrame 的四个边距（left/top/right/bottom）。
     *
     * ⚠️ 只存**数值**，不存 LayoutParams 对象：全屏时会就地改那个对象，
     *    存对象等于存了改后的值，"还原"就是自欺欺人。
     */
    private var mirrorOriginalFrameMargins: IntArray? = null

    // CameraX 实时摄像头预览
    private var cameraProvider: androidx.camera.lifecycle.ProcessCameraProvider? = null
    private var cameraInstance: androidx.camera.core.Camera? = null
    private var cameraLensFacing = androidx.camera.core.CameraSelector.LENS_FACING_BACK
    @Volatile private var cameraPreviewRunning = false
    private var cameraExecutor: java.util.concurrent.ExecutorService? = null
    private var cameraPreviewView: androidx.camera.view.PreviewView? = null
    // 摄像头帧上传的「单飞」闸门：同一时刻只允许一帧在传，传不完就丢新帧。
    // 之前每帧都 launch(Dispatchers.IO) 无上限并发，弱网下会堆积几十个请求互相拖慢，
    // 表现为画面越来越滞后（延迟累积）。丢帧保实时是这类实时流的标准取舍。
    private val cameraUploadInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    // 摄像头采集目标分辨率。原先写死 1920x1080：手机端要为每帧做 RGBA 转换 + 旋转/镜像 +
    // JPEG 压缩，1080p 下这条链路成本很高，帧率上不去（用户反馈「两端都卡」）。
    // 降到 720p 后帧率明显更稳，画面在电脑窗口里看也足够清晰。
    // 摄像头推流分辨率：原来 1280x720。
    // 每帧要「整帧像素拷贝 → 旋转/镜像 → 720p JPEG 编码」，手机上太重 → 用户反馈"画面太太太卡"。
    // 降到 960x540：单帧成本大约砍一半（像素数少 44%），清晰度依然够看，优先保证流畅。
    // 想更清晰就把这两个值调大，但卡顿会回来。
    private val CAMERA_TARGET_W = 960
    private val CAMERA_TARGET_H = 540

    private val SELECT_FILE_CODE = 1001
    private val SELECT_APK_CODE = 1002

    // 推送网页 URL 历史条目（url + 方向标签 + 时间戳），持久化到 SharedPreferences
    private data class UrlHistoryItem(val url: String, val direction: String, val timestamp: Long)
    private val urlHistory = mutableListOf<UrlHistoryItem>()
    // 文字消息去重：已处理内容 → 处理时间戳，5秒内相同内容不再弹窗
    private val handledTextContents = mutableMapOf<String, Long>()

    /** 从 SharedPreferences 加载 URL 历史 */
    private fun loadUrlHistory() {
        urlHistory.clear()
        val prefs = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("push_url_history", "") ?: ""
        if (raw.isEmpty()) return
        for (line in raw.split("\n")) {
            if (line.isBlank()) continue
            val parts = line.split("\t", limit = 3)
            if (parts.size == 3) {
                val ts = parts[0].toLongOrNull() ?: continue
                urlHistory.add(UrlHistoryItem(parts[2], parts[1], ts))
            }
        }
    }

    /** 保存 URL 历史到 SharedPreferences */
    private fun saveUrlHistory() {
        val prefs = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        val raw = urlHistory.joinToString("\n") { "${it.timestamp}\t${it.direction}\t${it.url}" }
        prefs.edit().putString("push_url_history", raw).apply()
    }

    /** 添加一条 URL 历史并去重、限制数量、持久化 */
    private fun addUrlHistory(url: String, direction: String) {
        // 去重：移除同 URL 同方向的旧记录
        urlHistory.removeAll { it.url == url && it.direction == direction }
        urlHistory.add(0, UrlHistoryItem(url, direction, System.currentTimeMillis()))
        if (urlHistory.size > 50) urlHistory.subList(50, urlHistory.size).clear()
        saveUrlHistory()
    }

    // 权限请求
    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 结果忽略 */ }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) Toast.makeText(this, "摄像头权限已授予", Toast.LENGTH_SHORT).show()
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Toast.makeText(this, "录音权限已授予", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "录音权限被拒绝：投屏只能传画面，声音不可用", Toast.LENGTH_SHORT).show()
        }
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* 结果忽略 */ }

    private val allPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* 结果忽略 */ }

    // ============================== 手机 → 电脑投屏（参考工程引擎）==============================
    // 引擎整段来自 cs_apps/Screen_mirroring：手机把画面/内录推到电脑 5423 端口
    // （POST /upload、/audio_start、/audio、/stop），协议与端口与参考工程完全一致。
    // 这里只做四件事：连接探测、档位设置、屏幕录制授权、启停服务与状态显示。

    /** 屏幕录制授权回调：拿到 token 后交给 PhoneHubMirrorService 起投屏 */
    private val mirrorConsentLauncher = registerForActivityResult(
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

    /** 按 prefs/服务真实状态校准**缓存的**投屏页（2026-10-25 审核修 P1-B）。 */
    private fun syncMirrorUiFromPrefs() {
        mirrorButtonsRefresh?.invoke()
        val page = try { pageCache[8] } catch (_: Exception) { null } ?: return
        try {
            page.findViewById<android.widget.Spinner>(R.id.mirQuality)
                ?.setSelection(PhoneHubMirrorService.getQualityLevel(this))
            page.findViewById<android.widget.Spinner>(R.id.mirAudio)
                ?.setSelection(PhoneHubMirrorService.getAudioLevel(this))
            page.findViewById<android.widget.Spinner>(R.id.mirMode)
                ?.setSelection(PhoneHubMirrorService.getMirrorMode(this))
        } catch (_: Exception) {
        }
    }

    /** 状态栏文案（页面可能还没创建，判空处理） */
    private fun setMirrorStatus(msg: String) {
        mirrorUiStatus?.text = msg
        // ⚠️ 2026-10-25 审核修（P1-A）：这里**绝不能**再写死"停止投屏/开启投屏"。
        //   两个按钮是三态的（未投屏/原始中/scrcpy中），文案只能由 refreshMirrorBtns 统一算；
        //   以前这里会把左按钮从"切到原始"改成"停止投屏"，但点击实际执行的是切链路 ——
        //   用户看到的就是"按钮写着停止、点下去却不是停止"。而 resultFlow 是 StateFlow，
        //   进页面还会重放最后一条 → 一进页面文案就可能是错的。
        mirrorButtonsRefresh?.invoke()
        LogUtil.scrI("[投屏][UI] $msg")
    }

    /**
     * 运行中切换投屏链路（原始 ↔ scrcpy）：**只写设置 + 发 ACTION_APPLY_SETTINGS，服务不重启**。
     *
     * 2026-10-24（用户要求「切链路别等 900ms」）：
     *   旧实现是 stopMirrorFlow() + 900ms + startMirrorFlow() 整轮重启 ——
     *   断流重连、电脑端窗口重开、状态行闪一遍，用户体感"切一下要等两秒"。
     *   现在两条链路的差别只有**要不要虚拟屏 + 硬件编码器**，服务里的
     *   applySettingsAndRebuild() 会按新 capture_video 按需建/拆（见那里的注释），
     *   音频/MediaProjection 全程不断。链路值由调用方先 setCaptureVideo 写进 prefs。
     */
    private fun switchMirrorLink(captureVideo: Boolean, reason: String) {
        val running = PhoneHubMirrorService.instance?.isMirrorRunning() == true
        if (!running) {
            // 没在投屏：只把链路记下来，下次点启动按钮时自然按新链路起
            LogUtil.scrI("[投屏] 未在投屏，仅记录链路 capture_video=$captureVideo（$reason）")
            return
        }
        LogUtil.scrI("[投屏] 热切换链路（不重启服务）→ capture_video=$captureVideo · $reason")
        val svc = Intent(this, PhoneHubMirrorService::class.java).apply {
            action = PhoneHubMirrorService.ACTION_APPLY_SETTINGS
        }
        try {
            startService(svc)
            setMirrorStatus(if (captureVideo) "正在切换为原始投屏…" else "正在切换为 scrcpy 投屏…")
        } catch (e: Exception) {
            LogUtil.scrE("[投屏] 热切换链路失败", e)
            setMirrorStatus("切换投屏链路失败: ${e.message}")
        }
        // 立刻按新链路刷新两个按钮的文案/可用状态（capture_video 已落 prefs，读得到）
        mirrorButtonsRefresh?.invoke()
    }

    /**
     * 以投屏服务自身的状态为准。界面里的 mirrorRunning 可能不准
     * （Activity 重建、电脑端下发启动等都可能绕过它）。
     */
    private fun isMirrorRunningActual(): Boolean {
        val svc = PhoneHubMirrorService.instance
        return if (svc != null) svc.isMirrorRunning() else mirrorRunning
    }

    /**
     * 投屏目标地址：**按当前连接方式自动推导**，不再让用户手填
     * （2026-10-06 按需求删掉了「电脑IP / 端口 / 连接」那一排控件）。
     *
     *   WiFi 直连   → 局域网 IP
     *   Cloudflare  → 隧道根，投屏服务会拼成 <隧道根>/<端口>
     *   ADB         → 上次直连成功时缓存的局域网 IP（adb forward 的 127.0.0.1 上传不了帧）
     *
     * 推导不出就返回空串，由 startMirrorFlow 明确提示"先连一次电脑"，
     * 而不是像以前那样退回一个硬编码的 192.168.3.9 让人以为配好了。
     */
    private fun defaultMirrorIp(): String {
        return try {
            ConnectionManager.getPcHostForMirror()?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    /** 手机端点「开始投屏」和电脑端下发 mirror_start 都汇到这里 */
    private fun startMirrorFlow(ip: String?, port: Int?) {
        // 互斥（防啸叫）：正在收听电脑声音时拒绝启动投屏——
        // 投屏内录的是手机扬声器正在放的声音（含电脑声音），再被电脑试听回放就成回路了。
        //
        // 注意：以前这里还判了 `pcAudioWebView?.parent != null`，那是**致命**的——
        // 离开电脑声音页时 WebView 会被移进后台容器继续存活（保持连接），parent 从此永远非空，
        // 于是只要进过一次声音页，投屏就被永久挡住（"明明已经停止收听了还是不能投屏"）。
        // 正确做法只看"是否真的在播放"。
        if (ConnectionManager.isPcAudioWebPlaying()) {
            Toast.makeText(this, "正在收听电脑声音，请先停止后再投屏（防止啸叫）", Toast.LENGTH_LONG).show()
            return
        }
        val useIp = if (ip.isNullOrBlank()) defaultMirrorIp() else ip
        if (useIp.isBlank()) {
            // 以前这里会退回硬编码的 192.168.3.9，看着"配好了"其实根本连不上。
            // 现在直接说清楚：地址是自动推导的，推不出来就是因为还没连过电脑。
            Toast.makeText(
                this,
                "还没连上电脑：请先到「连接」页连一次（投屏要用局域网 IP 或隧道地址）",
                Toast.LENGTH_LONG
            ).show()
            setMirrorStatus("未连接电脑 · 无法投屏")
            return
        }
        val usePort = port ?: 5423
        mirrorPendingIp = useIp
        mirrorPendingPort = usePort
        // 华为/荣耀：没豁免电池优化时先申请，否则后台投屏会被冻结（表现为周期性卡 ~1s）。
        // 2026-10-06：这段原来挂在「连接」按钮里，那排控件删掉后挪到这里 ——
        // 投屏是本页唯一的入口动作，兜底逻辑跟着它走才不会丢。
        // 只会在没豁免时弹一次，允许后再点一下「启动投屏」即可。
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            android.net.Uri.parse("package:$packageName")
                        )
                    )
                    setMirrorStatus("请在弹窗中点「允许」，然后重新点「启动投屏」")
                    return
                } catch (_: Exception) {
                    // 个别 ROM 没有这个入口，直接投
                }
            }
        } catch (_: Exception) {
        }
        // Android 13+ 前台服务通知需要通知权限（没有就退化成没有通知，不阻塞投屏）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
        ) {
            try { notifPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS) } catch (_: Exception) {}
        }
        // 内录需要 RECORD_AUDIO（没有就静默地只投画面）
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
        ) {
            try { audioPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO) } catch (_: Exception) {}
        }
        setMirrorStatus("正在启动投屏 → $useIp:$usePort ...")
        if (PhoneHubMirrorService.pendingResultData != null || PhoneHubMirrorService.hasProjection()) {
            launchMirrorService(useIp, usePort)
            return
        }
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                as android.media.projection.MediaProjectionManager
            mirrorConsentLauncher.launch(mpm.createScreenCaptureIntent())
            // 系统授权框弹出来后，若无障碍已授权就自动点掉它（省一次手点）
            autoApproveMirrorConsent()
        } catch (e: RuntimeException) {
            LogUtil.scrE("[投屏] 请求屏幕录制授权失败", e)
            setMirrorStatus("请求屏幕录制授权失败: ${e.message}")
        }
    }

    /**
     * 自动点掉系统的「开始录制/投屏」授权框。
     *
     * 条件：用户已在系统设置里给本应用授予无障碍权限（[PhoneHubAccessibilityService.isEnabled]）。
     * 已授权 → 等 [MIRROR_CONSENT_TAP_DELAY_MS]（让对话框真正显示出来）→ 无障碍模拟点击授权按钮。
     * 未授权 → 什么都不做，让用户手点（绝不硬点，免得点到别的东西上）。
     */
    private fun autoApproveMirrorConsent() {
        if (!PhoneHubAccessibilityService.isEnabled(this)) {
            LogUtil.scrI("[投屏] 无障碍未授权，跳过自动授权，请手动点授权框")
            return
        }
        Handler(Looper.getMainLooper()).postDelayed({
            val acc = PhoneHubAccessibilityService.instance
            if (acc == null) {
                LogUtil.scrW("[投屏] 无障碍已授权但服务还没连上，跳过自动授权")
            } else {
                acc.performTap(MIRROR_CONSENT_TAP_X, MIRROR_CONSENT_TAP_Y)
                LogUtil.scrI("[投屏] 已模拟点击授权按钮 " +
                    "($MIRROR_CONSENT_TAP_X, $MIRROR_CONSENT_TAP_Y)")
            }
        }, MIRROR_CONSENT_TAP_DELAY_MS)
    }

    private fun launchMirrorService(ip: String, port: Int) {
        val svc = Intent(this, PhoneHubMirrorService::class.java).apply {
            action = PhoneHubMirrorService.ACTION_START_MIRROR
            putExtra(PhoneHubMirrorService.EXTRA_PC_IP, ip)
            putExtra(PhoneHubMirrorService.EXTRA_PC_PORT, port)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            mirrorRunning = true
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setMirrorStatus("投屏中 → $ip:$port（电脑上会弹出「手机屏幕」窗口）")
        } catch (e: RuntimeException) {
            LogUtil.scrE("[投屏] 启动投屏服务失败", e)
            mirrorRunning = false
            setMirrorStatus("启动投屏服务失败: ${e.message}")
        }
    }

    private fun stopMirrorFlow() {
        // 停投屏时顺带停止电脑声音收听（若在收听），恢复互斥前的状态一致性
        stopPcAudioListening()
        val svc = Intent(this, PhoneHubMirrorService::class.java).apply {
            action = PhoneHubMirrorService.ACTION_STOP_MIRROR
        }
        // 停止指令优先用 startService：Activity 在前台时它合法，也不会触发
        // startForegroundService 那条"5 秒内必须 startForeground"的约束
        var sent = false
        try {
            startService(svc)
            sent = true
        } catch (_: Exception) {
        }
        if (!sent) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc)
                } else {
                    startService(svc)
                }
            } catch (e: RuntimeException) {
                LogUtil.scrE("[投屏] 停止投屏服务失败", e)
            }
        }
        mirrorRunning = false
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setMirrorStatus("已发送停止指令")
    }

    /**
     * 投屏过程中切换了 清晰度 / 音质 / 模式：通知正在运行的投屏服务按新设置"重新开始投屏"，
     * 让电脑端用新的正确方式重新接收（服务没在跑就什么都不做，下次开始自然生效）。
     * 以服务自身的运行状态为准（界面里的 mirrorRunning 可能不准，例如 Activity 重建后）。
     */
    private fun applyMirrorSettingsIfRunning() {
        val running = PhoneHubMirrorService.instance?.isMirrorRunning() == true
        if (!running) return
        LogUtil.scrI("[投屏] 设置变更，通知服务按新设置重新投屏")
        val svc = Intent(this, PhoneHubMirrorService::class.java).apply {
            action = PhoneHubMirrorService.ACTION_APPLY_SETTINGS
        }
        try {
            startService(svc)
        } catch (e: Exception) {
            LogUtil.scrE("[投屏] 应用新设置失败", e)
        }
        setMirrorStatus("正在按新设置重新投屏…")
    }

    // 文字保存：用系统文件选择器（ACTION_CREATE_DOCUMENT）选择保存路径
    private var pendingSaveText: String = ""
    private val saveTextLauncher = registerForActivityResult(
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

    private fun enterMirrorFullscreen(mirrorFrame: FrameLayout?, allUiComponents: List<View?>) {
        if (isMirrorFullscreen) return
        logMainContainerLayout("进入全屏(改动前)")
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        val win = window
        androidx.core.view.WindowInsetsControllerCompat(win, win.decorView).apply {
            hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        supportActionBar?.hide()
        // ⚠️ mainContainer 的子 view 顺序是：titleBar(0) / pageContainer(1) / bottomBar(2)。
        // 原来这里写的是 `getChildAt(1) as? HorizontalScrollView`，而 getChildAt(1)
        // 其实是 **pageContainer**（SwipeFrameLayout），cast 失败得到 null，
        // 于是 `tabScroll?.visibility = GONE` 什么也没做。
        // 真正的后果在退出全屏时暴露：`titleBar` 被 GONE、pageContainer 也 GONE，
        // LinearLayout 里只剩 bottomBar —— **底部条被顶到页面最上面**，
        // 而用户还看到 titleBar 里的「PhoneHub / 已连接」压在它上面。
        // 现在只按 id 显式取该藏的（顶栏），pageContainer 绝不碰。
        findViewById<View>(R.id.menuButton)?.visibility = View.GONE
        val titleBar = findViewById<LinearLayout>(R.id.mainContainer)?.getChildAt(0)
        // ⚠️ 进全屏前**记下每个控件原本的可见性**，退出时按原样还原。
        //    原来退出时一律 `visibility = VISIBLE`，把本该保持隐藏的控件
        //    （底栏、本页全屏才显示的按钮、某些页面本就该藏起来的条）统统点亮了
        //    —— 这就是「底部栏有概率蹦到顶端 / 乱冒」的来源。
        mirrorFullscreenPrevVisibility = HashMap()
        fun remember(v: View?) {
            val view = v ?: return
            mirrorFullscreenPrevVisibility?.put(view, view.visibility)
        }
        remember(titleBar)
        remember(findViewById(R.id.menuButton))
        remember(findViewById(R.id.bottomBar))
        // ⚠️ mirrorFrame **必须**也记进快照。
        //    它是全屏时的画面容器，进来时被设成 VISIBLE，退出时得还原回 GONE
        //    （需求：页面上不留预览区）。之前漏了这一行 —— 于是快照里没有它，
        //    退出全屏时没人把它收回 GONE，**进过一次全屏就永久多出一块预览**。
        //    这正是「竖屏投屏界面里的预览窗口还在」的根因。
        remember(mirrorFrame)
        allUiComponents.forEach { remember(it) }

        titleBar?.visibility = View.GONE
        allUiComponents.forEach { it?.visibility = View.GONE }
        // 需求：进入「全屏查看电脑画面」后不显示底部栏
        findViewById<FrameLayout>(R.id.bottomBar)?.visibility = View.GONE
        // 打开 mirrorFrame 作为全屏画面容器（退出时由上面的快照还原回 GONE）
        mirrorFrame?.visibility = View.VISIBLE

        // ⚠️ 需求：全屏后如果电脑没在传画面，不能透出**其它页面**。
        //
        // 原因：pageContainer 是 FrameLayout，切页动画期间旧页面还留在里面
        // （removeAllViews 只在动画收尾时才执行）。全屏时其它 UI 组件虽然 GONE 了，
        // 但**背景是透明的页面**（比如「推送网页」这类根 View 不带底色的页面）
        // 仍然叠在下面，电脑又没推流 → 预览区透明，用户就在投屏页里看到了
        // 底下压着的另一个页面。
        //
        // 修法：全屏期间把 pageContainer 里除投屏页以外的所有子 View 摘掉
        //（它们是缓存页，摘掉不会销毁），并给 pageContainer 补一层不透明底色，
        // 退出全屏时再把当前页装回去。
        val pageContainer = findViewById<FrameLayout>(R.id.pageContainer)
        val mirrorPage = pageCache[8]
        mirrorFullscreenHiddenPages = pageContainer?.let { pc ->
            (0 until pc.childCount)
                .map { pc.getChildAt(it) }
                .filter { it !== mirrorPage }
                .onEach { pc.removeView(it) }
        }
        pageContainer?.setBackgroundColor(0xFF000000.toInt())
        // ⚠️⚠️ 绝对不能对 pageContainer 调 bringToFront()！
        //
        // 它的父容器 mainContainer 是**竖向 LinearLayout**，而 ViewGroup.bringToFront()
        // 的实现是「把孩子移到孩子列表末尾」—— 对 LinearLayout 来说这就**同时改了布局顺序**：
        //   [顶栏, pageContainer, 底栏]  →  [顶栏, 底栏, pageContainer]
        // 于是底栏被排到 pageContainer **上面**，而 pageContainer 只剩顶栏在它之前，
        // 视觉上就是「**底部栏蹦到了最上面**」（用户报过两次，一直没找到真凶）。
        //
        // 它就是普通的兄弟节点 z 序调整，但这里三个兄弟在 LinearLayout 里**根本不重叠**，
        // z 序毫无意义 —— 唯一的效果就是把布局搞乱。所以这一行必须不存在。
        // （下面 mirrorPage 的 bringToFront 是安全的：pageContainer 是 FrameLayout，
        //   孩子全 MATCH_PARENT 互相重叠，调整 z 序不影响布局。）
        mirrorPage?.bringToFront()

        // ⚠️ 这里**不改** pageContainer 的 LayoutParams。
        //    XML 里它已经是 `layout_height=0dp` + `layout_weight=1`，本来就是「撑满剩余空间」；
        //    多此一举地换成新对象，退出时再还原，只会引入「还原失败 → pageContainer 塌成 0 高
        //    → 底栏被排到最上面」这一类 bug（用户报过）。不动它是唯一安全的选择。
        // ⚠️ 只记 mirrorFrame 的**边距数值**，不要保存 LayoutParams 对象本身 ——
        //    下面会就地改那个对象（weight/height/margins），保存对象等于保存了改后的值，
        //    "还原"时把改后的值又写回去，等于没还原。这是同一类 bug 的另一个实例。
        (mirrorFrame?.layoutParams as? LinearLayout.LayoutParams)?.let {
            mirrorOriginalFrameMargins = intArrayOf(
                it.leftMargin, it.topMargin, it.rightMargin, it.bottomMargin
            )
            it.weight = 1f
            it.height = 0
            it.setMargins(0, 0, 0, 0)   // 全屏要贴边，去掉 layout_marginBottom=8dp
            mirrorFrame.layoutParams = it
        }
        // ⚠️ 全屏必须**真正贴边**：投屏页根布局在 XML 里带 `padding="12dp"`，
        //    不清掉的话画面四周会留一圈黑边（用户报的「无法让投屏全屏占据手机屏幕」）。
        //    记下原 padding，退出时恢复。
        (mirrorFrame?.parent as? View)?.let { pageRoot ->
            mirrorOriginalPagePadding = intArrayOf(
                pageRoot.paddingLeft, pageRoot.paddingTop,
                pageRoot.paddingRight, pageRoot.paddingBottom
            )
            pageRoot.setPadding(0, 0, 0, 0)
        }
        // 进入全屏时把缩放/平移复位到「铺满」基准：上次退出前若放大过，
        // 这次进来会停在一个放大的局部、看着像"没铺满"。
        mirrorZoom = 1f
        mirrorPanX = 0f
        mirrorPanY = 0f
        isMirrorFullscreen = true
        mirrorFullscreenComponents = allUiComponents
        // Task 18.5：全屏时显示角落半透明退出按钮
        pageCache[8]?.findViewById<Button>(R.id.btnMirrorFullscreenExit)?.visibility = View.VISIBLE
        // 全屏才显示三个操控按钮：虚拟键盘 / 鼠标左键 / 鼠标右键
        pageCache[8]?.findViewById<LinearLayout>(R.id.mirrorFullCtrlRow)?.visibility = View.VISIBLE
        // 画面区域尺寸变了，重算变换。
        // ⚠️ 要算两次：post 那一次可能赶在**旋转动画/重新布局完成之前**，
        //    此时 iv.width/height 还是竖屏的旧值，算出来的矩阵是错的；
        //    等布局稳定后再补一次，保证最终是「按横屏全屏尺寸铺满」。
        mirrorImageView?.post { applyMirrorTransform() }
        mirrorImageView?.postDelayed({ applyMirrorTransform() }, animMs(420L))
    }

    private fun exitMirrorFullscreen() {
        if (!isMirrorFullscreen) return
        isMirrorFullscreen = false
        // 诊断：退出全屏前后，主容器每个孩子的可见性 / 高 / 权重。
        // 用于定位「底栏蹦到最上面」——那种现象只可能是 titleBar 或 pageContainer 塌了。
        logMainContainerLayout("退出全屏(还原前)")
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val win = window
        androidx.core.view.WindowInsetsControllerCompat(win, win.decorView).apply {
            show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        supportActionBar?.show()
        // 与 enterMirrorFullscreen 对称：只恢复顶栏，绝不碰 pageContainer。
        // （原来这里同样把 getChildAt(1) 当 tabScroll，恢复时它早已不是原来那个语义。）
        // ⚠️ 按进入前记下的**实际可见性**还原，不要一律设 VISIBLE：
        //    一律 VISIBLE 会把本该隐藏的控件点亮 —— 底栏会在不属于它的页面上冒出来，
        //    而且由于 LinearLayout 的排列，它可能被顶到顶部（用户报的现象）。
        mirrorFullscreenPrevVisibility?.forEach { (view, vis) ->
            try {
                view.visibility = vis
            } catch (_: Exception) {
            }
        }
        mirrorFullscreenPrevVisibility = null
        // ⚠️⚠️ 关键：显式把主容器恢复成「顶栏 + 撑满的页面区 + 底栏」这个**规范布局**。
        //
        // 为什么不能只靠上面的快照/原 LP 还原（用户报的「退出全屏后底部栏蹦到最上面」）：
        //   mainContainer 是竖向 LinearLayout，顺序是 顶栏(0) / pageContainer(1) / 底栏(2)，
        //   底栏能待在底部，**完全依赖 pageContainer 的 weight=1**。
        //   而 pageContainer 的 LayoutParams 会被多个模式改（投屏全屏、键盘全屏都动过它），
        //   还原时若拿到一个 weight 已被清掉、或 height 不为 0 的对象，
        //   pageContainer 就塌成 0 高 → 底栏只剩顶栏在它上面 → 视觉上「蹦到最上面」。
        //
        //   这里不再猜哪个来源是错的，直接把这三个孩子按**唯一正确形态**摆好：
        //   顶栏可见、pageContainer 可见且 MATCH_PARENT/height=0/weight=1、底栏可见。
        //   退出投屏全屏后本来就一定回到这个常态（键盘全屏走的是另一条路径，不会同时命中）。
        run {
            val main = findViewById<LinearLayout>(R.id.mainContainer)
            val pc = findViewById<FrameLayout>(R.id.pageContainer)
            val bar = findViewById<FrameLayout>(R.id.bottomBar)

            // ⚠️ 先纠正**孩子顺序**：必须是 [顶栏, pageContainer, 底栏]。
            //    老版本在进入全屏时对 pageContainer 调过 bringToFront()，它会把
            //    pageContainer 挪到孩子列表末尾 → 底栏跑到它前面 → 「底栏蹦到最上面」。
            //    这里做一次纠正，已中招的状态也能恢复（不是只靠"以后不再犯"）。
            if (main != null && pc != null && main.indexOfChild(pc) != 1) {
                val lpForReadd = pc.layoutParams
                main.removeView(pc)
                val barIdx = if (bar != null) main.indexOfChild(bar) else -1
                val insertAt = if (barIdx in 0..main.childCount) barIdx else main.childCount
                if (lpForReadd != null) main.addView(pc, insertAt, lpForReadd)
                else main.addView(pc, insertAt)
            }

            main?.getChildAt(0)?.visibility = View.VISIBLE          // 顶栏
            pc?.let { v ->
                v.visibility = View.VISIBLE
                val lp = (v.layoutParams as? LinearLayout.LayoutParams)
                    ?: LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        0
                    )
                lp.width = LinearLayout.LayoutParams.MATCH_PARENT
                lp.height = 0
                lp.weight = 1f                                      // ← 底栏能待在底部的唯一依靠
                v.layoutParams = lp
            }
            bar?.visibility = View.VISIBLE                          // 底栏
            pc?.requestLayout()
            main?.requestLayout()
            // 诊断：确认这次重设真的生效（与上面的还原前/还原后对照）
            main?.post { logMainContainerLayout("退出全屏(规范布局重设后)") }
        }
        // 把全屏期间摘掉的其它页面装回去，并撤掉那层不透明黑底
        val pageContainer = findViewById<FrameLayout>(R.id.pageContainer)
        val mirrorPage = pageCache[8]
        mirrorFullscreenHiddenPages?.forEach { v ->
            if (v.parent == null) pageContainer?.addView(v)
        }
        mirrorFullscreenHiddenPages = null
        pageContainer?.setBackgroundColor(0x00000000)
        mirrorPage?.bringToFront()
        // ⚠️ 这里**不再**还原 pageContainer 的「原始 LayoutParams」。
        //    那个对象会被多个模式改来改去，是「底栏蹦到最上面」的疑凶；
        //    上面已经用**规范布局**（MATCH_PARENT/height=0/weight=1）显式设过，
        //    这里再覆盖一次只会把好消息盖掉。相关字段与捕获代码已删除。
        // 恢复 mirrorFrame 的边距（全屏时被清零以贴边）。
        // ⚠️ 只恢复**布局参数**，可见性交给上面的快照 —— 见下方原注释。
        mirrorOriginalFrameMargins?.let { m ->
            if (m.size == 4) {
                (pageCache[8]?.findViewById<FrameLayout>(R.id.mirrorFrame)?.layoutParams
                        as? LinearLayout.LayoutParams)?.let { lp ->
                    lp.setMargins(m[0], m[1], m[2], m[3])
                }
            }
        }
        mirrorOriginalFrameMargins = null
        // 恢复投屏页根布局原来的 padding（全屏时被清零以贴边）
        mirrorOriginalPagePadding?.let { pad ->
            if (pad.size == 4) {
                (pageCache[8]?.findViewById<FrameLayout>(R.id.mirrorFrame)?.parent as? View)
                    ?.setPadding(pad[0], pad[1], pad[2], pad[3])
            }
        }
        mirrorOriginalPagePadding = null
        // 保留电脑投屏：退出全屏不停止投屏、不清空画面，仅切换回竖屏布局。
        // ⚠️ 状态文字保持为空：竖屏页面上不该出现「已连接 - 正在查看电脑画面...」
        //（用户明确要求去掉那行字）。它是全屏画面里的无信号提示，不是页面文案。
        pageCache[8]?.findViewById<TextView>(R.id.mirrorStatus)?.text = ""
        // 隐藏全屏退出按钮与三个操控按钮
        pageCache[8]?.findViewById<Button>(R.id.btnMirrorFullscreenExit)?.visibility = View.GONE
        pageCache[8]?.findViewById<LinearLayout>(R.id.mirrorFullCtrlRow)?.visibility = View.GONE
        // 竖屏尺寸和全屏不同，重算一遍变换
        mirrorImageView?.post { applyMirrorTransform() }
        // 诊断：还原之后再看一次（要等布局跑完，所以 post 一下）
        mirrorImageView?.post { logMainContainerLayout("退出全屏(还原后)") }
    }

    /**
     * 打印主容器(mainContainer)每个孩子的可见性/高度/权重。
     *
     * 「底栏蹦到最上面」这类现象的成因只有一种：它上面的 titleBar 或 pageContainer 塌了
     * （GONE 或高度/权重丢了），于是 vertical LinearLayout 把 bottomBar 排到了顶部。
     * 把三者的实际状态打出来就能一眼定位，不用靠猜界面。
     * 排查：adb logcat -s PhoneHubMirrorTf
     */
    private fun logMainContainerLayout(tag: String) {
        try {
            val main = findViewById<LinearLayout>(R.id.mainContainer) ?: return
            val sb = StringBuilder("$tag 子项=${main.childCount}")
            for (i in 0 until main.childCount) {
                val c = main.getChildAt(i)
                val lp = c.layoutParams as? LinearLayout.LayoutParams
                val name = when (c.id) {
                    R.id.pageContainer -> "pageContainer"
                    R.id.bottomBar -> "bottomBar"
                    else -> "child$i"
                }
                sb.append(" | ").append(name)
                    .append(" vis=").append(c.visibility)
                    .append(" h=").append(lp?.height)
                    .append(" w=").append(lp?.weight)
            }
            Log.i(TAG_MIRROR_TF, sb.toString())
        } catch (e: Exception) {
            Log.i(TAG_MIRROR_TF, "$tag 打印失败: ${e.message}")
        }
    }

    /**
     * 一进入软件就请求所有运行时权限，并引导用户到设置页面开启特殊权限。
     * 运行时权限用 ActivityCompat.requestPermissions 一次性请求；
     * 特殊权限（悬浮窗、修改系统设置、电池优化忽略、安装未知应用）用 Intent 跳转设置页。
     * 每个 Intent 跳转都用 try-catch 包裹，避免个别页面不存在导致崩溃。
     */
    private fun requestAllPermissions() {
        // 仅在首次运行时请求权限，后续启动跳过。
        // 用**版本号**而不是旧的布尔标志：权限集合一变（本次补了电话/活动识别等），
        // 老安装的 permissions_requested=true 会让新权限永远申请不到。
        val prefs = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        // Android 13+ 需要重新请求媒体权限，重置标志位
        if (prefs.getInt(KEY_PERM_REQUEST_VERSION, 0) >= PERM_REQUEST_VERSION
            && android.os.Build.VERSION.SDK_INT < 33) return

        // 1. 运行时可申请权限
        val runtimePermissions = mutableListOf<String>()
        // 存储权限
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            // Android 13+ 使用细粒度媒体权限
            runtimePermissions.add(android.Manifest.permission.READ_MEDIA_IMAGES)
            runtimePermissions.add(android.Manifest.permission.READ_MEDIA_VIDEO)
            runtimePermissions.add(android.Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            runtimePermissions.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            runtimePermissions.add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        // 位置信息：不在批量请求里申请，改由「移动路线图」自动启动 / 手动开始时单独申请，
        // 避免与下面的自动启动逻辑重复弹窗（见 autoStartTrackService）
        // 相机、麦克风
        runtimePermissions.add(android.Manifest.permission.CAMERA)
        runtimePermissions.add(android.Manifest.permission.RECORD_AUDIO)
        // 电话
        runtimePermissions.add(android.Manifest.permission.READ_PHONE_STATE)
        runtimePermissions.add(android.Manifest.permission.CALL_PHONE)
        // 活动识别
        runtimePermissions.add(android.Manifest.permission.ACTIVITY_RECOGNITION)
        // 一次性请求所有运行时权限
        try {
            ActivityCompat.requestPermissions(
                this,
                runtimePermissions.toTypedArray(),
                1001
            )
        } catch (e: Exception) {
            // 部分权限未在 manifest 声明会抛异常，忽略
        }

        // 2. 特殊权限：通过 Intent 引导用户到设置页面开启
        //    使用 Handler 延迟启动，避免同时弹出多个设置页
        val handler = Handler(Looper.getMainLooper())

        // 2.1 悬浮窗 / 显示在其他应用上层（SYSTEM_ALERT_WINDOW）
        handler.postDelayed({
            try {
                if (!Settings.canDrawOverlays(this)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                }
            } catch (e: Exception) {
            }
        }, 500)

        // 2.1b 所有文件访问权限（Android 11+，文件管理器需要）
        handler.postDelayed({
            try {
                if (android.os.Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
                    val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                    intent.data = Uri.parse("package:$packageName")
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                }
            } catch (e: Exception) {
            }
        }, 750)

        // 2.2 电池优化忽略（REQUEST_IGNORE_BATTERY_OPTIMIZATIONS）
        handler.postDelayed({
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    intent.data = Uri.parse("package:$packageName")
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                }
            } catch (e: Exception) {
            }
        }, 1500)

        // 2.3 安装未知应用 / 应用内安装其他程序（REQUEST_INSTALL_PACKAGES）
        handler.postDelayed({
            try {
                if (!packageManager.canRequestPackageInstalls()) {
                    val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    intent.data = Uri.parse("package:$packageName")
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                }
            } catch (e: Exception) {
            }
            // 所有权限请求完成后，标记为已请求（同时写版本号，见 PERM_REQUEST_VERSION）
            prefs.edit()
                .putBoolean("permissions_requested", true)
                .putInt(KEY_PERM_REQUEST_VERSION, PERM_REQUEST_VERSION)
                .apply()
        }, 2000)
    }

    /**
     * 先弹窗说明当前需要申请的权限，用户点"确定"后才真正发起授权跳转。
     * 避免"一进入就蹦到权限授权界面"。
     */
    private fun promptAndRequestAllPermissions() {
        val prefs = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        if (prefs.getInt(KEY_PERM_REQUEST_VERSION, 0) >= PERM_REQUEST_VERSION
            && Build.VERSION.SDK_INT < 33) return

        // 收集尚未开启的特殊权限，用于向用户说明
        // 各检测独立 try-catch：部分 API（如 canRequestPackageInstalls）在 Manifest 未声明对应权限时会抛 SecurityException
        val pending = mutableListOf<String>()
        try {
            if (!Settings.canDrawOverlays(this)) {
                pending.add("悬浮窗（在其他应用上层显示）")
            }
        } catch (_: Exception) {}
        try {
            if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
                pending.add("所有文件访问权限（文件管理）")
            }
        } catch (_: Exception) {}
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                pending.add("忽略电池优化（保持后台连接）")
            }
        } catch (_: Exception) {}
        try {
            if (!packageManager.canRequestPackageInstalls()) {
                pending.add("安装未知应用（自动安装APK）")
            }
        } catch (_: Exception) {}

        // 顶部：实时显示电脑状态
        val statusTitle = TextView(this)
        statusTitle.text = "电脑状态"
        statusTitle.textSize = 16f
        statusTitle.setTextColor(0xFFFFFFFF.toInt())
        statusTitle.setTypeface(null, android.graphics.Typeface.BOLD)
        statusTitle.setPadding(0, dp(6), 0, dp(4))

        val statusView = TextView(this)
        statusView.text = buildPcStatusText()
        statusView.textSize = 14f
        statusView.setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
        statusView.setPadding(0, 0, 0, dp(6))

        // 分隔线
        val divider = View(this)
        divider.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        divider.setBackgroundColor(0x1FFFFFFF.toInt())

        // 权限说明
        val msgView = TextView(this)
        msgView.text = buildString {
            append("需要以下权限才能正常工作：\n\n")
            append("• 存储：读写手机文件\n")
            append("• 位置：位置同步\n")
            append("• 相机/麦克风：摄像头共享 / 语音\n")
            append("• 电话：来电等基础信息\n")
            if (pending.isNotEmpty()) {
                append("\n以下还需在系统设置中手动开启：\n")
                pending.forEach { append("• $it\n") }
            }
            append("\n点击「确定」后将依次引导你开启。")
        }
        msgView.textSize = 14f
        msgView.setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
        msgView.setPadding(0, dp(8), 0, 0)
        msgView.setLineSpacing(0f, 1.2f)

        val content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(24), dp(12), dp(24), dp(4))
        content.addView(statusTitle)
        content.addView(statusView)
        content.addView(divider)
        content.addView(msgView)

        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setView(content)
            .setCancelable(false)
            .setPositiveButton("确定") { _, _ -> requestAllPermissions() }
            .setNegativeButton("暂不", null)
            .create()
        dialog.show()

        // 实时刷新电脑状态：连接状态/通道/IP 任一变化即更新
        val statusJob = lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(
                ConnectionManager.connectionState,
                ConnectionManager.currentChannel,
                ConnectionManager.connectionMessage
            ) { _, _, _ -> Unit }
                .collect { statusView.text = buildPcStatusText() }
        }
        dialog.setOnDismissListener { statusJob.cancel() }
    }

    /** 组装电脑状态的实时展示文本 */
    private fun buildPcStatusText(): String {
        val stateName = when (ConnectionManager.connectionState.value) {
            ConnectionManager.ConnectionState.CONNECTED -> "已连接"
            ConnectionManager.ConnectionState.CONNECTING -> "连接中"
            else -> {
                val m = ConnectionManager.connectionMessage.value
                if (!m.isNullOrBlank() && m != "未连接") m else "未连接"
            }
        }
        val channelName = when (ConnectionManager.currentChannel.value) {
            ConnectionManager.ChannelType.WIFI -> "WiFi 直连"
            ConnectionManager.ChannelType.PAW -> "Cloudflare 隧道"
            ConnectionManager.ChannelType.ADB -> "adb通道"
            else -> ""
        }
        val ip = ConnectionManager.getPcIp()
        return buildString {
            append("状态：$stateName")
            if (channelName.isNotEmpty()) append(" · $channelName")
            if (!ip.isNullOrBlank()) append("\n电脑IP：$ip")
        }
    }

    // ============================== Tab 栏 ==============================

    private fun setupTabs() {
        // Tab 栏已移除，导航改为首页功能网格 + 返回键回首页
    }

    private fun switchTab(index: Int, forward: Boolean = true, anchor: View? = null, slide: Boolean = false) {
        if (currentTab == index && pageContainer.childCount > 0) return

        // 用户拖到一半点了底栏 / 按了返回：先把正在跟手的那页摘掉归位，
        // 否则临时页会留在容器里盖住转场后的画面。
        abortPageDrag()

        // 只有**底部栏切换**用平移（调用方显式传 slide = true，这也是之前明确要求的）；
        // 其余一律圆形揭示。原来还按「目标页是不是首页」分流，导致一开一关两种动画对不上。
        val useSlide = slide
        // 先把目标页拿到手（getPageView 不依赖容器）：下面的打断逻辑要用它判断
        // 「别误伤马上要复用的那一页」。
        val newView = getPageView(index)

        // ===== 打断上一次没播完的转场 =====
        // 必须在取 oldView **之前**调用：它会摘掉「正在揭示的那一层」，
        // 并返回该层此刻的揭示半径 —— 新页面就以这个半径、同一个圆心接着扩散。
        // 返回 null 表示上一次转场已经播完，没有可接管的进度。
        val resumeRadius = interruptOngoingTransition(keepInterrupted = useSlide, target = newView)

        val oldView = topPage()
        val fromTab = currentTab
        // 离开旧页面时清理后台资源
        if (currentTab != index) {
            cleanupPageResources(currentTab)
        }
        currentTab = index

        // newView 可能已经躺在容器里了（打断后要回到刚离开的那一页），先摘下来，
        // 否则下面的 addView 会抛「The specified child already has a parent」。
        if (newView.parent === pageContainer) pageContainer.removeView(newView)

        // 进入投屏页时检测无障碍服务是否开启
        if (index == 8 && PhoneHubAccessibilityService.instance == null) {
            android.os.Handler(mainLooper).postDelayed({
                Toast.makeText(this@MainActivity, "无障碍服务未开启，无法操控手机。请在设置→无障碍中开启 PhoneHub", Toast.LENGTH_LONG).show()
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {}
            }, 500)
        }

        
        

        // 上一次未播完的动画已在上面 interruptOngoingTransition() 里被接管掉了。
        // ⚠️ 这里**不能**再 cancel：cancel 会立刻摘掉圆形裁切、让页面「啪」地全显，
        //    那一下正是打断动画要消除的跳变。

        // 需求：「关闭动画是反向的开启动画」。
        // 圆形揭示：开启时半径 0 → 对角线（圆心 = 被点的那颗按钮），
        // 关闭时半径对角线 → 0、收回**同一个圆心**，即开启动画的倒放。
        // （useSlide 已在上面定好：只有底部栏切换用平移。）

        if (useSlide) {
            val slideMs = SLIDE_MS
            if (oldView != null && oldView !== newView) {
                // 方向规则：目标页在当前位置**左边**（index < fromTab，如设置→主页）→ 新页面
                // 从左往右推进；目标页在**右边**（如主页→设置）→ 新页面从右往左推进。
                //
                // 原来是「移旧页」而不是「移新页」：移动方向反了，而且 movingRight
                // 分支漏掉了 newView.translationX 的初始值 —— 新页面从 0 位移到 0，
                // 实际什么都没动，看着就是「动画完全不对」。
                val width = pageContainer.width.coerceAtLeast(1).toFloat()
                // 方向规则：目标页在链条上位于当前页**左侧** → 新页从左往右推入；
                // 位于**右侧** → 新页从右往左推入。
                //
                // ⚠️ 必须按**视觉链条**判断，不能比 tab 序号大小。
                // tab 序号不是单调的（主页 0 / 工具箱 18 / 设置 16），
                // 用 `index < fromTab` 会把「工具箱(18) → 设置(16)」误判成「目标在左」，
                // 于是设置页从左推进来 —— 和底栏「工具 → 设置」的右向语义正好相反。
                // 与跟手滑动共用 swipeChain / chainPos，两条路径方向必定一致。
                val fromLeft = isTargetLeftOf(fromTab, index)
                val startX = if (fromLeft) -width else width

                // ⚠️ 不再 removeAllViews()：底下那些层要留着 —— 打断时被摘掉的是
                //    「正在动的那一层」，更早的层得继续垫在下面，否则滑出去的地方会
                //    露出空背景。（每一层的移除由它自己那次转场的收尾负责。）
                //    顺序仍然成立：newView 后加 → 画在 oldView 上面。
                pageContainer.addView(newView)

                // 生硬感的来源：旧页面**完全静止**、只是被动地被新页面盖住，看着像两张图硬切。
                // 改成 iOS/M3 的联动推挤 —— 旧页面朝新页面来的反方向滑出一小段并轻微淡出，
                // 新页面走在它上面。两者同向运动，读起来才是一个连贯的「推进」动作。
                val oldEndX = if (fromLeft) width * 0.30f else -width * 0.30f
                newView.translationX = startX
                // ⚠️ alpha 也要复位：打断后 newView 可能是**被复用**的页面，
                //    它上一条动画（作为「滑出页」）已经把 alpha 压到 0.72 附近了，
                //    不复位就会半透明地滑进来。
                newView.alpha = 1f
                oldView.alpha = 1f
                // 记下正在动的两页：下一次切换打断时要把它们**快速走完**（见 interruptOngoingTransition）。
                activeSlide = SlideSnapshot(oldView, newView, oldEndX)
                newView.doOnPreDraw {
                    staggerChildrenIn(newView, animMs(40L))
                    // M3 emphasized 曲线：起步快、尾巴长，比纯减速更有「惯性」
                    val curve = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
                    newView.animate()
                        .translationX(0f)
                        .setDuration(slideMs)
                        .setInterpolator(curve)
                        .withEndAction {
                            activeSlide = null
                            if (oldView.parent != null && oldView !== newView) {
                                pageContainer.removeView(oldView)
                            }
                            newView.translationX = 0f
                            oldView.translationX = 0f
                            oldView.alpha = 1f
                        }
                        .start()
                    // 旧页面稍快一点收尾（0.85×时长），新页面还在滑、它已经让位，层次更清楚
                    // ⚠️ alpha 保持 1f，**不要淡出**：旧页半透明会把压在它下面的
                    //    缓存页透出来（用户报过「渐隐时背景出现一个网页」）。
                    //    让位感靠位移表达就够了。
                    oldView.animate()
                        .translationX(oldEndX)
                        .alpha(1f)
                        .setDuration((slideMs * 0.85f).toLong())
                        .setInterpolator(curve)
                        .start()
                }
            } else {
                showNewPageWithStagger(newView)
            }
        } else {
            // 圆形揭示：半径 0 ↔ 画面对角线。
            // 半径取「圆心到四个角的最远距离」，保证任何一个角的按钮点开都能铺满整屏
            // （原来一律用画面对角线，圆心靠边时会出现铺不满的空白）。
            val maxRadius = kotlin.math.hypot(
                pageContainer.width.toDouble(), pageContainer.height.toDouble()
            ).toFloat().coerceAtLeast(1f)

            if (forward) {
                if (oldView != null && oldView !== newView) {
                    // 圆心：接管（打断）时**沿用上一次的圆心**，圈才接得上；
                    // 全新开启时才用被点按钮的位置。顺便记下它，关闭时要沿原路收回。
                    if (resumeRadius == null) lastRevealCenter = screenCenterOf(newView, anchor)
                    pageContainer.addView(newView)
                    // doOnPreDraw 可能被触发**多次**：下面 addRevealScrim() 会往 newView 里 addView，
                    // 又一次 requestLayout，这个 lambda 就再跑一遍 —— 整套入场序列被重复启动：
                    //   · 多个 scrim 叠加，颜色越来越深
                    //   · staggerChildrenIn 把已淡入一半的项重新置 0
                    //   · 两次 circularReveal 互相 cancel
                    // 表现就是「有概率渐显直接消失、卡一会再突然出现」。
                    // 用一次性标志保证整套序列只跑一次。
                    val revealStarted = booleanArrayOf(false)
                    // doOnPreDraw：在首次绘制之前就把圆形裁切装上，避免先完整显示一帧再出现裁切
                    newView.doOnPreDraw {
                        if (newView.parent == null || revealStarted[0]) return@doOnPreDraw
                        revealStarted[0] = true
                        // 顺序很重要：先在首帧前把「菜单项」置零，再开揭示。
                        // 揭示的覆盖率过 85% 后，这些项按每项 4 帧交错淡入。
                        staggerChildrenIn(newView, STAGGER_START_MS)
                        // 层次感：在**背景层**铺一层比当前背景略深的底色。
                        // 淡出时机见下（与组件淡入重叠，避免出现纯黑空档）。
                        val scrim = addRevealScrim(newView)
                        // 起始半径：被打断过就从当时那个半径接着长，否则从圆心 0 开始。
                        revealCircle(newView, localCenterOf(newView, lastRevealCenter), resumeRadius ?: 0f, maxRadius) {}
                        // ⚠️ scrim 淡出的时机：原来等 staggerTotal（整页组件全部淡入完）
                        // 才开始淡出，而淡出本身还要 220ms —— 中间那段就是「扩散动画结束后
                        // 整页纯黑 0.几秒」。现在提前到揭示动画播到一半就开始淡出，
                        // 与后面组件的淡入**重叠**进行，全程都不会出现纯黑帧。
                        newView.postDelayed({
                            fadeOutRevealScrim(scrim)
                        }, (REVEAL_MS * 40 / 100).coerceAtLeast(80L))
                        newView.postDelayed({
                            if (oldView.parent != null && oldView !== newView) pageContainer.removeView(oldView)
                        }, REVEAL_MS + 40L)
                    }
                } else {
                    showNewPageWithStagger(newView)
                }
            } else {
                if (oldView != null && oldView !== newView) {
                    // 反向揭示：新页面先垫在下面，旧页面的圆从对角线收回圆心 → 露出新页面。
                    // 圆心优先用上次开启时记下的那个（= 原路），拿不到才退回菜单按钮。
                    val back = lastRevealCenter ?: screenCenterOf(oldView, anchor)
                    // ⚠️ 不再 removeAllViews()：newView 通常已经躺在容器最底层（上一次的页），
                    //    把它挪回最底即可；只有它已被清理过才补加。oldView 本来就在最上层，不用重加。
                    if (newView.parent === pageContainer) pageContainer.removeView(newView)
                    pageContainer.addView(newView, 0)
                    oldView.doOnPreDraw {
                        if (oldView.parent != null) {
                            // 返回时露出的新页面（通常是首页）同样逐项渐显。
                            staggerChildrenIn(newView, animMs(40L))
                            // 关闭同样是「反向的开启动画」：先铺同款深色底，
                            // 圆收回圆心的同时把深色底一起淡出，进出观感对称。
                            val scrim = addRevealScrim(oldView)
                            // 起始半径：被打断过就从当时那个半径继续收，否则从满屏开始。
                            revealCircle(oldView, localCenterOf(oldView, back), resumeRadius ?: maxRadius, 0f) {
                                fadeOutRevealScrim(scrim)
                                if (oldView.parent != null) pageContainer.removeView(oldView)
                            }
                        }
                    }
                } else {
                    showNewPageWithStagger(newView)
                }
            }
        }

        // 底栏焦点同步：切到哪个 tab，底栏高亮就跟到对应项。
        // 之前只在 buildBottomBar() 时选一次，所以从首页网格/抽屉进入别的页面后，
        // 底栏仍高亮第 0 项 —— 这就是「底部栏默认焦点错误」。
        syncBottomSelectionToTab(index)

        // 工具箱页面前后台通知：运行中的应用需要 onPause/onResume（未列入 keepRun 的能力会停）
        if (fromTab == 18 && index != 18) toolboxPage?.onPageHidden()
        if (index == 18) toolboxPage?.onPageShown()

        // 投屏页(8) 每次成为前台都要**重新拉起**「电脑→手机」推流。
        //
        // ⚠️ 为什么不能只在 getMirrorView() 里发 pc_stream_start：
        //    那个函数只在页面**第一次构造**时跑；而离开投屏页时
        //    cleanupPageResources(8) 会发 pc_stream_stop 把电脑端推流停掉。
        //    页面是缓存的（pageCache[8]），再进来不会重新构造 →
        //    推流永远不重启，画面一直卡在「未收到电脑画面」（实测 /api/frame 持续 204）。
        if (index == 8) {
            ensurePcStreamRunning()
            // 2026-10-25 审核修（P1-B）：投屏页是被**缓存**的（pageCache[8] 只是 removeView，
            //   回来看还是老 View）。期间如果电脑端发起过投屏 / 服务自动停 / 电脑改了模式，
            //   按钮和下拉都还是过期状态 → 点"原始投屏"实际会把正在跑的投屏停掉。
            try { syncMirrorUiFromPrefs() } catch (_: Exception) {}
        }

        // 左右滑动在「首页(0) ↔ 工具箱(18) ↔ 设置(16)」这条链上开启；
        // 其它页面（滚动列表、投屏画面等）必须关掉，否则会把正常垂直滚动/拖拽当成翻页。
        (pageContainer as? SwipeFrameLayout)?.swipeEnabled =
            (index == 0 || index == 16 || index == 18)
    }

    /**
     * 左右滑动切页：只在**首页(0) 与 设置(16)** 之间生效，和底栏那两个入口一致。
     *
     * 现在是**跟手拖动**：[beginPageDrag] 在手势判定成立那一刻把目标页拉进容器摆到屏幕边，
     * [updatePageDrag] 每个 MOVE 让两页跟着手指走，[endPageDrag] 抬手时过半程（或甩得够快）
     * 才真正切页，否则弹回。[cancelPageDrag] 处理手势被打断。
     */
    private class PageDrag(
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

    private var pageDrag: PageDrag? = null

    /**
     * 三页链（**视觉从左到右**的顺序）：主页(0) | 工具箱(18) | 设置(16)。
     * 注意 tab 序号不是单调的（18 > 16），所以「目标在左还是在右」必须按链条位置判断，
     * 不能看序号大小，否则工具箱(18)→设置(16) 会被误判成「从左边进」—— 那样新页摆错边、
     * 跟手进度恒为 0，就划不过去。
     */
    private val swipeChain = listOf(0, 18, 16)

    /** 三页链上某 tab 的视觉位置；不在链上返回 -1。 */
    private fun chainPos(tab: Int): Int = swipeChain.indexOf(tab)

    /**
     * 目标页是否位于当前页的**视觉左侧**（决定平移动画里新页从哪一侧推入）。
     *
     * 底栏点击（[switchTab]）与跟手滑动（[beginPageDrag]）共用这一条判断，
     * 保证两条路径方向永远一致。
     *
     * 不在链上的页面（投屏、文件管理等非底栏页）退回按序号比较：
     * 它们没有固定的视觉位置，序号大小是当时唯一能拿到的线索。
     */
    private fun isTargetLeftOf(fromTab: Int, target: Int): Boolean {
        val from = chainPos(fromTab)
        val to = chainPos(target)
        return if (from >= 0 && to >= 0) to < from else target < fromTab
    }

    /**
     * 三页链上「往右滑(dir>0)」和「往左滑(dir<0)」对应的目标页：
     *   主页(0) ← 工具箱(18) ← 设置(16)
     * 即 右滑 = 链上左邻，左滑 = 链上右邻；边界页再滑就不动（target == currentTab）。
     */
    private fun swipeNeighbor(current: Int, dir: Int): Int {
        val pos = chainPos(current)
        if (pos < 0) return current
        val next = if (dir > 0) pos - 1 else pos + 1
        return if (next in swipeChain.indices) swipeChain[next] else current
    }

    /** 跟手开始：把目标页拉进容器、摆在手指前进方向的屏幕边上。 */
    private fun beginPageDrag(dir: Int) {
        // ⚠️ 这里**不能**再用 SWIPE_DEBOUNCE_MS 拦手势。
        // 那个时间戳是给「底栏连点」防抖用的，滑动却拿它当门禁：刚切完一次页就得等
        // 460ms 才允许下一次跟手，用户从主页→工具箱后马上想划去设置就被吞掉，
        // 体感就是「必须等 2~3 秒，不然滑动无效」。
        // 跟手本身已有触摸判定（位移 + 方向），重复触发由 SwipeFrameLayout 的
        // dragNotified 保证一次手势只回调一次，不需要时间门禁。
        val target = swipeNeighbor(currentTab, dir)
        if (currentTab == target) return
        if (currentTab != 0 && currentTab != 16 && currentTab != 18) return
        val width = pageContainer.width.coerceAtLeast(1).toFloat()
        val newView = getPageView(target)
        // ⚠️ 先自己接管 activeSlide，**再**调 interruptOngoingTransition。
        //
        // 顺序很重要：那个函数内部会把 activeSlide 置空并给两页挂上「快速收尾」动画，
        // 但跟手是**手指直接接管**画面，不该再有别的动画在动那两页 ——
        // 两条动画同时改 translationX 会互相拉扯（表现就是画面抖/闪）。
        // 所以这里先把它摘掉、把上一轮的出场页收走，让跟手从干净状态开始。
        activeSlide?.let { st ->
            activeSlide = null
            st.inn.animate().cancel()
            st.out.animate().cancel()
            if (st.out !== newView && st.out.parent === pageContainer) {
                pageContainer.removeView(st.out)
            }
            st.out.translationX = 0f
            st.out.alpha = 1f
        }
        // 走到这里 activeSlide 已经是 null，这个调用只剩「处理圆形揭示层」的作用
        interruptOngoingTransition(keepInterrupted = true, target = newView)
        val oldView = topPage()
        if (oldView == null || oldView === newView) return
        oldView.animate().cancel()
        newView.animate().cancel()
        if (newView.parent === pageContainer) pageContainer.removeView(newView)
        // 目标在链上「视觉左边」还是「右边」决定它从哪一侧进：
        // 左滑(dir<0) 往右邻走 → fromLeft=false（从右进）；右滑(dir>0) 往左邻走 → fromLeft=true（从左进）。
        val fromLeft = chainPos(target) < chainPos(currentTab)
        pageContainer.addView(newView)
        newView.translationX = if (fromLeft) -width else width
        newView.alpha = 1f
        oldView.translationX = 0f
        oldView.alpha = 1f
        pageDrag = PageDrag(oldView, newView, fromLeft, width, currentTab, target)
    }

    /** 跟手进行中：新页贴着手指进，旧页同向让位（与 switchTab 的平移完全同参数）。 */
    private fun updatePageDrag(dx: Float) {
        val s = pageDrag ?: return
        s.lastDx = dx
        val sign = if (s.fromLeft) 1f else -1f
        val progress = (sign * dx / s.width).coerceIn(0f, 1f)
        s.newView.translationX = (if (s.fromLeft) -s.width else s.width) * (1f - progress)
        // ⚠️ 旧页**不淡出**（alpha 恒为 1）。
        //    之前是 `1f - 0.28f * progress`：旧页半透明后，压在它下面的其它缓存页就透出来
        //    （用户看到「滑动时旧界面渐隐，渐隐时背景出现一个网页」）。
        //    推挤的手感靠位移就够了 —— 旧页朝反方向让位 30%，层次依然清楚，
        //    但没有半透明，底下压着什么都看不见。
        s.oldView.translationX = s.oldEndX * progress
        s.oldView.alpha = 1f
    }

    /** 抬手：过半程或朝切页方向甩得够快 → 走完剩下的动画；否则弹回原位。 */
    private fun endPageDrag(dx: Float, velocityPxSec: Float) {
        val s = pageDrag ?: return
        pageDrag = null
        val sign = if (s.fromLeft) 1f else -1f
        val progress = (sign * dx / s.width).coerceIn(0f, 1f)
        // 位移过 30% 直接切（比之前 40% 更跟手）；没过但甩动速度够大（>600px/s）也切
        val commit = progress > 0.30f || (progress > 0.06f && velocityPxSec * sign > 600f)
        if (commit) {
            val slideMs = SLIDE_MS
            val remaining = (slideMs * (1f - progress)).toLong().coerceAtLeast(100L)
            val curve = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
            // 底栏高亮与 tab 状态立即跟上，不等动画播完
            val fromTab = s.fromTab
            currentTab = s.target
            if (fromTab != s.target) cleanupPageResources(fromTab)
            // 工具箱前后台通知（与 switchTab 一致）：离开/进入 18 页要 onPageHidden/onPageShown
            if (fromTab == 18 && s.target != 18) toolboxPage?.onPageHidden()
            if (s.target == 18) toolboxPage?.onPageShown()
            syncBottomSelectionToTab(s.target)
            activeSlide = SlideSnapshot(s.oldView, s.newView, s.oldEndX)
            s.newView.animate()
                .translationX(0f)
                .setDuration(remaining)
                .setInterpolator(curve)
                .withEndAction {
                    activeSlide = null
                    if (s.oldView.parent != null && s.oldView !== s.newView) {
                        pageContainer.removeView(s.oldView)
                    }
                    s.newView.translationX = 0f
                    s.oldView.translationX = 0f
                    s.oldView.alpha = 1f
                }
                .start()
            s.oldView.animate()
                .translationX(s.oldEndX)
                // 同样不淡出：半透明会把压在下面的缓存页（含推送页 WebView）透出来
                .alpha(1f)
                .setDuration(remaining)
                .setInterpolator(curve)
                .start()
        } else {
            springBackPageDrag(s)
        }
    }

    /** 手势被打断（多指 / 系统 CANCEL）：按当前停下的位置弹回。 */
    private fun cancelPageDrag() {
        val s = pageDrag ?: return
        pageDrag = null
        springBackPageDrag(s)
    }

    private fun springBackPageDrag(s: PageDrag) {
        val progress = ((if (s.fromLeft) 1f else -1f) * s.lastDx / s.width).coerceIn(0f, 1f)
        val remaining = (SLIDE_MS * progress).toLong().coerceAtLeast(100L)
        s.newView.animate()
            .translationX(if (s.fromLeft) -s.width else s.width)
            .setDuration(remaining)
            .withEndAction {
                // 弹回完成后把临时拉进来的那页摘掉，容器恢复原样
                if (s.newView.parent === pageContainer) pageContainer.removeView(s.newView)
                s.newView.translationX = 0f
            }
            .start()
        s.oldView.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(remaining)
            .start()
    }

    /**
     * switchTab 抢先把正在跟手的那一页打断掉（用户拖到一半点了底栏）：
     * 摘掉临时页、两页归位，后面的转场才能从干净状态开始。
     */
    private fun abortPageDrag() {
        val s = pageDrag ?: return
        pageDrag = null
        s.newView.animate().cancel()
        s.oldView.animate().cancel()
        if (s.newView.parent === pageContainer) pageContainer.removeView(s.newView)
        s.newView.translationX = 0f
        s.newView.alpha = 1f
        s.oldView.translationX = 0f
        s.oldView.alpha = 1f
    }

    /** 让底栏高亮与当前 tab 保持一致；找不到对应项时（如剪贴板等非底栏功能）不动。 */
    private fun syncBottomSelectionToTab(tabIndex: Int) {
        try {
            val idx = bottomBarFuncs.indexOfFirst { it.tabIndex == tabIndex }
            if (idx >= 0 && idx != bottomSelected) {
                selectBottomItem(idx)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 拉起「电脑→手机」画面推流（幂等：电脑端重复 start 会直接返回）。
     *
     * 进入投屏页时必须调用 —— 不管是首次构造、还是从别的页面切回来
     * （后者页面是缓存的，不会重新走 getMirrorView）。
     * 同时把按钮文案校准成「停止电脑投屏」，与真实状态一致。
     */
    private fun ensurePcStreamRunning() {
        try {
            ConnectionManager.sendMediaCommand("pc_stream_start")
            ConnectionManager.startPcFramePolling(controlMode = true)
            mirrorPcStreamOn = true
            pageCache[8]?.findViewById<Button>(R.id.btnStopPcStream)?.text = "停止电脑投屏"
        } catch (_: Exception) {
        }
    }

    // syncBottomBarVisibilityToTab() 已删除（2026-10-12）：
    // 它的规则是「底栏只在 tab 0/16/18 显示」，但底栏是**所有页面共用的主导航**，
    // 只有全屏类模式（投屏全屏 / 键盘全屏）才隐藏它。按 tab 收口会把投屏页(8)、
    // 文件管理(11)、通知(10) 等页面的底栏一起藏掉 —— 用户报的
    // 「从全屏切换回来后底部栏消失了」就是这个函数干的。
    // 现在底栏可见性只有两个来源：① buildBottomBar() 初始设为 VISIBLE；
    // ② 全屏类模式进入时 GONE、退出时按**进入前的可见性快照**还原。

    private fun cleanupPageResources(oldIndex: Int) {
        when (oldIndex) {
            8 -> { // 投屏页
                // 手机→电脑的投屏由 PhoneHubMirrorService 前台服务负责，离开页面不停它
                // （要停请点页面上的「停止投屏」）；这里只收掉「电脑→手机」那路。
                ConnectionManager.sendMediaCommand("pc_stream_stop")
                ConnectionManager.stopPcFramePolling()
                ConnectionManager.stopPcAudioPolling()
                // 退出全屏并清空画面
                if (isMirrorFullscreen) exitMirrorFullscreen()
                // 离开投屏页：把画面区收回 GONE。
                // 需求（用户 2026-10-11）：「投屏里的预览去掉，只留下全屏按钮」——
                // mirrorFrame 平时就不该显示，只有点全屏时才由 enterMirrorFullscreen 打开。
                // 所以这里必须设回 GONE，否则下次进页面又会出现一块预览区。
                mirrorImageView?.setImageBitmap(null)
                pageCache[8]?.findViewById<FrameLayout>(R.id.mirrorFrame)?.visibility = View.GONE
                pageCache[8]?.findViewById<TextView>(R.id.mirrorStatus)?.text = ""
            }
            9 -> { // 摄像头页
                ConnectionManager.sendAction("camera_stop", emptyMap())
            }
            10 -> { // 通知页
                // 停止通知刷新（不在通知页时不需要刷新）
            }
            11 -> { // 文件管理页
                // 按需加载，离开时无需特殊处理
            }
            // 17（电脑声音页）已并入「远程控制」页 —— 收听开关在 index 2，
            // WebView 常驻后台容器，离开远程控制页继续播放，这里无需处理
        }
    }

    private fun getPageView(index: Int): View {
        pageCache[index]?.let { return it }
        val view = when (index) {
            0 -> getHomeView()
            1 -> getFilesView()
            2 -> getRemoteView()
            3 -> getFullKeyboardView()
            4 -> getClipboardView()
            // 5 剪贴板历史已合并到剪贴板页（index 4）
            5 -> getClipboardView()
            6 -> getLocationView()
            7 -> getScreenshotView()
            8 -> getMirrorView()
            9 -> getCameraView()
            10 -> getNotificationsView()
            11 -> getFileManagerView()
            12 -> {
                // APK安装已改为自动安装，不再显示此页面
                val v = LinearLayout(this)
                v.orientation = LinearLayout.VERTICAL
                v.setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
                v.setPadding(dp(32), dp(32), dp(32), dp(32))
                val tv = TextView(this)
                tv.text = "APK 安装已改为自动安装\n\n电脑端发送 APK 后，手机将自动安装"
                tv.setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
                tv.textSize = 14f
                v.addView(tv)
                v
            }
            13 -> getAppManagerView()
            14 -> getPowerView()
            15 -> getPushWebView()
            16 -> getSettingsView()
            18 -> getToolboxPage()
            // 17（电脑声音页）已并入「远程控制」页（index 2），不再单独存在；
            // 万一还有地方走到 17，回首页，不要再造一份远程控制页（否则会出现两个收听开关）
            else -> getHomeView()
        }
        pageCache[index] = view
        AppBackground.applyTo(view)
        return view
    }

    // ============================== 工具箱（底栏「工具」，tab 18）==============================

    /**
     * 工具箱主界面。需求见仓库根目录 `news.md`，实现全在 `com.phonehub.toolbox` 包里。
     * 宿主这边只负责：给它一个 View 位、提供它要的 4 个能力（见 [com.phonehub.toolbox.ToolboxHost]）。
     */
    private var toolboxPage: com.phonehub.toolbox.ToolboxPage? = null

    private fun getToolboxPage(): View =
        toolboxPage ?: com.phonehub.toolbox.ToolboxPage(this).also { toolboxPage = it }

    // ---- ToolboxHost 实现（工具箱要宿主提供的能力，就这 4 个）----

    private var toolboxPickCallback: ((Uri) -> Unit)? = null

    /**
     * ⚠️ 文件选择器必须**在这里**注册：工具箱页面是懒加载的（用户第一次点底栏才创建），
     * 那一刻 Activity 早过了 onStart，再 registerForActivityResult 会抛
     * "LifecycleOwner is attempting to register while current state is RESUMED"。
     */
    private val toolboxPicker = registerForActivityResult(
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

    private var toolboxProjectionCallback: ((Int, Intent?) -> Unit)? = null

    /** 同上：Activity result 只能在 onCreate 之前注册，所以放在宿主这边。 */
    private val toolboxProjection = registerForActivityResult(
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
    private data class FuncInfo(val name: String, val icon: String, val tabIndex: Int)

    // 全部功能列表（每行3个，颜文字作为图标）
    private val allFuncList: List<FuncInfo> = listOf(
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
    private var lastNetSent = 0L
    private var lastNetRecv = 0L
    private var lastNetAtSent = 0L
    private var lastNetAtRecv = 0L

    /** 累计字节 → 人类可读速率（两次采样差 / 时间差） */
    private fun netRateText(deltaBytes: Long, deltaMs: Long): String {
        if (deltaMs <= 0L || deltaBytes < 0L) return "--"
        val bps = deltaBytes * 1000.0 / deltaMs
        return when {
            bps >= 1024 * 1024 -> "%.1f MB/s".format(bps / (1024 * 1024))
            bps >= 1024 -> "%.0f KB/s".format(bps / 1024)
            else -> "%.0f B/s".format(bps)
        }
    }

    /** 上传速率（电脑端上报的是 psutil 累计发送字节数） */
    private fun fmtUploadSpeed(cumulative: Long, atMs: Long): String {
        val prevVal = lastNetSent
        val prevAt = lastNetAtSent
        lastNetSent = cumulative
        lastNetAtSent = atMs
        if (prevAt <= 0L) return "--"
        return netRateText(cumulative - prevVal, atMs - prevAt)
    }

    /** 下载速率（电脑端上报的是 psutil 累计接收字节数） */
    private fun fmtDownloadSpeed(cumulative: Long, atMs: Long): String {
        val prevVal = lastNetRecv
        val prevAt = lastNetAtRecv
        lastNetRecv = cumulative
        lastNetAtRecv = atMs
        if (prevAt <= 0L) return "--"
        return netRateText(cumulative - prevVal, atMs - prevAt)
    }

    /**
     * 把一份 [ConnectionManager.PcStatus] 填进主页「电脑状态」四宫格。
     *
     * 抽出来是因为有两条路径要填同一组控件：
     *   1. pcStatus 状态流每次推送（运行期刷新）；
     *   2. 主页视图刚建好时垫一次当前值（[seedHomePcStats]）。
     * 两处格式必须一致，所以只留这一份实现，别再各写一遍。
     */
    private fun fillHomePcStats(page: View, st: ConnectionManager.PcStatus) {
        page.findViewById<TextView>(R.id.pcCpuText)?.text =
            if (st.cpu > 0f) "${st.cpu.toInt()}%" else "--"
        page.findViewById<TextView>(R.id.pcMemText)?.text =
            if (st.mem > 0f) "${st.mem.toInt()}%" else "--"
        page.findViewById<TextView>(R.id.pcUpText)?.text =
            if (st.netSent > 0L) fmtUploadSpeed(st.netSent, st.at) else "--"
        page.findViewById<TextView>(R.id.pcDownText)?.text =
            if (st.netRecv > 0L) fmtDownloadSpeed(st.netRecv, st.at) else "--"
    }

    /**
     * 主页视图刚建出来时，用 pcStatus 的**当前值**先垫一遍，避免闪 "--"。
     *
     * 背景：连接状态一变就 `pageCache.remove(0)`，下次进主页会重建视图，
     * 新视图的初始文字是 "--"，要等 pcStatus 下一次推送才有数据 ——
     * 从别的页面切回主页时那一下就是用户报的「电脑信息显示会一会的消失」。
     *
     * ⚠️ 这里读的是 StateFlow 的当前值（`value`），不是 collect：
     * 视图构造期间挂收集器会拿到一个还没 addView 的视图，且会与 setupFlows 里
     * 那个收集器重复。只补一次快照，后续仍然由流负责。
     *
     * ⚠️ CPU / 内存可以直接垫（纯展示值）。**速率不能**：
     * `fmtUploadSpeed` 会写 `lastNetSent/lastNetAtSent` 这组采样点，构造期调它等于
     * 把采样点提前挪到"现在"，下一次流推送算出来的差值就被吃掉，速率会偏低甚至为 0。
     * 所以速率格只在**已经有采样点**时按差值算一次纯展示值，且不碰采样点。
     */
    private fun seedHomePcStats(page: View) {
        val st = ConnectionManager.pcStatus.value
        page.findViewById<TextView>(R.id.pcCpuText)?.text =
            if (st.cpu > 0f) "${st.cpu.toInt()}%" else "--"
        page.findViewById<TextView>(R.id.pcMemText)?.text =
            if (st.mem > 0f) "${st.mem.toInt()}%" else "--"
        // 用已有采样点算一次显示值，**不更新** lastNet* —— 采样点的推进只归流那条路径
        page.findViewById<TextView>(R.id.pcUpText)?.text =
            if (st.netSent > 0L && lastNetAtSent > 0L && st.at > lastNetAtSent) {
                netRateText(st.netSent - lastNetSent, st.at - lastNetAtSent)
            } else "--"
        page.findViewById<TextView>(R.id.pcDownText)?.text =
            if (st.netRecv > 0L && lastNetAtRecv > 0L && st.at > lastNetAtRecv) {
                netRateText(st.netRecv - lastNetRecv, st.at - lastNetAtRecv)
            } else "--"
    }

    // ============================== 圆形揭示转场 ==============================

    /**
     * 转场时长。需求：主页进任意页面的圆形揭示要明显放慢（原来 480ms 一闪就完），
     * 关闭（反向揭示）同样放慢，让进出节奏对称、看得清层次。
     */
    /**
     * 动画速度倍率（设置页滑动条可调，存 SharedPreferences）。
     * 0.5x ~ 2.0x，1.0x 为默认；越小越快。所有转场/渐显/滑动时长都乘这个系数，
     * 所以改完**立即生效**，无需重启，也不需要重新进页面。
     */
    private fun animScale(): Float = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        .getFloat(KEY_ANIM_SCALE, 1.0f)
        .coerceIn(MIN_ANIM_SCALE, MAX_ANIM_SCALE)

    /** 把基准时长按当前倍率换算成实际时长；留 60ms 下限，避免倍率拉到最低时动画糊成一帧。 */
    private fun animMs(base: Long): Long = (base * animScale()).toLong().coerceAtLeast(60L)

    private val REVEAL_MS get() = animMs(780L)
    private val SLIDE_MS get() = animMs(400L)

    /**
     * 交错进入的起始时刻：揭示动画的**覆盖率过 85%** 之后才开始逐项淡入。
     *
     * 揭示用的是 DecelerateInterpolator(1.6)，半径占比 f(t) = 1-(1-t)^3.2；
     * 圆面积覆盖率 ≈ (r/R)²，要求 ≥0.85 → r/R ≥ 0.922 → 解出 t ≈ 0.549，
     * 取 55% 的时长。
     */
    private val STAGGER_START_MS get() = REVEAL_MS * 55 / 100

    /** 交错进入的总时长上限：项数多时压缩每项间隔，避免整页要等一秒多才出现。 */
    private val STAGGER_BUDGET_MS get() = animMs(1000L)

    /** 单页参与交错渐显的最大项数。放宽收集范围后，16 项容易在长页面上被截断。 */
    private val STAGGER_MAX_ITEMS = 28

    /**
     * 左右滑动切页的防抖窗口（一次滑动手势只触发一次切换）。
     * ⚠️ 底栏**点击**不再用它 —— 连点要能打断正在播的转场。
     */
    private val SWIPE_DEBOUNCE_MS get() = animMs(460L)

    /** 当前正在播放的揭示动画；切换时先 cancel，避免并发导致闪退。 */
    private var revealAnimator: android.animation.Animator? = null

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
    private class RevealSnapshot(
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

    private var activeReveal: RevealSnapshot? = null

    /** 平移转场里正在动的两页（滑出的 [out] / 滑入的 [inn]）与滑出终点，打断时要把它们快速走完。 */
    private class SlideSnapshot(val out: View, val inn: View, val outEndX: Float)

    private var activeSlide: SlideSnapshot? = null

    /**
     * 被打断的转场「收尾」用的时长。
     *
     * 原来 140ms：短到几乎看不见过程，一帧一晃就完了，观感是「硬切」而不是「收住」。
     * 打断要读得出来是**一次有方向的收尾**，得给足一个能看清的弧线；
     * 同时又要明显短于正常转场（SLIDE_MS），否则新页面会等它，手感变粘。
     * 取 220ms：约为正常平移的 55%，配合 DecelerateInterpolator 是一条干净的减速尾巴。
     */
    private val RUSH_MS get() = animMs(220L)

    /** 容器里最上面那层 = 当前正在显示（或正在揭示）的页面。 */
    private fun topPage(): View? =
        if (pageContainer.childCount > 0) pageContainer.getChildAt(pageContainer.childCount - 1) else null

    /**
     * 上一次「开启页面」时用的揭示圆心（**屏幕坐标**）。
     *
     * 需求「关闭动画是反向的开启动画」：关闭时必须沿原路收回**同一个**圆心，
     * 所以开启时把圆心记下来，关闭时复用。存屏幕坐标而不是 View 引用 ——
     * 开启时的那个按钮（首页网格/抽屉里的）在关闭时可能已经不可见或位置变了。
     */
    private var lastRevealCenter: android.graphics.PointF? = null

    /** 取 [anchor] 中心点的屏幕坐标；拿不到时退回 [view] 自身中心。 */
    private fun screenCenterOf(view: View, anchor: View?): android.graphics.PointF {
        return try {
            val a = anchor ?: findViewById<View>(R.id.menuButton)
            if (a != null) {
                val loc = IntArray(2); a.getLocationOnScreen(loc)
                android.graphics.PointF(loc[0] + a.width / 2f, loc[1] + a.height / 2f)
            } else {
                val vLoc = IntArray(2); view.getLocationOnScreen(vLoc)
                android.graphics.PointF(vLoc[0] + view.width / 2f, vLoc[1] + view.height / 2f)
            }
        } catch (_: Exception) {
            android.graphics.PointF(view.width / 2f, view.height / 2f)
        }
    }

    /** 屏幕坐标圆心 → [view] 局部坐标，并 clamp 进 view 范围内。 */
    private fun localCenterOf(view: View, screen: android.graphics.PointF?): android.graphics.PointF {
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        val fallback = android.graphics.PointF(w / 2f, h / 2f)
        if (w <= 0f || h <= 0f || screen == null) return fallback
        return try {
            val vLoc = IntArray(2); view.getLocationOnScreen(vLoc)
            android.graphics.PointF(
                (screen.x - vLoc[0]).coerceIn(0f, w),
                (screen.y - vLoc[1]).coerceIn(0f, h)
            )
        } catch (_: Exception) {
            fallback
        }
    }

    /**
     * 给正在揭示的页面盖一层「比当前背景更深」的底色，做出层次感。
     *
     * 盖在页面自己的顶层（而不是整个 window），所以它会**跟着圆形裁切一起被裁** ——
     * 视觉上就是「扩散出来的那个圈比背景深」。揭示结束后由 [fadeOutRevealScrim] 淡出，
     * 颜色回到当前主题背景。
     */
    private fun addRevealScrim(page: View): View? {
        try {
            // ⚠️ 绝不往页面里 addView。
            //
            // 页面根视图有两种：LayoutInflater 出来的 FrameLayout / ScrollView（远程控制、设置、
            // 电源管理等），以及 Kotlin 动态建的**垂直 LinearLayout**（剪贴板、首页、文件传输等）。
            // 往垂直 LinearLayout 的 index 0 插一个 MATCH_PARENT 子 View，会把原有内容整个
            // 往下挤走并触发重新布局，正在跑的 circularReveal 被打断 —— 表现就是
            // 「除了那几个 FrameLayout 根的页面，其它界面进入的动画都没了」。
            //
            // 正确做法：临时把**页面自己的背景**换成更深的一层。圆形揭示裁的就是整个页面
            // （含背景），所以圈内先显示深色底，组件再逐项淡入，动画完成后淡回原背景。
            val original = page.background
            page.setTag(R.id.ph_reveal_scrim, original)
            page.background = android.graphics.drawable.ColorDrawable(revealScrimColor())
            return page
        } catch (_: Exception) {
            return null
        }
    }

    /**
     * 揭示深色底的颜色。
     *
     * ⚠️ 原来是 0xC0（75% 不透明）的深色。问题：淡出动画是在**整页组件全部淡入之后**
     * 才开始的，而组件淡入期间页面底色就是这层深色 —— 于是「扩散动画播完」到
     * 「scrim 开始淡出」之间有 0.几秒整页纯黑（用户报的「动画扩散完后会有 0.几秒的纯黑时刻」）。
     *
     * 现在把 scrim 压到很淡（0x38 ≈ 22%）：仍能看出「扩散出来的圈比背景略深」的层次，
     * 但不会盖到「一片黑」，而且那 0.几秒的观感也几乎看不出来。
     */
    private fun revealScrimColor(): Int =
        (resolveAttrColor(android.R.attr.colorBackground) and 0x00FFFFFF) or (0x38 shl 24)

    /** 揭示完成后把深色底淡回原背景。 */
    private fun fadeOutRevealScrim(scrim: View?) {
        val page = scrim ?: return
        try {
            val original = page.getTag(R.id.ph_reveal_scrim) as? android.graphics.drawable.Drawable
            page.setTag(R.id.ph_reveal_scrim, null)
            if (original == null) return
            val dark = android.graphics.drawable.ColorDrawable(revealScrimColor())
            val td = android.graphics.drawable.TransitionDrawable(arrayOf(dark, original))
            td.isCrossFadeEnabled = true
            page.background = td
            td.startTransition(animMs(220L).toInt())
            // TransitionDrawable 播完后把背景还原成原始 drawable，
            // 否则后续主题/背景刷新会以为页面背景还是这个过渡层。
            page.postDelayed({
                try { if (page.background === td) page.background = original } catch (_: Exception) {}
            }, animMs(260L))
        } catch (_: Exception) {
            try {
                val original = page.getTag(R.id.ph_reveal_scrim) as? android.graphics.drawable.Drawable
                page.setTag(R.id.ph_reveal_scrim, null)
                page.background = original
            } catch (_: Exception) {}
        }
    }

    /**
     * 圆形揭示：以 [c] 为圆心，把 [view] 的裁切半径从 [from] 平滑扩/缩到 [to]。
     * 只裁切目标 view 自身，底层页面既不位移也不缩放。
     */
    private fun revealCircle(
        view: View,
        c: android.graphics.PointF,
        from: Float,
        to: Float,
        onEnd: () -> Unit
    ) {
        // 用官方 ViewAnimationUtils.createCircularReveal。
        // 原来自绘的 ViewOutlineProvider.setOval + clipToOutline 在 Android 上
        // 圆形边缘**不做抗锯齿**，放大后就是明显的锯齿/撕裂感。
        // 官方 API 内部走 Canvas.clipPath，边缘平滑，且由系统合成器推进。
        val cx = c.x.toInt()
        val cy = c.y.toInt()
        val anim = android.view.ViewAnimationUtils.createCircularReveal(
            view, cx, cy, from.coerceAtLeast(0f), to.coerceAtLeast(0f)
        )
        revealAnimator = anim
        val duration = REVEAL_MS
        anim.duration = duration
        anim.interpolator = android.view.animation.DecelerateInterpolator(1.6f)
        // 记下这次揭示的「进度快照」：官方 Animator 读不到当前半径，
        // 打断时靠它反推（见 interruptOngoingTransition）。
        activeReveal = RevealSnapshot(from, to, duration, System.currentTimeMillis())
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: android.animation.Animator) {
                if (revealAnimator === a) {
                    revealAnimator = null
                    activeReveal = null
                }
                onEnd()
            }
        })
        anim.start()
    }

    /**
     * 打断上一次还没播完的转场，返回「圆形揭示此刻的半径」（没有在揭示则 null）。
     *
     * 做法**不是**「cancel 掉让它硬跳」，而是把正在揭示的那一层摘掉 ——
     * 紧接着新页面会以**同样的半径、同样的圆心**开始扩散，它的初始圆圈正好
     * 完全盖住被摘掉那层的可见区域，所以接缝看不出来（见 [switchTab] 里的 resumeRadius）。
     *
     * 平移转场则相反：把还在动的两页各自「快速走完」（ViewPropertyAnimator 从当前值
     * 继续，所以是连续加速、不是跳变），新页面紧接着从屏幕外推进来盖住它们。
     *
     * @param keepInterrupted 接下来走**平移**时传 true：被中断的揭示层留在原地自己播完
     *        （新页面从屏幕外滑进来盖住它，两层同时在动也读得通）。
     *        走**圆形揭示**时必须传 false —— 新页面以同样的半径、同样的圆心扩散，
     *        两者速度不同，留着的话旧层会从新圆圈边缘露出来。
     * @param target 本次要切过去的页面：它可能正好是被中断的那一层，别误伤。
     */
    private fun interruptOngoingTransition(keepInterrupted: Boolean, target: View?): Float? {
        val snapshot = activeReveal
        val radius = snapshot?.radiusAt(System.currentTimeMillis())
        if (snapshot != null) {
            // 先解引用再处理：cancel 会触发 onAnimationEnd，那里会去动这两个字段。
            activeReveal = null
            if (!keepInterrupted) {
                revealAnimator?.cancel()
                revealAnimator = null
                if (pageContainer.childCount > 1) {
                    // 摘掉最上面那层（= 正在揭示的页）。底下那层留着 —— 它还要露在新圆圈之外。
                    val top = pageContainer.getChildAt(pageContainer.childCount - 1)
                    if (top !== target) pageContainer.removeViewAt(pageContainer.childCount - 1)
                }
            }
            // keepInterrupted = true 时**什么都不做**：让那一层按原速把圈扩散完，
            // 这是连续的，比 cancel 掉「啪」地全显自然得多；它的收尾回调会自己清理。
        }
        activeSlide?.let { st ->
            activeSlide = null
            // ⚠️ 打断的质量全在这几行，别随手改：
            //
            // 原来是这样（劣质感的来源）：
            //   st.inn.animate().cancel(); st.out.animate().cancel()
            //   st.inn.animate().translationX(0f).setDuration(RUSH_MS)...
            // 两个问题：
            //   1) `ViewPropertyAnimator.cancel()` 会把**部分属性直接跳到终值**
            //      （不是停在半路）。cancel 完立刻又 .animate() 一条新动画，
            //      起点已经不是用户看到的那个位置了 —— 画面会「啪」地跳一下。
            //      这是「打断动画太劣质」的主要来源。
            //   2) 收尾只给 RUSH_MS 且**没设插值器**（默认线性），
            //      连匀减速都没有，收得又急又硬。
            //
            // 现在：不 cancel 旧动画，而是**用新目标覆盖同一批属性**。
            //   `ViewPropertyAnimator` 对同一个 View 再次 animate() 会从
            //   「当前实际值」继续（旧的自动作废），起点连续、不跳变；
            //   配上减速曲线，读起来是「被打断后顺势收住」，而不是硬切。
            val rushCurve = android.view.animation.DecelerateInterpolator(1.8f)
            st.inn.animate()
                .translationX(0f)
                .setDuration(RUSH_MS)
                .setInterpolator(rushCurve)
                .withEndAction {
                    if (st.out !== target && st.out.parent === pageContainer) pageContainer.removeView(st.out)
                }
                .start()
            // ⚠️ 若「滑出页」正好是这次要切过去的目标，就别再把它滑走 ——
            //    它马上会被新转场重新装进容器并滑入，两个动画会互相打架。
            // ⚠️ alpha 保持 1f、**不要淡出**：半透明会把压在下面的缓存页透出来
            //    （用户报过「渐隐时背景出现一个网页」）。这处之前漏改，还是 0.72f。
            if (st.out !== target) {
                st.out.animate()
                    .translationX(st.outEndX)
                    .alpha(1f)
                    .setDuration(RUSH_MS)
                    .setInterpolator(rushCurve)
                    .start()
            }
        }
        return radius
    }

    /**
     * 菜单项等「按每项 4 帧交错淡入」。
     *
     * ⚠️ **必须在首帧绘制之前调用**（放在 doOnPreDraw 里）。
     * 上一轮这个函数被删掉，就是因为调用时机不对 —— 页面先正常画了一帧、
     * 再把 alpha 置 0 淡入，等于「内容先出现 → 被抹掉 → 再淡入」，
     * 看起来就是一闪一闪。在 doOnPreDraw 里置 0，这些 item 从没被画出来过，就不会闪。
     *
     * @param startDelayMs 整体起始延迟：等揭示动画的覆盖率过 85% 再开始交错
     */
    /**
     * 没有旧页面的切页（首次显示 / 缓存重建）：直接把新页面装上，并让它逐项渐显。
     *
     * 之前这几个分支只有 removeAllViews + addView，组件是硬出现的 ——
     * 应用启动进首页、以及任何走「无旧页」路径的切换，都会看着「没有渐显」。
     * 统一收敛到这里，保证「所有界面」进入时的观感一致。
     */
    private fun showNewPageWithStagger(newView: View) {
        pageContainer.removeAllViews()
        pageContainer.addView(newView)
        newView.doOnPreDraw { staggerChildrenIn(newView, 0L) }
    }

    private fun staggerChildrenIn(root: View, startDelayMs: Long): Long {
        val items = ArrayList<View>()
        collectStaggerItems(root, items, 0)
        // 收集阶段放行了 INVISIBLE 的项（为了让「进页面时还没开、之后才开」的预览区
        // 也能参与交错），但**现在必须滤掉**它们：给一个当前不可见的视图设 alpha=0，
        // 等它之后变成可见时会停在这个 0 上 —— 那就是「组件直接不见了」。
        // ⚠️ 必须用 mutableListOf：ArrayList.filter() 返回的是只读 List，
        // 下面要原地 sortBy（按屏幕 y 排序）—— 只读 List 上没有那个重载。
        val visibleItems = items.filterTo(mutableListOf()) { it.visibility == View.VISIBLE }
        android.util.Log.i("PHStagger", "stagger root=${root.javaClass.simpleName} items=${visibleItems.size} scale=${animScale()}")
        if (visibleItems.isEmpty()) return 0L
        // 需求：严格**从上到下**渐显。collectStaggerItems 是深度优先遍历，
        // 得到的顺序取决于视图树结构，跟屏幕上的上下位置并不一致；
        // 这里按每项的屏幕 y 坐标排序，保证视觉顺序真的是自顶向下。
        val loc = IntArray(2)
        visibleItems.sortBy { v ->
            try { v.getLocationOnScreen(loc); loc[1] } catch (_: Exception) { 0 }
        }
        // 每项 4 帧（64ms）；但整页项数多时按比例压缩，保证交错总时长不超过
        // STAGGER_BUDGET_MS —— 否则 16 项就是 1 秒多，整页要等很久才出现。
        val perItemMs = minOf(animMs(4L * 16L), (STAGGER_BUDGET_MS / visibleItems.size).coerceAtLeast(1L))
        val fadeMs = animMs(220L)
        for ((i, k) in visibleItems.withIndex()) {
            // 先 cancel 掉可能残留的旧动画：页面是缓存的（pageCache），上次离开时若动画没播完，
            // 这里直接 start 会和旧动画打架，alpha 停在中间值上。
            k.animate().cancel()
            k.alpha = 0f
            k.animate().alpha(1f)
                .setStartDelay(startDelayMs + i * perItemMs)
                .setDuration(fadeMs)
                .withEndAction {
                    // 兜底：无论正常结束还是被 cancel，都保证这一项最终可见，
                    // 不会因为中途被打断而永久停在 alpha=0（那就是「组件直接不见了」）。
                    k.alpha = 1f
                }
                .start()
        }
        // 返回整页渐显的结束时刻：深色底要等到这时才开始淡出，
        // 否则「背景已经变回当前色、后面的组件还在淡入」，看着同样是颜色对不上。
        return startDelayMs + (items.size - 1).coerceAtLeast(0) * perItemMs + fadeMs
    }

    /**
     * 收集需要交错进入的组件。
     *
     * 之前只收 **isClickable** 的东西，结果页面里大量纯展示组件（标题、说明文字、
     * 图标、卡片里的数值、开关、进度条）根本不参与渐显 —— 只有按钮在动，其它直接出现。
     * 现在放宽成三类都收：
     *   1. 可点击的容器 / 控件 —— 整体算一项，不再往里钻（图标+文字一起淡入，不重复）；
     *   2. 有内容的可视叶子 —— 非空 TextView、ImageView、ProgressBar、SeekBar 等；
     *   3. 其余容器继续下钻，直到找出上面的两类。
     *
     * 列表（AdapterView）的行会被复用，整个跳过；不可见的直接跳过。
     * 上限 [STAGGER_MAX_ITEMS] 项，超出部分（按屏幕 y 排序取前 N）不参与，避免整页拖太久。
     */
    private fun collectStaggerItems(v: View, out: MutableList<View>, depth: Int) {
        if (out.size >= STAGGER_MAX_ITEMS || depth > 8) return
        // ⚠️ INVISIBLE（View.INVISIBLE）要照收，只有 GONE 才跳过。
        //
        // 投屏页的画面区 mirrorFrame 在 XML 里就是 `visibility="gone"`，而且**一直保持 GONE**：
        // 需求（用户 2026-10-11）是「预览去掉、只留全屏按钮」，所以它只在点全屏时由
        // enterMirrorFullscreen 临时打开。collectStaggerItems 在页面进入那一刻跑，
        // 那时它必然是 GONE —— 直接跳过是对的（它不属于页面的开场渐显内容）。
        //
        // 下面保留「GONE 才 return」这条规则：INVISIBLE 的项照收，
        // 避免把「进入时 INVISIBLE、随后转 VISIBLE」的块漏掉导致它硬出现。
        if (v.visibility == View.GONE) return
        if (v is android.widget.AdapterView<*>) {
            if (depth > 0) out.add(v)
            return
        }
        if (v is ViewGroup) {
            // 块组件（卡片容器）整体算一项：这一条是「所有块组件渐显不对」的根因。
            //
            // 页面里的大块容器（bg_card 卡片、投屏/摄像头的预览区、各种圆角盒子）
            // 既不可点击、又有一堆子 View，于是旧逻辑一路下钻，把卡片拆成
            // 「标题 / 说明 / 输入框 / 每个按钮」各自淡入 —— 卡片本身的底色和圆角
            // 瞬间就出现了，内容却在慢慢浮现，看着就是「块组件没渐显 / 显示不对」。
            //
            // 现在：**带背景的容器**（@drawable/bg_card、roundedBg 生成的 GradientDrawable、
            // 纯色背景的预览区）一律整体算一项，alpha 会连带整棵子树，一块一块往下走。
            if (depth > 0 && v.isClickable) {
                out.add(v)
                return
            }
            if (depth > 0 && v.hasBlockBackground()) {
                out.add(v)
                return
            }
            // 预览区（SurfaceView / TextureView / CameraX PreviewView）没有可淡入的内容，
            // 但它是页面最重要的可视块，不参与就会硬出现 → 也整体算一项。
            if (depth > 0 && v.isPreviewSurface()) {
                out.add(v)
                return
            }
            for (i in 0 until v.childCount) collectStaggerItems(v.getChildAt(i), out, depth + 1)
        } else if (depth > 0 && isStaggerLeaf(v)) {
            out.add(v)
        }
    }

    /**
     * 是否是「块组件」—— 带背景的容器。
     *
     * 只认真的有形状的那种：shape/gradient/纯色 drawable、以及带 card 语义的
     * MaterialCardView / CardView。列表项背景、ripple 这类不认（它们多半可点击，
     * 已由 isClickable 分支收走），否则会把每一行都收成一项、页面上百项全在动。
     */
    private fun View.hasBlockBackground(): Boolean {
        if (this is androidx.cardview.widget.CardView) return true
        if (this is com.google.android.material.card.MaterialCardView) return true
        val bg = background ?: return false
        if (bg is android.graphics.drawable.ColorDrawable) return true
        if (bg is android.graphics.drawable.GradientDrawable) {
            // 透明/全透明的 shape 不算块（否则空容器也会被收，白占一项名额）
            return bg.alpha >= 64
        }
        if (bg is android.graphics.drawable.LayerDrawable) {
            // 卡片常见写法是 layer-list（底色 + 描边/圆角层），任一层不透明即算
            return (0 until bg.numberOfLayers).any { bg.getDrawable(it)?.alpha ?: 0 >= 64 }
        }
        return false
    }

    /** 画面预览类容器：内容是一块 Surface/Texture，本身无从逐项淡入，整体算一项。 */
    private fun View.isPreviewSurface(): Boolean = when (this) {
        is android.view.SurfaceView -> true
        is android.view.TextureView -> true
        is androidx.camera.view.PreviewView -> true
        is android.opengl.GLSurfaceView -> true
        else -> false
    }

    /** 不可点击、但视觉上有内容的叶子控件 —— 这些同样该参与渐显。 */
    private fun isStaggerLeaf(v: View): Boolean {
        return when (v) {
            // Button 也是 TextView，所以有文字的按钮会走到这里（可点击的已在上面被整体收走）。
            // ⚠️ 不能只认「有文字」：设置页的**主题色备选色块**（btnAccent0…7）就是没有文字的
            // Button，只有底色。以前它们被判定成「无内容」直接跳过 → 切换页面时那排色块
            // 硬出现、旁边其它按钮在渐显，看着就是色块那一块「渐显不对」。
            is android.widget.Button -> true
            is android.widget.TextView -> !v.text.isNullOrEmpty() || v is android.widget.EditText
            is android.widget.ImageView -> v.drawable != null
            is android.widget.ProgressBar -> true
            is android.widget.SeekBar -> true
            is android.widget.Switch -> true
            else -> false
        }
    }

    /** 解析主题属性色（用于动态创建的 View 跟随主题） */
    private fun resolveAttrColor(attr: Int): Int {
        val out = android.util.TypedValue()
        return if (theme.resolveAttribute(attr, out, true)) {
            if (out.resourceId != 0) androidx.core.content.ContextCompat.getColor(this, out.resourceId) else out.data
        } else 0xFFE2E2E9.toInt()
    }

    /** dp 转 px */
    private fun dpToPx(v: Float): Float = v * resources.displayMetrics.density

    /** dp 转 px（Int） */
    private fun dp(v: Int): Int = dpToPx(v.toFloat()).toInt()

    /**
     * 功能图标 → 简约线性矢量图标（按 tabIndex 匹配，避免依赖中文名）。
     * 全部为 24dp 线性描边风格，统一观感，替换原来的颜文字/彩色 emoji。
     */
    private fun funcIconRes(f: FuncInfo): Int = when (f.tabIndex) {
        0 -> R.drawable.ic_ph_home
        1 -> R.drawable.ic_ph_transfer
        4 -> R.drawable.ic_ph_clipboard
        -1 -> R.drawable.ic_ph_text
        2 -> R.drawable.ic_ph_remote
        8 -> R.drawable.ic_ph_cast
        9 -> R.drawable.ic_ph_camera
        10 -> R.drawable.ic_ph_bell
        6 -> R.drawable.ic_ph_map
        11 -> R.drawable.ic_ph_folder
        14 -> R.drawable.ic_ph_power
        15 -> R.drawable.ic_ph_web
        16 -> R.drawable.ic_ph_settings
        18 -> R.drawable.ic_ph_tools
        else -> R.drawable.ic_ph_home
    }

    /** 生成统一风格的线性图标 ImageView（着色为 [color]，尺寸 [sizeDp]） */
    private fun makeFuncIcon(f: FuncInfo, sizeDp: Int, color: Int): android.widget.ImageView {
        return android.widget.ImageView(this).apply {
            setImageResource(funcIconRes(f))
            setColorFilter(color)
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
    }

    /** 首页：连接状态 + CPU/内存 + 最近操作 + 所有功能大图标网格 */
    private fun getHomeView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        // ===== 连接状态框 =====
        val statusBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            roundedBg(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val connLabel = TextView(this).apply {
            text = "电脑状态"
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        val connStatusHome = TextView(this).apply {
            id = R.id.connStatusHome
            text = "未连接"
            setTextColor(0xFFF2B8B5.toInt())
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val channelHome = TextView(this).apply {
            id = R.id.channelHome
            text = "通道: 无"
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
        }
        statusBox.addView(connLabel)
        statusBox.addView(connStatusHome)
        statusBox.addView(channelHome)

        // 电脑状态指标行：连接延迟 / 手机内存（M3 风格小卡片）
        val statRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        fun statTile(value: String, label: String, color: Int, id: Int): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                addView(TextView(this@MainActivity).apply {
                    this.id = id
                    text = value
                    textSize = 20f
                    setTextColor(color)
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                })
                addView(TextView(this@MainActivity).apply {
                    text = label
                    textSize = 11f
                    setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, 0)
                })
            }
        }
        // 需求：停止获取手机运行内存，主页「电脑状态」不再展示手机内存；
        // 电脑端 CPU / 内存 / 上传 / 下载 由 setupFlows() 里的 pcStatus 流填充到下面这行 4 个指标。
        statRow.addView(statTile("--", "电脑CPU", 0xFFA9C7FF.toInt(), R.id.pcCpuText),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statRow.addView(statTile("--", "电脑内存", 0xFF7BD88F.toInt(), R.id.pcMemText),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statRow.addView(statTile("--", "上传", 0xFFFB923C.toInt(), R.id.pcUpText),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statRow.addView(statTile("--", "下载", 0xFF22D3EE.toInt(), R.id.pcDownText),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusBox.addView(statRow)
        // 初始化为当前连接状态/通道
        initHomeStatus(connStatusHome, channelHome)
        root.addView(statusBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })
        // ⚠️ 四宫格用**当前已知的** pcStatus 立即填一遍，不要留 "--" 等下一次推送。
        // 主页视图在连接状态变化时会被 pageCache.remove(0) 丢弃并重建，重建后若只靠
        // pcStatus 流来填，从别的页面切回主页会先闪一段 "--"（用户看到的
        // 「电脑的信息显示会一会的消失」）。这里直接读 StateFlow 的当前值垫上，
        // 视图一建出来就是完整数据。
        // ⚠️ 必须在 `root.addView(statusBox)` **之后**调用：findViewById 只能命中
        //    已经挂进 root 这棵树里的控件，放在 addView 之前会全部返回 null、白垫一次。
        seedHomePcStats(root)

        

        // ===== 最近操作（最多 6 个，按使用次数/时间排序）=====
        val recentLabel = TextView(this).apply {
            text = "最近操作"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(recentLabel)
        val recentFuncs = getRecentFunctions(3)   // 需求：最近操作只保留 3 个
        if (recentFuncs.isEmpty()) {
            val empty = TextView(this).apply {
                text = "暂无最近操作，点击下方功能开始使用"
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
                textSize = 12f
                setPadding(0, 0, 0, dp(12))
            }
            root.addView(empty)
        } else {
                        // 3 列等宽网格（替代原先横向滚动的一排小方块）
            var recentRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            var inRow = 0
            for (func in recentFuncs) {
                val btn = buildFuncButton(func, small = true)
                btn.setOnClickListener { onFuncClicked(func, btn) }
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                lp.setMargins(dp(4), 0, dp(4), dp(8))
                recentRow.addView(btn, lp)
                inRow++
                if (inRow == 3) {
                    root.addView(recentRow, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    recentRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    inRow = 0
                }
            }
            if (inRow > 0) {
                root.addView(recentRow, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }

        // 全部功能网格（底部栏只放首页/设置，其余功能在此进入）
        if (true) {
        val allLabel = TextView(this).apply {
            text = "所有功能"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(allLabel)

        var row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        var count = 0
        for (func in allFuncList) {
            val btn = buildFuncButton(func, small = false)
            btn.setOnClickListener { onFuncClicked(func, btn) }
            row.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            count++
            if (count % 3 == 0) {
                root.addView(row, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) })
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            }
        }
        if (count % 3 != 0) {
            root.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) })
        }

        }

        // 用 ScrollView 包裹，避免内容超出屏幕
        return ScrollView(this).apply { addView(root) }
    }

    /** 初始化首页连接状态/通道显示（避免 flow 未触发时显示默认值） */
    /** 构建左侧抽屉菜单：遍历全部功能，生成 M3 风格条目（图标 + 文案） */
    private fun buildDrawerMenu() {
        val box = findViewById<LinearLayout>(R.id.drawerItems) ?: return
        box.removeAllViews()
        for (func in allFuncList) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                isClickable = true
                isFocusable = true
                val out = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
                background = androidx.core.content.ContextCompat.getDrawable(this@MainActivity, out.resourceId)
            }
            val icon = makeFuncIcon(func, 22, resolveAttrColor(android.R.attr.textColorPrimary))
            val label = TextView(this).apply {
                text = func.name
                setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                textSize = 16f
                setPadding(dp(16), 0, 0, 0)
            }
            item.addView(icon)
            item.addView(label)
            item.setOnClickListener {
                drawerLayout.closeDrawers()
                onFuncClicked(func, item)
            }
            box.addView(item, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    // ============================== 底部导航栏 ==============================

    /**
     * 底栏专用的「回首页」入口。
     * 全局规则要求菜单 / 导航项里不出现「首页」文字，而底栏单元格只绘制图标、不绘制文字，
     * 所以这里单独建一个 FuncInfo，不放进 allFuncList（抽屉菜单与首页网格都不会出现它）。
     */
    private val homeFunc = FuncInfo("首页", "", 0)

    /**
     * 底栏「工具」入口（tabIndex = 18）。
     * 和 homeFunc 一样单独建一个 FuncInfo，不放进 allFuncList —— 抽屉菜单与首页网格都不会出现它。
     * ⚠️ 当前只是**占位**：页面内容待定，先保证点击不崩、底栏高亮能正常同步。
     */
    private val toolsFunc = FuncInfo("工具", "🛠️", 18)

    /** 底部栏放的高频入口（按 tabIndex 挑选；其余功能仍可从首页网格/抽屉进入） */
    private val bottomBarFuncs: List<FuncInfo> by lazy {
        listOf(homeFunc, toolsFunc) + allFuncList.filter { it.tabIndex == 16 }
    }
    private var bottomSelected = 0

    /**
     * 构建底部导航栏：
     * - 选中项展开显示文字标签，其余项只保留图标；
     * - 半透明圆角背景块滑动到选中位置。
     */
    private fun buildBottomBar() {
        val bar = findViewById<FrameLayout>(R.id.bottomBar) ?: return
        val items = findViewById<LinearLayout>(R.id.bottomItems) ?: return
        val indicator = findViewById<View>(R.id.bottomIndicator) ?: return
        bar.visibility = View.VISIBLE
        items.removeAllViews()

        // 选中焦点 = M3 的 active indicator：横向胶囊（圆角 = 高度一半）。
        // 底色 = 强调色的 40% 叠底 + 同色 1dp 描边：
        //  · 20%（0x33）在深色底上几乎看不见，用户报的「颜色不对」就是这个；
        //  · 实心满饱和又太抢眼、把胶囊底下的东西整片糊掉；
        //  · 加描边后胶囊边界清楚，深色/浅色主题下都立得住。
        indicator.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor((AppBackground.accent and 0x00FFFFFF) or (0x40 shl 24))
            setStroke(
                dp(1).coerceAtLeast(1),
                (AppBackground.accent and 0x00FFFFFF) or (0x59 shl 24)
            )
        }

        for ((i, func) in bottomBarFuncs.withIndex()) {
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = true
                // 用户 2026-10-12：「底部栏缩小一些」。竖向内边距 14→8dp（原本 14dp×2 把
                // 整条底栏撑得很高），图标 26→23。横向保持 8dp 以免点击区太窄。
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            val icon = makeFuncIcon(func, 23, resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            cell.addView(icon)
            cell.setOnClickListener {
                // ⚠️ 这里**不再防抖吞点击**：连点要能打断正在播的转场
                // （见 interruptOngoingTransition）。转场本身已经可接管，
                // 不需要再靠「忽略后一次点击」来规避并发 add/remove。
                lastBottomSwitchAt = System.currentTimeMillis()
                selectBottomItem(i)
                // 底部栏切换一律用平移动画，不要圆形揭示
                onFuncClicked(func, cell, slide = true)
            }
            items.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        // 默认焦点修复：按当前 tab 选中对应底栏项，而不是永远选第 0 项。
        // 这样从设置/文件传输返回首页时，底栏高亮与页面内容始终一致。
        val defaultIndex = bottomBarFuncs.indexOfFirst { it.tabIndex == currentTab }.let { if (it >= 0) it else 0 }
        bottomSelected = defaultIndex
        bar.post { selectBottomItem(defaultIndex, animate = false) }
    }

    /** 底部栏防抖时间戳：快速连点保护，避免并发切页闪退 */
    private var lastBottomSwitchAt = 0L

    /** 更新底部栏选中态：图标着色 + 标签展开 + 指示块滑动 */
    private fun selectBottomItem(index: Int, animate: Boolean = true) {
        val bar = findViewById<FrameLayout>(R.id.bottomBar) ?: return
        val items = findViewById<LinearLayout>(R.id.bottomItems) ?: return
        val indicator = findViewById<View>(R.id.bottomIndicator) ?: return
        if (index < 0 || index >= items.childCount) return

        val target = items.getChildAt(index)
        // 布局还没量完就定位，会算出 left = 0（被 coerceAtLeast 夹住）——
        // 焦点于是飘到最左边，跟当前页完全对不上。等下一帧量好了再摆。
        if (target.width <= 0 || bar.height <= 0) {
            items.post { selectBottomItem(index, animate) }
            return
        }

        bottomSelected = index
        for (i in 0 until items.childCount) {
            val cell = items.getChildAt(i) as? LinearLayout ?: continue
            val selected = i == index
            (cell.getChildAt(0) as? android.widget.ImageView)?.setColorFilter(
                // 选中 = 亮强调色（压在 40% 同色胶囊上，层级清楚）；未选中 = onSurfaceVariant
                if (selected) AppBackground.accent
                else resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
        }

        // ⚠️ 与 activity_main.xml 里 bottomIndicator 的 56dp x 28dp 保持一致
        //（用户 2026-10-12 缩小底栏：64x32 → 56x28）。这里会覆盖 XML，改一处必须改两处。
        val w = dp(56)
        val h = dp(28)
        // ⚠️ 只有尺寸**真的变了**才写 layoutParams。
        // 每次点击都赋一遍（哪怕值没变）会触发一次 requestLayout：布局在动画途中重跑，
        // 胶囊会被按新的 left 重新摆一次，跟正在跑的 x/y 动画互相打架 ——
        // 表现就是「切换动画不对」（胶囊跳一下 / 走到一半被拽回去）。
        if (indicator.layoutParams.width != w || indicator.layoutParams.height != h) {
            indicator.layoutParams = indicator.layoutParams.apply {
                width = w
                height = h
            }
        }
        val left = (target.left + (target.width - w) / 2).coerceAtLeast(0).toFloat()
        // y 也要算。只设 x 的话 indicator 会一直贴在栏底，和居中的图标错位。
        val top = ((bar.height - h) / 2).coerceAtLeast(0).toFloat()

        // ⚠️ 先取消上一次没播完的滑动，避免快速连点时两个动画同时改 x/y 打架。
        //    取消后 x/y 会停在半路，所以下面一律从**当前实际位置**起跑，不要从理论位置重置。
        indicator.animate().cancel()

        if (!animate) {
            indicator.x = left
            indicator.y = top
            return
        }

        // 平滑减速到位，不再回弹（用户反馈「去掉弹跳」）：x/y 都用同一条 M3 emphasized 曲线，
        // 时长也统一 —— 胶囊走一条直线弧线过去，横向不再冲过头再弹回来。
        val curve = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
        // ⚠️ x/y 必须放进**同一个** AnimatorSet 一起跑。
        // 原来起两个独立的 ObjectAnimator：各自的 start 时刻差一帧、且被 cancel 时
        // 只掐断其中一个的话，另一个会把胶囊斜着拽走。合到一起才是「一条直线平移」。
        android.animation.AnimatorSet().apply {
            playTogether(
                android.animation.ObjectAnimator.ofFloat(indicator, "x", indicator.x, left),
                android.animation.ObjectAnimator.ofFloat(indicator, "y", indicator.y, top)
            )
            duration = 320L
            interpolator = curve
            start()
        }
    }

    /** 初始化首页连接状态/通道显示（避免 flow 未触发时显示默认值） */
    private fun initHomeStatus(connStatusHome: TextView, channelHome: TextView) {
        val state = ConnectionManager.connectionState.value
        when (state) {
            ConnectionManager.ConnectionState.CONNECTED -> {
                connStatusHome.text = "已连接"
                connStatusHome.setTextColor(0xFF7BD88F.toInt())
            }
            ConnectionManager.ConnectionState.CONNECTING -> {
                connStatusHome.text = "连接中..."
                connStatusHome.setTextColor(0xFFFFB900.toInt())
            }
            else -> {
                connStatusHome.text = "未连接"
                connStatusHome.setTextColor(0xFFF2B8B5.toInt())
            }
        }
        val ch = ConnectionManager.currentChannel.value
        val chName = when (ch) {
            ConnectionManager.ChannelType.WIFI -> "WiFi 直连"
            ConnectionManager.ChannelType.ADB -> "adb通道"
            else -> "无"
        }
        channelHome.text = "通道: $chName"
    }

    /** 构建单个功能图标按钮（颜文字 + 文字，居中，>=80dp） */
    private fun buildFuncButton(func: FuncInfo, small: Boolean): View {
        val surface = resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(12), dp(8), dp(12))
            minimumHeight = dp(84)
            // ⚠️ 原来这里先 roundedBg() 又立刻 background = GradientDrawable{}，
            // 等于同一次构建里设了两遍背景（后者覆盖前者），很容易改成直角。
            // 现在只保留 roundedBg 这一处，圆角统一走它。
            roundedBg(surface, 20f)
        }
        val iconSize = if (small) 22f else 28f
        val textSize = if (small) 10f else 11f
        // 图标与文字颜色跟着当前背景自动反色（原来是硬编码纯白，浅色背景上会看不见）
        val fg = AppBackground.autoFg(AppBackground.effectiveBgColor(this))
        val icon = makeFuncIcon(func, if (small) 26 else 30, fg)
        val label = TextView(this).apply {
            text = func.name
            setTextColor(fg)
            this.textSize = textSize
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        container.addView(icon)
        container.addView(label)
        return container
    }

    /** 点击功能：记录使用次数 + 跳转对应 tab 或弹窗 */
    private fun onFuncClicked(func: FuncInfo, anchor: View? = null, slide: Boolean = false) {
        recordFunctionUse(func.name)
        // 清除首页缓存，下次返回时重新渲染最近操作
        pageCache.remove(0)
        if (func.tabIndex == -1) {
            // 文字互传 → 打开发送文字弹窗
            showSendTextDialog()
        } else {
            // 底栏切换的方向由「目标页在当前位置的前面还是后面」决定：
            // 往后（主页→设置）从右往左推，往前（设置→主页）从左往右推。
            // 原来恒传 forward=true，所以不管往哪边切都从右往左推。
            val forward = if (slide) func.tabIndex > currentTab else true
            switchTab(func.tabIndex, forward = forward, anchor = anchor, slide = slide)
        }
    }

    /** 记录功能使用次数和最后使用时间到 SharedPreferences */
    private fun recordFunctionUse(name: String) {
        val prefs = getSharedPreferences("phonehub_func_usage", Context.MODE_PRIVATE)
        val count = prefs.getInt("${name}_count", 0) + 1
        prefs.edit()
            .putInt("${name}_count", count)
            .putLong("${name}_time", System.currentTimeMillis())
            .apply()
    }

    /** 读取最近使用的功能（按次数降序，次数相同按时间降序，最多 max 个） */
    private fun getRecentFunctions(max: Int): List<FuncInfo> {
        val prefs = getSharedPreferences("phonehub_func_usage", Context.MODE_PRIVATE)
        return allFuncList.map { f ->
            Triple(f, prefs.getInt("${f.name}_count", 0), prefs.getLong("${f.name}_time", 0L))
        }.filter { it.second > 0 }
            .sortedWith(
                compareByDescending<Triple<FuncInfo, Int, Long>> { it.second }
                    .thenByDescending { it.third }
            )
            .take(max)
            .map { it.first }
    }

    // ============================== 文件传输 ==============================

    // 文件传输历史条目，持久化到 SharedPreferences。
    // 比早期版本多了：成功与否、本地路径、电脑侧路径（供「重新下载」）、缩略图文件名。
    private data class FileHistoryItem(
        val time: Long,
        val text: String,
        val direction: String,
        val success: Boolean = true,
        val localPath: String = "",
        val pcPath: String = "",
        val thumb: String = ""
    )
    private val fileHistory = mutableListOf<FileHistoryItem>()

    /** 从 SharedPreferences 加载文件传输历史（兼容早期的三字段格式） */
    private fun loadFileHistory() {
        fileHistory.clear()
        val prefs = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("file_transfer_history", "") ?: ""
        if (raw.isEmpty()) return
        for (line in raw.split("\n")) {
            if (line.isBlank()) continue
            val p = line.split("\t")
            val ts = p.getOrNull(0)?.toLongOrNull() ?: continue
            if (p.size >= 7) {
                // 新格式：time, direction, success, text, localPath, pcPath, thumb
                fileHistory.add(FileHistoryItem(
                    time = ts, text = p[3], direction = p[1], success = p[2] == "1",
                    localPath = p[4], pcPath = p[5], thumb = p[6]
                ))
            } else if (p.size >= 3) {
                // 旧格式：time, direction, text（当时没有成功/路径/缩略图，按成功处理）
                fileHistory.add(FileHistoryItem(ts, p[2], p[1]))
            }
        }
    }

    /** 保存文件传输历史到 SharedPreferences（字段里的制表符/换行会破坏格式，先替换掉） */
    private fun saveFileHistory() {
        fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ')
        val prefs = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        val raw = fileHistory.joinToString("\n") {
            listOf(
                it.time.toString(), clean(it.direction), if (it.success) "1" else "0",
                clean(it.text), clean(it.localPath), clean(it.pcPath), clean(it.thumb)
            ).joinToString("\t")
        }
        prefs.edit().putString("file_transfer_history", raw).apply()
    }

    /**
     * 给图片生成一张小缩略图，存在 cacheDir/file_thumbs 下，返回文件名。
     *
     * 支持两种来源：本地文件路径、以及系统 Download 的 content:// Uri
     * （接收完成的文件会被发布到系统 Download，本地暂存副本已删，所以必须支持 Uri）。
     * 非图片、或生成失败返回空串（列表里就只显示文件名，不留空白图）。
     * 视频/PDF 抽帧成本高、收益低，暂不做。
     */
    private fun makeHistoryThumb(localPath: String): String {
        if (localPath.isEmpty()) return ""
        return try {
            val isContent = localPath.startsWith("content://")
            val uri = if (isContent) android.net.Uri.parse(localPath) else null
            val src = if (isContent) null else File(localPath)
            if (src != null && !src.exists()) return ""

            val mime = if (isContent) contentResolver.getType(uri!!) ?: "" else ""
            val ext = localPath.substringAfterLast('.', "").lowercase()
            val isImage = if (isContent) mime.startsWith("image/") else
                ext in listOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
            val isVideo = if (isContent) mime.startsWith("video/") else
                ext in listOf("mp4", "mov", "mkv", "webm", "avi", "3gp", "m4v", "ts", "flv")
            if (!isImage && !isVideo) return ""

            fun openStream(): java.io.InputStream? = try {
                if (isContent) contentResolver.openInputStream(uri!!)
                else java.io.FileInputStream(src!!)
            } catch (_: Exception) {
                null
            }

            val dir = File(cacheDir, "file_thumbs").apply { mkdirs() }
            // 用路径 + 修改时间做键：同名不同内容也能区分；命中缓存就不重复解码
            val key = if (isContent) localPath else "${src!!.name}_${src.lastModified()}"
            val dst = File(dir, "${key.hashCode()}.jpg")
            if (dst.exists()) return dst.name

            // 取得一帧位图：图片=解码降采样；视频=MediaMetadataRetriever 抽第一帧
            //（用户实测录屏视频在历史里没缩略图 —— 原先注释"视频抽帧成本高暂不做"，
            //  实际每个视频只抽一次且落盘缓存，成本可接受，2026-10-05 加）
            val bmp: android.graphics.Bitmap = if (isVideo) {
                val r = android.media.MediaMetadataRetriever()
                try {
                    if (isContent) r.setDataSource(this, uri!!)
                    else r.setDataSource(src!!.absolutePath)
                    r.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: return ""
                } catch (_: Exception) {
                    return ""
                } finally {
                    try { r.release() } catch (_: Exception) {}
                }
            } else {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                openStream()?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return ""
                var s = 1
                while (bounds.outWidth / (s * 2) >= 96 && bounds.outHeight / (s * 2) >= 96) s *= 2
                openStream()?.use {
                    android.graphics.BitmapFactory.decodeStream(
                        it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = s }
                    )
                } ?: return ""
            }

            // 视频抽帧出来是全尺寸，统一降到最长边 256 再落盘（缩略图够用，省空间）
            val finalBmp = run {
                val maxSide = maxOf(bmp.width, bmp.height)
                if (maxSide <= 256) bmp
                else {
                    val scale = 256f / maxSide
                    val small = android.graphics.Bitmap.createScaledBitmap(
                        bmp, (bmp.width * scale).toInt().coerceAtLeast(1),
                        (bmp.height * scale).toInt().coerceAtLeast(1), true)
                    if (small !== bmp) bmp.recycle()
                    small
                }
            }
            java.io.FileOutputStream(dst).use {
                finalBmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it)
            }
            finalBmp.recycle()
            dst.name
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 缩略图懒加载兜底：优先读缓存文件，没有就现场生成一次（图片才生成）。
     * 修复「缩略图无法正常显示」——历史里 thumb 为空时以前直接留白。
     */
    private fun loadOrMakeThumb(item: FileHistoryItem): android.graphics.Bitmap? {
        return try {
            val name = makeHistoryThumb(item.localPath)
            if (name.isEmpty()) return null
            val idx = fileHistory.indexOfFirst { it.text == item.text && it.direction == item.direction }
            if (idx >= 0 && fileHistory[idx].thumb.isEmpty()) {
                fileHistory[idx] = fileHistory[idx].copy(thumb = name)
                saveFileHistory()
            }
            loadHistoryThumb(name)
        } catch (_: Exception) {
            null
        }
    }

    /** 读缩略图（列表渲染用；读不到返回 null） */
    private fun loadHistoryThumb(name: String): android.graphics.Bitmap? {
        if (name.isEmpty()) return null
        return try {
            val f = File(File(cacheDir, "file_thumbs"), name)
            if (f.exists()) android.graphics.BitmapFactory.decodeFile(f.absolutePath) else null
        } catch (_: Exception) {
            null
        }
    }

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
    private val thumbCache = HashMap<String, android.graphics.Bitmap?>()

    /** 正在后台生成缩略图的路径，避免同一张图被反复起线程。 */
    private val thumbPending = HashSet<String>()

    /** 缩略图占位底色：生成不出来时也别留一块空白。 */
    private fun thumbPlaceholder(): android.graphics.drawable.Drawable? = try {
        android.graphics.drawable.ColorDrawable(
            resolveAttrColor(com.google.android.material.R.attr.colorSurfaceVariant)
        )
    } catch (_: Exception) {
        null
    }

    /**
     * 预览加载不出来时的兜底**缩略图图标**（2026-10-20 用户要求）。
     *
     * 以前这一格只是 [thumbPlaceholder] 的一块纯色 —— 用户看到的是"空白格子"，
     * 分不清是图片、视频还是压缩包。现在按扩展名叠一个类型图标上去，
     * 既当"正在生成"的占位，也当"生成失败"的最终样子。
     */
    private fun thumbFallback(path: String): android.graphics.drawable.Drawable? {
        return try {
            val res = when (path.substringAfterLast('.', "").lowercase()) {
                "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic" -> android.R.drawable.ic_menu_gallery
                "mp4", "mkv", "avi", "mov", "3gp", "webm", "ts" -> android.R.drawable.ic_media_play
                "mp3", "flac", "wav", "aac", "ogg", "m4a", "amr" -> android.R.drawable.ic_media_play
                "apk" -> android.R.drawable.ic_menu_save
                "zip", "rar", "7z", "tar", "gz", "xz" -> android.R.drawable.ic_menu_save
                "txt", "log", "md", "pdf", "doc", "docx", "xls", "xlsx",
                "ppt", "pptx", "csv", "json", "xml" -> android.R.drawable.ic_menu_agenda
                else -> android.R.drawable.ic_menu_info_details
            }
            val bg = thumbPlaceholder()
            val icon = androidx.core.content.ContextCompat.getDrawable(this, res)
            if (icon == null) {
                bg
            } else {
                val layers = android.graphics.drawable.LayerDrawable(arrayOf(bg, icon))
                val inset = (18 * resources.displayMetrics.density).toInt()
                try {
                    layers.setLayerInset(1, inset, inset, inset, inset)
                } catch (_: Exception) {
                }
                layers
            }
        } catch (_: Exception) {
            thumbPlaceholder()
        }
    }

    /**
     * 追加一条文件传输历史并保存。
     *
     * @param success 这次传输是否成功 —— 失败也记一条（用户要求"不管成功与否都显示"，
     *                否则传输失败时历史里什么都没有，反而更难排查）
     * @param localPath 手机本地文件路径（用来做缩略图、单击打开、长按重新上传）
     * @param pcPath 电脑侧路径（只有"手机点名下载"的文件才知道，供长按重新下载）
     */
    private fun addFileHistory(
        text: String,
        direction: String,
        success: Boolean = true,
        localPath: String = "",
        pcPath: String = ""
    ) {
        if (text.isEmpty()) return
        // 去重：同方向 + 同文件名视为同一条，移到顶部并更新状态/路径
        val existing = fileHistory.indexOfFirst { it.text == text && it.direction == direction }
        if (existing >= 0) {
            val item = fileHistory.removeAt(existing)
            fileHistory.add(0, item.copy(
                time = System.currentTimeMillis(),
                success = success,
                localPath = localPath.ifEmpty { item.localPath },
                pcPath = pcPath.ifEmpty { item.pcPath }
            ))
        } else {
            fileHistory.add(0, FileHistoryItem(
                System.currentTimeMillis(), text, direction, success, localPath, pcPath, ""
            ))
            if (fileHistory.size > 500) fileHistory.subList(500, fileHistory.size).clear()
        }
        saveFileHistory()
        refreshFileHistoryList()

        // 缩略图在后台生成（要解码大图，放主线程会卡），生成完再刷一次列表
        if (localPath.isNotEmpty() && fileHistory.firstOrNull()?.thumb.isNullOrEmpty()) {
            lifecycleScope.launch(Dispatchers.IO) {
                val thumb = makeHistoryThumb(localPath)
                if (thumb.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        val idx = fileHistory.indexOfFirst { it.text == text && it.direction == direction }
                        if (idx >= 0) {
                            fileHistory[idx] = fileHistory[idx].copy(thumb = thumb)
                            saveFileHistory()
                            refreshFileHistoryList()
                        }
                    }
                }
            }
        }
    }

    /** 刷新文件传输历史 ListView（缩略图 + 成功/失败标记 + 单击打开 + 长按重传） */
    private fun refreshFileHistoryList() {
        val v = pageCache[1] ?: return
        val list = v.findViewById<ListView>(R.id.fileHistoryList) ?: return
        if (fileHistory.isEmpty()) {
            list.adapter = null
            return
        }

        // 缩略图解码结果缓存复用字段级 thumbCache（跨刷新存活），这里不再建局部 Map。

        list.adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = fileHistory.size
            override fun getItem(position: Int): Any = fileHistory[position]
            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View {
                val row = convertView
                    ?: layoutInflater.inflate(R.layout.item_file_history, parent, false)
                val item = fileHistory.getOrNull(position) ?: return row
                val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(item.time))

                row.findViewById<TextView>(R.id.histTitle)?.text = item.text
                row.findViewById<TextView>(R.id.histSub)?.text =
                    "[${item.direction}] $time" + if (item.success) "" else " · 未完成"
                val status = row.findViewById<TextView>(R.id.histStatus)
                status?.text = if (item.success) "✓" else "✗"
                status?.setTextColor(
                    if (item.success) 0xFF7BD88F.toInt() else 0xFFF2B8B5.toInt()
                )

                val img = row.findViewById<android.widget.ImageView>(R.id.histThumb)
                if (img != null) {
                    // 缓存键：优先用已记录的缩略图名，否则用本地路径（现场生成）
                    val cacheKey = if (item.thumb.isNotEmpty()) item.thumb else "lazy:${item.localPath}"
                    val cached = thumbCache[cacheKey]
                    if (cached != null) {
                        img.setImageBitmap(cached)
                    } else {
                        // ⚠️ 之前这里先 setImageDrawable(null) 再同步解码：
                        // 复用行被清空、解码又还没完成的那一帧就是**空白格** ——
                        // 也就是用户报的「缩略图失常消失，即使文件还在」。
                        // 现在：先放稳定的占位底色，命中缓存直接设图；
                        // 没命中就走后台生成，好了再回主线程刷新这一行。
                        // 先放「类型缩略图」：生成中时它是占位，生成失败就停在它上面
                        // （2026-10-20 用户要求：无法加载预览时显示缩略图，别留空白格）
                        img.setImageBitmap(null)
                        img.setImageDrawable(thumbFallback(item.localPath.ifEmpty { item.thumb }))
                        requestHistoryThumb(item, cacheKey)
                    }
                }
                return row
            }
        }

        // 单击：打开这份文件
        list.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
            fileHistory.getOrNull(pos)?.let { openHistoryFile(it) }
        }

        // 长按：重新下载 / 重新上传 / 删除记录
        list.setOnItemLongClickListener { _, _, pos, _ ->
            fileHistory.getOrNull(pos)?.let { showHistoryItemMenu(it) }
            true
        }
    }

    /**
     * 后台生成某条历史的缩略图，生成完回主线程刷新列表。
     *
     * 之前是在 [android.widget.ListView.getView] 里同步解码的 —— 读盘 + 解大图都在主线程，
     * 一次几十到几百毫秒，滑动和刷新时上一帧的图已经被清掉、新图还没设上，
     * 那一格就白着（用户报的「缩略图失常消失」）。这里挪到后台线程，
     * 并用 [thumbPending] 保证同一张图不会重复起线程。
     */
    private fun requestHistoryThumb(item: FileHistoryItem, cacheKey: String) {
        if (item.localPath.isEmpty()) return
        if (cacheKey in thumbCache) return
        if (!thumbPending.add(cacheKey)) return
        lifecycleScope.launch(Dispatchers.IO) {
            // 已记了名字的先试读缓存（cacheDir 可能被系统回收，读不到再重新生成）
            val bmp = if (item.thumb.isNotEmpty()) {
                loadHistoryThumb(item.thumb) ?: loadOrMakeThumb(item)
            } else {
                loadOrMakeThumb(item)
            }
            val finalKey = if (item.thumb.isNotEmpty()) item.thumb else cacheKey
            withContext(Dispatchers.Main) {
                thumbPending.remove(cacheKey)
                if (bmp != null) {
                    thumbCache[finalKey] = bmp
                    thumbCache[cacheKey] = bmp
                    refreshFileHistoryList()
                } else {
                    // 非图片 / 生成失败：记一个 null，免得每次滚动都重试一遍
                    thumbCache[cacheKey] = null
                }
            }
        }
    }

    private fun mimeOfName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    private fun openLocalFile(f: File) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", f
            )
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeOfName(f.name))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) {
            Toast.makeText(this, "没有可打开该文件的应用（${e.message}）", Toast.LENGTH_SHORT).show()
        }
    }

    /** 打开一条历史记录对应的文件：本地路径优先，其次系统 Download 里已发布的那份 */
    private fun openHistoryFile(item: FileHistoryItem) {
        val local = item.localPath.takeIf { it.isNotEmpty() }?.let { File(it) }
        if (local != null && local.exists()) {
            openLocalFile(local)
            return
        }
        val pubUri = ConnectionManager.findPublicDownloadUri(item.text)
        if (pubUri != null) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(pubUri, mimeOfName(item.text))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (e: Exception) {
                Toast.makeText(this, "无法打开文件: ${e.message}", Toast.LENGTH_SHORT).show()
            }
            return
        }
        Toast.makeText(this, "文件不存在（可能已被删除或移动）", Toast.LENGTH_SHORT).show()
    }

    /** 长按历史记录：按方向给出可用的操作 */
    private fun showHistoryItemMenu(item: FileHistoryItem) {
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        if (item.direction == "接收" && item.pcPath.isNotEmpty()) {
            labels.add("重新下载")
            actions.add {
                ConnectionManager.requestPcFile(item.pcPath, openAfter = false)
                Toast.makeText(this, "正在重新下载 ${item.text}…", Toast.LENGTH_SHORT).show()
            }
        }
        val local = item.localPath.takeIf { it.isNotEmpty() }?.let { File(it) }
        if (local != null && local.exists()) {
            labels.add("重新上传")
            actions.add {
                ConnectionManager.sendFile(local)
                Toast.makeText(this, "正在重新上传 ${item.text}…", Toast.LENGTH_SHORT).show()
            }
            labels.add("打开")
            actions.add { openLocalFile(local) }
        }
        labels.add("删除这条记录")
        actions.add {
            fileHistory.remove(item)
            saveFileHistory()
            refreshFileHistoryList()
        }

        AlertDialog.Builder(this)
            .setTitle(item.text)
            .setItems(labels.toTypedArray()) { _, which -> actions.getOrNull(which)?.invoke() }
            .show()
    }

    /** 重置文件传输界面到初始空闲状态 */
    private fun resetFileTransferUi(v: View) {
        v.findViewById<TextView>(R.id.fileNameText)?.text = "等待传输..."
        v.findViewById<ProgressBar>(R.id.fileProgress)?.progress = 0
        v.findViewById<TextView>(R.id.fileProgressText)?.text = ""
        v.findViewById<TextView>(R.id.fileSpeedText)?.text = ""
        v.findViewById<Button>(R.id.cancelFileBtn)?.isEnabled = false
        v.findViewById<Button>(R.id.pauseFileBtn)?.isEnabled = false
        v.findViewById<Button>(R.id.pauseFileBtn)?.text = "暂停"
        v.findViewById<Button>(R.id.selectFileBtn)?.isEnabled = true
        v.findViewById<Button>(R.id.doneFileBtn)?.isEnabled = false
        v.findViewById<Button>(R.id.doneFileBtn)?.visibility = View.GONE
        v.findViewById<Button>(R.id.doneFileBtn)?.text = "完成"
        v.findViewById<LinearLayout>(R.id.fileProgressContainer)?.visibility = View.GONE
        v.findViewById<LinearLayout>(R.id.fileTransferBtnContainer)?.visibility = View.GONE
    }

    @Suppress("DEPRECATION")
    private fun getFilesView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_files, null)
        v.findViewById<Button>(R.id.selectFileBtn)?.applyDarkTheme(primary = true)
        v.findViewById<Button>(R.id.pauseFileBtn)?.applyDarkTheme()
        v.findViewById<Button>(R.id.cancelFileBtn)?.applyDarkTheme()
        v.findViewById<Button>(R.id.doneFileBtn)?.applyDarkTheme()

        // 「自动接收」开关已挪到「设置」页（2026-10-20 用户要求），见 _setupSettingsPage()

        // 首次进入时从 SharedPreferences 加载历史
        if (fileHistory.isEmpty()) loadFileHistory()
        v.post { refreshFileHistoryList() }

        v.findViewById<Button>(R.id.selectFileBtn)?.setOnClickListener {
            val intent = Intent(Intent.ACTION_GET_CONTENT)
            intent.type = "*/*"
            startActivityForResult(Intent.createChooser(intent, "选择文件"), SELECT_FILE_CODE)
        }

        v.findViewById<Button>(R.id.pauseFileBtn)?.setOnClickListener {
            val btn = v.findViewById<Button>(R.id.pauseFileBtn) ?: return@setOnClickListener
            if (btn.text.toString() == "暂停") {
                // 暂停：中断当前传输并通知 PC
                ConnectionManager.pauseTransfer()
                btn.text = "继续"
                v.findViewById<TextView>(R.id.fileSpeedText)?.text = "已暂停"
            } else {
                // 继续：通知 PC resume 并重新发起传输（从头重发）
                ConnectionManager.resumeTransfer()
                btn.text = "暂停"
                v.findViewById<TextView>(R.id.fileSpeedText)?.text = "继续传输..."
            }
        }

        v.findViewById<Button>(R.id.cancelFileBtn)?.setOnClickListener {
            cancelFileTransferFromUi(v)
        }

        v.findViewById<Button>(R.id.doneFileBtn)?.setOnClickListener {
            // "完成" 按钮：将当前传输记录追加到历史并重置界面
            val v2 = pageCache[1] ?: return@setOnClickListener
            val name = v2.findViewById<TextView>(R.id.fileNameText)?.text?.toString() ?: ""
            if (name.isNotEmpty() && name != "等待传输..." && name != "已取消") {
                val direction = if (name.startsWith("发送") || name.startsWith("已发送")) "发送" else "接收"
                val record = name.removePrefix("发送中: ").removePrefix("接收中: ")
                addFileHistory(record, direction)
            }
            resetFileTransferUi(v2)
        }

        // 页面创建时恢复当前传输状态（用户可能在其他页面时传输已开始）
        val currentProgress = ConnectionManager.fileTransferProgress.value
        if (currentProgress != null) {
            v.findViewById<LinearLayout>(R.id.fileProgressContainer)?.visibility = View.VISIBLE
            v.findViewById<LinearLayout>(R.id.fileTransferBtnContainer)?.visibility = View.VISIBLE
            v.findViewById<TextView>(R.id.fileNameText)?.text = currentProgress.fileName
            val pct = if (currentProgress.total > 0) ((currentProgress.sent * 100) / currentProgress.total).toInt() else 0
            v.findViewById<ProgressBar>(R.id.fileProgress)?.progress = pct
            v.findViewById<Button>(R.id.cancelFileBtn)?.isEnabled = true
            v.findViewById<Button>(R.id.pauseFileBtn)?.isEnabled = true
            v.findViewById<Button>(R.id.selectFileBtn)?.isEnabled = false
            v.findViewById<Button>(R.id.doneFileBtn)?.visibility = View.GONE
            v.findViewById<Button>(R.id.doneFileBtn)?.isEnabled = false
            val dirText = if (currentProgress.receiving) "接收中" else "发送中"
            v.findViewById<TextView>(R.id.fileNameText)?.text = "$dirText: ${currentProgress.fileName}"
            fun fmtSize(b: Long): String = when {
                b >= 1024L * 1024 * 1024 -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
                b >= 1024L * 1024 -> "%.1f MB".format(b / (1024.0 * 1024))
                b >= 1024L -> "%.0f KB".format(b / 1024.0)
                else -> "$b B"
            }
            v.findViewById<TextView>(R.id.fileProgressText)?.text = "${fmtSize(currentProgress.sent)} / ${fmtSize(currentProgress.total)}"
        }

        // 注意：传输完成写历史 + 「下载并打开」的自动打开，都放在 setupFlows() 里全局监听。
        // 以前写在这里（文件传输页创建时才注册）—— 用户没打开过该页时收文件不会进历史，
        // 表现就是"在远程控制里点了截图、传输完成了，但文件传输页的历史里没有"。

        // S4: 监听待用户确认接收的文件，显示"开始下载"按钮
        lifecycleScope.launch {
            ConnectionManager.pendingFileReceive.collect { pending ->
                val v2 = pageCache[1] ?: return@collect
                if (pending == null) {
                    // 待确认状态被清除（已开始下载/已取消/已断开）：恢复默认界面
                    resetFileTransferUi(v2)
                    return@collect
                }
                renderPendingFileReceive(v2, pending)
            }
        }
        // 页面创建时同步恢复：进程被杀后从持久化/内存恢复待确认文件，无需等待 SharedFlow replay
        ConnectionManager.getPendingFileTransfer()?.let { renderPendingFileReceive(v, it) }

        return v
    }

    /**
     * 渲染"待确认接收"界面：显示文件名 + "开始下载"/"取消"按钮
     */
    private fun renderPendingFileReceive(v2: View, pending: ConnectionManager.PendingFileTransfer) {
        v2.findViewById<TextView>(R.id.fileNameText)?.text = pending.fileName
        v2.findViewById<LinearLayout>(R.id.fileProgressContainer)?.visibility = View.VISIBLE
        v2.findViewById<LinearLayout>(R.id.fileTransferBtnContainer)?.visibility = View.VISIBLE
        v2.findViewById<ProgressBar>(R.id.fileProgress)?.progress = 0
        v2.findViewById<TextView>(R.id.fileProgressText)?.text = "待确认下载"
        v2.findViewById<TextView>(R.id.fileSpeedText)?.text = ""
        v2.findViewById<Button>(R.id.selectFileBtn)?.isEnabled = false
        v2.findViewById<Button>(R.id.pauseFileBtn)?.isEnabled = false
        v2.findViewById<Button>(R.id.cancelFileBtn)?.isEnabled = true
        v2.findViewById<Button>(R.id.cancelFileBtn)?.text = "取消"
        // 将"完成"按钮改为"开始下载"
        v2.findViewById<Button>(R.id.doneFileBtn)?.text = "开始下载"
        v2.findViewById<Button>(R.id.doneFileBtn)?.visibility = View.VISIBLE
        v2.findViewById<Button>(R.id.doneFileBtn)?.isEnabled = true
        // 重新绑定"开始下载"按钮点击事件
        v2.findViewById<Button>(R.id.doneFileBtn)?.setOnClickListener {
            ConnectionManager.startFileDownloadFromNotification(pending.fileId, pending.fileName, pending.fileSize)
            v2.findViewById<Button>(R.id.doneFileBtn)?.visibility = View.GONE
            v2.findViewById<Button>(R.id.doneFileBtn)?.isEnabled = false
            v2.findViewById<TextView>(R.id.fileProgressText)?.text = "下载中..."
        }
        // "取消"按钮点击：取消待接收（与通知里的取消同一套逻辑）
        v2.findViewById<Button>(R.id.cancelFileBtn)?.setOnClickListener {
            cancelFileTransferFromUi(v2, "已取消接收")
        }
    }

    /**
     * 文件传输页「取消」按钮的唯一实现：软件内按钮 与「待确认接收」态都走这里。
     *
     * 之前的坑：renderPendingFileReceive 把取消按钮改绑成"只移除通知"，
     * 而点「开始下载」后这个绑定不会被还原 —— 于是下载中途在软件里点取消什么都没发生
     * （通知里的取消却正常，因为它走 FileTransferReceiver → cancelTransfer）。
     * 两处统一调用本函数即可。
     */
    private fun cancelFileTransferFromUi(v: View, tip: String = "文件传输已取消") {
        ConnectionManager.cancelTransfer()   // 置位 + 通知 PC + 断连接 + 收尾 + 移除通知
        android.widget.Toast.makeText(this@MainActivity, tip, android.widget.Toast.LENGTH_SHORT).show()
        resetFileTransferUi(v)
        v.findViewById<TextView>(R.id.fileNameText)?.text = "已取消"
    }

    // ============================== 遥控 ==============================

    private fun getRemoteView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_remote, null)
        // 媒体/音量/锁屏按钮（截图按钮单独处理，改为请求电脑截图）
        val buttons = listOf(
            R.id.btnPrev to "media_prev",
            R.id.btnPlayPause to "media_play_pause",
            R.id.btnNext to "media_next",
            R.id.btnVolDown to "vol_down",
            R.id.btnVolUp to "vol_up",
            R.id.btnLock to "lock"
        )
        for ((id, cmd) in buttons) {
            v.findViewById<Button>(id)?.applyDarkTheme(primary = (cmd == "media_play_pause"))
            v.findViewById<Button>(id)?.setOnClickListener {
                ConnectionManager.sendMediaCommand(cmd)
            }
        }

        // 截图按钮：请求电脑端截图当前界面并传回手机（静默，无提示）
        v.findViewById<Button>(R.id.btnScreenshot)?.applyDarkTheme()
        v.findViewById<Button>(R.id.btnScreenshot)?.setOnClickListener {
            try {
                ConnectionManager.requestPcScreenshot()
            } catch (e: Exception) {
                // 静默处理，不弹 Toast
            }
        }
        // 键盘按钮：进入全屏键盘页面
        v.findViewById<Button>(R.id.btnKeyboard)?.applyDarkTheme()
        v.findViewById<Button>(R.id.btnKeyboard)?.setOnClickListener {
            enterKeyboardFullscreen()
        }
        // 媒体信息由电脑端主动推送，手机端被动接收
        val mediaInfoText = v.findViewById<TextView>(R.id.mediaInfoText)
        val mediaCoverImg = v.findViewById<android.widget.ImageView>(R.id.mediaCoverImg)
        // 收集媒体信息文本
        lifecycleScope.launch {
            ConnectionManager.mediaInfo.collect { info ->
                mediaInfoText?.text = info
            }
        }
        // 收集媒体封面图（解码移到后台线程，避免封面到来时卡顿 UI）
        lifecycleScope.launch {
            ConnectionManager.mediaThumbnail.collect { bytes ->
                if (mediaCoverImg == null) return@collect
                if (bytes == null || bytes.isEmpty()) {
                    // 停止播放/没有封面时同步清空旧图，避免上一首封面残留
                    mediaCoverImg.setImageDrawable(null)
                    mediaCoverImg.visibility = android.view.View.GONE
                    return@collect
                }
                val bmp = withContext(Dispatchers.IO) {
                    try {
                        // 注意：inJustDecodeBounds=true 时 decodeByteArray 的返回值**必然是 null**，
                        // 尺寸在 Options.outWidth/outHeight 里。旧代码把返回值当 bounds 用，
                        // 每次都 NPE 后走 null 分支，所以封面永远显示不出来。
                        val bounds = android.graphics.BitmapFactory.Options().apply {
                            inJustDecodeBounds = true
                        }
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                            null
                        } else {
                            // 按显示需要的尺寸降采样；封面通常为正方形，压到 ~512px 以内
                            val req = 512
                            var s = 1
                            while (bounds.outWidth / (s * 2) >= req ||
                                bounds.outHeight / (s * 2) >= req) s *= 2
                            android.graphics.BitmapFactory.decodeByteArray(
                                bytes, 0, bytes.size,
                                android.graphics.BitmapFactory.Options().apply { inSampleSize = s }
                            )
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
                if (bmp != null) {
                    mediaCoverImg.setImageBitmap(bmp)
                    mediaCoverImg.visibility = android.view.View.VISIBLE
                } else {
                    mediaCoverImg.setImageDrawable(null)
                    mediaCoverImg.visibility = android.view.View.GONE
                }
            }
        }

        // 页面刚打开时主动向桌面端要一次最新媒体信息，不能只等桌面端的轮询推送：
        // 桌面端可能在手机连接前已经完成了本轮检测，下一次兜底推送要等 30 秒。
        ConnectionManager.sendMediaCommand("get_media_info")

        // 电脑声音开关（原「电脑声音」页已并入本页）
        // 打开后 WebView 挂在后台容器只出声，封面/曲名由音频网页经 JS 桥回传，
        // 填进上面那块原生封面与媒体信息（即"替换"原来的那套）。
        val swPcAudio = v.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swPcAudio)
        pcAudioSwitchRef = swPcAudio
        // 需求：「接受电脑声音」开关动画太快，要慢一点。
        // 实现见 slowSwitchAnimation()：mPositionAnimator 是 SwitchCompat 在
        // onAttachedToWindow 里创建的，所以必须等挂载后再改它的 duration。
        swPcAudio?.let { sw ->
            sw.isChecked = pcAudioListening
            sw.post { slowSwitchAnimation(sw) }
        }
        swPcAudio?.setOnCheckedChangeListener { _, isChecked ->
            if (pcAudioSwitchGuard) return@setOnCheckedChangeListener
            if (isChecked) {
                // 启动失败（投屏中 / 隧道不支持）→ 开关弹回关闭态
                if (!enablePcAudio()) {
                    pcAudioListening = false
                    syncPcAudioSwitch()
                }
            } else {
                disablePcAudio()
            }
        }
        return v
    }

    // ============================== 完整键盘 ==============================

    /**
     * 为包含 page_full_keyboard.xml 布局的根视图绑定完整键盘逻辑。
     * 修饰键 Ctrl/Alt/Shift：点击切换锁定/解锁（高亮），只有再次点击才取消，不受其他按键影响。
     * 复用于：完整键盘页、远程控制页底部键盘。
     */
    private fun wireFullKeyboard(rootView: View) {
        val modifierStatus = rootView.findViewById<TextView>(R.id.modifierStatus)
        val lockedModifiers = mutableSetOf<String>()   // 锁定的修饰键（点击切换）

        // 文本输入：整段文本一次发送到电脑（电脑端写剪贴板 + Ctrl+V 落地，因此支持中文/emoji，
        // 也不像逐键发送那样每敲一个字符就打一次 HTTP 请求）。
        val textInput = rootView.findViewById<android.widget.EditText>(R.id.kbTextInput)
        rootView.findViewById<Button>(R.id.kbTextSend)?.setOnClickListener {
            val t = textInput?.text?.toString().orEmpty()
            if (t.isNotEmpty()) {
                ConnectionManager.sendTextInput(t)
                textInput?.setText("")
            }
        }
        // 「收起」退出键盘全屏（与系统返回键同效，内部会还原进入前的朝向）
        rootView.findViewById<Button>(R.id.kbClose)?.setOnClickListener {
            if (isKeyboardFullscreen) exitKeyboardFullscreen()
        }

        fun updateModifierStatus() {
            val locked = lockedModifiers.joinToString("+") { "$it(锁)" }
            modifierStatus?.text = "修饰键: ${locked.ifEmpty { "无" }}"
        }

        fun sendKey(key: String) {
            val modStr = if (lockedModifiers.isEmpty()) "" else lockedModifiers.joinToString("+") + "+"
            ConnectionManager.sendMediaCommand("key_$modStr$key")
        }

        // 字母 / 数字 / 标点 / 功能键 / 方向键
        val keyMap = mapOf(
            R.id.k_1 to "1", R.id.k_2 to "2", R.id.k_3 to "3", R.id.k_4 to "4", R.id.k_5 to "5",
            R.id.k_6 to "6", R.id.k_7 to "7", R.id.k_8 to "8", R.id.k_9 to "9", R.id.k_0 to "0",
            R.id.k_q to "q", R.id.k_w to "w", R.id.k_e to "e", R.id.k_r to "r", R.id.k_t to "t",
            R.id.k_y to "y", R.id.k_u to "u", R.id.k_i to "i", R.id.k_o to "o", R.id.k_p to "p",
            R.id.k_a to "a", R.id.k_s to "s", R.id.k_d to "d", R.id.k_f to "f", R.id.k_g to "g",
            R.id.k_h to "h", R.id.k_j to "j", R.id.k_k to "k", R.id.k_l to "l",
            R.id.k_z to "z", R.id.k_x to "x", R.id.k_c to "c", R.id.k_v to "v", R.id.k_b to "b",
            R.id.k_n to "n", R.id.k_m to "m", R.id.k_comma to ",", R.id.k_dot to ".",
            R.id.k_space to "space", R.id.k_enter to "enter", R.id.k_bksp to "backspace",
            R.id.k_up to "up", R.id.k_down to "down", R.id.k_left to "left", R.id.k_right to "right",
            R.id.k_f1 to "f1", R.id.k_f2 to "f2", R.id.k_f3 to "f3", R.id.k_f4 to "f4",
            R.id.k_f5 to "f5", R.id.k_f6 to "f6", R.id.k_f7 to "f7", R.id.k_f8 to "f8",
            R.id.k_f9 to "f9", R.id.k_f10 to "f10", R.id.k_f11 to "f11", R.id.k_f12 to "f12",
            // 新增按键：Escape, Tab, Home, End, PgUp, PgDown
            R.id.k_escape to "escape", R.id.k_tab to "tab", R.id.k_home to "home",
            R.id.k_end to "end", R.id.k_pgup to "page_up", R.id.k_pgdn to "page_down"
        )
        for ((id, key) in keyMap) {
            rootView.findViewById<Button>(id)?.setOnClickListener { sendKey(key) }
        }

        // 修饰键：点击切换锁定/解锁，锁定态高亮
        val modMap = mapOf(
            R.id.k_shift to "shift",
            R.id.k_ctrl to "ctrl",
            R.id.k_alt to "alt",
            R.id.k_win to "win"
        )
        for ((id, mod) in modMap) {
            val btn = rootView.findViewById<Button>(id)
            btn?.setOnClickListener {
                if (lockedModifiers.contains(mod)) {
                    lockedModifiers.remove(mod)
                    // 解锁：先清 tint 再换回原背景。顺序反了的话，上一步锁定时设的
                    // 蓝色 tint 会把 kb_modifier_bg 整片涂成蓝的。
                    btn.backgroundTintList = null
                    btn.setBackgroundResource(R.drawable.kb_modifier_bg)
                    btn.setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
                } else {
                    lockedModifiers.add(mod)
                    // 锁定态：浅蓝底必须配黑字，否则「浅底浅字」看不清。
                    btn.applySolidStyle(0xFFA9C7FF.toInt(), 0xFF000000.toInt())
                }
                updateModifierStatus()
            }
            btn?.setOnLongClickListener(null)
        }
    }

    private fun enterKeyboardFullscreen() {
        if (isKeyboardFullscreen) return
        // 记住进入前的页面与朝向：从远程控制页进入，退出必须回远程控制页，
        // 不能像旧代码那样无条件恢复首页。
        savedTab = currentTab
        keyboardPrevOrientation = requestedOrientation
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        
        val win = window
        androidx.core.view.WindowInsetsControllerCompat(win, win.decorView).apply {
            hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        supportActionBar?.hide()
        // 需求：进入键盘页后不显示底部栏
        findViewById<FrameLayout>(R.id.bottomBar)?.visibility = View.GONE

        // 隐藏 setupScreen，显示 pageContainer 作为键盘容器
         val setupScreen = findViewById<LinearLayout>(R.id.setupScreen)
         val pageContainer = findViewById<FrameLayout>(R.id.pageContainer)
         
         setupScreen.visibility = View.GONE
         pageContainer.visibility = View.VISIBLE
         pageContainer.removeAllViews() // Clear current page
         
         // 创建全屏键盘视图并添加到 pageContainer（使用横屏布局）
         val keyboardView = getFullKeyboardView(landscapeMode = true)
        pageContainer.addView(keyboardView)

        isKeyboardFullscreen = true
    }

    private fun exitKeyboardFullscreen() {
        if (!isKeyboardFullscreen) return
        isKeyboardFullscreen = false

        // 关键修复：进入键盘全屏时强制了横屏，退出必须还原，否则界面会一直停在横屏。
        // 还原为进入前的值（通常是 UNSPECIFIED，即跟随重力感应），而不是硬写竖屏。
        requestedOrientation = keyboardPrevOrientation

        // 收起可能仍显示的软键盘，避免退出后输入法浮在界面上
        try {
            val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                    as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(window.decorView.windowToken, 0)
        } catch (_: Exception) {}

        val win = window
        androidx.core.view.WindowInsetsControllerCompat(win, win.decorView).apply {
            show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        supportActionBar?.show()
        // 退出键盘页：恢复底部栏
        findViewById<FrameLayout>(R.id.bottomBar)?.visibility = View.VISIBLE

        val pageContainer = findViewById<FrameLayout>(R.id.pageContainer)
        
        // Restore tab UI and setup screen visibility
        setupScreen.visibility = View.VISIBLE
        pageContainer.visibility = View.GONE
        
        // 恢复首页内容到 pageContainer（与 enterKeyboardFullscreen 对应）
        restoreHomeScreen()
    }

    private fun getFullKeyboardView(@Suppress("UNUSED_PARAMETER") landscapeMode: Boolean = false): View {
        // 关键：enterKeyboardFullscreen() 里刚设置 LANDSCAPE 时，Activity 通常还没完成旋转，
        // 此时按当前 Configuration 取资源拿到的仍是 **竖屏** 的 layout/page_full_keyboard.xml
        // —— 于是"横屏键盘"其实一直在用竖屏布局，layout-land 里的改动（中央留空）根本没生效。
        // 这里显式按横屏 Configuration 取资源，保证拿到的是拇指键盘布局。
        val inflaterCtx: android.content.Context = if (landscapeMode) {
            val cfg = android.content.res.Configuration(resources.configuration)
            cfg.orientation = android.content.res.Configuration.ORIENTATION_LANDSCAPE
            createConfigurationContext(cfg)
        } else {
            this
        }
        val v = LayoutInflater.from(inflaterCtx).inflate(R.layout.page_full_keyboard, null)
        wireFullKeyboard(v)
        return v
    }

    private fun restoreHomeScreen() {
        // 退出键盘全屏后，恢复进入前的页面；旧代码无条件放首页，
        // 所以从「远程控制」打开键盘再返回时会错误跳到首页。
        val pageContainer = findViewById<FrameLayout>(R.id.pageContainer)
        pageContainer.removeAllViews()

        val returnTab = savedTab.coerceIn(0, 16)
        val returnView = getPageView(returnTab)
        pageContainer.addView(returnView)
        currentTab = returnTab

        // 键盘全屏期间暂时反转了两个容器的可见性；退出要恢复已连接的主界面，
        // 不能把 setupScreen 再显示出来（那会遮住远程控制页，看起来像返回了错误界面）。
        setupScreen.visibility = View.GONE
        mainContainer.visibility = View.VISIBLE
        pageContainer.visibility = View.VISIBLE
    }

    // ============================== 剪贴板（已合并历史/收藏）==============================

    // 剪贴板页内 历史/收藏 切换状态
    private var clipViewMode = "history"  // history / favorite

    /**
     * 合并后的剪贴板页：
     * - 上方：当前剪贴板内容显示 + 复制/发送按钮
     * - 下方：剪贴板历史列表（带搜索、来源标注、收藏标记），点击复制，长按收藏
     */
    private fun getClipboardView(): View {
        // 结构说明（2026-10-03 改，前两版都闪退）：
        //
        // v1 整页塞进 ScrollView —— ❌ ScrollView 里放 ListView，两边都想滚，
        //    测量/嵌套滚动的冲突在进入页面时就炸（用户报「一点就闪退」）。
        // v2 ScrollView.addView(root, 自建 LayoutParams) —— ❌ ScrollView 不接受
        //    自建 LayoutParams，只认自己 generateDefaultLayoutParams() 产出的那个。
        //
        // 现在 v3：根容器回到 match_parent 的 LinearLayout（页面框架不动），
        // **只有上方内容区**（「当前剪贴板」+ 历史/收藏切换 + 搜索框）放进
        // NestedScrollView 独立滚动；历史列表占满剩下的高度、自己滚。
        // 这样「内容很长时能把整页往下拖看到下面组件」的效果由上方滚动区提供，
        // 列表区始终在屏且固定可见，也不会出现 ScrollView 套 ListView 的崩溃。
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        // 上方可滚动区
        val topScroll = androidx.core.widget.NestedScrollView(this).apply {
            // 上限：不给上限的话内容一长就把下方列表整个顶出屏幕。
            // 给个高度上限后，超长内容在这个区内滚动，下方组件始终可见。
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            clipToPadding = false
            overScrollMode = android.widget.ScrollView.OVER_SCROLL_NEVER
            isFillViewport = false
        }
        val topScrollContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        // ⚠️ NestedScrollView 同样只接受自己生成的 LayoutParams，必须单参 addView。
        topScroll.addView(topScrollContent)
        root.addView(topScroll)

        // ===== 标题 =====
        val title = TextView(this).apply {
            text = "剪贴板"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(16))
        }
        topScrollContent.addView(title)

        // ===== 上方：当前剪贴板内容 =====
        val topBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            roundedBg(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val curLabel = TextView(this).apply {
            text = "当前剪贴板:"
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        // 复用 R.id.currentClipText，便于 receivedClipboard flow / onResume 更新
        val currentClipText = TextView(this).apply {
            id = R.id.currentClipText
            text = ""
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            minHeight = dp(60)
            // 当前剪贴板内容很长时，给它一个有上限的滚动区域：
        // 整页已经是 ScrollView 了，但内容框仍限高 —— 否则一段很长的文本会把
        // 下面的「搜索 / 历史列表」推得很远，每次都要拖很远才看得到。
        // 限高 + 框内滚动后，长内容在框内就能看完，下方组件也近得多。
            maxHeight = dp(180)
            maxLines = 12
            ellipsize = android.text.TextUtils.TruncateAt.END
            isVerticalScrollBarEnabled = true
            movementMethod = android.text.method.ScrollingMovementMethod()
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
        }
        // 初始化为系统剪贴板当前内容
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
            if (t.isNotEmpty()) currentClipText.text = t
        } catch (e: Exception) {
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val copyClipBtn = Button(this).apply {
            text = "复制内容"
            applyDarkTheme()
        }
        val sendClipBtn = Button(this).apply {
            text = "推送到电脑"
            applyDarkTheme(primary = true)
        }
        btnRow.addView(copyClipBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(8) })
        btnRow.addView(sendClipBtn, LinearLayout.LayoutParams(0, dp(48), 1f))

        copyClipBtn.setOnClickListener {
            val text = currentClipText.text?.toString() ?: ""
            if (text.isNotEmpty()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("PhoneHub", text))
                Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
            }
        }
        sendClipBtn.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
            if (text.isNotEmpty()) {
                ConnectionManager.sendClipboard(text)
                Toast.makeText(this, "已推送", Toast.LENGTH_SHORT).show()
            }
        }

        topBox.addView(curLabel)
        topBox.addView(currentClipText)
        topBox.addView(btnRow)
        // 卡片挂进上方滚动区（它带背景，渐显时会被整体收成一项）
        topScrollContent.addView(topBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // ===== 下方：剪贴板历史 / 收藏 =====
        val histTitle = TextView(this).apply {
            text = "剪贴板历史 / 收藏"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        }
        topScrollContent.addView(histTitle)

        // 搜索 + 历史/收藏切换行
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            roundedBg(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            setPadding(dp(8), dp(8), dp(8), dp(8)
            )
        }
        val search = EditText(this).apply {
            hint = "搜索..."
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
            setPadding(dp(8), 0, dp(8), 0)
            textSize = 12f
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val btnHist = Button(this).apply { text = "历史" }
        val btnFav = Button(this).apply { text = "收藏" }
        btnHist.applyDarkTheme(primary = true)
        btnFav.applyDarkTheme()
        searchRow.addView(search, LinearLayout.LayoutParams(0, dp(40), 1f))
        searchRow.addView(btnHist, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)
        ).apply { leftMargin = dp(4) })
        searchRow.addView(btnFav, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)
        ).apply { leftMargin = dp(4) })
        topScrollContent.addView(searchRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        // 历史列表：直接挂 root，占满上方滚动区之外的全部剩余空间。
        // root 又是 match_parent 的普通 LinearLayout（不是 ScrollView），
        // 所以 height=0 + weight=1 这里**是生效的** —— 列表始终占满、始终可见，
        // 内容多时自己滚。既避免了 ScrollView 套 ListView 的崩溃，也不用写死高度。
        val list = ListView(this)
        val empty = TextView(this).apply {
            text = "暂无记录"
            setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            textSize = 13f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0
        ).apply { weight = 1f })
        root.addView(empty)

        // 列表刷新逻辑
        fun refresh() {
            val q = search.text?.toString() ?: ""
            val items = if (clipViewMode == "history") {
                if (q.isEmpty()) ConnectionManager.clipboardHistory.value
                else ConnectionManager.searchClipboardHistory(q)
            } else {
                if (q.isEmpty()) ConnectionManager.clipboardFavorites.value
                else ConnectionManager.searchClipboardFavorites(q)
            }
            if (items.isEmpty()) {
                empty.visibility = View.VISIBLE
                empty.text = if (clipViewMode == "history") "暂无历史" else "暂无收藏"
                list.adapter = null
            } else {
                empty.visibility = View.GONE
                // 显示内容 + 来源标注 + 收藏标记
                val displays = items.map {
                    val favMark = if (it.favorite) " ★" else ""
                    "${it.content.take(80)}\n[${it.source}] ${SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it.timestamp))}$favMark"
                }
                list.adapter = ArrayAdapter(this, R.layout.item_simple_list, displays)
                // 点击历史条目直接复制到系统剪贴板
                list.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
                    val item = items[pos]
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("PhoneHub", item.content))
                    Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
                }
                // 长按切换收藏
                list.onItemLongClickListener = android.widget.AdapterView.OnItemLongClickListener { _, _, pos, _ ->
                    val item = items[pos]
                    ConnectionManager.toggleFavorite(item)
                    Toast.makeText(this, if (!item.favorite) "已收藏" else "取消收藏", Toast.LENGTH_SHORT).show()
                    refresh()
                    true
                }
            }
        }

        btnHist.setOnClickListener {
            clipViewMode = "history"
            btnHist.applyDarkTheme(primary = true)
            btnFav.applyDarkTheme()
            refresh()
        }
        btnFav.setOnClickListener {
            clipViewMode = "favorite"
            btnFav.applyDarkTheme(primary = true)
            btnHist.applyDarkTheme()
            refresh()
        }
        search.setOnEditorActionListener { _, _, _ -> refresh(); true }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refresh()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        // 初次进入刷新
        list.post { refresh() }
        return root
    }

    // ============================== 路线图 ==============================

    // ============================== 移动路线图（LiveMap 控制台）==============================
    private var locationUiHandler: Handler? = null
    private var locationRefresh: Runnable? = null
    private var locationBaseEt: EditText? = null
    private var locationStatusTv: TextView? = null
    private var locationStartBtn: Button? = null
    private var locationD1Et: EditText? = null
    private var locationD2Et: EditText? = null

    /** 定位权限回调：仅用于「开始记录」时申请前台定位权限 */
    private val routeMapPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { res ->
        if (res[android.Manifest.permission.ACCESS_FINE_LOCATION] == true) doStartLocation()
        else Toast.makeText(this, "没有定位权限，无法记录轨迹", Toast.LENGTH_LONG).show()
    }

    private fun getLocationView(): View {
        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT
            )
        }
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(inner)

        // 标题
        val title = TextView(this).apply {
            text = "移动路线图"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(4))
        }
        val sub = TextView(this).apply {
            text = "纯 GPS 采样 · 无网暂存补传 · 双端 7 天保留"
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            textSize = 13f
            setPadding(0, 0, 0, dp(16))
        }
        inner.addView(title)
        inner.addView(sub)

        fun card(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            roundedBg(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }
        fun sectionLabel(t: String) = TextView(this).apply {
            text = t
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            textSize = 13f
            setPadding(0, 0, 0, dp(10))
        }
        fun styledEt(hint: String, init: String?): EditText = EditText(this).apply {
            setText(init)
            this.hint = hint
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
            setHintTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
            setSingleLine(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        // 卡片1：电脑端地址 + 开始/停止
        val card1 = card()
        card1.addView(sectionLabel("电脑端地址（局域网 http://IP:5678 或 Cloudflare 隧道）"))
        val savedBase = getSharedPreferences(SyncApi.PREF, MODE_PRIVATE)
            .getString(SyncApi.KEY_BASE, "") ?: ""
        // 没填过、或还是内置的局域网默认值 → 直接用「当前连接通道」换算出的地址。
        // 在外网（Cloudflare 隧道）时那个局域网 IP 根本到不了电脑，
        // 这正是「只能用局域网、切不到 Cloudflare」的直接原因。
        val initBase = if (savedBase.isBlank() || savedBase == SyncApi.DEFAULT_BASE)
            ConnectionManager.getLiveMapBaseUrl() else savedBase
        val baseEt = styledEt(
            "https://xxxx.trycloudflare.com/5678  或  http://192.168.3.x:5678",
            initBase
        )
        card1.addView(baseEt)
        // 一键按当前通道换算地址（隧道/WiFi/ADB 各不相同），省得手写隧道地址
        val useNowBtn = Button(this).apply {
            text = "用当前连接地址"
            setOnClickListener {
                baseEt.setText(ConnectionManager.getLiveMapBaseUrl())
                Toast.makeText(this@MainActivity, "已填入当前连接地址", Toast.LENGTH_SHORT).show()
            }
        }
        useNowBtn.applyDarkTheme(false)
        useNowBtn.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
        card1.addView(useNowBtn)
        val startBtn = Button(this).apply {
            text = "开始记录"
            setOnClickListener { toggleLocation() }
        }
        startBtn.applyDarkTheme(primary = true)
        startBtn.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) }
        card1.addView(startBtn)
        inner.addView(card1)

        // 卡片2：查看轨迹
        val card2 = card()
        card2.addView(sectionLabel("查看轨迹（手机端也能看，数据带 7 天缓存）"))
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val b1 = Button(this).apply { text = "今天"; setOnClickListener { openTrack("today") } }
        val b2 = Button(this).apply { text = "昨天"; setOnClickListener { openTrack("yesterday") } }
        val b3 = Button(this).apply { text = "最近 7 天"; setOnClickListener { openTrack("7d") } }
        for (b in listOf(b1, b2, b3)) {
            b.applyDarkTheme(false)
            b.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { if (b !== b3) marginEnd = dp(8) }
            row2.addView(b)
        }
        card2.addView(row2)
        inner.addView(card2)

        // 卡片3：自定义时间段
        val card3 = card()
        card3.addView(sectionLabel("自定义时间段（yyyy-MM-dd HH:mm）"))
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val cal = Calendar.getInstance()
        val d1Et = styledEt("", fmt.format(Date(cal.apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        }.timeInMillis)))
        val d2Et = styledEt("", fmt.format(Date(System.currentTimeMillis())))
        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        d1Et.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            .apply { marginEnd = dp(8) }
        d2Et.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        row3.addView(d1Et); row3.addView(d2Et)
        card3.addView(row3)
        val qBtn = Button(this).apply {
            text = "查询自定义时间段"
            setOnClickListener {
                val s = fmt.parse(d1Et.text.toString().trim())?.time
                val e = fmt.parse(d2Et.text.toString().trim())?.time
                if (s == null || e == null) {
                    Toast.makeText(this@MainActivity, "时间格式不对", Toast.LENGTH_SHORT).show()
                } else {
                    openTrack("custom", s, e)
                }
            }
        }
        qBtn.applyDarkTheme(false)
        qBtn.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) }
        card3.addView(qBtn)
        inner.addView(card3)

        // 卡片4：操作
        val card4 = card()
        card4.addView(sectionLabel("操作"))
        val row4 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val bUp = Button(this).apply {
            text = "立即补传"
            setOnClickListener {
                startService(Intent(this@MainActivity, TrackService::class.java)
                    .setAction(TrackService.ACTION_UPLOAD))
                Toast.makeText(this@MainActivity, "已触发补传", Toast.LENGTH_SHORT).show()
            }
        }
        val bClear = Button(this).apply {
            text = "清空全部轨迹"
            setOnClickListener {
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("清空全部轨迹")
                    .setMessage("手机端与电脑端都会被清空，且不可恢复。确定？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确定") { _, _ ->
                        Thread {
                            val ok = SyncApi.clearAll(this@MainActivity)
                            runOnUiThread {
                                Toast.makeText(
                                    this@MainActivity,
                                    if (ok) "已清空（双端）" else "清空失败，检查电脑端是否可达",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }.start()
                    }.show()
            }
        }
        bUp.applyDarkTheme(false)
        bClear.applyDarkTheme(false)
        bClear.setTextColor(0xFFF2B8B5.toInt())   // 危险操作：红色字提示
        bUp.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            .apply { marginEnd = dp(8) }
        bClear.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        row4.addView(bUp); row4.addView(bClear)
        card4.addView(row4)
        inner.addView(card4)

        // 状态卡片
        val card5 = card()
        card5.addView(sectionLabel("状态"))
        val statusTv = TextView(this).apply {
            textSize = 12.5f
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            typeface = android.graphics.Typeface.MONOSPACE
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            gravity = Gravity.START
        }
        card5.addView(statusTv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        inner.addView(card5)

        // 说明
        val note = TextView(this).apply {
            text = "说明：\n" +
                    "· 定位只用 GPS（硬件定位），不联网也能出经纬度；没网时点存本地，恢复后按时间顺序补传。\n" +
                    "· 移动 2 秒一次、静止 30 秒一次；速度连续 2 次>0.5m/s 判移动，连续 3 次<0.3m/s 判静止。\n" +
                    "· 单段速度>500km/分钟的点判为漂移，直接丢弃。\n" +
                    "· 与上一个记录点距离 ≤25m 不打点（不落库、不上传）。\n" +
                    "· 切后台/进隧道期间系统批量补发的位置会按真实时间补进轨迹，不再出现空白段。\n" +
                    "· 记录期间持有 WakeLock 让 CPU 不睡，保证后台持续采点。\n" +
                    "· 电脑端只保留最近 7 天，按天整表清理。"
            setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            textSize = 11f
            setPadding(0, dp(4), 0, 0)
        }
        inner.addView(note)

        // 保存引用
        locationBaseEt = baseEt
        locationStatusTv = statusTv
        locationStartBtn = startBtn
        locationD1Et = d1Et
        locationD2Et = d2Et

        // 启动状态刷新（页面被缓存、常驻，状态始终最新）
        locationUiHandler = Handler(Looper.getMainLooper())
        locationRefresh = object : Runnable {
            override fun run() {
                renderLocationStatus()
                locationUiHandler?.postDelayed(this, 1000)
            }
        }
        locationUiHandler?.post(locationRefresh!!)
        renderLocationStatus()

        root.addView(scroll)
        return root
    }

    // ============================== 移动路线图：起停 ==============================

    private fun toggleLocation() {
        if (TrackService.running) {
            stopService(Intent(this, TrackService::class.java))
            Toast.makeText(this, "已停止记录", Toast.LENGTH_SHORT).show()
            locationUiHandler?.postDelayed({ renderLocationStatus() }, 400)
        } else {
            startLocationRecord()
        }
    }

    private fun startLocationRecord() {
        val raw = locationBaseEt?.text.toString().trim()
        if (raw.isBlank()) {
            Toast.makeText(this, "请先填电脑端地址", Toast.LENGTH_SHORT).show()
            return
        }
        // 规范化：只填 IP:端口 时自动补 http://，并把规范后的值回填输入框（免得下次又存成没协议的）
        val base = SyncApi.normalizeBase(raw)
        locationBaseEt?.setText(base)
        getSharedPreferences(SyncApi.PREF, MODE_PRIVATE).edit()
            .putString(SyncApi.KEY_BASE, base).apply()
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            routeMapPermLauncher.launch(arrayOf(
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION
            ))
            return
        }
        doStartLocation()
    }

    private fun doStartLocation() {
        val it = Intent(this, TrackService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(it) else startService(it)
        Toast.makeText(this, "开始记录轨迹", Toast.LENGTH_SHORT).show()
        locationUiHandler?.postDelayed({ renderLocationStatus() }, 500)
    }

    /**
     * 运行时自动启动轨迹记录：满足「打开 App 即自动连电脑并上传」。
     * - 已授权定位：直接 startForegroundService 启动 TrackService（其内置每点 + 30s 定时自动上传，
     *   有网即向电脑端推送，无网本地暂存，恢复后补传），无需手动点「开始记录」。
     * - 未授权：单独申请定位权限（与批量权限申请解耦，避免重复弹窗），授权后由
     *   routeMapPermLauncher 回调 doStartLocation() 启动。
     * 若服务已在运行（如 Activity 重建），直接跳过，不重复启动。
     */
    private fun autoStartTrackService() {
        if (TrackService.running) return
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            doStartLocation()
        } else {
            routeMapPermLauncher.launch(arrayOf(
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION
            ))
        }
    }

    // ============================== 移动路线图：查看轨迹 ==============================

    private fun openTrack(kind: String, s: Long = 0L, e: Long = 0L) {
        val (a, b) = when (kind) {
            "yesterday" -> {
                val c = Calendar.getInstance().apply {
                    add(Calendar.DAY_OF_MONTH, -1)
                    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                }
                Pair(c.timeInMillis, c.timeInMillis + 86399_000L)
            }
            "7d" -> {
                val c = Calendar.getInstance().apply {
                    add(Calendar.DAY_OF_MONTH, -6)
                    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                }
                Pair(c.timeInMillis, System.currentTimeMillis())
            }
            "custom" -> Pair(s, e)
            else -> {
                val c = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
                }
                Pair(c.timeInMillis, System.currentTimeMillis())
            }
        }
        startActivity(
            Intent(this, TrackViewActivity::class.java)
                .putExtra("kind", kind).putExtra("start", a).putExtra("end", b)
        )
    }

    // ============================== 移动路线图：状态 ==============================

    private fun renderLocationStatus() {
        val btn = locationStartBtn ?: return
        btn.text = if (TrackService.running) "停止记录" else "开始记录"
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val sb = StringBuilder()
        sb.append(if (TrackService.running) "● 记录中" else "○ 已停止").append('\n')
        sb.append("电脑   ").append(locationBaseEt?.text.toString().trim()).append('\n')
        sb.append("模式   ").append(
            if (TrackService.mode == "move") "移动（${TrackService.sampleLabel("move")}）"
            else "静止（${TrackService.sampleLabel("still")}）"
        ).append('\n')
        if (TrackService.lastFixMs > 0) {
            sb.append("定位   ").append("%.6f, %.6f".format(TrackService.lastLat, TrackService.lastLng)).append('\n')
            sb.append("速度   ").append("%.2f m/s（%.1f km/h）".format(TrackService.lastSpeed, TrackService.lastSpeed * 3.6)).append('\n')
            sb.append("精度   ").append(
                if (TrackService.lastAcc >= 0) "%.0f m".format(TrackService.lastAcc)
                else "未知"
            ).append('\n')
            sb.append("采样   ").append(fmt.format(java.util.Date(TrackService.lastFixMs))).append('\n')
        } else {
            sb.append("定位   等待第一次 GPS 定位…\n")
        }
        sb.append("网络   ").append(if (TrackService.hasNet) "已联网" else "无网（本地暂存）").append('\n')
        sb.append("本地   ").append(TrackService.localCount).append(" 点待传\n")
        sb.append("已传   ").append(TrackService.uploadedTotal).append(" 点")
        if (TrackService.lastPushMs > 0) sb.append("（").append(fmt.format(java.util.Date(TrackService.lastPushMs))).append("）")
        sb.append('\n')
        if (TrackService.droppedDrift > 0) sb.append("漂移   已丢弃 ").append(TrackService.droppedDrift).append(" 点\n")
        if (TrackService.droppedLowAcc > 0) sb.append("低精度 已丢弃 ").append(TrackService.droppedLowAcc)
            .append(" 点（精度 >").append(TrackService.ACC_LOW_M.toInt()).append("m）\n")
        if (TrackService.skippedNear > 0) sb.append("近距   已跳过 ").append(TrackService.skippedNear)
            .append(" 点（离上个点 ≤").append(TrackService.MIN_DIST_M.toInt()).append("m）\n")
        // 验证系统级过滤是否生效：静止时"回调/帧"应接近 0（约 每 60 秒 1 帧）；
        // 若数字一直涨得很快，说明该 ROM 把 minTime/minDistance 当 OR 处理，需要回调方案
        if (TrackService.fixCount > 0) sb.append("回调   ").append(TrackService.fixCount).append(" 帧\n")
        TrackService.lastError?.let { sb.append("⚠ ").append(it) }
        locationStatusTv?.text = sb.toString()
    }

    // ============================== 截图 ==============================

    private fun getScreenshotView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_screenshot, null)
        v.findViewById<Button>(R.id.btnTakeScreenshot)?.applyDarkTheme(primary = true)

        v.findViewById<Button>(R.id.btnTakeScreenshot)?.setOnClickListener {
            ConnectionManager.triggerScreenshot()
        }
        refreshScreenshotList(v)
        return v
    }

    private fun refreshScreenshotList(v: View) {
        val list = v.findViewById<ListView>(R.id.screenshotList)
        val empty = v.findViewById<TextView>(R.id.screenshotEmpty)
        // 扫描应用内部目录（PC截图和手机截图临时文件）
        val localDir = File(getExternalFilesDir(null), "Received")
        val files = mutableListOf<File>()
        // 手机截图回传临时文件：screenshot_*.png
        localDir.listFiles { f -> f.name.endsWith(".png") && f.name.startsWith("screenshot_") }
            ?.let { files.addAll(it) }
        val sortedFiles = files.sortedByDescending { it.lastModified() }
        if (sortedFiles.isEmpty()) {
            empty.visibility = View.VISIBLE
            list.adapter = null
        } else {
            empty.visibility = View.GONE
            val names = sortedFiles.map { "${it.name}\n${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(it.lastModified()))}" }
            list.adapter = ArrayAdapter(this, R.layout.item_simple_list, names)
            list.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
                showScreenshotViewer(sortedFiles[pos])
            }
        }
    }

    // ============================== 截图批注 ==============================

    // 绘图操作数据类（顶层定义，Kotlin 1.8 内部类不支持 data class）
    private class BrushOp(val path: android.graphics.Path, val color: Int, val width: Float)
    private class ArrowOp(val sx: Float, val sy: Float, var ex: Float, var ey: Float, val color: Int, val width: Float)
    private class RectOp(val rect: android.graphics.RectF, val color: Int, val width: Float)
    private class TextOp(val text: String, val x: Float, val y: Float, val color: Int, val size: Float)
    private class MosaicOp(val points: MutableList<Pair<Float, Float>>)

    inner class AnnotationOverlayView(ctx: Context, val srcBitmap: android.graphics.Bitmap) : View(ctx) {
        private val operations = mutableListOf<Any>()
        private var currentOp: Any? = null
        var currentTool = "brush"
        private var scale = 1f
        private var offsetX = 0f
        private var offsetY = 0f
        private var mosaicBmp: android.graphics.Bitmap? = null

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

        private fun drawOp(canvas: android.graphics.Canvas, op: Any) {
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

    private fun showScreenshotViewer(file: File) {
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

    /**
     * 投屏页两个「链路」按钮（原始投屏 / scrcpy 投屏）的统一配色（2026-10-24 用户要求）。
     *
     * ① **两个按钮颜色必须完全一致**：都用普通的 applyDarkTheme()（secondary 角色）。
     *    以前给左按钮 `primary = true`（强调色）、右按钮普通色，看起来像"主操作 vs 次要操作"，
     *    但它们其实只是"选哪条链路"，是平级关系。
     * ② **禁用态必须一眼看出不可点**：以前只把 alpha 压到 0.4，深色底上几乎看不出区别。
     *    这里改成 ColorStateList —— 由控件自己的 `isEnabled` 驱动两套颜色：
     *      · 可用：底色 = colorSurfaceContainerHigh、文字 = colorOnSurface（与普通按钮一致）
     *      · 禁用：底色压暗、文字转中灰（饱和度明显降低）+ 描边变淡
     *    状态由 ColorStateList 自动切换，所以后面只管改 isEnabled，不用每次重刷颜色。
     */
    private fun styleMirrorLinkButton(btn: Button) {
        // 两个按钮同色：都走普通（secondary）角色，谁也不做强调色
        btn.applyDarkTheme()
        val normalBg = resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)
        val normalFg = resolveAttrColor(com.google.android.material.R.attr.colorOnSurface)
        // 禁用态颜色：深灰底 + 中灰字（明确"不可点"），而不是只靠 alpha 变淡
        val disabledBg = darkenColor(normalBg, 0.62f)
        val disabledFg = 0xFF6E7379.toInt()
        val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
        btn.backgroundTintList =
            android.content.res.ColorStateList(states, intArrayOf(disabledBg, normalBg))
        btn.setTextColor(android.content.res.ColorStateList(states, intArrayOf(disabledFg, normalFg)))
        if (btn is com.google.android.material.button.MaterialButton) {
            val outline = resolveAttrColor(com.google.android.material.R.attr.colorOutlineVariant)
            btn.strokeColor = android.content.res.ColorStateList(
                states, intArrayOf(darkenColor(outline, 0.5f), outline)
            )
        }
    }

    /** 按比例压暗一个颜色（用于生成禁用态底色，避免额外引入 ColorUtils 依赖）。 */
    private fun darkenColor(color: Int, factor: Float): Int {
        val f = factor.coerceIn(0f, 1f)
        return android.graphics.Color.rgb(
            (android.graphics.Color.red(color) * f).toInt().coerceIn(0, 255),
            (android.graphics.Color.green(color) * f).toInt().coerceIn(0, 255),
            (android.graphics.Color.blue(color) * f).toInt().coerceIn(0, 255)
        )
    }

    private fun getMirrorView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_screen_mirror, null)

        // ===== 手机 → 电脑投屏（参考工程那套引擎，端口 5423）=====
        val mirStatus = v.findViewById<TextView>(R.id.mirStatus)
        val mirFps = v.findViewById<TextView>(R.id.mirFps)
        mirrorUiStatus = mirStatus
        mirrorUiFps = mirFps
        setupMirrorSpinners(v)

        // 服务回传的状态/帧率（参考工程是 LocalBroadcastManager 广播，这里换成 StateFlow）
        lifecycleScope.launch {
            PhoneHubMirrorService.resultFlow.collect { msg ->
                // ⚠️ 必须走 setMirrorStatus 而不是直接写 text：
                // setMirrorStatus 会按服务的真实运行状态**顺带校准开关按钮文案**。
                // 原来只写 text，导致「点停止投屏 → 服务异步停完 → sendResult 到这里
                // → 只刷了状态行，按钮还卡在『停止投屏』」，要再点一下「断开所有」才恢复。
                if (msg.isNotEmpty()) setMirrorStatus(msg)
            }
        }
        lifecycleScope.launch {
            PhoneHubMirrorService.fpsFlow.collect { txt ->
                if (txt.isNotEmpty()) mirFps.text = txt
            }
        }

        // 投屏页按钮配色统一走这里（角色 tag + 运行时刷新），
        // 否则它们会保持 MaterialButton 自绘样式，跟其它页面完全不是一个颜色。
        // ⚠️ 这里会**覆盖 XML 里的 style**，所以视觉分层以本段为准：
        //    实心 = 两个「链路」按钮（同色）；其余全用文字按钮（无底色）。
        // ★★ 2026-10-24（用户要求）两个并排投屏按钮 = **选链路的开关**，不是两个"停止"。
        //   当前链路由 capture_video 区分（与「模式」下拉**正交**）：
        //     true  = 原始投屏（手机采集画面 → H.264/JPEG → PC /upload）
        //     false = scrcpy 投屏（画面走电脑端 scrcpy，手机只传内录音频）
        //   状态机：
        //     未投屏      → 左=启动原始 / 右=启动 scrcpy（无 adb 禁用）
        //     原始投屏中  → 左=停止     / 右=**切到 scrcpy**（热切换，服务不重启）
        //     scrcpy 中   → 左=**切到原始** / 右=停止
        mirrorUiBtn = v.findViewById(R.id.mirBtnStart)
        mirrorScrcpyBtn = v.findViewById(R.id.mirBtnScrcpy)
        // 两个链路按钮**同色**；禁用态由 styleMirrorLinkButton 里的 ColorStateList 负责
        // （下面 refreshMirrorBtns 首次执行时就会套上）
        // 低频/辅助按钮仍是文字按钮（无底色），避免一页里全是实心色块
        v.findViewById<Button>(R.id.mirBtnAccessibility)?.applyFlatStyle()
        v.findViewById<Button>(R.id.mirBtnClearCache)?.applyFlatStyle()
        v.findViewById<Button>(R.id.btnFullscreen)?.applyDarkTheme()
        v.findViewById<Button>(R.id.btnStopPcStream)?.applyFlatStyle()
        val refreshMirrorBtns: () -> Unit = {
            // 两个链路按钮**每次刷新都重套一次配色**（同色 + 禁用态变灰）：
            // 换背景/强调色时代码会走 refreshPhoneHubButtonTheme() 把按钮的
            // ColorStateList 重置成单值，禁用态的灰色就没了，这里顺手补回来。
            mirrorUiBtn?.let { styleMirrorLinkButton(it) }
            mirrorScrcpyBtn?.let { styleMirrorLinkButton(it) }
            val running = isMirrorRunningActual()
            val capturing = PhoneHubMirrorService.isCaptureVideo(this)   // 当前是否"原始投屏"链路
            mirrorUiBtn?.text = when {
                !running -> "原始投屏"
                capturing -> "停止投屏"
                else -> "切到原始"
            }
            val adbOk = pcAdbOk
            mirrorScrcpyBtn?.isEnabled = running && !capturing || adbOk
            mirrorScrcpyBtn?.text = when {
                !running -> if (adbOk) "scrcpy 投屏" else "scrcpy（无adb）"
                !capturing -> "停止投屏"
                else -> if (adbOk) "切到scrcpy" else "scrcpy（无adb）"
            }
            // ★ 2026-10-24（用户纠正）：「模式」下拉**不再因为 scrcpy 链路禁用**。
            //   链路（capture_video）决定画面由谁提供，模式（0/1/2）决定要不要声音/画面，
            //   两者正交。用户原话："scrcpy 只是个代替原来查看操作手机画面的工具"，
            //   所以 scrcpy 链路下照样能选音视频/仅音频/仅画面。
            //   显式置 true：老版本可能把下拉禁用过，退出再进要恢复可用。
            mirModeSpinner?.isEnabled = true
            // 按钮颜色恒定（不再按状态在 primary/secondary 之间来回切），
            // 只有**禁用态**变灰 —— 由上面的 ColorStateList 自动切换，这里无需重刷。
            Unit
        }
        refreshMirrorBtns()
        mirrorUiBtn?.setOnClickListener {
            val running = isMirrorRunningActual()
            val capturing = PhoneHubMirrorService.isCaptureVideo(this)
            when {
                running && capturing -> stopMirrorFlow()          // 停止
                running && !capturing -> {                        // scrcpy → 原始（热切换，不重启服务）
                    PhoneHubMirrorService.setCaptureVideo(this, true)
                    switchMirrorLink(true, "切到原始投屏")
                }
                else -> {                                         // 未投屏 → 启动原始
                    PhoneHubMirrorService.setCaptureVideo(this, true)
                    // 按用户选的"模式"启动（音视频/仅音频/仅画面）
                    mirModeSpinner?.let {
                        PhoneHubMirrorService.setMirrorMode(this, it.selectedItemPosition)
                    }
                    startMirrorFlow(null, null)
                }
            }
            refreshMirrorBtns()
        }
        mirrorScrcpyBtn?.setOnClickListener {
            val running = isMirrorRunningActual()
            val capturing = PhoneHubMirrorService.isCaptureVideo(this)
            when {
                running && !capturing -> stopMirrorFlow()         // 停止
                !pcAdbOk && !(running && capturing) -> {
                    Toast.makeText(this, "电脑没有 adb 连接，scrcpy 投屏不可用",
                        Toast.LENGTH_SHORT).show()
                }
                running && capturing -> {                         // 原始 → scrcpy（热切换，不重启服务）
                    // ★ 2026-10-24（用户纠正）：切链路**不许动「模式」**。
                    //   以前这里强制 setMirrorMode(仅音频) 并把下拉拨过去，
                    //   导致"仅 scrcpy 方式为什么没法切换投屏模式"。
                    //   现在只切链路，模式沿用用户在下拉里选的值（prefs 里已经是它）。
                    PhoneHubMirrorService.setCaptureVideo(this, false)
                    switchMirrorLink(false, "切到 scrcpy 投屏")
                }
                else -> {                                         // 未投屏 → 启动 scrcpy
                    PhoneHubMirrorService.setCaptureVideo(this, false)
                    // 同样不改模式：沿用下拉里用户选的值（启动时按 prefs 生效）
                    startMirrorFlow(null, null)
                }
            }
            refreshMirrorBtns()
        }
        mirrorButtonsRefresh = refreshMirrorBtns
        // 每 2 秒从 pc_status 拉一次 adb 状态 → 刷新 scrcpy 按钮可用性
        val adbPoller = object : Runnable {
            override fun run() {
                val ok = try { ConnectionManager.isPcAdbOk() } catch (_: Exception) { pcAdbOk }
                if (ok != pcAdbOk) {
                    pcAdbOk = ok
                    mirrorButtonsRefresh?.invoke()
                }
                mainUiHandler.postDelayed(this, 2000)
            }
        }
        mirrorAdbPoller = adbPoller
        mainUiHandler.postDelayed(adbPoller, 2000)
        v.findViewById<Button>(R.id.mirBtnClearCache)?.setOnClickListener {
            PhoneHubMirrorService.clearHeldProjection()
            Toast.makeText(this, "已清除授权缓存，下次投屏需要重新授权", Toast.LENGTH_SHORT).show()
            setMirrorStatus("授权缓存已清除")
        }
        v.findViewById<Button>(R.id.mirBtnAccessibility)?.setOnClickListener {
            // 2026-10-23：本页只剩「授予权限」「连接」两个按钮，所以这个按钮要把
            // 投屏需要的权限**一次性**要齐，用户不用再去设置里东找西找：
            //   ① 录音权限（内录手机声音上传给电脑，AudioPlaybackCapture 必需）
            //   ② 通知权限（Android 13+ 前台服务通知；没有就静默降级）
            //   ③ 电池优化豁免（华为/荣耀不豁免会被冻结，表现为周期性卡 1 秒）
            //   ④ 无障碍（反向控制的点击注入靠它）
            //     → 最后跳到系统的无障碍列表，手动开一下 PhoneHub
            try {
                if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED
                ) {
                    audioPermissionLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED
                ) {
                    notifPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                }
            } catch (_: Exception) {
            }
            try {
                val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            android.net.Uri.parse("package:$packageName")
                        )
                    )
                }
            } catch (_: Exception) {
            }
            try {
                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                Toast.makeText(
                    this,
                    "录音/通知/电池优化已申请；最后在无障碍里找到「PhoneHub」并开启（反向控制用）",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {
            }
        }

        // Find UI components
        val fullscreenBtn = v.findViewById<Button>(R.id.btnFullscreen)
        // 全屏按钮：恢复显示，点击进入全屏投屏（Task 18.5）
        fullscreenBtn?.visibility = View.VISIBLE

        val status = v.findViewById<TextView>(R.id.mirrorStatus)
        val mirrorFrame = v.findViewById<FrameLayout>(R.id.mirrorFrame)

        // ===== 电脑→手机投屏：自动启动（S7）=====
        // 光轮询是不够的：电脑端那边的"采集+编码"线程得先开起来，否则 /api/frame 一直返回 204，
        // 页面就卡在"正在查看电脑画面"却什么都没。这里直接告诉电脑端开始推流
        // （电脑端 connection_manager 已支持 pc_stream_start 命令，等价于点它界面上那个按钮）。
        ConnectionManager.sendMediaCommand("pc_stream_start")
        ConnectionManager.startPcFramePolling(controlMode = true)
        // 需求（用户 2026-10-11）：「投屏里的预览去掉，只留下全屏按钮。点击全屏后，进入」。
        // 所以页面上**不再有预览画面区**：mirrorFrame 平时 GONE，不占位、不显示任何状态文字；
        // 点了「全屏」才把它装进页面并铺满（见 enterMirrorFullscreen）。
        //
        // 之前这里常驻 VISIBLE + weight=1 当小窗预览用，副作用就是那行
        // 「已连接 - 正在查看电脑画面...」一直挂在页面上（用户明确要求去掉）。
        // 状态文字留给 mirrorStatus，但只在**全屏画面里**作为无信号提示出现。
        mirrorFrame.visibility = View.GONE
        status.text = ""

        // 全屏：本页唯一的画面入口（保留按钮，供退出全屏后再次进入）
        fullscreenBtn?.setOnClickListener {
            val hideViews = ArrayList<View>()
            (v as? android.view.ViewGroup)?.let { rg ->
                for (i in 0 until rg.childCount) {
                    val child = rg.getChildAt(i)
                    if (child !== mirrorFrame) hideViews.add(child)
                }
            }
            enterMirrorFullscreen(mirrorFrame, hideViews)
        }

        // 全屏退出按钮（Task 18.5：角落半透明退出按钮）
        val fullscreenExitBtn = v.findViewById<Button>(R.id.btnMirrorFullscreenExit)
        fullscreenExitBtn?.setOnClickListener {
            exitMirrorFullscreen()
        }

        // 电脑画面推流开关：文案跟着**实际状态**走（点一下立刻变，状态回流再校准）
        val pcStreamBtn = v.findViewById<Button>(R.id.btnStopPcStream)
        fun renderPcStreamBtn() {
            pcStreamBtn?.text = if (mirrorPcStreamOn) "停止电脑投屏" else "启动电脑投屏"
        }
        renderPcStreamBtn()
        pcStreamBtn?.setOnClickListener {
            // 乐观更新：点了立刻变文案，不用等电脑端回状态
            if (mirrorPcStreamOn) {
                mirrorPcStreamOn = false
                renderPcStreamBtn()
                ConnectionManager.sendMediaCommand("pc_stream_stop")
                ConnectionManager.stopPcFramePolling()
                mirrorImageView?.setImageBitmap(null)
                status.text = ""
            } else {
                mirrorPcStreamOn = true
                renderPcStreamBtn()
                ConnectionManager.sendMediaCommand("pc_stream_start")
                ConnectionManager.startPcFramePolling(controlMode = true)
                // ⚠️ 这里**不再**把 mirrorFrame 设成 VISIBLE。
                // 它现在只在全屏时显示（需求：预览去掉、只留全屏按钮）；
                // 启动推流只是开始收帧，画面要通过点「全屏」才看。
                status.text = ""
            }
        }

        // 电脑画面显示区域（动态创建 ImageView）
        // 用 MATRIX：在"自适应铺满"基准之上再叠加用户的双指缩放/平移
        val frameImg = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.MATRIX
            setBackgroundColor(0xFF000000.toInt())
            minimumHeight = 400
        }
        mirrorImageView = frameImg
        mirrorZoom = 1f
        mirrorPanX = 0f
        mirrorPanY = 0f
        frameImg.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyMirrorTransform() }

        // 双指缩放
        val scaleDetector = android.view.ScaleGestureDetector(this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                    val k = detector.scaleFactor
                    val oldZoom = mirrorZoom
                    // 下限 1 = 基准 contain（整幅画面完整可见）；放大到 8 倍用于看细节。
                    // ⚠️ 缩小已经"到顶"了：基准就是完整显示，再往下缩只会让画面更小、黑边更大，
                    //    所以下限卡在 1。
                    val newZoom = (mirrorZoom * k).coerceIn(1f, 8f)
                    if (newZoom == oldZoom) return true
                    // 以两指焦点为中心缩放：焦点下的图像点保持不动
                    val fx = detector.focusX
                    val fy = detector.focusY
                    val vw = frameImg.width.toFloat()
                    val vh = frameImg.height.toFloat()
                    val base = mirrorBaseScale(vw, vh)
                    val s = base * oldZoom
                    val tx = (vw - mirrorImgW * s) / 2f + mirrorPanX
                    val ty = (vh - mirrorImgH * s) / 2f + mirrorPanY
                    val ratio = newZoom / oldZoom
                    val tx2 = fx - ratio * (fx - tx)
                    val ty2 = fy - ratio * (fy - ty)
                    mirrorZoom = newZoom
                    val s2 = base * newZoom
                    mirrorPanX = tx2 - (vw - mirrorImgW * s2) / 2f
                    mirrorPanY = ty2 - (vh - mirrorImgH * s2) / 2f
                    clampMirrorPan()
                    applyMirrorTransform()
                    return true
                }
            })

        // 触摸：
        //  · 单指 = 移动鼠标位置（不点击）
        //  · 双指 = 先判定意图（带容差），再二选一：
        //      上下滑 → 模拟鼠标滚轮；否则 → 拖拽画面 + 双指缩放
        //    双指期间**绝不移动鼠标**（否则滑动/缩放会把电脑光标带跑）。
        var lastMoveSendTime = 0L
        val moveThrottleMs = 16L
        var lastMidX = 0f
        var lastMidY = 0f
        var lastSpan = 0f
        // 双指意图：0=未定 1=拖拽/缩放 2=滚轮
        var twoMode = 0
        // ⚠️ 本串手势里只要出现过第二根手指，就**再也不移动鼠标**（直到全部抬起）。
        // 原因：双指缩放/平移时手指不是严格同时落下的 —— 第一根手指的 DOWN 会先
        // 发一次鼠标移动，第二根手指再落下时，电脑上的光标已经被带偏了。
        // 用户明确要求「检测到放大缩小都不要移动鼠标」，所以这里用一个闩锁：
        // 一旦多指介入，整串手势的鼠标移动全部作废。
        var multiTouchLatch = false
        var accX = 0f
        var accY = 0f
        var spanAcc = 0f
        var wheelAcc = 0f
        val decidePx = dp(16).toFloat()       // 位移超过这么多才开始判定意图
        val wheelNotchPx = dp(30).toFloat()   // 每滑这么多像素 = 滚轮一格
        val verticalBias = 1.4f               // 纵向要明显大于横向才算「上下滑」（容差）

        fun midOf(e: android.view.MotionEvent): FloatArray =
            floatArrayOf((e.getX(0) + e.getX(1)) / 2f, (e.getY(0) + e.getY(1)) / 2f)

        fun spanOf(e: android.view.MotionEvent): Float =
            kotlin.math.hypot((e.getX(0) - e.getX(1)).toDouble(),
                              (e.getY(0) - e.getY(1)).toDouble()).toFloat()

        frameImg.setOnTouchListener { _, event ->
            if (!ConnectionManager.pcFrameControlMode) return@setOnTouchListener false
            // 已判定为「滚轮」后不再喂缩放检测器，避免上下滑时顺带把画面缩了
            if (twoMode != 2) scaleDetector.onTouchEvent(event)

            val twoFingers = event.pointerCount >= 2
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                    // 第二根手指落下：进入多指态，此后本串手势不再移动鼠标
                    multiTouchLatch = true
                    twoMode = 0; accX = 0f; accY = 0f; spanAcc = 0f; wheelAcc = 0f
                    val m = midOf(event)
                    lastMidX = m[0]; lastMidY = m[1]
                    lastSpan = spanOf(event)
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (twoFingers) {
                        val m = midOf(event)
                        val dx = m[0] - lastMidX
                        val dy = m[1] - lastMidY
                        lastMidX = m[0]; lastMidY = m[1]
                        val span = spanOf(event)
                        spanAcc += kotlin.math.abs(span - lastSpan)
                        lastSpan = span
                        if (twoMode == 0) {
                            accX += dx; accY += dy
                            // 双指间距变化明显 → 是捏合缩放，直接归到「拖拽/缩放」
                            if (spanAcc >= decidePx) {
                                twoMode = 1
                            } else if (kotlin.math.hypot(accX.toDouble(), accY.toDouble()) >=
                                decidePx.toDouble()) {
                                twoMode = if (kotlin.math.abs(accY) >
                                    kotlin.math.abs(accX) * verticalBias) 2 else 1
                            }
                        }
                        if (twoMode == 2) {
                            // 上下滑 → 滚轮（正=上滚、负=下滚，跟着手指方向）
                            wheelAcc += dy
                            val notches = (wheelAcc / wheelNotchPx).toInt()
                            if (notches != 0) {
                                wheelAcc -= notches * wheelNotchPx
                                sendMirrorWheel(notches)
                            }
                        } else if (twoMode == 1) {
                            // 双指整体移动 = 平移画面（缩放交给 scaleDetector）
                            mirrorPanX += dx
                            mirrorPanY += dy
                            clampMirrorPan()
                            applyMirrorTransform()
                        }
                        // twoMode==0（还没判定）时什么都不做，更不会移动鼠标
                    } else {
                        // 单指移动：只移动鼠标位置，不点击。
                        // ⚠️ multiTouchLatch 为真说明这一串手势本来就是缩放/平移
                        //    （第二根手指抬起后又会回到「单指」）—— 这时不能再动鼠标，
                        //    否则松手前的那一下会把光标甩到别处。
                        if (!multiTouchLatch) {
                            sendMirrorMouseMove(event.x, event.y, frameImg, lastMoveSendTime, moveThrottleMs)
                                .let { lastMoveSendTime = it }
                        }
                    }
                }
                android.view.MotionEvent.ACTION_DOWN -> {
                    multiTouchLatch = false
                    twoMode = 0; accX = 0f; accY = 0f; spanAcc = 0f; wheelAcc = 0f
                    sendMirrorMouseMove(event.x, event.y, frameImg, lastMoveSendTime, moveThrottleMs)
                        .let { lastMoveSendTime = it }
                }
                android.view.MotionEvent.ACTION_POINTER_UP,
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    // ⚠️ 这里**不能**清 multiTouchLatch：ACTION_POINTER_UP 抬起一根后
                    //    手势还没结束（剩下一根手指继续 MOVE），清了就会又开始移动鼠标。
                    //    闩锁只在下一串手势的 ACTION_DOWN 复位。
                    twoMode = 0; accX = 0f; accY = 0f; spanAcc = 0f; wheelAcc = 0f
                    if (event.actionMasked == android.view.MotionEvent.ACTION_UP ||
                        event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                        multiTouchLatch = false
                    }
                }
            }
            true
        }

        // ===== 全屏后的三个按钮：虚拟键盘 / 鼠标左键 / 鼠标右键 =====
        v.findViewById<Button>(R.id.btnMirrorKeyboard)?.setOnClickListener {
            ConnectionManager.sendAction("open_keyboard")
            Toast.makeText(this, "已请求打开电脑虚拟键盘", Toast.LENGTH_SHORT).show()
        }
        bindMirrorMouseButton(v.findViewById(R.id.btnMirrorMouseLeft), "down", "up")
        bindMirrorMouseButton(v.findViewById(R.id.btnMirrorMouseRight), "rightdown", "rightup")

        // ⚠️ 不再「进页面即全屏」。
        // 需求（用户 2026-10-11）：「投屏里的预览去掉，只留下全屏按钮。点击全屏后，进入」。
        // 所以画面 ImageView 只装好、不显示；由「全屏」按钮点击时才 enterMirrorFullscreen。
        // ⚠️ mirrorPreview（XML 里的 SurfaceView）在本方向（电脑→手机）**没用**，
        //    真正画帧的是这个 ImageView，别把帧往 SurfaceView 上送。
        mirrorFrame.addView(
            frameImg,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        // 叠放次序：画面在最下，其上依次是状态文字、退出按钮、操控按钮
        frameImg.bringToFront()
        v.findViewById<TextView>(R.id.mirrorStatus)?.bringToFront()
        v.findViewById<Button>(R.id.btnMirrorFullscreenExit)?.bringToFront()
        v.findViewById<LinearLayout>(R.id.mirrorFullCtrlRow)?.bringToFront()

        return v
    }

    // ============================== 电脑画面：缩放 / 平移 / 鼠标 ==============================

    /**
     * 基准缩放：**完整显示（contain）** —— 取 min，整幅电脑画面刚好放进屏幕。
     *
     * 需求（用户 2026-10-11，明确选择）：「默认就完整显示整屏」。
     * 于是长宽比不一致时四周/两侧会留黑边（电脑 1366x768 = 1.78，
     * 手机横屏 2340x1080 = 2.17 → 左右各约 10%），用户已确认这个黑边可以接受。
     *
     * 历史：更早用的是 `minOf`（contain），后来一度改成 `maxOf`（cover，铺满但裁掉四周），
     * 当时的理由是"预览窗口的意义就是看画面，铺满不留黑边"。
     * 现在需求反过来 —— 要看**全**屏内容，所以回到 contain。
     * ⚠️ 改这个值会同时影响「双指缩放的基准」和「平移边界」，别只看显示效果就改。
     */
    private fun mirrorBaseScale(viewW: Float, viewH: Float): Float {
        if (mirrorImgW <= 0f || mirrorImgH <= 0f || viewW <= 0f || viewH <= 0f) return 1f
        return minOf(viewW / mirrorImgW, viewH / mirrorImgH)
    }

    /** 把平移限制在画面范围内（缩放为 1 时不允许平移，否则会拖出黑边） */
    private fun clampMirrorPan() {
        val iv = mirrorImageView ?: return
        val vw = iv.width.toFloat()
        val vh = iv.height.toFloat()
        val s = mirrorBaseScale(vw, vh) * mirrorZoom
        val maxX = maxOf(0f, (mirrorImgW * s - vw) / 2f)
        val maxY = maxOf(0f, (mirrorImgH * s - vh) / 2f)
        mirrorPanX = mirrorPanX.coerceIn(-maxX, maxX)
        mirrorPanY = mirrorPanY.coerceIn(-maxY, maxY)
    }

    /** 按 基准铺满 + 用户缩放 + 用户平移 重算 ImageView 的变换矩阵 */
    private fun applyMirrorTransform() {
        val iv = mirrorImageView ?: return
        val d = iv.drawable ?: run {
            Log.i(TAG_MIRROR_TF, "applyMirrorTransform: 无 drawable，跳过")
            return
        }
        if (d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0) return
        mirrorImgW = d.intrinsicWidth.toFloat()
        mirrorImgH = d.intrinsicHeight.toFloat()
        val vw = iv.width.toFloat()
        val vh = iv.height.toFloat()
        if (vw <= 0f || vh <= 0f) {
            Log.i(TAG_MIRROR_TF, "applyMirrorTransform: 视图尺寸为 0（w=$vw h=$vh），跳过")
            return
        }
        clampMirrorPan()
        val s = mirrorBaseScale(vw, vh) * mirrorZoom
        // 诊断日志：只在关键数值**变化**时打一条，避免跟随 60fps 刷屏。
        // 排查「画面尺寸不对/黑边异常」时用：adb logcat -s PhoneHubMirrorTf
        val sig = "${vw.toInt()}x${vh.toInt()}/${mirrorImgW.toInt()}x${mirrorImgH.toInt()}/$s"
        if (sig != lastMirrorTfSig) {
            lastMirrorTfSig = sig
            Log.i(TAG_MIRROR_TF,
                "视图=${vw.toInt()}x${vh.toInt()} 图像=${mirrorImgW.toInt()}x${mirrorImgH.toInt()} " +
                "基准=${mirrorBaseScale(vw, vh)} 缩放=$mirrorZoom 总缩放=$s " +
                "渲染=${(mirrorImgW * s).toInt()}x${(mirrorImgH * s).toInt()} 全屏=$isMirrorFullscreen")
        }
        val m = android.graphics.Matrix()
        m.setScale(s, s)
        m.postTranslate((vw - mirrorImgW * s) / 2f + mirrorPanX,
                        (vh - mirrorImgH * s) / 2f + mirrorPanY)
        iv.imageMatrix = m
        mirrorMatrix.set(m)
    }

    /** 视图坐标 → 画面归一化坐标（要过一遍矩阵逆变换，因为画面可能被缩放/平移过） */
    private fun mirrorNormFromView(x: Float, y: Float): Pair<Float, Float>? {
        if (mirrorImgW <= 0f || mirrorImgH <= 0f) return null
        val inv = android.graphics.Matrix()
        if (!mirrorMatrix.invert(inv)) return null
        val pts = floatArrayOf(x, y)
        inv.mapPoints(pts)
        return Pair((pts[0] / mirrorImgW).coerceIn(0f, 1f),
                    (pts[1] / mirrorImgH).coerceIn(0f, 1f))
    }

    /** 单指移动：只把鼠标移到该位置，不发按下/抬起 */
    private fun sendMirrorMouseMove(x: Float, y: Float, iv: android.widget.ImageView,
                                    lastSend: Long, throttleMs: Long): Long {
        val now = System.currentTimeMillis()
        if (now - lastSend < throttleMs) return lastSend
        val p = mirrorNormFromView(x, y) ?: return lastSend
        mirrorMouseX = p.first
        mirrorMouseY = p.second
        ConnectionManager.sendAction("screen_click", mapOf(
            "x" to p.first, "y" to p.second, "op" to "move"
        ))
        return now
    }

    /**
     * 双指上下滑 → 电脑端鼠标滚轮。notches>0 = 上滚，<0 = 下滚。
     * 位置用当前鼠标位置（双指手势本身不移动光标）。
     */
    private fun sendMirrorWheel(notches: Int) {
        if (notches == 0) return
        ConnectionManager.sendAction("screen_click", mapOf(
            "x" to mirrorMouseX, "y" to mirrorMouseY,
            "op" to "wheel", "delta" to notches
        ))
    }

    /**
     * 鼠标左/右键按钮：按下不足 0.5s 松手 = 单击；按住 ≥0.5s 视为长按 ——
     * 到 0.5s 才真正按下并**保持**，松手时才抬键（这样才能拖拽/框选）。
     */
    private fun bindMirrorMouseButton(btn: android.widget.Button?, downOp: String, upOp: String) {
        if (btn == null) return
        val holdDelayMs = 500L
        var holding = false
        var holdRunnable: Runnable? = null
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        btn.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    holding = false
                    val r = Runnable {
                        holding = true
                        ConnectionManager.sendAction("screen_click", mapOf(
                            "x" to mirrorMouseX, "y" to mirrorMouseY, "op" to downOp
                        ))
                    }
                    holdRunnable = r
                    handler.postDelayed(r, holdDelayMs)
                    true
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    holdRunnable?.let { handler.removeCallbacks(it) }
                    holdRunnable = null
                    if (holding) {
                        ConnectionManager.sendAction("screen_click", mapOf(
                            "x" to mirrorMouseX, "y" to mirrorMouseY, "op" to upOp
                        ))
                    } else {
                        // 快速单击：**一次请求**里让电脑端 down+up（op=click / right）。
                        // 原先拆成 down、up 两次请求，隧道往返延迟会把电脑端看到的
                        // 「按住时长」拉长到几百毫秒，于是被系统判成长按（实测问题）。
                        ConnectionManager.sendAction("screen_click", mapOf(
                            "x" to mirrorMouseX, "y" to mirrorMouseY,
                            "op" to (if (upOp == "rightup") "right" else "click")
                        ))
                    }
                    holding = false
                    true
                }
                else -> false
            }
        }
    }

    // ============================== 摄像头 ==============================

    private fun getCameraView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_camera, null)
        val btnStart = v.findViewById<Button>(R.id.btnCameraStart)
        val btnSwitch = v.findViewById<Button>(R.id.btnCameraSwitch)
        // btnPcCam was removed per M12/S8c
        btnStart?.applyDarkTheme()
        btnSwitch?.applyDarkTheme()

        val status = v.findViewById<TextView>(R.id.cameraStatus)
        val previewView = v.findViewById<androidx.camera.view.PreviewView>(R.id.cameraPreview)
        cameraPreviewView = previewView
        
        // 设置按钮初始文本 per S8c
        btnStart?.text = "启动推流"

        // S8b: 初始化摄像头ImageView用于显示电脑摄像头画面
        val pcCameraImg = android.widget.ImageView(this)
        pcCameraImg.id = View.generateViewId()
        pcCameraImg.layoutParams = android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
        pcCameraImg.visibility = android.view.View.GONE
        // 添加到根布局
        if (v is android.view.ViewGroup) {
            v.addView(pcCameraImg)
        }
        cameraImageView = pcCameraImg

        btnStart?.setOnClickListener {
            if (cameraPreviewRunning) {
                stopCameraPush()
            } else {
                startCameraPush()
            }
        }

        // S8c: 长按按钮弹出菜单，包含电脑摄像头控制选项
        btnStart?.setOnLongClickListener {
            showCameraControlPopup()
            true
        }

        // 摄像头推流命令的接收器已提到全局（onCreate 里收集）。
        // 原先挂在这里 → 手机没打开过本页就收不到电脑端的 camera_start，
        // 于是「电脑端主动查看手机摄像头」永远不生效。

        // 本地切换摄像头
        fun doSwitchCamera() {
            cameraLensFacing = when (cameraLensFacing) {
                androidx.camera.core.CameraSelector.LENS_FACING_BACK ->
                    androidx.camera.core.CameraSelector.LENS_FACING_FRONT
                else -> androidx.camera.core.CameraSelector.LENS_FACING_BACK
            }
            // Restart preview to apply new lens facing
            if (cameraPreviewRunning && cameraInstance != null) {
                stopCameraPreview()
                startCameraPreview(CAMERA_TARGET_W, CAMERA_TARGET_H, previewView)
            }
            status.text = "镜头已切换: ${if (cameraLensFacing == androidx.camera.core.CameraSelector.LENS_FACING_BACK) "后置" else "前置"}"
        }

        btnSwitch?.setOnClickListener { doSwitchCamera() }

        // Removed btnCameraStop (分享相机画面 button) per M12/S8c

        // 电脑摄像头帧的显示统一由全局那个收集器负责（见 onCreate 里
        // lifecycleScope.launch(Dispatchers.IO) { ConnectionManager.pcCameraFrame.collect ... }）。
        // 这里原先又挂了一个收集器，而且跑在主线程上 decodeByteArray —— 同一帧被解码两次，
        // 其中一次还卡界面线程（电脑摄像头 10fps 时明显掉帧）。已删除，避免重复解码与主线程解码。

        return v

    }

    // ============================== S8c: 摄像头控制弹窗 ==============================

    /**
     * S8c: 弹出摄像头控制对话框，包含电脑摄像头启动/停止选项
     */
    private fun showCameraControlPopup() {
        // 需求：长按「启动推流」弹出的窗口按当前主题规范修正。
        // 用 MaterialAlertDialogBuilder + ThemeOverlay.Material3，跟随主题（原来是 AppCompat 默认对话框）。
        val builder = com.google.android.material.dialog.MaterialAlertDialogBuilder(
            this, com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog
        )
        builder.setTitle("摄像头选项")
        builder.setNegativeButton("取消", null)

        // 动态创建列表项：电脑摄像头推流 启动/停止（按当前状态显示，去掉 emoji）
        val pcCamRunning = ConnectionManager.isPcCameraPolling()
        val options = arrayOf(
            if (pcCamRunning) "停止电脑摄像头推流" else "启动电脑摄像头推流"
        )
        
        builder.setItems(options) { _, which ->
            when (which) {
                0 -> if (pcCamRunning) stopPcCameraPush() else startPcCameraPush()
            }
        }

        val dialog = builder.create()
        // 设置深色主题
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)))
        dialog.show()
    }

    /**
     * 启动CameraX摄像头预览并开始推流
     */
    private fun startCameraPreview(width: Int, height: Int, previewView: androidx.camera.view.PreviewView) {
        if (cameraPreviewRunning) {
            stopCameraPreview()
        }

        val futureProvider = androidx.camera.lifecycle.ProcessCameraProvider.getInstance(this)
        // 必须使用主线程Executor，bindToLifecycle 标注了 @MainThread
        futureProvider.addListener({
            cameraProvider = futureProvider.get()

            val resolutionSelector = androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                .setResolutionStrategy(androidx.camera.core.resolutionselector.ResolutionStrategy(
                    android.util.Size(width, height),
                    androidx.camera.core.resolutionselector.ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                ))
                .build()

            val preview = androidx.camera.core.Preview.Builder()
                .setResolutionSelector(resolutionSelector)
                .build()

            val imageAnalyzer = androidx.camera.core.ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setOutputImageFormat(androidx.camera.core.ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(androidx.camera.core.ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            cameraExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
            imageAnalyzer.setAnalyzer(cameraExecutor!!,
                object : androidx.camera.core.ImageAnalysis.Analyzer {
                    private var frameCount = 0L
                    private var lastFrameTime = 0L
                    private var localFrameTimeoutRunnable: Runnable? = null
                    override fun analyze(image: androidx.camera.core.ImageProxy) {
                        frameCount++
                        // 跳帧：每 2 帧处理 1 帧（原来是每 3 帧 1 帧，配合分辨率下调后
                        // 单帧成本已降下来，这里就不用砍那么狠了，观感更跟手）
                        if (frameCount % 2 != 0L) {
                            image.close()
                            return
                        }
                        try {
                            val plane = image.planes[0]
                            val buffer = plane.buffer
                            val pixelStride = plane.pixelStride
                            val rowStride = plane.rowStride
                            val rowPadding = rowStride - pixelStride * image.width

                            val rawBitmap = if (rowPadding == 0) {
                                android.graphics.Bitmap.createBitmap(
                                    image.width, image.height,
                                    android.graphics.Bitmap.Config.ARGB_8888
                                ).also {
                                    buffer.rewind()
                                    it.copyPixelsFromBuffer(buffer)
                                }
                            } else {
                                val paddedWidth = image.width + rowPadding / pixelStride
                                val padded = android.graphics.Bitmap.createBitmap(
                                    paddedWidth, image.height,
                                    android.graphics.Bitmap.Config.ARGB_8888
                                )
                                buffer.rewind()
                                padded.copyPixelsFromBuffer(buffer)
                                android.graphics.Bitmap.createBitmap(padded, 0, 0, image.width, image.height).also {
                                    padded.recycle()
                                }
                            }

                            val rotation = image.imageInfo.rotationDegrees
                            val needMirror = cameraLensFacing == androidx.camera.core.CameraSelector.LENS_FACING_FRONT
                            val orientedBitmap = if (rotation != 0 || needMirror) {
                                val matrix = android.graphics.Matrix()
                                if (rotation != 0) matrix.postRotate(rotation.toFloat())
                                if (needMirror) matrix.postScale(-1f, 1f)
                                android.graphics.Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true).also {
                                    if (it !== rawBitmap) rawBitmap.recycle()
                                }
                            } else {
                                rawBitmap
                            }

                            val baos = java.io.ByteArrayOutputStream()
                            orientedBitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, baos)
                            val jpegData = baos.toByteArray()
                            // 异步发送，避免阻塞分析线程。加「单飞」闸门：上一帧还没传完就丢掉本帧，
                            // 宁可掉帧也不让请求堆积 —— 堆积会让画面延迟持续累积（越看越滞后）。
                            if (cameraUploadInFlight.compareAndSet(false, true)) {
                                lifecycleScope.launch(Dispatchers.IO) {
                                    try {
                                        ConnectionManager.sendFrameToPc(jpegData, type = "camera")
                                    } finally {
                                        cameraUploadInFlight.set(false)
                                    }
                                }
                            }
                            orientedBitmap.recycle()
                            // 本地摄像头帧超时检测：2秒无新帧则停止推流
                            lastFrameTime = System.currentTimeMillis()
                            localFrameTimeoutRunnable?.let { frameTimeoutHandler.removeCallbacks(it) }
                            localFrameTimeoutRunnable = Runnable {
                                if (cameraPreviewRunning) {
                                    stopCameraPreview()
                                    // 这里原本误发 mirror_stop（会顺带把投屏状态搞乱），应为 camera_stop
                                    ConnectionManager.sendMediaCommand("camera_stop")
                                    runOnUiThread {
                                        pageCache[9]?.findViewById<Button>(R.id.btnCameraStart)?.text = "启动推流"
                                        pageCache[9]?.findViewById<TextView>(R.id.cameraStatus)?.text = "摄像头已断开"
                                    }
                                }
                            }.also { frameTimeoutHandler.postDelayed(it, 2000) }
                        } catch (e: Exception) {
                            // ignore
                        } finally {
                            image.close()
                        }
                    }
                }
            )

            val cameraSelector = androidx.camera.core.CameraSelector.Builder()
                .requireLensFacing(cameraLensFacing)
                .build()

            preview.setSurfaceProvider(previewView.surfaceProvider)

            cameraInstance = cameraProvider?.bindToLifecycle(
                this@MainActivity,
                cameraSelector,
                preview,
                imageAnalyzer
            )
            cameraPreviewRunning = true
        }, androidx.core.content.ContextCompat.getMainExecutor(this))
    }

    /**
     * 停止摄像头预览和推流
     */
    private fun stopCameraPreview() {
        cameraPreviewRunning = false
        cameraProvider?.unbindAll()
        cameraProvider = null
        cameraInstance = null
        cameraExecutor?.shutdown()
        cameraExecutor = null
        // 清理超时回调
        frameTimeoutHandler.removeCallbacksAndMessages(null)
        mirrorFrameTimeoutRunnable = null
        cameraFrameTimeoutRunnable = null
    }

    /**
     * 切换前后摄像头
     */
    private fun switchCameraLens() {
        cameraLensFacing = if (cameraLensFacing == androidx.camera.core.CameraSelector.LENS_FACING_BACK) {
            androidx.camera.core.CameraSelector.LENS_FACING_FRONT
        } else {
            androidx.camera.core.CameraSelector.LENS_FACING_BACK
        }
        // 重新启动会自动切换
    }

    /**
     * S8a: 启动手机摄像头推流（持续发送画面给电脑）
     */
    private fun startCameraPush() {
        if (cameraPreviewRunning) return
        // CameraX 预览视图存在于页面中
        cameraPreviewView?.let { startCameraPreview(CAMERA_TARGET_W, CAMERA_TARGET_H, it) }
        runOnUiThread { 
            pageCache[9]?.findViewById<Button>(R.id.btnCameraStart)?.text = "停止推流"
            pageCache[9]?.findViewById<TextView>(R.id.cameraStatus)?.text = "摄像头推流中..."
        }
    }

    /**
     * S8a: 停止摄像头推流
     */
    private fun stopCameraPush() {
        if (!cameraPreviewRunning) return
        stopCameraPreview()
        runOnUiThread { 
            pageCache[9]?.findViewById<Button>(R.id.btnCameraStart)?.text = "启动推流"
            pageCache[9]?.findViewById<TextView>(R.id.cameraStatus)?.text = "摄像头已停止"
        }
        ConnectionManager.sendMediaCommand("camera_stop")
    }

    /**
     * S8b: 启动电脑摄像头推流（请求PC开始推送摄像头画面到手机）
     */
    private fun startPcCameraPush() {
        ConnectionManager.startPcCameraPush()
        ConnectionManager.startPcCameraPolling()
        runOnUiThread { 
            pageCache[9]?.findViewById<TextView>(R.id.cameraStatus)?.text = "电脑摄像头连接中..."
        }
    }

    /**
     * S8b: 停止电脑摄像头推流
     */
    private fun stopPcCameraPush() {
        ConnectionManager.stopPcCameraPush()
        ConnectionManager.stopPcCameraPolling()
        runOnUiThread { 
            pageCache[9]?.findViewById<TextView>(R.id.cameraStatus)?.text = "电脑摄像头已停止"
            cameraImageView?.visibility = View.GONE
        }
    }

    /**
     * 执行摄像头切换（类级方法，可供全局 cameraSwitchRequest 收集器调用）
     * @param isStreaming 当前是否正在推流
     */
    private fun performCameraSwitch(@Suppress("UNUSED_PARAMETER") isStreaming: Boolean) {
        // 无论当前是否在推流，都切换镜头方向
        switchCameraLens()
        if (cameraPreviewRunning) {
            // 正在推流：停止当前预览，用新镜头重新启动。
            // **必须隔一小会儿再重启**：CameraX 的 unbind 是异步收尾的，解绑还没落定就立刻
            // bind 新镜头，常常静默失败（表现就是"点了切换但画面没变"）。300ms 足够，
            // 又不至于让用户觉得切换很慢。
            stopCameraPreview()
            val view = cameraPreviewView
            if (view != null) {
                view.postDelayed({
                    try {
                        if (cameraPreviewRunning || pageCache[9] != null) {
                            startCameraPreview(CAMERA_TARGET_W, CAMERA_TARGET_H, view)
                        }
                    } catch (e: Exception) {
                        LogUtil.scrE("[相机] 切换后重启预览失败", e)
                    }
                }, 300)
            }
        }
        val facing = if (cameraLensFacing == androidx.camera.core.CameraSelector.LENS_FACING_BACK) "back" else "front"
        ConnectionManager.sendCameraSwitch(facing)
        Toast.makeText(this, "Switched to $facing camera", Toast.LENGTH_SHORT).show()
    }

    // ============================== 通知 ==============================

    private val activeNotifItems = mutableListOf<ConnectionManager.NotificationItem>()
    private val notifHistoryItems = mutableListOf<ConnectionManager.NotificationItem>()

    private fun notifKey(item: ConnectionManager.NotificationItem): String {
        return item.key.ifEmpty { "${item.packageName}|${item.sbnTag}|${item.sbnId}" }
    }

    /**
     * 通知黑名单选择弹窗：显示所有已安装应用，勾选不转发的应用
     */
    private fun showNotificationBlacklistDialog() {
        val pm = packageManager
        val installed = pm.getInstalledApplications(0)
            .filter { it.packageName != "com.phonehub" }
            .sortedBy { it.loadLabel(pm).toString().lowercase() }

        val blacklist = NotificationListener.getBlacklist(this).toMutableSet()
        val appNames = installed.map { it.loadLabel(pm).toString() }
        val pkgNames = installed.map { it.packageName }
        val checked = pkgNames.map { it in blacklist }.toBooleanArray()

        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(
            this, com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog
        )
            .setTitle("选择不转发的应用")
            .setMultiChoiceItems(appNames.toTypedArray(), checked) { _, which, isChecked ->
                if (isChecked) blacklist.add(pkgNames[which]) else blacklist.remove(pkgNames[which])
            }
            .setPositiveButton("保存") { _, _ ->
                NotificationListener.setBlacklist(this, blacklist)
                Toast.makeText(this, "黑名单已更新", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
        // 底色 / 圆角 / 文字色全部交给 Material3 主题。
        // 原来这里手动 setBackgroundDrawable(纯色) + 逐行 setTextColor(白) + roundedBg
        // 是为了救 android.app.AlertDialog（走系统对话框主题、不跟 AppTheme）；
        // 换成 MaterialAlertDialog 之后这些覆盖反而有害 —— 把 M3 的圆角 surface
        // 换成直角纯色块，就是「弹窗主题不对」的观感。
    }

    private fun getNotificationsView(): View {
        // 通知权限完全由用户手动点击"开启通知使用权"按钮触发，不在进入页面时自动检查或跳转
        val v = LayoutInflater.from(this).inflate(R.layout.page_notifications, null)
        v.findViewById<Button>(R.id.btnNotifWhitelist)?.applyDarkTheme()
        v.findViewById<Button>(R.id.btnNotifPermission)?.applyDarkTheme()
        v.findViewById<Button>(R.id.btnNotifRefresh)?.applyDarkTheme()
        // 两个 Tab 按钮不在这里统一刷亮色底 —— 它们要区分选中/未选中，
        // 由下面的 styleNotifTabs() 统一上色（亮底黑字 / 深底浅字）。
        val activeList = v.findViewById<ListView>(R.id.notifActiveList)
        val historyList = v.findViewById<ListView>(R.id.notifHistoryList)
        val empty = v.findViewById<TextView>(R.id.notifEmpty)
        val filterEdit = v.findViewById<EditText>(R.id.notifFilter)
        val permissionBar = v.findViewById<LinearLayout>(R.id.notifPermissionBar)
        val permissionText = v.findViewById<TextView>(R.id.notifPermissionText)
        val btnPermission = v.findViewById<Button>(R.id.btnNotifPermission)
        val btnRefresh = v.findViewById<Button>(R.id.btnNotifRefresh)
        val btnActiveTab = v.findViewById<Button>(R.id.btnNotifActiveTab)
        val btnHistoryTab = v.findViewById<Button>(R.id.btnNotifHistoryTab)
        val chipsScroll = v.findViewById<android.widget.HorizontalScrollView>(R.id.notifAppChipsScroll)
        val chipsBox = v.findViewById<LinearLayout>(R.id.notifAppChips)

        // 当前显示的 Tab："active" 或 "history"
        var currentTab = "active"
        // 当前选中的应用筛选（null = 全部）
        var filterPkg: String? = null
        // 包名 → 应用显示名缓存（getApplicationInfo 不便宜，别每行都查）
        val appLabelCache = HashMap<String, String>()

        // refresh 需要调用下面的 buildAppChips，而 buildAppChips 的点击回调又需要调用 refresh ——
        // Kotlin 的局部函数只能"先声明后用"，互相调用会 Unresolved reference，
        // 所以用函数变量做前向声明（赋值在下面 refresh 定义处）。
        var refresh: () -> Unit = {}

        fun appLabel(pkg: String): String {
            appLabelCache[pkg]?.let { return it }
            val name = try {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(ai).toString()
            } catch (_: Exception) {
                pkg.substringAfterLast('.')   // 查不到就用包名末段，别显示一长串
            }
            appLabelCache[pkg] = name
            return name
        }

        /** 按应用聚合出筛选按钮；数量多的排前面，选中的高亮。 */
        fun buildAppChips(sourceList: List<ConnectionManager.NotificationItem>) {
            chipsBox.removeAllViews()
            val counts = LinkedHashMap<String, Int>()
            for (it in sourceList) counts[it.packageName] = (counts[it.packageName] ?: 0) + 1
            // 选中的应用已经没有通知了（比如刷新后消失）→ 回到"全部"，否则会看到空列表
            if (filterPkg != null && !counts.containsKey(filterPkg)) filterPkg = null
            chipsScroll.visibility = if (counts.size <= 1) View.GONE else View.VISIBLE

            fun addChip(text: String, pkg: String?) {
                val b = Button(this)
                b.text = text
                b.textSize = 12f
                b.isAllCaps = false
                val selected = (pkg == filterPkg)
                // 通知分类（应用筛选条）：圆角 + M3 主题配色。
                // 背景/文字/描边全部引用主题变量，不硬编码颜色。
                //
                // ⚠️ 选中态底色必须是 `?attr/colorPrimary`，**不能**用 AppBackground.accent。
                // 全局规矩：按钮底色只有一个色源 = colorPrimary（#A9C7FF）；
                // accent 的定位是「点击 / 选中反馈颜色」（底栏指示块、选中图标、
                // 主题色预览色块），拿它刷按钮底会跟设置页那排色块走偏 ——
                // 这正是用户报的「显示通知分类的那个组件主题不对」。
                //
                //   选中   = colorPrimary 底 + 黑字；
                //   未选中 = colorSurfaceContainerHigh 底 + colorOnSurface 文字 + outline 描边。
                // M3 下 Button 是 MaterialButton，自绘背景，用 backgroundTintList + cornerRadius，
                // 不能靠 setBackgroundColor（会被 tint 覆盖）。
                val primary = resolveAttrColor(com.google.android.material.R.attr.colorPrimary)
                val onPrimary = 0xFF000000.toInt()
                val bgUnsel = resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)
                val fgUnsel = resolveAttrColor(com.google.android.material.R.attr.colorOnSurface)
                val strokeUnsel = resolveAttrColor(com.google.android.material.R.attr.colorOutline)
                b.applySolidStyle(
                    bgColor = if (selected) primary else bgUnsel,
                    textColor = if (selected) onPrimary else fgUnsel
                )
                if (b is com.google.android.material.button.MaterialButton) {
                    b.cornerRadius = dp(18)
                    b.strokeWidth = if (selected) 0 else dp(1)
                    if (!selected) {
                        b.strokeColor = android.content.res.ColorStateList.valueOf(strokeUnsel)
                    }
                }
                b.setPadding(26, 4, 26, 4)
                b.setOnClickListener { filterPkg = pkg; refresh() }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.rightMargin = 8
                chipsBox.addView(b, lp)
            }
            addChip("全部(${sourceList.size})", null)
            for (e in counts.entries.sortedByDescending { it.value }) {
                addChip("${appLabel(e.key)}(${e.value})", e.key)
            }
        }

        v.findViewById<Button>(R.id.btnNotifWhitelist)?.setOnClickListener {
            showNotificationBlacklistDialog()
        }

        fun checkPermissionAndTrigger() {
            // 仅更新 UI 显示权限状态，不自动触发跳转或重绑
            val enabled = ConnectionManager.isNotificationListenerEnabled()
            if (enabled) {
                if (NotificationListener.instance == null) {
                    permissionBar.visibility = View.VISIBLE
                    permissionText.text = "权限已开启但服务未连接，请关闭再重新开启「PhoneHub」开关"
                    btnPermission.text = "去重新开启"
                } else {
                    permissionBar.visibility = View.GONE
                }
            } else {
                permissionBar.visibility = View.VISIBLE
                permissionText.text = "通知监听权限未开启，无法获取通知"
                btnPermission.text = "去开启"
            }
        }

        refresh = {
            val q = filterEdit?.text?.toString()?.trim()?.lowercase() ?: ""
            val sourceList = if (currentTab == "active") activeNotifItems else notifHistoryItems
            buildAppChips(sourceList)
            var filtered: List<ConnectionManager.NotificationItem> = sourceList
            if (filterPkg != null) filtered = filtered.filter { it.packageName == filterPkg }
            if (q.isNotEmpty()) {
                filtered = filtered.filter {
                    // 搜索同时匹配：应用显示名 / 包名 / 标题 / 正文（用户想找"微信"不该只能打包名）
                    appLabel(it.packageName).lowercase().contains(q) ||
                    it.packageName.lowercase().contains(q) ||
                    it.title.lowercase().contains(q) ||
                    it.text.lowercase().contains(q)
                }
            }
            val targetList = if (currentTab == "active") activeList else historyList
            if (filtered.isEmpty()) {
                empty.visibility = View.VISIBLE
                empty.text = when {
                    sourceList.isEmpty() -> "无通知"
                    filterPkg != null -> "「${appLabel(filterPkg!!)}」无通知"
                    else -> "无匹配结果"
                }
                targetList.adapter = null
            } else {
                empty.visibility = View.GONE
                val displays = filtered.map {
                    "${it.title}\n${it.text}\n[${appLabel(it.packageName)}] ${SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it.timestamp))}"
                }
                targetList.adapter = ArrayAdapter(this, R.layout.item_simple_list, displays)
            }
        }

        // Tab 切换
        // 两态配色都必须走 backgroundTintList：
        //   选中 = 主题亮色底 + 黑字；未选中 = 深色容器底 + 浅字。
        // 原来选中态把文字设成白色，而按钮底是 applyDarkTheme 给的浅蓝 #A9C7FF
        // —— 白字配浅底根本看不清；未选中的浅灰字同样压在浅蓝底上，两个态都是浅底浅字。
        fun styleNotifTabs(which: String) {
            val selBg = resolveAttrColor(com.google.android.material.R.attr.colorPrimary)
            val unselBg = resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)
            val unselFg = resolveAttrColor(android.R.attr.textColorPrimary)
            btnActiveTab?.applySolidStyle(
                if (which == "active") selBg else unselBg,
                if (which == "active") 0xFF000000.toInt() else unselFg
            )
            btnHistoryTab?.applySolidStyle(
                if (which == "history") selBg else unselBg,
                if (which == "history") 0xFF000000.toInt() else unselFg
            )
        }

        btnActiveTab?.setOnClickListener {
            currentTab = "active"
            activeList.visibility = View.VISIBLE
            historyList.visibility = View.GONE
            styleNotifTabs("active")
            refresh()
        }
        btnHistoryTab?.setOnClickListener {
            currentTab = "history"
            activeList.visibility = View.GONE
            historyList.visibility = View.VISIBLE
            styleNotifTabs("history")
            refresh()
        }
        // 默认选中"当前通知"Tab
        btnActiveTab.callOnClick()

        btnPermission?.setOnClickListener {
            try {
                val intent = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            } catch (e: Exception) {
                Toast.makeText(this, "无法打开设置", Toast.LENGTH_SHORT).show()
            }
        }

        btnRefresh?.setOnClickListener {
            // 刷新时清空当前通知列表，手机端会重新发送全部活动通知
            activeNotifItems.clear()
            checkPermissionAndTrigger()
            NotificationListener.instance?.reportAllActiveNotifications()
            refresh()
            val enabled = ConnectionManager.isNotificationListenerEnabled()
            val connected = NotificationListener.instance != null
            when {
                !enabled -> Toast.makeText(this, "通知权限未开启，请先开启", Toast.LENGTH_SHORT).show()
                !connected -> Toast.makeText(this, "服务未连接，请关闭再重新开启权限开关", Toast.LENGTH_LONG).show()
                else -> Toast.makeText(this, "已刷新", Toast.LENGTH_SHORT).show()
            }
        }

        filterEdit?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { refresh() }
            override fun afterTextChanged(s: Editable?) {}
        })

        activeList.post {
            checkPermissionAndTrigger()
            refresh()
        }

        lifecycleScope.launch {
            ConnectionManager.notifications.collect { item ->
                val key = notifKey(item)
                // 更新当前通知列表（替换同 key 的旧通知，新通知插入最前面）
                val existingIdx = activeNotifItems.indexOfFirst { notifKey(it) == key }
                if (existingIdx >= 0) {
                    activeNotifItems[existingIdx] = item
                } else {
                    activeNotifItems.add(0, item)
                }
                // 历史记录：只追加不重复的新通知
                if (notifHistoryItems.none { notifKey(it) == key }) {
                    notifHistoryItems.add(0, item)
                    if (notifHistoryItems.size > 200) {
                        notifHistoryItems.removeAt(notifHistoryItems.size - 1)
                    }
                }
                refresh()
            }
        }
        return v
    }

    // ============================== 文件管理 ==============================

    private var pcCurPath = "C:\\"
    private var pcInDrives = true
    // 远程文件管理页的「返回上一级」实现（页面构建时赋值）。
    // 返回 true = 已在本页内处理，系统返回键不该退出页面。
    private var pcNavUpAction: (() -> Boolean)? = null
    // 「手机点名下载电脑文件」时记下 文件名 → 电脑侧路径，传输完成后写进历史，
    // 供长按记录「重新下载」用（PC 发文件只带文件名，不带路径）。
    private val pendingPcPaths = HashMap<String, String>()
    private var currentPcDrives = listOf<ConnectionManager.PcDriveInfo>()

    private fun showConfirmDialog(title: String, message: String, onConfirm: () -> Unit) {
        // 需求：弹窗必须跟随当前主题。平台 android.app.AlertDialog 走系统对话框主题，
        // 在 M3 下按钮/文字色不跟主题走 —— 统一换成 MaterialAlertDialogBuilder。
        com.google.android.material.dialog.MaterialAlertDialogBuilder(
            this, com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog
        )
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("确定") { _, _ -> onConfirm() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showInputDialog(title: String, hint: String, initial: String, onConfirm: (String) -> Unit) {
        val input = EditText(this)
        input.setText(initial)
        input.hint = hint
        input.setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
        input.setHintTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
        com.google.android.material.dialog.MaterialAlertDialogBuilder(
            this, com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog
        )
            .setTitle(title)
            .setView(input)
            .setPositiveButton("确定") { _, _ -> onConfirm(input.text.toString()) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showInfoDialog(title: String, message: String) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(
            this, com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog
        )
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("确定", null)
            .show()
    }

    private fun getFileManagerView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        // 标题
        val title = TextView(this).apply {
            text = "远程文件管理"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(title)

        // 汇总当前文件列表供操作菜单使用（磁盘视图时不适用）
        var currentPcFiles = mutableListOf<ConnectionManager.PcFileInfo>()

        // 路径栏：上级 / 刷新 / 排序 / 操作（默认禁用）
        val pathRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            roundedBg(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val btnUp = Button(this).apply {
            text = "上级"
            applyDarkTheme()
        }
        val btnRefresh = Button(this).apply {
            text = "刷新"
            applyDarkTheme()
        }
        val btnSort = Button(this).apply {
            text = "排序"
            applyDarkTheme()
        }
        val btnOp = Button(this).apply {
            text = "操作"
            applyDarkTheme(primary = true)
            isEnabled = false
        }
        val pathTv = TextView(this).apply {
            id = R.id.fmPath
            text = pcCurPath
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            textSize = 12f
            setPadding(dp(8), 0, dp(8), 0)
            gravity = Gravity.CENTER_VERTICAL
        }
        pathRow.addView(btnUp, LinearLayout.LayoutParams(dp(60), dp(40)))
        pathRow.addView(btnRefresh, LinearLayout.LayoutParams(dp(60), dp(40)))
        pathRow.addView(btnSort, LinearLayout.LayoutParams(dp(60), dp(40)))
        pathRow.addView(btnOp, LinearLayout.LayoutParams(dp(60), dp(40)))
        pathRow.addView(pathTv, LinearLayout.LayoutParams(0, dp(40), 1f))
        root.addView(pathRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        // 文件列表（单击目录进入、单击文件弹出操作菜单；已按需求去掉多选框）
        val list = ListView(this)
        val empty = TextView(this).apply {
            id = R.id.fmEmpty
            text = "暂无内容"
            setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            textSize = 13f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0
        ).apply { weight = 1f })
        root.addView(empty)

        var sortMode = 0 // 0=名称, 1=大小, 2=修改时间

        fun applySort(): List<ConnectionManager.PcFileInfo> {
            val cmp = when (sortMode) {
                1 -> compareBy<ConnectionManager.PcFileInfo> { !it.isDir }.thenByDescending { it.size }
                2 -> compareBy<ConnectionManager.PcFileInfo> { !it.isDir }.thenByDescending { it.modified }
                else -> compareBy<ConnectionManager.PcFileInfo> { !it.isDir }.thenBy { it.name.lowercase() }
            }
            return currentPcFiles.sortedWith(cmp)
        }

        // 多选已移除：批量「操作」按钮不再需要，隐藏（单击文件直接弹单项操作菜单）
        btnOp.visibility = View.GONE

        fun renderPcList(files: List<ConnectionManager.PcFileInfo>) {
            if (files.isEmpty()) {
                empty.visibility = View.VISIBLE
                empty.text = "空目录"
                list.adapter = null
                return
            }
            empty.visibility = View.GONE
            // 自定义行：图标 + 名称 + 大小，文字色跟随主题。
            list.adapter = object : android.widget.BaseAdapter() {
                override fun getCount() = files.size
                override fun getItem(position: Int): Any = files[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup?): View {
                    val f = files[position]
                    val row = android.widget.LinearLayout(this@MainActivity).apply {
                        orientation = android.widget.LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(8), dp(10), dp(8), dp(10))
                    }
                    val iv = android.widget.ImageView(this@MainActivity).apply {
                        setImageResource(fileIconRes(f.name, f.isDir))
                        setColorFilter(resolveAttrColor(android.R.attr.textColorPrimary))
                    }
                    row.addView(iv, android.widget.LinearLayout.LayoutParams(dp(24), dp(24)))
                    val tv = TextView(this@MainActivity).apply {
                        text = if (f.isDir) "${f.name}/" else f.name
                        textSize = 14f
                        setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                        setPadding(dp(10), 0, 0, 0)
                    }
                    row.addView(tv, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    val sz = TextView(this@MainActivity).apply {
                        text = if (f.isDir) "目录" else formatSize(f.size)
                        textSize = 12f
                        setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
                    }
                    row.addView(sz)
                    return row
                }
            }
        }

        // 电脑文件浏览逻辑
        fun refreshPcFiles() {
            pcInDrives = false
            pathTv.text = pcCurPath
            empty.visibility = View.VISIBLE
            empty.text = "正在加载..."
            list.adapter = null
            ConnectionManager.fetchPcFiles(pcCurPath) { files, _ ->
                currentPcFiles = files.toMutableList()
                renderPcList(applySort())
            }
        }

        fun refreshPcDrives() {
            pcInDrives = true
            pathTv.text = "我的电脑"
            currentPcFiles = mutableListOf<ConnectionManager.PcFileInfo>()
            empty.visibility = View.VISIBLE
            empty.text = "正在加载磁盘列表..."
            list.adapter = null
            ConnectionManager.fetchPcDrives { drives ->
                currentPcDrives = drives
                if (drives.isEmpty()) {
                    empty.visibility = View.VISIBLE
                    empty.text = "未获取到磁盘信息"
                    list.adapter = null
                } else {
                    empty.visibility = View.GONE
                    val displays = drives.map {
                        // 走 FTP 拿不到容量（total=0）时只显示盘符，别显示"总计 0.0 GB"误导人
                        if (it.total > 0) {
                            val totalGb = it.total / (1024.0 * 1024.0 * 1024.0)
                            val freeGb = it.free / (1024.0 * 1024.0 * 1024.0)
                            "${it.name}  [磁盘]\n总计: %.1f GB  可用: %.1f GB".format(totalGb, freeGb)
                        } else {
                            "${it.name}  [磁盘]"
                        }
                    }
                    list.adapter = ArrayAdapter(this, R.layout.item_simple_list, displays)
                    // 注意：这里**不要**再设 list.onItemClickListener。
                    // 列表的点击统一由下方那个处理器负责（按 pcInDrives 分支 + 越界保护）。
                    // 曾经在此处又设了一个直接用 drives[pos] 的监听器，它会覆盖统一处理器；
                    // 而 refreshPcFiles() 又不会把它清掉 → 在文件列表里点第 N 行时拿 N 去索引
                    // 磁盘数组，直接 IndexOutOfBoundsException 闪退（Index: 5, Size: 5）。
                }
            }
        }

        // 排序菜单
        btnSort.setOnClickListener {
            val sorted = applySort()
            renderPcList(sorted)
            sortMode = (sortMode + 1) % 3
            val label = when (sortMode) { 1 -> "按大小" 2 -> "按修改时间" else -> "按名称" }
            Toast.makeText(this, "排序: $label", Toast.LENGTH_SHORT).show()
        }

        // 单个文件的弹出操作菜单（原批量「操作」菜单改为此处，随点随弹）
        fun showPcFileMenu(file: ConnectionManager.PcFileInfo) {
            val sel = listOf(file)
            val destDir = pcCurPath

            // 锚点挂在列表上：btnOp 已经 setVisibility(GONE)，拿一个隐藏控件当锚点
            // 在部分 ROM 上会让弹窗位置错乱甚至弹不出来
            val popup = android.widget.PopupMenu(this, list)
            popup.menu.add("打开（下载后自动打开）")
            popup.menu.add("下载")
            popup.menu.add("删除")
            popup.menu.add("重命名")
            popup.menu.add("属性")
            popup.menu.add("复制到")
            popup.setOnMenuItemClickListener { item ->
                val label = item.title.toString()
                when (label) {
                    "打开（下载后自动打开）" -> {
                        val f = sel.firstOrNull() ?: return@setOnMenuItemClickListener true
                        val filePath = pcCurPath.trimEnd('\\') + "\\" + f.name
                        pendingPcPaths[f.name] = filePath   // 记下电脑侧路径，供历史「重新下载」
                        // 走文件传输通道：有进度、进传输历史、收完自动用系统默认应用打开
                        ConnectionManager.requestPcFile(filePath, openAfter = true)
                        Toast.makeText(this@MainActivity, "正在从电脑接收 ${f.name}…", Toast.LENGTH_SHORT).show()
                    }
                    "下载" -> {
                        sel.forEach {
                            val p = pcCurPath.trimEnd('\\') + "\\" + it.name
                            pendingPcPaths[it.name] = p
                            ConnectionManager.requestPcFile(p)
                        }
                        Toast.makeText(this@MainActivity, "正在从电脑接收 ${sel.size} 个文件…", Toast.LENGTH_SHORT).show()
                    }
                    "删除" -> {
                        val names = sel.joinToString("、") { it.name }
                        showConfirmDialog("删除", "确定删除选中的 ${sel.size} 项？\n$names") {
                            sel.forEach {
                                ConnectionManager.pcFileDelete(pcCurPath.trimEnd('\\') + "\\" + it.name) { ok, msg ->
                                    runOnUiThread {
                                        if (!ok) Toast.makeText(this@MainActivity, "删除失败: $msg", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                            refreshPcFiles()
                        }
                    }
                    "重命名" -> {
                        val f = sel.firstOrNull() ?: return@setOnMenuItemClickListener true
                        showInputDialog("重命名", "输入新名称", f.name) { newName ->
                            if (newName.isNotBlank() && newName != f.name) {
                                ConnectionManager.pcFileRename(pcCurPath.trimEnd('\\') + "\\" + f.name, newName) { ok, msg ->
                                    runOnUiThread {
                                        Toast.makeText(this@MainActivity, if (ok) "重命名成功" else "重命名失败: $msg", Toast.LENGTH_SHORT).show()
                                        refreshPcFiles()
                                    }
                                }
                            }
                        }
                    }
                    "属性" -> {
                        val f = sel.firstOrNull() ?: return@setOnMenuItemClickListener true
                        ConnectionManager.pcFileInfo(pcCurPath.trimEnd('\\') + "\\" + f.name) { info ->
                            runOnUiThread {
                                if (info == null) {
                                    Toast.makeText(this@MainActivity, "获取属性失败", Toast.LENGTH_SHORT).show()
                                } else {
                                    val type = if (info["is_dir"] == "true") "文件夹" else (if (info["ext"].isNullOrEmpty()) "文件" else info["ext"] + " 文件")
                                    val sizeStr = if (info["is_dir"] == "true") "-" else formatSize(info["size"]?.toLongOrNull() ?: 0L)
                                    val ctime = info["created"]?.toLongOrNull()?.let { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(it * 1000)) } ?: "-"
                                    val mtime = info["modified"]?.toLongOrNull()?.let { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(it * 1000)) } ?: "-"
                                    val content = "名称: ${info["name"]}\n类型: $type\n大小: $sizeStr\n创建时间: $ctime\n修改时间: $mtime"
                                    showInfoDialog("属性", content)
                                }
                            }
                        }
                    }
                    "复制到" -> {
                        // 弹出目录输入（以当前目录为默认目标）
                        showInputDialog("复制到", "输入目标目录", destDir) { input ->
                            val target = input.ifBlank { destDir }
                            sel.forEach {
                                ConnectionManager.pcFileCopy(pcCurPath.trimEnd('\\') + "\\" + it.name, target) { ok, msg ->
                                    runOnUiThread {
                                        if (!ok) Toast.makeText(this@MainActivity, "复制失败: $msg", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                    }
                }
                true
            }
            popup.show()
        }

        // 列表点击：目录进入，文件弹出单项操作菜单（多选模式已移除）
        list.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
            if (pcInDrives) {
                if (currentPcDrives.isNotEmpty() && pos < currentPcDrives.size) {
                    pcCurPath = currentPcDrives[pos].name
                    pcInDrives = false
                    refreshPcFiles()
                }
                return@OnItemClickListener
            }
            val sorted = applySort()
            if (pos < sorted.size) {
                val f = sorted[pos]
                if (f.isDir) {
                    pcCurPath = pcCurPath.trimEnd('\\') + "\\" + f.name
                    refreshPcFiles()
                } else {
                    showPcFileMenu(f)
                }
            }
        }

        // 返回上一级：按钮和**系统返回键**共用这一套逻辑。
        // 返回 true 表示已在本页内处理完（系统返回键不该退出页面）。
        fun goUpOneLevel(): Boolean {
            if (pcInDrives) return false      // 已在"我的电脑"，交给默认返回（回首页）
            val trimmed = pcCurPath.trimEnd('\\', '/')
            if (trimmed.length <= 3 && trimmed.isNotEmpty() && trimmed[1] == ':') {
                refreshPcDrives()
                return true
            }
            val lastSlash = trimmed.lastIndexOf('\\')
            val parent = when {
                lastSlash > 2 -> trimmed.substring(0, lastSlash)
                lastSlash == 2 -> trimmed.substring(0, 3)
                else -> null
            }
            if (parent != null) {
                pcCurPath = parent
                refreshPcFiles()
            } else {
                refreshPcDrives()
            }
            return true
        }
        pcNavUpAction = { goUpOneLevel() }

        // 上级
        btnUp.setOnClickListener { goUpOneLevel() }

        // 刷新
        btnRefresh.setOnClickListener {
            if (pcInDrives) refreshPcDrives() else refreshPcFiles()
        }

        // 初始加载
        list.post { refreshPcDrives() }
        return root
    }

    /**
     * 文件类型 -> 简单符号图标资源（与主页图标同一套线性风格）。
     * 原来的 emoji 图标在不同 ROM 上渲染差异极大、还带彩色，和全局风格冲突。
     */
    private fun fileIconRes(name: String, isDir: Boolean): Int {
        if (isDir) return R.drawable.ic_ph_folder
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "apk" -> R.drawable.ic_ph_apk
            "zip", "rar", "7z" -> R.drawable.ic_ph_zip
            "jpg", "jpeg", "png", "gif", "bmp", "webp" -> R.drawable.ic_ph_image
            "mp4", "avi", "mkv", "mov" -> R.drawable.ic_ph_video
            "mp3", "wav", "flac", "aac", "ogg" -> R.drawable.ic_ph_audio
            "txt", "log", "md", "pdf", "doc", "docx", "xls", "xlsx" -> R.drawable.ic_ph_doc
            else -> R.drawable.ic_ph_file
        }
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes >= 1024 * 1024 * 1024 -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
            bytes >= 1024 -> "%d KB".format(bytes / 1024)
            else -> "$bytes B"
        }
    }

    /**
     * 打开刚接收完的文件（「下载并打开」用）。
     *
     * 关键点：**类型要从文件名后缀推**。以前是 FTP 直连下载、MIME 写死成
     * application/octet-stream，系统因此找不到合适应用，只能弹一堆无关选项。
     */
    private fun openReceivedFile(uri: android.net.Uri) {
        try {
            val name = uri.lastPathSegment ?: ""
            val ext = name.substringAfterLast('.', "").lowercase()
            val mime = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "没有可打开该文件的应用（${e.message}）", Toast.LENGTH_SHORT).show()
        }
    }

    // ============================== APK 安装 ==============================

    @Suppress("DEPRECATION")
    private fun getApkInstallView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_apk_install, null)
        v.findViewById<Button>(R.id.btnApkPick)?.applyDarkTheme(primary = true)
        v.findViewById<Button>(R.id.btnApkInstallLast)?.applyDarkTheme()
        val list = v.findViewById<ListView>(R.id.apkList)
        val empty = v.findViewById<TextView>(R.id.apkEmpty)

        v.findViewById<Button>(R.id.btnApkPick)?.setOnClickListener {
            val intent = Intent(Intent.ACTION_GET_CONTENT)
            intent.type = "application/vnd.android.package-archive"
            startActivityForResult(Intent.createChooser(intent, "选择 APK"), SELECT_APK_CODE)
        }
        v.findViewById<Button>(R.id.btnApkInstallLast)?.setOnClickListener {
            val dir = File(getExternalFilesDir(null), "Received")
            val apk = dir.listFiles { f -> f.name.endsWith(".apk") }
                ?.sortedByDescending { it.lastModified() }?.firstOrNull()
            if (apk != null) {
                installApk(apk)
            } else {
                Toast.makeText(this, "暂无接收的 APK", Toast.LENGTH_SHORT).show()
            }
        }
        // 列出已接收的 APK
        val dir = File(getExternalFilesDir(null), "Received")
        val apks = dir.listFiles { f -> f.name.endsWith(".apk") }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()
        if (apks.isEmpty()) {
            empty.visibility = View.VISIBLE
            list.adapter = null
        } else {
            empty.visibility = View.GONE
            val names = apks.map { "${it.name}\n${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(it.lastModified()))}" }
            list.adapter = ArrayAdapter(this, R.layout.item_simple_list, names)
            list.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
                installApk(apks[pos])
            }
        }
        return v
    }

    private fun installApk(file: File) {
        try {
            val intent = Intent(Intent.ACTION_VIEW)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file
            )
            intent.setDataAndType(uri, "application/vnd.android.package-archive")
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "无法安装 APK: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    // ============================== 应用管理 ==============================

    private fun getAppManagerView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_app_manager, null)
        v.findViewById<Button>(R.id.btnAppRefresh)?.applyDarkTheme(primary = true)
        val list = v.findViewById<ListView>(R.id.appList)
        val empty = v.findViewById<TextView>(R.id.appEmpty)
        val filter = v.findViewById<EditText>(R.id.appFilter)

        fun refresh() {
            val pm = packageManager
            val infos = pm.getInstalledApplications(0).sortedBy {
                pm.getApplicationLabel(it).toString().lowercase()
            }
            val q = filter.text?.toString()?.lowercase() ?: ""
            val filtered = infos.filter {
                q.isEmpty() ||
                pm.getApplicationLabel(it).toString().lowercase().contains(q) ||
                it.packageName.lowercase().contains(q)
            }
            if (filtered.isEmpty()) {
                empty.visibility = View.VISIBLE
                list.adapter = null
            } else {
                empty.visibility = View.GONE
                val displays = filtered.map {
                    val label = pm.getApplicationLabel(it).toString()
                    val sys = if ((it.flags and ApplicationInfo.FLAG_SYSTEM) != 0) "[系统]" else ""
                    "$label $sys\n${it.packageName}"
                }
                list.adapter = ArrayAdapter(this, R.layout.item_simple_list, displays)
                list.onItemLongClickListener = android.widget.AdapterView.OnItemLongClickListener { _, _, pos, _ ->
                    val pkg = filtered[pos].packageName
                    val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg"))
                    startActivity(intent)
                    true
                }
            }
        }
        v.findViewById<Button>(R.id.btnAppRefresh)?.setOnClickListener { refresh() }
        filter.setOnEditorActionListener { _, _, _ -> refresh(); true }
        list.post { refresh() }
        return v
    }

    // ============================== 电源管理 ==============================

    private fun getPowerView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_power, null)
        v.findViewById<Button>(R.id.btnPowerShutdown)?.applyDarkTheme(primary = true)
        v.findViewById<Button>(R.id.btnPowerReboot)?.applyDarkTheme(primary = true)
        v.findViewById<Button>(R.id.btnPowerHibernate)?.applyDarkTheme()
        v.findViewById<Button>(R.id.btnPowerLock)?.applyDarkTheme()
        v.findViewById<Button>(R.id.btnPowerCancel)?.applyDarkTheme()

        v.findViewById<Button>(R.id.btnPowerShutdown)?.setOnClickListener {
            showPowerCountdown("关机", "shutdown")
        }
        v.findViewById<Button>(R.id.btnPowerReboot)?.setOnClickListener {
            showPowerCountdown("重启", "reboot")
        }
        v.findViewById<Button>(R.id.btnPowerHibernate)?.setOnClickListener {
            ConnectionManager.sendPowerCommand("hibernate", 0L)
            Toast.makeText(this, "已发送休眠指令", Toast.LENGTH_SHORT).show()
        }
        v.findViewById<Button>(R.id.btnPowerLock)?.setOnClickListener {
            ConnectionManager.sendPowerCommand("lock", 0L)
            Toast.makeText(this, "已发送锁定指令", Toast.LENGTH_SHORT).show()
        }
        v.findViewById<Button>(R.id.btnPowerCancel)?.setOnClickListener {
            ConnectionManager.sendPowerCommand("cancel", 0L)
            Toast.makeText(this, "已发送取消指令", Toast.LENGTH_SHORT).show()
        }
        return v
    }

    private fun showPowerCountdown(label: String, cmd: String) {
        val v = LayoutInflater.from(this).inflate(R.layout.dialog_power_countdown, null)
        v.findViewById<Button>(R.id.btnPowerCancel).applyDarkTheme(primary = true)
        val title = v.findViewById<TextView>(R.id.powerTitle)
        val countdown = v.findViewById<TextView>(R.id.powerCountdownText)
        val progress = v.findViewById<ProgressBar>(R.id.powerProgressBar)
        title.text = "电脑即将$label"
        progress.max = 30
        progress.progress = 30

        val dialog = AlertDialog.Builder(this).setView(v).setCancelable(false).create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()

        ConnectionManager.sendPowerCommand(cmd, 30_000L)

        val timer = object : CountDownTimer(30_000L, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                val sec = (millisUntilFinished / 1000).toInt()
                countdown.text = sec.toString()
                progress.progress = sec
            }
            override fun onFinish() {
                countdown.text = "0"
                dialog.dismiss()
                Toast.makeText(this@MainActivity, "$label 指令已发送", Toast.LENGTH_SHORT).show()
            }
        }.start()

        v.findViewById<Button>(R.id.btnPowerCancel).setOnClickListener {
            timer.cancel()
            ConnectionManager.sendPowerCommand("cancel", 0L)
            dialog.dismiss()
            Toast.makeText(this, "已取消$label", Toast.LENGTH_SHORT).show()
        }
    }

    // ============================== 推送网页 ==============================

    private fun getPushWebView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_push_web, null)
        v.findViewById<Button>(R.id.btnPushUrlPc)?.applyDarkTheme(primary = true)
        val urlInput = v.findViewById<EditText>(R.id.urlInput)
        val list = v.findViewById<ListView>(R.id.urlHistoryList)

        // 首次进入时从 SharedPreferences 加载历史
        if (urlHistory.isEmpty()) loadUrlHistory()

        fun refreshHistory() {
            if (urlHistory.isEmpty()) {
                list.adapter = null
            } else {
                // 显示方向标签 + URL + 时间
                val displays = urlHistory.map {
                    val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it.timestamp))
                    "[${it.direction}] ${it.url}\n$time"
                }
                list.adapter = ArrayAdapter(this, R.layout.item_simple_list, displays)
                list.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
                    urlInput.setText(urlHistory[pos].url)
                }
            }
        }
        list.post { refreshHistory() }

        v.findViewById<Button>(R.id.btnPushUrlPc)?.setOnClickListener {
            var url = urlInput.text?.toString()?.trim() ?: ""
            if (url.isEmpty()) {
                Toast.makeText(this, "请输入 URL", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                url = "https://$url"
            }
            // 按 project_memory 规定使用 Via 浏览器，不再指定 Edge；useEdge=false 让电脑用默认浏览器打开
            ConnectionManager.pushUrlToPc(url, false)
            // 手机 -> 电脑，方向标签 "电脑 <- 手机"
            addUrlHistory(url, "电脑 <- 手机")
            refreshHistory()
            Toast.makeText(this, "已发送到电脑", Toast.LENGTH_SHORT).show()
        }

        // 收集电脑推送过来的 URL，加入历史并标注方向 "电脑 -> 手机"
        lifecycleScope.launch {
            ConnectionManager.receivedUrl.collect { url ->
                if (url.isNotEmpty()) {
                    addUrlHistory(url, "电脑 -> 手机")
                    refreshUrlHistoryList()
                    Toast.makeText(this@MainActivity, "收到电脑推送 URL: $url", Toast.LENGTH_LONG).show()
                }
            }
        }

        // 收集电脑端发来的 URL 历史同步数据，合并到本地
        lifecycleScope.launch {
            ConnectionManager.urlHistorySync.collect { remoteHistory ->
                var changed = false
                for (item in remoteHistory) {
                    val url = item["url"] as? String ?: ""
                    val direction = item["direction"] as? String ?: ""
                    val timestamp = item["timestamp"] as? Long ?: 0L
                    if (url.isEmpty()) continue
                    // 去重：同 URL 同方向则跳过
                    val exists = urlHistory.any { it.url == url && it.direction == direction }
                    if (!exists) {
                        urlHistory.add(UrlHistoryItem(url, direction, timestamp))
                        changed = true
                    }
                }
                if (changed) {
                    // 按时间降序排序
                    urlHistory.sortByDescending { it.timestamp }
                    if (urlHistory.size > 50) urlHistory.subList(50, urlHistory.size).clear()
                    saveUrlHistory()
                    refreshUrlHistoryList()
                }
            }
        }
        return v
    }

    // ============================== 电脑声音（WebView 自动收听） ==============================

    /**
     * 电脑声音页：用 WebView 承载桌面端音频网页（http://<电脑>:4598/），
     * 关闭「需用户手势才能播放媒体」限制，实现打开即自动收听（无需手动点「开始」）。
     */
    // 说明：原 `getPcAudioWebView()`（独立「电脑声音」页）已删除 ——
    // 电脑声音已并入「远程控制」页，由 enablePcAudio() 创建并挂到后台容器，
    // 页面本身不再需要任何视图（封面/曲名走 JS 桥回传给原生控件）。

    private fun configurePcAudioWebView(web: WebView) {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            try {
                // API 17+：允许免用户手势自动播放音频/视频
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
                    mediaPlaybackRequiresUserGesture = false
                }
            } catch (_: Exception) {}
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pcAudioPageLoaded = true
                LogUtil.connI("[电脑声音] 网页加载完成: $url")
            }

            override fun onReceivedError(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
                error: android.webkit.WebResourceError?
            ) {
                // 只认主文档的失败；子资源（favicon 等）失败不算
                if (request?.isForMainFrame == true) {
                    pcAudioPageLoaded = false
                    LogUtil.connW("[电脑声音] 网页加载失败: ${request.url} " +
                            "code=${error?.errorCode} ${error?.description}")
                }
            }
        }
        // JS 桥：网页里的播放/暂停/上一曲/下一曲按钮调用它来控制手机端与电脑端
        web.addJavascriptInterface(PcAudioBridge(), "PcAudioBridge")
        web.setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
        // 打开即加载电脑声音网页（网页内 WebSocket 自动连、AudioContext 自动播放）
        // Cloudflare 隧道下音频网页端口（4598）不可达，此时返回 null，明确提示而不是白屏等超时
        val audioUrl = ConnectionManager.getPcAudioWebUrl()
        if (audioUrl == null) {
            LogUtil.connW("[电脑声音] 隧道方式取不到 4598 地址，无法加载网页")
            Toast.makeText(this, "当前隧道方式不支持电脑声音（根地址直连主端口，无法访问 4598）",
                Toast.LENGTH_LONG).show()
        } else {
            LogUtil.connI("[电脑声音] 加载网页: $audioUrl")
            web.loadUrl(audioUrl)
        }
    }

    /** 创建常驻后台容器（置于 mainContainer 之下被遮挡，但 WebView 仍挂载在窗口上继续出声） */
    private fun ensurePcAudioHost(): FrameLayout {
        if (pcAudioHost != null) return pcAudioHost!!
        val host = FrameLayout(this)
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ).apply { topMargin = dp(56) }
        rootFrame?.addView(host, 0, lp)
        pcAudioHost = host
        return host
    }

    /** 离开电脑声音页：把 WebView 移入后台容器，连接与播放均保持 */
    private fun reparentAudioWebViewToHost() {
        val web = pcAudioWebView ?: return
        val host = ensurePcAudioHost()
        (web.parent as? ViewGroup)?.removeView(web)
        host.addView(web, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
    }

    /** 通知栏「停止播放」→ 手机端停止收听（网页 AudioContext 静音/挂起） */
    fun stopPcAudioListening() {
        pcAudioWebView?.evaluateJavascript("if(window.pcAudioStop)pcAudioStop();") { _ -> }
        // 互斥标志**直接清掉**，不能只指望网页回调 setPlaying(false)：
        // 网页没回调（页面被回收/JS 没跑）时 isPcAudioWebPlaying() 会一直 true，
        // 投屏就被永久挡住。这里兜底，保证"停止收听 = 解除互斥"。
        ConnectionManager.setPcAudioWebPlaying(false)
        ConnectionManager.setPcAudioKeepAlive(false)
        pcAudioListening = false
        syncPcAudioSwitch()
    }

    /** 通知栏「开启播放」→ 手机端恢复收听 */
    fun startPcAudioListening() {
        val web = pcAudioWebView
        if (web == null) {
            // WebView 还没建（比如通知栏点了开启、但远程控制页还没打开过）→ 直接开一次收听
            enablePcAudio()
            return
        }
        web.evaluateJavascript("if(window.pcAudioStart)pcAudioStart();") { _ -> }
    }

    /** 把开关控件同步成当前收听状态（受 guard 保护，不会递归触发监听器） */
    private fun syncPcAudioSwitch() {
        val sw = pcAudioSwitchRef ?: return
        if (sw.isChecked == pcAudioListening) return
        pcAudioSwitchGuard = true
        sw.isChecked = pcAudioListening
        pcAudioSwitchGuard = false
    }

    /**
     * 打开「接收电脑声音」：首次会创建 WebView 并挂到后台容器。
     * 后台容器在 mainContainer 之下被遮挡 —— 界面上看不见（封面/曲名由原生控件显示），
     * 但保持挂载才能持续出声，切页面、退后台也不停。
     */
    private fun enablePcAudio(): Boolean {
        // 互斥（防啸叫）：投屏内录 + 手机外放电脑声音会自激
        if (PhoneHubMirrorService.instance?.isMirrorRunning() == true) {
            Toast.makeText(this, "投屏中无法收听电脑声音（防止啸叫），请先停止投屏",
                Toast.LENGTH_LONG).show()
            return false
        }
        // 隧道方式下访问不到音频端口（4598），明确提示，别让用户对着空页面等超时
        if (ConnectionManager.getPcAudioWebUrl() == null) {
            Toast.makeText(this, "当前隧道方式不支持电脑声音（无法访问 4598）",
                Toast.LENGTH_LONG).show()
            return false
        }
        var web = pcAudioWebView
        if (web == null) {
            web = WebView(this)
            pcAudioWebView = web
            pcAudioPageLoaded = false
            configurePcAudioWebView(web)   // 内部会加载音频网页
        } else {
            // 已有 WebView：上次可能没加载成功（当时隧道没通 / 页面被回收 / WebView 被系统回收过）。
            // 必须补一次 loadUrl —— 否则「关掉开关再打开」永远救不回来，
            // 表现就是"开关是开的、但桌面端连一条 HTTP 请求都收不到"。
            val want = ConnectionManager.getPcAudioWebUrl()
            if (want != null && (web.url != want || !pcAudioPageLoaded)) {
                LogUtil.connI("[电脑声音] 重新加载网页: $want（上次" +
                        (if (pcAudioPageLoaded) "已加载" else "未加载成功") + "）")
                web.loadUrl(want)
            }
        }
        val host = ensurePcAudioHost()
        if (web.parent !== host) {
            (web.parent as? ViewGroup)?.removeView(web)
            host.addView(web, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
        }
        web.evaluateJavascript("if(window.pcAudioStart)pcAudioStart();") { _ -> }
        // 收听期间常驻的「电脑声音」媒体通知（后台也保留）
        ConnectionManager.showPcMediaNotification()
        pcAudioListening = true
        syncPcAudioSwitch()
        return true
    }

    /** 关闭「接收电脑声音」 */
    private fun disablePcAudio() {
        stopPcAudioListening()
        ConnectionManager.cancelPcMediaNotification()
    }

    /** 网页 ↔ 原生 桥：网页按钮调用，用于同步播放状态与控制电脑媒体键 */
    private class PcAudioBridge : Any() {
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

    /** 刷新推送网页页面的历史列表显示 */
    private fun refreshUrlHistoryList() {
        pageCache[15]?.let { cv ->
            cv.findViewById<ListView>(R.id.urlHistoryList)?.let { lv ->
                if (urlHistory.isEmpty()) {
                    lv.adapter = null
                } else {
                    val displays = urlHistory.map {
                        val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it.timestamp))
                        "[${it.direction}] ${it.url}\n$time"
                    }
                    lv.adapter = ArrayAdapter(this, R.layout.item_simple_list, displays)
                }
            }
        }
    }

    // ============================== 设置 ==============================

    private fun getSettingsView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_settings, null)

        val etPawUrl = v.findViewById<EditText>(R.id.etPawUrl)
        val etPawToken = v.findViewById<EditText>(R.id.etPawToken)
        val btnSavePaw = v.findViewById<Button>(R.id.btnSavePaw)

        // 加载已保存的隧道配置（与开始页共用 ConnectionManager 的同一份存储）
        val pawUrlNow = ConnectionManager.getPawUrl()
        if (pawUrlNow.isNotBlank()) etPawUrl.setText(pawUrlNow)
        etPawToken.setText(ConnectionManager.getSecretToken())

        btnSavePaw?.applyDarkTheme(primary = true)
        btnSavePaw?.setOnClickListener {
            val url = etPawUrl.text.toString().trim()
            val token = etPawToken.text.toString().trim()
            if (url.isNotEmpty() && token.isNotEmpty()) {
                ConnectionManager.setPawConfig(url, token)
                Toast.makeText(this, "Cloudflare 隧道设置已保存", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "隧道地址和令牌不能为空", Toast.LENGTH_SHORT).show()
            }
        }

        v.findViewById<Button>(R.id.disconnectBtn2)?.applyDarkTheme()
        v.findViewById<Button>(R.id.disconnectBtn2)?.setOnClickListener {
            ConnectionManager.disconnect()
            updateSetupVisibility()
        }

        // 初始化连接信息为当前状态
        val state = ConnectionManager.connectionState.value
        val infoStatus = v.findViewById<TextView>(R.id.infoStatus)
        val infoChannel = v.findViewById<TextView>(R.id.infoChannel)
        val infoIp = v.findViewById<TextView>(R.id.infoIp)

        when (state) {
            ConnectionManager.ConnectionState.CONNECTED -> {
                infoStatus?.text = "状态: 已连接"
                infoStatus?.setTextColor(0xFF7BD88F.toInt())
            }
            ConnectionManager.ConnectionState.CONNECTING -> {
                infoStatus?.text = "状态: 连接中..."
                infoStatus?.setTextColor(0xFFFFB900.toInt())
            }
            else -> {
                infoStatus?.text = "状态: 未连接"
                infoStatus?.setTextColor(0xFFF2B8B5.toInt())
            }
        }

        val channel = ConnectionManager.currentChannel.value
        val channelName = when (channel) {
            ConnectionManager.ChannelType.WIFI -> "WiFi 直连"
            ConnectionManager.ChannelType.PAW -> "Cloudflare 隧道"
            ConnectionManager.ChannelType.ADB -> "adb通道"
            else -> "无"
        }
        infoChannel?.text = "通道: $channelName"
        
        infoIp?.text = "IP: ${ConnectionManager.getPcIp() ?: "未知"}"

        // 显示设置：是否出现在「最近任务」卡片堆叠里（默认关，改完立即生效）
        val swShowInRecents = v.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.swShowInRecents)
        val prefsRecents = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        swShowInRecents?.isChecked = prefsRecents.getBoolean(KEY_SHOW_IN_RECENTS, false)
        swShowInRecents?.setOnCheckedChangeListener { _, checked ->
            prefsRecents.edit().putBoolean(KEY_SHOW_IN_RECENTS, checked).apply()
            applyRecentsVisibility()
            Toast.makeText(
                this,
                if (checked) "已允许在后台任务中显示（切到最近任务即可看到）"
                else "已从后台任务中隐藏",
                Toast.LENGTH_SHORT
            ).show()
        }
        // 投屏调试信息开关（默认关）：控制投屏页那行长统计 + "N 秒没出帧"提示。
        // 值存在 PhoneHubMirrorService 的 mirror_prefs 里（服务启动时会读一次）。
        val swMirrorDebug = v.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.zWMirrorDebug)
        swMirrorDebug?.isChecked = PhoneHubMirrorService.getDebugInfo(this)
        swMirrorDebug?.setOnCheckedChangeListener { _, checked ->
            PhoneHubMirrorService.setDebugInfo(this, checked)
            Toast.makeText(
                this,
                if (checked) "已开启投屏调试信息（投屏页显示详细统计）"
                else "已关闭投屏调试信息",
                Toast.LENGTH_SHORT
            ).show()
        }

        // 「自动接收」开关（2026-10-20 从文件页挪到设置页）：开 = 电脑发来的文件直接下载，
        // 不弹「开始下载」；关 = 要手动点一下才开始。
        // ⚠️ 监听必须**先挂上再 setChecked**，否则 setChecked 会回调一次监听、
        //    在初始化时白写一遍存储（也容易在别处误触发 toast）。
        // ⚠️ 布局里是 MaterialSwitch，但 M3 继承自 CompoundButton，用同一个 R.id 即可。
        val swAutoRecv = v.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.zXAutoReceiveFile)
        swAutoRecv?.isChecked = ConnectionManager.isAutoReceiveEnabled()
        swAutoRecv?.setOnCheckedChangeListener { _, checked ->
            ConnectionManager.setAutoReceiveEnabled(this, checked)
            Toast.makeText(
                this,
                if (checked) "已开启自动接收：电脑发来的文件直接下载"
                else "已关闭自动接收：需要点「开始下载」",
                Toast.LENGTH_SHORT
            ).show()
        }

        // ===== 界面背景 =====
        AppBackground.load(this)
        val tvBgStatus = v.findViewById<TextView>(R.id.tvBgStatus)
        fun syncBgStatus() {
            tvBgStatus?.text = when (AppBackground.mode) {
                "solid" -> "当前：纯色"
                "grad" -> "当前：渐变"
                "image" -> "当前：图片"
                "blur" -> "当前：图片虚化"
                else -> "当前：默认"
            }
        }
        syncBgStatus()
        v.findViewById<Button>(R.id.btnBgSolid)?.setOnClickListener {
            AppBackground.mode = "solid"
            AppBackground.save(this); refreshBackground(); syncBgStatus()
        }
        v.findViewById<Button>(R.id.btnBgGrad)?.setOnClickListener {
            AppBackground.mode = "grad"
            AppBackground.save(this); refreshBackground(); syncBgStatus()
        }
        v.findViewById<Button>(R.id.btnBgImage)?.setOnClickListener {
            AppBackground.mode = "image"
            AppBackground.save(this); refreshBackground(); syncBgStatus()
        }
        v.findViewById<Button>(R.id.btnBgBlur)?.setOnClickListener {
            AppBackground.mode = "blur"
            AppBackground.save(this); refreshBackground(); syncBgStatus()
        }
        v.findViewById<Button>(R.id.btnBgPick)?.setOnClickListener {
            bgWantBlur = AppBackground.mode == "blur"
            try {
                bgImagePicker.launch("image/*")
            } catch (e: Exception) {
                Toast.makeText(this, "无法打开相册", Toast.LENGTH_SHORT).show()
            }
        }
        v.findViewById<Button>(R.id.btnBgReset)?.setOnClickListener {
            AppBackground.mode = "default"
            AppBackground.save(this); refreshBackground(); syncBgStatus()
        }
        // ===== 主题色（点击/选中反馈颜色）=====
        val accentColors = intArrayOf(
            0xFFA9C7FF.toInt(), 0xFFA78BFA.toInt(), 0xFF4ADE80.toInt(), 0xFFFB923C.toInt(),
            0xFFF472B6.toInt(), 0xFFF87171.toInt(), 0xFF22D3EE.toInt(), 0xFFFACC15.toInt()
        )
        val accentIds = intArrayOf(
            R.id.btnAccent0, R.id.btnAccent1, R.id.btnAccent2, R.id.btnAccent3,
            R.id.btnAccent4, R.id.btnAccent5, R.id.btnAccent6, R.id.btnAccent7
        )
        for (ai in accentColors.indices) {
            val ab = v.findViewById<Button>(accentIds[ai]) ?: continue
            ab.text = ""
            ab.markThemePaletteSwatch()
            // M3 主题会把 <Button> 换成 MaterialButton，它忽略 android:background，
            // 于是 8 个色块全被 tint 成同一个浅蓝。改用 backgroundTintList 才能显示真实主题色。
            ab.backgroundTintList = android.content.res.ColorStateList.valueOf(accentColors[ai])
            ab.setOnClickListener {
                AppBackground.accent = accentColors[ai]
                AppBackground.save(this)
                refreshBackground()
                // 需求：主题切换后不要弹提示条 / Toast
            }
        }

        // ===== 自定义取色器（任意颜色）=====
        // 需求：「颜色选择是可以选择任意颜色，通过拖拽一个取色器」。
        // 上面 8 个色块只能给固定颜色，这里用「色相 / 饱和度 / 明度」三条滑块覆盖整个色彩空间。
        // 后续需求：去掉「应用这个颜色」按钮，改成**拖动时实时生效**。
        // 实现要点：拖动过程中节流写盘 + 刷背景（每移动一格就写一次 SharedPreferences
        // 会让拖动卡顿，而且 applyTo 会全量重刷毛玻璃），松手时再强制刷一次保证最终值生效。
        val seekHue = v.findViewById<android.widget.SeekBar>(R.id.zToneHue)
        val seekSat = v.findViewById<android.widget.SeekBar>(R.id.zToneSat)
        val seekLum = v.findViewById<android.widget.SeekBar>(R.id.zToneLum)
        val viewPreview = v.findViewById<View>(R.id.zTonePreview)
        val tvHex = v.findViewById<TextView>(R.id.zToneHexText)

        // 打开设置页时用当前强调色初始化滑块（从 RGB 反推 HSV，避免跳到无关颜色）
        // ⚠️ 自己算 HSV，不依赖任何工具类：
        //     `android.graphics.Color` **没有** colorToHSL / colorToHSV，
        //     而 `androidx.core.graphics.ColorUtils` 这个项目里也没引入（Unresolved reference）。
        //     标准算法：max/min 求 V 与 S，色相按三段公式分情况。
        val initHsv = AppBackground.rgbToHsv(AppBackground.accent)
        seekHue?.progress = initHsv[0].toInt()
        seekSat?.progress = (initHsv[1] * 100).toInt()
        seekLum?.progress = (initHsv[2] * 100).toInt()

        fun currentTone(): Int = android.graphics.Color.HSVToColor(
            floatArrayOf(seekHue?.progress?.toFloat() ?: 0f,
                         (seekSat?.progress ?: 0) / 100f,
                         (seekLum?.progress ?: 0) / 100f)
        )

        fun paintTonePreview() {
            val c = currentTone()
            viewPreview?.background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(c)
            }
            tvHex?.text = String.format("#%06X", 0xFFFFFF and c)
            // 预览色值文字按取到的颜色自动反色（浅色配深字、深色配白字）
            tvHex?.setTextColor(AppBackground.autoFg(c))
            // 三条轨道的滑块染成当前色，所见即所得
            listOfNotNull(seekHue, seekSat, seekLum).forEach {
                it.progressTintList = android.content.res.ColorStateList.valueOf(c)
                it.thumbTintList = android.content.res.ColorStateList.valueOf(c)
            }
        }

        /** 把当前取到的颜色应用到整个 App，并落盘。 */
        fun applyTone() {
            val c = currentTone()
            if (AppBackground.accent == c) return
            AppBackground.accent = c
            AppBackground.save(this)
            // 只刷强调色相关控件，不走 refreshBackground()（那会连背景带毛玻璃全量重算，
            // 拖动时太重）。切换强调色原本就是这个函数该做的事。
            refreshAccentWidgets(rootFrame)
            for (vv in pageCache.values) refreshAccentWidgets(vv)
            // 上面的通用刷新会把按钮配色重置成单值（投屏页两个链路按钮的**禁用态灰**会丢），
            // 所以这里按当前配色再套一次（2026-10-24）。
            mirrorButtonsRefresh?.invoke()
            buildBottomBar()
        }
        paintTonePreview()

        val toneListener = object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                // 只在用户拖动时实时生效；setProgress 初始化时不触发应用
                if (!fromUser) { paintTonePreview(); return }
                paintTonePreview()
                applyTone()
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                paintTonePreview()
                applyTone()
            }
        }
        seekHue?.setOnSeekBarChangeListener(toneListener)
        seekSat?.setOnSeekBarChangeListener(toneListener)
        seekLum?.setOnSeekBarChangeListener(toneListener)

        // ===== 动画速度 =====
        // 拖动时实时预览文案；抬手才落盘。落盘后立即生效 ——
        // animScale() 每次取时长都现读 SharedPreferences，正在缓存的页面下次进场就用新值。
        val seekAnim = v.findViewById<android.widget.SeekBar>(R.id.seekAnimSpeed)
        val tvAnimSpeed = v.findViewById<TextView>(R.id.tvAnimSpeed)
        val prefsAnim = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        val savedScale = prefsAnim.getFloat(KEY_ANIM_SCALE, 1.0f).coerceIn(MIN_ANIM_SCALE, MAX_ANIM_SCALE)
        seekAnim?.progress = progressOfAnimScale(savedScale)
        tvAnimSpeed?.text = animScaleLabel(savedScale)
        seekAnim?.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                tvAnimSpeed?.text = animScaleLabel(animScaleOfProgress(progress))
            }
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                val scale = animScaleOfProgress(sb?.progress ?: progressOfAnimScale(savedScale))
                prefsAnim.edit().putFloat(KEY_ANIM_SCALE, scale).apply()
                Toast.makeText(
                    this@MainActivity,
                    "动画速度已设为 ${animScaleLabel(scale)}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        })

        return v
    }

    // ============================== 后台任务显示开关 ==============================

    /** 「在后台任务中显示本应用」的设置键。默认 false —— 与原来 excludeFromRecents 的行为一致。 */
    private val KEY_SHOW_IN_RECENTS = "show_in_recents"

    // ============================== 动画速度 ==============================

    /** 动画速度倍率（存 SharedPreferences，float）。默认 1.0×。 */
    private val KEY_ANIM_SCALE = "anim_scale"
    private val MIN_ANIM_SCALE = 0.5f
    private val MAX_ANIM_SCALE = 2.0f

    /** 滑动条进度 → 倍率。进度 0..15 映射到 0.5×..2.0×，步进 0.1×。 */
    private fun animScaleOfProgress(progress: Int): Float =
        (MIN_ANIM_SCALE + progress * 0.1f).coerceIn(MIN_ANIM_SCALE, MAX_ANIM_SCALE)

    /** 倍率 → 滑动条进度。 */
    private fun progressOfAnimScale(scale: Float): Int =
        ((scale - MIN_ANIM_SCALE) / 0.1f).toInt().coerceIn(0, 15)

    /** 倍率的展示文案。1.0× 额外标注「默认」。 */
    private fun animScaleLabel(scale: Float): String {
        val s = String.format(java.util.Locale.US, "%.1f×", scale)
        return if (kotlin.math.abs(scale - 1.0f) < 0.001f) "$s（默认）" else s
    }

    /**
     * 把 SwitchCompat/MaterialSwitch 的滑块动画时长调慢。
     *
     * 该时长是 SwitchCompat 的 private static final 字段，没有公开 setter，只能反射改；
     * 改的是**类静态字段**，所以对页面上所有开关都生效。
     * 目标 = 默认值 × max(1.3, 全局动画倍率)，即至少延长 30%，并与设置里的统一倍率一致
     * （倍率调慢时开关也一起慢）。失败则静默忽略，不影响功能。
     */
    private fun slowSwitchAnimation(sw: android.view.View) {
        // ⚠️ 原来这里反射改 SwitchCompat.THUMB_ANIMATION_DURATION，是**无效**的。
        //
        // 那个字段是 `private static final int`（ConstantValue = 250），
        // 编译期就被内联进 SwitchCompat.animateThumbToCheckedState() 的字节码里
        // （javap 能看到 `ldc2_w 250l` → setDuration），运行时改字段值对它没影响。
        // 这就是「接受电脑声音的开关动画太快」一直改不动的根因。
        //
        // 可行的办法：MaterialSwitch 的滑块位移动画最终落在 SwitchCompat 内部的
        // mPositionAnimator（ObjectAnimator）上，它是用 `ObjectAnimator.ofFloat` 建的，
        // 动画**已经带 duration**。所以正确的做法是等它建好之后把 duration 调长。
        //
        // 实现：反射拿 mPositionAnimator，在它还没 start 之前 setDuration。
        // 开关是点击时才 setChecked，所以每次点击都要重新拿一次（animator 是复用的）。
        try {
            val f = androidx.appcompat.widget.SwitchCompat::class.java
                .getDeclaredField("mPositionAnimator")
            f.isAccessible = true
            val animator = f.get(sw) as? android.animation.ObjectAnimator ?: return
            val target = (animMs(520L)).coerceIn(200L, 1200L)
            animator.setDuration(target)
        } catch (_: Exception) {
        }
    }

    /**
     * 按设置决定本应用是否出现在「最近任务」卡片堆叠里。
     *
     * 清单里 MainActivity 带 `android:excludeFromRecents="true"`（安全默认值：不出现），
     * 用户想要显示时用 [android.app.ActivityManager.AppTask.setExcludeFromRecents] 在运行时覆盖。
     * 该方法是公开 API（已用本机 android.jar 的 javap 核对过）。
     */
    private fun applyRecentsVisibility() {
        try {
            val show = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
                .getBoolean(KEY_SHOW_IN_RECENTS, false)
            val am = getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            am.appTasks.forEach { it.setExcludeFromRecents(!show) }
        } catch (e: Exception) {
            LogUtil.connW("[显示] 设置后台任务可见性失败: ${e.message}")
        }
    }

    // ============================== 文字发送弹窗 ==============================

    private fun showSendTextDialog() {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_send_text, null)
        val filenameInput = dialogView.findViewById<EditText>(R.id.filenameInput)
        val textContentInput = dialogView.findViewById<EditText>(R.id.textContentInput)
        val cancelBtn = dialogView.findViewById<Button>(R.id.cancelTextBtn)
        val sendBtn = dialogView.findViewById<Button>(R.id.sendTextBtn)

        cancelBtn.applyDarkTheme()
        sendBtn.applyDarkTheme(primary = true)

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .setCancelable(true)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()

        cancelBtn.setOnClickListener { dialog.dismiss() }
        sendBtn.setOnClickListener {
            val text = textContentInput.text.toString()
            val filename = filenameInput.text.toString().let { if (it.isBlank()) null else it }
            if (text.isNotEmpty()) {
                ConnectionManager.sendText(text, filename)
                Toast.makeText(this, "已发送", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            } else {
                Toast.makeText(this, "内容不能为空", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ============================== 连接 ==============================

    private fun attemptConnect() {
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

    private fun setupFlows() {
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
    private fun showReceivedTextDialog(filename: String, textContent: String) {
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
    private var setupStaggerPending = false

    // ============================== 首次使用授权（无障碍 / 通知使用权）=============================

    /**
     * 绑定连接页的「首次使用授权」卡片，并按当前授权状态刷新。
     *
     * 需求原话：「第一次进入后判断是否开启无障碍，授权后直接跳到通知使用权那里」。
     * 实现要点：
     * - 两项都授权 → 整张卡片 `View.GONE` 移除，不再占连接页空间；
     * - **无障碍已授权、通知使用权未授权** → 不显示卡片，自动直接跳通知使用权设置页
     *   （用户已经在这一步了，没必要再让他点一次按钮）；
     * - 缺无障碍 → 显示卡片，等用户点「开启无障碍服务」。
     */
    private fun setupFirstRunPermissions() {
        permBar = findViewById(R.id.zPermBar)
        permBtnAccessibility = findViewById(R.id.zPermBtnAccessibility)
        permBtnNotifListen = findViewById(R.id.zPermBtnNotifListen)

        permBtnAccessibility?.setOnClickListener {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "无法打开无障碍设置", Toast.LENGTH_SHORT).show()
            }
        }
        permBtnNotifListen?.setOnClickListener { openNotifListenSettings() }

        refreshFirstRunPermissions(autoJump = true)
    }

    /** 打开「通知使用权」设置页（通知访问权限）。 */
    private fun openNotifListenSettings() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
            } else {
                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        } catch (_: Exception) {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "无法打开通知使用权设置", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * 刷新授权卡片状态。
     *
     * @param autoJump 是否允许「无障碍已授权但通知使用权未授权」时自动跳设置页。
     *   首次进入传 true；从系统设置返回（onResume）传 false —— 那时是用户刚从
     *   跳过去的页面回来的，再自动跳一次会形成「刚回来又被踢回去」的循环。
     */
    private fun refreshFirstRunPermissions(autoJump: Boolean) {
        val acc = isAccessibilityGranted
        val notif = isNotifListenGranted

        val btnAcc = permBtnAccessibility
        val btnNotif = permBtnNotifListen
        val bar = permBar
        if (btnAcc == null || btnNotif == null || bar == null) return

        if (acc && notif) {
            // 两项都齐了：整张卡片移除
            if (bar.parent != null) (bar.parent as? android.view.ViewGroup)?.removeView(bar)
            return
        }

        // 按钮文案跟随状态，已开启的置灰并显示「已开启」
        btnAcc.text = if (acc) "无障碍服务已开启" else "开启无障碍服务"
        btnAcc.isEnabled = !acc
        btnNotif.text = if (notif) "通知使用权已开启" else "开启通知使用权"
        btnNotif.isEnabled = !notif

        bar.visibility = View.VISIBLE
        // 渐显时这是一张带背景的卡片，会被整体收成一项
        bar.alpha = 1f

        // 无障碍已开 → 直接把用户送到通知使用权那一项
        if (acc && !notif && autoJump) {
            Toast.makeText(this, "无障碍已开启，请再开启通知使用权", Toast.LENGTH_LONG).show()
            openNotifListenSettings()
        }
    }

    /**
     * 连接页的两种连接方式：**局域网/端口直连** 与 **Cloudflare 隧道**，各占一页。
     *
     * 原先两种表单全平铺在一屏里，要滚很久才能看到隧道那一段，且两套 Token 输入框
     * 长得一样容易填错。现在用 TabLayout + SwipeFrameLayout（与「首页↔设置」同一套手势容器）
     * 左右拖动或点标签切换。
     */
    private fun setupConnectionPager() {
        setupTabs = findViewById(R.id.zSetupTabs)
        setupSwipe = findViewById(R.id.zSetupSwipe)
        setupPageLan = findViewById(R.id.zSetupPageLan)
        setupPagePaw = findViewById(R.id.zSetupPagePaw)

        setupTabs.addTab(setupTabs.newTab().setText("局域网 / 端口"))
        setupTabs.addTab(setupTabs.newTab().setText("Cloudflare 隧道"))
        setupTabs.addOnTabSelectedListener(
            object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab) {
                    showSetupPage(tab.position, animate = true)
                }
                override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab) {}
                override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab) {}
            })

        // 左右拖动切页。onSwipe 的约定：+1 = 向右滑、-1 = 向左滑（见 SwipeFrameLayout）。
        // 向左滑 = 看右边那一页，所以目标页是 setupPage - dir。
        setupSwipe.swipeEnabled = true
        setupSwipe.onSwipe = { dir ->
            val target = (setupPage - dir).coerceIn(0, 1)
            if (target != setupPage) {
                // 走 tab 选中，再由上面的监听器统一调 showSetupPage —— 保证标签与页面永远同步
                setupTabs.getTabAt(target)?.select()
            }
        }
        showSetupPage(0, animate = false)
    }

    /** 切到第 [index] 页（0=局域网/端口，1=Cloudflare 隧道）。 */
    private fun showSetupPage(index: Int, animate: Boolean) {
        val incoming = if (index == 0) setupPageLan else setupPagePaw
        val outgoing = if (index == 0) setupPagePaw else setupPageLan
        val prev = setupPage
        setupPage = index

        val w = setupSwipe.width.coerceAtLeast(1).toFloat()
        if (!animate) {
            incoming.animate().cancel()
            outgoing.animate().cancel()
            incoming.visibility = View.VISIBLE
            incoming.translationX = 0f
            incoming.alpha = 1f
            outgoing.visibility = View.GONE
            outgoing.translationX = 0f
            outgoing.alpha = 1f
            return
        }
        // ⚠️ 不能用「incoming 已经 VISIBLE 就直接 return」跳过：上一次切换还没播完就反向
        // 滑动时，那一页虽然还是 VISIBLE，但 alpha/translationX 停在中间值上，早退会让它
        // 卡在半透明 + 偏移的状态。所以每次都统一复位再重播。
        // 1 = 新页从右侧推入；-1 = 从左侧推入
        val dir = if (index >= prev) 1 else -1
        val ms = animMs(260L)
        incoming.animate().cancel()
        outgoing.animate().cancel()
        incoming.visibility = View.VISIBLE
        incoming.translationX = dir * w
        incoming.alpha = 1f
        incoming.animate().translationX(0f).setDuration(ms).start()
        // 新页的组件跟着做一次自上而下渐显，跟其它页面的入场节奏一致
        incoming.postDelayed({ if (incoming.visibility == View.VISIBLE) staggerChildrenIn(incoming, 0L) }, 40L)
        if (outgoing.visibility == View.VISIBLE) {
            // 旧页反向推出一小段并淡出，读起来是一个连贯的推进动作（同 switchTab 的处理）
            outgoing.animate().translationX(-dir * w * 0.25f).alpha(0f).setDuration(ms)
                .withEndAction {
                    outgoing.visibility = View.GONE
                    outgoing.translationX = 0f
                    outgoing.alpha = 1f
                }.start()
        }
    }

    /** 播一次连接页的自上而下渐显（同一时刻只播一次）。 */
    private fun playSetupStaggerOnce() {
        if (!setupStaggerPending) return
        if (setupScreen.visibility != View.VISIBLE) return
        setupStaggerPending = false
        // 延续层（静止的启动图标）先淡出，再让连接页组件开始渐显 ——
        // 两者接力而不是同时发生，看上去就是「图标化进背景里、内容浮出来」，
        // 没有图标突然消失的那一下。
        fadeOutSplashContinuation()
        staggerChildrenIn(setupScreen, 0L)
    }

    /**
     * 淡出启动画面「延续层」。
     *
     * 背景：系统启动窗口（windowBackground）= 底色 + 居中图标，只活到 Activity 首帧；
     * 首帧后图标会突然消失，就是用户报的「进入时闪一下」。
     * 这一层把同一个画面在 Activity 里**静止**延续下来，等连接页开始渐显时再淡出。
     *
     * 幂等：可重复调用；已 GONE 就直接返回。
     */
    private fun fadeOutSplashContinuation() {
        val splash = findViewById<FrameLayout>(R.id.zVSplashScreen) ?: return
        if (splash.visibility != View.VISIBLE) return
        splash.animate()
            .alpha(0f)
            .setDuration(animMs(200L))
            .withEndAction {
                splash.visibility = View.GONE
                // 复位：Activity 重建（旋转/小窗）时这层会被复用，
                // 残留 alpha=0 就等于启动画面直接不见了。
                splash.animate().cancel()
                splash.alpha = 1f
                findViewById<android.widget.ImageView>(R.id.zVSplashIcon)?.alpha = 1f
            }
            .start()
    }

    private fun updateSetupVisibility() {
        Handler(Looper.getMainLooper()).post {
            val isConnected = ConnectionManager.connectionState.value == ConnectionManager.ConnectionState.CONNECTED
            if (isConnected || ConnectionManager.hasReceivedPcCpu()) {
                setupScreen.visibility = View.GONE
                mainContainer.visibility = View.VISIBLE
                // 已连接时直接进首页，不走连接页渐显 → 延续层没人负责淡出，
                // 会一直盖在界面上。这里补一次淡出（幂等，重复调用无副作用）。
                fadeOutSplashContinuation()
                // 用 restoreTab 而不是写死 0：Activity 重建后要回到原来的页签，
                // 否则「切小窗 / 旋转」一律被弹回首页。
                if (pageContainer.childCount == 0) switchTab(restoreTab, forward = false)
            } else {
                // 需求：连接页也做成**自上而下逐项**渐显。
                // setupScreen 是 XML 布局、不走 pageContainer 的切页动画，所以直接调
                // staggerChildrenIn —— 它内部本来就按屏幕 y 排序，视觉上就是自上而下。
                //
                // ⚠️ 不能用「之前是不是隐藏」来判断要不要播：setupScreen 在 XML 里
                // **默认就是 VISIBLE**（没写 visibility），冷启动进连接页时
                // wasHidden 恒为 false → 渐显一次都播不出来（之前就是这样"没动画"）。
                // 改用显式的「已播过」标记，且**每次真正显示出来都重播**——
                // 用户断开连接后回到连接页，理应再看到一次入场。
                setupScreen.visibility = View.VISIBLE
                mainContainer.visibility = View.GONE
                // 「自上而下」的节奏由 staggerChildrenIn 负责（它按屏幕 y 排序），
                // 这里从 0 延迟起播即可。
                setupStaggerPending = true
                // doOnPreDraw 只挂在「即将绘制」这一帧上。连接页有 EditText、
                // 可能被输入法/焦点变化打断，导致这一帧迟迟不来 → 动画不播。
                // 再 post 一层兜底：下一帧一定触发，且闸门保证不会播两次。
                setupScreen.doOnPreDraw { playSetupStaggerOnce() }
                setupScreen.post { playSetupStaggerOnce() }
            }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTextNotificationIntent(intent)
        handleFileTransferNotificationIntent(intent)
        handleShareIntent(intent)
    }

    /**
     * 处理「系统分享」进来的文件：跳转文件传输页并直接发送给电脑。
     *
     * 由清单里的 SEND / SEND_MULTIPLE intent-filter 触发（配合 launchMode=singleTask，
     * 已在运行时走 onNewIntent，不会另起一个实例）。
     * 处理完把 action 置空，避免 Activity 重建时重复发送同一批文件。
     */
    private fun handleShareIntent(intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return

        val uris = mutableListOf<android.net.Uri>()
        try {
            if (action == Intent.ACTION_SEND) {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<android.net.Uri>(Intent.EXTRA_STREAM)
                    ?.let { uris.addAll(it) }
            }
        } catch (e: Exception) {
            Log.w("MainActivity", "解析分享内容失败: ${e.message}")
        }
        intent.action = null          // 防止重建时重复发送
        if (uris.isEmpty()) return

        // 先跳到「文件传输」页，让用户看到进度与历史
        switchTab(1)

        val items = uris.map { it to queryDisplayName(it) }
        if (ConnectionManager.connectionState.value != ConnectionManager.ConnectionState.CONNECTED) {
            // 还没连上电脑：先记下来，等连接成功时自动补发，免得用户白分享一次
            pendingShareFiles = items
            Toast.makeText(this, "还没连上电脑，连接成功后会自动发送", Toast.LENGTH_LONG).show()
            return
        }
        sendSharedFiles(items)
    }

    /** 把分享进来的文件发给电脑（连接成功后也可能从这里补发） */
    private fun sendSharedFiles(items: List<Pair<android.net.Uri, String?>>) {
        if (items.isEmpty()) return
        ConnectionManager.sendFilesSequentially(items)
        Toast.makeText(
            this,
            if (items.size == 1) "正在发送到电脑…" else "正在依次发送 ${items.size} 个文件…",
            Toast.LENGTH_SHORT
        ).show()
    }

    /** 取 content:// Uri 的显示名（分享进来的文件用它作为传输文件名） */
    private fun queryDisplayName(uri: android.net.Uri): String? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 处理通知点击 Intent：若带有 show_text_dialog 标记，显示最近一次收到的文字对话框
     */
    private fun handleTextNotificationIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("show_text_dialog", false) == true) {
            ConnectionManager.lastReceivedText?.let { (filename, txt) ->
                showReceivedTextDialog(filename, txt)
            }
            intent.removeExtra("show_text_dialog")
        }
    }

    /**
     * 处理文件接收通知点击 Intent：跳转到文件传输页（tab index 1）
     */
    private fun handleFileTransferNotificationIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("show_file_transfer", false) == true) {
            switchTab(1)
            intent.removeExtra("show_file_transfer")
        }
        // 通用跳页：通知 extra open_tab=<页索引> → 点击通知直达对应界面
        //（页索引见 FuncInfo 表：1=文件传输 8=投屏 10=通知 11=文件管理…）
        val tab = intent?.getIntExtra("open_tab", -1) ?: -1
        if (tab >= 0 && intent != null) {
            switchTab(tab)
            intent.removeExtra("open_tab")
        }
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

    private fun uriToFile(uri: Uri): File? {
        return try {
            val inputStream = contentResolver.openInputStream(uri) ?: return null
            val tempFile = File(cacheDir, "temp_send_${System.currentTimeMillis()}")
            tempFile.outputStream().use { output -> inputStream.copyTo(output) }
            inputStream.close()
            tempFile
        } catch (e: Exception) {
            Log.e("MainActivity", "uriToFile failed", e)
            null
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

    /** 三个下拉框：清晰度 / 音质 / 模式。值与参考工程一致，存在 PhoneHubMirrorService 的 prefs 里。 */
    private fun setupMirrorSpinners(v: View) {
        val quality = v.findViewById<android.widget.Spinner>(R.id.mirQuality)
        val audio = v.findViewById<android.widget.Spinner>(R.id.mirAudio)
        val mode = v.findViewById<android.widget.Spinner>(R.id.mirMode)
        mirModeSpinner = mode

        // ⚠️ 选项直接取自 PhoneHubMirrorService.QUALITY_LABELS（与画质数组同序等长）。
        //   以前这里硬编码了 ["流畅 · 400宽", ...]，而实际数组早就改成了 720 起 ——
        //   标签和真实分辨率对不上，用户按"400宽"选、其实拿到的是 720/q55。别再写死。
        val qualityOptions = PhoneHubMirrorService.QUALITY_LABELS
        val qAdapter = android.widget.ArrayAdapter(this, R.layout.item_simple_list, qualityOptions)
        qAdapter.setDropDownViewResource(R.layout.item_simple_list)
        quality.adapter = qAdapter
        quality.setSelection(PhoneHubMirrorService.getQualityLevel(this))
        quality.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == PhoneHubMirrorService.getQualityLevel(this@MainActivity)) return
                PhoneHubMirrorService.setQualityLevel(this@MainActivity, position)
                applyMirrorSettingsIfRunning()      // 切清晰度 → 重新投屏
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        // 2026-10-26（Round2 #1）：音质档位**把上行码率写进标签**。
        // 为什么：用户报"仅音频时上传网速过大"，而仅音频传的是**裸 PCM**（无压缩）——
        //   48k/2ch/16bit = 192 kB/s ≈1.5 Mbps；96k ≈3 Mbps；192k ≈6 Mbps。
        //   选到「很高 · 192k」时 6 Mbps 上行是**正常开销**，不是 bug。
        //   把代价写在用户眼前，比我们偷偷改默认值更合适（Lead 定）。
        // ⚠️ 只改显示文案：采样率/默认值/上传逻辑一律不动。
        // ⚠️ 文案别太长：这一栏可用宽度约 250dp，超过会被 Spinner 截断（项目有过这个坑）。
        val audioOptions = arrayOf(
            "标准 · 48k ≈1.5Mbps",
            "高 · 96k ≈3Mbps",
            "很高 · 192k ≈6Mbps"
        )
        val aAdapter = android.widget.ArrayAdapter(this, R.layout.item_simple_list, audioOptions)
        aAdapter.setDropDownViewResource(R.layout.item_simple_list)
        audio.adapter = aAdapter
        audio.setSelection(PhoneHubMirrorService.getAudioLevel(this))
        audio.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == PhoneHubMirrorService.getAudioLevel(this@MainActivity)) return
                PhoneHubMirrorService.setAudioLevel(this@MainActivity, position)
                applyMirrorSettingsIfRunning()      // 切音质 → 重新投屏
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        val modeOptions = arrayOf("音视频", "仅音频", "仅画面")
        val mAdapter = android.widget.ArrayAdapter(this, R.layout.item_simple_list, modeOptions)
        mAdapter.setDropDownViewResource(R.layout.item_simple_list)
        mode.adapter = mAdapter
        mode.setSelection(PhoneHubMirrorService.getMirrorMode(this))
        mode.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == PhoneHubMirrorService.getMirrorMode(this@MainActivity)) return
                PhoneHubMirrorService.setMirrorMode(this@MainActivity, position)
                // 2026-10-24：切模式**不再重启服务**，走热应用（ACTION_APPLY_SETTINGS）。
                //   服务里的 applySettingsAndRebuild() 会按
                //   wantVideo = capture_video && mode != 仅音频
                //   **按需**建/拆虚拟屏：从"仅音频"切回"音视频"时会新建虚拟屏（原来担心
                //   "没有 VirtualDisplay、画面永远不来"的问题在那边已经解决），
                //   所以不需要再停服务+900ms+起服务（用户要求切链路/模式都不许停顿）。
                //   模式与链路正交：scrcpy 链路下改模式同样生效（要不要声音/画面）。
                if (isMirrorRunningActual()) {
                    applyMirrorSettingsIfRunning()
                    mirrorButtonsRefresh?.invoke()
                }
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        // ── H.264 硬件编码总开关 / eco 省带宽档（2026-10-18 补 UI 入口）──
        // 这两个 setter 以前全仓零调用：用户无法在编码器异常时关回 JPEG 路径，
        // eco 档也成了死代码。照 7281-7291 行 zWMirrorDebug 的既有 pattern 写。
        // ⚠️ MaterialSwitch 必须写全包路径：老式 <Switch> 会被 inflate 成
        //    android.widget.Switch，拿不到 M3 造型（与 page_settings.xml 一致）。
        val swH264 = v.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.zWMirrorH264)
        swH264?.isChecked = PhoneHubMirrorService.isH264Enabled(this)
        swH264?.setOnCheckedChangeListener { _, checked ->
            PhoneHubMirrorService.setH264Enabled(this, checked)
            // setter 内部只在服务运行中才触发 requestRebuildDisplay；未运行时改开关
            // 只写 prefs，下次启动投屏自然生效，无需在这里额外处理。
            Toast.makeText(
                this,
                if (checked) "已开启 H.264 硬件编码（CPU 占用低、帧率高）"
                else "已关闭 H.264，回退逐帧 JPEG",
                Toast.LENGTH_SHORT
            ).show()
        }

        val swEco = v.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.zWMirrorEco)
        swEco?.isChecked = PhoneHubMirrorService.isEcoTier(this)
        swEco?.setOnCheckedChangeListener { _, checked ->
            PhoneHubMirrorService.setEcoTier(this, checked)
            Toast.makeText(
                this,
                if (checked) "已开启省带宽档（720×1560 / 800Kbps 封顶，忽略清晰度）"
                else "已关闭省带宽档，恢复按清晰度投屏",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

}
