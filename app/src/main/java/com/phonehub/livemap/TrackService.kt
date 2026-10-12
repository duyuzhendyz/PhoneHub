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
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import java.util.concurrent.Executors

/**
 * 轨迹采集前台服务（规格一~五、十二）
 * ==================================
 *  - 定位源：**纯 GPS**（LocationManager.GPS_PROVIDER），不依赖网络；无网也能出经纬度。
 *    （FusedLocationProvider 的 PRIORITY_HIGH_ACCURACY 需要 GMS 且会混用网络定位，这里刻意不用）
 *  - 采样频率：移动 5 秒 / 静止 60 秒 + 系统级 minDistance=15m 源头过滤，模式一变就重设
 *  - 回调跑在专用 HandlerThread（TrackLoc）：onFix 的 netOk/SQLite 写查不再占主线程
 *  - 上传：每颗点不再单发一次 HTTP（radio 尾持费电），由 30 秒 ticker 批量补传
 *  - 计数：界面"待传点数"走内存增量 + 每 30 秒真 COUNT 校准，不再每秒/每点全表扫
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
 *  - 后台保活：**移动模式**持 PARTIAL_WAKE_LOCK（10 分钟一续）—— CPU 一睡 GPS 回调就被推迟，
 *    移动采点会成片不记录（"有些点在后台都不记录"的正解）；**静止模式放锁**让系统进 Doze，
 *    静止时靠"帧时间戳 + 10 分钟补发兜底"记点，不需要 CPU 一直醒着。
 *  - 低精度过滤：精度 > ACC_LOW_M（100m）的帧直接丢弃（冷启动/隧道口/室内的垃圾点，
 *      否则它会污染 anchor，后面真实位置反而被"距锚点 ≤25m"拒掉）。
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

        const val MOVE_INTERVAL_MS = 5_000L        // 移动模式：5 秒
        const val STILL_INTERVAL_MS = 60_000L      // 静止模式：60 秒
        // 系统级最小位移过滤（2026-10-11 优化批）：
        //   以前 minDistance 传 0f，每颗定位都回调进 App，再由 App 用 MIN_DIST_M 丢弃 ——
        //   步行 1.4m/s 时约 89% 的回调是白烧的（攒够 25m 要 9 颗点）。
        //   现在让系统在源头过滤：没挪动 15 米就不回调，GPS 芯片和 App 同时减负。
        //   15m 刻意小于记录阈值 25m：保证挪动速度够用时不丢点，只丢"原地抖动"。
        //   ⚠️ 不同 ROM 对 minTime/minDistance 的 AND/OR 语义有差异，装机后看
        //      skippedNear/fixCount 是否合理；若静止时仍有高频回调，说明该 ROM 按 OR 处理。
        const val MIN_DIST_SYSTEM_M = 15f          // requestLocationUpdates 的 minDistance
        const val MOVE_SPEED = 0.5                 // m/s
        const val STILL_SPEED = 0.3                // m/s
        const val MOVE_HIT = 2                     // 连续 2 次判移动
        const val STILL_HIT = 3                    // 连续 3 次判静止
        const val DRIFT_MPS = 500 * 1000.0 / 60.0  // 500 公里/分钟
        const val ACC_LOW_M = 100.0                // 精度 > 100m 视为垃圾点
        const val MIN_DIST_M = 25.0                // 离上一个记录点 ≤25m 就不记（不落库也不上传）
        // 只丢「比这还旧」的定位帧。以前是 2 分钟就丢，导致切后台/进隧道期间系统
        // 批量补发的那些点全被扔掉 —— 轨迹上就出现一段空白（用户说的"跳点"）。
        const val MAX_FIX_AGE_MS = 10 * 60_000L
        const val KEEP_DAYS = 7L
        const val UPLOAD_TICK_MS = 30_000L
        const val BATCH = 300                      // 单批最多补传点数
        // 移动模式的 WakeLock 时长：远大于一个 tick，即使某次续期被 Doze 推迟也不断档；
        // 又有超时兜底，服务异常退出不会永久占锁。静止模式不放长锁（见 applyWakeLock）。
        const val WAKE_MOVE_MS = 10 * 60_000L

        /** 采样间隔的展示文案（通知与轨迹页共用，避免各处写死"2 秒/点"和常量脱节） */
        fun sampleLabel(m: String): String = "${intervalOf(m) / 1000} 秒/点"

        fun intervalOf(m: String) =
            if (m == "move") MOVE_INTERVAL_MS else STILL_INTERVAL_MS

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
        @Volatile var droppedLowAcc = 0             // 因「精度 > ACC_LOW_M」被丢的次数
        @Volatile var fixCount = 0                  // 进过 onFix 的总帧数（验证 minDistance 是否生效）
        @Volatile var skippedNear = 0            // 因「离上个点 ≤25m」被跳过的次数
    }

    private lateinit var lm: LocationManager
    private lateinit var db: TrackDb
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    /**
     * 定位回调专用线程（2026-10-11 优化批）。
     *
     * 以前 `requestLocationUpdates` 传的是 main.looper，于是 onFix 里
     * `netOk()`（Binder 调用）+ `db.insert`（SQLite 写盘）+ `db.count`（全表扫）
     * 全部发生在**主线程**，移动模式每几秒撞一次 UI —— 掉帧，极端情况 ANR。
     * 不用 requestLocationUpdates 的 Executor 重载是因为它要 API 30，minSdk 24。
     * 注意：`SharedNotificationHelper`（Binder notify）与 `@Volatile` 状态更新
     * 在子线程调用都安全，本类没有碰任何 View。
     */
    private var locThread: HandlerThread? = null
    private var locHandler: Handler? = null

    /**
     * 本地待传点数的**内存计数**（= localCount = pendingCount，本表只存未上传的点）。
     * 以前这些数字靠每点一次 + 每秒一次的 `db.count()` 全表扫现算；
     * 现在只在启动时对一次账，之后 insert/delete/清理就地增减。
     */
    private val localCounter = java.util.concurrent.atomic.AtomicInteger(0)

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
        wakeForMode()
        running = true
        // 定位/落库线程：先建好，requestUpdates 要用它的 looper
        locThread = HandlerThread("TrackLoc").also { it.start() }
        locHandler = Handler(locThread!!.looper)
        io.submit { recalibrateCount() }   // 启动时用一次真 COUNT 校准内存计数，之后全靠增减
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
        // 注销监听（removeUpdates 无 Looper 线程要求，直接调），再收回调线程
        try {
            lm.removeUpdates(listener)
        } catch (_: Exception) {
        }
        locThread?.quitSafely()
        locHandler = null
        locThread = null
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
    // intervalOf 已上移到 companion object（轨迹页 UI 也要用它生成文案）

    private fun requestUpdates(intervalMs: Long) {
        try {
            lm.removeUpdates(listener)
        } catch (_: Exception) {
        }
        try {
            // minDistance 交给系统过滤（见 MIN_DIST_SYSTEM_M 注释），回调改到专用线程
            lm.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, intervalMs, MIN_DIST_SYSTEM_M,
                listener, (locHandler ?: main).looper
            )
        } catch (e: Exception) {
            lastError = "GPS 不可用：${e.message}"
            Log.w(TAG, "requestLocationUpdates 失败", e)
        }
    }

    // ============================== 保活（别让 CPU 睡掉 GPS）==============================

    /**
     * 按模式调整 PARTIAL_WAKE_LOCK（2026-10-11 优化批，替代原来"永远持锁"）。
     *
     * 背景：熄屏后 CPU 一进深度睡眠，`requestLocationUpdates` 的回调和 Handler 都会被推迟，
     * 移动采点会成片丢失（用户反馈"有些点在后台都不记录"的正解就是这把锁）。
     * 但"永远持锁"= 系统永远进不了 Doze，静止/闲置时也在整机电量放血 —— 静止态其实
     * 60 秒才一颗点，回调晚到几分钟完全可以接受：onFix 用的是**定位帧自己的时间戳**
     * + `MAX_FIX_AGE_MS`（10 分钟）兜底，系统空闲窗口批量补发的点照样能正确补进轨迹。
     *
     * 策略：
     *  - 移动模式：持 WAKE_MOVE_MS 长锁，每 tick 续期；
     *  - 静止模式：**不持长锁**（timeoutMs ≤ 0 → 释放），让系统能睡。
     *  ⚠️ 装机验证点：静止期过后再移动，看 fixCount/lastFixMs 是否连续、轨迹有无空白；
     *  若该 ROM 深睡把补发也吞了（10 分钟都拿不到），把 STILL 的 timeoutMs 改回小值即可，
     *  开关就在下面一处。
     *
     * 语义细节：非引用计数 WakeLock 在**已持有时重复 acquire 不会刷新超时**（AOSP 只在
     * 0→1 边沿应用 timeout），所以换时长必须先 release 再 acquire；原实现"已持有就跳过"
     * 配合 30 分钟超长兜底是同一套考虑。release+acquire 之间的空窗是微秒级，无碍。
     */
    private var lastWakeTimeout = 0L

    private fun applyWakeLock(timeoutMs: Long) {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
            val wl = wakeLock ?: pm.newWakeLock(
                android.os.PowerManager.PARTIAL_WAKE_LOCK, "PhoneHub:TrackGps"
            ).also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
            if (timeoutMs <= 0L) {
                if (wl.isHeld) wl.release()
                lastWakeTimeout = 0L
                return
            }
            if (wl.isHeld && lastWakeTimeout == timeoutMs) return   // 同一档，不动（防抖）
            if (wl.isHeld) wl.release()
            wl.acquire(timeoutMs)
            lastWakeTimeout = timeoutMs
        } catch (e: Exception) {
            Log.w(TAG, "调整 WakeLock 失败: ${e.message}")
        }
    }

    private fun wakeForMode() = applyWakeLock(
        if (mode == "move") WAKE_MOVE_MS else 0L
    )

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
        lastWakeTimeout = 0L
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
        fixCount++

        // ---- 低精度过滤（2026-10-11 补实现 ACC_LOW_M；原注释承诺有、代码没有）----
        // 冷启动第一帧、隧道口、室内靠窗的精度常达 200~1000m；这种点一旦入库，
        // ① 它会成为 anchor，后面真实位置反而因"距锚点 ≤25m"被拒；② 轨迹上出现毛刺。
        // 所以直接丢弃。
        if (loc.hasAccuracy() && loc.accuracy > ACC_LOW_M) {
            droppedLowAcc++
            Log.i(TAG, "丢弃低精度点 acc=${loc.accuracy.toInt()}m")
            return
        }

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
        // 计数走内存增量，不再每点做一次 COUNT 全表扫（优化批）
        localCounter.incrementAndGet()
        syncCounter()
        // 不再「每入库一个点就单发一次 HTTP」：无线电每传一次都有 5~10 秒的
        // 高功率尾持，持续单发等于让射频全程不睡 —— 这是 GPS 之外的第二大耗电项。
        // 攒着交给 ticker 每 30 秒批量传一次（最多 BATCH=300 点，绰绰有余）。
    }

    private fun setMode(m: String) {
        if (mode == m) return
        mode = m
        moveStreak = 0
        stillStreak = 0
        requestUpdates(intervalOf(m))
        // setMode 由定位线程调用、ticker 在主线程，WakeLock 状态（wakeLock/lastWakeTimeout）
        // 统一在主线程访问，避免两个线程交叉改锁
        main.post { wakeForMode() }   // 移动→持锁；静止→放锁让系统能睡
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
                localCount = localCounter.addAndGet(-okIds.size).coerceAtLeast(0)
                pendingCount = localCount
                // 还有剩余就继续（一次最多 BATCH 条）
                if (okIds.size == BATCH) uploadNow()
            }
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

    /**
     * 用内存计数刷新界面显示值（高频路径：每个定位点、每次 UI 刷新）。
     * 不查库 —— 这就是省掉每秒/每点一次 COUNT 全表扫的地方。
     */
    private fun syncCounter() {
        localCount = localCounter.get().coerceAtLeast(0)
        pendingCount = localCount
    }

    /**
     * 真查一次 COUNT 校准内存计数（低频：启动时 + 每 30 秒）。
     *
     * 必须有：`TrackDb.deleteAll()`（规格十一"清除轨迹"指令）从 SyncApi 那条路走，
     * 不会经过这里的增减；进程被杀重启、并发时序也可能让内存值偏离真值。
     * 30 秒一次的兜底把"显示数字对不上"的窗口压到最多 30 秒，而成本从
     * 「每点一次 + 每秒一次」降到「每 30 秒一次」。
     */
    private fun recalibrateCount() {
        val n = db.count()
        localCounter.set(n)
        syncCounter()
    }

    /**
     * 定时（30 秒）：续 WakeLock + 批量补传 + 清理 + 校准计数 + 刷通知。
     *
     * 2026-10-11 优化批：
     *  - WakeLock 不再无条件续（见 wakeForMode 的按模式策略）；
     *  - cleanupOlderThan/recalibrateCount 是 SQLite 操作，挪进 io 线程
     *    （原来在主线程 Handler 里每 30 秒写一次盘）；
     *  - 每 30 秒真查一次 COUNT 校准内存计数（deleteAll 等旁路的兜底）。
     */
    private val ticker = object : Runnable {
        override fun run() {
            wakeForMode()            // 移动=续长锁；静止=不持锁让系统进 Doze（见 wakeForMode 注释）
            hasNet = netOk()
            if (hasNet) uploadNow()
            io.submit {
                db.cleanupOlderThan(System.currentTimeMillis() - KEEP_DAYS * 86400_000L)
                recalibrateCount()
            }
            updateNotification(false)
            main.postDelayed(this, UPLOAD_TICK_MS)
        }
    }

    /** 界面状态刷新（不必那么勤）。纯读内存计数，1 秒也无妨；改 5 秒进一步少唤醒 */
    private val sampler = object : Runnable {
        override fun run() {
            syncCounter()
            main.postDelayed(this, 5000L)
        }
    }

    // ============================== 通知 ==============================

    /** 轨迹标题：并进常驻通知后，它就是那条通知的标题（文案由常量推导） */
    private fun trackNotifTitle(): String =
        "轨迹记录中 · ${if (mode == "move") "移动" else "静止"}（${sampleLabel(mode)}）"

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
