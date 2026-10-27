package com.phonehub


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

    internal fun MainActivity.getRemoteView(): View {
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
    internal fun MainActivity.wireFullKeyboard(rootView: View) {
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

    internal fun MainActivity.enterKeyboardFullscreen() {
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

    internal fun MainActivity.exitKeyboardFullscreen() {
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

    internal fun MainActivity.getFullKeyboardView(@Suppress("UNUSED_PARAMETER") landscapeMode: Boolean = false): View {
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

    internal fun MainActivity.restoreHomeScreen() {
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

    internal fun MainActivity.showSendTextDialog() {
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
