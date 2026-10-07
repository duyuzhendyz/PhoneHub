package com.phonehub

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper

/**
 * 手机「正在播放」的采集 + 媒体键控制。
 *
 * ## 为什么单独抽出来、且挂在 PhoneHubService 上（2026-10-07 重做）
 * 这套逻辑原来写在 `NotificationListener` 的 `onListenerConnected()` 里，有两个硬伤：
 *
 * 1. **宿主不可靠**：通知监听服务不保证常驻。实测重装 APK / 系统回收之后
 *    采集就再也没起来 —— 日志里 `媒体会话监听已启动` 只有一次，之后"正在播放"永久失效。
 *    PhoneHubService 是**前台服务**（还带 AlarmManager + JobScheduler 双保活），才是靠谱的宿主。
 * 2. **轮询循环一旦抛异常就永久死掉**：原来是
 *    `reportNowPlaying(); handler.postDelayed(this, 3000)` ——
 *    前半句抛异常，后半句就执行不到，循环再也不会被投递（实测"跑 90 秒后就不再上报"）。
 *    这里改成**先投递下一次、再干活**。
 *
 * ## 权限
 * `getActiveSessions` 要求 App 具备「通知使用权」。这是**按 App 授权**的
 * （`Settings.Secure.enabled_notification_listeners`），**不要求通知监听服务此刻处于绑定状态** ——
 * 所以从 App 的任意组件调用都有效，只要 ComponentName 指向我们那个已启用的
 * `NotificationListener` 即可。
 */
object MediaWatcher {
    private const val TAG = "MEDIA"
    private const val INTERVAL_MS = 3000L

    private var handler: Handler? = null
    private var poll: Runnable? = null
    private var msm: MediaSessionManager? = null
    private var appCtx: Context? = null

    private var lastKey: String = ""
    private var lastArtTrackKey: String = ""

    /** 在 PhoneHubService.onCreate 里调。重复调用无副作用。 */
    fun start(ctx: Context) {
        if (poll != null) return
        appCtx = ctx.applicationContext
        msm = appCtx?.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        if (msm == null) {
            LogUtil.w(TAG, "拿不到 MediaSessionManager，正在播放不可用")
            return
        }
        val h = Handler(Looper.getMainLooper())
        handler = h
        val r = object : Runnable {
            override fun run() {
                // ⚠️ 顺序很重要：**先投递下一次**，再干活。
                // 反过来写的话，reportNowPlaying() 一旦抛异常，postDelayed 就执行不到，
                // 轮询会被永久掐死 —— 这正是上一版"跑 90 秒后再也不上报"的原因。
                h.postDelayed(this, INTERVAL_MS)
                try {
                    reportNowPlaying(false)
                } catch (e: Throwable) {
                    LogUtil.w(TAG, "正在播放轮询异常: ${e.message}")
                }
            }
        }
        poll = r
        h.postDelayed(r, 1500)
        LogUtil.i(TAG, "正在播放采集已启动（宿主 PhoneHubService）")
    }

    /** 在 PhoneHubService.onDestroy 里调。 */
    fun stop() {
        try {
            poll?.let { handler?.removeCallbacks(it) }
        } catch (_: Exception) {
        }
        poll = null
        handler = null
        LogUtil.i(TAG, "正在播放采集已停止")
    }

    /** 当前活跃媒体会话（拿不到返回 null，调用方据此回退）。 */
    private fun sessions(): List<MediaController>? {
        val m = msm ?: return null
        val c = appCtx ?: return null
        return try {
            // 必须显式传「通知监听服务的组件名」，传 null 在部分 ROM 上拿不到会话
            m.getActiveSessions(ComponentName(c, NotificationListener::class.java))
        } catch (e: Exception) {
            LogUtil.w(TAG, "getActiveSessions 失败: ${e.message}")
            null
        }
    }

    /**
     * 立刻上报一次。
     * @param force true = 忽略去重（电脑端点开面板时主动要一次）
     */
    fun reportNow(force: Boolean = true) {
        try {
            reportNowPlaying(force)
        } catch (e: Throwable) {
            LogUtil.w(TAG, "reportNow 异常: ${e.message}")
        }
    }

    private fun reportNowPlaying(force: Boolean) {
        val list = sessions() ?: return
        // 优先挑真的有曲名的会话（有些播放器会话元数据是空的）
        val s = list.firstOrNull {
            !it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank()
        } ?: list.firstOrNull()
        val md = s?.metadata
        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
        val album = md?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val playing = s?.playbackState?.state == PlaybackState.STATE_PLAYING

        // ⚠️ 去重键**不能带封面的 identityHashCode**：getBitmap() 每次返回新对象，
        // 哈希每次都变 → 去重失效 → 每 3 秒重传几十 KB 封面，还和投屏抢同一条通道。
        val trackKey = "$title|$artist|$album"
        val key = "$trackKey|$playing"
        if (!force && key == lastKey) return
        lastKey = key

        // 封面只在**换曲目**（或强制）时发：同曲目的播放/暂停/进度变化都不重传。
        // 电脑端在 thumbnail 为空时会保留上一张封面。
        val art = md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
        val sendArt = if (force || trackKey != lastArtTrackKey) {
            lastArtTrackKey = trackKey
            art
        } else {
            null
        }
        // ⚠️ 这条日志要**打art 的原始尺寸**，不只是非空 —— 不同播放器给的封面规格
        // 差一个数量级：PowerAMP 给的是文件内嵌原图（几百~上千 px），
        // 而有些流媒体播放器给的是 64px 缩略图。只有看到数字才能区分
        // 「我们压缩过头」还是「源头就这么小」，别再靠猜。
        val artDesc = when {
            art == null -> "无"
            else -> "${art.width}x${art.height} ${art.byteCount / 1024}KB"
        }
        LogUtil.i(TAG, "上报正在播放: $title / $artist (playing=$playing, art=$artDesc, 上报=${sendArt != null}${if (force) ", 强制" else ""})")
        ConnectionManager.reportNowPlaying(title, artist, album, playing, sendArt)
    }

    /**
     * 媒体键：走 `MediaController.transportControls`。
     *
     * 注意：旧路径（`AudioManager.dispatchMediaKeyEvent`）在这台 ROM 上**其实能用**
     * （2026-10-07 实测：用户"能操控"就是靠它），所以这里返回 false 时
     * 调用方回退旧路径是安全的。
     *
     * @param action "play_pause" | "prev" | "next"
     */
    fun sendTransport(action: String): Boolean {
        val list = sessions()
        if (list.isNullOrEmpty()) {
            LogUtil.w(TAG, "sendTransport($action): 拿不到媒体会话 → 回退旧路径")
            return false
        }
        val c = list.firstOrNull {
            !it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank()
        } ?: list.first()
        return try {
            val tc = c.transportControls
            when (action) {
                "play_pause" -> {
                    if (c.playbackState?.state == PlaybackState.STATE_PLAYING) tc.pause() else tc.play()
                }
                "prev" -> tc.skipToPrevious()
                "next" -> tc.skipToNext()
                else -> return false
            }
            LogUtil.i(TAG, "媒体键(transport): $action")
            true
        } catch (e: Exception) {
            LogUtil.w(TAG, "sendTransport($action) 失败: ${e.message}")
            false
        }
    }
}
