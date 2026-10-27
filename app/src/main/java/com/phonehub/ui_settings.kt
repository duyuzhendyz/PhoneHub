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

    internal fun MainActivity.getSettingsView(): View {
        val self: MainActivity = this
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
                    self,
                    "动画速度已设为 ${animScaleLabel(scale)}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        })

        return v
    }

    // ============================== 后台任务显示开关 ==============================

    /** 滑动条进度 → 倍率。进度 0..15 映射到 0.5×..2.0×，步进 0.1×。 */
    internal fun MainActivity.animScaleOfProgress(progress: Int): Float =
        (MIN_ANIM_SCALE + progress * 0.1f).coerceIn(MIN_ANIM_SCALE, MAX_ANIM_SCALE)

    /** 倍率 → 滑动条进度。 */
    internal fun MainActivity.progressOfAnimScale(scale: Float): Int =
        ((scale - MIN_ANIM_SCALE) / 0.1f).toInt().coerceIn(0, 15)

    /** 倍率的展示文案。1.0× 额外标注「默认」。 */
    internal fun MainActivity.animScaleLabel(scale: Float): String {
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
    internal fun MainActivity.slowSwitchAnimation(sw: android.view.View) {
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
    internal fun MainActivity.applyRecentsVisibility() {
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
