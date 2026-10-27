package com.phonehub


import com.phonehub.ConnectionManager.PcStatus
import com.phonehub.ConnectionManager.MirrorCommand
import com.phonehub.ConnectionManager.CameraPushCommand
import com.phonehub.ConnectionManager.PcCameraPushCommand
import com.phonehub.ConnectionManager.AudioControlCommand
import com.phonehub.ConnectionManager.RemoteCmd
import com.phonehub.ConnectionManager.CompletedTransfer
import com.phonehub.ConnectionManager.PendingSendInfo
import com.phonehub.ConnectionManager.ResumeInfo
import com.phonehub.ConnectionManager.FileReceiveState
import com.phonehub.ConnectionManager.TransferProgress
import com.phonehub.ConnectionManager.NotificationItem
import com.phonehub.ConnectionManager.NotificationAction
import com.phonehub.ConnectionManager.LocationPoint
import com.phonehub.ConnectionManager.ClipboardItem
import com.phonehub.ConnectionManager.ConnectionState
import com.phonehub.ConnectionManager.ChannelType
import com.phonehub.ConnectionManager.PendingFileTransfer
import com.phonehub.ConnectionManager.FileEntry
import com.phonehub.ConnectionManager.PcDriveInfo
import com.phonehub.ConnectionManager.PcFileInfo
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.Manifest
import androidx.core.content.ContextCompat
import android.graphics.Bitmap
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.widget.Toast
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.inputmethod.InputMethodManager
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.appcompat.app.AlertDialog
import android.media.AudioManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.MediaScannerConnection
import io.ktor.client.*
import io.ktor.client.engine.android.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.*
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

    /**
     * S8b: 请求开始电脑摄像头推流（手机主动请求，将启动PC摄像头并推送画面到手机）
     */
    fun ConnectionManager.startPcCameraPush() {
        // 发射本地事件，供UI或其他组件监听
        _pcCameraPushCommand.tryEmit(PcCameraPushCommand("start"))
        // 通过HTTP向PC发送命令
        sendPcCameraCommand("start")
    }

    /**
     * S8b: 停止电脑摄像头推流
     */
    fun ConnectionManager.stopPcCameraPush() {
        // 发射本地事件，供UI或其他组件监听
        _pcCameraPushCommand.tryEmit(PcCameraPushCommand("stop"))
        // 通过HTTP向PC发送命令
        sendPcCameraCommand("stop")
    }

    /**
     * S8b: 获取电脑摄像头当前推流状态（通过订阅pcCameraPushCommand流）
     */
    // ============================== Task 12: 文字接收通知 ==============================

    /**
     * 启动轮询拉取电脑画面 JPEG 帧
     * @param controlMode true=操控模式（点击发送指令），false=预览模式
     */
    fun ConnectionManager.startPcFramePolling(controlMode: Boolean) {
        pcFrameControlMode = controlMode
        pcFrameJob?.cancel()
        pcFrameJob = scope.launch {
            val baseUrl = getBaseUrl()
            while (isActive) {
                try {
                    val resp = client?.get("$baseUrl/api/frame") {
                        timeout { requestTimeoutMillis = 3000 }
                    }
                    if (resp?.status == HttpStatusCode.OK) {
                        val bytes = resp.readBytes()
                        if (bytes.isNotEmpty()) {
                            _pcFrame.emit(bytes)
                        }
                        // 解析电脑鼠标归一化坐标
                        try {
                            val cx = resp.headers["X-Cursor-X"]?.toFloatOrNull()
                            val cy = resp.headers["X-Cursor-Y"]?.toFloatOrNull()
                            if (cx != null && cy != null) {
                                _pcCursorPos.emit(Pair(cx, cy))
                            }
                        } catch (_: Exception) {}
                    }
                } catch (e: Exception) {
                    // 超时或错误，继续轮询
                }
                // 60fps轮询间隔
                delay(16)
            }
        }
    }

    fun ConnectionManager.stopPcFramePolling() {
        pcFrameJob?.cancel()
        pcFrameJob = null
    }

    /** 判断电脑画面拉取是否正在进行 */
    fun ConnectionManager.isPcFramePolling(): Boolean = pcFrameJob?.isActive == true

    // ============================== 电脑音频拉取与播放 ===============================

    /** 解码通知栏封面：命中缓存直接复用；未命中则降采样解码（最长边 ≤512px）。 */
    internal fun ConnectionManager.decodePcMediaCover(): android.graphics.Bitmap? {
        val data = pcMediaCover ?: return null
        if (data.isEmpty()) return null
        val key = data.contentHashCode()
        pcMediaCoverBmp?.let { if (pcMediaCoverBmpKey == key && !it.isRecycled) return it }
        return try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            var sample = 1
            var longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest / sample > 512) sample *= 2
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, opts)
            if (bmp != null) {
                pcMediaCoverBmp?.recycle()
                pcMediaCoverBmp = bmp
                pcMediaCoverBmpKey = key
            }
            bmp
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 启动轮询拉取电脑音频 PCM 数据并播放
     */
    fun ConnectionManager.startPcAudioPolling() {
        stopPcAudioPolling()
        // 开始播放电脑声音时弹出媒体样式通知（显示电脑当前曲目，可控制播放/暂停/切歌）
        showPcMediaNotification()
        // 初始化 AudioTrack 用于播放
        val bufSize = android.media.AudioTrack.getMinBufferSize(
            pcAudioSampleRate, android.media.AudioFormat.CHANNEL_OUT_STEREO,
            android.media.AudioFormat.ENCODING_PCM_16BIT
        )
        try {
            pcAudioTrack = android.media.AudioTrack.Builder()
                .setAudioAttributes(android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build())
                .setAudioFormat(android.media.AudioFormat.Builder()
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(pcAudioSampleRate)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_STEREO)
                    .build())
                .setBufferSizeInBytes(maxOf(bufSize, 4096))
                .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                .build()
            pcAudioTrack?.play()
        } catch (e: Exception) {
            Log.e(TAG, "AudioTrack init failed", e)
        }
        pcAudioJob = scope.launch {
            // 电脑→手机声音传输走独立端口 5435（与 58627 主服务解耦）
            val audioBaseUrl = getBaseUrl().replace(Regex("(?<=:)58627"), "5435")
            while (isActive) {
                try {
                    val resp = client?.get("$audioBaseUrl/api/audio") {
                        timeout { requestTimeoutMillis = 2000 }
                    }
                    if (resp?.status == HttpStatusCode.OK) {
                        val bytes = resp.readBytes()
                        if (bytes.isNotEmpty()) {
                            // 电脑已发送立体声 48k int16，直接写入 AudioTrack（不再做单声道→双声道复制）
                            pcAudioTrack?.write(bytes, 0, bytes.size, android.media.AudioTrack.WRITE_NON_BLOCKING)
                        }
                    }
                } catch (e: Exception) {
                    // 超时或错误，继续轮询
                }
                delay(30)
            }
        }
    }

    fun ConnectionManager.stopPcAudioPolling() {
        pcAudioJob?.cancel()
        pcAudioJob = null
        try {
            pcAudioTrack?.stop()
            pcAudioTrack?.release()
        } catch (_: Exception) {}
        pcAudioTrack = null
        cancelPcMediaNotification()
    }

    fun ConnectionManager.isPcAudioPolling(): Boolean = pcAudioJob?.isActive == true

    // ============================== 电脑声音媒体通知 ==============================

    internal fun ConnectionManager.buildPcMediaNotification(ctx: Context): android.app.Notification {
        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            ctx, 88890, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        fun mediaPi(action: String, code: Int): PendingIntent {
            val i = Intent(ctx, MediaNotificationReceiver::class.java).apply { this.action = action }
            return PendingIntent.getBroadcast(
                ctx, code, i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        // 干净的标准音乐通知（无大图专辑封面，仅左侧小缩略图）：标题 + 艺术家 + 三个控制按钮
        val b = NotificationCompat.Builder(ctx, "phonehub_pc_media")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(pcMediaTitle)
            .setContentText(pcMediaArtist)
            .setContentIntent(contentPi)
            .setShowWhen(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setPriority(NotificationCompat.PRIORITY_MAX)   // 强制置顶
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        // 有封面时显示为左侧小缩略图（非展开大图，保持简洁样式）
        // 走 decodePcMediaCover()：同一张封面复用已解码位图，避免每次 notify 都全尺寸重解码
        decodePcMediaCover()?.let { bmp ->
            try { b.setLargeIcon(bmp) } catch (_: Exception) {}
        }
        b.addAction(android.R.drawable.ic_media_previous, "上一曲",
            mediaPi(MediaNotificationReceiver.ACTION_PREV, 88891))
        // 播放/暂停：与「远程控制」页同一个逻辑（发 media_play_pause 控制电脑端媒体）
        b.addAction(
            if (pcMediaPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
            if (pcMediaPlaying) "暂停" else "播放",
            mediaPi(MediaNotificationReceiver.ACTION_TOGGLE, 88892))
        b.addAction(android.R.drawable.ic_media_next, "下一曲",
            mediaPi(MediaNotificationReceiver.ACTION_NEXT, 88893))
        // 停止/开启播放：控制手机端是否收听电脑声音（与页面大按钮一致），电脑端音乐不受影响
        b.addAction(android.R.drawable.ic_media_pause, "停止播放",
            mediaPi(MediaNotificationReceiver.ACTION_STOP_LISTEN, 88894))
        b.addAction(android.R.drawable.ic_media_play, "开启播放",
            mediaPi(MediaNotificationReceiver.ACTION_START_LISTEN, 88895))
        return b.build()
    }

    /** 开始播放电脑声音时弹出媒体通知（IMPORTANCE_LOW，不打扰） */
    fun ConnectionManager.showPcMediaNotification() {
        try {
            val ctx = context ?: return
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                "phonehub_pc_media", "电脑声音播放", NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "播放电脑声音时显示当前曲目，可控制播放/暂停/切歌"
                // 高重要度用于置顶/悬浮，但关闭声音与震动避免打扰
                setSound(null, null)
                enableVibration(false)
            }
            mgr.createNotificationChannel(channel)
            pcMediaNotifShown = true
            mgr.notify(PC_MEDIA_NOTIF_ID, buildPcMediaNotification(ctx))
        } catch (e: Exception) {
            Log.e(TAG, "显示电脑声音媒体通知失败", e)
        }
    }

    /** media_info 推送后刷新通知内容（曲目/封面/播放状态） */
    fun ConnectionManager.updatePcMediaNotification() {
        if (!pcMediaNotifShown) return
        try {
            val ctx = context ?: return
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.notify(PC_MEDIA_NOTIF_ID, buildPcMediaNotification(ctx))
        } catch (e: Exception) {
            Log.e(TAG, "更新电脑声音媒体通知失败", e)
        }
    }

    fun ConnectionManager.cancelPcMediaNotification() {
        pcMediaNotifShown = false
        try {
            val ctx = context ?: return
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(PC_MEDIA_NOTIF_ID)
        } catch (_: Exception) {}
    }

    // ============================== 电脑声音后台保活锁 ==============================

    fun ConnectionManager.isPcAudioWebPlaying(): Boolean = pcAudioWebPlaying

    fun ConnectionManager.setPcAudioWebPlaying(on: Boolean) {
        pcAudioWebPlaying = on
    }

    @Suppress("DEPRECATION")
    fun ConnectionManager.setPcAudioKeepAlive(active: Boolean) {
        try {
            if (active) {
                val ctx = context ?: return
                if (pcAudioWakeLock?.isHeld != true) {
                    val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                    val wl = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "PhoneHub:PcAudio")
                    wl.setReferenceCounted(false)
                    wl.acquire()
                    pcAudioWakeLock = wl
                }
                if (pcAudioWifiLock?.isHeld != true) {
                    val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE)
                        as android.net.wifi.WifiManager
                    val lock = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        wm.createWifiLock(
                            android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "PhoneHub:PcAudioWifi")
                    } else {
                        wm.createWifiLock(
                            android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PhoneHub:PcAudioWifi")
                    }
                    lock.setReferenceCounted(false)
                    lock.acquire()
                    pcAudioWifiLock = lock
                }
            } else {
                try { if (pcAudioWakeLock?.isHeld == true) pcAudioWakeLock?.release() } catch (_: Exception) {}
                pcAudioWakeLock = null
                try { if (pcAudioWifiLock?.isHeld == true) pcAudioWifiLock?.release() } catch (_: Exception) {}
                pcAudioWifiLock = null
            }
        } catch (e: Exception) {
            Log.e(TAG, "电脑声音保活锁设置失败", e)
        }
    }

    /** 网页实时媒体信息 → 刷新电脑声音通知（标题/艺术家/封面），使通知跟随当前播放的歌曲 */
    @Suppress("UNUSED_PARAMETER")  // album/status 为 JS 桥接契约保留，暂未被消费
    fun ConnectionManager.updatePcMediaFromWeb(title: String, artist: String, album: String,
                             coverDataUrl: String, status: String) {
        val displayTitle = title.ifEmpty { "未检测到媒体播放" }
        val displayArtist = if (artist.isNotEmpty()) artist else "电脑声音播放"
        pcMediaTitle = displayTitle
        pcMediaArtist = displayArtist

        // 音频 WebView 是电脑声音的另一条媒体信息来源。合并页面后，
        // 这里不能只更新通知栏字段，还必须同步远程控制页使用的 StateFlow；
        // 否则 JS 桥收到了封面，原生 ImageView 永远拿不到。
        _mediaInfo.value = if (artist.isNotEmpty()) {
            if (album.isNotEmpty()) "$title - $artist · $album" else "$title - $artist"
        } else {
            displayTitle
        }
        if (coverDataUrl.isNotEmpty()) {
            try {
                val comma = coverDataUrl.indexOf(',')
                val b64 = if (comma >= 0) coverDataUrl.substring(comma + 1) else coverDataUrl
                val coverBytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                pcMediaCover = coverBytes
                _mediaThumbnail.value = coverBytes
            } catch (_: Exception) {
                pcMediaCover = null
                _mediaThumbnail.value = null
            }
        } else {
            pcMediaCover = null
            _mediaThumbnail.value = null
        }
        if (pcMediaNotifShown) updatePcMediaNotification()
    }

    // ============================== 电脑摄像头画面拉取（save.md 功能8）==============================

    /**
     * 启动轮询拉取电脑摄像头 JPEG 帧
     */
    fun ConnectionManager.startPcCameraPolling() {
        pcCameraJob?.cancel()
        pcCameraJob = scope.launch {
            val ip = pcIp ?: DEFAULT_IP
            val baseUrl = if (isAdbAvailable() && _currentChannel.value == ChannelType.ADB) {
                "http://127.0.0.1:$connectPort"
            } else {
                "http://$ip:$connectPort"
            }
            // 帧序号：带上 ?since= 让电脑端在没有新帧时直接回 204。
            // 原先固定 10fps 轮询且每轮都重发整帧 —— 手机端最多只能看到 10fps（很卡），
            // 而且同一帧被反复下载。现在可以高频轮询，只在真有新帧时才收数据。
            var lastSeq = -1
            var seqSupported = true
            while (isActive) {
                try {
                    val resp = client?.get("$baseUrl/api/camera_frame?since=$lastSeq") {
                        timeout { requestTimeoutMillis = 3000 }
                    }
                    if (resp?.status == HttpStatusCode.OK) {
                        val seqHeader = resp.headers["X-Frame-Seq"]
                        if (seqHeader != null) {
                            seqHeader.toIntOrNull()?.let { lastSeq = it }
                        } else {
                            // 电脑端是旧版本（不带序号）→ 退回慢轮询，避免反复下载同一帧
                            seqSupported = false
                        }
                        val bytes = resp.readBytes()
                        if (bytes.isNotEmpty()) {
                            // tryEmit 而不是 emit：消费端（解码+显示）偶尔慢时宁可丢掉这一帧，
                            // 也不要阻塞轮询协程导致后续帧一起变旧 —— 实时预览里"新"比"全"重要。
                            _pcCameraFrame.tryEmit(bytes)
                        }
                    }
                    // 204 = 没有比 lastSeq 更新的帧，什么都不用做
                } catch (e: Exception) {
                    // 超时或错误，继续轮询
                }
                // 约 25fps 轮询（新帧到得更及时、画面更顺）；旧版电脑端退回 10fps
                delay(if (seqSupported) 40 else 100)
            }
        }
    }

    fun ConnectionManager.stopPcCameraPolling() {
        pcCameraJob?.cancel()
        pcCameraJob = null
    }

    /** 判断电脑摄像头拉取是否正在进行 */
    fun ConnectionManager.isPcCameraPolling(): Boolean = pcCameraJob?.isActive == true

    // ============================== 应用列表 ==============================
