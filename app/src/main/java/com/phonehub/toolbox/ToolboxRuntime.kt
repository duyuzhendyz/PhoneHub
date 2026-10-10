package com.phonehub.toolbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * 工具箱应用发通知 / 起前台服务用的小工具。
 *
 * 通知渠道用「一个应用一个渠道」，这样用户可以在系统设置里单独关掉某个应用的通知。
 */
object ToolboxNotifications {

    fun channelId(appId: String): String = "toolbox_$appId"

    fun ensureChannel(ctx: Context, app: ToolboxApp) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val id = channelId(app.id)
        if (nm.getNotificationChannel(id) != null) return
        nm.createNotificationChannel(
            NotificationChannel(id, app.name, NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "工具箱应用「${app.name}」的通知"
            }
        )
    }

    fun build(ctx: Context, app: ToolboxApp, title: String, text: String): Notification {
        ensureChannel(ctx, app)
        return NotificationCompat.Builder(ctx, channelId(app.id))
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
    }

    /** 应用调 `DyuzNative.notification({title,text})` 时用；通知 id 按应用 id 取，避免互相覆盖。 */
    fun notify(ctx: Context, app: ToolboxApp, title: String, text: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatching { nm.notify(app.id.hashCode(), build(ctx, app, title, text)) }
    }
}

/**
 * 应用调 `DyuzNative.foregroundService.start()` 时的前台服务。
 *
 * 单个服务承载所有应用：用 intent 里的 appId 区分，通知内容由调用方给。
 * `foregroundServiceType=dataSync`（已在 AndroidManifest.xml 注册）。
 */
class ToolboxForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val appId = intent?.getStringExtra(EXTRA_APP_ID).orEmpty()
        val type = intent?.getStringExtra(EXTRA_TYPE).orEmpty()
        val name = intent?.getStringExtra(EXTRA_APP_NAME).orEmpty().ifBlank { appId }
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { name }
        val text = intent?.getStringExtra(EXTRA_TEXT).orEmpty()

        val app = ToolboxDb(this).getApp(appId)
        val notification = if (app != null) {
            ToolboxNotifications.build(this, app, title, text)
        } else {
            ToolboxNotifications.build(
                this,
                ToolboxApp(
                    id = appId.ifBlank { "unknown" }, name = name, version = "", author = "",
                    description = "", iconPath = "", entry = "", settings = "",
                    installPath = "", installedAt = 0L, lastUsedAt = 0L, enabled = true,
                    manifestJson = "", capabilities = emptyList()
                ),
                title, text
            )
        }
        // ⚠️ 必须**显式指定类型**：清单里声明了 `dataSync|mediaProjection`，
        // 两参数的 startForeground 会把两种类型都算上 —— Android 14+ 下没有屏幕录制授权
        // 就带 mediaProjection 类型启动，会直接抛 SecurityException。
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val t = if (type == TYPE_MEDIA_PROJECTION) {
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                } else {
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                }
                startForeground(appId.hashCode(), notification, t)
            } else {
                startForeground(appId.hashCode(), notification)
            }
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val EXTRA_APP_ID = "appId"
        private const val EXTRA_APP_NAME = "appName"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_TYPE = "type"

        private const val TYPE_DATA_SYNC = "dataSync"
        private const val TYPE_MEDIA_PROJECTION = "mediaProjection"

        /** 应用调 `DyuzNative.foregroundService.start()` 时用。 */
        fun start(ctx: Context, app: ToolboxApp, title: String, text: String) =
            launch(ctx, app, title, text, TYPE_DATA_SYNC)

        /** 屏幕录制前必须先把这种类型的前台服务拉起来（Android 14+ 硬要求）。 */
        fun startProjection(ctx: Context, app: ToolboxApp, text: String) =
            launch(ctx, app, app.name, text, TYPE_MEDIA_PROJECTION)

        private fun launch(
            ctx: Context, app: ToolboxApp, title: String, text: String, type: String
        ) {
            val intent = Intent(ctx, ToolboxForegroundService::class.java).apply {
                putExtra(EXTRA_APP_ID, app.id)
                putExtra(EXTRA_APP_NAME, app.name)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_TEXT, text)
                putExtra(EXTRA_TYPE, type)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            }
        }
    }
}
