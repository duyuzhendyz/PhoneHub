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
     * 请求电脑把指定文件发到手机（「远程文件管理」页的下载/下载并打开用）。
     *
     * 走**文件传输通道**而不是 FTP 直连：这样才能有进度、有传输历史、支持断点续传，
     * 也才能拿到正确的文件类型去打开。电脑端收到后会带 auto_accept 发回来，
     * 手机端自动接收，不需要用户再点一次「开始下载」。
     *
     * @param openAfter 收到后自动用系统默认应用打开（「下载并打开」）
     */
    fun ConnectionManager.requestPcFile(pcPath: String, openAfter: Boolean = false) {
        if (pcPath.isEmpty()) return
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "request_pc_file")
                put("path", pcPath)
                put("open_after", openAfter)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 选一个「确实可写」的接收目录。
     *
     * 为什么需要探测：应用 targetSdk=36，在 Android 10+ 强制 Scoped Storage，
     * 直接用 File 往公共 Download 目录写会抛 EACCES。这正是此前「电脑发文件到手机，
     * 手机一直卡在暂停中、电脑端只发出 64KB」的根因——接收端一创建文件就失败、
     * 立刻断开连接，服务端只来得及把第一块（65536 字节）写进 socket。
     *
     * 顺序：公共 Download（能写才用，覆盖 Android 11+ 已授「所有文件访问」的情况）
     *      → 应用专属外部目录（无需任何权限，Scoped Storage 下必然可写）
     *      → 应用内部目录（兜底）。
     */
    internal fun ConnectionManager.resolveWritableReceiveDir(): File {
        val candidates = listOfNotNull(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            context?.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
            context?.let { File(it.filesDir, "Download") }
        )
        for (dir in candidates) {
            if (isDirWritable(dir)) return dir
        }
        return File(context?.filesDir ?: File("/data/local/tmp"), "Download").apply { mkdirs() }
    }

    /** 目录是否真的可写：创建目录 + 写一个探针文件再删除（不靠权限声明猜） */
    internal fun ConnectionManager.isDirWritable(dir: File): Boolean {
        return try {
            if (!dir.isDirectory && !dir.mkdirs()) return false
            val probe = File(dir, ".ph_write_probe")
            FileOutputStream(probe, false).use { it.write(0x31) }
            probe.delete()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 目录是否就是系统公共 Download（是的话无需再发布，避免自我拷贝） */
    internal fun ConnectionManager.isPublicDownloadDir(dir: File): Boolean {
        val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return try {
            dir.canonicalPath == pub.canonicalPath
        } catch (_: Exception) {
            dir.absolutePath == pub.absolutePath
        }
    }

    /**
     * 把接收完成的文件发布到「系统 Download 文件夹」。
     *
     * 为什么必须走 MediaStore：应用 targetSdk=36，在 Android 10+ 强制 Scoped Storage，
     * 裸 File 往 /sdcard/Download 写会抛 EACCES（这正是之前「只传 64KB 就卡暂停」的根因）。
     * MediaStore 是官方通道，**不需要申请任何存储权限**，写入的文件所有文件管理器都能看到——
     * 项目里「文件管理→下载电脑文件」用的就是同一套路。Android 9 及以下没有 Scoped Storage，
     * 直接复制文件即可。
     *
     * @return 成功返回最终文件名（重名时系统会自动改名），失败返回 null
     */
    internal fun ConnectionManager.publishToPublicDownload(src: File, displayName: String): String? {
        val ctx = context ?: return null
        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val resolver = ctx.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, guessMimeType(displayName))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                try {
                    src.inputStream().use { ins ->
                        val os = resolver.openOutputStream(uri)
                            ?: throw java.io.IOException("MediaStore openOutputStream 返回 null")
                        os.use { out -> ins.copyTo(out, 256 * 1024) }
                    }
                    resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null, null
                    )
                } catch (e: Exception) {
                    // 别留一个半截的隐藏条目
                    try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                    throw e
                }
                resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else displayName } ?: displayName
            } else {
                @Suppress("DEPRECATION")
                val destDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                destDir.mkdirs()
                var target = File(destDir, displayName)
                val base = displayName.substringBeforeLast('.', displayName)
                val ext = displayName.substringAfterLast('.', "")
                var i = 1
                while (target.exists()) {
                    target = File(destDir, if (ext.isEmpty()) "$base($i)" else "$base($i).$ext")
                    i++
                }
                src.inputStream().use { ins ->
                    target.outputStream().use { out -> ins.copyTo(out, 256 * 1024) }
                }
                target.name
            }
        } catch (e: Exception) {
            Log.w(TAG, "publishToPublicDownload 失败: ${e.message}")
            null
        }
    }

    internal fun ConnectionManager.guessMimeType(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "application/octet-stream"
    }

    /** 在系统 Download（MediaStore）里按文件名找回已发布的文件，供传输历史「打开」使用 */
    fun ConnectionManager.findPublicDownloadUri(fileName: String): Uri? {
        val ctx = context ?: return null
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return null
        return try {
            ctx.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(fileName),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { c ->
                if (c.moveToFirst()) android.content.ContentUris.withAppendedId(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)
                ) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 显示文件接收通知（不自动下载，等待用户点击"开始下载"）
     * - 通知为 ongoing，切换到其他应用时持续显示
     * - 通知主体点击 → 打开 MainActivity 并跳到文件传输页
     * - 通知"开始下载"按钮 → 触发 FileTransferReceiver 开始下载
     * - 通知"取消"按钮 → 取消传输并移除通知
     */
    fun ConnectionManager.showFileReceiveNotification(fileId: String, fileName: String, fileSize: Long) {
        val ctx = context ?: run {
            Log.w(TAG, "showFileReceiveNotification: context 为 null，跳过")
            return
        }
        // 暂存文件信息，供点击"开始下载"时使用
        pendingFileTransfer = PendingFileTransfer(fileId, fileName, fileSize)
        try {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // 创建通知渠道
            val channel = NotificationChannel(
                FILE_TRANSFER_CHANNEL_ID,
                "文件接收",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "接收电脑端发送的文件"
            }
            mgr.createNotificationChannel(channel)

            // 点击通知主体 → 打开 MainActivity 并跳到文件传输页
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_tab", 1)  // 点击直达文件传输页
            }
            val openPi = PendingIntent.getActivity(
                ctx, 1001, openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            // "开始下载"按钮 → FileTransferReceiver
            val startIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                action = FileTransferReceiver.ACTION_START_DOWNLOAD
                putExtra(FileTransferReceiver.EXTRA_FILE_ID, fileId)
                putExtra(FileTransferReceiver.EXTRA_FILE_NAME, fileName)
                putExtra(FileTransferReceiver.EXTRA_FILE_SIZE, fileSize)
            }
            val startPi = PendingIntent.getBroadcast(
                ctx, 1, startIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            // "取消"按钮 → FileTransferReceiver
            val cancelIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                action = FileTransferReceiver.ACTION_CANCEL_DOWNLOAD
                putExtra(FileTransferReceiver.EXTRA_FILE_ID, fileId)
            }
            val cancelPi = PendingIntent.getBroadcast(
                ctx, 2, cancelIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val sizeText = formatFileSize(fileSize)
            val notification = NotificationCompat.Builder(ctx, FILE_TRANSFER_CHANNEL_ID)
                .setContentTitle("收到文件: $fileName")
                .setContentText("大小: $sizeText — 点击「开始下载」接收")
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)  // 持续显示，不可滑动清除
                .setOnlyAlertOnce(true)
                .setContentIntent(openPi)
                .addAction(android.R.drawable.stat_sys_download, "开始下载", startPi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", cancelPi)
                .setProgress(0, 0, false)
                .build()
            mgr.notify(FILE_TRANSFER_NOTIF_ID, notification)
            Log.i(TAG, "已显示文件接收通知: $fileName ($sizeText)")
        } catch (e: Exception) {
            Log.e(TAG, "显示文件接收通知失败", e)
        }
    }

    /**
     * 显示文件冲突通知（S3）：通知中出现"覆盖原有文件"、"添加编号接收"、"取消接收"三个选项
     */
    internal fun ConnectionManager.showFileConflictNotification(fileId: String, fileName: String, fileSize: Long, existingFile: String) {
        val ctx = context ?: return
        try {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // 确保通知渠道存在
            val channel = NotificationChannel(
                FILE_TRANSFER_CHANNEL_ID,
                "文件接收",
                NotificationManager.IMPORTANCE_HIGH
            ).apply { description = "接收电脑端发送的文件" }
            mgr.createNotificationChannel(channel)

            // 点击通知主体 → 打开 MainActivity 并跳到文件传输页
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_tab", 1)  // 点击直达文件传输页
            }
            val openPi = PendingIntent.getActivity(ctx, 1002, openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

            // "覆盖原有文件"按钮
            val overwriteIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                action = FileTransferReceiver.ACTION_CONFLICT_OVERWRITE
                putExtra(FileTransferReceiver.EXTRA_FILE_ID, fileId)
                putExtra(FileTransferReceiver.EXTRA_FILE_NAME, fileName)
                putExtra(FileTransferReceiver.EXTRA_FILE_SIZE, fileSize)
            }
            val overwritePi = PendingIntent.getBroadcast(ctx, 3, overwriteIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

            // "添加编号接收"按钮
            val renameIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                action = FileTransferReceiver.ACTION_CONFLICT_RENAME
                putExtra(FileTransferReceiver.EXTRA_FILE_ID, fileId)
                putExtra(FileTransferReceiver.EXTRA_FILE_NAME, fileName)
                putExtra(FileTransferReceiver.EXTRA_FILE_SIZE, fileSize)
                putExtra("existing_file", existingFile)
            }
            val renamePi = PendingIntent.getBroadcast(ctx, 4, renameIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

            // "取消接收"按钮
            val skipIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                action = FileTransferReceiver.ACTION_CONFLICT_SKIP
                putExtra(FileTransferReceiver.EXTRA_FILE_ID, fileId)
            }
            val skipPi = PendingIntent.getBroadcast(ctx, 5, skipIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

            val notification = NotificationCompat.Builder(ctx, FILE_TRANSFER_CHANNEL_ID)
                .setContentTitle("文件冲突: $fileName")
                .setContentText("接收目录已存在同名文件，请选择处理方式")
                .setSmallIcon(android.R.drawable.ic_menu_help)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPi)
                .addAction(android.R.drawable.ic_menu_edit, "覆盖原有文件", overwritePi)
                .addAction(android.R.drawable.ic_menu_add, "添加编号接收", renamePi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消接收", skipPi)
                .build()
            mgr.notify(FILE_CONFLICT_NOTIF_ID, notification)
            Log.i(TAG, "已显示文件冲突通知: $fileName")
        } catch (e: Exception) {
            Log.e(TAG, "显示文件冲突通知失败", e)
        }
    }

    /** 取消文件冲突通知 */
    fun ConnectionManager.cancelFileConflictNotification(@Suppress("UNUSED_PARAMETER") fileId: String) {
        val ctx = context ?: return
        try {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.cancel(FILE_CONFLICT_NOTIF_ID)
        } catch (_: Exception) {}
    }

    /**
     * 用户在通知中点击"开始下载"后触发（由 FileTransferReceiver 调用）
     */
    fun ConnectionManager.startFileDownloadFromNotification(fileId: String, fileName: String, fileSize: Long) {
        Log.i(TAG, "用户点击通知开始下载: $fileName")
        showToast("开始下载: $fileName")
        // 清除待确认状态（含持久化），让文件传输页同步隐藏"开始下载"按钮
        pendingFileTransfer = null
        clearPersistedPendingFile()
        _pendingFileReceive.tryEmit(null)
        startReceiveFile(fileId, fileName, fileSize)
    }

    /** 当前待确认接收的文件（进程被杀后重启时从持久化恢复），供文件传输页同步渲染 */
    fun ConnectionManager.getPendingFileTransfer(): PendingFileTransfer? {
        pendingFileTransfer?.let { return it }
        return getPersistedPendingFile()
    }

    // ─────────────────── 「自动接收」开关（2026-10-20）───────────────────

    /**
     * 「自动接收」是否开启（默认关）。
     *
     * 开 = 电脑发来的文件**直接下载**，不再弹「开始下载」；
     * 关 = 先弹通知 + 文件页显示「开始下载」，用户点了才开始。
     * 与电脑端那个同名开关各自独立（各管自己收文件）。
     */
    fun ConnectionManager.isAutoReceiveEnabled(): Boolean {
        val ctx = context ?: return false
        return try {
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_RECEIVE, false)
        } catch (e: Exception) {
            Log.w(TAG, "读取「自动接收」失败: ${e.message}")
            false
        }
    }

    /** 设置「自动接收」并落盘。 */
    fun ConnectionManager.setAutoReceiveEnabled(ctx: Context?, on: Boolean) {
        val c = ctx ?: return
        try {
            c.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_AUTO_RECEIVE, on)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "保存「自动接收」失败: ${e.message}")
        }
    }

    /** 持久化待确认文件（进程被杀后仍能恢复"开始下载"状态） */
    internal fun ConnectionManager.persistPendingFile(info: PendingFileTransfer) {
        val ctx = context ?: return
        try {
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_PENDING_FILE_ID, info.fileId)
                .putString(KEY_PENDING_FILE_NAME, info.fileName)
                .putLong(KEY_PENDING_FILE_SIZE, info.fileSize)
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "持久化待确认文件失败: ${e.message}")
        }
    }

    /** 读取持久化的待确认文件；返回时清理，避免陈旧状态残留 */
    internal fun ConnectionManager.getPersistedPendingFile(): PendingFileTransfer? {
        val ctx = context ?: return null
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val id = prefs.getString(KEY_PENDING_FILE_ID, "") ?: ""
        val name = prefs.getString(KEY_PENDING_FILE_NAME, "") ?: ""
        val size = prefs.getLong(KEY_PENDING_FILE_SIZE, 0L)
        if (id.isEmpty() || name.isEmpty()) return null
        clearPersistedPendingFile()
        return PendingFileTransfer(id, name, size)
    }

    /** 清除持久化的待确认文件 */
    fun ConnectionManager.clearPersistedPendingFile() {
        val ctx = context ?: return
        try {
            ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .remove(KEY_PENDING_FILE_ID)
                .remove(KEY_PENDING_FILE_NAME)
                .remove(KEY_PENDING_FILE_SIZE)
                .apply()
        } catch (_: Exception) {}
    }

    /**
     * 更新通知为下载中（带进度条）
     * 节流：间隔 ≥ 400ms 才更新一次，避免拖慢传输
     */
    fun ConnectionManager.updateFileTransferNotification(fileName: String, received: Long, total: Long, paused: Boolean = false, force: Boolean = false) {
        val now = System.currentTimeMillis()
        // 节流 400ms（暂停/强制时不受限）。
        // ⚠️ 2026-10-20 用户实测「小文件传完了进度条才 30% 多」：
        //    就是这个节流把**最后一次 100% 更新**吞掉了 —— 所以完成时必须 force=true 补一刀。
        if (!force && now - lastNotifUpdateMs < 400 && !paused) return
        lastNotifUpdateMs = now
        val ctx = context ?: return
        try {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val pct = if (total > 0) ((received * 100) / total).toInt() else 0
            val sizeText = "${formatFileSize(received)} / ${formatFileSize(total)}"
            val savePath = getReceiveDirPath() ?: ""
            val pathText = if (savePath.isNotEmpty()) "\n保存路径: $savePath" else ""

            val builder = NotificationCompat.Builder(ctx, FILE_TRANSFER_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, pct, false)
                .setContentTitle(if (paused) "已暂停: $fileName" else "下载中: $fileName")
                .setContentText(if (paused) sizeText + pathText else "$sizeText ($pct%)$pathText")

            val pendingFileId = pendingFileTransfer?.fileId ?: ""

            // 暂停/继续按钮（根据当前状态显示）
            if (paused) {
                val resumeIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                    action = FileTransferReceiver.ACTION_RESUME_DOWNLOAD
                    putExtra(FileTransferReceiver.EXTRA_FILE_ID, pendingFileId)
                }
                val resumePi = PendingIntent.getBroadcast(
                    ctx, 3, resumeIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.addAction(android.R.drawable.ic_media_play, "继续", resumePi)
            } else {
                val pauseIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                    action = FileTransferReceiver.ACTION_PAUSE_DOWNLOAD
                    putExtra(FileTransferReceiver.EXTRA_FILE_ID, pendingFileId)
                }
                val pausePi = PendingIntent.getBroadcast(
                    ctx, 4, pauseIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.addAction(android.R.drawable.ic_media_pause, "暂停", pausePi)
            }

            // 取消按钮
            val cancelIntent = Intent(ctx, FileTransferReceiver::class.java).apply {
                action = FileTransferReceiver.ACTION_CANCEL_DOWNLOAD
                putExtra(FileTransferReceiver.EXTRA_FILE_ID, pendingFileId)
            }
            val cancelPi = PendingIntent.getBroadcast(
                ctx, 2, cancelIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消", cancelPi)

            // 点击主体仍可打开文件传输页
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_tab", 1)  // 点击直达文件传输页
            }
            val openPi = PendingIntent.getActivity(
                ctx, 1003, openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.setContentIntent(openPi)

            mgr.notify(FILE_TRANSFER_NOTIF_ID, builder.build())
        } catch (e: Exception) {
            Log.w(TAG, "更新文件传输通知失败: ${e.message}")
        }
    }

    /**
     * 下载完成：通知变为可清除，显示"完成"
     */
    fun ConnectionManager.completeFileTransferNotification(fileName: String) {
        val ctx = context ?: return
        try {
            val savePath = getReceiveDirPath() ?: ""
            val pathInfo = if (savePath.isNotEmpty()) "\n保存路径: $savePath" else ""
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val openIntent = Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_tab", 1)  // 点击直达文件传输页
            }
            val openPi = PendingIntent.getActivity(
                ctx, 1004, openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(ctx, FILE_TRANSFER_CHANNEL_ID)
                .setContentTitle("下载完成: $fileName")
                .setContentText("文件已保存到接收目录$pathInfo")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setAutoCancel(true)  // 点击后自动消失
                .setOngoing(false)    // 不再持续显示
                .setOnlyAlertOnce(true)
                // ⚠️ 必须显式清掉进度条（2026-10-20 用户实测「完成后进度条卡死 100%」）：
                //    同一个 notify id 的更新是**合并**的，不写 setProgress 的话
                //    Android 会沿用上一版通知里的进度值，于是永远停在 100%。
                .setProgress(0, 0, false)
                .setContentIntent(openPi)
                .build()
            mgr.notify(FILE_TRANSFER_NOTIF_ID, notification)
            // 5 秒后自动移除完成通知
            scope.launch {
                delay(5000)
                try { mgr.cancel(FILE_TRANSFER_NOTIF_ID) } catch (_: Exception) {}
            }
            pendingFileTransfer = null
            clearPersistedPendingFile()
            _pendingFileReceive.tryEmit(null)
        } catch (e: Exception) {
            Log.w(TAG, "显示完成通知失败: ${e.message}")
        }
    }

    /**
     * 取消下载：移除通知
     */
    fun ConnectionManager.cancelFileTransferNotification() {
        val ctx = context ?: return
        try {
            val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.cancel(FILE_TRANSFER_NOTIF_ID)
        } catch (_: Exception) {}
        pendingFileTransfer = null
        clearPersistedPendingFile()
        _pendingFileReceive.tryEmit(null)
    }

    /** 格式化文件大小（用于通知显示） */
    internal fun ConnectionManager.formatFileSize(b: Long): String {
        return when {
            b >= 1024L * 1024 * 1024 -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
            b >= 1024L * 1024 -> "%.1f MB".format(b / (1024.0 * 1024))
            b >= 1024L -> "%.0f KB".format(b / 1024.0)
            else -> "$b B"
        }
    }

    // ============================== 状态上报 ==============================

    // Task 10: 使用 sendJob 替代 fileTransferJob，不再 cancel receiveJob
    fun ConnectionManager.sendFile(file: File) {
        if (!file.exists()) return
        // 自动重置卡死状态：如果 sendJob 不再活跃但仍有传输在进行
        if (sendJob?.isActive == true) {
            // 检查 ackTracker 中是否有卡住超过 60 秒的任务，如果有则取消
            val now = System.currentTimeMillis()
            val stuckFileId = ackTracker.entries.firstOrNull { now - it.value > 60000 }?.key
            if (stuckFileId != null) {
                Log.w(TAG, "sendFile: 检测到卡死任务 $stuckFileId，强制取消 sendJob")
                sendJob?.cancel()
                ackTracker.remove(stuckFileId)
            } else {
                Log.w(TAG, "sendFile: 上次发送任务仍在进行，忽略新请求")
                return
            }
        }
        sendJob = scope.launch {
            try {
                val fileId = UUID.randomUUID().toString()
                val fileSize = file.length()
                fileTransferCancel = false
                transferPaused = false

                val headMsg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "send_file_head")
                        put("file_name", file.name)
                        put("file_size", fileSize)
                        put("file_id", fileId)
                    }
                }
                sendRaw(headMsg.toString())

                // 两阶段握手：等待 PC 的 file_accept 后才开始上传
                val deferred = CompletableDeferred<Boolean>()
                pendingSend = PendingSendInfo(
                    fileId = fileId,
                    fileName = file.name,
                    fileSize = fileSize,
                    file = file,
                    deferred = deferred
                )
                Log.i(TAG, "sendFile: 已发送 head, 等待 PC 确认 fileId=$fileId")

                val accepted = withTimeoutOrNull(120000) { deferred.await() }
                pendingSend = null
                if (accepted != true) {
                    Log.w(TAG, "sendFile: PC 未确认或拒绝，取消发送 fileId=$fileId")
                    _transferFailed.tryEmit(CompletedTransfer(file.name, true))
                    return@launch
                }

                when (_currentChannel.value) {
                    // ADB / WiFi / Cloudflare 现在都走同一套流式 HTTP 接口（/api/upload_file），
                    // 只有 base 地址不同（见 uploadStreamInternal → getBaseUrl()）。
                    // 旧版 PAW 分支被注释掉，落到 else -> {} 静默丢弃文件（电脑端一直等上传）。
                    ChannelType.ADB, ChannelType.WIFI, ChannelType.PAW ->
                        sendFileWifi(fileId, file, fileSize)
                    else -> {}
                }
            } catch (e: Exception) {
                Log.e(TAG, "Send file failed", e)
            } finally {
                pendingSend = null
            }
        }
    }

    /**
     * 依次发送多个文件（供「系统分享」用）。
     *
     * sendFile 同一时刻只允许一个 sendJob，直接循环调用后面的会被丢弃，
     * 所以这里发一个、join 等它传完再发下一个。
     */
    fun ConnectionManager.sendFilesSequentially(items: List<Pair<android.net.Uri, String?>>) {
        if (items.isEmpty()) return
        scope.launch {
            for ((uri, name) in items) {
                try {
                    sendFile(uri, name)
                    sendJob?.join()      // 等这次传完（sendFile 内部会赋值 sendJob）
                    delay(300)
                } catch (e: Exception) {
                    Log.w(TAG, "分享发送失败: ${e.message}")
                }
            }
        }
    }

    /**
     * Task 10: 通过 Uri 发送文件（用于文件选择器 SAF 返回的 content:// Uri）
     * 使用 ContentResolver.openInputStream(uri) 而非直接 File(path)，防止闪退
     */
    fun ConnectionManager.sendFile(uri: android.net.Uri, displayName: String? = null) {
        if (sendJob?.isActive == true) {
            val now = System.currentTimeMillis()
            val stuckFileId = ackTracker.entries.firstOrNull { now - it.value > 60000 }?.key
            if (stuckFileId != null) {
                Log.w(TAG, "sendFile(Uri): 检测到卡死任务 $stuckFileId，强制取消 sendJob")
                sendJob?.cancel()
                ackTracker.remove(stuckFileId)
            } else {
                Log.w(TAG, "sendFile(Uri): 上次发送任务仍在进行，忽略新请求")
                return
            }
        }
        val ctx = context ?: return
        sendJob = scope.launch {
            try {
                val fileId = UUID.randomUUID().toString()
                fileTransferCancel = false
                transferPaused = false

                // 通过 ContentResolver 查询文件名和大小
                val cr = ctx.contentResolver
                var fileName = displayName ?: "file_${System.currentTimeMillis()}"
                var fileSize = 0L
                try {
                    cr.query(uri, null, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIdx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (nameIdx >= 0) {
                                cursor.getString(nameIdx)?.takeIf { it.isNotEmpty() }?.let { fileName = it }
                            }
                            val sizeIdx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                            if (sizeIdx >= 0) {
                                fileSize = cursor.getLong(sizeIdx)
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "查询 Uri 元数据失败", e)
                }

                val headMsg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "send_file_head")
                        put("file_name", fileName)
                        put("file_size", fileSize)
                        put("file_id", fileId)
                    }
                }
                sendRaw(headMsg.toString())

                // 立即显示初始进度，让用户知道正在等待电脑确认
                _fileTransferProgress.value = TransferProgress(fileId, fileName, 0, fileSize, false)
                _transferCompleted.value = false

                // 两阶段握手：等待 PC 的 file_accept 后才开始上传
                val deferred = CompletableDeferred<Boolean>()
                pendingSend = PendingSendInfo(
                    fileId = fileId,
                    fileName = fileName,
                    fileSize = fileSize,
                    uri = uri,
                    deferred = deferred
                )
                Log.i(TAG, "sendFile(Uri): 已发送 head, 等待 PC 确认 fileId=$fileId")

                val accepted = withTimeoutOrNull(120000) { deferred.await() }
                pendingSend = null
                if (accepted != true) {
                    Log.w(TAG, "sendFile(Uri): PC 未确认或拒绝，取消发送 fileId=$fileId")
                    _transferFailed.tryEmit(CompletedTransfer(fileName, true))
                    showToast("发送失败: 电脑未确认")
                    _fileTransferProgress.value = null
                    return@launch
                }

                when (_currentChannel.value) {
                    // 同 sendFile：Cloudflare 通道也走同一套流式上传
                    ChannelType.ADB, ChannelType.WIFI, ChannelType.PAW ->
                        sendFileWifiFromUri(fileId, uri, fileName, fileSize)
                    else -> {}
                }
            } catch (e: Exception) {
                Log.e(TAG, "Send file (Uri) failed", e)
                showToast("发送异常: ${e.message}")
                _fileTransferProgress.value = null
            } finally {
                pendingSend = null
            }
        }
    }

    /**
     * 通用流式上传核心逻辑（sendFileWifi / sendFileWifiFromUri 共用）
     * @param fileId 文件ID
     * @param displayName 显示用文件名
     * @param fileSize 文件总大小
     * @param inputStream 输入流（已 skip 到 resumeOffset）
     * @param resumeOffset 断点续传偏移量
     */
    internal suspend fun ConnectionManager.uploadStreamInternal(
        fileId: String,
        displayName: String,
        fileSize: Long,
        inputStream: java.io.InputStream,
        resumeOffset: Long
    ) {
        // 统一用 getBaseUrl()：ADB→127.0.0.1、WiFi→电脑IP、Cloudflare→隧道地址。
        // 旧写法只特判了 ADB，Cloudflare 会误用局域网 IP（异地不可达）。
        val base = getBaseUrl()
        Log.i(TAG, "uploadStreamInternal: 开始上传 $fileId, size=$fileSize, base=$base, offset=$resumeOffset")
        _transferCompleted.value = false
        var conn: HttpURLConnection? = null
        var uploadInterrupted = false
        try {
            val url = URL("$base/api/upload_file")
            conn = url.openConnection() as HttpURLConnection
            currentConn = conn
            conn.connectTimeout = 5000
            conn.readTimeout = 120000
            conn.doOutput = true
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer $secretToken")
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setRequestProperty("X-File-Id", fileId)
            conn.setRequestProperty("X-File-Name", java.net.URLEncoder.encode(displayName, "UTF-8"))
            conn.setRequestProperty("X-File-Size", fileSize.toString())
            if (resumeOffset > 0) {
                conn.setRequestProperty("X-Resume-Offset", resumeOffset.toString())
            }
            val remaining = fileSize - resumeOffset
            if (remaining > 0) conn.setFixedLengthStreamingMode(remaining)
            ackTracker[fileId] = System.currentTimeMillis()
            try {
                inputStream.use { fis ->
                    @Suppress("UNNECESSARY_NOT_NULL_ASSERTION")
                    conn!!.outputStream.use { os ->
                        val buffer = ByteArray(65536)
                        var sent: Long = resumeOffset
                        var bytes: Int
                        while (fis.read(buffer).also { bytes = it } != -1 && !fileTransferCancel) {
                            os.write(buffer, 0, bytes)
                            sent += bytes
                            resumeInfo?.resumeOffset = sent
                            _fileTransferProgress.value = TransferProgress(fileId, displayName, sent, fileSize, false)
                            ackTracker[fileId] = System.currentTimeMillis()
                        }
                        os.flush()
                    }
                }
            } catch (e: Exception) {
                uploadInterrupted = true
                Log.w(TAG, "uploadStreamInternal: 上传流中断 sent=${resumeInfo?.resumeOffset}/$fileSize, cancel=$fileTransferCancel, paused=$transferPaused, err=${e.message}")
            }

            if (transferPaused) {
                Log.i(TAG, "uploadStreamInternal: 上传已暂停，保留进度")
                _fileTransferProgress.value = TransferProgress(fileId, displayName, resumeInfo?.resumeOffset ?: resumeOffset, fileSize, false)
            } else if (fileTransferCancel) {
                Log.w(TAG, "uploadStreamInternal: 上传被取消")
                _fileTransferProgress.value = null
            } else if (!uploadInterrupted) {
                val respCode = conn.responseCode
                if (respCode == 200) {
                    sendFileComplete(fileId)
                    startAckWait(fileId)
                    resumeInfo = null
                    Log.i(TAG, "uploadStreamInternal: 上传完成, respCode=$respCode")
                    _transferCompleted.value = true
                    // 本地路径：文件发送给文件路径，分享/SAF 发送给 content:// Uri
                    // （缩略图生成两种都支持，见 MainActivity.makeHistoryThumb）。
                    // resumeInfo 只在续传场景非空；普通发送用 file_accept 时记下的 lastSendSource
                    _completedTransfer.tryEmit(CompletedTransfer(
                        displayName, true,
                        resumeInfo?.file?.absolutePath ?: resumeInfo?.uri?.toString()
                            ?: lastSendSource
                    ))
                    lastSendSource = ""
                    _fileTransferProgress.value = null
                } else {
                    Log.e(TAG, "uploadStreamInternal: 上传失败 respCode=$respCode")
                    showToast("上传失败: HTTP $respCode")
                    _fileTransferProgress.value = null
                }
            } else {
                showToast("上传中断: $displayName")
                _fileTransferProgress.value = null
            }
        } catch (e: Exception) {
            if (uploadInterrupted || transferPaused || fileTransferCancel) {
                Log.w(TAG, "uploadStreamInternal interrupted (paused/cancelled): ${e.message}")
            } else {
                Log.e(TAG, "uploadStreamInternal failed", e)
                showToast("上传异常: ${e.message}")
                _fileTransferProgress.value = null
            }
        } finally {
            try { conn?.disconnect() } catch (e: Exception) {}
            currentConn = null
        }
    }

    // 改为流式上传：单次 HTTP POST 请求上传整个文件，支持断点续传
    internal suspend fun ConnectionManager.sendFileWifi(fileId: String, file: File, fileSize: Long) {
        val resumeOffset = resumeInfo?.resumeOffset ?: 0L
        if (resumeInfo == null) {
            resumeInfo = ResumeInfo(fileId, file.name, fileSize, file = file)
        }
        val fis = FileInputStream(file)
        if (resumeOffset > 0) {
            val skipped = fis.skip(resumeOffset)
            Log.i(TAG, "sendFileWifi: 跳过 $skipped 字节 (offset=$resumeOffset)")
        }
        uploadStreamInternal(fileId, file.name, fileSize, fis, resumeOffset)
    }

    /**
     * 改为流式上传（通过 Uri）：单次 HTTP POST 请求上传整个文件
     */
    internal suspend fun ConnectionManager.sendFileWifiFromUri(fileId: String, uri: android.net.Uri, fileName: String, fileSize: Long) {
        val ctx = context ?: return
        val resumeOffset = resumeInfo?.resumeOffset ?: 0L
        if (resumeInfo == null) {
            resumeInfo = ResumeInfo(fileId, fileName, fileSize, uri = uri)
        }
        val fis = ctx.contentResolver.openInputStream(uri) ?: return
        if (resumeOffset > 0) {
            val skipped = fis.skip(resumeOffset)
            Log.i(TAG, "sendFileWifiFromUri: 跳过 $skipped 字节 (offset=$resumeOffset)")
        }
        uploadStreamInternal(fileId, fileName, fileSize, fis, resumeOffset)
    }

    // private suspend fun sendFilePaw(fileId: String, file: File, fileSize: Long) {  // 【禁止删除】PAW 文件发送
    //     // PAW 通道下用 upload_chunk 二进制接口（PAW 同样提供 /api/upload_chunk 路由）
    //     try {
    //         FileInputStream(file).use { fis ->
    //             var partNum = 0
    //             var sent: Long = 0
    //             val buffer = ByteArray(CHUNK_SIZE)
    //             var bytes: Int
    //             ackTracker[fileId] = System.currentTimeMillis()
    //
    //             while (fis.read(buffer).also { bytes = it } != -1 && !fileTransferCancel) {
    //                 val chunk = if (bytes < CHUNK_SIZE) buffer.copyOf(bytes) else buffer
    //                 val url = URL("$pawUrl/api/upload_chunk/$fileId/$partNum")
    //                 val conn = url.openConnection() as HttpURLConnection
    //                 conn.doOutput = true
    //                 conn.requestMethod = "POST"
    //                 conn.setRequestProperty("Authorization", "Bearer $secretToken")
    //                 conn.setRequestProperty("Content-Type", "application/octet-stream")
    //                 conn.outputStream.use { os -> os.write(chunk) }
    //                 conn.responseCode
    //                 conn.disconnect()
    //
    //                 sent += bytes
    //                 _fileTransferProgress.value = TransferProgress(fileId, file.name, sent, fileSize, false)
    //                 ackTracker[fileId] = System.currentTimeMillis()
    //                 partNum++
    //             }
    //         }
    //
    //         if (!fileTransferCancel) {
    //             sendFileComplete(fileId)
    //             startAckWait(fileId)
    //         }
    //     } catch (e: Exception) {
    //         Log.e(TAG, "PAW file send failed", e)
    //     }
    // }

    internal fun ConnectionManager.sendFileComplete(fileId: String) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "file_complete")
                put("file_id", fileId)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /**
     * 10 秒未收到 ack 则重发 file_complete。
     */
    internal fun ConnectionManager.startAckWait(fileId: String) {
        scope.launch {
            var retries = 0
            while (isActive && retries < 3) {
                delay(ACK_TIMEOUT_MS)
                if (!ackTracker.containsKey(fileId)) return@launch  // 已收到 ack
                retries++
                Log.i(TAG, "ACK 超时重发 file_complete ($retries) for $fileId")
                sendFileComplete(fileId)
            }
            // 仍然失败：放弃
            ackTracker.remove(fileId)
        }
    }

    // Task 10: 使用 receiveJob，不再 cancel sendJob，避免发送和接收互相 cancel
    // 改为流式下载：单次 HTTP GET 请求下载整个文件，支持断点续传
    internal fun ConnectionManager.startReceiveFile(fileId: String, fileName: String, fileSize: Long) {
        receiveJob?.cancel()
        fileReceiveState[fileId] = FileReceiveState(fileId, fileName, fileSize)
        Log.i(TAG, "startReceiveFile(流式): fileId=$fileId, name=$fileName, size=$fileSize, receiveDir=$receiveDir")
        // 立即设置初始进度(0%)，让UI马上显示"接收中"状态（不依赖pageCache是否已创建）
        _fileTransferProgress.value = TransferProgress(fileId, fileName, 0, fileSize, true)
        _transferCompleted.value = false
        receiveJob = scope.launch {
            var conn: HttpURLConnection? = null
            try {
                fileTransferCancel = false
                transferPaused = false
                _transferPausedFromPc.value = false   // 清掉对端暂停显示，避免卡在「已暂停(对端)」
                // 保存恢复信息（PC→手机方向暂停后继续时断点续传）
                resumeInfo = ResumeInfo(fileId, fileName, fileSize)
                // 确保接收目录「可写」：Scoped Storage 下公共 Download 目录可能存在但不可写，
                // 只判 exists() 会误以为可用，导致后面 FileOutputStream 直接 EACCES。
                // 每次接收都实测一次，不可写就切换到应用专属外部目录。
                val cachedDir = receiveDir
                if (cachedDir == null || !isDirWritable(cachedDir)) {
                    receiveDir = resolveWritableReceiveDir()
                    Log.w(TAG, "startReceiveFile: 原接收目录不可写，改用 $receiveDir")
                }
                val dir = receiveDir
                if (dir == null) {
                    Log.e(TAG, "startReceiveFile: 找不到可写接收目录，放弃本次接收")
                    _transferFailed.tryEmit(CompletedTransfer(fileName, false))
                    showToast("接收失败：找不到可写的存储目录")
                    _fileTransferProgress.value = null
                    return@launch
                }
                dir.mkdirs()
                val outFile = File(dir, fileName)
                val progressFile = File(dir, "$fileName.progress")
                Log.i(TAG, "startReceiveFile: outFile=${outFile.absolutePath}, progressFile=${progressFile.absolutePath}")
                // 读取已接收的字节数（断点续传）
                var resumeOffset = 0L
                if (progressFile.exists()) {
                    try {
                        resumeOffset = progressFile.readText().trim().toLong()
                        if (resumeOffset > 0 && resumeOffset < fileSize && outFile.exists() && outFile.length() >= resumeOffset) {
                            Log.i(TAG, "startReceiveFile: 断点续传 offset=$resumeOffset")
                        } else {
                            resumeOffset = 0
                            progressFile.delete()
                            if (outFile.exists()) outFile.delete()
                        }
                    } catch (e: Exception) {
                        resumeOffset = 0
                        progressFile.delete()
                        if (outFile.exists()) outFile.delete()
                    }
                } else {
                    if (outFile.exists()) outFile.delete()
                }

                // 同 uploadStreamInternal：统一走 getBaseUrl()，
                // 否则 Cloudflare 通道会去连局域网 IP（异地取不到文件）。
                val base = getBaseUrl()
                val url = URL("$base/api/download_file/$fileId")
                Log.i(TAG, "startReceiveFile: 开始下载 $url, offset=$resumeOffset")
                LogUtil.connI("PC→手机 接收开始: $fileName($fileSize B) → ${dir.absolutePath}, offset=$resumeOffset")
                conn = url.openConnection() as HttpURLConnection
                currentConn = conn
                @Suppress("UNNECESSARY_NOT_NULL_ASSERTION")
                val c = conn!!
                c.connectTimeout = 5000
                c.readTimeout = 300000  // 5分钟，大文件需要长超时
                c.setRequestProperty("Authorization", "Bearer $secretToken")
                c.setRequestProperty("Connection", "close")  // 禁用keep-alive，避免流式传输卡死
                if (resumeOffset > 0) {
                    c.setRequestProperty("Range", "bytes=$resumeOffset-")
                }

                val code = c.responseCode
                Log.i(TAG, "startReceiveFile: responseCode=$code, channel=${_currentChannel.value}, contentLength=${c.contentLength}")
                if (code == 200 || code == 206) {
                    val state = fileReceiveState[fileId]
                    if (state == null) {
                        Log.e(TAG, "startReceiveFile: fileReceiveState[$fileId] 为 null，退出")
                        showToast("接收文件失败: 内部状态错误")
                        _fileTransferProgress.value = null
                        return@launch
                    }
                    Log.i(TAG, "startReceiveFile: 开始读取数据流")
                    var received = if (code == 206) resumeOffset else 0L
                    // 206 时追加写入，200 时覆盖写入
                    val fosMode = if (code == 206) true else false
                    var streamBroken = false
                    var lastProgressSave = 0L
                    try {
                        FileOutputStream(outFile, fosMode).use { fos ->
                            @Suppress("UNNECESSARY_NOT_NULL_ASSERTION")
                            conn!!.inputStream.use { ins ->
                                val buffer = ByteArray(65536)
                                var bytes: Int
                                while (ins.read(buffer).also { bytes = it } != -1 && !fileTransferCancel) {
                                    fos.write(buffer, 0, bytes)
                                    received += bytes
                                    state.received = received
                                    _fileTransferProgress.value = TransferProgress(fileId, fileName, received, fileSize, true)
                                    // 进度文件按 500ms 节流写入（每 64KB 全量重写会放大磁盘 IO）
                                    val nowMs = System.currentTimeMillis()
                                    if (nowMs - lastProgressSave >= 500 || received >= fileSize) {
                                        lastProgressSave = nowMs
                                        try { progressFile.writeText(received.toString()) } catch (_: Exception) {}
                                    }
                                    // 同步更新通知中的进度条（节流在 updateFileTransferNotification 内部）
                                    updateFileTransferNotification(fileName, received, fileSize)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        // 流中断（暂停/取消/网络异常）：记录状态，不当作错误
                        streamBroken = true
                        Log.w(TAG, "startReceiveFile: 流中断 received=$received/$fileSize, cancel=$fileTransferCancel, paused=$transferPaused, err=${e.message}")
                        LogUtil.connW("PC→手机 流中断: received=$received/$fileSize err=${e.message}")
                        // 确保已接收字节写入 .progress 供断点续传
                        try { progressFile.writeText(received.toString()) } catch (_: Exception) {}
                        // 一个字节都没收到 → 失败在「创建/写入文件」阶段（例如目录不可写），
                        // 这不是暂停。直接把原因说出来，避免又被误显示成「已暂停」而查不出病因。
                        if (received == 0L) {
                            showToast("接收失败：${e.message ?: "无法写入 ${dir.absolutePath}"}")
                        }
                    }
                    Log.i(TAG, "startReceiveFile: 数据流结束, received=$received/$fileSize, cancel=$fileTransferCancel, paused=$transferPaused, streamBroken=$streamBroken")
                    LogUtil.connI("PC→手机 数据流结束: received=$received/$fileSize cancel=$fileTransferCancel paused=$transferPaused broken=$streamBroken")

                    if (fileTransferCancel && !transferPaused) {
                        // 真正取消（非暂停）：清空进度，删除不完整的文件
                        Log.w(TAG, "startReceiveFile: 传输被取消，删除不完整文件")
                        _transferFailed.tryEmit(CompletedTransfer(fileName, false))
                        try {
                            if (outFile.exists()) outFile.delete()
                            if (progressFile.exists()) progressFile.delete()
                        } catch (e: Exception) {
                            Log.w(TAG, "删除不完整文件失败: ${e.message}")
                        }
                        _fileTransferProgress.value = null
                        cancelFileTransferNotification()
                    } else if (transferPaused) {
                        // 暂停：保留进度状态和 resumeInfo，UI 显示"已暂停"，不清空进度
                        Log.i(TAG, "startReceiveFile: 传输已暂停，保留进度 received=$received/$fileSize")
                        // 更新 resumeInfo 的 offset 供继续时使用
                        resumeInfo?.resumeOffset = received
                        // 确保进度显示当前已接收量
                        _fileTransferProgress.value = TransferProgress(fileId, fileName, received, fileSize, true)
                        // 通知显示"已暂停"状态（仍 ongoing）
                        updateFileTransferNotification(fileName, received, fileSize, paused = true)
                    } else if (received >= fileSize) {
                        // 正常完成。分两步：先落到「可写的暂存目录」（保证断点续传能随机写），
                        // 收完后再发布到系统 Download（走 MediaStore），然后删掉暂存副本——
                        // 这样文件在系统 Download 里任何文件管理器都能看到，又不长期占两份空间。
                        progressFile.delete()
                        resumeInfo = null
                        sendAck(fileId)
                        Log.i(TAG, "startReceiveFile: 下载完成, received=$received")
                        LogUtil.connI("PC→手机 接收完成: $fileName ($received B)")
                        val published: String? =
                            if (isPublicDownloadDir(dir)) null else publishToPublicDownload(outFile, fileName)
                        if (published != null) {
                            try { outFile.delete() } catch (_: Exception) {}
                            try { progressFile.delete() } catch (_: Exception) {}
                            LogUtil.connI("PC→手机 已发布到系统 Download: $published")
                            showToast("已保存到 Download: $published")
                        } else {
                            showToast("文件接收完成: $fileName → ${outFile.absolutePath}")
                        }
                        _transferCompleted.value = true
                        // 本地那份文件：已发布到系统 Download 就给 content:// Uri（暂存副本已删），
                        // 否则给暂存文件路径。传输历史用它做缩略图 / 单击打开 / 长按重新上传。
                        val localForHistory = if (published == null) {
                            outFile.absolutePath
                        } else {
                            findPublicDownloadUri(published)?.toString() ?: ""
                        }
                        _completedTransfer.tryEmit(
                            CompletedTransfer(published ?: fileName, false, localForHistory)
                        )
                        // 「下载并打开」：这次是手机自己点名要的文件 → 收完自动打开
                        if (autoOpenAfterReceiveFileId == fileId) {
                            autoOpenAfterReceiveFileId = null
                            // published 非空说明已发布到系统 Download（名字可能被改成 xxx(1).ext），
                            // 这时按发布后的名字去 MediaStore 找；否则直接用刚收下的本地文件
                            emitAutoOpen(published ?: fileName, if (published == null) outFile else null)
                        }
                        _fileTransferProgress.value = null
                        // ⚠️ 完成前**强制**补一次 100% 的通知更新（2026-10-20）：
                        //    updateFileTransferNotification 有 400ms 节流，小文件会在
                        //    最后一次常规更新之前就传完 → 通知栏进度条停在 30% 之类的值。
                        try {
                            updateFileTransferNotification(fileName, fileSize, fileSize, paused = false, force = true)
                        } catch (_: Exception) {}
                        // M1/S4: 只在应用不在前台时显示系统通知，前台仅用Toast即可
                        val ctx = context
                        if (ctx != null && !isAppInForeground(ctx)) {
                            completeFileTransferNotification(fileName)
                        }
                    } else {
                        // 流提前结束（对端截断/网络异常）：先自动断点续传重试，别直接卡「已暂停」
                        if (!fileTransferCancel && !transferPaused && receiveAutoRetry < 3 && received > 0) {
                            receiveAutoRetry++
                            Log.w(TAG, "下载提前结束，自动续传 $receiveAutoRetry/3 received=$received/$fileSize")
                            try { progressFile.writeText(received.toString()) } catch (_: Exception) {}
                            resumeInfo = ResumeInfo(fileId, fileName, fileSize).apply { resumeOffset = received }
                            showToast("连接中断，正在自动续传… ($receiveAutoRetry/3)")
                            mainHandler.postDelayed({
                                if (!fileTransferCancel && !transferPaused) {
                                    startReceiveFile(fileId, fileName, fileSize)
                                }
                            }, 600)
                            return@launch
                        }
                        // 流中断但未取消/暂停（可能是对端暂停但消息未到达，或网络异常）
                        // 视为暂停处理：保留进度和 resumeInfo，等待对端的 resume/cancel 消息
                        // 不弹"中断"Toast，避免暂停被误显示为中断
                        Log.w(TAG, "startReceiveFile: 流中断未取消/暂停，视为暂停 received=$received/$fileSize")
                        resumeInfo?.resumeOffset = received
                        _fileTransferProgress.value = TransferProgress(fileId, fileName, received, fileSize, true)
                        updateFileTransferNotification(fileName, received, fileSize, paused = true)
                        armTransferStallWatchdog()   // 30s 后对端仍无动作则自动判定中断
                    }
                } else {
                    Log.e(TAG, "startReceiveFile: 下载失败 responseCode=$code")
                    showToast("接收文件失败: HTTP $code")
                    _fileTransferProgress.value = null
                    cancelFileTransferNotification()
                }
            } catch (e: Exception) {
                // 暂停/取消导致的 Socket closed 等异常不算错误
                if (transferPaused || fileTransferCancel) {
                    Log.w(TAG, "File receive interrupted (paused/cancelled): ${e.message}")
                } else {
                    Log.e(TAG, "File receive failed", e)
                    showToast("接收文件异常: ${e.message}")
                    _fileTransferProgress.value = null
                    cancelFileTransferNotification()
                }
            } finally {
                try { conn?.disconnect() } catch (e: Exception) {}
                currentConn = null
                fileReceiveState.remove(fileId)
            }
        }
    }

    /** 在主线程显示Toast */
    internal fun ConnectionManager.showToast(msg: String) {
        val ctx = context ?: return
        mainHandler.post {
            android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    // downloadChunk 已废弃（改为流式下载），保留空函数避免编译错误
    @Suppress("UNUSED_PARAMETER")
    internal suspend fun ConnectionManager.downloadChunk(fileId: String, partNum: Int): ByteArray? {
        return null
    }

    internal fun ConnectionManager.completeFileReceive(fileId: String) {
        cancelTransferStallWatchdog()
        _fileTransferProgress.value = null
        fileReceiveState.remove(fileId)
    }

    /**
     * sendAck 改为发送 file_complete（与协议一致）。
     */
    internal fun ConnectionManager.sendAck(fileId: String) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "file_complete")
                put("file_id", fileId)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    /** 向 PC 发送传输控制消息（pause/resume/cancel） */
    internal fun ConnectionManager.sendTransferControl(ctrl: String) {
        // 待确认接收阶段也要能带上 file_id（否则 PC 端收不到"手机拒绝了哪个文件"）
        val fileId = resumeInfo?.fileId ?: pendingSend?.fileId
            ?: pendingFileTransfer?.fileId ?: ""
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", "transfer_control")
                put("ctrl", ctrl)
                put("file_id", fileId)
            }
        }
        scope.launch { sendRaw(msg.toString()) }
        Log.i(TAG, "发送 transfer_control: ctrl=$ctrl, fileId=$fileId")
    }

    fun ConnectionManager.cancelTransfer() {
        cancelTransferStallWatchdog()
        fileTransferCancel = true
        transferPaused = false
        _transferPausedFromPc.value = false
        _transferCompleted.value = false
        // 强制中断当前 HTTP 连接
        try { currentConn?.disconnect() } catch (e: Exception) {}
        // 通知 PC 取消
        sendTransferControl("cancel")
        // Task 10: 分别 cancel 发送和接收 Job
        sendJob?.cancel()
        receiveJob?.cancel()
        resumeInfo = null
        pendingSend = null
        _fileTransferProgress.value = null
        // 同步移除文件接收通知
        cancelFileTransferNotification()
    }

    /** 暂停当前传输（中断HTTP连接，流式循环会检测 fileTransferCancel 并退出） */
    fun ConnectionManager.pauseTransfer() {
        fileTransferCancel = true
        transferPaused = true
        _transferPausedFromPc.value = true
        // 强制中断当前 HTTP 连接，避免缓冲区继续传输导致速度还在变
        try { currentConn?.disconnect() } catch (e: Exception) {}
        // 通知 PC 暂停
        sendTransferControl("pause")
    }

    /** 继续暂停的传输：通知 PC resume 后重新发起上传/下载（从头重发） */
    fun ConnectionManager.resumeTransfer() {
        cancelTransferStallWatchdog()
        transferPaused = false
        fileTransferCancel = false
        _transferPausedFromPc.value = false
        // 通知 PC resume（PC 端会重置 file_transfer_cancel）
        sendTransferControl("resume")
        // 用 resumeInfo 重新发起传输
        val info = resumeInfo
        if (info != null) {
            scope.launch {
                // 延迟 500ms，确保 PC 端先收到 resume 消息并重置 file_transfer_cancel
                delay(500)
                when {
                    info.file != null -> sendFileWifi(info.fileId, info.file, info.fileSize)
                    info.uri != null -> sendFileWifiFromUri(info.fileId, info.uri, info.fileName, info.fileSize)
                    else -> {
                        // PC→手机方向：重新触发下载
                        startReceiveFile(info.fileId, info.fileName, info.fileSize)
                    }
                }
            }
        } else {
            Log.w(TAG, "resumeTransfer: 没有 resumeInfo，无法恢复")
        }
    }

    /** 当前是否处于暂停状态（供 UI 查询） */
    fun ConnectionManager.isTransferPaused(): Boolean = transferPaused

    internal fun ConnectionManager.cancelTransferStallWatchdog() {
        transferStallRunnable?.let { mainHandler.removeCallbacks(it) }
        transferStallRunnable = null
    }

    internal fun ConnectionManager.armTransferStallWatchdog() {
        cancelTransferStallWatchdog()
        val r = Runnable {
            transferStallRunnable = null
            if (fileTransferCancel || transferPaused) return@Runnable   // 真暂停/取消由对端消息管理
            Log.w(TAG, "传输中断自愈: 30s 无对端恢复，清除暂停状态")
            transferPaused = false
            _transferPausedFromPc.value = false
            resumeInfo = null
            _fileTransferProgress.value = null
            cancelFileTransferNotification()
            showToast("传输已中断，请在电脑端重新发送")
        }
        transferStallRunnable = r
        mainHandler.postDelayed(r, 30_000L)
    }

    /** 重置取消标志，供继续传输前调用 */
    fun ConnectionManager.resetTransferCancel() {
        fileTransferCancel = false
    }

    /** 获取接收目录路径（用于通知显示） */
    fun ConnectionManager.getReceiveDirPath(): String? {
        return receiveDir?.absolutePath
    }

    internal fun ConnectionManager.autoInstallApk(path: String) {
        scope.launch {
            try {
                val file = java.io.File(path)
                if (!file.exists()) {
                    // 尝试在 Received 目录查找
                    val receivedFile = java.io.File(receiveDir, path.substringAfterLast("/"))
                    if (receivedFile.exists()) {
                        doInstallApk(receivedFile)
                    } else {
                        Log.e(TAG, "APK file not found: $path")
                    }
                } else {
                    doInstallApk(file)
                }
            } catch (e: Exception) {
                Log.e(TAG, "autoInstallApk failed", e)
            }
        }
    }

    /**
     * 安装已传完的 APK。
     *
     * 需求：**「扔给系统安装器」** —— 主体走系统安装器（`ACTION_VIEW`），
     * 不再拿 `pm install` 去静默装。
     *
     * 为什么改（原来先试 pm 静默、失败才回退）：
     *   · `pm install` 要 root 或 shell 权限，普通手机上基本必然失败，
     *     白等一次 `waitFor()`（阻塞在 IO 线程上）才回退，用户感觉"点了半天没反应"；
     *   · 更要紧的是**静默安装绕过用户的知情与确认**，装了什么、要什么权限用户都看不到。
     *     交给系统安装器才有正常的权限列表和「安装」确认。
     * 所以顺序反过来：先系统安装器；只有在**确实装不了**（没有安装器 Activity）时，
     * 才退回去试一次 pm 静默装，尽量别让这一步彻底没结果。
     */
    internal fun ConnectionManager.doInstallApk(file: java.io.File) {
        val ctx = context ?: return
        mainHandler.post {
            val handedOff = try {
                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    ctx, "${ctx.packageName}.fileprovider", file
                )
                intent.setDataAndType(uri, "application/vnd.android.package-archive")
                intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                Log.i(TAG, "APK handed to system installer: ${file.name}")
                android.widget.Toast.makeText(
                    ctx, "开始安装: ${file.name}\n请在系统安装器中确认", android.widget.Toast.LENGTH_LONG
                ).show()
                true
            } catch (e: Exception) {
                // 没有可处理 apk 的 Activity（精简系统 / 厂商裁剪）才会走到这里
                Log.e(TAG, "system installer unavailable, falling back to pm install", e)
                false
            }
            if (!handedOff) installApkViaPm(ctx, file)
        }
    }

    /** 兜底：系统安装器起不来时，尽量用 pm 静默装一次（多数机器会失败，仅作最后手段）。 */
    internal fun ConnectionManager.installApkViaPm(ctx: android.content.Context, file: java.io.File) {
        scope.launch {
            try {
                if (!isAdbAvailable()) {
                    android.widget.Toast.makeText(
                        ctx, "无法拉起系统安装器，请手动安装: ${file.name}",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                val result = Runtime.getRuntime()
                    .exec(arrayOf("sh", "-c", "pm install -r -t ${file.absolutePath}")).waitFor()
                mainHandler.post {
                    if (result == 0) {
                        android.widget.Toast.makeText(ctx, "已安装: ${file.name}", android.widget.Toast.LENGTH_SHORT).show()
                    } else {
                        android.widget.Toast.makeText(
                            ctx, "安装失败，请手动安装: ${file.name}", android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "pm install fallback failed", e)
                mainHandler.post {
                    android.widget.Toast.makeText(
                        ctx, "安装失败，请手动安装: ${file.name}", android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * 通用 action 发送方法（save.md 功能18 等）
     * @param action action 名称，如 "run_as_admin"
     * @param extra 额外字段
     */
    fun ConnectionManager.sendAction(action: String, extra: Map<String, Any> = emptyMap()) {
        val msg = buildJsonMessage {
            put("source", "phone")
            putJsonObject("data") {
                put("action", action)
                for ((k, v) in extra) {
                    when (v) {
                        is String -> put(k, v)
                        is Number -> put(k, v)
                        is Boolean -> put(k, v)
                    }
                }
            }
        }
        scope.launch { sendRaw(msg.toString()) }
    }

    // ============================== 电脑画面拉取（save.md 功能7 电脑→手机）==============================

    internal fun ConnectionManager.handleAppListRequest() {
        scope.launch {
            try {
                val pm = context?.packageManager ?: return@launch
                val infos = pm.getInstalledApplications(0)
                val arr = buildJsonArray {
                    for (info in infos) {
                        addJsonObject {
                            put("name", pm.getApplicationLabel(info).toString())
                            put("package", info.packageName)
                            put("system", (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
                            // 有没有启动入口。控制面板的「应用启动器」只列能启动的 ——
                            // getInstalledApplications 会把没有 Activity 的系统服务也带出来，
                            // 那些点了没反应。电脑端据此过滤（2026-10-07 加）。
                            put("launchable",
                                pm.getLaunchIntentForPackage(info.packageName) != null)
                            put("version", try {
                                pm.getPackageInfo(info.packageName, 0).versionName ?: ""
                            } catch (e: Exception) { "" })
                            // APK 大小（字节）
                            put("size", try {
                                java.io.File(info.sourceDir).length()
                            } catch (e: Exception) { 0L })
                            // 安装时间（毫秒时间戳）
                            put("install_time", try {
                                pm.getPackageInfo(info.packageName, 0).firstInstallTime
                            } catch (e: Exception) { 0L })
                        }
                    }
                }
                val msg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "app_list")
                        put("apps", arr)
                    }
                }
                sendRaw(msg.toString())
            } catch (e: Exception) {
                Log.e(TAG, "App list failed", e)
            }
        }
    }

    @Suppress("DEPRECATION")
    internal fun ConnectionManager.handleAppUninstallRequest(pkg: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val intent = android.content.Intent(android.content.Intent.ACTION_DELETE,
                    android.net.Uri.parse("package:$pkg"))
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                context?.startActivity(intent)
                sendAction("app_uninstall_result", mapOf("package" to pkg, "success" to true))
            } catch (e: Exception) {
                sendAction("app_uninstall_result", mapOf("package" to pkg, "success" to false, "error" to (e.message ?: "")))
            }
        }
    }

    internal fun ConnectionManager.handleAppApkRequest(pkg: String) {
        scope.launch(Dispatchers.IO) {
            try {
                val pm = context?.packageManager ?: return@launch
                val appInfo = pm.getApplicationInfo(pkg, 0)
                val apkPath = appInfo.sourceDir
                if (apkPath != null && File(apkPath).exists()) {
                    sendFile(File(apkPath))
                } else {
                    sendAction("app_apk_result", mapOf("package" to pkg, "success" to false, "error" to "APK not found"))
                }
            } catch (e: Exception) {
                sendAction("app_apk_result", mapOf("package" to pkg, "success" to false, "error" to (e.message ?: "")))
            }
        }
    }

    // ============================== 文件管理 ==============================

    /** MediaStore 虚拟根：图片 / 视频 / 音频 / 下载 / 文档。零权限即可枚举。 */
    internal fun ConnectionManager.mediaStoreRoots(): List<FileEntry> = listOf(
        FileEntry("图片", "ms:image", 0, true, 0),
        FileEntry("视频", "ms:video", 0, true, 0),
        FileEntry("音频", "ms:audio", 0, true, 0),
        FileEntry("下载", "ms:download", 0, true, 0),
        FileEntry("文档 / 其他", "ms:doc", 0, true, 0)
    )

    /** 是否是存储根目录（电脑端默认就是打开这里）。 */
    internal fun ConnectionManager.isStorageRootPath(path: String): Boolean {
        val p = path.trim().trimEnd('/')
        if (p.isEmpty()) return true
        val roots = listOf(
            "/storage/emulated/0", "/sdcard",
            Environment.getExternalStorageDirectory()?.absolutePath?.trimEnd('/') ?: ""
        )
        return roots.any { it.isNotEmpty() && it == p }
    }

    /**
     * 用 MediaStore 枚举某一层目录。
     *
     * 路径形态：`ms:<bucket>` 或 `ms:<bucket>/<相对路径>`，bucket ∈ image/video/audio/download/doc。
     * 语义刻意做得很简单，避免出现「同一条目既像目录又像文件」的歧义：
     * - 在分类根（`ms:image`）：只列出下一级**目录**（来自 RELATIVE_PATH 的首段，如 DCIM、Pictures）；
     * - 在子目录（`ms:image/DCIM/Camera`）：列出该目录下的**文件**，以及更深一级的子目录。
     */
    internal fun ConnectionManager.queryMediaStore(path: String): List<FileEntry> {
        val ctx = context ?: return emptyList()
        val out = ArrayList<FileEntry>()
        val body = path.removePrefix("ms:")
        val slash = body.indexOf('/')
        val bucket = if (slash >= 0) body.substring(0, slash) else body
        val sub = if (slash >= 0) body.substring(slash + 1).trim('/') else ""

        val collection = android.provider.MediaStore.Files.getContentUri("external")
        val proj = arrayOf(
            android.provider.MediaStore.MediaColumns._ID,
            android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
            android.provider.MediaStore.MediaColumns.SIZE,
            android.provider.MediaStore.MediaColumns.DATE_MODIFIED,
            android.provider.MediaStore.MediaColumns.RELATIVE_PATH
        )
        // 注意：MediaStore.Files.FileColumns 是 Java 嵌套接口，Kotlin 里不能把它当值赋给变量，
        // 只能逐处用全限定名访问其静态常量。
        val selection: String
        val selectionArgs: Array<String>
        when (bucket) {
            "image" -> {
                selection = "media_type=?"
                selectionArgs = arrayOf(
                    android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString())
            }
            "video" -> {
                selection = "media_type=?"
                selectionArgs = arrayOf(
                    android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString())
            }
            "audio" -> {
                selection = "media_type=?"
                selectionArgs = arrayOf(
                    android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO.toString())
            }
            "download" -> {
                selection = "relative_path LIKE ?"
                selectionArgs = arrayOf("Download%")
            }
            "doc" -> {
                selection = "media_type=?"
                selectionArgs = arrayOf(
                    android.provider.MediaStore.Files.FileColumns.MEDIA_TYPE_NONE.toString())
            }
            else -> return emptyList()
        }

        val dirs = LinkedHashSet<String>()
        var cursor: android.database.Cursor? = null
        try {
            cursor = ctx.contentResolver.query(
                collection, proj, selection, selectionArgs,
                android.provider.MediaStore.MediaColumns.DATE_MODIFIED + " DESC"
            )
            while (cursor != null && cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val name = cursor.getString(1) ?: continue
                val size = cursor.getLong(2)
                val modified = cursor.getLong(3) * 1000L
                val rel = (cursor.getString(4) ?: "").trim('/')
                if (sub.isEmpty()) {
                    val seg = rel.substringBefore('/')
                    if (seg.isNotEmpty()) dirs.add(seg)
                } else if (rel == sub) {
                    val uri = android.content.ContentUris.withAppendedId(collection, id).toString()
                    out.add(FileEntry(name, "ms:uri:$uri", size, false, modified))
                } else if (rel.startsWith("$sub/")) {
                    val seg = rel.removePrefix("$sub/").substringBefore('/')
                    if (seg.isNotEmpty()) dirs.add(seg)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "queryMediaStore failed: $path", e)
        } finally {
            try {
                cursor?.close()
            } catch (_: Exception) {
            }
        }

        // 目录在前，文件在后（按修改时间倒序），与真实文件系统浏览的观感一致
        val result = ArrayList<FileEntry>()
        for (d in dirs.sorted()) {
            val childPath = if (sub.isEmpty()) "ms:$bucket/$d" else "ms:$bucket/$sub/$d"
            result.add(FileEntry(d, childPath, 0, true, 0))
        }
        result.addAll(out.sortedByDescending { it.modified })
        return result
    }

    /** 发送文件列表（通用条目版）。 */
    internal fun ConnectionManager.sendFileListEntries(path: String, entries: List<FileEntry>) {
        scope.launch {
            try {
                val arr = buildJsonArray {
                    for (e in entries) {
                        addJsonObject {
                            put("name", e.name)
                            put("path", e.path)
                            put("size", e.size)
                            put("is_dir", e.isDir)
                            put("modified", e.modified)
                        }
                    }
                }
                val msg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "file_list")
                        put("path", path)
                        put("files", arr)
                    }
                }
                sendRaw(msg.toString())
            } catch (e: Exception) {
                Log.e(TAG, "sendFileListEntries failed", e)
            }
        }
    }

    /**
     * 处理来自PC端的文件列表请求。根据通道类型和权限状态，返回适当的结果：
     * - ADB通道：直接使用adb shell ls，不受存储权限限制
     * - MediaStore 虚拟路径（ms:…）：用 MediaStore 枚举，Android 10 零权限可用
     * - 真实路径 + 有 MANAGE_EXTERNAL_STORAGE：按文件系统浏览
     */
    internal fun ConnectionManager.handleFileListRequest(path: String) {
        scope.launch {
            try {
                if (context == null) {
                    sendEmptyFileList(path, false)
                    return@launch
                }

                // 如果是ADB通道，直接使用shell命令，不受存储权限限制
                if (ConnectionManager._currentChannel.value == ChannelType.ADB) {
                    // ADB模式：可通过shell访问，不检查权限
                    val files = try {
                        // 通过adb shell获取文件列表
                        val output = execAdbShellCommand("ls -la ${path.replace(" ", "\\")}")
                        if (output.isNullOrEmpty()) emptyArray() else parseAdbOutput(output)
                    } catch (e: Exception) {
                        Log.w(TAG, "ADB shell list failed, trying Java File: ${e.message}")
                        // 回退到Java File（可能受权限限制）
                        File(path).listFiles() ?: emptyArray()
                    }
                    sendFileList(path, files)
                    return@launch
                }

                // WIFI/PAW 通道：
                // ① 虚拟根 / MediaStore 路径 → 走 MediaStore 枚举。
                //    为什么必须这样：Android 10 + targetSdk 36 强制 Scoped Storage，而
                //    MANAGE_EXTERNAL_STORAGE 是 Android 11+ 才存在的权限，本机恒为 false，
                //    旧逻辑只能降级去列公共 Download，目录一空电脑端就「看不到手机文件」。
                //    MediaStore 零权限、Android 10 可用，覆盖图片/视频/音频/下载/文档。
                if (path.isEmpty() || path == "/" || path == "ms:" || path == "ms:/") {
                    sendFileListEntries("ms:", mediaStoreRoots())
                    return@launch
                }
                if (path.startsWith("ms:")) {
                    sendFileListEntries(path, queryMediaStore(path))
                    return@launch
                }

                // ② 能真的读到公共存储（有 legacy 存储或 Android 11+ 的「所有文件访问」）
                //    → 按真实文件系统路径浏览，电脑端默认就是 /storage/emulated/0/
                var files: Array<File>? = null
                var usedPath = path

                if (hasStoragePermission()) {
                    val dir = File(path)
                    if (dir.exists() && dir.isDirectory) {
                        files = dir.listFiles()
                    } else {
                        Log.w(TAG, "Path $path exists/isDirectory false, trying fallback")
                    }
                }

                // 如果没有权限或路径无效，尝试公共目录作为降级方案
                if (files == null || files.isEmpty()) {
                    // 尝试使用标准的Download目录（不需要特殊权限即可访问公共媒体）
                    val downloadDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    if (downloadDir.exists() && downloadDir.isDirectory) {
                        Log.i(TAG, "Using fallback DOWNLOAD directory due to storage permission")
                        files = downloadDir.listFiles()
                        usedPath = downloadDir.absolutePath
                    }
                }

                if (files == null || files.isEmpty()) {
                    // 存储根目录也读不到（例如设备不支持 legacy 存储、又没有「所有文件访问」）
                    // → 降级为 MediaStore 媒体库，至少让电脑端看得到内容，而不是一片空白。
                    if (isStorageRootPath(path)) {
                        Log.i(TAG, "存储根目录不可读，降级为 MediaStore 媒体库")
                        sendFileListEntries("ms:", mediaStoreRoots())
                        return@launch
                    }
                    // 不再自动跳转系统设置页（避免每次连接都被弹到应用详情/设置页）
                    // 改为上报 need_storage_permission，由 PC 端显示「授予存储权限」按钮，用户点按才跳转
                    val needPerm = !hasStoragePermission()
                    sendEmptyFileList(usedPath, needPerm)
                    return@launch
                }

                sendFileList(usedPath, files)
            } catch (e: Exception) {
                    Log.e(TAG, "File list failed", e)
                    // 错误时也尝试发送空列表避免死锁
                    sendEmptyFileList(path, false)
                }
        }
    }

    @Suppress("UNUSED_PARAMETER")
    internal fun ConnectionManager.execAdbShellCommand(command: String): String {
        // 简化的ADB shell命令执行，实际实现可能需要通过ADB连接
        // 这里作为一个stub，实际应与ADB通道集成
        return ""
    }

    internal fun ConnectionManager.parseAdbOutput(@Suppress("UNUSED_PARAMETER") output: String): Array<File> {
        // 解析ls -la输出，返回File对象数组
        // 由于在协程中，实际应创建虚拟文件信息而非真实File对象
        return emptyArray()
    }

    internal fun ConnectionManager.sendFileList(path: String, files: Array<File>) {
        scope.launch {
            try {
                val arr = buildJsonArray {
                    for (f in files) {
                        addJsonObject {
                            put("name", f.name)
                            put("path", f.absolutePath)
                            put("size", f.length())
                            put("is_dir", f.isDirectory)
                            put("modified", f.lastModified())
                        }
                    }
                }
                val msg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "file_list")
                        put("path", path)
                        put("files", arr)
                    }
                }
                sendRaw(msg.toString())
            } catch (e: Exception) {
                Log.e(TAG, "sendFileList failed", e)
            }
        }
    }

    internal fun ConnectionManager.sendEmptyFileList(path: String, needStoragePermission: Boolean = false) {
        scope.launch {
            try {
                val msg = buildJsonMessage {
                    put("source", "phone")
                    putJsonObject("data") {
                        put("action", "file_list")
                        put("path", path)
                        put("files", buildJsonArray {})
                        put("need_storage_permission", needStoragePermission)
                    }
                }
                sendRaw(msg.toString())
            } catch (e: Exception) {
                Log.e(TAG, "sendEmptyFileList failed", e)
            }
        }
    }

    // Note: The original handleFileListRequest has been replaced with the above implementation that includes
    // permission checking, ADB channel handling, and fallback to public directories.

    internal fun ConnectionManager.handleFileDelete(path: String, isDir: Boolean) {
        scope.launch {
            try {
                val f = File(path)
                if (isDir) f.deleteRecursively() else f.delete()
            } catch (e: Exception) {
                Log.e(TAG, "File delete failed", e)
            }
        }
    }

    internal fun ConnectionManager.handleFileRename(oldPath: String, newPath: String) {
        scope.launch {
            try {
                File(oldPath).renameTo(File(newPath))
            } catch (e: Exception) {
                Log.e(TAG, "File rename failed", e)
            }
        }
    }

    internal fun ConnectionManager.handleFileMkdir(path: String) {
        scope.launch {
            try {
                File(path).mkdirs()
            } catch (e: Exception) {
                Log.e(TAG, "File mkdir failed", e)
            }
        }
    }

    internal fun ConnectionManager.handleFileCopy(src: String, dst: String, isDir: Boolean) {
        scope.launch {
            try {
                val srcFile = File(src)
                val dstFile = File(dst)
                if (isDir) {
                    srcFile.copyRecursively(dstFile, overwrite = true)
                } else {
                    srcFile.copyTo(dstFile, overwrite = true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "File copy failed", e)
            }
        }
    }

    internal fun ConnectionManager.handleSendFileRequest(path: String) {
        scope.launch {
            try {
                // MediaStore 条目：path 形如 ms:uri:<contentUri>，用 ContentResolver 打开。
                // Scoped Storage 下公共目录里的非媒体文件不允许按真实路径读取，
                // 必须走 URI，否则会 EACCES（这也是「下载手机文件失败」的常见原因）。
                if (path.startsWith("ms:uri:")) {
                    val uriStr = path.removePrefix("ms:uri:")
                    if (uriStr.isNotEmpty()) {
                        sendFile(android.net.Uri.parse(uriStr), null)
                        return@launch
                    }
                }
                sendFile(File(path))
            } catch (e: Exception) {
                Log.e(TAG, "Send file request failed", e)
            }
        }
    }

    // ============================== 截图 ==============================
