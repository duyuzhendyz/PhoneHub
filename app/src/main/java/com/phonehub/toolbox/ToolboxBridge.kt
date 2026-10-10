package com.phonehub.toolbox

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.telephony.TelephonyManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * JS Bridge（news.md §9）：宿主向应用暴露全局对象 `window.DyuzNative`。
 *
 * 设计：
 *  - 原生侧只有一个入口 [invoke]，JS 侧用一段 shim 把它包成 **Promise 风格**，方便 `await`；
 *  - 结果 / 事件通过 `window.__dyuzResolve` / `window.__dyuzEmit` 回推；
 *  - 每个能力都要先在应用 `manifest.json` 的 `permissions` / `capabilities` 里声明，
 *    没声明就**弹窗提示**（news.md §9「调用未授权能力时，直接弹窗提示」）；
 *  - 页面隐藏时，未列入 `keepRun` 的能力自动停止（news.md §9）。
 *
 * ⚠️ 本轮先把**调用 API 建齐**（用户 2026-07-10 明确）：每个能力都有方法、有明确返回/回调；
 * 重能力（camera / mediaProjection / accessibility / notificationListener）只做最小可用。
 */
class ToolboxBridge(
    private val ctx: Context,
    private val webView: WebView,
    private val app: ToolboxApp,
    private val db: ToolboxDb
) {

    private val main = Handler(Looper.getMainLooper())
    private var destroyed = false
    private var pageVisible = true

    /** 宿主 Activity（CameraX 的 bindToLifecycle 和 MediaProjection 授权都要它）。 */
    private val host: AppCompatActivity get() = ctx as AppCompatActivity

    /** 正在运行的传感器：能力名 -> SensorEventListener。 */
    private val sensors = HashMap<String, SensorEventListener>()

    /** 页面隐藏时要停掉的能力（未列入 keepRun 的）。 */
    private val runningCapabilities = HashSet<String>()

    /** 录音器（一次只能录一路）。 */
    private var recorder: android.media.MediaRecorder? = null
    private var recorderFile: File? = null

    /** 屏幕录制授权结果（resultCode to data），授权后留着给 capture 用。 */
    private var projectionResult: Pair<Int, Intent>? = null

    /** 活动识别的加速度计监听与滑动窗口。 */
    private var activityListener: SensorEventListener? = null
    private val activityWindow = ArrayDeque<Float>()
    private var activityLastEmitAt = 0L

    private val manifest: ToolboxManifest by lazy { manifestOfOrDefault(app) }

    // ==================================================================
    // 入口
    // ==================================================================

    @JavascriptInterface
    fun invoke(callId: String, module: String, method: String, argsJson: String) {
        if (destroyed) return
        val args = runCatching { JSONObject(argsJson.ifBlank { "{}" }) }.getOrElse { JSONObject() }
        try {
            when (module) {
                "sensor" -> sensor(callId, method, args)
                "apps" -> apps(callId, method, args)
                "toast" -> toast(callId, args)
                "log" -> log(callId, args)
                "clipboard" -> clipboard(callId, method, args)
                "network" -> network(callId, args)
                "file" -> file(callId, method, args)
                "location" -> location(callId)
                "camera" -> camera(callId, args)
                "microphone" -> microphone(callId, method, args)
                "notification" -> notification(callId, args)
                "foregroundService" -> foregroundService(callId, args)
                "mediaProjection" -> mediaProjection(callId, method)
                "overlay" -> overlay(callId, method)
                "notificationListener" -> notificationListener(callId, method)
                "accessibility" -> accessibility(callId, method)
                "phoneState" -> phoneState(callId)
                "callPhone" -> callPhone(callId, args)
                "activityRecognition" -> activityRecognition(callId, method, args)
                "installApk" -> installApk(callId, args)
                "deletePackages" -> deletePackages(callId, args)
                "bootCompleted" -> bootCompleted(callId)
                "queryAllPackages" -> queryAllPackages(callId)
                "exactAlarm" -> exactAlarm(callId, method)
                "wakeLock" -> wakeLock(callId, method)
                else -> reject(callId, "未知能力：$module")
            }
        } catch (e: Exception) {
            ToolboxLog.write(ctx, "bridge", "$module.$method 异常", e)
            reject(callId, e.message ?: e.toString())
        }
    }

    /** 注入 Promise 包装层。页面开始加载和加载完各注入一次，尽量赶在应用脚本之前。 */
    fun injectShim() {
        if (destroyed) return
        main.post { runCatching { webView.evaluateJavascript(SHIM, null) } }
    }

    /** 页面隐藏：停掉未列入 keepRun 的能力（news.md §9）。 */
    fun onPageHidden() {
        pageVisible = false
        val keep = manifest.keepRun.toSet()
        sensors.keys.toList().forEach { cap ->
            if (cap !in keep) stopSensor(cap)
        }
        // 活动识别也要按 keepRun 处理
        if ("activityRecognition" !in keep) stopActivityMonitor()
        // 录音不列入 keepRun 就停掉（不停会一直占着麦克风）
        if ("microphone" !in keep) stopRecordingQuietly()
        runningCapabilities.removeAll { it !in keep }
    }

    fun destroy() {
        destroyed = true
        sensors.keys.toList().forEach { stopSensor(it) }
        stopActivityMonitor()
        stopRecordingQuietly()
        projectionResult = null
        runningCapabilities.clear()
    }

    /** 静默收尾录音（页面隐藏 / 销毁时用，不回调 JS）。 */
    private fun stopRecordingQuietly() {
        val rec = recorder ?: return
        recorder = null
        recorderFile = null
        runCatching { rec.stop() }
        runCatching { rec.release() }
    }

    // ==================================================================
    // 结果回推
    // ==================================================================

    private fun resolve(callId: String, payload: Any?) {
        val json = when (payload) {
            null -> "null"
            is String -> JSONObject.quote(payload)
            is Number, is Boolean -> payload.toString()
            else -> org.json.JSONObject.wrap(payload).toString()
        }
        push("window.__dyuzResolve && window.__dyuzResolve(${JSONObject.quote(callId)}, true, $json)")
    }

    private fun reject(callId: String, message: String) {
        push("window.__dyuzResolve && window.__dyuzResolve(${JSONObject.quote(callId)}, false, ${JSONObject.quote(message)})")
    }

    /** 向页面推事件：`window.__dyuzEmit(module, name, data)`。 */
    private fun emit(module: String, name: String, data: JSONObject) {
        push(
            "window.__dyuzEmit && window.__dyuzEmit(${JSONObject.quote(module)}, " +
                "${JSONObject.quote(name)}, $data)"
        )
    }

    private fun push(js: String) {
        if (destroyed) return
        main.post { runCatching { webView.evaluateJavascript(js, null) } }
    }

    private fun ok(callId: String) = resolve(callId, JSONObject().put("ok", true))

    private fun toast(msg: String) {
        main.post { android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show() }
    }

    /** 未声明 / 未授权 → 弹窗提示（news.md §9）。 */
    private fun rejectUnauthorized(callId: String, capability: String, need: String?): Boolean {
        val declared = manifest.capabilities.contains(capability)
        val permOk = need == null || manifest.permissions.any {
            ToolboxManifest.normalizePermission(it) == need
        }
        if (declared && permOk) return false
        val why = buildString {
            append("应用「").append(app.name).append("」未声明能力：").append(capability)
            if (!permOk) append("\n缺少权限：").append(need)
            append("\n请在 manifest.json 的 capabilities / permissions 里声明后重新安装。")
        }
        ToolboxLog.write(ctx, "bridge", "拒绝未授权调用 $capability")
        main.post {
            runCatching {
                AlertDialog.Builder(ctx)
                    .setTitle("能力未授权")
                    .setMessage(why)
                    .setPositiveButton("确定", null)
                    .show()
            }
        }
        reject(callId, "未授权：$capability")
        return true
    }

    private fun grant(perm: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED

    private fun requestPermission(perm: String) {
        main.post {
            runCatching {
                (ctx as? Activity)?.let { ActivityCompat.requestPermissions(it, arrayOf(perm), 2001) }
            }
        }
    }

    // ==================================================================
    // 9.1 传感器
    // ==================================================================

    private fun sensor(callId: String, method: String, args: JSONObject) {
        when (method) {
            "start" -> {
                val name = args.optString("name", "accelerometer")
                val type = sensorType(name) ?: run {
                    reject(callId, "未知传感器：$name"); return
                }
                val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
                val s = sm?.getDefaultSensor(type) ?: run {
                    reject(callId, "设备不支持该传感器：$name"); return
                }
                val intervalMs = args.optLong("interval", 100L).coerceIn(10L, 5000L)
                stopSensor(name)
                val listener = object : SensorEventListener {
                    override fun onSensorChanged(e: SensorEvent) {
                        val d = JSONObject()
                        when (e.values.size) {
                            3 -> {
                                d.put("x", e.values[0].toDouble())
                                d.put("y", e.values[1].toDouble())
                                d.put("z", e.values[2].toDouble())
                            }
                            1 -> d.put("value", e.values[0].toDouble())
                            else -> d.put("values", JSONArray(e.values.map { it.toDouble() }))
                        }
                        d.put("accuracy", e.accuracy)
                        d.put("timestamp", e.timestamp)
                        emit("sensor", name, d)
                    }

                    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
                }
                sm.registerListener(listener, s, (intervalMs * 1000L).toInt())
                sensors[name] = listener
                runningCapabilities.add("sensor.$name")
                ok(callId)
            }

            "stop" -> {
                stopSensor(args.optString("name", "accelerometer"))
                ok(callId)
            }

            else -> reject(callId, "sensor 不支持方法：$method")
        }
    }

    private fun stopSensor(name: String) {
        val l = sensors.remove(name) ?: return
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        runCatching { sm?.unregisterListener(l) }
        runningCapabilities.remove("sensor.$name")
    }

    private fun sensorType(name: String): Int? = when (name) {
        "accelerometer" -> Sensor.TYPE_ACCELEROMETER
        "gyroscope" -> Sensor.TYPE_GYROSCOPE
        "magnetic", "magnetometer" -> Sensor.TYPE_MAGNETIC_FIELD
        "light" -> Sensor.TYPE_LIGHT
        "proximity" -> Sensor.TYPE_PROXIMITY
        "pressure" -> Sensor.TYPE_PRESSURE
        "humidity" -> Sensor.TYPE_RELATIVE_HUMIDITY
        "temperature" -> Sensor.TYPE_AMBIENT_TEMPERATURE
        "gravity" -> Sensor.TYPE_GRAVITY
        "step" -> Sensor.TYPE_STEP_COUNTER
        "rotation" -> Sensor.TYPE_ROTATION_VECTOR
        else -> null
    }

    // ==================================================================
    // 9.2 应用间通信
    // ==================================================================

    private fun apps(callId: String, method: String, args: JSONObject) {
        if (rejectUnauthorized(callId, "appCommunication", null)) return
        if (!manifest.appCommunication.allow) {
            reject(callId, "该应用未开启 appCommunication.allow")
            return
        }
        when (method) {
            "requestPermission" -> {
                val to = args.optString("appId", "")
                if (to.isBlank()) {
                    reject(callId, "缺少 appId"); return
                }
                if (db.isCommGranted(app.id, to)) {
                    ok(callId); return
                }
                main.post {
                    runCatching {
                        AlertDialog.Builder(ctx)
                            .setTitle("应用间通信")
                            .setMessage("「${app.name}」请求与「$to」通信，允许后永久有效。")
                            .setNegativeButton("拒绝") { _, _ -> reject(callId, "用户拒绝了通信授权") }
                            .setPositiveButton("允许") { _, _ ->
                                db.grantComm(app.id, to)
                                ok(callId)
                            }
                            .show()
                    }
                }
            }

            "send" -> {
                val to = args.optString("appId", "")
                val action = args.optString("action", "")
                if (!db.isCommGranted(app.id, to)) {
                    reject(callId, "尚未获得与 $to 的通信授权")
                    return
                }
                val payload = args.opt("data") ?: JSONObject()
                val delivered = ToolboxMessageBus.send(app.id, to, action, payload)
                resolve(
                    callId,
                    JSONObject().put("ok", true)
                        .put("delivered", delivered)
                        .put("note", if (delivered) "已送达" else "目标未运行，已排队，等它下次打开时送达")
                )
            }

            else -> reject(callId, "apps 不支持方法：$method")
        }
    }

    /** 供 [ToolboxMessageBus] 把消息推进本页面。 */
    fun deliverMessage(fromAppId: String, action: String, data: Any?) {
        val d = JSONObject().put("from", fromAppId).put("action", action).put("data", data)
        emit("apps", "message", d)
    }

    // ==================================================================
    // 基础能力
    // ==================================================================

    private fun toast(callId: String, args: JSONObject) {
        toast(args.optString("message", ""))
        ok(callId)
    }

    private fun log(callId: String, args: JSONObject) {
        val level = args.optString("level", "info")
        val msg = args.optString("message", "")
        ToolboxLog.write(ctx, "app:${app.id}:$level", msg)
        ok(callId)
    }

    private fun clipboard(callId: String, method: String, args: JSONObject) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (cm == null) {
            reject(callId, "剪贴板不可用"); return
        }
        when (method) {
            "read" -> {
                val text = cm.primaryClip?.let { c ->
                    if (c.itemCount > 0) c.getItemAt(0).coerceToText(ctx).toString() else ""
                } ?: ""
                resolve(callId, JSONObject().put("text", text))
            }
            "write" -> {
                cm.setPrimaryClip(ClipData.newPlainText("toolbox", args.optString("text", "")))
                ok(callId)
            }
            else -> reject(callId, "clipboard 不支持方法：$method")
        }
    }

    /** 原生发 HTTP（绕过页面 CORS）。 */
    private fun network(callId: String, args: JSONObject) {
        val urlStr = args.optString("url", "")
        if (urlStr.isBlank()) {
            reject(callId, "缺少 url"); return
        }
        val method = args.optString("method", "GET").uppercase()
        val headers = args.optJSONObject("headers")
        val body = args.optString("body", "")
        Thread {
            try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 15000
                    readTimeout = 20000
                    instanceFollowRedirects = true
                    headers?.keys()?.forEach { k -> setRequestProperty(k, headers.optString(k, "")) }
                    if (body.isNotEmpty() && method != "GET" && method != "HEAD") {
                        doOutput = true
                        outputStream.use { it.write(body.toByteArray()) }
                    }
                }
                val code = conn.responseCode
                val text = runCatching {
                    (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                resolve(
                    callId,
                    JSONObject().put("status", code).put("body", text)
                )
            } catch (e: Exception) {
                reject(callId, e.message ?: e.toString())
            }
        }.start()
    }

    /** 只能操作本应用的数据目录（news.md §8：禁止应用间直接访问文件）。 */
    private fun file(callId: String, method: String, args: JSONObject) {
        val root = toolboxAppDataDir(ctx, app.id).canonicalFile
        fun resolvePath(rel: String): File? {
            val f = try {
                File(root, rel.trimStart('/')).canonicalFile
            } catch (e: Exception) {
                return null
            }
            if (f.path != root.path && !f.path.startsWith(root.path + File.separator)) return null
            return f
        }
        when (method) {
            "list" -> {
                val f = resolvePath(args.optString("path", "")) ?: run {
                    reject(callId, "路径越界"); return
                }
                val arr = JSONArray()
                f.listFiles()?.forEach { c ->
                    arr.put(
                        JSONObject().put("name", c.name)
                            .put("isDir", c.isDirectory)
                            .put("size", if (c.isFile) c.length() else 0L)
                    )
                }
                resolve(callId, JSONObject().put("files", arr))
            }
            "read" -> {
                val f = resolvePath(args.optString("path", "")) ?: run {
                    reject(callId, "路径越界"); return
                }
                if (!f.isFile) {
                    reject(callId, "文件不存在"); return
                }
                resolve(callId, JSONObject().put("text", f.readText()))
            }
            "write" -> {
                val f = resolvePath(args.optString("path", "")) ?: run {
                    reject(callId, "路径越界"); return
                }
                f.parentFile?.mkdirs()
                f.writeText(args.optString("text", ""))
                ok(callId)
            }
            "delete" -> {
                val f = resolvePath(args.optString("path", "")) ?: run {
                    reject(callId, "路径越界"); return
                }
                val done = f.delete()
                resolve(callId, JSONObject().put("ok", done))
            }
            else -> reject(callId, "file 不支持方法：$method")
        }
    }

    // ==================================================================
    // 需要权限的能力
    // ==================================================================

    private fun location(callId: String) {
        if (rejectUnauthorized(callId, "location", Manifest.permission.ACCESS_FINE_LOCATION)) return
        if (!grant(Manifest.permission.ACCESS_FINE_LOCATION)) {
            requestPermission(Manifest.permission.ACCESS_FINE_LOCATION)
            reject(callId, "定位权限未授予，已弹出授权请求，请授权后重试")
            return
        }
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val loc = runCatching {
            lm?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        }.getOrNull()
        if (loc == null) {
            reject(callId, "暂时拿不到定位（没开 GPS 或还没定位成功）")
        } else {
            resolve(
                callId,
                JSONObject().put("latitude", loc.latitude).put("longitude", loc.longitude)
                    .put("accuracy", loc.accuracy.toDouble())
                    .put("time", loc.time)
            )
        }
    }

    /**
     * 拍一张照片存到应用数据目录，返回绝对路径。
     * 走 CameraX（和宿主「摄像头」页同一套库），只绑 ImageCapture，不绑预览。
     */
    private fun camera(callId: String, args: JSONObject) {
        if (rejectUnauthorized(callId, "camera", Manifest.permission.CAMERA)) return
        if (!grant(Manifest.permission.CAMERA)) {
            requestPermission(Manifest.permission.CAMERA)
            reject(callId, "相机权限未授予，已弹出授权请求，请授权后重试")
            return
        }
        val facing = if (args.optString("facing", "back") == "front") {
            androidx.camera.core.CameraSelector.LENS_FACING_FRONT
        } else {
            androidx.camera.core.CameraSelector.LENS_FACING_BACK
        }
        val executor = ContextCompat.getMainExecutor(ctx)
        main.post {
            val future = androidx.camera.lifecycle.ProcessCameraProvider.getInstance(host)
            future.addListener({
                try {
                    // 必须是局部 val：Kotlin 不对可变 var 做智能转换，用 var 后面 bindToLifecycle 编译不过
                    val provider = future.get()
                    val ic = androidx.camera.core.ImageCapture.Builder()
                        .setCaptureMode(androidx.camera.core.ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .build()
                    val selector = androidx.camera.core.CameraSelector.Builder()
                        .requireLensFacing(facing)
                        .build()
                    provider.bindToLifecycle(host, selector, ic)

                    val out = File(
                        toolboxAppDataDir(ctx, app.id),
                        "photo_${System.currentTimeMillis()}.jpg"
                    )
                    out.parentFile?.mkdirs()
                    val opts = androidx.camera.core.ImageCapture.OutputFileOptions.Builder(out).build()
                    ic.takePicture(
                        opts, executor,
                        object : androidx.camera.core.ImageCapture.OnImageSavedCallback {
                            override fun onImageSaved(
                                results: androidx.camera.core.ImageCapture.OutputFileResults
                            ) {
                                runCatching { provider.unbind(ic) }
                                resolve(
                                    callId,
                                    JSONObject().put("path", out.absolutePath)
                                        .put("size", out.length())
                                )
                            }

                            override fun onError(
                                exc: androidx.camera.core.ImageCaptureException
                            ) {
                                runCatching { provider.unbind(ic) }
                                reject(callId, "拍照失败：${exc.message}")
                            }
                        }
                    )
                } catch (e: Exception) {
                    reject(callId, "相机不可用：${e.message}")
                }
            }, executor)
        }
    }

    /** 录音：`start` 开始，`stop` 结束并返回文件路径。文件落在应用数据目录。 */
    @Suppress("DEPRECATION")
    private fun microphone(callId: String, method: String, args: JSONObject) {
        if (rejectUnauthorized(callId, "microphone", Manifest.permission.RECORD_AUDIO)) return
        if (!grant(Manifest.permission.RECORD_AUDIO)) {
            requestPermission(Manifest.permission.RECORD_AUDIO)
            reject(callId, "录音权限未授予，已弹出授权请求，请授权后重试")
            return
        }
        when (method) {
            "start" -> {
                if (recorder != null) {
                    reject(callId, "已经在录音了")
                    return
                }
                try {
                    val f = File(
                        toolboxAppDataDir(ctx, app.id),
                        "rec_${System.currentTimeMillis()}.m4a"
                    )
                    f.parentFile?.mkdirs()
                    val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        android.media.MediaRecorder(ctx)
                    } else {
                        android.media.MediaRecorder()
                    }
                    rec.setAudioSource(android.media.MediaRecorder.AudioSource.MIC)
                    rec.setOutputFormat(android.media.MediaRecorder.OutputFormat.MPEG_4)
                    rec.setAudioEncoder(android.media.MediaRecorder.AudioEncoder.AAC)
                    rec.setAudioSamplingRate(44100)
                    rec.setAudioEncodingBitRate(96000)
                    rec.setOutputFile(f.absolutePath)
                    rec.prepare()
                    rec.start()
                    recorder = rec
                    recorderFile = f
                    resolve(
                        callId,
                        JSONObject().put("recording", true).put("path", f.absolutePath)
                    )
                } catch (e: Exception) {
                    runCatching { recorder?.release() }
                    recorder = null
                    recorderFile = null
                    reject(callId, "开始录音失败：${e.message}")
                }
            }

            "stop" -> {
                val rec = recorder ?: run {
                    reject(callId, "当前没有在录音")
                    return
                }
                recorder = null
                val f = recorderFile
                recorderFile = null
                try {
                    rec.stop()
                    rec.release()
                    resolve(
                        callId,
                        JSONObject().put("path", f?.absolutePath.orEmpty())
                            .put("size", f?.length() ?: 0L)
                    )
                } catch (e: Exception) {
                    runCatching { rec.release() }
                    reject(callId, "结束录音失败：${e.message}")
                }
            }

            else -> reject(callId, "microphone 不支持方法：$method")
        }
    }

    private fun notification(callId: String, args: JSONObject) {
        if (rejectUnauthorized(callId, "notification", Manifest.permission.POST_NOTIFICATIONS)) return
        if (Build.VERSION.SDK_INT >= 33 && !grant(Manifest.permission.POST_NOTIFICATIONS)) {
            requestPermission(Manifest.permission.POST_NOTIFICATIONS)
            reject(callId, "通知权限未授予，已弹出授权请求，请授权后重试")
            return
        }
        ToolboxNotifications.notify(ctx, app, args.optString("title", app.name), args.optString("text", ""))
        ok(callId)
    }

    private fun foregroundService(callId: String, args: JSONObject) {
        if (rejectUnauthorized(callId, "foregroundService", Manifest.permission.FOREGROUND_SERVICE)) return
        ToolboxForegroundService.start(
            ctx, app, args.optString("title", app.name), args.optString("text", "")
        )
        ok(callId)
    }

    /**
     * 屏幕录制。
     *  - `request`：弹系统授权框，返回 `{granted, width, height, densityDpi}`；
     *  - `capture`：用已授权的结果抓一帧存 PNG，返回 `{path}`；
     *  - `stop`：丢弃授权。
     *
     * 连续取流（把画面推给页面）**不在这里做** —— 用户明确「宿主只提供调用 API，怎么用是应用的事」。
     */
    private fun mediaProjection(callId: String, method: String) {
        if (rejectUnauthorized(
                callId, "mediaProjection",
                Manifest.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION
            )
        ) return
        when (method) {
            "request" -> (ctx as ToolboxHost).requestToolboxMediaProjection { code, data ->
                if (code == Activity.RESULT_OK && data != null) {
                    projectionResult = code to data
                    val m = ctx.resources.displayMetrics
                    resolve(
                        callId,
                        JSONObject().put("granted", true)
                            .put("width", m.widthPixels)
                            .put("height", m.heightPixels)
                            .put("densityDpi", m.densityDpi)
                    )
                } else {
                    projectionResult = null
                    reject(callId, "用户拒绝了屏幕录制授权")
                }
            }

            "capture" -> {
                val r = projectionResult ?: run {
                    reject(callId, "还没授权，先调 DyuzNative.mediaProjection() 申请")
                    return
                }
                captureScreenOnce(callId, r.first, r.second)
            }

            "stop" -> {
                projectionResult = null
                ok(callId)
            }

            else -> reject(callId, "mediaProjection 不支持方法：$method")
        }
    }

    /** 抓一帧屏幕存成 PNG。 */
    private fun captureScreenOnce(callId: String, resultCode: Int, data: Intent) {
        try {
            // Android 14+ 要求先有一个 mediaProjection 类型的前台服务在跑
            if (Build.VERSION.SDK_INT >= 34) {
                ToolboxForegroundService.startProjection(ctx, app, "正在截取屏幕")
            }
            val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                as android.media.projection.MediaProjectionManager
            val projection = mpm.getMediaProjection(resultCode, data)
            if (projection == null) {
                reject(callId, "获取 MediaProjection 失败")
                return
            }
            val m = ctx.resources.displayMetrics
            val w = m.widthPixels
            val h = m.heightPixels
            val reader = android.media.ImageReader.newInstance(
                w, h, android.graphics.PixelFormat.RGBA_8888, 2
            )
            val vd = projection.createVirtualDisplay(
                "toolbox-capture", w, h, m.densityDpi,
                android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, main
            )
            var handled = false
            reader.setOnImageAvailableListener({ r ->
                if (handled) return@setOnImageAvailableListener
                handled = true
                val image = r.acquireLatestImage()
                try {
                    if (image == null) {
                        reject(callId, "没拿到屏幕帧")
                        return@setOnImageAvailableListener
                    }
                    val plane = image.planes[0]
                    val rowPadding = plane.rowStride - plane.pixelStride * image.width
                    val padded = android.graphics.Bitmap.createBitmap(
                        image.width + rowPadding / plane.pixelStride, image.height,
                        android.graphics.Bitmap.Config.ARGB_8888
                    )
                    plane.buffer.rewind()
                    padded.copyPixelsFromBuffer(plane.buffer)
                    val bmp = android.graphics.Bitmap.createBitmap(
                        padded, 0, 0, image.width, image.height
                    )
                    padded.recycle()
                    val out = File(
                        toolboxAppDataDir(ctx, app.id),
                        "screen_${System.currentTimeMillis()}.png"
                    )
                    out.outputStream().use {
                        bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                    }
                    bmp.recycle()
                    resolve(
                        callId,
                        JSONObject().put("path", out.absolutePath)
                            .put("width", image.width).put("height", image.height)
                    )
                } catch (e: Exception) {
                    reject(callId, "截图失败：${e.message}")
                } finally {
                    image?.close()
                    runCatching { reader.setOnImageAvailableListener(null, null) }
                    runCatching { vd?.release() }
                    runCatching { projection.stop() }
                    runCatching { reader.close() }
                }
            }, main)
        } catch (e: Exception) {
            reject(callId, "屏幕录制失败：${e.message}")
        }
    }

    private fun overlay(callId: String, method: String) {
        if (rejectUnauthorized(callId, "overlay", Manifest.permission.SYSTEM_ALERT_WINDOW)) return
        val can = Settings.canDrawOverlays(ctx)
        if (method == "request") {
            if (!can) {
                main.post {
                    runCatching {
                        ctx.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${ctx.packageName}")
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            }
            resolve(callId, JSONObject().put("granted", can))
            return
        }
        resolve(callId, JSONObject().put("granted", can))
    }

    private fun notificationListener(callId: String, method: String) {
        if (rejectUnauthorized(
                callId, "notificationListener",
                Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE
            )
        ) return
        val enabled = runCatching {
            val flat = Settings.Secure.getString(
                ctx.contentResolver, "enabled_notification_listeners"
            ).orEmpty()
            flat.contains(ctx.packageName)
        }.getOrDefault(false)
        if (method == "request" && !enabled) {
            main.post {
                runCatching {
                    ctx.startActivity(
                        Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }
        resolve(callId, JSONObject().put("enabled", enabled))
    }

    private fun accessibility(callId: String, method: String) {
        if (rejectUnauthorized(
                callId, "accessibility", Manifest.permission.BIND_ACCESSIBILITY_SERVICE
            )
        ) return
        val enabled = com.phonehub.PhoneHubAccessibilityService.instance != null
        if (method == "request" && !enabled) {
            main.post {
                runCatching {
                    ctx.startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }
        resolve(callId, JSONObject().put("enabled", enabled))
    }

    private fun phoneState(callId: String) {
        if (rejectUnauthorized(callId, "phoneState", Manifest.permission.READ_PHONE_STATE)) return
        if (!grant(Manifest.permission.READ_PHONE_STATE)) {
            requestPermission(Manifest.permission.READ_PHONE_STATE)
            reject(callId, "电话状态权限未授予，已弹出授权请求")
            return
        }
        val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        resolve(
            callId,
            JSONObject().put("networkOperatorName", tm?.networkOperatorName.orEmpty())
                .put("simOperatorName", tm?.simOperatorName.orEmpty())
                .put("networkCountryIso", tm?.networkCountryIso.orEmpty())
                .put("phoneType", tm?.phoneType ?: -1)
        )
    }

    private fun callPhone(callId: String, args: JSONObject) {
        if (rejectUnauthorized(callId, "callPhone", Manifest.permission.CALL_PHONE)) return
        if (!grant(Manifest.permission.CALL_PHONE)) {
            requestPermission(Manifest.permission.CALL_PHONE)
            reject(callId, "拨号权限未授予，已弹出授权请求")
            return
        }
        val number = args.optString("number", "")
        if (number.isBlank()) {
            reject(callId, "缺少 number"); return
        }
        main.post {
            runCatching {
                ctx.startActivity(
                    Intent(Intent.ACTION_CALL, Uri.parse("tel:$number"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
        ok(callId)
    }

    /**
     * 活动识别（`still` / `moving`）。
     *
     * ⚠️ 宿主**没有集成 Google Play 服务**（那要新增 `play-services-location` 依赖，
     * 而且第一次构建必须联网），所以这里用**加速度计模长的波动**做粗粒度推断，
     * 不是官方的 Activity Recognition API。返回的 `type` 只有 `still` / `moving`，
     * `confidence` 是按波动幅度折算的粗略值。
     */
    private fun activityRecognition(callId: String, method: String, args: JSONObject) {
        if (Build.VERSION.SDK_INT >= 29) {
            if (rejectUnauthorized(
                    callId, "activityRecognition", Manifest.permission.ACTIVITY_RECOGNITION
                )
            ) return
            if (!grant(Manifest.permission.ACTIVITY_RECOGNITION)) {
                requestPermission(Manifest.permission.ACTIVITY_RECOGNITION)
                reject(callId, "活动识别权限未授予，已弹出授权请求")
                return
            }
        }
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sm == null || sensor == null) {
            reject(callId, "设备没有加速度传感器，无法推断活动")
            return
        }
        when (method) {
            "get" -> sampleActivityOnce(callId, sm, sensor)

            "start" -> {
                stopActivityMonitor()
                val listener = object : SensorEventListener {
                    override fun onSensorChanged(e: SensorEvent) {
                        pushActivitySample(magnitude(e))
                        val now = System.currentTimeMillis()
                        if (now - activityLastEmitAt < 1000L) return
                        activityLastEmitAt = now
                        emit("activityRecognition", "change", classifyActivity())
                    }

                    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
                }
                sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
                activityListener = listener
                runningCapabilities.add("activityRecognition")
                ok(callId)
            }

            "stop" -> {
                stopActivityMonitor()
                ok(callId)
            }

            else -> reject(callId, "activityRecognition 不支持方法：$method")
        }
    }

    private fun magnitude(e: SensorEvent): Float {
        val x = e.values.getOrElse(0) { 0f }
        val y = e.values.getOrElse(1) { 0f }
        val z = e.values.getOrElse(2) { 0f }
        return kotlin.math.sqrt(x * x + y * y + z * z)
    }

    private fun pushActivitySample(v: Float) {
        activityWindow.addLast(v)
        while (activityWindow.size > 60) activityWindow.removeFirst()
    }

    private fun classifyActivity(): JSONObject {
        if (activityWindow.size < 8) {
            return JSONObject().put("type", "unknown").put("confidence", 0)
        }
        val mean = activityWindow.average()
        var acc = 0.0
        activityWindow.forEach { d -> acc += (d - mean) * (d - mean) }
        val sd = kotlin.math.sqrt(acc / activityWindow.size)
        val moving = sd >= 0.35
        return JSONObject()
            .put("type", if (moving) "moving" else "still")
            .put(
                "confidence",
                if (moving) (60 + (sd * 40).toInt()).coerceAtMost(95)
                else (90 - (sd * 100).toInt()).coerceAtLeast(55)
            )
            .put("stdDev", sd)
    }

    /** 采样 700ms 后给出一次判断。 */
    private fun sampleActivityOnce(callId: String, sm: SensorManager, sensor: Sensor) {
        val local = ArrayList<Float>()
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                local.add(magnitude(e))
            }

            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        main.postDelayed({
            runCatching { sm.unregisterListener(listener) }
            if (local.size < 8) {
                reject(callId, "采样不足，无法判断活动")
                return@postDelayed
            }
            activityWindow.clear()
            local.forEach { pushActivitySample(it) }
            resolve(callId, classifyActivity())
        }, 700L)
    }

    private fun stopActivityMonitor() {
        activityListener?.let { l ->
            runCatching {
                (ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)
                    ?.unregisterListener(l)
            }
        }
        activityListener = null
        activityWindow.clear()
        runningCapabilities.remove("activityRecognition")
    }

    private fun installApk(callId: String, args: JSONObject) {
        if (rejectUnauthorized(callId, "installApk", Manifest.permission.REQUEST_INSTALL_PACKAGES)) return
        val path = args.optString("path", "")
        val f = File(path)
        if (path.isBlank() || !f.isFile) {
            reject(callId, "APK 文件不存在：$path"); return
        }
        val okInstall = runCatching {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                ctx, "${ctx.packageName}.fileprovider", f
            )
            main.post {
                runCatching {
                    ctx.startActivity(
                        Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    )
                }
            }
            true
        }.getOrDefault(false)
        if (okInstall) ok(callId) else reject(callId, "无法发起安装（FileProvider 未配置该路径？）")
    }

    private fun deletePackages(callId: String, args: JSONObject) {
        if (rejectUnauthorized(callId, "deletePackages", Manifest.permission.REQUEST_DELETE_PACKAGES)) return
        val pkg = args.optString("packageName", "")
        if (pkg.isBlank()) {
            reject(callId, "缺少 packageName"); return
        }
        main.post {
            runCatching {
                ctx.startActivity(
                    Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
        ok(callId)
    }

    private fun bootCompleted(callId: String) {
        if (rejectUnauthorized(callId, "bootCompleted", Manifest.permission.RECEIVE_BOOT_COMPLETED)) return
        // 开机自启由宿主清单里的 BootReceiver 负责；这里只回报状态
        resolve(callId, JSONObject().put("supported", true))
    }

    private fun queryAllPackages(callId: String) {
        if (rejectUnauthorized(callId, "queryAllPackages", Manifest.permission.QUERY_ALL_PACKAGES)) return
        val pm = ctx.packageManager
        val arr = JSONArray()
        runCatching {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(PackageManager.GET_META_DATA).forEach { ai ->
                arr.put(
                    JSONObject()
                        .put("packageName", ai.packageName)
                        .put("label", runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(ai.packageName))
                        .put("system", (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0)
                )
            }
        }
        resolve(callId, JSONObject().put("apps", arr))
    }

    private fun exactAlarm(callId: String, method: String) {
        if (rejectUnauthorized(callId, "exactAlarm", Manifest.permission.SCHEDULE_EXACT_ALARM)) return
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
        val can = if (Build.VERSION.SDK_INT >= 31) am?.canScheduleExactAlarms() ?: false else true
        if (method == "request" && !can && Build.VERSION.SDK_INT >= 31) {
            main.post {
                runCatching {
                    ctx.startActivity(
                        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${ctx.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }
        resolve(callId, JSONObject().put("granted", can))
    }

    private fun wakeLock(callId: String, method: String) {
        if (rejectUnauthorized(callId, "wakeLock", Manifest.permission.WAKE_LOCK)) return
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm == null) {
            reject(callId, "WakeLock 不可用"); return
        }
        val tag = "toolbox:${app.id}"
        when (method) {
            "acquire" -> {
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)
                wl.acquire(10 * 60 * 1000L)   // 最多 10 分钟，避免应用忘了释放
                ok(callId)
            }
            "release" -> {
                // 由系统按 tag 超时释放；这里仅回报
                ok(callId)
            }
            else -> reject(callId, "wakeLock 不支持方法：$method")
        }
    }

    companion object {

        /**
         * 原生接口在页面里的名字。
         *
         * ⚠️ **不能叫 `DyuzNative`**：shim 最后会把 `window.DyuzNative` 赋成自己的包装对象，
         * 两者同名的话原生对象会被直接覆盖，之后 `DyuzNative.invoke(...)` 必然 TypeError。
         * 所以原生叫 `DyuzNativeRaw`（应用不该直接用），对外只暴露 `window.DyuzNative`。
         */
        const val NAME = "DyuzNativeRaw"

        /**
         * Promise 包装层。把原生唯一的入口 `DyuzNativeRaw.invoke` 包成
         * `window.DyuzNative.{模块}.{方法}`。事件用 `on(...)` / `onMessage(...)` 订阅。
         */
        val SHIM: String = """
        (function () {
          if (window.DyuzNative && window.DyuzNative.__shim) return;
          var seq = 0, pending = {}, listeners = {};
          window.__dyuzResolve = function (id, ok, payload) {
            var p = pending[id]; if (!p) return; delete pending[id];
            ok ? p.resolve(payload) : p.reject(new Error(typeof payload === 'string' ? payload : JSON.stringify(payload)));
          };
          window.__dyuzEmit = function (module, name, data) {
            var key = module + ':' + name, ls = listeners[key];
            if (ls) ls.forEach(function (f) { try { f(data); } catch (e) {} });
          };
          function call(module, method, args) {
            return new Promise(function (resolve, reject) {
              var id = 'c' + (++seq);
              pending[id] = { resolve: resolve, reject: reject };
              try { DyuzNativeRaw.invoke(id, module, method, JSON.stringify(args || {})); }
              catch (e) { delete pending[id]; reject(e); }
            });
          }
          function on(module, name, fn) {
            var key = module + ':' + name;
            (listeners[key] = listeners[key] || []).push(fn);
            return function () {
              var ls = listeners[key] || [];
              var i = ls.indexOf(fn); if (i >= 0) ls.splice(i, 1);
            };
          }
          window.DyuzNative = {
            __shim: true,
            sensor: {
              start: function (name, opt) { return call('sensor', 'start', Object.assign({ name: name }, opt || {})); },
              stop: function (name) { return call('sensor', 'stop', { name: name }); },
              on: function (name, fn) { return on('sensor', name, fn); }
            },
            apps: {
              requestPermission: function (appId) { return call('apps', 'requestPermission', { appId: appId }); },
              send: function (appId, action, data) { return call('apps', 'send', { appId: appId, action: action, data: data || {} }); },
              onMessage: function (fn) { return on('apps', 'message', fn); }
            },
            toast: function (message) { return call('toast', 'show', { message: message }); },
            log: function (message, level) { return call('log', 'write', { message: message, level: level || 'info' }); },
            clipboard: {
              read: function () { return call('clipboard', 'read', {}); },
              write: function (text) { return call('clipboard', 'write', { text: text }); }
            },
            network: function (opt) { return call('network', 'request', opt || {}); },
            file: {
              list: function (path) { return call('file', 'list', { path: path || '' }); },
              read: function (path) { return call('file', 'read', { path: path }); },
              write: function (path, text) { return call('file', 'write', { path: path, text: text }); },
              remove: function (path) { return call('file', 'delete', { path: path }); }
            },
            location: function () { return call('location', 'get', {}); },
            camera: function (opt) { return call('camera', 'capture', opt || {}); },
            microphone: {
              start: function (opt) { return call('microphone', 'start', opt || {}); },
              stop: function () { return call('microphone', 'stop', {}); }
            },
            notification: function (opt) { return call('notification', 'show', opt || {}); },
            foregroundService: {
              start: function (opt) { return call('foregroundService', 'start', opt || {}); }
            },
            mediaProjection: Object.assign(
              function () { return call('mediaProjection', 'request', {}); },
              {
                capture: function () { return call('mediaProjection', 'capture', {}); },
                stop: function () { return call('mediaProjection', 'stop', {}); }
              }
            ),
            overlay: function (request) { return call('overlay', request ? 'request' : 'status', {}); },
            notificationListener: function (request) { return call('notificationListener', request ? 'request' : 'status', {}); },
            accessibility: function (request) { return call('accessibility', request ? 'request' : 'status', {}); },
            phoneState: function () { return call('phoneState', 'get', {}); },
            callPhone: function (number) { return call('callPhone', 'call', { number: number }); },
            activityRecognition: Object.assign(
              function () { return call('activityRecognition', 'get', {}); },
              {
                start: function (opt) { return call('activityRecognition', 'start', opt || {}); },
                stop: function () { return call('activityRecognition', 'stop', {}); },
                on: function (fn) { return on('activityRecognition', 'change', fn); }
              }
            ),
            installApk: function (path) { return call('installApk', 'install', { path: path }); },
            deletePackages: function (packageName) { return call('deletePackages', 'delete', { packageName: packageName }); },
            bootCompleted: function () { return call('bootCompleted', 'status', {}); },
            queryAllPackages: function () { return call('queryAllPackages', 'list', {}); },
            exactAlarm: function (request) { return call('exactAlarm', request ? 'request' : 'status', {}); },
            wakeLock: {
              acquire: function () { return call('wakeLock', 'acquire', {}); },
              release: function () { return call('wakeLock', 'release', {}); }
            }
          };
        })();
        """.trimIndent()
    }
}
