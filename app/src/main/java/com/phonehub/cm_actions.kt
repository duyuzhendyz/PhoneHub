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
 * 电脑端 action → 处理函数（由 cm_dispatch.kt 的 handlePcMessage 分支**原样**搬出）。
 * ==================================================================
 * 每个 action 一个独立函数，靠底部 PC_ACTIONS 表分发。
 * 以后新增一条电脑端指令：加一个函数 + 在表里加一行，
 * 不用再往一个 500 行的 when 中间插分支（那是拆分 connectionmanager.kt
 * 时最容易冲突的地方）。
 *
 * 函数体没有改写逻辑；data / source 就是原来 when 外层那两个局部变量。
 */

/** action → 处理函数。前三个参数是局部变量的原样转发，接收者固定是 ConnectionManager。 */
private val PC_ACTIONS: Map<String, ConnectionManager.(JsonObject, JsonObject, String) -> Unit> = mapOf(
    "pc_status" to { msg, data, source -> pcAct_pc_status(msg, data, source) },
    "clipboard" to { msg, data, source -> pcAct_clipboard(msg, data, source) },
    "clipboard_favorite" to { msg, data, source -> pcAct_clipboard_favorite(msg, data, source) },
    "txt" to { msg, data, source -> pcAct_txt(msg, data, source) },
    "cmd" to { msg, data, source -> pcAct_cmd(msg, data, source) },
    "pc_audio_conflict" to { msg, data, source -> pcAct_pc_audio_conflict(msg, data, source) },
    "send_file_head" to { msg, data, source -> pcAct_send_file_head(msg, data, source) },
    "file_complete" to { msg, data, source -> pcAct_file_complete(msg, data, source) },
    "app_list_request" to { msg, data, source -> pcAct_app_list_request(msg, data, source) },
    "file_list_request" to { msg, data, source -> pcAct_file_list_request(msg, data, source) },
    "open_storage_settings" to { msg, data, source -> pcAct_open_storage_settings(msg, data, source) },
    "file_delete" to { msg, data, source -> pcAct_file_delete(msg, data, source) },
    "file_rename" to { msg, data, source -> pcAct_file_rename(msg, data, source) },
    "file_mkdir" to { msg, data, source -> pcAct_file_mkdir(msg, data, source) },
    "file_copy" to { msg, data, source -> pcAct_file_copy(msg, data, source) },
    "send_file_request" to { msg, data, source -> pcAct_send_file_request(msg, data, source) },
    "screenshot_request" to { msg, data, source -> pcAct_screenshot_request(msg, data, source) },
    "app_uninstall_request" to { msg, data, source -> pcAct_app_uninstall_request(msg, data, source) },
    "app_apk_request" to { msg, data, source -> pcAct_app_apk_request(msg, data, source) },
    "open_url" to { msg, data, source -> pcAct_open_url(msg, data, source) },
    "url_history_sync" to { msg, data, source -> pcAct_url_history_sync(msg, data, source) },
    "screenshot_saved" to { msg, data, source -> pcAct_screenshot_saved(msg, data, source) },
    "camera_switch" to { msg, data, source -> pcAct_camera_switch(msg, data, source) },
    "mirror_start" to { msg, data, source -> pcAct_mirror_start(msg, data, source) },
    "mirror_set_video" to { msg, data, source -> pcAct_mirror_set_video(msg, data, source) },
    "mirror_stop" to { msg, data, source -> pcAct_mirror_stop(msg, data, source) },
    "camera_start" to { msg, data, source -> pcAct_camera_start(msg, data, source) },
    "camera_stop" to { msg, data, source -> pcAct_camera_stop(msg, data, source) },
    "audio_start" to { msg, data, source -> pcAct_audio_start(msg, data, source) },
    "audio_stop" to { msg, data, source -> pcAct_audio_stop(msg, data, source) },
    "pc_stream_start" to { msg, data, source -> pcAct_pc_stream_start(msg, data, source) },
    "pc_stream_stop" to { msg, data, source -> pcAct_pc_stream_stop(msg, data, source) },
    "screen_touch" to { msg, data, source -> pcAct_screen_touch(msg, data, source) },
    "screen_swipe2" to { msg, data, source -> pcAct_screen_swipe2(msg, data, source) },
    "media_info" to { msg, data, source -> pcAct_media_info(msg, data, source) },
    "install_apk" to { msg, data, source -> pcAct_install_apk(msg, data, source) },
    "notification_action" to { msg, data, source -> pcAct_notification_action(msg, data, source) },
    "file_accept" to { msg, data, source -> pcAct_file_accept(msg, data, source) },
    "file_reject" to { msg, data, source -> pcAct_file_reject(msg, data, source) },
    "file_conflict" to { msg, data, source -> pcAct_file_conflict(msg, data, source) },
    "transfer_control" to { msg, data, source -> pcAct_transfer_control(msg, data, source) },
)

