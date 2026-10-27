package com.phonehub

import com.phonehub.core.model.ConnectionState



import com.phonehub.MainActivity.UrlHistoryItem
import com.phonehub.MainActivity.PageDrag
import com.phonehub.core.model.FuncInfo
import com.phonehub.MainActivity.RevealSnapshot
import com.phonehub.MainActivity.SlideSnapshot
import com.phonehub.MainActivity.FileHistoryItem
import com.phonehub.MainActivity.BrushOp
import com.phonehub.core.model.ArrowOp
import com.phonehub.MainActivity.RectOp
import com.phonehub.core.model.TextOp
import com.phonehub.core.model.MosaicOp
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
    internal fun MainActivity.setupFirstRunPermissions() {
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
    internal fun MainActivity.openNotifListenSettings() {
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
    internal fun MainActivity.refreshFirstRunPermissions(autoJump: Boolean) {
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
    internal fun MainActivity.setupConnectionPager() {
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
    internal fun MainActivity.showSetupPage(index: Int, animate: Boolean) {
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
    internal fun MainActivity.playSetupStaggerOnce() {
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
    internal fun MainActivity.fadeOutSplashContinuation() {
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

    internal fun MainActivity.updateSetupVisibility() {
        Handler(Looper.getMainLooper()).post {
            val isConnected = ConnectionManager.connectionState.value == ConnectionState.CONNECTED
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

    /**
     * 处理「系统分享」进来的文件：跳转文件传输页并直接发送给电脑。
     *
     * 由清单里的 SEND / SEND_MULTIPLE intent-filter 触发（配合 launchMode=singleTask，
     * 已在运行时走 onNewIntent，不会另起一个实例）。
     * 处理完把 action 置空，避免 Activity 重建时重复发送同一批文件。
     */
    internal fun MainActivity.handleShareIntent(intent: Intent?) {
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
        if (ConnectionManager.connectionState.value != ConnectionState.CONNECTED) {
            // 还没连上电脑：先记下来，等连接成功时自动补发，免得用户白分享一次
            pendingShareFiles = items
            Toast.makeText(this, "还没连上电脑，连接成功后会自动发送", Toast.LENGTH_LONG).show()
            return
        }
        sendSharedFiles(items)
    }

    /** 把分享进来的文件发给电脑（连接成功后也可能从这里补发） */
    internal fun MainActivity.sendSharedFiles(items: List<Pair<android.net.Uri, String?>>) {
        if (items.isEmpty()) return
        ConnectionManager.sendFilesSequentially(items)
        Toast.makeText(
            this,
            if (items.size == 1) "正在发送到电脑…" else "正在依次发送 ${items.size} 个文件…",
            Toast.LENGTH_SHORT
        ).show()
    }

    /** 取 content:// Uri 的显示名（分享进来的文件用它作为传输文件名） */
    internal fun MainActivity.queryDisplayName(uri: android.net.Uri): String? {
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
    internal fun MainActivity.handleTextNotificationIntent(intent: Intent?) {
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
    internal fun MainActivity.handleFileTransferNotificationIntent(intent: Intent?) {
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

    internal fun MainActivity.uriToFile(uri: Uri): File? {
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
