package com.ph.mirror

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 投屏测试主界面
 *
 * 流程：① 选采集模式 → ② 连接电脑 → ③ 开始投屏（首次需授权）→ 停止投屏
 *
 * 状态栏每一步都会刷新，出错时显示具体原因，方便定位卡在哪一步。
 * 无障碍权限已去掉 —— 投屏不需要它，以前把它当门槛，ROM 上开不了就整个用不了。
 */
class MainActivity : Activity() {

    companion object {
        const val TAG = "MirrorTest"
        const val ACTION_START_MIRROR = "com.ph.mirror.ACTION_START_MIRROR"
        const val ACTION_STOP_MIRROR = "com.ph.mirror.ACTION_STOP_MIRROR"
        const val EXTRA_PC_IP = "pc_ip"
        const val EXTRA_PC_PORT = "pc_port"
        private const val REQ_MEDIA_PROJECTION = 1002
        private const val REQ_POST_NOTIFICATIONS = 1003
        private const val REQ_RECORD_AUDIO = 1004
    }

    private lateinit var tvStatus: TextView
    private lateinit var etPcIp: EditText
    private lateinit var etPort: EditText
    private lateinit var btnConnect: Button
    private lateinit var btnStartMirror: Button
    private lateinit var btnStopMirror: Button
    private lateinit var btnClearCache: Button
    private lateinit var btnAccessibility: Button
    private lateinit var btnDisconnectAll: Button
    private lateinit var btnExportLog: Button
    private lateinit var btnViewLog: Button
    private lateinit var tvFps: TextView
    private lateinit var spinnerQuality: Spinner
    private lateinit var spinnerAudio: Spinner
    private lateinit var spinnerMode: Spinner

    private var pcIp: String = "192.168.3.9"
    private var pcPort: Int = 5423
    private var isMirroring = false
    private var okFrames = 0
    private var failFrames = 0

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                MirrorService.ACTION_FPS_UPDATE -> {
                    val cap = intent.getDoubleExtra("capfps", 0.0)
                    val dlv = intent.getDoubleExtra("dlvfps", 0.0)
                    okFrames = intent.getIntExtra("ok", okFrames)
                    failFrames = intent.getIntExtra("failed", failFrames)
                    val dropped = intent.getIntExtra("dropped", 0)
                    val queue = intent.getIntExtra("queue", 0)
                    val conv = intent.getLongExtra("conv", 0L)
                    val comp = intent.getLongExtra("comp", 0L)
                    val up = intent.getLongExtra("up", 0L)
                    val bytes = intent.getIntExtra("bytes", 0)
                    val capw = intent.getIntExtra("capw", 0)
                    val caph = intent.getIntExtra("caph", 0)
                    // 采集/送达分开显示：两者差得大说明网络是瓶颈；
                    // 转换/压缩吃满说明是编解码和内存带宽是瓶颈
                    tvFps.text = ("[%dx%d] 采集 %.0f  送达 %.0f fps | 转 %d  压 %d  传 %d ms"
                            + " | %.1fKB | 队 %d  丢 %d  败 %d")
                        .format(capw, caph, cap, dlv, conv, comp, up,
                            bytes / 1024.0, queue, dropped, failFrames)
                }
                MirrorService.ACTION_RESULT -> {
                    val msg = intent.getStringExtra("msg") ?: ""
                    tvStatus.text = msg
                    tvStatus.setTextColor(
                        if (msg.startsWith("投屏异常") || msg.startsWith("上传失败")
                            || msg.startsWith("连续上传失败") || msg.startsWith("停止失败")
                        ) 0xFFFF5252.toInt() else 0xFF00E676.toInt()
                    )
                    if (msg.startsWith("投屏已停止") || msg.startsWith("推帧结束")
                        || msg.startsWith("系统已终止")
                    ) {
                        isMirroring = false
                        updateButtons()
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MirrorLog.init(this)                 // 日志最先起来
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        etPcIp = findViewById(R.id.etPcIp)
        etPort = findViewById(R.id.etPort)
        btnConnect = findViewById(R.id.btnConnect)
        btnStartMirror = findViewById(R.id.btnStartMirror)
        btnStopMirror = findViewById(R.id.btnStopMirror)
        btnClearCache = findViewById(R.id.btnClearCache)
        btnAccessibility = findViewById(R.id.btnAccessibility)
        btnDisconnectAll = findViewById(R.id.btnDisconnectAll)
        btnExportLog = findViewById(R.id.btnExportLog)
        btnViewLog = findViewById(R.id.btnViewLog)
        tvFps = findViewById(R.id.tvFps)
        spinnerQuality = findViewById(R.id.spinnerQuality)
        spinnerAudio = findViewById(R.id.spinnerAudio)
        spinnerMode = findViewById(R.id.spinnerMode)

        LocalBroadcastManager.getInstance(this).registerReceiver(
            receiver,
            IntentFilter().apply {
                addAction(MirrorService.ACTION_FPS_UPDATE)
                addAction(MirrorService.ACTION_RESULT)
            }
        )

        btnConnect.setOnClickListener { tryConnect() }
        btnStartMirror.setOnClickListener { startMirror() }
        btnStopMirror.setOnClickListener { stopMirror() }
        btnClearCache.setOnClickListener { clearProjectionCache() }
        btnAccessibility.setOnClickListener { openAccessibilitySettings() }
        btnDisconnectAll.setOnClickListener { disconnectAllPc() }
        btnExportLog.setOnClickListener { exportLog() }
        btnViewLog.setOnClickListener { viewLog() }

        requestOverlayPermissionIfNeeded()

        setupQualitySpinner()
        setupAudioSpinner()
        setupModeSpinner()

        updateButtons()
        setStatus("就绪 —— ① 连接电脑，② 开始投屏", okColor = false)
        requestNotificationPermissionIfNeeded()
    }

    private fun setupQualitySpinner() {
        val qualityOptions = arrayOf(
            "画质1 · 流畅（400宽, JPEG 25）",
            "画质2 · 标清（720宽, JPEG 40）",
            "画质3 · 高清（原生1080宽, JPEG 60）",
            "画质4 · 原生（1080x2340, JPEG 80）"
        )
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, qualityOptions)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerQuality.adapter = adapter

        // 从设置中读取上次选择
        val savedLevel = MirrorService.getQualityLevel(this)
        spinnerQuality.setSelection(savedLevel)

        spinnerQuality.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: android.view.View, position: Int, id: Long) {
                MirrorService.setQualityLevel(this@MainActivity, position)
                val levelInfo = when (position) {
                    0 -> "流畅"
                    1 -> "标清"
                    2 -> "高清"
                    3 -> "原生"
                    else -> "未知"
                }
                Toast.makeText(this@MainActivity, "画质已设置为: $levelInfo", Toast.LENGTH_SHORT).show()
            }

