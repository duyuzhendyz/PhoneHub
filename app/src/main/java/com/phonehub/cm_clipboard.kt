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
     * 检查应用是否在前台
     */
    internal fun ConnectionManager.isAppInForeground(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val runningAppProcesses = am?.runningAppProcesses ?: return false
            val packageName = ctx.packageName
            // runningAppProcesses 在 Android 5.0+ 仅返回自己的进程，但足以判断前台状态
            runningAppProcesses.any {
                it.processName == packageName &&
                it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 发送系统通知提示用户收到文字（应用不在前台时调用）
     * 点击通知打开 MainActivity
     */
    internal fun ConnectionManager.showTextReceivedNotification(ctx: Context, filename: String, txt: String) {
        try {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // 创建通知渠道
            val channel = NotificationChannel(
                "phonehub_text",
                "文字消息",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "接收电脑端发送的文字消息"
            }
            mgr.createNotificationChannel(channel)
            // 点击通知打开 MainActivity，并通过 extra 标记触发显示最近一次收到的文字
            val intent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("show_text_dialog", true)
            }
            val pi = PendingIntent.getActivity(
                ctx, System.currentTimeMillis().toInt(), intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            // 复制按钮
            val copyIntent = Intent(ctx, TextNotificationReceiver::class.java).apply {
                action = TextNotificationReceiver.ACTION_COPY
                putExtra(TextNotificationReceiver.EXTRA_TEXT, txt)
            }
            val copyPi = PendingIntent.getBroadcast(
                ctx, System.currentTimeMillis().toInt() + 1, copyIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            // 保存按钮
            val saveIntent = Intent(ctx, TextNotificationReceiver::class.java).apply {
                action = TextNotificationReceiver.ACTION_SAVE
                putExtra(TextNotificationReceiver.EXTRA_TEXT, txt)
            }
            val savePi = PendingIntent.getBroadcast(
                ctx, System.currentTimeMillis().toInt() + 2, saveIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            // 通知内容截断预览
            val preview = if (txt.length > 100) txt.substring(0, 100) + "..." else txt
            val title = if (filename.isNotEmpty()) "收到文字: $filename" else "收到文字"
            val notification = NotificationCompat.Builder(ctx, "phonehub_text")
                .setContentTitle(title)
                .setContentText(preview)
                .setStyle(NotificationCompat.BigTextStyle().bigText(txt))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .addAction(android.R.drawable.ic_menu_send, "复制", copyPi)
                .addAction(android.R.drawable.ic_menu_save, "保存", savePi)
                .build()
            mgr.notify(System.currentTimeMillis().toInt(), notification)
        } catch (e: Exception) {
            Log.e(TAG, "显示文字接收通知失败", e)
        }
    }

    // ============================== Task: 文件接收通知（PC→手机） ==============================

    /**
     * 剪贴板自动同步（手机→电脑）：与电脑端行为对齐，手机上一复制就推给电脑。
     * Android 10+ 只有前台应用能读剪贴板——用户复制时本应用正在前台，满足条件；
     * 后台时读取会失败/为空，静默忽略即可。回环由 lastClipboardContent 抑制
     * （电脑端同步回来的内容 setClipboardContent 已记录，不会再外发）。
     * 
     * 实时推送：如果当前剪贴板内容的时间戳新于上一条，则直接推送
     * 周期性检查：每2秒检查一次手机剪贴板，确保与PC同步
     */
    fun ConnectionManager.startClipboardSync() {
        if (clipboardListenerRegistered) return
        val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        try {
            cm.addPrimaryClipChangedListener {
                try {
                    val currentTimestamp = System.currentTimeMillis()
                    val mgr = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clip = mgr?.primaryClip ?: return@addPrimaryClipChangedListener
                    if (clip.itemCount <= 0) return@addPrimaryClipChangedListener
                    val text = clip.getItemAt(0)?.coerceToText(context)?.toString() ?: return@addPrimaryClipChangedListener
                    if (text.isEmpty()) return@addPrimaryClipChangedListener

                    // 内容与上一条相同 → 不推。
                    // 注意：这里不能只用时间戳判断 —— 电脑端同步回来的内容由 setClipboardContent
                    // 写入，它的时间戳必然更新，按"时间更新就推"会把同一条内容原样推回电脑形成回环。
                    if (text == lastClipboardContent) return@addPrimaryClipChangedListener

                    // 内容变了（或首次拿到）→ 认为是最新的，立即推给电脑
                    lastClipboardContent = text
                    lastClipboardTimestamp = currentTimestamp
                    sendClipboard(text)
                } catch (_: Exception) {
                }
            }
            clipboardListenerRegistered = true
            
            // 启动周期性剪贴板同步检查（每2秒）
            clipboardSyncJob?.cancel()
            clipboardSyncJob = scope.launch {
                while (isActive) {
                    delay(2000)
                    try {
                        val mgr = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = mgr?.primaryClip
                        if (clip != null && clip.itemCount > 0) {
                            val text = clip.getItemAt(0)?.coerceToText(context)?.toString()
                            if (!text.isNullOrEmpty() && text != lastClipboardContent) {
                                // 发现新内容，立即推送
                                lastClipboardContent = text
                                lastClipboardTimestamp = System.currentTimeMillis()
                                sendClipboard(text)
                            }
                        }
                    } catch (_: Exception) {
                        // 后台读取剪贴板可能失败，静默忽略
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "注册剪贴板监听失败", e)
        }
    }

    fun ConnectionManager.setClipboardContent(text: String) {
        try {
            val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("PhoneHub", text))
            lastClipboardContent = text
            lastClipboardTimestamp = System.currentTimeMillis()
        } catch (e: Exception) {
            Log.e(TAG, "Set clipboard failed", e)
        }
    }

    fun ConnectionManager.sendClipboard(text: String) {
        val ts = System.currentTimeMillis()
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "clipboard")
                put("txt", text)
                put("timestamp", ts)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 主动读一次手机剪贴板并按需推送给电脑。
     *
     * 监听回调只在剪贴板变化时触发，而 Android 10+ 限制后台读剪贴板 ——
     * 如果用户在别的应用里复制、回到本应用时监听没触发（或读取被拒），
     * 就会漏掉这一条。所以在 onResume 等时机主动补一次：
     * 读到内容且与上一条不同（即时间上更新）就直接推送。
     *
     * @param force true = 即使内容与上一条相同也重推（一般不用）
     */
    fun ConnectionManager.checkClipboardNow(force: Boolean = false) {
        if (_connectionState.value != ConnectionState.CONNECTED) return
        try {
            val mgr = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = mgr?.primaryClip ?: return
            if (clip.itemCount <= 0) return
            val text = clip.getItemAt(0)?.coerceToText(context)?.toString() ?: return
            if (text.isEmpty()) return
            if (!force && text == lastClipboardContent) return
            lastClipboardContent = text
            lastClipboardTimestamp = System.currentTimeMillis()
            sendClipboard(text)
        } catch (_: Exception) {
            // 后台/无权限时读取会失败，静默忽略
        }
    }

    fun ConnectionManager.sendText(text: String, filename: String? = null) {
        val actualName = filename ?: "text_${System.currentTimeMillis()}.txt"
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "txt")
                put("txt", text)
                put("filename", actualName)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    fun ConnectionManager.sendMediaCommand(cmd: String) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "cmd")
                put("cmd", cmd)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 把一整段文本发送到电脑并粘贴（远程控制键盘用）。
     *
     * 与逐键 [sendMediaCommand] 的区别：文本走独立 action，电脑端用「写剪贴板 + Ctrl+V」落地，
     * 因此支持中文、emoji 等 `_send_keys` 无法用虚拟键码表达的字符。
     * 一次请求发完整段文本，也避免了逐字敲键盘的高延迟。
     */
    fun ConnectionManager.sendTextInput(text: String) {
        if (text.isEmpty()) return
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "text_input")
                put("text", text)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 请求电脑端截图当前界面并传回手机（Task 15.3）。
     * 电脑端收到后应截取当前屏幕并以 JPEG 帧推送回手机显示。
     */
    fun ConnectionManager.requestPcScreenshot() {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "pc_screenshot_request")
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 通知电脑端手机摄像头已切换（前后置）（Task 20.3）。
     * @param facing 当前镜头方向，"back" 或 "front"
     */
    fun ConnectionManager.sendCameraSwitch(facing: String = "back") {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "camera_switch")
                put("facing", facing)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 媒体/音量键。返回 true = 确实执行了（控制面板据此回执；#20）。
     *
     * ① 优先走 MediaController 的 transportControls —— **这才是真正有效的路径**。
     *    原来只走下面的 AudioManager，而 dispatchMediaKeyEvent 从 API 21 起废弃、
     *    多数 ROM 上需要系统签名，实际是空操作（用户 2026-10-07 报「无法正常暂停」）。
     * ② 拿不到媒体会话时才回退旧路径（部分 ROM 上无效，但聊胜于无）。
     */
    internal fun ConnectionManager.sendMediaKey(cmd: String): Boolean {
        val action = when (cmd) {
            "media_play_pause" -> "play_pause"
            "media_prev" -> "prev"
            "media_next" -> "next"
            else -> null
        }
        if (action != null && MediaWatcher.sendTransport(action)) return true

        val acc = PhoneHubAccessibilityService.instance
        return when (cmd) {
            "media_play_pause" -> {
                acc?.performMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); acc != null
            }
            "media_prev" -> {
                acc?.performMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS); acc != null
            }
            "media_next" -> {
                acc?.performMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_NEXT); acc != null
            }
            "vol_up" -> adjustVolume(true)
            "vol_down" -> adjustVolume(false)
            "vol_mute" -> toggleMute()
            else -> false
        }
    }

    /** @return true = 调整成功（控制面板回执用） */
    internal fun ConnectionManager.adjustVolume(up: Boolean): Boolean {
        return try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return false
            val dir = if (up) android.media.AudioManager.ADJUST_RAISE else android.media.AudioManager.ADJUST_LOWER
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, dir, 0)
            true
        } catch (e: Exception) {
            Log.e(TAG, "adjustVolume failed (up=$up)", e)
            false
        }
    }

    /** @return true = 切换成功（控制面板回执用） */
    internal fun ConnectionManager.toggleMute(): Boolean {
        return try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return false
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_TOGGLE_MUTE, 0)
            // 更新静音状态：检查当前音量是否为0
            val currentVol = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            isMuted = (currentVol == 0)
            _mutedState.value = isMuted
            // 向PC发送最新的音量状态（包含mute标志）
            sendCurrentVolumeWithMuteStatus()
            true
        } catch (e: Exception) {
            Log.e(TAG, "toggleMute failed", e)
            false
        }
    }

    /** @return true = 设置成功（控制面板回执用） */
    internal fun ConnectionManager.setVolume(vol: Int): Boolean {
        return try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return false
            val maxVol = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) ?: 15
            val clamped = vol.coerceIn(0, maxVol)
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, clamped, 0)
            Log.i(TAG, "setVolume: $clamped (max=$maxVol)")
            // 更新静音状态
            isMuted = (clamped == 0)
            _mutedState.value = isMuted
            // 向PC发送最新的音量状态（包含mute标志）
            sendCurrentVolumeWithMuteStatus()
            true
        } catch (e: Exception) {
            Log.e(TAG, "setVolume failed", e)
            false
        }
    }

    internal fun ConnectionManager.sendCurrentVolumeWithMuteStatus() {
        val now = System.currentTimeMillis()
        // 防抖：如果距离上次发送时间不足，则跳过本次发送
        if (now - lastVolumeSendTime < VOL_UPDATE_DEBOUNCE_MS) return
        
        val volume = getCurrentMusicVolume()
        // 根据当前音量更新静音状态
        isMuted = (volume == 0)
        _mutedState.value = isMuted
        lastVolumeSendTime = now  // 记录最近发送时间
        
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "volume_changed")
                put("volume", volume)
                // 2026-10-25（#20）：把**媒体音量满格值**一起上报。
                // 电脑控制面板原来把滑块写死 0..15，而本机可能是 15/25/30 步 →
                // 拖动位置和手机实际音量对不上（拖到中间手机已经最大/才一半）。
                put("volume_max", getMaxMusicVolume())
                put("muted", isMuted)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /** 媒体音量满格值（拿不到时按 15 兜底，与老版本行为一致）。 */
    internal fun ConnectionManager.getMaxMusicVolume(): Int {
        return try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            am?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) ?: 15
        } catch (_: Exception) { 15 }
    }

    internal fun ConnectionManager.getCurrentMusicVolume(): Int {
        return try {
            val am = context?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return 7
            am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        } catch (_: Exception) { 7 }
    }

    internal fun ConnectionManager.sendCurrentVolume() {
          val vol = getCurrentMusicVolume()
          val msg = buildJsonMessage {
              put("source", "phone")
              putJsonObject("data") {
                  put("action", "volume_changed")
                  put("volume", vol)
                  // #20：一起回满格值，电脑端滑块量程才对
                  put("volume_max", getMaxMusicVolume())
                  put("muted", (vol == 0))
              }
          }
          scope.launch { sendRaw(msg.toString()) }
      }

      /**
       * Public volume sender for BroadcastReceiver and internal use.
       */
      fun ConnectionManager.sendVolumeChanged(volume: Int, muted: Boolean = false) {
          val msg = buildJsonMessage {
              put("source", "phone")
              putJsonObject("data") {
                  put("action", "volume_changed")
                  put("volume", volume)
                  if (muted) put("muted", muted)
              }
          }
          scope.launch { sendRaw(msg.toString()) }
      }

      /** 上报手机亮/灭屏状态：电脑端「手机屏幕」窗口标题要显示"正常/锁屏" */
      fun ConnectionManager.sendPhoneScreenState(locked: Boolean) {
          val msg = buildJsonMessage {
              put("source", "phone")
              putJsonObject("data") {
                  put("action", "phone_screen_state")
                  put("locked", locked)
              }
          }
          scope.launch { sendRaw(msg.toString()) }
      }

      /**
     * 生成带编号的文件名，例如 "test.txt" -> "test (1).txt", "test (1).txt" -> "test (2).txt"
     */
    fun ConnectionManager.generateNumberedFileName(originalFileName: String, existingFileName: String): String {
        // 分离文件名和扩展名
        val dot = originalFileName.lastIndexOf('.')
        val namePart = if (dot > 0) originalFileName.substring(0, dot) else originalFileName
        val extPart = if (dot > 0) originalFileName.substring(dot) else ""
        
        var attempt = 1
        var newName: String
        do {
            newName = "$namePart ($attempt)$extPart"
            attempt++
        } while (newName == existingFileName && attempt < 100)
        
        return newName
    }

    /**
     * 发送文件冲突响应给电脑：覆盖/重命名/跳过
     */
    fun ConnectionManager.sendConflictResponse(fileId: String, choice: String, newFileName: String?) {
          val msg = buildJsonMessage {
              put("source", "phone")
              putJsonObject("data") {
                  put("action", "file_conflict_response")
                  put("file_id", fileId)
                  put("choice", choice)
                  if (!newFileName.isNullOrEmpty()) {
                      put("new_name", newFileName)
                  }
              }
          }
          scope.launch { sendRaw(msg.toString()) }
          Log.i(TAG, "发送文件冲突响应: fileId=$fileId, choice=$choice, new_name=${newFileName ?: "N/A"}")
      }

    internal fun ConnectionManager.loadClipboardStore() {
        val ctx = context ?: return
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val histStr = prefs.getString("clipboard_history", null)
        val favStr = prefs.getString("clipboard_favorites", null)
        try {
            if (histStr != null) {
                val arr = Json.parseToJsonElement(histStr).jsonArray
                _clipboardHistory.value = arr.map { it.jsonObject.toClipboardItem() }
            }
            if (favStr != null) {
                val arr = Json.parseToJsonElement(favStr).jsonArray
                _clipboardFavorites.value = arr.map { it.jsonObject.toClipboardItem() }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Load clipboard store failed", e)
        }
    }

    internal fun ConnectionManager.saveClipboardStore() {
        val ctx = context ?: return
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putString("clipboard_history", Json.encodeToString(JsonArray.serializer(),
                buildJsonArray { _clipboardHistory.value.forEach { add(it.toJsonObject()) } }))
            putString("clipboard_favorites", Json.encodeToString(JsonArray.serializer(),
                buildJsonArray { _clipboardFavorites.value.forEach { add(it.toJsonObject()) } }))
            apply()
        }
    }

    fun ConnectionManager.addClipboardHistory(text: String, source: String) {
        val item = ClipboardItem(text, source, System.currentTimeMillis(), false)
        val list = _clipboardHistory.value.toMutableList()
        
        // Check if same content with same source already exists at top of list (avoid duplicates)
        val existingIdx = list.indexOfFirst { it.content == text && it.source == source }
        if (existingIdx >= 0) {
            // Move existing item to front instead of adding duplicate
            val existingItem = list.removeAt(existingIdx)
            list.add(0, existingItem)
            // No need to save as we didn't change the list size
            _clipboardHistory.value = list
            return
        }
        
        // Add new item at the beginning
        list.add(0, item)
        while (list.size > CLIPBOARD_HISTORY_MAX) list.removeAt(list.size - 1)
        _clipboardHistory.value = list
        saveClipboardStore()
    }

    fun ConnectionManager.toggleFavorite(item: ClipboardItem) {
        val item2 = item.copy(favorite = !item.favorite)
        val hist = _clipboardHistory.value.toMutableList()
        val idx = hist.indexOfFirst { it.content == item.content && it.timestamp == item.timestamp }
        if (idx >= 0) {
            hist[idx] = item2
            _clipboardHistory.value = hist
        }
        val fav = _clipboardFavorites.value.toMutableList()
        if (item2.favorite) {
            fav.add(0, item2)
            while (fav.size > CLIPBOARD_FAVORITE_MAX) fav.removeAt(fav.size - 1)
        } else {
            fav.removeAll { it.content == item.content && it.timestamp == item.timestamp }
        }
        _clipboardFavorites.value = fav
        saveClipboardStore()
        // 同步给对端（save.md 功能23）
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "clipboard_favorite")
                put("content", item2.content)
                put("favorite", item2.favorite)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 应用电脑端同步过来的收藏变更（save.md 功能23 双向同步）。
     * 不再回发，避免回环。
     */
    internal fun ConnectionManager.applySyncedFavorite(content: String, favorite: Boolean) {
        val fav = _clipboardFavorites.value.toMutableList()
        if (favorite) {
            if (fav.none { it.content == content }) {
                fav.add(0, ClipboardItem(content, "pc", System.currentTimeMillis(), true))
                while (fav.size > CLIPBOARD_FAVORITE_MAX) fav.removeAt(fav.size - 1)
                _clipboardFavorites.value = fav
                saveClipboardStore()
            }
        } else {
            _clipboardFavorites.value = fav.filterNot { it.content == content }
            saveClipboardStore()
        }
    }

    fun ConnectionManager.searchClipboardHistory(query: String): List<ClipboardItem> {
        val q = query.lowercase()
        return _clipboardHistory.value.filter { it.content.lowercase().contains(q) }
    }

    fun ConnectionManager.searchClipboardFavorites(query: String): List<ClipboardItem> {
        val q = query.lowercase()
        return _clipboardFavorites.value.filter { it.content.lowercase().contains(q) }
    }

    internal fun ConnectionManager.sendClipboardHistoryToPc() {
        scope.launch {
            // 增量同步：仅发送最近 50 条，减少网络开销
            val recentItems = _clipboardHistory.value.take(50)
            val arr = buildJsonArray {
                for (item in recentItems) {
                    addJsonObject {
                        put("content", item.content)
                        put("source", item.source)
                        put("timestamp", item.timestamp)
                        put("favorite", item.favorite)
                    }
                }
            }
            val msg = buildJsonMessage {
                put("source", "phone")
                putJsonObject("data") {
                    put("action", "clipboard_history")
                    put("items", arr)
                }
            }
            sendRaw(msg.toString())
        }
    }

    internal fun ClipboardItem.toJsonObject(): JsonObject = buildJsonObject {
        put("content", content)
        put("source", source)
        put("timestamp", timestamp)
        put("favorite", favorite)
    }

    internal fun JsonObject.toClipboardItem(): ClipboardItem = ClipboardItem(
        content = this["content"]?.jsonPrimitive?.contentOrNull ?: "",
        source = this["source"]?.jsonPrimitive?.contentOrNull ?: "unknown",
        timestamp = this["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L,
        favorite = this["favorite"]?.jsonPrimitive?.booleanOrNull ?: false
    )

    // ============================== IP 缓存 ==============================
