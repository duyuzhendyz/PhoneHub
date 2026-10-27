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
        // 分发已改到 cm_actions.kt 的 PC_ACTIONS 表，这里只做转发。
        dispatchPcAction(msg)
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
