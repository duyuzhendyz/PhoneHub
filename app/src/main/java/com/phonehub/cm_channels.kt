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

    fun ConnectionManager.getPawUrl(): String = pawUrl

    fun ConnectionManager.getSecretToken(): String = secretToken

    fun ConnectionManager.setPawConfig(url: String, token: String) {
        pawUrl = url
        secretToken = token
        val ctx = context ?: return
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_PAW_URL, url)
            .putString(KEY_PAW_TOKEN, token)
            .apply()
    }

    /**
     * 把令牌写入统一存储键（KEY_PAW_TOKEN）。
     * 直连页 / 隧道页都是同一个 secretToken，所以只保留这一份，避免多处副本不同步。
     */
    internal fun ConnectionManager.persistSecretToken(token: String) {
        if (token.isBlank()) return
        secretToken = token
        val ctx = context ?: return
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_PAW_TOKEN, token)
            .apply()
    }

    /**
     * 把「隧道地址」根拼上本机端口，得到真正可用的 base：
     *   <隧道地址>/<端口>   →  反代转发到本机 <端口>
     * 若用户已经粘了带端口结尾的地址，就不再重复拼接。
     */
    internal fun ConnectionManager.pawBaseWithPort(): String {
        val root = pawRoot()
        if (root.isEmpty()) return ""
        if (root.substringAfterLast('/') == connectPort.toString()) return root
        return "$root/$connectPort"
    }

    /** 用户填的隧道根地址（不带末尾斜杠），如 https://xxx.trycloudflare.com */
    internal fun ConnectionManager.pawRoot(): String = pawUrl.trim().trimEnd('/')

    /** 当前生效的隧道 base = <隧道根>/<端口>（地址已带该端口结尾则不重复拼）。 */
    internal fun ConnectionManager.pawBase(): String = pawBaseWithPort()

    internal fun ConnectionManager.loadPawConfig() {
        val ctx = context ?: return
        val prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()

        // 兼容旧版本：早期隧道配置分散在 cached_paw_url / cached_paw_token 里（UI 写，
        // 本类读不到），现在统一为 KEY_PAW_URL / KEY_PAW_TOKEN。首次启动迁移一次。
        if (!prefs.contains(KEY_PAW_URL)) {
            prefs.getString("cached_paw_url", null)?.takeIf { it.isNotBlank() }
                ?.let { editor.putString(KEY_PAW_URL, it) }
        }
        if (!prefs.contains(KEY_PAW_TOKEN)) {
            prefs.getString("cached_paw_token", null)?.takeIf { it.isNotBlank() }
                ?.let { editor.putString(KEY_PAW_TOKEN, it) }
        }

        // 读取（迁移后的）配置。
        // 注意两个曾经的 bug：
        //  1) 旧版读完 KEY_PAW_TOKEN 后又把它 remove 掉（当成"旧缓存"清理），而它正是存储键本身，
        //     导致自定义 token 只能活一个进程，再启动就回落默认值 → 认证 403 且没有提示；
        //  2) 旧版从不回读 KEY_PAW_URL，重启后 pawUrl 变空字符串 → PAW 通道地址为空。
        pawUrl = prefs.getString(KEY_PAW_URL, DEFAULT_PAW_URL) ?: DEFAULT_PAW_URL
        secretToken = prefs.getString(KEY_PAW_TOKEN, DEFAULT_SECRET_TOKEN) ?: DEFAULT_SECRET_TOKEN

        // 清掉历史遗留键，避免以后又读出旧值
        for (legacy in listOf("cached_paw_url", "cached_paw_token", "cached_token")) {
            if (prefs.contains(legacy)) editor.remove(legacy)
        }
        editor.apply()
    }

    fun ConnectionManager.connect(ip: String = DEFAULT_IP, port: Int = DEFAULT_PORT, token: String = DEFAULT_SECRET_TOKEN) {
        userConnectedIntent = true
        lastConnectFailReason = null
        // 持久化令牌（统一键 paw_token）：否则用户在连接页输入的自定义 token 只活在内存里，
        // 重启后回落默认值，直连/隧道都会 403。
        persistSecretToken(token)
        _connectionState.value = ConnectionState.CONNECTING
        _connectionMessage.value = "正在连接..."
        Log.i(TAG, "connect() called with ip=$ip, port=$port, adbAvailable=${isAdbAvailable()}")
        pcIp = ip
        connectPort = port
        // save.md 规则：本地缓存的电脑IP仅在直连成功时更新，失败不缓存
        // 因此此处不预先 cacheIp，等 testConnection 成功后再缓存

        connectJob?.cancel()
        connectJob = scope.launch {
            if (isAdbAvailable()) {
                _connectionMessage.value = "检测到 ADB 通道，尝试通过 ADB 连接..."
                val adbSuccess = testConnection("127.0.0.1", port)
                if (adbSuccess) {
                    _connectionMessage.value = "ADB 连接成功"
                    // ADB 直连成功，缓存局域网IP（便于 ADB 丢失后降级 WiFi）
                    cacheIp(ip)
                    startChannel(ChannelType.ADB)
                } else {
                    _connectionMessage.value = "ADB 连接失败，尝试 WiFi 直连..."
                    val wifiSuccess = testConnection(ip, port)
                    if (wifiSuccess) {
                        _connectionMessage.value = "WiFi 直连成功"
                        // WiFi 直连成功才缓存 IP（save.md：仅在直连成功时更新）
                        cacheIp(ip)
                        startChannel(ChannelType.WIFI)
                    } else {
                        val reason = lastConnectFailReason ?: "未知错误"
                        _connectionMessage.value = "WiFi 连接失败: $reason"
                        if (isActive && _currentChannel.value == ChannelType.NONE) {
                            _connectionState.value = ConnectionState.DISCONNECTED
                        }
                    }
                }
            } else {
                val success = testConnection(ip, port)
                if (success) {
                    _connectionMessage.value = "WiFi 直连成功"
                    // WiFi 直连成功才缓存 IP
                    cacheIp(ip)
                    startChannel(ChannelType.WIFI)
                } else {
                    val reason = lastConnectFailReason ?: "未知错误"
                    _connectionMessage.value = "WiFi 连接失败: $reason"
                    // 尝试 Cloudflare 隧道
                    _connectionMessage.value = "直连失败，尝试 Cloudflare 隧道..."
                    val pawSuccess = testPawConnection()
                    if (pawSuccess) {
                        _connectionMessage.value = "Cloudflare 隧道连接成功"
                        startChannel(ChannelType.PAW)
                    } else {
                        if (isActive && _currentChannel.value == ChannelType.NONE) {
                            _connectionState.value = ConnectionState.DISCONNECTED
                        }
                    }
                }
            }
        }
    }

    internal suspend fun ConnectionManager.testConnection(ip: String, port: Int = DEFAULT_PORT): Boolean {
        return try {
            val response = client?.get("http://$ip:$port/api/status") {
                timeout { requestTimeoutMillis = 5000 }
            }
            response?.status == HttpStatusCode.OK
        } catch (e: Exception) {
            Log.e(TAG, "Test connection failed to $ip:$port: ${e.javaClass.simpleName}: ${e.message}", e)
            lastConnectFailReason = e.message ?: e.javaClass.simpleName
            false
        }
    }

    // ============================== ADB 检测 ==============================

    fun ConnectionManager.isAdbAvailable(): Boolean {
        // 先检查 ADB server 端口 5037（PC 端检测用）
        val serverAvailable = try {
            val s = java.net.Socket()
            s.connect(java.net.InetSocketAddress("127.0.0.1", 5037), 300)
            s.close()
            true
        } catch (e: Exception) {
            Log.w(TAG, "ADB server 5037 检测失败: ${e.message}")
            false
        }
        if (serverAvailable) return true
        // 手机端：通过实际 HTTP 请求判断 ADB reverse 转发是否可用
        return try {
            val url = java.net.URL("http://127.0.0.1:$connectPort/api/status")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 1000
            conn.readTimeout = 1000
            conn.setRequestProperty("Authorization", "Bearer $secretToken")
            val ok = conn.responseCode == 200
            conn.disconnect()
            ok
        } catch (e: Exception) {
            Log.w(TAG, "ADB 通道状态探测失败: ${e.message}")
            false
        }
    }

    internal fun ConnectionManager.startAdbWatchdog() {
        adbWatchdogJob?.cancel()
        adbWatchdogJob = scope.launch {
            while (isActive) {
                delay(5000)
                if (!userConnectedIntent) continue
                val adb = isAdbAvailable()
                val cur = _currentChannel.value
                // PAW（Cloudflare 隧道）是用户手动选择的异地通道，不能被 ADB 自动抢走：
                // 同一局域网下 adb 往往可用，但改道后请求会打到 127.0.0.1，异地直接失效。
                if (adb && cur != ChannelType.ADB && cur != ChannelType.PAW) {
                    switchChannelImmediate(ChannelType.ADB)
                } else if (!adb && cur == ChannelType.ADB) {
                    downgradeFromAdb()
                }
            }
        }
    }

    internal fun ConnectionManager.downgradeFromAdb() {
        scope.launch {
            val ip = pcIp ?: DEFAULT_IP
            if (testConnection(ip)) {
                switchChannelImmediate(ChannelType.WIFI)
            } else {
                // switchChannelImmediate(ChannelType.PAW)  // 【禁止删除】PAW 降级
            }
        }
    }

    // ============================== 通道管理 ==============================

    internal fun ConnectionManager.startChannel(channel: ChannelType) {
        // 连接已通过 testConnection 验证成功，立即置为 CONNECTED 并设置对应通道
        when (channel) {
            ChannelType.ADB -> {
                _currentChannel.value = ChannelType.ADB
                _connectionState.value = ConnectionState.CONNECTED
                _connectionMessage.value = "已连接 - adb通道"
                startStatusPolling(ChannelType.ADB)
            }
            ChannelType.WIFI -> {
                _currentChannel.value = ChannelType.WIFI
                _connectionState.value = ConnectionState.CONNECTED
                _connectionMessage.value = "已连接 - WiFi 直连"
                startStatusPolling(ChannelType.WIFI)
            }
            ChannelType.PAW -> {
                _currentChannel.value = ChannelType.PAW
                _connectionState.value = ConnectionState.CONNECTED
                _connectionMessage.value = "已连接 - Cloudflare 隧道"
                startStatusPolling(ChannelType.PAW)
            }
            else -> {}
        }
        // 连接成功后发送剪贴板历史
        scope.launch {
            delay(500)
            sendClipboardHistoryToPc()
        }
    }

    /**
     * 立即切换通道（降级用）。升级请走 watchdog 累计确认。
     */
    internal fun ConnectionManager.switchChannelImmediate(target: ChannelType) {
        if (sendJob?.isActive == true || receiveJob?.isActive == true) {
            Log.i(TAG, "传输中，暂缓通道切换到 $target")
            return
        }
        val cur = _currentChannel.value
        if (cur == target) return
        Log.i(TAG, "通道切换: $cur -> $target")
        statusJob?.cancel()
        _currentChannel.value = target
        startChannel(target)
    }

    internal fun ConnectionManager.startStatusPolling(channel: ChannelType) {
        statusJob?.cancel()
        msgPollingJob?.cancel()
        statusJob = scope.launch {
            _currentChannel.value = channel
            var failCount = 0
            while (isActive) {
                try {
                    val baseUrl = getBaseUrl()
                    // 合并轮询：一次请求同时获取状态和消息，减轻网络负担
                    val t0 = System.currentTimeMillis()
                    val response = client?.get("$baseUrl/api/poll") {
                        timeout { requestTimeoutMillis = 8000 }
                    }
                    val rtt = System.currentTimeMillis() - t0
                    if (response?.status == HttpStatusCode.OK) {
                        val body = response.bodyAsText()
                        val json = Json.parseToJsonElement(body).jsonObject
                        // 处理状态信息
                        val statusInfo = json["status_info"]?.jsonObject
                        if (statusInfo != null) {
                            lastPcHeartbeatAt = System.currentTimeMillis()
                            _connectionState.value = ConnectionState.CONNECTED
                            _connectionLatency.value = rtt
                            _connectionMessage.value = "已连接 - ${channelName(channel)} (${rtt}ms)"
                            // 状态上报由 5 秒周期的 startStatusReportLoop 统一负责；
                            // 这里不再每次轮询都重复上报（避免 2Hz 全量电量/存储/序列化开销）
                            reconnectFailCount = 0
                        }
                        // 处理消息（兼容旧版 msg 单条和新版 msgs 数组）
                        val msgsArray = json["msgs"]?.jsonArray
                        if (msgsArray != null && msgsArray.isNotEmpty()) {
                            for (m in msgsArray) {
                                val msgObj = m.jsonObject
                                if (msgObj["activate"]?.jsonPrimitive?.contentOrNull != "ping") {
                                    handlePcMessage(msgObj)
                                }
                            }
                            // 有消息时立即再次轮询，快速处理堆积
                            continue
                        } else {
                            // 兼容旧版单条 msg
                            val msg = json["msg"]?.jsonObject
                            if (msg != null && msg["activate"]?.jsonPrimitive?.contentOrNull != "ping") {
                                handlePcMessage(msg)
                                continue
                            }
                        }
                        failCount = 0
                    } else {
                        failCount++
                        Log.w(TAG, "轮询失败 HTTP ${response?.status}, failCount=$failCount")
                    }
                } catch (e: Exception) {
                    failCount++
                    Log.w(TAG, "轮询异常: ${e.message}, failCount=$failCount")
                }
                // 连续失败达到阈值 → 判定电脑端已关闭/掉线，把状态改回「未连接」。
                // （原来失败只计数、从不改状态，电脑端退出后手机一直显示「已连接」。）
                // 电脑端恢复后，下一轮轮询成功会在此分支之后自动置回 CONNECTED。
                if (failCount >= POLL_FAIL_DISCONNECT &&
                    _connectionState.value != ConnectionState.DISCONNECTED
                ) {
                    LogUtil.connI("连续 $failCount 次轮询失败，判定电脑端已断开")
                    _connectionState.value = ConnectionState.DISCONNECTED
                    _connectionMessage.value = "未连接（电脑端无响应）"
                }
                // 锁屏/Doze 模式下网络受限，失败时退避等待再重试，而不是直接退出
                if (failCount >= 5) {
                    Log.w(TAG, "连续失败 $failCount 次，退避 5 秒后重试")
                    failCount = 0
                    delay(5000)
                } else if (failCount > 0) {
                    delay(1000L * failCount)  // 递增退避: 1s, 2s, 3s, 4s, 5s
                } else {
                    delay(500)
                }
            }
        }
    }

    internal fun ConnectionManager.startMsgPolling(@Suppress("UNUSED_PARAMETER") channel: ChannelType) {
        // 已合并到 startStatusPolling 的 /api/poll 轮询中，不再单独启动
        msgPollingJob?.cancel()
    }

    internal suspend fun ConnectionManager.handlePollFailure(channel: ChannelType, scope: CoroutineScope) {
        reconnectFailCount++
        if (reconnectFailCount >= RECONNECT_FAIL_THRESHOLD) {
            reconnectFailCount = 0
            when (channel) {
                ChannelType.ADB -> downgradeFromAdb()
                ChannelType.WIFI -> {
                    _connectionMessage.value = "WiFi 重连失败，尝试 Cloudflare 隧道..."
                    if (testPawConnection()) {
                        startChannel(ChannelType.PAW)
                    } else {
                        _connectionMessage.value = "Cloudflare 隧道连接失败"
                    }
                }
                else -> {}
            }
        } else {
            _connectionMessage.value = "通道 $channel 失败，重试 $reconnectFailCount/$RECONNECT_FAIL_THRESHOLD..."
            delay(2000)
            // 重新启动当前通道轮询
            if (scope.isActive) startStatusPolling(channel)
        }
    }

    /**
     * 测试用户手填的公网地址是否可用。
     *
     * 地址完全由用户填写，本类**不做任何自动获取/自动改写**：只在必要时补上端口段
     * （用户那侧是「本地端口代理」，`<隧道地址>/<端口>/<路径>` 才会转发到本机该端口；
     * 若用户已经填了以该端口结尾的完整地址，则原样使用）。
     */
    internal suspend fun ConnectionManager.testPawConnection(): Boolean {
        lastConnectFailReason = null
        if (pawUrl.isBlank()) {
            lastConnectFailReason = "未填写公网地址"
            return false
        }
        val code = probePawStatus(pawBaseWithPort())
        return when (code) {
            200 -> true
            403 -> {
                lastConnectFailReason = "令牌不匹配（HTTP 403）—— 手机与电脑端 token 要一致"
                false
            }
            // 反代会把 403 改写成 404，所以 404 既可能是地址错、也可能是 token 不一致
            404 -> {
                lastConnectFailReason = "地址或令牌不对（HTTP 404）—— 地址可能填错/已失效，或 token 不一致"
                false
            }
            -1 -> {
                lastConnectFailReason = "连不上（网络不通或地址不对）"
                false
            }
            else -> {
                lastConnectFailReason = "电脑端返回 HTTP $code"
                false
            }
        }
    }

    /**
     * 探测一次隧道 `/api/status`，返回：
     *   200 = 真的打到了电脑端服务；403 = 路由对但令牌不对；404 = 路由/地址不对；-1 = 连不上。
     *
     * 两个坑必须处理（实测于用户那侧的「本地端口代理」）：
     *  1) 它会把后端的 403 改写成 404，所以"令牌不对"看起来也像 404；
     *  2) 路径不对时它返回 **200 + 一个 HTML「无法访问」页**，纯看状态码会被当成成功。
     * 所以 200 必须再确认响应体是真正的 API JSON，否则按"路由不对"处理。
     */
    internal fun ConnectionManager.probePawStatus(base: String): Int {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL("$base/api/status").openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", "Bearer $secretToken")
            // 必须带 X-Channel：桌面端用它与「adb reverse 的 127.0.0.1」区分隧道请求
            // （两者 remote_addr 都是 127.0.0.1，桌面端有 adb 设备时会误判成 USB 通道）
            conn.setRequestProperty("X-Channel", "cloudflare")
            conn.readTimeout = 5000
            conn.connectTimeout = 5000
            val code = conn.responseCode
            if (code != 200) {
                code
            } else {
                val body = try {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } catch (_: Exception) { "" }
                if (body.contains("\"status\"")) 200 else 404   // 200 但不是真服务 → 当作走错路由
            }
        } catch (e: Exception) {
            Log.e(TAG, "PAW probe failed ($base): ${e.message}", e)
            -1
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    internal fun ConnectionManager.channelName(c: ChannelType): String = when (c) {
        ChannelType.WIFI -> "WiFi 直连"
        ChannelType.PAW -> "Cloudflare 隧道"
        ChannelType.ADB -> "adb通道"
        ChannelType.NONE -> "无"
    }

    /** 获取文件接收目录（供 MainActivity 检查文件是否存在） */
    fun ConnectionManager.getReceiveDir(): File? = receiveDir

    internal fun ConnectionManager.cacheIp(ip: String) {
        val ctx = context ?: return
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_CACHED_IP, ip).apply()
    }

    fun ConnectionManager.getCachedIp(): String? {
        val ctx = context ?: return null
        return ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CACHED_IP, null)
    }

    // ============================== 底层发送 ==============================

    internal suspend fun ConnectionManager.sendRaw(payload: String) {
        try {
            when (_currentChannel.value) {
                ChannelType.ADB -> {
                    client?.post("http://127.0.0.1:$connectPort/api/cmd") {
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                    }
                }
                ChannelType.WIFI -> {
                    val ip = pcIp ?: DEFAULT_IP
                    client?.post("http://$ip:$connectPort/api/cmd") {
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                    }
                }
                ChannelType.PAW -> {
                    // Cloudflare 隧道：与 WiFi 直连一致，指令直接发给电脑 /api/cmd（不再走中继邮箱）
                    client?.post("${getBaseUrl()}/api/cmd") {
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                    }
                }
                else -> {}
            }
        } catch (e: Exception) {
            Log.e(TAG, "sendRaw failed", e)
        }
    }

    internal fun ConnectionManager.buildJsonMessage(block: JsonObjectBuilder.() -> Unit): JsonObject {
        return buildJsonObject {
            put("token", secretToken)
            put("activate", "send")
            block()
        }
    }

    // ============================== 自研投屏/音频传输 ==============================

    fun ConnectionManager.disconnect() {
        userConnectedIntent = false
        lastPcHeartbeatAt = 0L
        statusJob?.cancel()
        msgPollingJob?.cancel()
        statusReportJob?.cancel()
        // 停止其余后台轮询/监控，避免"断开"后仍持续空转探测、采集与推流
        adbWatchdogJob?.cancel()
        mediaMonitorJob?.cancel()
        pcFrameJob?.cancel()
        pcAudioJob?.cancel()
        pcCameraJob?.cancel()
        // 释放屏幕常亮唤醒锁
        try {
            pendingWakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {}
        pendingWakeLock = null
        // Task 10: 分别 cancel 发送和接收 Job
        sendJob?.cancel()
        receiveJob?.cancel()
        ackTracker.clear()
        fileReceiveState.clear()
        // 断连时清除待确认的接收状态，避免重连后页面残留"开始下载"
        pendingFileTransfer = null
        clearPersistedPendingFile()
        _pendingFileReceive.tryEmit(null)
        _connectionState.value = ConnectionState.DISCONNECTED
        _currentChannel.value = ChannelType.NONE
        _connectionMessage.value = "未连接"
        _fileTransferProgress.value = null
    }

    /**
     * 通过 Cloudflare 隧道连接
     */
    fun ConnectionManager.connectPaw() {
        userConnectedIntent = true
        lastConnectFailReason = null
        // 取消正在进行的自动连接，防止其失败后覆盖隧道的 CONNECTED 状态
        connectJob?.cancel()
        connectJob = scope.launch {
            // 记下当前通道：隧道失败时若原本还有可用通道，要恢复成"已连接"，
            // 否则状态会永久停在 CONNECTING（旧逻辑只在 currentChannel == NONE 时才改回未连接）。
            val prevChannel = _currentChannel.value
            _connectionState.value = ConnectionState.CONNECTING
            _connectionMessage.value = "正在通过 Cloudflare 隧道连接..."
            Log.i(TAG, "connectPaw() called")
            if (testPawConnection()) {
                _connectionMessage.value = "Cloudflare 隧道连接成功"
                startChannel(ChannelType.PAW)
            } else {
                val reason = lastConnectFailReason ?: "未知错误"
                showToast("Cloudflare 隧道连接失败：$reason")
                if (isActive && prevChannel != ChannelType.NONE) {
                    _connectionState.value = ConnectionState.CONNECTED
                    _connectionMessage.value =
                        "已连接 - ${channelName(prevChannel)}（隧道失败：$reason）"
                } else if (isActive) {
                    _connectionState.value = ConnectionState.DISCONNECTED
                    _connectionMessage.value = "隧道连接失败：$reason"
                }
            }
        }
    }

    fun ConnectionManager.runOnUiThread(block: () -> Unit) {
        mainHandler.post(block)
    }
