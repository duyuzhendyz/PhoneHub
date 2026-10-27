package com.phonehub



import com.phonehub.MainActivity.Companion.TAG_MIRROR_TF
import com.phonehub.MainActivity.Companion.PERM_REQUEST_VERSION
import com.phonehub.MainActivity.Companion.KEY_PERM_REQUEST_VERSION
import com.phonehub.MainActivity.Companion.MIRROR_CONSENT_TAP_X
import com.phonehub.MainActivity.Companion.MIRROR_CONSENT_TAP_Y
import com.phonehub.MainActivity.Companion.MIRROR_CONSENT_TAP_DELAY_MS
import com.phonehub.MainActivity.UrlHistoryItem
import com.phonehub.MainActivity.PageDrag
import com.phonehub.MainActivity.FuncInfo
import com.phonehub.MainActivity.RevealSnapshot
import com.phonehub.MainActivity.SlideSnapshot
import com.phonehub.MainActivity.FileHistoryItem
import com.phonehub.MainActivity.BrushOp
import com.phonehub.MainActivity.ArrowOp
import com.phonehub.MainActivity.RectOp
import com.phonehub.MainActivity.TextOp
import com.phonehub.MainActivity.MosaicOp
import com.phonehub.MainActivity.PcAudioBridge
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

    /** 按 prefs/服务真实状态校准**缓存的**投屏页（2026-10-25 审核修 P1-B）。 */
    internal fun MainActivity.syncMirrorUiFromPrefs() {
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
    internal fun MainActivity.setMirrorStatus(msg: String) {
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
    internal fun MainActivity.switchMirrorLink(captureVideo: Boolean, reason: String) {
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
    internal fun MainActivity.isMirrorRunningActual(): Boolean {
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
    internal fun MainActivity.defaultMirrorIp(): String {
        return try {
            ConnectionManager.getPcHostForMirror()?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    /** 手机端点「开始投屏」和电脑端下发 mirror_start 都汇到这里 */
    internal fun MainActivity.startMirrorFlow(ip: String?, port: Int?) {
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
    internal fun MainActivity.autoApproveMirrorConsent() {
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

    internal fun MainActivity.launchMirrorService(ip: String, port: Int) {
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

    internal fun MainActivity.stopMirrorFlow() {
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
    internal fun MainActivity.applyMirrorSettingsIfRunning() {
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

    internal fun MainActivity.enterMirrorFullscreen(mirrorFrame: FrameLayout?, allUiComponents: List<View?>) {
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

    internal fun MainActivity.exitMirrorFullscreen() {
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
    internal fun MainActivity.logMainContainerLayout(tag: String) {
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
    internal fun MainActivity.requestAllPermissions() {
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
    internal fun MainActivity.promptAndRequestAllPermissions() {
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
    internal fun MainActivity.buildPcStatusText(): String {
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
    internal fun MainActivity.styleMirrorLinkButton(btn: Button) {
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
    internal fun MainActivity.darkenColor(color: Int, factor: Float): Int {
        val f = factor.coerceIn(0f, 1f)
        return android.graphics.Color.rgb(
            (android.graphics.Color.red(color) * f).toInt().coerceIn(0, 255),
            (android.graphics.Color.green(color) * f).toInt().coerceIn(0, 255),
            (android.graphics.Color.blue(color) * f).toInt().coerceIn(0, 255)
        )
    }

    internal fun MainActivity.getMirrorView(): View {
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
    internal fun MainActivity.mirrorBaseScale(viewW: Float, viewH: Float): Float {
        if (mirrorImgW <= 0f || mirrorImgH <= 0f || viewW <= 0f || viewH <= 0f) return 1f
        return minOf(viewW / mirrorImgW, viewH / mirrorImgH)
    }

    /** 把平移限制在画面范围内（缩放为 1 时不允许平移，否则会拖出黑边） */
    internal fun MainActivity.clampMirrorPan() {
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
    internal fun MainActivity.applyMirrorTransform() {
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
    internal fun MainActivity.mirrorNormFromView(x: Float, y: Float): Pair<Float, Float>? {
        if (mirrorImgW <= 0f || mirrorImgH <= 0f) return null
        val inv = android.graphics.Matrix()
        if (!mirrorMatrix.invert(inv)) return null
        val pts = floatArrayOf(x, y)
        inv.mapPoints(pts)
        return Pair((pts[0] / mirrorImgW).coerceIn(0f, 1f),
                    (pts[1] / mirrorImgH).coerceIn(0f, 1f))
    }

    /** 单指移动：只把鼠标移到该位置，不发按下/抬起 */
    internal fun MainActivity.sendMirrorMouseMove(x: Float, y: Float, iv: android.widget.ImageView,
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
    internal fun MainActivity.sendMirrorWheel(notches: Int) {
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
    internal fun MainActivity.bindMirrorMouseButton(btn: android.widget.Button?, downOp: String, upOp: String) {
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

    /** 三个下拉框：清晰度 / 音质 / 模式。值与参考工程一致，存在 PhoneHubMirrorService 的 prefs 里。 */
    internal fun MainActivity.setupMirrorSpinners(v: View) {
        val self: MainActivity = this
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
                if (position == PhoneHubMirrorService.getQualityLevel(self)) return
                PhoneHubMirrorService.setQualityLevel(self, position)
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
                if (position == PhoneHubMirrorService.getAudioLevel(self)) return
                PhoneHubMirrorService.setAudioLevel(self, position)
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
                if (position == PhoneHubMirrorService.getMirrorMode(self)) return
                PhoneHubMirrorService.setMirrorMode(self, position)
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