            override fun onNothingSelected(parent: AdapterView<*>) {}
        }
    }

    private fun setupAudioSpinner() {
        val audioOptions = arrayOf(
            "音质1 · 标准（48kHz 16bit, 60ms块）",
            "音质2 · 高（96kHz 16bit, 40ms块）",
            "音质3 · 很高（192kHz 16bit, 30ms块）"
        )
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, audioOptions)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerAudio.adapter = adapter

        // 从设置中读取上次选择
        val savedLevel = MirrorService.getAudioLevel(this)
        spinnerAudio.setSelection(savedLevel)

        spinnerAudio.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: android.view.View, position: Int, id: Long) {
                MirrorService.setAudioLevel(this@MainActivity, position)
                val levelInfo = when (position) {
                    0 -> "标准"
                    1 -> "高"
                    2 -> "很高"
                    else -> "未知"
                }
                Toast.makeText(this@MainActivity, "音频质量已设置为: $levelInfo（下次投屏生效）", Toast.LENGTH_SHORT).show()
            }

            override fun onNothingSelected(parent: AdapterView<*>) {}
        }
    }

    private fun setupModeSpinner() {
        val modeOptions = arrayOf(
            "模式 · 音视频（默认）",
            "模式 · 仅音频（不发送画面）",
            "模式 · 仅画面（不发送声音）"
        )
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, modeOptions)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerMode.adapter = adapter

        spinnerMode.setSelection(MirrorService.getMirrorMode(this))

        spinnerMode.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: android.view.View, position: Int, id: Long) {
                MirrorService.setMirrorMode(this@MainActivity, position)
                val info = when (position) {
                    MirrorService.MODE_AUDIO_ONLY -> "仅音频（画面已暂停发送）"
                    MirrorService.MODE_VIDEO_ONLY -> "仅画面（声音已暂停发送）"
                    else -> "音视频"
                }
                Toast.makeText(this@MainActivity, "模式: $info", Toast.LENGTH_SHORT).show()
            }

            override fun onNothingSelected(parent: AdapterView<*>) {}
        }
    }

    private fun setStatus(msg: String, okColor: Boolean = true) {
        tvStatus.text = msg
        tvStatus.setTextColor(if (okColor) 0xFF00E676.toInt() else 0xFFBBBBBB.toInt())
    }

    /** 反向控制需要悬浮窗权限（展示点击位置标记）。未授权时引导去系统设置，一次即可。 */
    private fun requestOverlayPermissionIfNeeded() {
        if (!Settings.canDrawOverlays(this)) {
            try {
                startActivity(Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")))
                Toast.makeText(this, "请允许「显示在其他应用上层」，反向控制要用", Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
            }
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Toast.makeText(this, "找到「投屏测试」并开启，反向控制才能注入点击", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_POST_NOTIFICATIONS
                )
            }
        }
        // 内部录音（AudioPlaybackCapture）也要求 RECORD_AUDIO 运行时授权
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQ_RECORD_AUDIO
            )
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                MirrorService.setPendingResult(resultCode, data)
                // 保存授权结果到 SharedPreferences，避免下次重复弹窗
                MirrorService.saveProjectionResult(this, resultCode, data)
                updateButtons()
                startMirrorService()
            } else {
                setStatus("屏幕录制授权被拒绝 ✗，可再点③重试", okColor = false)
                isMirroring = false
                updateButtons()
            }
        }
    }

    private fun tryConnect() {
        pcIp = etPcIp.text.toString().trim()
        pcPort = etPort.text.toString().toIntOrNull() ?: 5423
        if (pcIp.isEmpty()) {
            Toast.makeText(this, "请输入电脑 IP 地址", Toast.LENGTH_SHORT).show()
            return
        }
        // 后台防卡顿：未豁免电池优化就先申请（弹系统确认框，允许后重按一次①）。
        // 华为等 ROM 会冻结/限制后台投屏，表现为音乐和画面周期性卡 ~1s。
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")))
                setStatus("请在弹窗中点「允许」，然后重新点①连接电脑", okColor = false)
            } catch (e: Exception) {
                doConnect()   // 个别 ROM 无此入口，直接连
            }
            return
        }
        doConnect()
    }

    private fun doConnect() {
        MirrorLog.i(TAG, "开始连接 PC: $pcIp:$pcPort (token 前4位=${MirrorAuth.TOKEN.take(4)}…)")
        setStatus("正在连接 ${pcIp}:${pcPort} ...", okColor = false)
        Thread {
            val result = probeServer()
            runOnUiThread {
                if (result.ok) {
                    // 连接成功即加入目标列表：可同时连多台，逐台连接即可
                    val isNew = !MirrorService.getSavedPcEndpoints(this@MainActivity)
                        .any { it.first == pcIp && it.second == pcPort }
                    MirrorService.addSavedPcEndpoint(this@MainActivity, pcIp, pcPort)
                    val n = MirrorService.savedPcCount(this@MainActivity)
                    val multi = if (n > 1) "（共 $n 台，投屏时同时推流）" else ""
                    val mfr = Build.MANUFACTURER ?: ""
                    val hint = if (mfr.contains("HUAWEI", true) || mfr.contains("HONOR", true))
                        " ｜建议:手机管家→应用启动管理→本应用→手动管理(开关全开)" else ""
                    val added = if (isNew) "已添加" else "已在列表"
                    setStatus("已连接 ${pcIp}:${pcPort} ✓ $added$multi 可以点③开始投屏$hint")
                } else {
                    setStatus("连接失败: ${result.error}", okColor = false)
                    Toast.makeText(this, "连接失败", Toast.LENGTH_SHORT).show()
                }
                updateButtons()
            }
        }.start()
    }

    private fun disconnectAllPc() {
        MirrorService.clearSavedPcEndpoints(this)
        Toast.makeText(this, "已断开所有电脑（下次投屏前请重新连接）", Toast.LENGTH_SHORT).show()
        setStatus("已清空电脑列表", okColor = false)
    }

    private class ProbeResult(val ok: Boolean, val error: String)

    private fun probeServer(): ProbeResult {
        val url = "http://$pcIp:$pcPort/status"
        MirrorLog.i(TAG, "探测服务: $url")
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.requestMethod = "GET"
            // ⚠️ 5423 已强制 Bearer 鉴权（_AUTH_EXEMPT_PATHS 为空），不带 token 就是 401，
            //    而这里只认 200 → 会直接判成「连不上电脑」（2026-10-21 实际踩到）
            MirrorAuth.apply(conn)
            val code = conn.responseCode
            val body = try {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() }?.take(300) ?: ""
            } catch (_: Throwable) {
                ""
            }
            conn.disconnect()
            MirrorLog.i(TAG, "探测结果: HTTP $code  响应=${body.take(200)}")
            if (code == 200) ProbeResult(true, "") else ProbeResult(false, "HTTP $code")
        } catch (e: IOException) {
            MirrorLog.e(TAG, "探测失败(IO): $url", e)
            ProbeResult(false, "${e.javaClass.simpleName}: ${e.message}")
        } catch (e: Exception) {
            MirrorLog.e(TAG, "探测失败: $url", e)
            ProbeResult(false, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun startMirror() {
        pcIp = etPcIp.text.toString().trim()
        pcPort = etPort.text.toString().toIntOrNull() ?: 5423

        okFrames = 0
        failFrames = 0
        tvFps.text = "[启动中] 等待首帧..."

        // 1. 优先检查内存中的 MediaProjection（上次没销毁）
        if (MirrorService.hasProjection()) {
            setStatus("已有投屏授权，直接启动...", okColor = false)
            startMirrorService()
            return
        }

        // 2. 尝试从 SharedPreferences 恢复缓存的授权结果
        val cached = MirrorService.loadProjectionResult(this)
        if (cached != null) {
            val (code, data) = cached
            if (data != null) {
                MirrorService.setPendingResult(code, data)
                setStatus("使用缓存的授权结果，直接启动...", okColor = false)
                startMirrorService()
                return
            }
        }

        // 3. 没有缓存，需要用户重新授权
        setStatus("正在请求屏幕录制授权...", okColor = false)
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                as android.media.projection.MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
    }

    private fun startMirrorService() {
        isMirroring = true
        val svc = Intent(this, MirrorService::class.java).apply {
            action = ACTION_START_MIRROR
            putExtra(EXTRA_PC_IP, pcIp)
            putExtra(EXTRA_PC_PORT, pcPort)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
            setStatus("已通知服务启动，向 ${pcIp}:${pcPort} 推帧...", okColor = false)
        } catch (e: Exception) {
            MirrorLog.e(TAG, "启动投屏服务失败", e)
            setStatus("启动服务失败: ${e.javaClass.simpleName}: ${e.message}", okColor = false)
            isMirroring = false
        }
        updateButtons()
    }

    private fun stopMirror() {
        val svc = Intent(this, MirrorService::class.java).apply {
            action = ACTION_STOP_MIRROR
        }
        // 停止指令优先用 startService：Activity 在前台时它合法，
        // 而且不会触发 startForegroundService 那套"5 秒内必须 startForeground"的约束
        var sent = false
        try {
            startService(svc)
            sent = true
        } catch (e: Exception) {
            MirrorLog.w(TAG, "startService 停止失败，改用 startForegroundService: ${e.message}")
        }
        if (!sent) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc)
                } else {
                    startService(svc)
                }
            } catch (e: Exception) {
                MirrorLog.e(TAG, "停止服务失败", e)
                setStatus("停止失败: ${e.javaClass.simpleName}: ${e.message}", okColor = false)
            }
        }
        isMirroring = false
        setStatus("已发送停止指令...")
        updateButtons()
    }

    private fun updateButtons() {
        // 连接/开始投屏不再受任何权限状态限制
        btnConnect.isEnabled = true
        btnStartMirror.isEnabled = true
        btnStopMirror.isEnabled = isMirroring
        btnClearCache.isEnabled = true
    }

    private fun clearProjectionCache() {
        MirrorService.clearProjectionResult(this)
        Toast.makeText(this, "已清除授权缓存，下次启动需要重新授权", Toast.LENGTH_SHORT).show()
        setStatus("授权缓存已清除", okColor = false)
    }

    override fun onDestroy() {
        super.onDestroy()
        LocalBroadcastManager.getInstance(this).unregisterReceiver(receiver)
    }


    // ───────────────────────── 日志（2026-10-21 新增） ─────────────────────────

    /** 把日志导出到 /sdcard/Download/PhoneHubMirror/，方便用文件管理器/微信发出来。 */
    private fun exportLog() {
        try {
            val files = MirrorLog.exportToPublic()
            val msg = if (files.isEmpty()) {
                "没有可导出的日志（还没产生日志？）"
            } else {
                "已导出 ${files.size} 个文件到：\n\n" + files.joinToString("\n")
            }
            MirrorLog.i(TAG, "导出日志: ${files.size} 个")
            android.app.AlertDialog.Builder(this)
                .setTitle("日志导出")
                .setMessage(msg)
                .setPositiveButton("知道了", null)
                .show()
        } catch (t: Throwable) {
            MirrorLog.e(TAG, "导出日志失败", t)
            android.widget.Toast.makeText(this, "导出失败: $t", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** 在 App 里直接看最近 400 行日志（不用连电脑）。 */
    private fun viewLog() {
        try {
            val text = MirrorLog.tail(400)
            val path = MirrorLog.currentFile()?.absolutePath ?: "(未初始化)"
            val tv = android.widget.TextView(this).apply {
                this.text = text
                textSize = 9f
                setTextIsSelectable(true)
                setPadding(24, 24, 24, 24)
                typeface = android.graphics.Typeface.MONOSPACE
            }
            val scroll = android.widget.ScrollView(this).apply { addView(tv) }
            android.app.AlertDialog.Builder(this)
                .setTitle("最近日志")
                .setMessage(path)
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .show()
        } catch (t: Throwable) {
            MirrorLog.e(TAG, "查看日志失败", t)
        }
    }

}
