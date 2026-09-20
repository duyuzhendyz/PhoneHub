package com.phonehub.livemap

import com.phonehub.SharedNotificationHelper
import android.Manifest
import android.app.NotificationManager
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
 *  - 采样频率：移动 2 秒 / 静止 30 秒，模式一变就重设 minTime
 *  - 模式判定（规格二）：优先用 GPS 给的速度（loc.speed），没有才用位移 ÷ 时间间隔
 *      连续 2 次 > 0.5 m/s → 移动；连续 3 次 < 0.3 m/s → 静止；中间地带维持原状
 *  - 漂移过滤（规格四）：单段速度 > 500 km/min（≈8333 m/s）整点丢弃，且不参与后续比较
 *  - 最小位移过滤：离「上一个已记录的点」≤ 25m 的定位**不落库、不上传**（改 MIN_DIST_M 可调）。
 *      注意这里是两个基准：`lastLoc` 是上一帧定位、只用于算速度和判移动/静止；
 *      `anchor` 是上一个真正记下来的点、只用于最小位移过滤。两者分开，
 *      所以被跳过的点仍然参与模式判定，不会因为不记点就误判成静止。
 *  - **时间戳用定位帧自己的时间（loc.time）**：切后台/进隧道时系统会批量补发一批位置，
 *      按"收到时间"存会挤成一团、轨迹上像瞬移；按帧时间存才补得回原位置。
 *      只丢比 MAX_FIX_AGE_MS（10 分钟）更旧的帧。
 *  - 后台保活：持 PARTIAL_WAKE_LOCK（5 分钟一续）。CPU 一睡 GPS 回调就被推迟，
 *      后台会成片不记点 —— 这是"有些点在后台都不记录"的正解。
 *  - 无网暂存（规格五）：点先落本地库，有网才补传；补传按时间戳升序，成功后删本地点
 */
class TrackService : Service() {