internal fun ConnectionManager.dispatchPcAction(msg: JsonObject) {
    val data = msg["data"]?.jsonObject ?: return
    val action = data["action"]?.jsonPrimitive?.contentOrNull ?: return
    val source = msg["source"]?.jsonPrimitive?.contentOrNull ?: ""
    PC_ACTIONS[action]?.invoke(this, msg, data, source)
}

internal fun ConnectionManager.pcAct_pc_status(msg: JsonObject, data: JsonObject, source: String) {
    // 2026-10-24：电脑端是否具备 adb（决定手机页「scrcpy 投屏」按钮能否点）
    try {
        data["adb_ok"]?.jsonPrimitive?.booleanOrNull?.let { pcAdbOkState = it }
    } catch (_: Exception) {
    }
    // 电脑端状态：CPU / 内存 / 累计上传 / 累计下载。
    // 手机端主页「电脑状态」四宫格消费 _pcStatus 这个流。
    val cpu = data["cpu"]?.jsonPrimitive?.floatOrNull ?: 0f
    val mem = data["memory"]?.jsonPrimitive?.floatOrNull ?: 0f
    val sent = data["net_sent"]?.jsonPrimitive?.longOrNull ?: 0L
    val recv = data["net_recv"]?.jsonPrimitive?.longOrNull ?: 0L
    _pcStatus.value = PcStatus(cpu, mem, sent, recv, System.currentTimeMillis())
    lastPcCpuAt = System.currentTimeMillis()
}

internal fun ConnectionManager.pcAct_clipboard(msg: JsonObject, data: JsonObject, source: String) {
    if (source == "phone") {
        Log.i(TAG, "忽略本机回环剪贴板")
        return
    }
    val txt = data["txt"]?.jsonPrimitive?.contentOrNull ?: ""
    if (txt.isNotEmpty()) {
        // 防止电脑旧内容覆盖手机新复制的内容：
        // 读取当前手机剪贴板，如果与 lastClipboardContent 不同，说明用户在手机上复制了新内容
        val currentPhoneClip = try {
            val cm = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
        } catch (e: Exception) { null }
        if (currentPhoneClip != null && currentPhoneClip != lastClipboardContent) {
            // 用户在手机上复制了新内容，不覆盖；同步追踪值避免后续推送全部被拒
            Log.d(TAG, "手机剪贴板有新内容，忽略电脑推送: lastKnown=$lastClipboardContent, current=$currentPhoneClip")
            lastClipboardContent = currentPhoneClip
            lastClipboardTimestamp = System.currentTimeMillis()
            return
        }
        if (txt != lastClipboardContent) {
            setClipboardContent(txt)
            _receivedClipboard.value = txt
            addClipboardHistory(txt, "pc")
        }
    }
}

internal fun ConnectionManager.pcAct_clipboard_favorite(msg: JsonObject, data: JsonObject, source: String) {
    // save.md 功能23：电脑端收藏变更同步到手机
    val content = data["content"]?.jsonPrimitive?.contentOrNull ?: ""
    val favorite = data["favorite"]?.jsonPrimitive?.booleanOrNull ?: false
    if (content.isNotEmpty()) {
        applySyncedFavorite(content, favorite)
    }
}

internal fun ConnectionManager.pcAct_txt(msg: JsonObject, data: JsonObject, source: String) {
    val txt = data["txt"]?.jsonPrimitive?.contentOrNull ?: ""
    val filename = data["filename"]?.jsonPrimitive?.contentOrNull ?: ""
    if (txt.isNotEmpty()) {
        lastReceivedText = Pair(filename, txt)
        scope.launch { _receivedText.emit(Pair(filename, txt)) }
        // Task 12: 如果应用不在前台，发送系统通知提示用户
        val ctx = context
        if (ctx != null && !isAppInForeground(ctx)) {
            showTextReceivedNotification(ctx, filename, txt)
        }
    }
}

