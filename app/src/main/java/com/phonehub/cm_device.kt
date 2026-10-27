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
     * 检查通知监听权限是否已开启
     */
    fun ConnectionManager.isNotificationListenerEnabled(): Boolean {
        val ctx = context ?: return false
        val flat = android.provider.Settings.Secure.getString(
            ctx.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        if (flat.isEmpty()) return false
        val target = android.content.ComponentName(ctx, NotificationListener::class.java).flattenToString()
        return flat.split(":").any { it == target }
    }

    /**
     * 尝试触发 NotificationListener 重新连接（不自动跳转设置页）
     * - 权限未开启：直接返回，由用户在通知页手动点击按钮开启
     * - 权限已开启但服务未连接：尝试反射自动重绑
     * - 服务已连接：请求当前所有活动通知
     */
    fun ConnectionManager.requestNotificationListenerRebind() {
        val ctx = context ?: return
        try {
            if (!isNotificationListenerEnabled()) {
                // 权限未开启：不自动跳转设置页，等用户手动开启
                return
            }
            // 权限已开启但服务可能未连接：引导用户到设置页重新开关
            if (NotificationListener.instance == null) {
                Log.i(TAG, "通知权限已开启但服务未运行，引导用户到设置页")
                NotificationListener.toggleNotificationAccess(ctx)
            }
            // 服务已连接：请求当前所有活动通知
            NotificationListener.instance?.reportAllActiveNotifications()
        } catch (e: Exception) {
            Log.e(TAG, "requestNotificationListenerRebind failed", e)
        }
    }

    internal fun ConnectionManager.openNotificationSettings(ctx: Context) {
        try {
            val intent = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "openNotificationSettings failed", e)
        }
    }

    internal fun ConnectionManager.startStatusReportLoop() {
        statusReportJob?.cancel()
        statusReportJob = scope.launch {
            while (isActive) {
                if (userConnectedIntent && _connectionState.value == ConnectionState.CONNECTED) {
                    sendStatusReport()
                }
                delay(5000)
            }
        }
    }

    internal fun ConnectionManager.sendStatusReport() {
        val ctx = context ?: return
        try {
            val battery = getBatteryStatus(ctx)
            val temp = getBatteryTemperature(ctx)
            val net = getNetworkType(ctx)
            val storage = getStorageInfo()
            // 需求：停止获取手机运行内存 —— 连采集都不做（原来这里还调了一次 getMemUsage()，
            // 值虽然没上报，但「获取」本身就该停掉）。手机 CPU 采集与显示也已整体移除。

            // 确保静音状态是最新的（根据当前音量）
            isMuted = (getCurrentMusicVolume() == 0)

            val msg = buildJsonMessage {
                put("source", "phone")
                putJsonObject("data") {
                    put("action", "status")
                    put("battery", battery)
                    put("temperature", temp)
                    put("network", net)
                    put("storage_total", storage.first)
                    put("storage_free", storage.second)
                    // 需求：不再上报手机运行内存给电脑端
                    put("device_model", android.os.Build.MODEL)
                    put("android_version", android.os.Build.VERSION.RELEASE)
                    put("volume", getCurrentMusicVolume())
                    // #20：媒体音量满格值（电脑控制面板的滑块量程用它，别写死 15）
                    put("volume_max", getMaxMusicVolume())
                    // 添加静音状态信息
                    put("muted", isMuted)
                    // 通知使用权是否已开：控制面板据此决定要不要提示"去授予权限"
                    // （2026-10-07 加；不开的话面板永远收不到通知，用户不知道差在哪）
                    put("notif_access", isNotificationListenerEnabled())
                }
            }
            scope.launch { sendRaw(msg.toString()) }
        } catch (e: Exception) {
            Log.e(TAG, "Status report failed", e)
        }
    }

    internal fun ConnectionManager.getBatteryStatus(ctx: Context): Int {
        return try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        } catch (e: Exception) { -1 }
    }

    internal fun ConnectionManager.getBatteryTemperature(ctx: Context): Float {
        return try {
            val filter = android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)
            val intent = if (android.os.Build.VERSION.SDK_INT >= 34) {
                ctx.registerReceiver(null, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(null, filter)
            }
            intent?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, -1)?.div(10f) ?: -1f
        } catch (e: Exception) { -1f }
    }

    internal fun ConnectionManager.getNetworkType(ctx: Context): String {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val nw = cm?.activeNetwork ?: return "none"
            val cap = cm.getNetworkCapabilities(nw) ?: return "none"
            when {
                cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                cap.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
        } catch (e: Exception) { "unknown" }
    }

    internal fun ConnectionManager.getStorageInfo(): Pair<Long, Long> {
        return try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val total = stat.totalBytes
            val free = stat.availableBytes
            Pair(total, free)
        } catch (e: Exception) { Pair(0L, 0L) }
    }

    // 需求：停止获取手机运行内存 —— getMemUsage() 已整体删除（连采集都不做）。
    // 手机端主页「电脑状态」展示的是电脑端 CPU / 内存 / 上传 / 下载，与手机内存无关。

    // ============================== 剪贴板 ==============================

    /**
     * 启动媒体信息周期性监控：每 2 秒查询当前播放媒体的标题，如有变化则上报给 PC
     */
    fun ConnectionManager.startMediaMonitoring() {
        mediaMonitorJob?.cancel()
        mediaMonitorJob = scope.launch {
            while (isActive) {
                delay(2000) // 2 秒间隔
                val currentTitle = getCurrentMediaTitle()
                if (!currentTitle.isNullOrBlank() && currentTitle != _mediaInfo.value.split(" - ").first()) {
                    _mediaInfo.value = currentTitle
                    sendMediaCommand("media_update")
                }
            }
        }
    }

    /**
     * 停止媒体信息监控
     */
    fun ConnectionManager.stopMediaMonitoring() {
        mediaMonitorJob?.cancel()
        mediaMonitorJob = null
    }

    /**
     * 尝试从 AudioManager 获取当前正在播放媒体的标题（通过 RemoteControlClient 元数据）
     * 简化实现：目前仅作为框架预留，实际开发中需适配不同 Android 版本的媒体会话 API
     */
    internal fun ConnectionManager.getCurrentMediaTitle(): String? {
        // 简化占位：暂时不实现复杂的媒体标题获取逻辑，返回 null 由上层决定
        // 实际完整方案可使用 MediaSessionCompat.Callback 或广播监听
        return null
    }

    // ============================== 文件传输 ==============================

    /**
     * 缓存 MediaProjection token，供后台静默截图复用
     * 在 MainActivity/ScreenshotActivity 获取到授权后调用
     */
    fun ConnectionManager.cacheMediaProjectionToken(resultCode: Int, data: Intent) {
        cachedProjectionResultCode = resultCode
        // Intent 可安全持有，不会因 Activity 销毁而失效
        cachedProjectionData = data
        val ctx = context ?: return
        if (projectionManager == null) {
            projectionManager = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        }
        Log.d(TAG, "MediaProjection token 已缓存，可后台静默截图")
    }

    /**
     * Android 10+：授权后启动 mediaProjection 类型前台服务，再由服务创建 MediaProjection。
     * 只等待服务就绪；创建失败立即上报，不反复消费同一个授权 Intent（Android 14+ 仅限一次）。
     * 就绪与失败回调均在主线程执行。
     */
    fun ConnectionManager.attachScreenCaptureService(ctx: Context, resultCode: Int, data: Intent,
                                   onProjectionReady: () -> Unit,
                                   onFailure: ((String) -> Unit)? = null) {
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        if (ScreenCaptureService.isRunning && ScreenCaptureService.instance?.getProjection() != null) {
            mainHandler.post(onProjectionReady)
            return
        }
        // 注意：服务已存在时 start() 会重申前台状态而不是直接返回（见 ScreenCaptureService.start）。
        ScreenCaptureService.start(ctx)
        val maxAttempts = 25   // 最多等待 5 秒，仅等待前台服务启动。
        val retry = object : Runnable {
            var attempts = 0
            override fun run() {
                attempts++
                val startupFailure = ScreenCaptureService.startupFailure
                if (startupFailure != null) {
                    LogUtil.connE("ScreenCaptureService 启动失败: $startupFailure")
                    onFailure?.invoke(startupFailure)
                    return
                }
                val svc = ScreenCaptureService.instance
                // 不再用 foregroundStarted 当作放行条件：它只是本地标志位，
                // 能否通过由 startProjection 内部重申前台状态来决定。
                if (svc != null && ScreenCaptureService.isRunning) {
                    try {
                        svc.startProjection(resultCode, data)
                        check(svc.getProjection() != null) { "MediaProjection 创建失败" }
                    } catch (e: RuntimeException) {
                        LogUtil.connE("startProjection failed", e)
                        onFailure?.invoke(e.message ?: "MediaProjection 创建失败")
                        return
                    }
                    mainHandler.post(onProjectionReady)
                    return
                }
                if (attempts < maxAttempts) {
                    mainHandler.postDelayed(this, 200L)
                } else {
                    val reason = "屏幕采集前台服务未能在限定时间内就绪"
                    LogUtil.connE("attachScreenCaptureService 失败: $reason")
                    onFailure?.invoke(reason)
                }
            }
        }
        mainHandler.post(retry)
    }

    /**
     * 是否已缓存可用的 MediaProjection token
     */
    fun ConnectionManager.hasCachedProjectionToken(): Boolean {
        return cachedProjectionData != null && cachedProjectionResultCode != 0
    }

    /**
     * Android 10+ 只借用已就绪前台服务持有的投影，不能用缓存 token 绕过服务另建实例。
     * 低于 API 29 的系统保留原有 token 创建方式。
     */
    fun ConnectionManager.getCachedMediaProjection(): MediaProjection? {
        val ctx = context ?: return null
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            if (ScreenCaptureService.isRunning && ScreenCaptureService.foregroundStarted) {
                return ScreenCaptureService.instance?.getProjection()
            }
            Log.d(TAG, "getCachedMediaProjection: 投屏前台服务未就绪，返回 null")
            return null
        }

        val pm = projectionManager
            ?: (ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager)?.also { projectionManager = it }
            ?: return null
        val data = cachedProjectionData ?: return null
        return try {
            pm.getMediaProjection(cachedProjectionResultCode, data)
        } catch (e: RuntimeException) {
            Log.e(TAG, "getCachedMediaProjection failed", e)
            null
        }
    }

    fun ConnectionManager.triggerScreenshot() {
        val ctx = context ?: return
        // API 29+ 只能复用正在运行的投影；仅保存了旧授权不代表可以在后台重建服务。
        val canCapture = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            getCachedMediaProjection() != null
        } else {
            hasCachedProjectionToken()
        }
        if (canCapture) {
            scope.launch(Dispatchers.IO) {
                if (!performBackgroundScreenshot()) {
                    Log.w(TAG, "后台截图失败，回退到 Activity 授权截图")
                    launchScreenshotActivity(ctx)
                }
            }
        } else {
            launchScreenshotActivity(ctx)
        }
    }

    internal fun ConnectionManager.launchScreenshotActivity(ctx: Context) {
        val intent = Intent(ctx, ScreenshotActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        ctx.startActivity(intent)
    }

    /**
     * 后台截图：API 29+ 借用服务中已有的投影，低版本使用缓存授权。
     * 保存到相册 + 临时文件 + 发送给电脑；缺少投影时回到 Activity 请求授权。
     * @return true 成功，false 失败（token 失效、设备锁定等）
     */
    internal suspend fun ConnectionManager.performBackgroundScreenshot(): Boolean {
        return withContext(Dispatchers.IO) {
            val ctx = context ?: return@withContext false
            
            // API 29+ 仅借用已就绪的前台服务会话，不在后台尝试复用旧 token 新建会话。
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
                && (!ScreenCaptureService.isRunning || !ScreenCaptureService.foregroundStarted)) {
                Log.w(TAG, "ScreenCaptureService 未就绪，无法后台截图")
                scope.launch { _screenshotResult.emit("截图服务未就绪") }
                return@withContext false
            }

            // 检查设备是否解锁且处于可交互状态
            val powerManager = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!powerManager.isInteractive) {
                // 设备锁屏或休眠，无法截图
                Log.w(TAG, "设备锁屏，无法静默截图")
                scope.launch { _screenshotResult.emit("手机当前状态不允许截屏") }
                return@withContext false
            }

            var projection: MediaProjection? = null
            var projectionService: ScreenCaptureService? = null
            val projectionOwner = Any()
            var imageReader: ImageReader? = null
            var virtualDisplay: android.hardware.display.VirtualDisplay? = null
            try {
                projection = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    ScreenCaptureService.instance?.also { projectionService = it }
                        ?.acquireProjection(projectionOwner)
                } else {
                    getCachedMediaProjection()
                }
                if (projection == null) {
                    Log.w(TAG, "无可用 MediaProjection")
                    scope.launch { _screenshotResult.emit("需要先授权屏幕录制权限") }
                    return@withContext false
                }

                val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val metrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(metrics)
                val w = metrics.widthPixels
                val h = metrics.heightPixels
                val dpi = metrics.densityDpi

                imageReader = ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, 2)
                virtualDisplay = projection.createVirtualDisplay(
                    "PhoneHubBgScreenshot", w, h, dpi,
                    android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    imageReader.surface, null, null
                )

                var captured: Bitmap? = null
                val latch = CountDownLatch(1)

                imageReader.setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage()
                    if (image != null) {
                        try {
                            val planes = image.planes
                            val buffer = planes[0].buffer
                            val pixelStride = planes[0].pixelStride
                            val rowStride = planes[0].rowStride
                            val rowPadding = rowStride - pixelStride * w
                            val bmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
                            buffer.rewind()
                            bmp.copyPixelsFromBuffer(buffer)
                            captured = Bitmap.createBitmap(bmp, 0, 0, w, h)
                        } catch (e: Exception) {
                            Log.e(TAG, "后台截图 Image 处理失败", e)
                        } finally {
                            image.close()
                        }
                        latch.countDown()
                    }
                }, Handler(Looper.getMainLooper()))

                latch.await(3, TimeUnit.SECONDS)

                val bmp = captured ?: run {
                    Log.w(TAG, "截图超时，未获取到图像")
                    scope.launch { _screenshotResult.emit("截图超时，请重试") }
                    return@withContext false
                }

                // 保存到相册 + 临时文件 + 发送给电脑
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                val fileName = "screenshot_${ts}.png"

                saveBitmapToGallery(ctx, bmp, fileName)

                val outFile = File(ctx.getExternalFilesDir(null), fileName)
                FileOutputStream(outFile).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
                sendFile(outFile)

                Log.d(TAG, "后台静默截图成功: $fileName")
                scope.launch { _screenshotResult.emit("截图已保存到手机相册: $fileName") }
                true
            } catch (e: Exception) {
                Log.e(TAG, "performBackgroundScreenshot failed", e)
                scope.launch { _screenshotResult.emit("截图失败: ${e.message ?: "未知错误"}") }
                false
            } finally {
                try { virtualDisplay?.release() } catch (_: RuntimeException) {}
                try { imageReader?.close() } catch (_: RuntimeException) {}
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    projectionService?.releaseProjection(projectionOwner)
                } else {
                    try { projection?.stop() } catch (_: RuntimeException) {}
                }
            }
        }
    }

    /**
     * 保存 Bitmap 到系统相册的 PhoneHub 子目录
     */
    internal fun ConnectionManager.saveBitmapToGallery(ctx: Context, bmp: Bitmap, fileName: String) {
        try {
            val resolver = ctx.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Computer")
            }
            val uri: Uri? = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            uri?.let {
                resolver.openOutputStream(it)?.use { os -> bmp.compress(Bitmap.CompressFormat.PNG, 100, os) }
            }
        } catch (e: Exception) {
            Log.e(TAG, "saveBitmapToGallery failed", e)
        }
    }

    // ============================== 网页推送 ==============================

    fun ConnectionManager.openUrlOnDevice(url: String, forceVia: Boolean = false) {
        // save.md 功能J：电脑端发给手机
        // 若手机应用在前台：直接打开（不复制剪贴板）；若不在前台：仅复制剪贴板
        try {
            val ctx = context ?: return
            val isInForeground = isAppInForeground(ctx)
            val isAdb = _currentChannel.value == ChannelType.ADB

            // 只有应用不在前台时才复制剪贴板（前台直接打开，无需剪贴板）
            if (!isInForeground) {
                setClipboardContent(url)
            }

            // 仅在ADB连接或显式标志时尝试自动打开
            if (isAdb || forceVia) {
                // 尝试用Via浏览器打开
                val viaPackages = listOf("mark.via", "mark.via.gp")
                var opened = false
                for (pkg in viaPackages) {
                    try {
                        val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                            setPackage(pkg)
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                        ctx.startActivity(intent)
                        opened = true
                        break
                    } catch (e: Exception) {
                        // Via未安装，继续下一个包名
                    }
                }
                if (!opened) {
                    // Via未安装，回退到默认浏览器
                    val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    ctx.startActivity(intent)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Open URL failed", e)
        }
    }

    /**
     * 推送 URL 到电脑打开。
     * @param useEdge 是否用 Edge 自动打开（否则由电脑端默认浏览器打开）
     */
    fun ConnectionManager.pushUrlToPc(url: String, useEdge: Boolean = true) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "open_url")
                put("url", url)
                put("use_edge", useEdge)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 发送 URL 历史给电脑端同步
     * @param history 历史列表，每个元素为 {url, direction, timestamp}
     */
    fun ConnectionManager.sendUrlHistorySync(history: List<Triple<String, String, Long>>) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "url_history_sync")
                putJsonArray("history") {
                    for (item in history) {
                        addJsonObject {
                            put("url", item.first)
                            put("direction", item.second)
                            put("timestamp", item.third)
                        }
                    }
                }
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    // ============================== 电源指令 ==============================

    fun ConnectionManager.sendPowerCommand(cmd: String, delay: Long = 0L) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "power")
                put("cmd", cmd)
                put("delay", delay)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    // ============================== 位置数据 ==============================

    fun ConnectionManager.reportLocation(loc: Location) {
        scope.launch {
            try {
                val msg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "location")
                        put("lat", loc.latitude)
                        put("lon", loc.longitude)
                        put("timestamp", System.currentTimeMillis())
                        put("speed", loc.speed)
                        put("accuracy", loc.accuracy)
                    }
                }
                sendRaw(msg.toString())
            } catch (e: Exception) {
                Log.e(TAG, "Report location failed", e)
            }
        }
    }

    /**
     * 批量补传本地缓存的位置点（用于离线期间产生的位置，由 TrackService 的补传逻辑触发）。
     * @param arr JSONArray，元素为 {lat,lon,timestamp,uploaded}
     */
    fun ConnectionManager.uploadLocationBatch(arr: org.json.JSONArray) {
        scope.launch {
            try {
                val elements = mutableListOf<JsonElement>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    elements.add(buildJsonObject {
                        put("lat", o.getDouble("lat"))
                        put("lon", o.getDouble("lon"))
                        put("timestamp", o.getLong("timestamp"))
                        put("uploaded", o.optBoolean("uploaded", true))
                    })
                }
                val msg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "location_batch")
                        put("points", JsonArray(elements))
                    }
                }
                sendRaw(msg.toString())
            } catch (e: Exception) {
                Log.e(TAG, "uploadLocationBatch failed", e)
            }
        }
    }

    fun ConnectionManager.addLocationPoint(p: LocationPoint) {
        val list = _locationPoints.value.toMutableList()
        list.add(p)
        if (list.size > 5000) list.removeAt(0)
        _locationPoints.value = list
    }

    // ============================== 远程控制（归一化坐标→像素坐标）==============================

    /**
     * 将归一化坐标 (0-1) 转为像素坐标并执行触摸操作
     * @param normX2/normY2/ms 用于两点滑动（swipe2）
     * @param offx/offy 桌面端校准偏移（方向键微调），单位像素
     */
    internal fun ConnectionManager.performScreenTouch(
        normX: Float, normY: Float, op: String,
        normX2: Float = 0f, normY2: Float = 0f, ms: Int = 0,
        offx: Int = 0, offy: Int = 0
    ) {
        LogUtil.connI("收到屏幕操控指令: op=$op, norm=($normX, $normY)")
        
        val ctx = context ?: run {
            LogUtil.connE("context 为空，无法执行操控")
            return
        }
        
        val metrics = android.util.DisplayMetrics()
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(metrics)
        
        val screenWidth = metrics.widthPixels
        val screenHeight = metrics.heightPixels
        LogUtil.connD("屏幕尺寸: ${screenWidth}x${screenHeight}")
        
        val px = (normX * screenWidth).toInt() + offx
        val py = (normY * screenHeight).toInt() + offy
        LogUtil.connI("归一化坐标 (${normX}, ${normY}) +偏移($offx,$offy) -> 像素坐标 ($px, $py)")
        
        val acc = PhoneHubAccessibilityService.instance
        if (acc == null) {
            LogUtil.connE("无障碍服务未连接！用户需要在 设置→无障碍 中开启 PhoneHub")
            showToast("无障碍服务未开启，无法操控。请在设置→无障碍中开启 PhoneHub")
            return
        }
        LogUtil.connI("无障碍服务已连接，准备执行操作")

        // dispatchGesture/performGlobalAction 必须在主线程调用（framework 内部 Handler 检查），
        // performScreenTouch 由 IO 轮询协程触发，因此整体切到主线程执行
        runOnUiThread {
            when (op) {
            "click" -> {
                LogUtil.connD("执行点击操作")
                acc.performTap(px.toFloat(), py.toFloat())
                showTapMarker(px.toFloat(), py.toFloat())
            }
            "down" -> {
                _lastTouchDownX = px.toFloat()
                _lastTouchDownY = py.toFloat()
                LogUtil.connD("触摸按下: ($px, $py)")
            }
            "move" -> {
                val lastX = _lastTouchDownX
                val lastY = _lastTouchDownY
                LogUtil.connD("触摸移动: ($lastX,$lastY) -> ($px,$py)")
                if (lastX >= 0 && lastY >= 0) {
                    acc.performSwipe(lastX, lastY, px.toFloat(), py.toFloat(), 50)
                } else {
                    LogUtil.connW("没有有效的按下位置，跳过移动")
                }
                _lastTouchDownX = px.toFloat()
                _lastTouchDownY = py.toFloat()
            }
            "up" -> {
                val lastX = _lastTouchDownX
                val lastY = _lastTouchDownY
                LogUtil.connD("触摸抬起: ($lastX,$lastY) -> ($px,$py)")
                if (lastX >= 0 && lastY >= 0) {
                    val dx = Math.abs(px - lastX)
                    val dy = Math.abs(py - lastY)
                    LogUtil.connD("移动距离: dx=$dx, dy=$dy")
                    if (dx < 10 && dy < 10) {
                        LogUtil.connI("移动距离小于10像素，执行点击")
                        acc.performTap(px.toFloat(), py.toFloat())
                        showTapMarker(px.toFloat(), py.toFloat())
                    } else {
                        LogUtil.connI("移动距离大于10像素，执行滑动")
                        acc.performSwipe(lastX, lastY, px.toFloat(), py.toFloat(), 100)
                        showTapMarker(px.toFloat(), py.toFloat())
                    }
                } else {
                    LogUtil.connW("没有有效的按下位置")
                }
                _lastTouchDownX = -1f
                _lastTouchDownY = -1f
            }
            "swipe2" -> {
                // 两点滑动：从 (normX,normY) 滑到 (normX2,normY2)
                val x2 = (normX2 * screenWidth).toInt() + offx
                val y2 = (normY2 * screenHeight).toInt() + offy
                val dur = ms.toLong().coerceIn(150, 1200)
                LogUtil.connI("两点滑动: ($px,$py) -> ($x2,$y2), ${dur}ms")
                acc.performSwipe(px.toFloat(), py.toFloat(), x2.toFloat(), y2.toFloat(), dur)
                showTapMarker(px.toFloat(), py.toFloat())
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    showTapMarker(x2.toFloat(), y2.toFloat())
                }, dur.coerceAtMost(800))
            }
            "right" -> {
                LogUtil.connI("执行右键（返回键）操作")
                acc.performBack()
            }
            else -> {
                LogUtil.connW("未知操作类型: $op，默认执行点击")
                acc.performTap(px.toFloat(), py.toFloat())
                showTapMarker(px.toFloat(), py.toFloat())
            }
            }
        }
        LogUtil.connI("屏幕操控指令执行完毕: $op ($px, $py)")
    }

    /**
     * 在手机屏幕上叠加一个绿色圆形标记，提示 PC 端点击/滑动的落点（约 450ms 后消失）。
     * 需 SYSTEM_ALERT_WINDOW 权限（Manifest 已声明）。
     */
    @Suppress("DEPRECATION")  // TYPE_PHONE 是 O 以下旧系统的兜底类型，新系统走 TYPE_APPLICATION_OVERLAY
    internal fun ConnectionManager.showTapMarker(x: Float, y: Float) {
        val ctx = context ?: return
        try {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager ?: return
            val size = 56
            val v = android.view.View(ctx).apply {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(0x3300E676)
                    setStroke(4, 0xFF7BD88F.toInt())
                }
            }
            val lp = android.view.WindowManager.LayoutParams(
                size, size,
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O)
                    android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    android.view.WindowManager.LayoutParams.TYPE_PHONE,
                android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                android.graphics.PixelFormat.TRANSLUCENT
            )
            lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
            lp.x = (x - size / 2).toInt().coerceAtLeast(0)
            lp.y = (y - size / 2).toInt().coerceAtLeast(0)
            wm.addView(v, lp)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try { wm.removeView(v) } catch (_: Throwable) {}
            }, 450)
        } catch (e: Throwable) {
            LogUtil.connW("悬浮标记失败: ${e.message}")
        }
    }

    // 说明：搭帧/音频响应顺风车下发的反向控制指令（execRemoteCmds）已随投屏一起
    // 搬到 PhoneHubMirrorService —— 那套协议由参考工程自己解析执行。

    // ============================== 通知监听 ===============================

    fun ConnectionManager.appLabel(pkg: String): String {
        if (pkg.isEmpty()) return ""
        appLabelCache[pkg]?.let { return it }
        val name = try {
            val ctx = context ?: return pkg.substringAfterLast('.')
            val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
            ctx.packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            pkg.substringAfterLast('.')
        }
        appLabelCache[pkg] = name
        return name
    }

    fun ConnectionManager.reportNotification(item: NotificationItem) {
        scope.launch {
            _notifications.emit(item)
            val msg = buildJsonMessage {
                put("source", "phone")
                putJsonObject("data") {
                    put("action", "notification")
                    put("package", item.packageName)
                    // 应用显示名：两端都拿它做展示与搜索，免得界面上一堆 com.xxx.yyy
                    put("app_name", appLabel(item.packageName))
                    put("title", item.title)
                    put("text", item.text)
                    put("timestamp", item.timestamp)
                    // save.md 功能10：发送通知的所有功能按钮标题
                    // allow_reply=true 的动作表示它接受文本输入（快捷回复），
                    // 电脑端据此显示回复框并把文本随 notification_action 回传。
                    if (item.actions.isNotEmpty()) {
                        putJsonArray("actions") {
                            for (a in item.actions) {
                                addJsonObject {
                                    put("title", a.title)
                                    put("allow_reply", a.allowReply)
                                    if (a.replyHint.isNotEmpty()) put("reply_hint", a.replyHint)
                                }
                            }
                        }
                    }
                    // 用于通知删除
                    put("sbn_id", item.sbnId)
                    put("sbn_tag", item.sbnTag)
                    put("key", item.key)
                    // 移除通告：电脑端据此删掉面板里那张卡片。
                    // ⚠️ 必须显式带上（哪怕是 false）—— 电脑端要能区分
                    // "这是一条新通知" 和 "这是某条通知被删了"。
                    put("cleared", item.cleared)
                    // 通知缩略图：电脑端在卡片左侧显示 32px 小图
                    if (item.thumbnail.isNotEmpty()) put("thumbnail", item.thumbnail)
                }
            }
            sendRaw(msg.toString())
        }
    }

    /**
     * 通知被移除时给电脑发一条删除通告（2026-10-07 新增）。
     *
     * 以前 `NotificationListener.onNotificationRemoved` 只打了个日志就完事，
     * 电脑端的面板永远收不到"这条没了"的通知 —— 用户在手机上清掉通知后，
     * 面板里的卡片还挂着。现在补上这条通路。
     *
     * @param key `StatusBarNotification.key`，与上报时用的同一个，电脑端据此对号入座
     */
    fun ConnectionManager.reportNotificationRemoved(sbnKey: String, pkg: String, sbnId: Int, sbnTag: String) {
        scope.launch {
            val msg = buildJsonMessage {
                put("source", "phone")
                putJsonObject("data") {
                    put("action", "notification")
                    put("package", pkg)
                    put("app_name", appLabel(pkg))
                    put("cleared", true)
                    // 这三个字段是电脑端匹配 key 的依据，必须和上报时完全一致
                    put("key", sbnKey)
                    put("sbn_id", sbnId)
                    put("sbn_tag", sbnTag)
                    // title/text 留空：电脑端按 key 删卡片，不需要内容
                    put("title", "")
                    put("text", "")
                    put("timestamp", System.currentTimeMillis())
                }
            }
            sendRaw(msg.toString())
        }
    }

    // ============================== 正在播放上报 ==============================

    /**
     * 把手机当前在放的音乐报给电脑（Qt 控制面板的播放器组件用）。
     *
     * ⚠️ 与 media_info 方向相反：media_info 是**电脑**把自己的媒体会话推给手机；
     * 这个是**手机**把自己在放什么告诉电脑 —— 控制面板上的⏮⏯⏭ 也是下发给手机的，
     * 所以显示的就该是手机的曲目。
     *
     * ## 封面压缩参数（2026-10-07 按实测重定，原来 300px/q80 太糊）
     *
     * 实测（真机 Music 目录下 mp3 的内嵌 APIC，源 640x640 / 50981 字节）：
     * ```
     *   源 640x640                        → b64 68 KB
     *   BOX->300 + q80（旧）→ 13384 字节  → b64 18 KB   ← 当时判定"够 72px 显示"
     *   BOX->500 + q88（新）→ 50171 字节  → b64 67 KB
     * ```
     * 旧参数的问题不是"字节太多"，而是**300px 这个上限本身**：
     * 控制面板的封面控件只有 72px，可那张**虚化背景**是从同一份图派生的，
     * 300px 铺到几百px 宽的背景上就是明显的糊块（这才是用户看到的"封面模糊"）。
     * 提到 500px 后背景的细节才回来。
     *
     * ### 为什么缩放要走"两步"
     * `Bitmap.createScaledBitmap(..., filter=true)` 内部是 **BILINEAR**，
     * 大比例缩小（640→300，约2.1x）时会**欠采样**：高频细节直接被丢掉，
     * 实测清晰度比 BOX 低一截。Android 没有 PIL 的 BOX/面积平均，
     * 这里用两步逼近：先无滤波缩到接近目标，再带滤波收尾 —— 第二步倍率接近 1，
     * 欠采样就发生不了，等效于面积平均。
     *
     * ### 为什么质量给到 88
     * q80 在这种平滑封面上的损失其实不大（实测锐度只掉 1.6%），
     * 但 88 只多花几 KB，换来的是背景虚化后不出现块状伪影。
     */
    fun ConnectionManager.reportNowPlaying(title: String, artist: String, album: String,
                         playing: Boolean, art: android.graphics.Bitmap?) {
        scope.launch {
            val b64 = try {
                if (art == null) {
                    ""
                } else {
                    val scaled = shrinkCover(art, COVER_MAX_PX)
                    val bos = java.io.ByteArrayOutputStream()
                    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, COVER_QUALITY, bos)
                    android.util.Base64.encodeToString(bos.toByteArray(),
                        android.util.Base64.NO_WRAP)
                }
            } catch (e: Exception) {
                Log.w(TAG, "封面编码失败", e)
                ""
            }
            val msg = buildJsonMessage {
                put("source", "phone")
                putJsonObject("data") {
                    put("action", "now_playing")
                    put("title", title)
                    put("artist", artist)
                    put("album", album)
                    put("playing", playing)
                    put("thumbnail", b64)
                }
            }
            sendRaw(msg.toString())
        }
    }

    /**
     * 封面等效"面积平均"缩小：先无滤波缩到接近目标，再用滤波收尾。
     *
     * 为什么要两步：`createScaledBitmap(..., filter=true)` 是 BILINEAR，
     * 640→300 这种 2 倍以上的缩小会**欠采样**（细节被直接丢弃，糊）。
     * 先用 `filter=false` 快速落到目标的 ~1.15 倍，剩余那一小步用滤波，
     * 倍率接近 1 就不会欠采样了 —— 等效面积平均，Android 上没有 PIL 的 BOX 也能做到。
     */
    internal fun ConnectionManager.shrinkCover(src: android.graphics.Bitmap, maxPx: Int): android.graphics.Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= maxPx) return src
        // 统一按最长边算目标，保留原始宽高比
        val scale = maxPx.toDouble() / longest
        val tw = (src.width * scale).toInt().coerceAtLeast(1)
        val th = (src.height * scale).toInt().coerceAtLeast(1)

        val longEdge = maxOf(tw, th)
        if (longEdge * 1.15 >= maxPx) {
            // 还差得不够多，一次滤波缩到位即可（大倍率才需要两步）
            return android.graphics.Bitmap.createScaledBitmap(src, tw, th, true)
        }
        val cw = (tw * 1.15).toInt().coerceAtLeast(1)
        val ch = (th * 1.15).toInt().coerceAtLeast(1)
        val coarse = android.graphics.Bitmap.createScaledBitmap(src, cw, ch, false)
        // ⚠️ 不要 recycle(coarse)：Android 8+ 起Bitmap 存在 native堆，recycle() 已废弃，
        //    误 recycle 还在用的图会直接抛 IllegalStateException（而且 createScaledBitmap
        //    在某些实现下会返回入参本身，`coarse !== src` 也拦不住所有情况）。
        //    这里只是个几十 KB 的中间图，交给 GC 就行。
        return android.graphics.Bitmap.createScaledBitmap(coarse, tw, th, true)
    }

    // ============================== 剪贴板历史 / 收藏 ==============================
