package com.phonehub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.text.TextUtils
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.*

/**
 * 通知监听服务（功能 10）
 *
 * - 监听所有应用通知
 * - 推送到电脑（通过 ConnectionManager.reportNotification）
 * - 黑名单过滤：可配置不转发指定应用通知
 *
 * 黑名单配置存于 SharedPreferences "phonehub_prefs" 的 "notification_blacklist"（Set<String>），
 * 为空表示全部转发。
 */
class NotificationListener : NotificationListenerService() {
    private val notificationScope = CoroutineScope(Dispatchers.Main + Job())
    private var lastNotifications = mutableMapOf<String, Long>()

    companion object {
        /** 通知缩略图最长边（像素）。面板上只显示 32px，96 足够清晰。 */
        private const val NOTIF_THUMB_MAX_PX = 96
        /** 通知缩略图 JPEG 质量。缩略图看不清细节，75 足够。 */
        private const val NOTIF_THUMB_QUALITY = 75
        private const val TAG = "PHNotificationListener"

        private const val PREF_NAME = "phonehub_prefs"
        // 存储内容实际为"通知黑名单"（被屏蔽的应用包名集合）
        private const val KEY_WHITELIST = "notification_blacklist"

        @Volatile
        var instance: NotificationListener? = null
            private set

        // 黑名单内存缓存：避免每收一条通知就重读 SharedPreferences（减少主线程 IO）
        @Volatile
        private var cachedBlacklist: Set<String>? = null


        /**
         * 请求当前系统通知黑名单（仅查询，便于 UI 显示）。
         * 首次从 SP 读取后缓存到内存，后续直接复用。
         */
        fun getBlacklist(ctx: Context): Set<String> {
            val c = cachedBlacklist
            if (c != null) return c
            val loaded = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getStringSet(KEY_WHITELIST, emptySet()) ?: emptySet()
            cachedBlacklist = loaded
            return loaded
        }

        fun refreshBlacklistCache(ctx: Context) {
            cachedBlacklist = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getStringSet(KEY_WHITELIST, emptySet()) ?: emptySet()
        }

        fun setBlacklist(ctx: Context, pkgs: Set<String>) {
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit().putStringSet(KEY_WHITELIST, pkgs).apply()
            cachedBlacklist = pkgs
        }

        /**
         * Android 14+ 已移除隐藏 API setNotificationListenerAccessGranted 的反射访问。
         * 此方法现在仅引导用户手动到设置页开启通知访问权限。
         * 返回值：true = 已跳转设置页，false = 跳转失败
         */
        fun toggleNotificationAccess(ctx: Context): Boolean {
            return try {
                val intent = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                Log.i(TAG, "已引导用户到通知监听设置页")
                true
            } catch (e: Exception) {
                Log.e(TAG, "跳转通知监听设置页失败", e)
                false
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        refreshBlacklistCache(this)
        Log.i(TAG, "NotificationListener onCreate")
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        Log.i(TAG, "NotificationListener connected - 开始监听通知")
        // 初始上报一次当前所有活动通知（作为基线）
        // （去重由 processAndReport 里的 lastNotifications 负责：基线 + 随后的
        //   onNotificationPosted 在 1 秒内对同一通知只会上报一次，不会重复推给电脑）
        try {
            val active = getActiveNotifications()
            Log.i(TAG, "当前活动通知数量: ${active?.size ?: 0}")
            if (active != null && active.isNotEmpty()) {
                for (sbn in active) {
                    processAndReport(sbn)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "onListenerConnected getActiveNotifications failed", e)
        }
        // 不启动周期轮询：onNotificationPosted 事件驱动已足够，
        // 轮询会让所有活动通知每秒重复上报（HTTP + 本地落盘），是流量/电量/磁盘放大器

        // 注：「正在播放」的采集已移到 MediaWatcher，挂在 PhoneHubService（前台常驻）上。
        // 原来挂在这里，但通知监听服务掉线后采集就再也起不来了（2026-10-07 改）。
    }

    override fun onListenerDisconnected() {
        instance = null
        Log.i(TAG, "NotificationListener disconnected - 停止监听通知")
        super.onListenerDisconnected()
    }


    override fun onDestroy() {
        instance = null
        // 取消协程作用域，防止服务销毁后轮询/上报协程继续存活
        try {
            notificationScope.cancel()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        processAndReport(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        val pkg = sbn?.packageName
        if (pkg == null || pkg == "com.phonehub") return
        if (!isNotBlacklisted(pkg)) return
        Log.d(TAG, "通知移除: $pkg -> 通知电脑端删除对应卡片")
        // ⚠️ 2026-10-07 之前这里只有一句日志，电脑端永远收不到"删除"通知 ——
        // 表现为「用户在手机上把通知划掉了，控制面板里那张卡片还在」。
        // key 必须和上报时用的同一个（sbn.key），电脑端靠它对号入座。
        ConnectionManager.reportNotificationRemoved(
            sbn.key, pkg, sbn.id, sbn.tag?.toString() ?: ""
        )
    }

    /**
     * 提取并上报通知内容（兼容不同 ROM 的 extras key）
     */
    private fun processAndReport(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        // 过滤掉自己
        if (pkg == "com.phonehub") return
        // 黑名单内的应用通知不转发
        if (!isNotBlacklisted(pkg)) return

        val n = sbn.notification ?: return

        // 通知缩略图（2026-10-07 新增）：以前**完全没取**，所以电脑端面板里
        // 每条通知都是纯文字、没有小图。取largeIcon（应用图标/图片消息的缩略图），
        // 压到小尺寸再 base64 上行 —— 一条通知的图标几十 KB，必须压。
        val thumbB64 = extractThumbnail(n)

        // 去重：基线上报与事件驱动双路都会触达同一通知，1 秒内同一 key 只上报一次，
        // 防止 onListenerConnected 基线 + 紧接着的 onNotificationPosted 把同一通知推给电脑两次
        val now = System.currentTimeMillis()
        val prev = lastNotifications[sbn.key]
        if (prev != null && now - prev < 1000) return
        lastNotifications[sbn.key] = now
        if (lastNotifications.size > 256) {
            // 防止集合无限增长：只保留最近 128 条
            val recentKeys = lastNotifications.entries
                .sortedByDescending { it.value }
                .take(128)
                .map { it.key }
            lastNotifications.keys.retainAll(recentKeys::contains)
        }

        val extras = n.extras
        var title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        var text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""

        // 兼容不同 ROM 的文本字段
        if (text.isEmpty()) {
            text = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: ""
        }
        if (text.isEmpty()) {
            text = extras?.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)?.toString() ?: ""
        }
        if (text.isEmpty()) {
            val lines = extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            if (lines != null && lines.isNotEmpty()) {
                text = lines.joinToString("\n")
            }
        }
        if (title.isEmpty() && text.isEmpty()) return

        // 打印详细日志便于调试
        Log.d(TAG, "收到通知 [$pkg] title=$title text=$text")

        // save.md 功能10：提取通知的所有功能按钮（RemoteAction / Notification.Action）
        // 顺带识别"快捷回复"类动作（带 RemoteInput），供电脑端输入文本后回填发送。
        val actions = mutableListOf<ConnectionManager.NotificationAction>()
        try {
            // Android 4.0+ Notification.Action
            n.actions?.let { arr ->
                for (a in arr) {
                    val actTitle = a.title?.toString() ?: continue
                    var allowReply = false
                    var replyHint = ""
                    var remoteInputs: Array<android.app.RemoteInput>? = null
                    try {
                        // 通知监听服务有权限读取别的应用通知里的 RemoteInput；
                        // 个别 ROM 上可能拿不到，拿不到就当普通动作处理（不影响点击）。
                        val ris = a.remoteInputs
                        if (ris != null && ris.isNotEmpty()) {
                            allowReply = ris.any { it.allowFreeFormInput }
                            replyHint = ris.firstOrNull { !it.label.isNullOrEmpty() }
                                ?.label?.toString() ?: ""
                            remoteInputs = ris
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "读取 RemoteInput 失败: ${e.message}")
                    }
                    actions.add(ConnectionManager.NotificationAction(
                        title = actTitle,
                        actionIntent = a.actionIntent,
                        pkg = pkg,
                        tag = sbn.tag?.toString() ?: "",
                        id = sbn.id,
                        allowReply = allowReply,
                        replyHint = replyHint,
                        remoteInputs = remoteInputs
                    ))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "extract actions failed", e)
        }

        val item = ConnectionManager.NotificationItem(
            packageName = pkg,
            title = title,
            text = text,
            timestamp = System.currentTimeMillis(),
            actions = actions,
            sbnId = sbn.id,
            sbnTag = sbn.tag?.toString() ?: "",
            key = sbn.key,
            thumbnail = thumbB64
        )
        // 推送给电脑
        ConnectionManager.reportNotification(item)
        // 本地持久化（最近 7 天）
        persistNotification(item)
    }

    /**
     * 取通知缩略图并压成 base64（2026-10-07 新增）。
     *
     * 数据源：`Notification.extras` 里的 `EXTRA_BIG_TEXT`/自定义图片，或
     * `notification.largeIcon`（应用给的图标，很多社交应用会放聊天头像）。
     *
     * 为什么必须压：`largeIcon` 是应用给的原图，一张能几百 KB；
     * 而面板上就显示 32px，压到 96px 长边 + JPEG75 只有几 KB。
     *
     * @return base64 字符串；取不到/失败返回 ""（不是错误，上游会当"没图"）
     */
    private fun extractThumbnail(n: Notification): String {
        try {
            // 优先 largeIcon（应用指定的图标，最贴近"这条通知的标识"）
            val bmp = try { n.largeIcon } catch (_: Throwable) { null }
                ?: run {
                    // 有些应用把图片放在 extras 里（大图消息/图片消息）
                    val ex = n.extras
                    val parcelable = ex?.get("android.template.bigPicture")
                        ?: ex?.get(Notification.EXTRA_PICTURE)
                    (parcelable as? android.graphics.Bitmap)
                }
            if (bmp == null || bmp.width <= 0 || bmp.height <= 0) return ""
            if (bmp.width > NOTIF_THUMB_MAX_PX || bmp.height > NOTIF_THUMB_MAX_PX) {
                val scale = NOTIF_THUMB_MAX_PX.toDouble() /
                    maxOf(bmp.width, bmp.height)
                val scaled = android.graphics.Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true
                )
                val bos = java.io.ByteArrayOutputStream()
                scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, NOTIF_THUMB_QUALITY, bos)
                return android.util.Base64.encodeToString(
                    bos.toByteArray(), android.util.Base64.NO_WRAP)
            }
            // 本来就够小：直接压一遍统一格式（原图可能是 PNG，白白大）
            val bos = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, NOTIF_THUMB_QUALITY, bos)
            return android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w(TAG, "取通知缩略图失败: ${e.message}")
            return ""
        }
    }

    private fun isNotBlacklisted(pkg: String): Boolean {
        val set = getBlacklist(applicationContext)
        // 黑名单为空表示全部允许
        return set.isEmpty() || !set.contains(pkg)
    }

    /**
     * 上报当前所有活动通知（功能10：电脑端请求获取所有当前通知）
     */
    fun reportAllActiveNotifications() {
        try {
            val active = getActiveNotifications() ?: return
            Log.i(TAG, "上报当前所有活动通知: ${active.size} 条")
            for (sbn in active) {
                processAndReport(sbn)
            }
        } catch (e: Exception) {
            Log.e(TAG, "reportAllActiveNotifications failed", e)
        }
    }

    /**
     * 打开指定通知（2026-10-07 新增：电脑端单击通知卡片）。
     *
     * 语义对齐手机上下拉点通知：**优先走通知自己的 contentIntent**（跳到它
     * 指向的页面，比如某个聊天窗口）；通知已失效/没有 intent 时退回「打开应用」。
     *
     * @param key StatusBarNotification.key；传空则只按 pkg 打开应用
     */
    fun openNotification(pkg: String, key: String) {
        val ctx = applicationContext ?: return
        if (pkg.isEmpty()) return
        var handled = false
        if (key.isNotEmpty()) {
            try {
                val active = getActiveNotifications()
                val hit = active?.firstOrNull { it.key == key }
                val contentIntent = hit?.notification?.contentIntent
                if (contentIntent != null) {
                    contentIntent.send()
                    handled = true
                    Log.i(TAG, "已展开通知: $pkg")
                }
            } catch (e: Exception) {
                Log.w(TAG, "展开通知失败，回退打开应用: ${e.message}")
            }
        }
        if (!handled) {
            // 回退：打开应用（和 notification_action 的回退逻辑一致）
            try {
                val li = ctx.packageManager.getLaunchIntentForPackage(pkg)
                if (li != null) {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(li)
                    Log.i(TAG, "已打开应用: $pkg")
                }
            } catch (e: Exception) {
                Log.w(TAG, "打开应用失败: $pkg ${e.message}")
            }
        }
    }

    /**
     * 取消指定通知（功能10：电脑端删除手机通知）
     */
    fun cancelNotificationByKey(key: String) {
        try {
            cancelNotification(key)
        } catch (e: Exception) {
            // 回退到 tag+id 方式
            try {
                val parts = key.split("|")
                if (parts.size >= 3) {
                    val pkg = parts[0]
                    val tag = parts[1]
                    val id = parts[2].toIntOrNull() ?: return
                    @Suppress("DEPRECATION")
                    cancelNotification(pkg, tag, id)
                }
            } catch (e2: Exception) {
                Log.e(TAG, "cancelNotification failed", e2)
            }
        }
    }

    /**
     * 通知本地持久化（7 天保留）。当手机无网络或离线时仍可后续补传。
     * 文件 IO 丢到 IO 线程，避免在 onNotificationPosted 主线程回调里做磁盘写入。
     */
    private fun persistNotification(item: ConnectionManager.NotificationItem) {
        if (!notificationScope.isActive) return
        notificationScope.launch(Dispatchers.IO) {
            try {
                val dir = File(getExternalFilesDir(null), "NotificationCache")
                if (!dir.exists()) dir.mkdirs()
                // 过期文件清理改为每日一次（对比上次清理日期），避免每收一条通知就全目录 listFiles 遍历
                try {
                    val today = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date())
                    val pref = getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    if (pref.getString("notif_cleanup_day", "") != today) {
                        val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
                        dir.listFiles()?.forEach { f ->
                            if (f.lastModified() < cutoff) f.delete()
                        }
                        pref.edit().putString("notif_cleanup_day", today).apply()
                    }
                } catch (_: Exception) {
                }
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.getDefault())
                    .format(Date(item.timestamp))
                val file = File(dir, "${ts}_${item.packageName.replace('.', '_')}.json")
                val json = JSONObject().apply {
                    put("package", item.packageName)
                    put("title", item.title)
                    put("text", item.text)
                    put("timestamp", item.timestamp)
                }
                FileOutputStream(file).use { it.write(json.toString().toByteArray()) }
            } catch (e: Exception) {
                Log.e(TAG, "persistNotification failed", e)
            }
        }
    }
}