internal fun ConnectionManager.pcAct_cmd(msg: JsonObject, data: JsonObject, source: String) {
    val cmd = data["cmd"]?.jsonPrimitive?.contentOrNull ?: ""
    handleCommand(cmd, data)
}

internal fun ConnectionManager.pcAct_pc_audio_conflict(msg: JsonObject, data: JsonObject, source: String) {
    // 与电脑端「试听手机声音」互斥（同时开会啸叫）：电脑端否决，停止手机端收听
    MainActivity.instance?.stopPcAudioListening()
    context?.let {
        Toast.makeText(it, "电脑端正在试听手机声音，已停止电脑声音收听（避免啸叫）", Toast.LENGTH_LONG).show()
    }
}

internal fun ConnectionManager.pcAct_send_file_head(msg: JsonObject, data: JsonObject, source: String) {
    val fileName = data["file_name"]?.jsonPrimitive?.contentOrNull ?: "unknown"
    val fileSize = data["file_size"]?.jsonPrimitive?.longOrNull ?: 0L
    val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
    Log.i(TAG, "收到send_file_head: name=$fileName, size=$fileSize, id=$fileId, channel=${_currentChannel.value}")
    LogUtil.connI("收到 send_file_head: $fileName($fileSize B) id=$fileId ch=${_currentChannel.value}")
    // 新传输开始：清掉上一次传输遗留的暂停/取消状态，
    // 否则上次"暂停后没恢复"会把这次 UI 永久卡在「已暂停(对端)」
    cancelTransferStallWatchdog()   // 旧传输的自愈 watchdog 别残留
    transferPaused = false
    fileTransferCancel = false
    _transferPausedFromPc.value = false
    receiveAutoRetry = 0   // 新文件：复位自动续传计数
    // 手机自己点名要的文件（远程文件管理 → 下载/下载并打开）：电脑端带了 auto_accept，
    // 直接开始接收，不再弹确认 —— 否则用户要切到文件传输页再点一次「开始下载」
    val autoAccept = data["auto_accept"]?.jsonPrimitive?.contentOrNull == "true"
    val openAfter = data["open_after"]?.jsonPrimitive?.contentOrNull == "true"
    // ⚠️ 2026-10-20：再加上**本机自己的「自动接收」开关**。
    //    两个来源取或：电脑端明确要求（auto_accept，仅"手机点名下载"用）
    //    + 用户在文件传输页开的自动接收。
    //    电脑端右键「发送到手机」现在不再强行带 auto_accept，
    //    所以要不要点「开始下载」完全由本机这个开关决定。
    val autoReceive = autoAccept || isAutoReceiveEnabled()
    if (autoReceive) {
        if (openAfter) autoOpenAfterReceiveFileId = fileId
        Log.i(TAG, "自动接收（auto_accept=$autoAccept / 本机开关=${isAutoReceiveEnabled()}）: $fileName")
        startReceiveFile(fileId, fileName, fileSize)
    } else {
        // S4: 先显示通知（带"开始下载"按钮），不自动开始下载
        showFileReceiveNotification(fileId, fileName, fileSize)
        // 同时发射 pending 事件，通知 app UI 更新
        _pendingFileReceive.tryEmit(PendingFileTransfer(fileId, fileName, fileSize))
    }
}

internal fun ConnectionManager.pcAct_file_complete(msg: JsonObject, data: JsonObject, source: String) {
    val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
    ackTracker.remove(fileId)
    completeFileReceive(fileId)
}

internal fun ConnectionManager.pcAct_app_list_request(msg: JsonObject, data: JsonObject, source: String) {
    handleAppListRequest()
}

internal fun ConnectionManager.pcAct_file_list_request(msg: JsonObject, data: JsonObject, source: String) {
    val path = data["path"]?.jsonPrimitive?.contentOrNull ?: "/"
    handleFileListRequest(path)
}

internal fun ConnectionManager.pcAct_open_storage_settings(msg: JsonObject, data: JsonObject, source: String) {
    // PC 端用户手动点击「授予存储权限」时才跳转，绝不自动跳转
    val ctx = context
    if (ctx != null) {
        Log.i(TAG, "收到 open_storage_settings，跳转存储权限设置页")
        openStorageSettings(ctx)
    }
}

