package com.phonehub.livemap

import com.phonehub.R
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executors

/**
 * 轨迹采集前台服务（规格一~五、十二）
 * ==================================
 *  - 定位源：**纯 GPS**（LocationManager.GPS_PROVIDER），不依赖网络；无网也能出经纬度。
 *    （FusedLocationProvider 的 PRIORITY_HIGH_ACCURACY 需要 GMS 且会混用网络定位，这里刻意不用）
 *  - 采样频率：移动 3 秒 / 静止 1 分钟，模式一变就重设 minTime
 *  - 模式判定（规格二）：速度 = 位移 ÷ 时间间隔
 *      连续 2 次 > 0.5 m/s → 移动；连续 3 次 < 0.3 m/s → 静止；中间地带维持原状
 *  - 漂移过滤（规格四）：单段速度 > 500 km/min（≈8333 m/s）整点丢弃，且不参与后续比较
 *  - 最小位移过滤：离「上一个已记录的点」≤ 50m 的定位**不落库、不上传**（改 MIN_DIST_M 可调）。
 *      注意这里是两个基准：`lastLoc` 是上一帧定位、只用于算速度和判移动/静止；
 *      `anchor` 是上一个真正记下来的点、只用于最小位移过滤。两者分开，
 *      所以被跳过的点仍然参与模式判定，不会因为不记点就误判成静止。
 *  - 无网暂存（规格五）：点先落本地库，有网才补传；补传按时间戳升序，成功后删本地点
 */
class TrackService : Service() {

    companion object {
        const val TAG = "LiveMap"
        const val CHANNEL_ID = "livemap_track"
        const val NOTIF_ID = 9102

        const val MOVE_INTERVAL_MS = 3_000L        // 移动模式：3 秒
        const val STILL_INTERVAL_MS = 60_000L      // 静止模式：1 分钟
        const val MOVE_SPEED = 0.5                 // m/s
        const val STILL_SPEED = 0.3                // m/s
        const val MOVE_HIT = 2                     // 连续 2 次判移动
        const val STILL_HIT = 3                    // 连续 3 次判静止
        const val DRIFT_MPS = 500 * 1000.0 / 60.0  // 500 公里/分钟
        const val ACC_LOW_M = 100.0                // 精度 > 100m 只标记不丢
        const val MIN_DIST_M = 50.0                // 离上一个记录点 ≤50m 就不记（不落库也不上传）
        const val KEEP_DAYS = 7L
        const val UPLOAD_TICK_MS = 30_000L
        const val BATCH = 300                      // 单批最多补传点数

        const val ACTION_UPLOAD = "com.phonehub.livemap.UPLOAD"

        // ===== 界面读的状态（同进程直接读） =====
        @Volatile var running = false
        @Volatile var mode = "move"
        @Volatile var lastFixMs = 0L
        @Volatile var lastLat = 0.0
        @Volatile var lastLng = 0.0
        @Volatile var lastSpeed = 0.0
        @Volatile var lastAcc = 0.0
        @Volatile var hasNet = false
        @Volatile var localCount = 0
        @Volatile var pendingCount = 0
        @Volatile var uploadedTotal = 0L
        @Volatile var lastPushMs = 0L
        @Volatile var lastError: String? = null
        @Volatile var droppedDrift = 0
        @Volatile var skippedNear = 0            // 因「离上个点 ≤50m」被跳过的次数
    }

    private lateinit var lm: LocationManager
    private lateinit var db: TrackDb
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    /** 上一次「有效定位」：只用来算速度和判移动/静止，每次定位都会更新（含被跳过的点） */
    private var lastLoc: Location? = null
    private var lastTs = 0L
    /** 上一个「真正记录并上传的点」：最小位移过滤以它为基准，只有记点时才更新 */
    private var anchor: Location? = null
    private var moveStreak = 0
    private var stillStreak = 0
    private var seq = 0
    private var notifAt = 0L

    // ============================== 生命周期 ==============================

