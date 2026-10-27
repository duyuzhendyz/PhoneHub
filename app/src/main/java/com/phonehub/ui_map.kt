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

    internal fun MainActivity.getLocationView(): View {
        val self: MainActivity = this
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
        val savedBase = getSharedPreferences(SyncApi.PREF, Context.MODE_PRIVATE)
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
                Toast.makeText(self, "已填入当前连接地址", Toast.LENGTH_SHORT).show()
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
                    Toast.makeText(self, "时间格式不对", Toast.LENGTH_SHORT).show()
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
                startService(Intent(self, TrackService::class.java)
                    .setAction(TrackService.ACTION_UPLOAD))
                Toast.makeText(self, "已触发补传", Toast.LENGTH_SHORT).show()
            }
        }
        val bClear = Button(this).apply {
            text = "清空全部轨迹"
            setOnClickListener {
                androidx.appcompat.app.AlertDialog.Builder(self)
                    .setTitle("清空全部轨迹")
                    .setMessage("手机端与电脑端都会被清空，且不可恢复。确定？")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("确定") { _, _ ->
                        Thread {
                            val ok = SyncApi.clearAll(self)
                            runOnUiThread {
                                Toast.makeText(
                                    self,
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

    internal fun MainActivity.toggleLocation() {
        if (TrackService.running) {
            stopService(Intent(this, TrackService::class.java))
            Toast.makeText(this, "已停止记录", Toast.LENGTH_SHORT).show()
            locationUiHandler?.postDelayed({ renderLocationStatus() }, 400)
        } else {
            startLocationRecord()
        }
    }

    internal fun MainActivity.startLocationRecord() {
        val raw = locationBaseEt?.text.toString().trim()
        if (raw.isBlank()) {
            Toast.makeText(this, "请先填电脑端地址", Toast.LENGTH_SHORT).show()
            return
        }
        // 规范化：只填 IP:端口 时自动补 http://，并把规范后的值回填输入框（免得下次又存成没协议的）
        val base = SyncApi.normalizeBase(raw)
        locationBaseEt?.setText(base)
        getSharedPreferences(SyncApi.PREF, Context.MODE_PRIVATE).edit()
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

    internal fun MainActivity.doStartLocation() {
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
    internal fun MainActivity.autoStartTrackService() {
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

    internal fun MainActivity.openTrack(kind: String, s: Long = 0L, e: Long = 0L) {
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

    internal fun MainActivity.renderLocationStatus() {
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