    companion object {
        const val TAG = "LiveMap"
        // 通知不再自成一条：轨迹状态写进 SharedNotificationHelper 那条**全 app 唯一**的
        // 常驻通知里（渠道 phonehub_foreground / ID 1001），通知栏只留一条。
        // 下面两个是旧版的（轨迹单独一条通知时用的），只在启动时用来做一次清理。
        private const val LEGACY_CHANNEL_ID = "livemap_track"
        private const val LEGACY_NOTIF_ID = 9102

        const val MOVE_INTERVAL_MS = 2_000L        // 移动模式：2 秒
        const val STILL_INTERVAL_MS = 30_000L      // 静止模式：30 秒
        const val MOVE_SPEED = 0.5                 // m/s
        const val STILL_SPEED = 0.3                // m/s
        const val MOVE_HIT = 2                     // 连续 2 次判移动
        const val STILL_HIT = 3                    // 连续 3 次判静止
        const val DRIFT_MPS = 500 * 1000.0 / 60.0  // 500 公里/分钟
        const val ACC_LOW_M = 100.0                // 精度 > 100m 只标记不丢
        const val MIN_DIST_M = 25.0                // 离上一个记录点 ≤25m 就不记（不落库也不上传）
        // 只丢「比这还旧」的定位帧。以前是 2 分钟就丢，导致切后台/进隧道期间系统
        // 批量补发的那些点全被扔掉 —— 轨迹上就出现一段空白（用户说的"跳点"）。
        const val MAX_FIX_AGE_MS = 10 * 60_000L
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
        @Volatile var skippedNear = 0            // 因「离上个点 ≤25m」被跳过的次数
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
    private var wakeLock: android.os.PowerManager.WakeLock? = null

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
        acquireWakeLock()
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
        releaseWakeLock()
        main.removeCallbacks(ticker)
        main.removeCallbacks(sampler)
        try {
            lm.removeUpdates(listener)
        } catch (_: Exception) {
        }
        // 这条前台通知是和保活服务**共用**的（同一个 ID）：
        // 先 DETACH 脱离前台，别让服务销毁时系统把整条常驻通知一起删掉；
        // 再把"轨迹记录中"从通知里去掉，恢复成纯保活文案。
        // 顺序不能反，否则会短暂丢通知（甚至把保活通知也弄没）。
        try {
            stopForeground(STOP_FOREGROUND_DETACH)
        } catch (_: Exception) {
        }
        SharedNotificationHelper.setTracking(this, null, null)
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

    // ============================== 保活（别让 CPU 睡掉 GPS）==============================

    /**
     * 持一把 PARTIAL_WAKE_LOCK。
     *
     * 熄屏后 CPU 一进深度睡眠，`requestLocationUpdates` 的回调和我们自己的 Handler 都会被推迟，
     * 后台就会成片地不记点（用户反馈的"有一些点在后台都不记录"）。GPS 记录本来就必须一直醒着，
     * 这里用功耗换可靠性。
     *
     * 续期方式：**只在没持有时才 acquire**（带 30 分钟超时兜底），由 ticker（30s）来续。
     * 不用"每次 acquire 刷新超时"是因为非引用计数的 WakeLock 反复 acquire 语义容易踩坑；
     * 30 分钟的余量足够大，即使某次 tick 被推迟也不会让锁意外断掉；
     * 30 分钟兜底还能保证服务异常退出后不会永久占着锁。
     */
    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
            val wl = wakeLock ?: pm.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK, "PhoneHub:TrackGps"
            ).also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
            if (wl.isHeld) return
            wl.acquire(30 * 60_000L)
        } catch (e: Exception) {
            Log.w(TAG, "获取 WakeLock 失败: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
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
        // 用**定位帧自己的时间**（loc.time），而不是"收到它的时间"（now）：
        //  · 切后台/进隧道/信号弱时，系统会把一段时间内的位置**批量补发**过来，
        //    按"收到时间"存会让这些点全挤在同一时刻，轨迹上是直上直下的瞬移；
        //    按帧时间存才能把它们正确补进轨迹（不再出现空白段）。
        //  · 只丢比 MAX_FIX_AGE_MS 还旧的帧（那是系统缓存里的陈年位置，不是这一路的）。
        val tFix = if (loc.time > 0L) loc.time else now
        if (now - tFix > MAX_FIX_AGE_MS) return

        lastFixMs = now
        lastLat = loc.latitude
        lastLng = loc.longitude
        lastAcc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else -1.0
        hasNet = netOk()

        val prev = lastLoc
        // 优先用硬件/GPS 直接给出的速度（更准，也少一次误判导致的跳点）；
        // 硬件没给才用位移÷时间自己算。
        var speed = if (loc.hasSpeed() && loc.speed >= 0f) loc.speed.toDouble() else 0.0
        if (prev != null) {
            val dt = (tFix - lastTs) / 1000.0
            val dist = prev.distanceTo(loc).toDouble()
            if (dt > 0) {
                val calc = dist / dt
                // ---- 漂移过滤（规格四）----
                if (calc > DRIFT_MPS) {
                    droppedDrift++
                    lastError = "丢弃 1 个漂移点（${(dist / 1000).toInt()}km/${dt.toInt()}s）"
                    return                      // 不更新 lastLoc，下一个点仍与上一个有效点比
                }
                if (!loc.hasSpeed() || loc.speed < 0f) speed = calc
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
        lastTs = tFix                              // 同一基准：后面所有 dt 都按帧时间算

        // ---- 最小位移过滤：离上一个记录点 ≤25m 就不记（不落本地库、也不上传）----
        val a = anchor
        if (a != null) {
            val near = a.distanceTo(loc).toDouble()
            if (near <= MIN_DIST_M) {
                skippedNear++
                return                          // 不落库、不上传；速度/模式判定已吃过这一帧
            }
        }

        val id = "${SyncApi.device(this)}-$tFix-${seq++}"
        db.insert(
            TrackPoint(
                id = id, ts = tFix, lat = loc.latitude, lng = loc.longitude,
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
            acquireWakeLock()          // 续期：保证后台一直醒着采点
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

    /** 轨迹标题：并进常驻通知后，它就是那条通知的标题 */
    private fun trackNotifTitle(): String {
        val modeText = if (mode == "move") "移动（2 秒/点）" else "静止（30 秒/点）"
        return "轨迹记录中 · $modeText"
    }

    /** 轨迹进度：并进常驻通知的正文（"保持与电脑的连接 · ……"后半段） */
    private fun trackNotifText(): String =
        "${if (hasNet) "已联网" else "无网暂存"} · 待传 $pendingCount 点 · 已传 $uploadedTotal 点"

    /**
     * 刷新轨迹进度。
     *
     * 注意：这里**不再自己发一条通知**，而是把状态写进全 app 唯一的那条常驻通知
     * （保活通知），所以用户在通知栏里始终只看到一条 —— 需求和实现都在这儿对齐。
     */
    private fun updateNotification(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - notifAt < 5000L) return
        notifAt = now
        SharedNotificationHelper.setTracking(this, trackNotifTitle(), trackNotifText())
    }

    private fun startForegroundCompat() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr != null) {
            SharedNotificationHelper.ensurePersistChannel(mgr)
            // 清理旧版遗留：以前轨迹是**单独一条**通知（渠道 livemap_track / ID 9102）。
            // 现在并进常驻通知了，那条旧渠道和残留通知不撤掉的话，通知栏里看着还是两条。
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    mgr.deleteNotificationChannel(LEGACY_CHANNEL_ID)
                }
                mgr.cancel(LEGACY_NOTIF_ID)
            } catch (_: Exception) {
            }
        }
        // 先把轨迹状态写进常驻通知（不发通知），再用**同一个 ID** 进前台：
        // 系统里因此只有一条通知（保活 + 轨迹合一），而不是两条各占一行。
        SharedNotificationHelper.setTracking(
            this, trackNotifTitle(), trackNotifText(), forcePost = false
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                SharedNotificationHelper.PERSIST_NOTIFICATION_ID,
                SharedNotificationHelper.buildPersist(this),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            )
        } else {
            startForeground(
                SharedNotificationHelper.PERSIST_NOTIFICATION_ID,
                SharedNotificationHelper.buildPersist(this)
            )
        }
    }
}
