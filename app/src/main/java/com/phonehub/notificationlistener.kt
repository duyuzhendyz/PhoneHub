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
         * 用 MediaController 的 transportControls 控制当前媒体会话。
         *
         * ⚠️ **为什么不用 AudioManager.dispatchMediaKeyEvent**（原来是那么做的）：
         * 它从 API 21 起就废弃了，而且多数 ROM 上要求调用方是系统或持有
         * MEDIA_CONTENT_CONTROL —— **实际是空操作**。旧代码把它包在 try 里、
         * 之后无条件打印"媒体键发送成功"，所以这个失效一直没暴露
         * （用户 2026-10-07 报「无法正常暂停」才发现）。
         *
         * MediaController 需要「通知使用权」，而本服务就是 NotificationListenerService，
         * 天然具备 —— 这也是唯一不需要系统签名的正规做法。
         *
         * @param action "play_pause" | "prev" | "next"
         * @return true = 已下发；false = 拿不到会话（调用方回退旧路径）
         */
        fun sendTransport(action: String): Boolean {
            val svc = instance ?: return false
            return try {
                val sessions = svc.activeSessionsForControl() ?: return false
                // 优先挑真的有曲名的会话（有些播放器会话元数据是空的）
                val c = sessions.firstOrNull {
                    !it.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank()
                } ?: sessions.firstOrNull() ?: return false
                // transportControls 在 Kotlin 里是非空类型（不需要 ?: 兜底，
                // 真拿不到会抛异常，被下面的 catch 接住）
                val tc = c.transportControls
                when (action) {
                    "play_pause" -> {
                        if (c.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING) {
                            tc.pause()
                        } else {
                            tc.play()
                        }
                    }
                    "prev" -> tc.skipToPrevious()
                    "next" -> tc.skipToNext()
                    else -> return false
                }
                LogUtil.accI("媒体键(transport): $action")
                true
            } catch (e: Exception) {
                LogUtil.accW("sendTransport($action) 失败: ${e.message}")
                false
            }
        }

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
        // 先拿好 MediaSessionManager：媒体键控制（sendTransport）可能在 startMediaWatch
        // 之前就被调用（比如电脑端在监听服务刚起来时点了暂停）
        mediaSessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE)
                as? android.media.session.MediaSessionManager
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

        // 顺便开始盯「正在播放」：控制面板的播放器组件要显示手机的曲目/封面。
        // 用 MediaSessionManager 的活跃会话（本服务是 NotificationListenerService，
        // 天然持有"通知使用权"，而这正是 getActiveSessions 需要的权限）。
        startMediaWatch()
    }

    override fun onListenerDisconnected() {
        stopMediaWatch()
        instance = null
        Log.i(TAG, "NotificationListener disconnected - 停止监听通知")
        super.onListenerDisconnected()
    }

    // ==================== 正在播放（控制面板播放器组件的数据源）====================
    //
    // 为什么要轮询：会话内容变了（换歌）会触发 onActiveSessionsChanged，
    // 但**播放/暂停**和进度不会 —— 只靠事件会让面板上的 ▶/⏸ 一直不动。
    // 所以事件 + 3 秒兜底轮询；上报前先比对 key，没变就不发（不产生流量）。

    private var mediaSessionManager: android.media.session.MediaSessionManager? = null
    private var mediaHandler: android.os.Handler? = null
    private var mediaPoll: Runnable? = null
    private var lastMediaKey: String = ""
    private var lastArtTrackKey: String = ""     // 上次已经把封面发出去的曲目

    /**
     * 本服务自己的 ComponentName。
     * ⚠️ `getActiveSessions` / `addOnActiveSessionsChangedListener` 都要求显式传
     * 「通知监听服务的组件名」，传 null 在部分 ROM 上拿不到会话（这正是 2026-10-07
     * 用户报「获取不到正在播放」时排查到的点之一）。
     */
    private fun selfComponent() =
        android.content.ComponentName(this, NotificationListener::class.java)

    /** 当前活跃媒体会话（拿不到就返回 null，调用方据此回退）。 */
    fun activeSessionsForControl(): List<android.media.session.MediaController>? = try {
        mediaSessionManager?.getActiveSessions(selfComponent())
    } catch (e: Exception) {
        LogUtil.accW("getActiveSessions 失败: ${e.message}")
        null
    }

    private fun startMediaWatch() {
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE)
                    as? android.media.session.MediaSessionManager ?: return
            mediaSessionManager = msm
            val h = android.os.Handler(android.os.Looper.getMainLooper())
            mediaHandler = h
            msm.addOnActiveSessionsChangedListener({ reportNowPlaying() }, selfComponent(), h)
            val poll = object : Runnable {
                override fun run() {
                    reportNowPlaying()
                    h.postDelayed(this, 3000)
                }
            }
            mediaPoll = poll
            h.postDelayed(poll, 1500)
            reportNowPlaying()
            LogUtil.accI("媒体会话监听已启动")
        } catch (e: Exception) {
            // 拿不到媒体会话（部分 ROM 限制）不算致命，面板显示"未在播放"即可
            LogUtil.accW("启动媒体会话监听失败: ${e.message}")
        }
    }

    private fun stopMediaWatch() {
        try {
            mediaPoll?.let { mediaHandler?.removeCallbacks(it) }
        } catch (_: Exception) {
        }
        mediaPoll = null
        mediaSessionManager = null
        mediaHandler = null
    }

    private fun reportNowPlaying() {
        try {
            val sessions = activeSessionsForControl() ?: return
            // 优先挑真的有曲名的会话（有些播放器会话元数据是空的）
            val s = sessions.firstOrNull {
                !it.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank()
            } ?: sessions.firstOrNull()
            val md = s?.metadata
            val title = md?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE).orEmpty()
            val artist = md?.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
            val album = md?.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
            val playing = s?.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING
            val art = md?.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: md?.getBitmap(android.media.MediaMetadata.METADATA_KEY_ART)

            // ⚠️ 去重键**不能带封面的 identityHashCode**：`getBitmap` 每次返回的是新对象，
            // identityHashCode 每次都变 → 去重完全失效 → 每 3 秒重传一次几十 KB 的封面，
            // 还和投屏抢同一条通道（2026-10-07 实测日志里就是每 3 秒一条）。
            // 用「曲目 + 播放态」做键就够了。
            val trackKey = "$title|$artist|$album"
            val key = "$trackKey|$playing"
            if (key == lastMediaKey) return
            lastMediaKey = key

            // 封面只在**换曲目**时发一次：同曲目的播放/暂停、进度变化都不重传。
            // 电脑端在 thumbnail 为空时会保留上一次的封面（见 control_panel.set_now_playing）。
            val sendArt = if (trackKey != lastArtTrackKey) {
                lastArtTrackKey = trackKey
                art
            } else {
                null
            }
            LogUtil.accI("上报正在播放: $title / $artist (playing=$playing, 封面=${sendArt != null})")
            ConnectionManager.reportNowPlaying(title, artist, album, playing, sendArt)
        } catch (e: Exception) {
            LogUtil.accW("读取媒体会话失败: ${e.message}")
        }
    }

    override fun onDestroy() {
        instance = null
        stopMediaWatch()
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
        Log.d(TAG, "通知移除: ${sbn?.packageName}")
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
            key = sbn.key
        )
        // 推送给电脑
        ConnectionManager.reportNotification(item)
        // 本地持久化（最近 7 天）
        persistNotification(item)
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