internal fun ConnectionManager.pcAct_file_delete(msg: JsonObject, data: JsonObject, source: String) {
    val path = data["path"]?.jsonPrimitive?.contentOrNull ?: return
    val isDir = data["is_dir"]?.jsonPrimitive?.booleanOrNull ?: false
    handleFileDelete(path, isDir)
}

internal fun ConnectionManager.pcAct_file_rename(msg: JsonObject, data: JsonObject, source: String) {
    val oldPath = data["old_path"]?.jsonPrimitive?.contentOrNull ?: return
    val newPath = data["new_path"]?.jsonPrimitive?.contentOrNull ?: return
    handleFileRename(oldPath, newPath)
}

internal fun ConnectionManager.pcAct_file_mkdir(msg: JsonObject, data: JsonObject, source: String) {
    val path = data["path"]?.jsonPrimitive?.contentOrNull ?: return
    handleFileMkdir(path)
}

internal fun ConnectionManager.pcAct_file_copy(msg: JsonObject, data: JsonObject, source: String) {
    val src = data["src"]?.jsonPrimitive?.contentOrNull ?: return
    val dst = data["dst"]?.jsonPrimitive?.contentOrNull ?: return
    val isDir = data["is_dir"]?.jsonPrimitive?.booleanOrNull ?: false
    handleFileCopy(src, dst, isDir)
}

internal fun ConnectionManager.pcAct_send_file_request(msg: JsonObject, data: JsonObject, source: String) {
    val path = data["path"]?.jsonPrimitive?.contentOrNull ?: return
    handleSendFileRequest(path)
}

internal fun ConnectionManager.pcAct_screenshot_request(msg: JsonObject, data: JsonObject, source: String) {
    triggerScreenshot()
}

internal fun ConnectionManager.pcAct_app_uninstall_request(msg: JsonObject, data: JsonObject, source: String) {
    val pkg = data["package"]?.jsonPrimitive?.contentOrNull ?: return
    handleAppUninstallRequest(pkg)
}

internal fun ConnectionManager.pcAct_app_apk_request(msg: JsonObject, data: JsonObject, source: String) {
    val pkg = data["package"]?.jsonPrimitive?.contentOrNull ?: return
    handleAppApkRequest(pkg)
}

internal fun ConnectionManager.pcAct_open_url(msg: JsonObject, data: JsonObject, source: String) {
    val url = data["url"]?.jsonPrimitive?.contentOrNull ?: ""
    val openInVia = data["open_in_via"]?.jsonPrimitive?.booleanOrNull ?: false
    // Task 4.3：收到电脑推送的 URL 时，发射到 receivedUrl 流，供 UI 加入历史记录
    if (url.isNotEmpty()) {
        scope.launch { _receivedUrl.emit(url) }
    }
    openUrlOnDevice(url, openInVia)
}

internal fun ConnectionManager.pcAct_url_history_sync(msg: JsonObject, data: JsonObject, source: String) {
    // 电脑端发来 URL 历史用于同步
    val historyArr = data["history"]?.jsonArray
    if (historyArr != null) {
        val historyList = mutableListOf<Map<String, Any>>()
        for (item in historyArr) {
            val obj = item.jsonObject
            val url = obj["url"]?.jsonPrimitive?.contentOrNull ?: ""
            val direction = obj["direction"]?.jsonPrimitive?.contentOrNull ?: ""
            val timestamp = obj["timestamp"]?.jsonPrimitive?.longOrNull ?: 0L
            if (url.isNotEmpty()) {
                historyList.add(mapOf("url" to url, "direction" to direction, "timestamp" to timestamp))
            }
        }
        if (historyList.isNotEmpty()) {
            scope.launch { _urlHistorySync.emit(historyList) }
        }
    }
}

internal fun ConnectionManager.pcAct_screenshot_saved(msg: JsonObject, data: JsonObject, source: String) {
    val screenshotMsg = data["message"]?.jsonPrimitive?.contentOrNull ?: "截图已保存到电脑"
    scope.launch { _screenshotResult.emit(screenshotMsg) }
}

