package com.phonehub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * 共享通知构建器：供 PhoneHubService 和 ScreenCaptureService 共用
 */
object SharedNotificationHelper {
    // 直接引用同包 Activity 类（避免 Class.forName 字符串在开启混淆后崩溃）
    private const val MAIN_ACTIVITY_CLASS = "com.phonehub.MainActivity"

    /**
     * 创建通知渠道
     */
    fun createChannel(mgr: NotificationManager, channelId: String, name: String, description: String, importance: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, name, importance).apply {
                this.description = description
                setShowBadge(false)
            }
            mgr.createNotificationChannel(channel)
        }
    }

    /**
     * 构建基础通知（点击打开 MainActivity）
     * @param title 通知标题，可传空字符串以隐藏通知文字（前台服务通知不能删除，只能隐藏文案）
     * @param withContentIntent 是否绑定点击打开 MainActivity；保活通知可设 false 进一步减重量
     */
    fun buildNotification(context: Context, channelId: String, text: String, priority: Int,
                          title: String = "PhoneHub", withContentIntent: Boolean = true): Notification {
        val builder = androidx.core.app.NotificationCompat.Builder(context, channelId)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(priority)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_SERVICE)
        if (withContentIntent) {
            val mainIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                context, 0, mainIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.setContentIntent(pi)
        }
        return builder.build()
    }

    // ==================== 全 app 唯一的「常驻通知」 ====================
    //
    // 保活（PhoneHubService）和轨迹记录（TrackService）**共用这一条**通知：
    // 两个前台服务各自 startForeground 时必须用同一个 ID，系统里才只有一条通知，
    // 否则用户会看到"保活"和"轨迹记录中"两条并排（之前就是这样）。
    const val PERSIST_CHANNEL_ID = "phonehub_foreground"
    const val PERSIST_NOTIFICATION_ID = 1001
    private const val PERSIST_CHANNEL_NAME = "PhoneHub 保活"
    private const val PERSIST_CHANNEL_DESC = "保持 PhoneHub 与电脑持续连接"

    /** 轨迹记录状态；为空表示当前没有在记轨迹（常驻通知显示纯保活文案） */
    @Volatile private var trackTitle: String? = null
    @Volatile private var trackText: String? = null

    /** 创建常驻通知渠道（两个服务都会调，重复调用无害） */
    fun ensurePersistChannel(mgr: NotificationManager) {
        createChannel(
            mgr, PERSIST_CHANNEL_ID, PERSIST_CHANNEL_NAME, PERSIST_CHANNEL_DESC,
            NotificationManager.IMPORTANCE_MIN      // 静默：不打断，仅保留必要的前台通知
        )
    }

    /**
     * 更新轨迹记录状态并刷新常驻通知。
     *
     * @param title 轨迹标题（如"轨迹记录中 · 移动（3 秒/点）"）；传 null 表示已停止记录
     * @param forcePost false 时只记状态不刷新通知（给"紧接着就要 startForeground"的场景用，避免多发一次）
     */
    fun setTracking(context: Context, title: String?, text: String?, forcePost: Boolean = true) {
        trackTitle = title
        trackText = text
        if (forcePost) postPersist(context)
    }

    /** 把常驻通知重新发一遍（改了文案必须调，否则界面上还是旧内容） */
    fun postPersist(context: Context) {
        try {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            ensurePersistChannel(mgr)
            mgr.notify(PERSIST_NOTIFICATION_ID, buildPersist(context))
        } catch (_: Exception) {
        }
    }

    /**
     * 构建合并后的常驻通知：
     *  · 没在记轨迹 → 纯保活文案；
     *  · 在记轨迹   → 标题变成轨迹状态，正文保留"保持与电脑的连接"再拼上进度。
     */
    fun buildPersist(context: Context): Notification {
        val tTitle = trackTitle
        val tText = trackText
        if (tTitle == null || tTitle.isBlank()) {
            // 没在记轨迹：纯保活文案
            return buildNotification(
                context, PERSIST_CHANNEL_ID,
                "保持与电脑的连接 · 投屏 / 文件 / 远程控制随时可用",
                androidx.core.app.NotificationCompat.PRIORITY_MIN,
                "PhoneHub 后台运行中"
            )
        }
        // 在记轨迹：标题用轨迹状态，正文保留"保持与电脑的连接"再拼进度
        return buildNotification(
            context, PERSIST_CHANNEL_ID,
            if (tText.isNullOrBlank()) "保持与电脑的连接" else "保持与电脑的连接 · $tText",
            androidx.core.app.NotificationCompat.PRIORITY_MIN,
            tTitle
        )
    }
}