    override fun onCreate() {
        super.onCreate()
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        db = TrackDb(this)

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            lastError = "缺少定位权限，服务已停止"
            stopSelf()
            return
        }
        startForegroundCompat()
        running = true
        requestUpdates(intervalOf(mode))
        main.post(sampler)          // 本地点数只是展示用，不需要精确计时
        main.post(ticker)
        Log.i(TAG, "TrackService 启动，模式=$mode")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_UPLOAD) uploadNow()
        return START_STICKY
    }

    override fun onBind(intent: Intent?) = null

    override fun onDestroy() {
        running = false
        main.removeCallbacks(ticker)
        main.removeCallbacks(sampler)
        try {
            lm.removeUpdates(listener)
        } catch (_: Exception) {
        }
        super.onDestroy()
        Log.i(TAG, "TrackService 停止")
    }

    // ============================== 采样 ==============================

    private fun intervalOf(m: String) =
        if (m == "move") MOVE_INTERVAL_MS else STILL_INTERVAL_MS

    private fun requestUpdates(intervalMs: Long) {
        try {
            lm.removeUpdates(listener)
        } catch (_: Exception) {
        }
        try {
            lm.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, intervalMs, 0f, listener, main.looper
            )
        } catch (e: Exception) {
            lastError = "GPS 不可用：${e.message}"
            Log.w(TAG, "requestLocationUpdates 失败", e)
        }
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) = onFix(loc)
        override fun onProviderDisabled(provider: String) {
            lastError = "GPS 已关闭（长时间无信号期间不记录，恢复后继续）"
        }
        override fun onProviderEnabled(provider: String) {
            lastError = null
        }
        @Deprecated("旧回调，兼容低版本")
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
    }

    private fun onFix(loc: Location) {
        val now = System.currentTimeMillis()
        // 系统给的旧帧（例如切后台后补发）不要
        if (now - loc.time > 120_000L) return

        lastFixMs = now
        lastLat = loc.latitude
        lastLng = loc.longitude
        lastAcc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else -1.0
        hasNet = netOk()

        val prev = lastLoc
        var speed = 0.0
        if (prev != null) {
            val dt = (now - lastTs) / 1000.0
            val dist = prev.distanceTo(loc).toDouble()
            if (dt > 0) {
                // ---- 漂移过滤（规格四）----
                if (dist / dt > DRIFT_MPS) {
                    droppedDrift++
                    lastError = "丢弃 1 个漂移点（${(dist / 1000).toInt()}km/${dt.toInt()}s）"
                    return                      // 不更新 lastLoc，下一个点仍与上一个有效点比
                }
                speed = dist / dt
            }
            // ---- 移动/静止判定（规格二）----
            if (dt >= 0.5) {
                when {
                    speed > MOVE_SPEED -> {
                        moveStreak++; stillStreak = 0
                        if (mode != "move" && moveStreak >= MOVE_HIT) setMode("move")
                    }
                    speed < STILL_SPEED -> {
                        stillStreak++; moveStreak = 0
                        if (mode != "still" && stillStreak >= STILL_HIT) setMode("still")
                    }
                    else -> { moveStreak = 0; stillStreak = 0 }   // 中间地带：维持当前模式
                }
            }
        }
        lastSpeed = speed
        lastLoc = loc                              // 这一帧照样参与下一次的速度/模式判定
        lastTs = now

        // ---- 最小位移过滤：离上一个记录点 ≤50m 就不记（不落本地库、也不上传）----
        val a = anchor
        if (a != null) {
            val near = a.distanceTo(loc).toDouble()
            if (near <= MIN_DIST_M) {
                skippedNear++
                return                          // 不落库、不上传；速度/模式判定已吃过这一帧
            }
        }

        val id = "${SyncApi.device(this)}-$now-${seq++}"
        db.insert(
            TrackPoint(
                id = id, ts = now, lat = loc.latitude, lng = loc.longitude,
                speed = speed, acc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else -1.0,
                net = hasNet, mode = mode
            )
        )
        anchor = loc                               // 基准换成刚记录的这个点
        refreshCounts()
        if (hasNet) uploadNow()
    }

    private fun setMode(m: String) {
        if (mode == m) return
        mode = m
        moveStreak = 0
        stillStreak = 0
        requestUpdates(intervalOf(m))
        Log.i(TAG, "切换模式 → $m（采样间隔 ${intervalOf(m) / 1000}s）")
        updateNotification(true)
    }

    // ============================== 补传 ==============================

    private fun uploadNow() {
        io.submit {
            val pts = db.pending(BATCH)
            if (pts.isEmpty()) return@submit
            if (!netOk()) {
                hasNet = false
                return@submit
            }
            val (okIds, err) = SyncApi.push(this, pts)
            if (err != null) {
                hasNet = false
                lastError = "补传失败：$err"
            } else {
                hasNet = true
                db.deleteIds(okIds)
                uploadedTotal += okIds.size
                lastPushMs = System.currentTimeMillis()
                lastError = null
                // 还有剩余就继续（一次最多 BATCH 条）
                if (okIds.size == BATCH) uploadNow()
            }
            refreshCounts()
        }
    }

    private fun netOk(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val n = cm.activeNetwork ?: return false
            cm.getNetworkCapabilities(n)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected == true
        }
    }

    private fun refreshCounts() {
        localCount = db.count()
        pendingCount = localCount
    }

    /** 定时：补传 + 清本地 7 天前的点 */
    private val ticker = object : Runnable {
        override fun run() {
            hasNet = netOk()
            if (hasNet) uploadNow()
            db.cleanupOlderThan(System.currentTimeMillis() - KEEP_DAYS * 86400_000L)
            refreshCounts()
            updateNotification(false)
            main.postDelayed(this, UPLOAD_TICK_MS)
        }
    }

    /** 界面状态刷新（不必那么勤） */
    private val sampler = object : Runnable {
        override fun run() {
            refreshCounts()
            main.postDelayed(this, 1000L)
        }
    }

    // ============================== 通知 ==============================

    private fun updateNotification(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - notifAt < 5000L) return
        notifAt = now
        val mgr = getSystemService(NotificationManager::class.java) ?: return
        mgr.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val modeText = if (mode == "move") "移动（3 秒/点）" else "静止（1 分钟/点）"
        val text = "${if (hasNet) "已联网" else "无网暂存"} · 待传 $pendingCount 点 · 已传 $uploadedTotal 点"
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("轨迹记录中 · $modeText")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun startForegroundCompat() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && mgr != null) {
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID, getString(R.string.notif_channel),
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }
    }
}
