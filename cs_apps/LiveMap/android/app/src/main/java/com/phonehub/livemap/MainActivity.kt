package com.phonehub.livemap

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * LiveMap 控制台（功能4「查看手机移动路线图」）
 * ============================================
 *  1. 填电脑地址（局域网 http://IP:5678 或 Cloudflare 隧道 https://xxx.trycloudflare.com）
 *  2. 点「开始记录」→ 前台服务按 3 秒/1 分钟采样，落本地库并自动补传
 *  3. 点「今天/昨天/最近7天/自定义」看轨迹（手机端也能看，数据带 7 天缓存）
 *  4. 「清空全部」双端一起清
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_PERM = 1001
        private const val PREF = SyncApi.PREF
    }

    private lateinit var baseEt: EditText
    private lateinit var startBtn: Button
    private lateinit var statusTv: TextView
    private lateinit var d1Et: EditText
    private lateinit var d2Et: EditText
    private val ui = Handler(Looper.getMainLooper())
    private var pendingStart = false

    private val refresh = object : Runnable {
        override fun run() {
            renderStatus()
            ui.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        askNotificationPermIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresh)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(refresh)
    }

    // ============================== 界面 ==============================

    private fun buildUi(): View {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF151515.toInt())
            setPadding(pad, pad, pad, pad)
        }
        fun label(text: String, size: Float = 13f, color: Int = 0xFFB0B0B0.toInt()) =
            TextView(this).apply {
                this.text = text
                textSize = size
                setTextColor(color)
            }
        fun row(vararg vs: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            vs.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
        }

        root.addView(label("移动路线图 · 手机端", 18f, 0xFF00E676.toInt()))
        root.addView(label("纯 GPS 采样 · 无网暂存补传 · 双端 7 天保留", 12f, 0xFF808080.toInt()))
        root.addView(space(pad))

        root.addView(label("电脑端地址（Cloudflare 隧道或局域网）", 13f))
        baseEt = EditText(this).apply {
            setText(
                getSharedPreferences(PREF, MODE_PRIVATE)
                    .getString(SyncApi.KEY_BASE, SyncApi.DEFAULT_BASE)
            )
            hint = "https://xxxx.trycloudflare.com  或  http://192.168.3.9:5678"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(0xFFE0E0E0.toInt())
            setHintTextColor(0xFF777777.toInt())
            setBackgroundColor(0xFF262626.toInt())
            setSingleLine(true)
        }
        root.addView(baseEt)
        root.addView(space(pad / 2))

        startBtn = Button(this).apply {
            text = "开始记录"
            setOnClickListener { toggle() }
        }
        root.addView(startBtn)
        root.addView(space(pad / 2))

        root.addView(label("查看轨迹", 13f))
        val b1 = Button(this).apply { text = "今天"; setOnClickListener { open("today") } }
        val b2 = Button(this).apply { text = "昨天"; setOnClickListener { open("yesterday") } }
        val b3 = Button(this).apply { text = "最近7天"; setOnClickListener { open("7d") } }
        root.addView(row(b1, b2, b3))
        root.addView(space(pad / 2))

        root.addView(label("自定义时间段（yyyy-MM-dd HH:mm）", 12f))
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val cal = Calendar.getInstance()
        d1Et = EditText(this).apply {
            setText(fmt.format(Date(cal.apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0) }.timeInMillis)))
            setTextColor(0xFFE0E0E0.toInt()); setBackgroundColor(0xFF262626.toInt()); setSingleLine(true)
            textSize = 13f
        }
        d2Et = EditText(this).apply {
            setText(fmt.format(Date(System.currentTimeMillis())))
            setTextColor(0xFFE0E0E0.toInt()); setBackgroundColor(0xFF262626.toInt()); setSingleLine(true)
            textSize = 13f
        }
        root.addView(row(d1Et, d2Et))
        root.addView(
            Button(this).apply {
                text = "查询自定义时间段"
                setOnClickListener {
                    val s = fmt.parse(d1Et.text.toString().trim())?.time
                    val e = fmt.parse(d2Et.text.toString().trim())?.time
                    if (s == null || e == null) {
                        Toast.makeText(this@MainActivity, "时间格式不对", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    open("custom", s, e)
                }
            }
        )
        root.addView(space(pad / 2))

        val bUp = Button(this).apply {
            text = "立即补传"
            setOnClickListener {
                startService(Intent(this@MainActivity, TrackService::class.java).setAction(TrackService.ACTION_UPLOAD))
                Toast.makeText(this@MainActivity, "已触发补传", Toast.LENGTH_SHORT).show()
            }
        }
        val bClear = Button(this).apply {
            text = "清空全部轨迹"
            setBackgroundColor(0xFF5C1F1F.toInt())
            setOnClickListener {
                android.app.AlertDialog.Builder(this@MainActivity)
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
        root.addView(row(bUp, bClear))
        root.addView(space(pad))

        root.addView(label("状态", 13f, 0xFF9E9E9E.toInt()))
        statusTv = TextView(this).apply {
            textSize = 12.5f
            setTextColor(0xFFD0D0D0.toInt())
            typeface = android.graphics.Typeface.MONOSPACE
            setBackgroundColor(0xFF1E1E1E.toInt())
            setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
            gravity = Gravity.START
        }
        root.addView(
            statusTv,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        root.addView(space(pad / 2))
        root.addView(
            label(
                "说明：\n" +
                        "· 定位只用 GPS，不联网也能出经纬度；没网时点存本地，恢复后按时间顺序补传。\n" +
                        "· 移动 3 秒一次、静止 1 分钟一次；速度连续 2 次>0.5m/s 判移动，连续 3 次<0.3m/s 判静止。\n" +
                        "· 单段速度>500km/分钟的点判为漂移，直接丢弃。\n" +
                        "· 电脑端只保留最近 7 天，按天整表清理。",
                11f, 0xFF808080.toInt()
            )
        )

        return ScrollView(this).apply { addView(root) }
    }

    private fun space(px: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px / 2)
    }

    // ============================== 起停 ==============================

    private fun toggle() {
        if (TrackService.running) {
            stopService(Intent(this, TrackService::class.java))
            Toast.makeText(this, "已停止记录", Toast.LENGTH_SHORT).show()
            ui.postDelayed({ renderStatus() }, 400)
        } else {
            start()
        }
    }

    private fun start() {
        val base = baseEt.text.toString().trim().trimEnd('/')
        if (base.isBlank()) {
            Toast.makeText(this, "请先填电脑端地址", Toast.LENGTH_SHORT).show()
            return
        }
        getSharedPreferences(PREF, MODE_PRIVATE).edit().putString(SyncApi.KEY_BASE, base).apply()

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingStart = true
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ), REQ_PERM
            )
            return
        }
        doStart()
    }

    private fun doStart() {
        val it = Intent(this, TrackService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(it) else startService(it)
        Toast.makeText(this, "开始记录轨迹", Toast.LENGTH_SHORT).show()
        ui.postDelayed({ renderStatus() }, 500)
    }

    private fun askNotificationPermIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1002)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM && pendingStart &&
            grantResults.isNotEmpty() &&
            grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingStart = false
            doStart()
        } else if (requestCode == REQ_PERM) {
            Toast.makeText(this, "没有定位权限，无法记录轨迹", Toast.LENGTH_LONG).show()
        }
    }

    // ============================== 查看轨迹 ==============================

    private fun open(kind: String, s: Long = 0L, e: Long = 0L) {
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

    // ============================== 状态 ==============================

    private fun renderStatus() {
        startBtn.text = if (TrackService.running) "停止记录" else "开始记录"
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val sb = StringBuilder()
        sb.append(if (TrackService.running) "● 记录中" else "○ 已停止").append('\n')
        sb.append("电脑   ").append(baseEt.text.toString().trim()).append('\n')
        sb.append("模式   ").append(
            if (TrackService.mode == "move") "移动（3 秒/点）" else "静止（1 分钟/点）"
        ).append('\n')
        if (TrackService.lastFixMs > 0) {
            sb.append("定位   ").append("%.6f, %.6f".format(TrackService.lastLat, TrackService.lastLng)).append('\n')
            sb.append("速度   ").append("%.2f m/s（%.1f km/h）".format(TrackService.lastSpeed, TrackService.lastSpeed * 3.6)).append('\n')
            sb.append("精度   ").append(
                if (TrackService.lastAcc >= 0) "%.0f m".format(TrackService.lastAcc) +
                        if (TrackService.lastAcc > TrackService.ACC_LOW_M) "（>100m，已标记）" else ""
                else "未知"
            ).append('\n')
            sb.append("采样   ").append(fmt.format(Date(TrackService.lastFixMs))).append('\n')
        } else {
            sb.append("定位   等待第一次 GPS 定位…\n")
        }
        sb.append("网络   ").append(if (TrackService.hasNet) "已联网" else "无网（本地暂存）").append('\n')
        sb.append("本地   ").append(TrackService.localCount).append(" 点待传\n")
        sb.append("已传   ").append(TrackService.uploadedTotal).append(" 点")
        if (TrackService.lastPushMs > 0) sb.append("（").append(fmt.format(Date(TrackService.lastPushMs))).append("）")
        sb.append('\n')
        if (TrackService.droppedDrift > 0) sb.append("漂移   已丢弃 ").append(TrackService.droppedDrift).append(" 点\n")
        if (TrackService.skippedNear > 0) sb.append("近距   已跳过 ").append(TrackService.skippedNear)
            .append(" 点（离上个点 ≤").append(TrackService.MIN_DIST_M.toInt()).append("m）\n")
        TrackService.lastError?.let { sb.append("⚠ ").append(it) }
        statusTv.text = sb.toString()
    }
}
