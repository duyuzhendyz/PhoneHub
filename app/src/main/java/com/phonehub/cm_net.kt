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

    internal fun ConnectionManager.getBaseUrl(): String {
        return when (_currentChannel.value) {
            ChannelType.ADB -> "http://127.0.0.1:$connectPort"
            // PAW = Cloudflare 隧道。注意电脑那侧是「本地端口代理」：
            //   <隧道地址>/<端口>/<路径> → 本机 <端口>/<路径>
            // 所以 base 必须带上端口（<隧道地址>/<端口>），见 pawBase()。
            ChannelType.PAW -> pawBase()
            else -> "http://${pcIp ?: DEFAULT_IP}:$connectPort"
        }
    }

    fun ConnectionManager.getBaseUrlPublic(): String = getBaseUrl()

    /**
     * 手机端「电脑声音」WebView 页要加载的网址。
     * 把主通道地址（58627）的 host 换成音频网页端口 4598：
     *   - ADB 通道：adb reverse 已把 4598→4598 转好，用 http://127.0.0.1:4598/
     *   - LAN/WiFi 直连：http://<电脑IP>:4598/
     *   - PAW 隧道：隧道只转发 58627，音频页不可达（本地收听特性，远端无意义）
     */
    fun ConnectionManager.getPcAudioWebUrl(): String? {
        // 隧道访问：用户那侧是「本地端口代理」，任意端口都能按 <隧道地址>/<端口>/ 访问，
        // 所以音频网页就是 <隧道根>/4598/（页面里的 WebSocket 会自己拼 /4599/audio）。
        if (_currentChannel.value == ChannelType.PAW) {
            val root = pawRoot()
            return if (root.isEmpty()) null else "$root/$AUDIO_HTTP_PORT/"
        }
        return try {
            val u = java.net.URL(getBaseUrl())
            "${u.protocol}://${u.host}:$AUDIO_HTTP_PORT/"
        } catch (_: Exception) {
            "http://127.0.0.1:$AUDIO_HTTP_PORT/"
        }
    }

    /**
     * 手机端「移动路线图（LiveMap）」要连的电脑端地址（LiveMap 服务在电脑端 5678）。
     *
     * 与「电脑声音」同一套逻辑：隧道访问时电脑那侧是「本地端口代理」，
     * 必须用 <隧道根>/<端口> 的形式 —— 否则 LiveMap 页里那个写死的局域网默认地址
     * 在外网根本到不了电脑，表现就是「只能用局域网，切不到 Cloudflare」。
     *   - ADB 通道：http://127.0.0.1:5678
     *   - LAN/WiFi ：http://<电脑IP>:5678
     *   - PAW 隧道 ：<隧道根>/5678
     */
    fun ConnectionManager.getLiveMapBaseUrl(): String {
        return when (_currentChannel.value) {
            ChannelType.PAW -> {
                val root = pawRoot()
                if (root.isEmpty()) "http://${pcIp ?: DEFAULT_IP}:$LIVEMAP_PORT"
                else "$root/$LIVEMAP_PORT"
            }
            ChannelType.ADB -> "http://127.0.0.1:$LIVEMAP_PORT"
            else -> "http://${pcIp ?: DEFAULT_IP}:$LIVEMAP_PORT"
        }
    }

    /**
     * 投屏引擎（参考工程那套）要用的电脑地址。
     *
     * 只有 LAN/WiFi 直连时才有真实的电脑 IP 可用：ADB 通道下 pcIp 是 adb forward 的
     * 127.0.0.1（只有本 app 的 HTTP 请求有意义，投屏的 /upload 走不通），PAW 是云端隧道
     * 地址，二者都不适用 —— 这时返回 null，让投屏页用参考工程的默认地址（用户自己填）。
     */
    fun ConnectionManager.getPcHostForMirror(): String? {
        return when (_currentChannel.value) {
            // ADB 的 127.0.0.1 只是 adb forward 出来的本机 HTTP 通道，投屏的 /upload 走不通。
            // 投屏要的是真实局域网地址 → 退回「上次直连成功时缓存的局域网 IP」
            // （缓存只在直连成功时写入，见 connect() 里 cacheIp 的调用点）。
            // 2026-10-06：原来这里直接返回 null，导致 ADB 通道下投屏页只能退回硬编码 IP；
            // 改成用缓存兜底后，投屏地址在三种通道下都能自动推导。
            ChannelType.ADB -> getCachedIp()?.takeIf { it.isNotBlank() }
            // Cloudflare 隧道：返回隧道根，投屏服务会拼成 <隧道根>/<端口> 上传
            // （电脑那侧是本地端口代理，需要 cloudflared 里加一条 <隧道根>/5423 → 本机 5423）
            ChannelType.PAW -> pawRoot().takeIf { it.isNotBlank() }
            // WiFi 直连：pcIp 就是真实局域网 IP；断线后仍可用缓存兜底
            else -> (pcIp ?: getCachedIp())?.takeIf { it.isNotBlank() }
        }
    }

    fun ConnectionManager.sendFrameToPc(frameData: ByteArray, type: String = "camera") {
        try {
            val url = URL("${getBaseUrl()}/api/phone_frame?type=$type")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer $secretToken")
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setRequestProperty("Connection", "keep-alive")
            conn.doOutput = true
            conn.connectTimeout = 1000
            conn.readTimeout = 1000
            conn.useCaches = false
            conn.setFixedLengthStreamingMode(frameData.size)
            conn.outputStream.write(frameData)
            conn.outputStream.flush()
            conn.outputStream.close()
            conn.responseCode  // trigger request
            // 关键：读完响应体且**不调 disconnect()**，socket 才会回连接池被下一帧复用。
            // 逐帧新建 TCP 在摄像头这种高频推送下，握手/挥手的开销非常可观（投屏侧同样处理）。
            try {
                conn.inputStream?.use { it.readBytes() }
            } catch (_: Exception) {}
        } catch (e: Exception) {
            // ignore
        }
    }

    // 说明：手机→电脑的帧/音频上传（sendFrameToPc 的 mirror 分支、sendAudioToPc）
    // 已随投屏搬到 PhoneHubMirrorService：它直接按参考工程协议 POST 电脑的 5423
    // （/upload、/audio_start、/audio）。摄像头预览帧仍走 sendFrameToPc(type="camera")。

    // S8b: 发送电脑摄像头推流控制命令（start/stop）- 手机→PC方向
    fun ConnectionManager.sendPcCameraCommand(action: String) {
        try {
            val url = URL("${getBaseUrl()}/api/pc_camera_command")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Authorization", "Bearer $secretToken")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.connectTimeout = 2000
            conn.readTimeout = 2000
            
            // 发送JSON命令
            val command = """{"action":"$action"}"""
            conn.outputStream.write(command.toByteArray(Charsets.UTF_8))
            conn.outputStream.flush()
            conn.outputStream.close()
            conn.responseCode
            conn.disconnect()
            Log.i(TAG, "Sent PC camera command: $action")
        } catch (e: Exception) {
            Log.e(TAG, "sendPcCameraCommand failed", e)
        }
    }

    // ============================== PC 文件浏览 ==============================
