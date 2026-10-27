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

    internal fun ConnectionManager.handlePcMessage(msg: JsonObject) {
        val data = msg["data"]?.jsonObject ?: return
        val action = data["action"]?.jsonPrimitive?.contentOrNull ?: return
        val source = msg["source"]?.jsonPrimitive?.contentOrNull ?: ""

        when (action) {
            "pc_status" -> {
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
            "clipboard" -> {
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
            "clipboard_favorite" -> {
                // save.md 功能23：电脑端收藏变更同步到手机
                val content = data["content"]?.jsonPrimitive?.contentOrNull ?: ""
                val favorite = data["favorite"]?.jsonPrimitive?.booleanOrNull ?: false
                if (content.isNotEmpty()) {
                    applySyncedFavorite(content, favorite)
                }
            }
            "txt" -> {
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
            "cmd" -> {
                val cmd = data["cmd"]?.jsonPrimitive?.contentOrNull ?: ""
                handleCommand(cmd, data)
            }
            "pc_audio_conflict" -> {
                // 与电脑端「试听手机声音」互斥（同时开会啸叫）：电脑端否决，停止手机端收听
                MainActivity.instance?.stopPcAudioListening()
                context?.let {
                    Toast.makeText(it, "电脑端正在试听手机声音，已停止电脑声音收听（避免啸叫）", Toast.LENGTH_LONG).show()
                }
            }
            "send_file_head" -> {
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
            "file_complete" -> {
                val fileId = data["file_id"]?.jsonPrimitive?.contentOrNull ?: ""
                ackTracker.remove(fileId)
                completeFileReceive(fileId)
            }
            "app_list_request" -> {
                handleAppListRequest()
            }
            "file_list_request" -> {
                val path = data["path"]?.jsonPrimitive?.contentOrNull ?: "/"
                handleFileListRequest(path)
            }
            "open_storage_settings" -> {
                // PC 端用户手动点击「授予存储权限」时才跳转，绝不自动跳转
                val ctx = context
                if (ctx != null) {
                    Log.i(TAG, "收到 open_storage_settings，跳转存储权限设置页")
                    openStorageSettings(ctx)
                }
            }
            "file_delete" -> {
                val path = data["path"]?.jsonPrimitive?.contentOrNull ?: return
                val isDir = data["is_dir"]?.jsonPrimitive?.booleanOrNull ?: false
                handleFileDelete(path, isDir)
            }
            "file_rename" -> {
                val oldPath = data["old_path"]?.jsonPrimitive?.contentOrNull ?: return
                val newPath = data["new_path"]?.jsonPrimitive?.contentOrNull ?: return
                handleFileRename(oldPath, newPath)
            }
            "file_mkdir" -> {
                val path = data["path"]?.jsonPrimitive?.contentOrNull ?: return
                handleFileMkdir(path)
            }
            "file_copy" -> {
                val src = data["src"]?.jsonPrimitive?.contentOrNull ?: return
                val dst = data["dst"]?.jsonPrimitive?.contentOrNull ?: return
                val isDir = data["is_dir"]?.jsonPrimitive?.booleanOrNull ?: false
                handleFileCopy(src, dst, isDir)
            }
            "send_file_request" -> {
                val path = data["path"]?.jsonPrimitive?.contentOrNull ?: return
                handleSendFileRequest(path)
            }
            "screenshot_request" -> {
                triggerScreenshot()
            }
            "app_uninstall_request" -> {
                val pkg = data["package"]?.jsonPrimitive?.contentOrNull ?: return
                handleAppUninstallRequest(pkg)
            }
            "app_apk_request" -> {
                val pkg = data["package"]?.jsonPrimitive?.contentOrNull ?: return
                handleAppApkRequest(pkg)
            }
            "open_url" -> {
                val url = data["url"]?.jsonPrimitive?.contentOrNull ?: ""
                val openInVia = data["open_in_via"]?.jsonPrimitive?.booleanOrNull ?: false
                // Task 4.3：收到电脑推送的 URL 时，发射到 receivedUrl 流，供 UI 加入历史记录
                if (url.isNotEmpty()) {
                    scope.launch { _receivedUrl.emit(url) }
                }
                openUrlOnDevice(url, openInVia)
            }
            "url_history_sync" -> {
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
            "screenshot_saved" -> {
                val screenshotMsg = data["message"]?.jsonPrimitive?.contentOrNull ?: "截图已保存到电脑"
                scope.launch { _screenshotResult.emit(screenshotMsg) }
            }
            "camera_switch" -> {
                // 电脑端请求切换手机前后摄像头
                scope.launch { _cameraSwitchRequest.emit(Unit) }
            }
            // ===== 电脑端以顶层 action 发送的投屏/摄像头控制指令（S5/S8a/S8c）=====
            // 与 handleCommand 中的 cmd 处理对齐，保证 send_action 与 send_command 两种编码都能触发
            "mirror_start" -> {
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
            "mirror_set_video" -> {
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
            "mirror_stop" -> {
                _mirrorCommand.tryEmit(MirrorCommand("stop"))
            }
            "camera_start" -> {
                _cameraPushCommand.tryEmit(CameraPushCommand("start"))
            }
            "camera_stop" -> {
                _cameraPushCommand.tryEmit(CameraPushCommand("stop"))
            }
            // ===== 声音传输控制（S6）：电脑端"开始/停止声音传输"按钮 ====
            // 电脑端点击后通知手机端双向启动声音（手机→电脑上传 + 电脑→手机拉取播放）
            "audio_start" -> {
                _audioControl.tryEmit(AudioControlCommand("start"))
            }
            "audio_stop" -> {
                _audioControl.tryEmit(AudioControlCommand("stop"))
            }
            // ===== 电脑→手机画面推流控制（功能7）：电脑端点「推流电脑画面到手机」后通知手机拉取 ====
            "pc_stream_start" -> {
                // 手机端启动轮询拉取电脑画面 JPEG（save.md 功能7），controlMode=true 支持反向点击
                startPcFramePolling(controlMode = true)
            }
            "pc_stream_stop" -> {
                stopPcFramePolling()
            }
            "screen_touch" -> {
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
            "screen_swipe2" -> {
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
            "media_info" -> {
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
            "install_apk" -> {
                // 电脑端发送APK安装命令，手机自动安装
                val path = data["path"]?.jsonPrimitive?.contentOrNull ?: ""
                if (path.isNotEmpty()) {
                    autoInstallApk(path)
                }
            }
            "notification_action" -> {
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
            "file_accept" -> {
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
            "file_reject" -> {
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
            "file_conflict" -> {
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
                    return@handlePcMessage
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
            "transfer_control" -> {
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
        }
    }

    /**
     * 把一条电脑指令的执行结果回执给电脑（#20）。
     *
     * **只走一条**已有上行路径：捎在 `action=phone_status` 的 `cmd_result` 字段里。
     * 为什么不再另发一条独立 `action=cmd_result`（2026-10-25 二次简化，media-panel 预审指出）：
     *   · 电脑端 `/api/cmd` 目前**没有** `cmd_result` 分支，独立消息会落到末尾 200、无人消费；
     *   · 控制面板早已连着 `phone_status_received`，piggyback 立刻生效，还省一半 HTTP 请求。
     * 若将来 bg-panel 在 connection_manager 里加了 `cmd_result_received` 信号 + 分支，
     * 只要在下面再补一条独立消息即可（结构就是 `{id,cmd,ok,msg}`）。
     *
     * @param reqId 请求 id。默认取当前指令的 id；异步重试路径要**显式传入进入时的快照**，
     *              否则期间若有新指令进来，id 会被覆盖 → PC 端把回执配到别的按钮上。
     */
    internal fun ConnectionManager.reportCmdResult(cmd: String, ok: Boolean, msg: String = "",
                                reqId: Int = currentPcReqId) {
        val id = reqId
        LogUtil.connI("[cmd_result] cmd=$cmd id=$id ok=$ok" + if (msg.isEmpty()) "" else " msg=$msg")
        val piggyback = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "phone_status")
                putJsonObject("cmd_result") {
                    put("id", id)
                    put("cmd", cmd)
                    put("ok", ok)
                    if (msg.isNotEmpty()) put("msg", msg)
                    put("ts", System.currentTimeMillis())
                }
            }
        }
        scope.launch { sendRaw(piggyback.toString()) }
    }

    /**
     * 执行一条「只有无障碍服务能做」的指令，并把结果回执给电脑。
     * 无障碍没连接时不再静默吞掉 —— 这是控制面板"点了没反应"的第一大来源。
     */
    internal fun ConnectionManager.runAccessibilityCmd(
        cmd: String,
        action: (PhoneHubAccessibilityService) -> Unit
    ) {
        val acc = PhoneHubAccessibilityService.instance
        if (acc == null) {
            LogUtil.connW("$cmd 失败：无障碍服务未连接")
            reportCmdResult(cmd, false, "无障碍服务未开启（手机设置→无障碍→PhoneHub）")
            return
        }
        try {
            action(acc)
            reportCmdResult(cmd, true)
        } catch (e: Throwable) {
            LogUtil.connW("$cmd 异常: ${e.javaClass.simpleName}: ${e.message}")
            reportCmdResult(cmd, false, e.message ?: e.javaClass.simpleName)
        }
    }

    internal fun ConnectionManager.hintImeOnce(ctx: Context, msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastImeHintAt < 8000) return
        lastImeHintAt = now
        try {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
            }
        } catch (_: Throwable) {
        }
    }

    /** 走 PhoneHub 输入法提交（特殊键/普通字符/整段文本）。返回 false = 输入法没绑定输入框。 */
    internal fun ConnectionManager.tryCommitViaIme(key: String): Boolean {
        val k = key.lowercase()
        val fNum = if (k.length == 2 && k[0] == 'f') k.substring(1).toIntOrNull() else null
        return when {
            fNum != null && fNum in 1..12 -> PhoneHubIME.commitFunctionKey(fNum)
            PhoneHubIME.commitKey(key) -> true
            PhoneHubIME.commitText(key) -> true
            else -> false
        }
    }

    /** 旧的无障碍兜底（只对原生 EditText 有效；微信 X5 WebView 等自绘框无效）。 */
    internal fun ConnectionManager.legacyKeyFallback(key: String, data: JsonObject) {
        val mods = data["mods"]?.jsonArray?.map { it.jsonPrimitive.contentOrNull ?: "" } ?: emptyList()
        PhoneHubAccessibilityService.instance?.performKeyInput(key, mods)
    }

    /**
     * 电脑键盘输入（#19 的核心）：**一律优先走自研 PhoneHub 输入法**，无论哪条投屏链路。
     *
     * 顺序：
     *   ① 输入法已绑定当前输入框 → 直接 commitText（全场景通用，含微信/浏览器）；
     *   ② 没绑定 → 幂等把 PhoneHubIME 设为默认输入法（需装机后 `pm grant WRITE_SECURE_SETTINGS`）：
     *        · 切成功/本来就是 → 等 150ms 让 InputConnection 重绑 → 重试 commitText；
     *        · 没权限 → 弹一次系统输入法选择器 + Toast 提示，并**回执 ok=false**（电脑端能看到原因）；
     *   ③ 仍不行 → 回落无障碍 SET_TEXT（原生输入框还能用），并把失败原因回执给电脑。
     * 全程不静默：每种结局都写日志 + 回执。
     */
    internal fun ConnectionManager.handleKeyInputFromPc(key: String, data: JsonObject) {
        // 异步重试路径要用"进入时"的 req_id 快照：期间若有新指令进来，
        // 共享字段 currentPcReqId 会被覆盖 → 回执会配到别的按钮上（media-panel 预审 P3-2）。
        val reqId = currentPcReqId
        // ① 输入法已绑定：直接提交
        if (tryCommitViaIme(key)) {
            reportCmdResult("key", true, "ime", reqId)
            return
        }
        val ctx = context
        if (ctx == null) {
            legacyKeyFallback(key, data)
            reportCmdResult("key", false, "context 为空，已回落无障碍", reqId)
            return
        }
        when (PhoneHubIME.ensureDefault(ctx)) {
            PhoneHubIME.Companion.EnsureResult.ALREADY -> {
                // ★ Round2 #5（2026-10-26）：已经是默认输入法但**当前没绑定输入框**时，
                //   以前第一拍就判失败。但用户实测"等 0.4s 再发一次就成功" →
                //   说明只是 InputConnection 重绑慢，不是真的不可用。
                //   现在：① 先请求系统重新绑定（requestShowSelf 会触发 onStartInput）
                //        ② 再走指数退避重试（150/300/600ms，总预算 ~1.05s）
                //        ③ 全部失败才回落无障碍 + 报错，并在 msg 里写清尝试次数与耗时。
                PhoneHubIME.tryRequestRebind()
                retryCommitViaImeAsync(
                    key, data, reqId, reason = "ime_default_not_bound",
                    firstDelayMs = 150L, maxRetries = 3
                )
            }
            PhoneHubIME.Companion.EnsureResult.SWITCHED -> {
                // 刚切过去：系统要重新绑定 IME，通常 150ms 起步、抖动时更久 → 同样走退避重试
                retryCommitViaImeAsync(
                    key, data, reqId, reason = "ime_switched",
                    firstDelayMs = 150L, maxRetries = 3
                )
            }
            PhoneHubIME.Companion.EnsureResult.NO_PERMISSION -> {
                hintImeOnce(ctx, "电脑键盘需要「PhoneHub 输入法」：请在弹出的列表里选它")
                PhoneHubIME.showPicker(ctx)
                legacyKeyFallback(key, data)
                // 2026-10-26（bg-panel P3 R6）：不再写死"已弹选择器" ——
                // showInputMethodPicker() 在 Service 上下文/无前台焦点时可能返回 true 但**什么都没弹**，
                // 写死会让用户以为是自己没看见。改成"已请求 + 手动兜底路径"。
                reportCmdResult(
                    "key", false,
                    "no_permission：未授予 WRITE_SECURE_SETTINGS，已请求弹出选择器；" +
                        "若没看到请到 设置 → 系统和更新 → 语言和输入法 里把「PhoneHub 输入法」设为默认"
                )
            }
            PhoneHubIME.Companion.EnsureResult.FAILED -> {
                hintImeOnce(ctx, "切换「PhoneHub 输入法」失败，请在系统设置里手动选择")
                legacyKeyFallback(key, data)
                reportCmdResult("key", false, "switch_failed：写默认输入法失败（个别 ROM 加固），已弹提示", reqId)
            }
        }
    }

    /**
     * ★ Round2 #5（2026-10-26）：**指数退避**重试 `commitText`。
     *
     * 为什么需要：切输入法后 `InputConnection` 重绑不是瞬时的（用户实测 0.4s 后重发就成功）：
     *   · 第 1 次等 150ms（覆盖常见机型）
     *   · 第 2 次再等 300ms（累计 450ms，覆盖用户实测的 0.4s）
     *   · 第 3 次再等 600ms（累计 1050ms，覆盖慢机/冷启动）
     * 总预算 ≈1.05s，仍在电脑端 3 秒"无响应"阈值内。全部失败才回落无障碍 + 报错。
     *
     * @param reason 进回执，便于区分"刚切过去"与"已是默认但没绑定"两种成因。
     */
    internal fun ConnectionManager.retryCommitViaImeAsync(
        key: String,
        data: JsonObject,
        reqId: Int,
        reason: String,
        firstDelayMs: Long,
        maxRetries: Int
    ) {
        scope.launch {
            var waitedMs = 0L
            var delayMs = firstDelayMs
            var attempt = 0
            while (attempt < maxRetries) {
                delay(delayMs)
                waitedMs += delayMs
                attempt++
                // 每一拍都顺手再请求一次重绑（幂等；某些 ROM 第一次 requestShowSelf 会被丢弃）
                if (attempt > 1) PhoneHubIME.tryRequestRebind()
                if (tryCommitViaIme(key)) {
                    Log.i("PhoneHubInput", "commit 成功: reason=$reason 第${attempt}次重试 累计${waitedMs}ms")
                    reportCmdResult(
                        "key", true,
                        "$reason：第${attempt}次重试成功（累计 ${waitedMs}ms）",
                        reqId
                    )
                    return@launch
                }
                delayMs *= 2   // 150 → 300 → 600
            }
            legacyKeyFallback(key, data)
            Log.w("PhoneHubInput", "commit 失败: reason=$reason 尝试${attempt}次 累计${waitedMs}ms")
            reportCmdResult(
                "key", false,
                "$reason：已重试 ${attempt} 次 / 共 ${waitedMs}ms 仍未绑定输入框" +
                    "（先在手机上点一下输入框，或确认「PhoneHub 输入法」是当前输入法）",
                reqId
            )
        }
    }

    internal fun ConnectionManager.handleCommand(cmd: String, data: JsonObject) {
        // 电脑端随指令下发的请求 id（控制面板「3 秒无回执」关联用；老版本电脑端不带 → -1）
        currentPcReqId = data["req_id"]?.jsonPrimitive?.intOrNull ?: -1
        when (cmd) {
            "media_play_pause", "media_prev", "media_next",
            "vol_up", "vol_down", "vol_mute" -> {
                val ok = sendMediaKey(cmd)
                reportCmdResult(
                    cmd, ok,
                    if (ok) "" else "手机没有可控制的媒体会话/音量通道（媒体键需要手机正在播放）"
                )
            }
            "set_volume" -> {
                val vol = data["volume"]?.jsonPrimitive?.intOrNull
                if (vol == null) {
                    reportCmdResult("set_volume", false, "缺少 volume 参数")
                } else {
                    val ok = setVolume(vol)
                    reportCmdResult("set_volume", ok, if (ok) "" else "设置媒体音量失败（AudioManager 拒绝）")
                }
            }
            "back" -> runAccessibilityCmd("back") { it.performBack() }
            "home" -> runAccessibilityCmd("home") { it.performHome() }
            "recents" -> runAccessibilityCmd("recents") { it.performRecents() }
            "cancel_notification" -> {
                // 电脑端右键菜单「在手机上删除」：功能10。
                // ⚠️ 这个分支**必须放在 handleCommand 里**（电脑端 send_command
                // 发的是 action="cmd"，由 handlePcMessage 转到这里）。
                // 我上一版误放在 handlePcMessage 的另一套 when(cmd) 里 ——
                // Kotlin 照样编译通过，但运行时永远走不到，表现为"点了没反应"。
                val key = data["key"]?.jsonPrimitive?.contentOrNull ?: ""
                val pkg = data["pkg"]?.jsonPrimitive?.contentOrNull ?: ""
                val tag = data["tag"]?.jsonPrimitive?.contentOrNull ?: ""
                val id = data["id"]?.jsonPrimitive?.intOrNull ?: 0
                LogUtil.connI("cancel_notification: pkg=$pkg key=$key id=$id")
                if (key.isNotEmpty()) {
                    NotificationListener.instance?.cancelNotificationByKey(key)
                } else if (pkg.isNotEmpty()) {
                    NotificationListener.instance?.cancelNotificationByKey("$pkg|$tag|$id")
                }
            }
            "open_notification" -> {
                // 电脑端单击通知卡片：语义与手机上下拉点通知一致 ——
                // **优先展开通知**（走 contentIntent 跳到对应页面），无则退回打开应用。
                val pkg = data["pkg"]?.jsonPrimitive?.contentOrNull ?: ""
                val key = data["key"]?.jsonPrimitive?.contentOrNull ?: ""
                LogUtil.connI("open_notification: pkg=$pkg key=$key")
                NotificationListener.instance?.openNotification(pkg, key)
                reportCmdResult(
                    "open_notification",
                    NotificationListener.instance != null,
                    if (NotificationListener.instance != null) "" else "通知使用权未开启"
                )
            }
            "get_now_playing" -> {
                // 电脑端控制面板打开时主动要一次（不等被动上报）——
                // 手机只在曲目/播放态变化时上报，可能几十秒都没有新消息。
                MediaWatcher.reportNow(force = true)
                reportCmdResult("get_now_playing", true)
            }
            "get_active_notifications" -> {
                // 电脑端「刷新」按钮：主动拉手机当前所有活动通知。
                // ⚠️ 2026-10-25 改（#20）：**无权限时不再自作主张跳到系统设置页** ——
                //    以前用户点"刷新"会被弹到设置页，看着像"面板把我踢走了"。
                //    现在回执 ok=false + 原因，由用户自己点「去授予」时才跳转。
                LogUtil.connI("get_active_notifications")
                val enabled = isNotificationListenerEnabled()
                if (enabled) {
                    NotificationListener.instance?.reportAllActiveNotifications()
                    reportCmdResult("get_active_notifications", true)
                } else {
                    LogUtil.connW("通知监听权限未开启，回执 no_notif_access（不再自动跳设置页）")
                    reportCmdResult("get_active_notifications", false, "no_notif_access：手机未授予通知使用权")
                }
            }
            "request_notif_permission" -> {
                // 电脑端「去授予」明确要求 → 跳转系统授权页（用户要求：直接跳过去）
                // ★ Round2 #3 配合（2026-10-26，bg-panel 反馈"闪一堆不知名窗口"）：
                //   PC 侧已做 3 秒冷却，手机端这里再加一道**2 秒节流**做双保险 ——
                //   同一条指令被连点/重试时只 startActivity 一次，避免反复弹系统设置页。
                //   （本分支没有任何"onResume 自动重放"逻辑：只在收到指令时跳一次。）
                val now = System.currentTimeMillis()
                val ctx = context
                if (ctx == null) {
                    reportCmdResult("request_notif_permission", false, "context 为空")
                } else if (now - lastNotifPermissionAt < NOTIF_PERMISSION_COOLDOWN_MS) {
                    val age = now - lastNotifPermissionAt
                    LogUtil.connI("request_notif_permission 已节流（${age}ms 内刚跳过），不重复弹设置页")
                    reportCmdResult(
                        "request_notif_permission", true,
                        "已跳过：${age}ms 前刚跳转过通知设置页（2 秒内不重复弹，避免「闪窗口」）"
                    )
                } else {
                    lastNotifPermissionAt = now
                    openNotificationSettings(ctx)
                    reportCmdResult("request_notif_permission", true, "已跳转手机的通知使用权设置页")
                }
            }
            "open_notifications_panel" -> runAccessibilityCmd("open_notifications_panel") {
                it.openNotifications()
            }
            "control_center" -> runAccessibilityCmd("control_center") {
                it.openQuickSettings()
            }
            "lock" -> runAccessibilityCmd("lock") { it.performGlobalLock() }
            "wake" -> runAccessibilityCmd("wake") { it.performWake() }
            "ime_switch" -> {
                // ★ Round2 #4（2026-10-26）：语义从「幂等切到 PhoneHubIME」改成**两态切换**。
                //   当前是 PhoneHubIME → 切回「切过来之前」的输入法（prefs 里记着）；
                //   当前不是           → 记住当前默认，再切到 PhoneHubIME。
                //   回执带 `to="phonehub"|"prev"` 和 `prev="<id>"`，电脑端据此把按钮文字改成
                //   「切换回原有输入法」/「切换到 PhoneHub 输入法」。
                //   失败仍不崩：no_permission / no_prev_ime / switch_failed 都给结构化原因 + 弹选择器。
                val ctx = context
                if (ctx == null) {
                    reportCmdResult("ime_switch", false, "context 为空")
                } else {
                    val r = PhoneHubIME.toggleDefault(ctx)
                    val prevPart = r.prev?.let { ";prev=$it" } ?: ""
                    when (r.error) {
                        null -> reportCmdResult(
                            "ime_switch", true,
                            "to=${r.to}$prevPart" +
                                if (r.to == "prev") "（已切回原有输入法）" else "（已切到 PhoneHub 输入法）"
                        )
                        "no_prev_ime" -> {
                            // 没有历史记录：不弹选择器（用户点一下"切换输入法"按钮再点一次即可），
                            // 但要给一句人话，否则 PC 只能显示一个错误码。
                            reportCmdResult(
                                "ime_switch", false,
                                "no_prev_ime：没有记录到切换前的输入法。请先在手机设置里选一次别的输入法，" +
                                    "再点一次本按钮（之后就能来回切了）$prevPart"
                            )
                        }
                        "no_permission" -> {
                            hintImeOnce(ctx, "请在列表里选择「PhoneHub 输入法」")
                            PhoneHubIME.showPicker(ctx)
                            reportCmdResult(
                                "ime_switch", false,
                                "no_permission：未授予 WRITE_SECURE_SETTINGS，已请求弹出选择器；" +
                                    "若没看到请到 设置 → 系统和更新 → 语言和输入法 里手动设置" +
                                    "（to=${r.to}$prevPart）"
                            )
                        }
                        else -> {
                            PhoneHubIME.showPicker(ctx)
                            reportCmdResult(
                                "ime_switch", false,
                                "${r.error}：写默认输入法失败（个别 ROM 加固），已请求弹出选择器；" +
                                    "若没看到请到 设置 → 系统和更新 → 语言和输入法 里手动选择" +
                                    "（to=${r.to}$prevPart）"
                            )
                        }
                    }
                }
            }
            "screenshot" -> {
                // 无投影时 triggerScreenshot 会在手机上拉起 ScreenshotActivity（用户会看到授权页），
                // 这里如实回执，避免"点了截图手机没反应"的错觉。
                val hasProj = getCachedMediaProjection() != null
                triggerScreenshot()
                reportCmdResult(
                    "screenshot", true,
                    if (hasProj) "" else "手机没有投屏授权，已弹出截图授权页（请在手机上确认）"
                )
            }
            "get_volume" -> {
                sendCurrentVolume()
                reportCmdResult("get_volume", true)
            }
            "key" -> {
                val key = data["key"]?.jsonPrimitive?.contentOrNull
                if (key == null) {
                    reportCmdResult("key", false, "缺少 key 参数")
                } else {
                    // #19：一律优先自研 PhoneHub 输入法（含自动切默认输入法 + 失败回执）
                    handleKeyInputFromPc(key, data)
                }
            }
            "camera_start" -> {
                // S8a: 请求开始摄像头推流（手机自动开始推送画面给电脑）
                _cameraPushCommand.tryEmit(CameraPushCommand("start"))
            }
            "camera_stop" -> {
                // S8a: 请求停止摄像头推流
                _cameraPushCommand.tryEmit(CameraPushCommand("stop"))
            }
            "mirror_start" -> {
                // S5: 电脑端请求开始手机投屏 — 手机自动进入权限授予界面并开始投屏
                // 电脑端会带上自己的投屏地址（mirror_ip / mirror_port）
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
            "mirror_set_video" -> {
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
            "mirror_stop" -> {
                // S5: 电脑端请求停止手机投屏
                _mirrorCommand.tryEmit(MirrorCommand("stop"))
            }
            "screen_click" -> {
                val x = data["x"]?.jsonPrimitive?.floatOrNull ?: return
                val y = data["y"]?.jsonPrimitive?.floatOrNull ?: return
                val op = data["op"]?.jsonPrimitive?.contentOrNull ?: "click"
                val offx = data["offx"]?.jsonPrimitive?.intOrNull ?: 0
                val offy = data["offy"]?.jsonPrimitive?.intOrNull ?: 0
                performScreenTouch(x, y, op, offx = offx, offy = offy)
            }
            "screen_swipe2" -> {
                val x1 = data["x1"]?.jsonPrimitive?.floatOrNull ?: return
                val y1 = data["y1"]?.jsonPrimitive?.floatOrNull ?: return
                val x2 = data["x2"]?.jsonPrimitive?.floatOrNull ?: return
                val y2 = data["y2"]?.jsonPrimitive?.floatOrNull ?: return
                val ms = data["ms"]?.jsonPrimitive?.intOrNull ?: 400
                val offx = data["offx"]?.jsonPrimitive?.intOrNull ?: 0
                val offy = data["offy"]?.jsonPrimitive?.intOrNull ?: 0
                performScreenTouch(x1, y1, "swipe2", x2, y2, ms, offx, offy)
            }
            "open_app" -> {
                val pkg = data["package"]?.jsonPrimitive?.contentOrNull ?: ""
                if (pkg.isEmpty()) {
                    Log.w(TAG, "open_app: 缺少 package 参数，忽略")
                    reportCmdResult("open_app", false, "缺少 package 参数")
                    context?.let {
                        Toast.makeText(it, "电脑端未告知要打开哪个应用", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    val launchIntent = context?.packageManager?.getLaunchIntentForPackage(pkg)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context?.startActivity(launchIntent)
                        reportCmdResult("open_app", true, pkg)
                    } else {
                        Log.w(TAG, "open_app: 手机上找不到应用 $pkg")
                        reportCmdResult("open_app", false, "手机上找不到应用：$pkg")
                        context?.let {
                            Toast.makeText(it, "手机上没有找到应用：$pkg", Toast.LENGTH_LONG).show()
                        }
                    }
                }
                // 桌面通知页的「打开应用并投屏」：先跳转，再（必要时）改成音视频，最后才开始投屏
                val wantMirror = data["mirror"]?.jsonPrimitive?.booleanOrNull ?: false
                if (wantMirror) {
                    val ctx = context
                    if (ctx != null) {
                        // 仅当当前是「仅音频」时才改成音视频：仅画面 / 已经是音视频都保持原样
                        val currentMode = PhoneHubMirrorService.getMirrorMode(ctx)
                        if (currentMode == PhoneHubMirrorService.MODE_AUDIO_ONLY) {
                            PhoneHubMirrorService.setMirrorMode(ctx, PhoneHubMirrorService.MODE_BOTH)
                            Log.i(TAG, "通知点击打开应用并投屏：仅音频 → 自动切为音视频")
                        } else {
                            Log.i(TAG, "通知点击打开应用并投屏：保持当前模式 mode=$currentMode")
                        }
                    }
                    // 稍等一下再起投屏：让目标 App 先切到前台，避免录到的是本应用/桌面
                    scope.launch {
                        delay(700)
                        _mirrorCommand.tryEmit(MirrorCommand("start"))
                    }
                }
            }
            "notification_delete" -> {
                // save.md 功能10：电脑端可删除手机上的通知
                val key = data["key"]?.jsonPrimitive?.contentOrNull ?: ""
                if (key.isNotEmpty()) {
                    try {
                        NotificationListener.instance?.cancelNotification(key)
                    } catch (e: Exception) {
                        Log.e(TAG, "cancelNotification failed", e)
                    }
                } else {
                    // 兼容：无 key 时取消所有通知
                    try {
                        NotificationListener.instance?.cancelAllNotifications()
                    } catch (e: Exception) {
                        Log.e(TAG, "cancelAllNotifications failed", e)
                    }
                }
            }
            "never_sleep" -> {
                val enabled = data["enabled"]?.jsonPrimitive?.booleanOrNull ?: false
                if (enabled) {
                    @Suppress("DEPRECATION")
                    context?.let {
                        val pm = it.getSystemService(Context.POWER_SERVICE) as? PowerManager
                        // 成员变量持有：重复指令先释放旧锁再获取，避免 WakeLock 无限叠加
                        try {
                            pendingWakeLock?.let { if (it.isHeld) it.release() }
                        } catch (_: Exception) {}
                        val lock = pm?.newWakeLock(
                            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                            "PhoneHub::NeverSleep"
                        )
                        // 屏幕常亮带超时（30 分钟），防止一次性指令导致屏幕永久无法熄灭
                        lock?.acquire(30 * 60 * 1000L)
                        pendingWakeLock = lock
                    }
                } else {
                    try {
                        pendingWakeLock?.let { if (it.isHeld) it.release() }
                    } catch (_: Exception) {}
                    pendingWakeLock = null
                }
            }
            // 2026-10-26（bg-panel P3 R5）：未知指令不再静默丢弃。
            // 以前没有 else → PC 点了一条手机端没实现的命令只能干等 3 秒超时显示"无响应"，
            // 分不清"没收到"还是"收到了但不认识"。现在立刻回执 unknown_command。
            else -> reportCmdResult(cmd, false, "unknown_command（手机端没有这条指令）")
        }
    }

    // ============================== S8b: 电脑摄像头控制（手机→PC） ==============================
