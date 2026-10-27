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
     * FTP 目标主机：优先当前 PC 地址；ADB(adb reverse) 通道下 pcIp 会是 127.0.0.1，
     * 而 FTP 走不了 reverse 转发，这种情况退回缓存的局域网 IP（FTP 只在局域网可用）。
     */
    internal fun ConnectionManager.ftpHost(): String {
        val p = pcIp
        if (!p.isNullOrBlank() && p != "127.0.0.1" && p != "localhost") return p
        val cached = getCachedIp()
        if (!cached.isNullOrBlank()) return cached
        return DEFAULT_IP
    }

    /** Windows 路径 → FTP 路径："C:\\Windows\\x" → "/C:/Windows/x"（服务端虚拟根用带冒号的盘符） */
    internal fun ConnectionManager.toFtpPath(winPath: String): String {
        val p = winPath.trim().replace('\\', '/')
        if (p.isEmpty()) return "/"
        val withSlash = if (p.startsWith("/")) p else "/$p"
        return withSlash.replace("//", "/")
    }

    /** 开一条 FTP 连接跑一段逻辑，用完即关（LAN 握手很快，不做连接池） */
    internal fun <T> ConnectionManager.withFtp(block: (FtpClient) -> T): T {
        val c = FtpClient(ftpHost(), FTP_PORT, FTP_USER, FTP_PASS)
        try {
            c.connect()
            return block(c)
        } finally {
            c.closeQuietly()
        }
    }

    /** 下载 PC 文件写进 out（供手机保存到 Download 目录）。 */
    fun ConnectionManager.ftpDownload(path: String, out: java.io.OutputStream): Long =
        withFtp { it.retrieve(toFtpPath(path), out) }

    /** 列磁盘：FTP 虚拟根 "/" 就是各盘符。FTP 拿不到容量，total/free 记 0（界面按 0 不显示容量）。 */
    fun ConnectionManager.fetchPcDrives(callback: (List<PcDriveInfo>) -> Unit) {
        scope.launch {
            val drives = withContext(Dispatchers.IO) {
                try {
                    withFtp { c ->
                        c.list("/")
                            .filter { it.isDir }
                            .map { e ->
                                val letter = e.name.trim().trimEnd(':')
                                PcDriveInfo(
                                    name = "$letter:\\", label = "FTP",
                                    total = 0L, used = 0L, free = 0L
                                )
                            }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "FTP 列磁盘失败", e)
                    emptyList()
                }
            }
            withContext(Dispatchers.Main) { callback(drives) }
        }
    }

    fun ConnectionManager.fetchPcFiles(path: String, callback: (List<PcFileInfo>, String) -> Unit) {
        scope.launch {
            val files = withContext(Dispatchers.IO) {
                try {
                    withFtp { c ->
                        c.list(toFtpPath(path)).map { e ->
                            PcFileInfo(
                                name = e.name, isDir = e.isDir,
                                size = e.size, modified = e.modified
                            )
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "FTP 列目录失败: $path", e)
                    emptyList()
                }
            }
            withContext(Dispatchers.Main) { callback(files, path) }
        }
    }

    // W1: 电脑文件操作（属性/删除/重命名/复制）—— 同样全部改走 FTP
    fun ConnectionManager.pcFileInfo(path: String, callback: (Map<String, String>?) -> Unit) {
        scope.launch {
            val map = withContext(Dispatchers.IO) {
                try {
                    withFtp { c ->
                        val e = c.stat(toFtpPath(path)) ?: return@withFtp null
                        mutableMapOf(
                            "name" to e.name,
                            "is_dir" to e.isDir.toString(),
                            "size" to e.size.toString(),
                            // 界面按「秒」再乘 1000 格式化，这里统一给秒
                            "created" to "0",
                            "modified" to (e.modified / 1000).toString(),
                            "ext" to e.name.substringAfterLast('.', "")
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "FTP 属性失败: $path", e)
                    null
                }
            }
            withContext(Dispatchers.Main) { callback(map) }
        }
    }

    fun ConnectionManager.pcFileDelete(path: String, callback: (Boolean, String) -> Unit) {
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                try {
                    withFtp { it.delete(toFtpPath(path)) }
                    Pair(true, "")
                } catch (e: Exception) {
                    Log.e(TAG, "FTP 删除失败: $path", e)
                    Pair(false, e.message ?: "删除失败")
                }
            }
            withContext(Dispatchers.Main) { callback(r.first, r.second) }
        }
    }

    fun ConnectionManager.pcFileRename(path: String, newName: String, callback: (Boolean, String) -> Unit) {
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                try {
                    // FTP 的重命名要给"新路径"，所以拼上原目录
                    val sep = if (path.contains('\\')) "\\" else "/"
                    val parent = path.substringBeforeLast(sep, "")
                    val target = if (parent.isEmpty()) newName else "$parent$sep$newName"
                    withFtp { it.rename(toFtpPath(path), toFtpPath(target)) }
                    Pair(true, "")
                } catch (e: Exception) {
                    Log.e(TAG, "FTP 重命名失败: $path", e)
                    Pair(false, e.message ?: "重命名失败")
                }
            }
            withContext(Dispatchers.Main) { callback(r.first, r.second) }
        }
    }

    /**
     * 复制：FTP 协议没有服务端复制，这里"下载到手机临时文件再传回去"。
     * 大文件会慢（等于走了一遍来回），但功能是对的；失败会明确报错。
     */
    fun ConnectionManager.pcFileCopy(path: String, destDir: String, callback: (Boolean, String) -> Unit) {
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                var tmpFile: java.io.File? = null
                try {
                    val name = path.substringAfterLast('\\').substringAfterLast('/')
                    val cacheDir = context?.cacheDir
                        ?: return@withContext Pair(false, "没有可用的缓存目录")
                    val tmp = java.io.File(cacheDir, "ftp_copy_${System.currentTimeMillis()}_$name")
                    tmpFile = tmp
                    java.io.FileOutputStream(tmp).use { fos ->
                        withFtp { it.retrieve(toFtpPath(path), fos) }
                    }
                    val sep = if (destDir.contains('\\')) "\\" else "/"
                    val target = destDir.trimEnd('\\', '/') + sep + name
                    java.io.FileInputStream(tmp).use { fis ->
                        withFtp { it.store(toFtpPath(target), fis) }
                    }
                    Pair(true, "复制成功")
                } catch (e: Exception) {
                    Log.e(TAG, "FTP 复制失败: $path", e)
                    Pair(false, e.message ?: "复制失败")
                } finally {
                    try { tmpFile?.delete() } catch (_: Exception) {}
                }
            }
            withContext(Dispatchers.Main) { callback(r.first, r.second) }
        }
    }