internal fun ConnectionManager.pcAct_camera_switch(msg: JsonObject, data: JsonObject, source: String) {
    // 电脑端请求切换手机前后摄像头
    scope.launch { _cameraSwitchRequest.emit(Unit) }
}

// ===== 电脑端以顶层 action 发送的投屏/摄像头控制指令（S5/S8a/S8c）=====
// 与 handleCommand 中的 cmd 处理对齐，保证 send_action 与 send_command 两种编码都能触发
internal fun ConnectionManager.pcAct_mirror_start(msg: JsonObject, data: JsonObject, source: String) {
    // 电脑端点「手机投屏到电脑」：把电脑自己的投屏地址一起带下来
    _mirrorCommand.tryEmit(MirrorCommand(
        "start",
        data["mirror_ip"]?.jsonPrimitive?.contentOrNull,
        data["mirror_port"]?.jsonPrimitive?.intOrNull,
        // 2026-10-23：电脑端两个下拉（投屏方式 / 音频质量）随命令下发，
        // 手机端收到后先写进 prefs，再按新档位启动投屏。
        data["mode"]?.jsonPrimitive?.intOrNull,
        data["audio"]?.jsonPrimitive?.intOrNull
    ))
}

internal fun ConnectionManager.pcAct_mirror_set_video(msg: JsonObject, data: JsonObject, source: String) {
    // 2026-10-24（两级回退）：adb/scrcpy 连不上时，电脑端发这个让手机
    // **恢复画面采集**，退回最开始那套自研投屏（VirtualDisplay → 硬编/JPEG → /upload）。
    // 只写 prefs；如果服务在跑，再发 restart 让它重建虚拟屏。
    val on = (data["on"]?.jsonPrimitive?.intOrNull ?: 0) == 1
    try {
        context?.let { PhoneHubMirrorService.setCaptureVideo(it, on) }
        android.util.Log.i("PhoneHubMirror", "[投屏] 画面采集(自研回退) = " + on)
    } catch (_: Exception) {
    }
    // 不管服务是否在跑都发 restart：MainActivity 那边会按真实状态决定
    // "重启服务"还是"直接开始"，这样切换画面采集一定能生效。
    try {
        _mirrorCommand.tryEmit(MirrorCommand("restart"))
    } catch (_: Exception) {
    }
}

internal fun ConnectionManager.pcAct_mirror_stop(msg: JsonObject, data: JsonObject, source: String) {
    _mirrorCommand.tryEmit(MirrorCommand("stop"))
}

internal fun ConnectionManager.pcAct_camera_start(msg: JsonObject, data: JsonObject, source: String) {
    _cameraPushCommand.tryEmit(CameraPushCommand("start"))
}

internal fun ConnectionManager.pcAct_camera_stop(msg: JsonObject, data: JsonObject, source: String) {
    _cameraPushCommand.tryEmit(CameraPushCommand("stop"))
}

// ===== 声音传输控制（S6）：电脑端"开始/停止声音传输"按钮 ====
// 电脑端点击后通知手机端双向启动声音（手机→电脑上传 + 电脑→手机拉取播放）
internal fun ConnectionManager.pcAct_audio_start(msg: JsonObject, data: JsonObject, source: String) {
    _audioControl.tryEmit(AudioControlCommand("start"))
}

internal fun ConnectionManager.pcAct_audio_stop(msg: JsonObject, data: JsonObject, source: String) {
    _audioControl.tryEmit(AudioControlCommand("stop"))
}

// ===== 电脑→手机画面推流控制（功能7）：电脑端点「推流电脑画面到手机」后通知手机拉取 ====
internal fun ConnectionManager.pcAct_pc_stream_start(msg: JsonObject, data: JsonObject, source: String) {
    // 手机端启动轮询拉取电脑画面 JPEG（save.md 功能7），controlMode=true 支持反向点击
    startPcFramePolling(controlMode = true)
}

internal fun ConnectionManager.pcAct_pc_stream_stop(msg: JsonObject, data: JsonObject, source: String) {
    stopPcFramePolling()
}

