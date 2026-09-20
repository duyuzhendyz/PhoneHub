package com.ph.mirror

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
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
    }

    private lateinit var tvStatus: TextView
    private lateinit var etPcIp: EditText
    private lateinit var etPort: EditText
    private lateinit var btnConnect: Button
    private lateinit var btnStartMirror: Button
    private lateinit var btnStopMirror: Button
    private lateinit var tvFps: TextView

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
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        etPcIp = findViewById(R.id.etPcIp)
        etPort = findViewById(R.id.etPort)
        btnConnect = findViewById(R.id.btnConnect)
        btnStartMirror = findViewById(R.id.btnStartMirror)
        btnStopMirror = findViewById(R.id.btnStopMirror)
        tvFps = findViewById(R.id.tvFps)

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

        updateButtons()
        setStatus("就绪 —— ① 连接电脑，② 开始投屏", okColor = false)
        requestNotificationPermissionIfNeeded()
    }

    private fun setStatus(msg: String, okColor: Boolean = true) {
        tvStatus.text = msg
        tvStatus.setTextColor(if (okColor) 0xFF00E676.toInt() else 0xFFBBBBBB.toInt())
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
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                MirrorService.setPendingResult(resultCode, data)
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
        setStatus("正在连接 ${pcIp}:${pcPort} ...", okColor = false)
        Thread {
            val result = probeServer()
            runOnUiThread {
                if (result.ok) {
                    setStatus("已连接 ${pcIp}:${pcPort} ✓ 可以点③开始投屏")
                } else {
                    setStatus("连接失败: ${result.error}", okColor = false)
                    Toast.makeText(this, "连接失败", Toast.LENGTH_SHORT).show()
                }
                updateButtons()
            }
        }.start()
    }

    private class ProbeResult(val ok: Boolean, val error: String)

    private fun probeServer(): ProbeResult {
        return try {
            val conn = URL("http://$pcIp:$pcPort/status").openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.requestMethod = "GET"
            val code = conn.responseCode
            conn.disconnect()
            if (code == 200) ProbeResult(true, "") else ProbeResult(false, "HTTP $code")
        } catch (e: IOException) {
            ProbeResult(false, "${e.javaClass.simpleName}: ${e.message}")
        } catch (e: Exception) {
            ProbeResult(false, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun startMirror() {
        pcIp = etPcIp.text.toString().trim()
        pcPort = etPort.text.toString().toIntOrNull() ?: 5423

        okFrames = 0
        failFrames = 0
        tvFps.text = "[启动中] 等待首帧..."

        // 已持有 MediaProjection（上次没销毁）就直接启动，不再弹授权
        if (MirrorService.hasProjection()) {
            setStatus("已有投屏授权，直接启动...", okColor = false)
            startMirrorService()
            return
        }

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
            Log.e(TAG, "启动投屏服务失败", e)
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
            Log.w(TAG, "startService 停止失败，改用 startForegroundService: ${e.message}")
        }
        if (!sent) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc)
                } else {
                    startService(svc)
                }
            } catch (e: Exception) {
                Log.e(TAG, "停止服务失败", e)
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
    }

    override fun onDestroy() {
        super.onDestroy()
        LocalBroadcastManager.getInstance(this).unregisterReceiver(receiver)
    }
}
