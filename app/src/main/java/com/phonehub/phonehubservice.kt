package com.phonehub

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * 前台保活服务：
 * - 前台通知（CATEGORY_SERVICE，不可滑动移除）让系统优先保留
 * - START_STICKY 让系统内存紧张被杀后自动重启
 * - onTaskRemoved：用户清理所有后台时触发三路重启
 * - onDestroy：销毁时通过 AlarmManager + JobScheduler 双重重启
 */
class PhoneHubService : Service() {
    companion object {
        private const val TAG = "PhoneHubService"
        private const val CHANNEL_ID = "phonehub_foreground"
        private const val NOTIFICATION_ID = 1001
        private const val JOB_RESTART_ID = 7777
        // WakeLock 续期间隔：必须明显小于 acquire 时用的超时（10 分钟）。
        // 超时式锁会自己过期，没人续期的话服务静置 10 分钟后锁就没了 → CPU 深睡 → 后台掉线。
        private const val WAKE_RENEW_INTERVAL_MS = 5 * 60 * 1000L

        @Volatile
        var instance: PhoneHubService? = null
            private set

        fun start(context: Context) {
            try {
                val intent = Intent(context, PhoneHubService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.e(TAG, "start failed", e)
            }
        }

        fun scheduleRestart(context: Context, delayMs: Long = 5_000) {
            try {
                val intent = Intent(context, RestartServiceReceiver::class.java)
                val pi = PendingIntent.getBroadcast(
                    context, 9999, intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                am.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    android.os.SystemClock.elapsedRealtime() + delayMs, pi
                )
                Log.i(TAG, "AlarmManager: ${delayMs / 1000}s 后重启")
            } catch (e: Exception) {
                Log.e(TAG, "scheduleRestart failed", e)
            }
        }

        fun scheduleJobRestart(context: Context) {
            try {
                val jm = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? android.app.job.JobScheduler
                val comp = android.content.ComponentName(context, RestartJobService::class.java)
                val job = android.app.job.JobInfo.Builder(JOB_RESTART_ID, comp)
                    .setMinimumLatency(5000)
                    .setOverrideDeadline(15000)
                    .setRequiredNetworkType(android.app.job.JobInfo.NETWORK_TYPE_ANY)
                    .build()
                jm?.schedule(job)
                Log.i(TAG, "JobScheduler: 5-15s 后重启")
            } catch (e: Exception) {
                Log.e(TAG, "scheduleJobRestart failed", e)
            }
        }
    }

    /**
     * 通知构建辅助类：负责创建通知渠道和构建前台通知
     */
    private object NotificationHelper {
        // 与 SharedNotificationHelper.PERSIST_NOTIFICATION_ID 保持一致：
        // 轨迹记录（TrackService）也往同一条通知里写，两条合并成一条。
        const val NOTIFICATION_ID = SharedNotificationHelper.PERSIST_NOTIFICATION_ID

        fun createChannel(mgr: NotificationManager) {
            SharedNotificationHelper.ensurePersistChannel(mgr)
        }

        fun buildNotification(context: Context): Notification {
            // 前台服务通知无法删除；文案由 SharedNotificationHelper 统一合成
            // （没记轨迹时是保活文案，记轨迹时会把轨迹状态并进来）
            return SharedNotificationHelper.buildPersist(context)
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    // WakeLock 定期续期器。
    // 背景：保活锁是 acquire(10 分钟) 的超时锁，靠 onStartCommand 补锁是不够的 ——
    // 没有人再次 startService 时它永远不触发，服务静置 10 分钟后锁过期，CPU 可深睡，
    // 于是"退后台过一会儿就断/收不到推送"。这里每 5 分钟续一次，锁始终有效。
    // （持锁期间 CPU 不休眠，Handler 能准时触发，所以续期是可靠的。）
    private val renewHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val renewRunnable = object : Runnable {
        override fun run() {
            try {
                if (wakeLock?.isHeld != true) acquireWakeLock()
            } catch (e: Exception) {
                Log.e(TAG, "续期 WakeLock 失败", e)
            }
            renewHandler.postDelayed(this, WAKE_RENEW_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val mgr = getSystemService(NotificationManager::class.java)
        NotificationHelper.createChannel(mgr)
        startForeground(NotificationHelper.NOTIFICATION_ID, NotificationHelper.buildNotification(this))
        acquireWakeLock()
        // 启动定期续期（见 renewRunnable 注释：超时锁必须续，否则后台会掉线）
        renewHandler.removeCallbacks(renewRunnable)
        renewHandler.postDelayed(renewRunnable, WAKE_RENEW_INTERVAL_MS)
        registerScreenReceiver()
        // 「正在播放」的采集挂在这里（前台服务，可靠常驻）—— 原来挂在通知监听服务上，
        // 那个服务掉线后采集就再也不起来了（2026-10-07 改）
        MediaWatcher.start(this)
        Log.i(TAG, "PhoneHubService created")
    }

    // ==================== 亮/灭屏上报 ====================
    // 挂在保活服务上而不是 Activity 上：Activity 销毁后仍要能上报，
    // 电脑端「手机屏幕」窗口的标题靠它显示"正常/锁屏"。
    // SCREEN_ON/SCREEN_OFF 只能动态注册（清单注册收不到），所以只能这样挂。

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> ConnectionManager.sendPhoneScreenState(true)
                Intent.ACTION_SCREEN_ON -> ConnectionManager.sendPhoneScreenState(false)
                Intent.ACTION_USER_PRESENT -> ConnectionManager.sendPhoneScreenState(false)
            }
        }
    }

    private fun registerScreenReceiver() {
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(screenReceiver, filter)
            }
            // 注册完立刻补报一次当前状态，免得电脑端要等下一次亮灭屏才知道
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            ConnectionManager.sendPhoneScreenState(!pm.isInteractive)
        } catch (e: Exception) {
            Log.e(TAG, "registerScreenReceiver failed", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 服务被重启时重新获取（超时已释放）的 WakeLock，保证后台连接可用
        if (wakeLock?.isHeld != true) {
            acquireWakeLock()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.w(TAG, "onTaskRemoved: 用户清理后台，三路重启")
        // 三路并行重启，确保至少一路成功
        scheduleRestart(this, 3_000)    // AlarmManager: 3秒后
        scheduleJobRestart(this)          // JobScheduler: 5-15秒
        start(this)                       // 直接拉起
        // 二次兜底
        scheduleRestart(this, 20_000)
    }

    override fun onDestroy() {
        super.onDestroy()
        renewHandler.removeCallbacks(renewRunnable)
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
        MediaWatcher.stop()
        releaseWakeLock()
        instance = null
        Log.w(TAG, "PhoneHubService destroyed，尝试重启")
        scheduleRestart(this, 3_000)
        scheduleJobRestart(this)
    }

    // ==================== WakeLock ====================

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneHub:KeepAlive")
            wakeLock?.setReferenceCounted(false)
            // 带超时获取：10 分钟后自动释放，避免无限期持有导致 CPU 永久无法深睡；
            // 活跃传输/投屏的持续保活由各功能在需要时单独持锁
            wakeLock?.acquire(10 * 60 * 1000L)
        } catch (e: Exception) {
            Log.e(TAG, "Acquire wakelock failed", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {}
        wakeLock = null
    }
}