internal fun ConnectionManager.pcAct_screen_touch(msg: JsonObject, data: JsonObject, source: String) {
    // 电脑端远程控制手机屏幕（归一化坐标）
    val x = data["x"]?.jsonPrimitive?.floatOrNull
    if (x == null) {
        LogUtil.connE("screen_touch 缺少 x 坐标，跳过处理")
    } else {
        val y = data["y"]?.jsonPrimitive?.floatOrNull
        if (y == null) {
            LogUtil.connE("screen_touch 缺少 y 坐标，跳过处理")
        } else {
            val op = data["op"]?.jsonPrimitive?.contentOrNull ?: "click"
            val offx = data["offx"]?.jsonPrimitive?.intOrNull ?: 0
            val offy = data["offy"]?.jsonPrimitive?.intOrNull ?: 0
            LogUtil.connI("收到screen_touch命令: x=$x, y=$y, op=$op, off=($offx,$offy), 通道=$currentChannel")
            performScreenTouch(x, y, op, offx = offx, offy = offy)
        }
    }
}

internal fun ConnectionManager.pcAct_screen_swipe2(msg: JsonObject, data: JsonObject, source: String) {
    // 两点滑动：PC 右键点两个位置 = 从第一点滑到第二点
    val x1 = data["x1"]?.jsonPrimitive?.floatOrNull
    val y1 = data["y1"]?.jsonPrimitive?.floatOrNull
    val x2 = data["x2"]?.jsonPrimitive?.floatOrNull
    val y2 = data["y2"]?.jsonPrimitive?.floatOrNull
    if (x1 == null || y1 == null || x2 == null || y2 == null) {
        LogUtil.connE("screen_swipe2 缺少坐标，跳过")
    } else {
        val ms = data["ms"]?.jsonPrimitive?.intOrNull ?: 400
        val offx = data["offx"]?.jsonPrimitive?.intOrNull ?: 0
        val offy = data["offy"]?.jsonPrimitive?.intOrNull ?: 0
        performScreenTouch(x1, y1, "swipe2", x2, y2, ms, offx, offy)
    }
}

internal fun ConnectionManager.pcAct_media_info(msg: JsonObject, data: JsonObject, source: String) {
    val title = data["title"]?.jsonPrimitive?.contentOrNull ?: ""
    val artist = data["artist"]?.jsonPrimitive?.contentOrNull ?: ""
    val thumbnailB64 = data["thumbnail"]?.jsonPrimitive?.contentOrNull ?: ""
    _mediaInfo.value = if (artist.isNotEmpty()) "$title - $artist" else title.ifEmpty { "未检测到媒体播放" }
    // 供电脑声音媒体通知使用
    pcMediaTitle = title.ifEmpty { "未检测到媒体播放" }
    pcMediaArtist = if (artist.isNotEmpty()) artist else "电脑声音播放"
    // 注意：pcMediaPlaying 表示「手机端是否正在收听」，由用户在网页/通知里控制，
    // 不随电脑端媒体自身的播放/暂停状态改变，避免退出界面后通知按钮含义错乱。
    // 解析封面图 Base64
    if (thumbnailB64.isNotEmpty()) {
        try {
            val coverBytes = android.util.Base64.decode(thumbnailB64, android.util.Base64.DEFAULT)
            _mediaThumbnail.value = coverBytes
            pcMediaCover = coverBytes
        } catch (e: Exception) {
            _mediaThumbnail.value = null
            pcMediaCover = null
        }
    } else {
        _mediaThumbnail.value = null
        pcMediaCover = null
    }
    if (pcMediaNotifShown) updatePcMediaNotification()
}

internal fun ConnectionManager.pcAct_install_apk(msg: JsonObject, data: JsonObject, source: String) {
    // 电脑端发送APK安装命令，手机自动安装
    val path = data["path"]?.jsonPrimitive?.contentOrNull ?: ""
    if (path.isNotEmpty()) {
        autoInstallApk(path)
    }
}

internal fun ConnectionManager.pcAct_notification_action(msg: JsonObject, data: JsonObject, source: String) {
    // 执行通知功能按钮（通过PendingIntent发送）
    val pkg = data["package"]?.jsonPrimitive?.contentOrNull ?: return
    val actionTitle = data["action_title"]?.jsonPrimitive?.contentOrNull ?: ""
    // 快捷回复：电脑端把输入的文字带过来（reply_text）
    val replyText = data["reply_text"]?.jsonPrimitive?.contentOrNull
    // 查找缓存的通知actions，找到匹配的PendingIntent并send
    val notif = _notifications.replayCache.findLast {
        it.packageName == pkg && it.actions.any { a -> a.title == actionTitle }
    }
    val foundAction = notif?.actions?.find { it.title == actionTitle }
    if (foundAction?.actionIntent != null) {
        try {
            val ris = foundAction.remoteInputs
            if (!replyText.isNullOrEmpty() && !ris.isNullOrEmpty()) {
                // 快捷回复必须把文本塞进 RemoteInput 再 send，否则对方收到的是空回复。
                // 用 RemoteInput.addResultsToIntent 构造结果 Intent，再随 PendingIntent 发出。
                val fillIn = Intent()
                val bundle = android.os.Bundle()
                for (ri in ris) {
                    bundle.putCharSequence(ri.resultKey, replyText)
                }
                android.app.RemoteInput.addResultsToIntent(ris, fillIn, bundle)
                foundAction.actionIntent.send(context, 0, fillIn)
                LogUtil.connI("通知快捷回复已发送: pkg=$pkg action=$actionTitle 文本长度=${replyText.length}")
            } else {
                foundAction.actionIntent.send()
                Log.i(TAG, "通知快捷操作已执行: pkg=$pkg action=$actionTitle")
            }
        } catch (e: Exception) {
            Log.e(TAG, "notification action send failed", e)
            LogUtil.connE("通知快捷操作失败: pkg=$pkg action=$actionTitle", e)
            // 回退：打开应用
            val launchIntent = context?.packageManager?.getLaunchIntentForPackage(pkg)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context?.startActivity(launchIntent)
            }
        }
    } else {
        Log.w(TAG, "未找到通知快捷操作: pkg=$pkg action=$actionTitle, cache size=${_notifications.replayCache.size}")
        // 回退到打开应用
        val launchIntent = context?.packageManager?.getLaunchIntentForPackage(pkg)
        if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context?.startActivity(launchIntent)
        }
    }
}

internal fun ConnectionManager.pcAct_file_accept(msg: JsonObject, data: JsonObject, source: String) {
    // PC 确认接收文件，触发待发送文件实际上传
    val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
    val resolvedName = data["resolved_name"]?.jsonPrimitive?.contentOrNull ?: ""
    Log.i(TAG, "收到 file_accept: fileId=$fileId, resolvedName=$resolvedName")
    val pending = pendingSend
    if (pending != null && pending.fileId == fileId) {
        // 记下发送源（文件路径或 content Uri）：上传完成发射 CompletedTransfer 时
        // resumeInfo 只在续传场景非空，普通发送从这里补 —— 否则传输历史里
        // 发送记录 localPath 恒为空，缩略图/长按重传全废（2026-10-05 修）
        lastSendSource = pending.file?.absolutePath ?: pending.uri?.toString() ?: ""
        pending.deferred.complete(true)
    } else {
        Log.w(TAG, "file_accept: 没有匹配的 pendingSend (fileId=$fileId)")
    }
}

internal fun ConnectionManager.pcAct_file_reject(msg: JsonObject, data: JsonObject, source: String) {
    // PC 拒绝接收文件（重名跳过等），取消待发送
    val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
    val reason = data["reason"]?.jsonPrimitive?.contentOrNull ?: ""
    Log.i(TAG, "收到 file_reject: fileId=$fileId, reason=$reason")
    val pending = pendingSend
    if (pending != null && pending.fileId == fileId) {
        pending.deferred.complete(false)
    }
    _fileTransferProgress.value = null
}

internal fun ConnectionManager.pcAct_file_conflict(msg: JsonObject, data: JsonObject, source: String) {
    // 电脑检测到文件冲突，请手机端弹窗询问用户如何处理 - 按S3要求
    val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
    val fileName = data["file_name"]?.jsonPrimitive?.contentOrNull ?: ""
    val fileSize = data["file_size"]?.jsonPrimitive?.longOrNull ?: 0L
    val existingFile = data["existing_file"]?.jsonPrimitive?.contentOrNull ?: ""
    Log.i(TAG, "收到文件冲突通知: fileId=$fileId, fileName=$fileName, existing=$existingFile")
    
    // S3: 同时显示通知和软件内弹窗（双重通知）
    showFileConflictNotification(fileId, fileName, fileSize, existingFile)
    
    // 在主线程显示对话框
    val ctx = context ?: run {
        Log.w(TAG, "无上下文，无法显示冲突对话框")
        return@pcAct_file_conflict
    }
    val handler = android.os.Handler(Looper.getMainLooper())
    handler.post {
        try {
            val alertBuilder = androidx.appcompat.app.AlertDialog.Builder(ctx)
            alertBuilder.setTitle("文件冲突")
            alertBuilder.setMessage("接收目录已存在同名文件:\n$existingFile\n\n请选择处理方式:")
            
            // S3选项：覆盖原有文件、添加编号接收、取消接收
            var choiceSelected = false
            val choices = arrayOf("覆盖原有文件", "添加编号接收", "取消接收")
            alertBuilder.setItems(choices) { _, which ->
                when (which) {
                    0 -> { // 覆盖原有文件
                        sendConflictResponse(fileId, "overwrite", "")
                        choiceSelected = true
                    }
                    1 -> { // 添加编号接收
                        // 自动添加编号后缀，如 a_1.txt
                        val newFileName = generateNumberedFileName(fileName, existingFile)
                        sendConflictResponse(fileId, "rename", newFileName)
                        choiceSelected = true
                    }
                    2 -> { // 取消接收
                        sendConflictResponse(fileId, "skip", "")
                        choiceSelected = true
                    }
                }
                if (choiceSelected) {
                    cancelFileConflictNotification(fileId)
                }
            }
            val dialog = alertBuilder.create()
            // 设置取消按钮行为 - 取消则视为跳过
            dialog.setOnCancelListener {
                if (!choiceSelected) {
                    sendConflictResponse(fileId, "skip", "")
                    cancelFileConflictNotification(fileId)
                }
            }
            dialog.show()
        } catch (e: Exception) {
            Log.e(TAG, "显示冲突对话框失败", e)
            // 超时或错误时默认跳过
            CoroutineScope(Dispatchers.IO).launch {
                sendConflictResponse(fileId, "skip", "")
                cancelFileConflictNotification(fileId)
            }
        }
    }
}

internal fun ConnectionManager.pcAct_transfer_control(msg: JsonObject, data: JsonObject, source: String) {
    // PC 发来的传输控制（pause/resume/cancel）
    val ctrl = data["ctrl"]?.jsonPrimitive?.contentOrNull ?: ""
    val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
    Log.i(TAG, "收到 transfer_control: ctrl=$ctrl, fileId=$fileId")
    when (ctrl) {
        "pause" -> {
            cancelTransferStallWatchdog()   // 用户主动暂停，停掉自愈 watchdog
            fileTransferCancel = true
            transferPaused = true
            try { currentConn?.disconnect() } catch (e: Exception) {}
            _transferPausedFromPc.value = true
        }
        "resume" -> {
            cancelTransferStallWatchdog()   // 对端主动恢复，停掉自愈 watchdog（防止 30s 后误杀新传输）
            transferPaused = false
            fileTransferCancel = false
            // 断点续传：用 resumeInfo 中保存的信息和 offset 继续传输
            val info = resumeInfo
            if (info != null) {
                Log.i(TAG, "transfer_control resume: 断点续传 offset=${info.resumeOffset}")
                scope.launch {
                    when {
                        info.file != null -> sendFileWifi(info.fileId, info.file, info.fileSize)
                        info.uri != null -> sendFileWifiFromUri(info.fileId, info.uri, info.fileName, info.fileSize)
                        else -> {
                            // PC→手机方向：重新触发下载（会从 .progress 读取 offset）
                            startReceiveFile(info.fileId, info.fileName, info.fileSize)
                        }
                    }
                }
            } else {
                Log.w(TAG, "transfer_control resume: 没有 resumeInfo，无法恢复")
            }
            _transferPausedFromPc.value = false
        }
        "cancel" -> {
            cancelTransferStallWatchdog()   // 对端取消，停掉自愈 watchdog
            fileTransferCancel = true
            transferPaused = false
            _transferPausedFromPc.value = false
            try { currentConn?.disconnect() } catch (e: Exception) {}
            sendJob?.cancel()
            receiveJob?.cancel()
            resumeInfo = null
            pendingSend = null
            _fileTransferProgress.value = null
            cancelFileTransferNotification()
            scope.launch { _transferCancelledFromPc.emit(fileId) }
        }
    }
}
