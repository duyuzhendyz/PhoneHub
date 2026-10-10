package com.phonehub.toolbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 工具箱（Toolbox）—— 需求见仓库根目录 `news.md`。
 *
 * 术语（news.md §1）：
 *  - **应用**：通过 `.ptim` 导入的功能模块。
 *  - **宿主**：工具箱 APK 本体（就是 PhoneHub 自己）。
 *  - **`.ptim`**：ZIP 改后缀。
 */

/** 宿主版本，与 `app/build.gradle.kts` 的 `versionName` 保持一致；用于 `minHostVersion` 校验。 */
const val TOOLBOX_HOST_VERSION = "2.0"

/** `.ptim` 的应用 id 规则：`P.{自定义}.model`（中间段允许再带点，如 `P.dyuz.example.model`）。 */
private val APP_ID_REGEX = Regex("^P\\.[A-Za-z0-9_.\\-]+\\.model$")

/**
 * 权限白名单（news.md §6，共 34 条）。
 * `.ptim` 的 `permissions` 只能从这里选；写了白名单外的，校验阶段直接拒绝。
 */
val TOOLBOX_PERMISSION_WHITELIST: Set<String> = setOf(
    // 6.1 普通权限（安装即给）
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.ACCESS_WIFI_STATE",
    "android.permission.CHANGE_WIFI_STATE",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_LOCATION",
    "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
    "android.permission.FOREGROUND_SERVICE_CAMERA",
    "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE",
    "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
    "android.permission.WAKE_LOCK",
    "android.permission.REQUEST_DELETE_PACKAGES",
    "android.permission.RECEIVE_BOOT_COMPLETED",
    "android.permission.QUERY_ALL_PACKAGES",
    // 6.2 危险权限（运行时弹窗）
    "android.permission.READ_EXTERNAL_STORAGE",
    "android.permission.WRITE_EXTERNAL_STORAGE",
    "android.permission.READ_MEDIA_IMAGES",
    "android.permission.READ_MEDIA_VIDEO",
    "android.permission.READ_MEDIA_AUDIO",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.ACCESS_FINE_LOCATION",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.CAMERA",
    "android.permission.RECORD_AUDIO",
    "android.permission.READ_PHONE_STATE",
    "android.permission.CALL_PHONE",
    "android.permission.ACTIVITY_RECOGNITION",
    // 6.3 特殊权限（跳系统设置页）
    "android.permission.MANAGE_EXTERNAL_STORAGE",
    "android.permission.SYSTEM_ALERT_WINDOW",
    "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
    "android.permission.SCHEDULE_EXACT_ALARM",
    "android.permission.REQUEST_INSTALL_PACKAGES",
    // 6.4 绑定服务权限（用户手动开）
    "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
    "android.permission.BIND_ACCESSIBILITY_SERVICE"
)

// ======================================================================
// 数据模型
// ======================================================================

/** 一条已安装的应用记录（对应 news.md §14 的「应用表」）。 */
data class ToolboxApp(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val description: String,
    /** 图标**绝对路径**；为空表示没有图标，UI 显示占位图。 */
    val iconPath: String,
    /** 入口 HTML，相对 [installPath]，如 `main/index.html`。 */
    val entry: String,
    /** 应用自己的设置页，相对 [installPath]；为空表示该应用没有设置页。 */
    val settings: String,
    /** 安装目录**绝对路径**。 */
    val installPath: String,
    val installedAt: Long,
    val lastUsedAt: Long,
    val enabled: Boolean,
    /** 原始 manifest.json 备份。 */
    val manifestJson: String,
    /** 已声明的能力清单（详情页展示用）。 */
    val capabilities: List<String>
) {
    /** 入口 HTML 的绝对路径。 */
    fun entryFile(): File = File(installPath, entry)

    /** 设置页的绝对路径；没有设置页时返回 null。 */
    fun settingsFile(): File? = if (settings.isBlank()) null else File(installPath, settings)
}

/** `network` 字段。 */
data class NetworkPolicy(
    val allow: Boolean = true,
    val allowHttp: Boolean = true,
    val domains: List<String> = listOf("*")
)

/** `titleBar` 字段（应用**自己**的标题栏，与宿主顶部栏无关）。 */
data class TitleBarConfig(
    val show: Boolean = true,
    val title: String = "",
    val showBack: Boolean = true,
    val background: String = "#FFFFFF",
    val color: String = "#000000"
)

/** `window` 字段。 */
data class WindowConfig(
    val orientation: String = "portrait",
    val fullscreen: Boolean = false
)

/** `appCommunication` 字段。 */
data class AppCommConfig(
    val allow: Boolean = false,
    val requireUserConsent: Boolean = true,
    val consentOnce: Boolean = true
)

/**
 * 解析并校验通过的 `manifest.json`。
 *
 * ⚠️ 构造这个对象**只能**走 [parse]，它内部已经做过必填/格式校验；
 * 直接 new 出来的实例不代表已校验。
 */
data class ToolboxManifest(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val description: String,
    val icon: String,
    val entry: String,
    val settings: String,
    val minHostVersion: String,
    val permissions: List<String>,
    val capabilities: List<String>,
    val keepRun: List<String>,
    val network: NetworkPolicy,
    val titleBar: TitleBarConfig,
    val window: WindowConfig,
    val appCommunication: AppCommConfig,
    /** 原始 JSON 文本，入库时备份。 */
    val rawJson: String
) {
    companion object {

        /** 校验失败时抛这个，`message` 就是给用户看的具体问题（news.md §13：不用错误码）。 */
        class Invalid(message: String) : Exception(message)

        /**
         * 解析 + 校验 `manifest.json`。
         *
         * 顺序与 news.md §4「加载流程」第 3 步一致：能解析 → 必填齐全 → id 格式 →
         * minHostVersion → permissions 白名单。（`entry` 是否存在需要看 ZIP 内容，
         * 由调用方拿到 zip 条目名列表后调 [validateEntry] 单独校验。）
         */
        fun parse(text: String, zipEntryNames: Set<String>? = null): ToolboxManifest {
            val obj = try {
                JSONObject(text)
            } catch (e: Exception) {
                throw Invalid("manifest.json 解析失败：${e.message ?: "不是合法的 JSON"}")
            }

            fun required(key: String): String {
                val v = obj.optString(key, "").trim()
                if (v.isEmpty()) throw Invalid("缺少必填字段：$key")
                return v
            }

            val id = required("id")
            if (!APP_ID_REGEX.matches(id)) {
                throw Invalid("id 格式不合法：$id\n要求形如 P.{自定义}.model")
            }
            val name = required("name")
            val version = required("version")
            val entry = required("entry")

            val minHost = obj.optString("minHostVersion", "").trim()
            if (minHost.isNotEmpty() && compareVersion(minHost, TOOLBOX_HOST_VERSION) > 0) {
                throw Invalid("该应用要求宿主版本 ≥ $minHost，当前宿主是 $TOOLBOX_HOST_VERSION，请升级宿主")
            }

            // ---- permissions 白名单 ----
            val perms = obj.optJSONArray("permissions")?.toStringList().orEmpty()
            val illegal = perms.filter { normalizePermission(it) !in TOOLBOX_PERMISSION_WHITELIST }
            if (illegal.isNotEmpty()) {
                throw Invalid("包含白名单外的权限，已拒绝安装：\n" + illegal.joinToString("\n"))
            }

            // ---- entry 必须真的在包里 ----
            if (zipEntryNames != null) validateEntry(entry, zipEntryNames)

            // 设置页是可选字段（用户 2026-07-10 追加的约定）；写了但包里没有 → 当作「没有设置页」，
            // 不阻断安装（只在长按菜单里把「设置」变成提示）。
            val settings = obj.optString("settings", "").trim()

            val networkObj = obj.optJSONObject("network")
            val titleObj = obj.optJSONObject("titleBar")
            val windowObj = obj.optJSONObject("window")
            val commObj = obj.optJSONObject("appCommunication")

            return ToolboxManifest(
                id = id,
                name = name,
                version = version,
                author = obj.optString("author", "Dyuz").ifBlank { "Dyuz" },
                description = obj.optString("description", ""),
                icon = obj.optString("icon", ""),
                entry = entry,
                settings = if (settings.isNotEmpty() && (zipEntryNames == null || settings in zipEntryNames)) settings else "",
                minHostVersion = minHost,
                permissions = perms,
                capabilities = obj.optJSONArray("capabilities")?.toStringList().orEmpty(),
                keepRun = obj.optJSONArray("keepRun")?.toStringList().orEmpty(),
                network = NetworkPolicy(
                    allow = networkObj?.optBoolean("allow", true) ?: true,
                    allowHttp = networkObj?.optBoolean("allowHttp", true) ?: true,
                    domains = networkObj?.optJSONArray("domains")?.toStringList() ?: listOf("*")
                ),
                titleBar = TitleBarConfig(
                    show = titleObj?.optBoolean("show", true) ?: true,
                    title = titleObj?.optString("title", "").orEmpty(),
                    showBack = titleObj?.optBoolean("showBack", true) ?: true,
                    background = titleObj?.optString("background", "#FFFFFF").orEmpty().ifBlank { "#FFFFFF" },
                    color = titleObj?.optString("color", "#000000").orEmpty().ifBlank { "#000000" }
                ),
                window = WindowConfig(
                    orientation = windowObj?.optString("orientation", "portrait").orEmpty().ifBlank { "portrait" },
                    fullscreen = windowObj?.optBoolean("fullscreen", false) ?: false
                ),
                appCommunication = AppCommConfig(
                    allow = commObj?.optBoolean("allow", false) ?: false,
                    requireUserConsent = commObj?.optBoolean("requireUserConsent", true) ?: true,
                    consentOnce = commObj?.optBoolean("consentOnce", true) ?: true
                ),
                rawJson = text
            )
        }

        /** `entry` 指向的文件必须存在于包里（news.md §4 第 3 步）。 */
        fun validateEntry(entry: String, zipEntryNames: Set<String>) {
            if (entry !in zipEntryNames) {
                throw Invalid("entry 指向的文件不存在：$entry")
            }
        }

        /** 短名（`INTERNET`）也能写，统一补全成 `android.permission.INTERNET`。 */
        fun normalizePermission(p: String): String {
            val s = p.trim()
            return if (s.startsWith("android.permission.")) s else "android.permission.$s"
        }

        private fun JSONArray.toStringList(): List<String> =
            (0 until length()).mapNotNull { optString(it, "").takeIf { s -> s.isNotBlank() } }

        /**
         * 语义化版本比较（数字逐段比，不是字符串比 —— 否则 `"1.10" < "1.9"`）。
         * 返回 <0 / 0 / >0。
         */
        fun compareVersion(a: String, b: String): Int {
            fun parts(s: String) = s.trim().split(".", "-", "_")
                .map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
            val pa = parts(a)
            val pb = parts(b)
            for (i in 0 until maxOf(pa.size, pb.size)) {
                val x = pa.getOrElse(i) { 0 }
                val y = pb.getOrElse(i) { 0 }
                if (x != y) return x - y
            }
            return 0
        }
    }
}

/**
 * 从库里存着的 `manifestJson` 还原 manifest；**解析失败不抛异常**，退回一份最小可用配置。
 *
 * 为什么要有兜底：manifest 备份理论上一定合法（安装时校验过），但库里的数据可能被手改过。
 * 这种情况下不该让应用直接打不开 —— 标题栏、网络策略用默认值，能跑起来才是第一位的。
 * ⚠️ 兜底 JSON 必须用 [JSONObject] 拼，不能字符串拼接：应用名里带引号会拼出非法 JSON。
 */
fun manifestOfOrDefault(app: ToolboxApp): ToolboxManifest {
    runCatching { ToolboxManifest.parse(app.manifestJson) }.getOrNull()?.let { return it }
    // ⚠️ 兜底的 id 也必须过 id 格式校验，否则 parse() 还是会抛 —— 兜底就白做了
    val safeId = app.id.takeIf { APP_ID_REGEX.matches(it) } ?: "P.toolbox.fallback.model"
    val fallback = JSONObject().apply {
        put("id", safeId)
        put("name", app.name.ifBlank { safeId })
        put("version", app.version.ifBlank { "0.0.0" })
        put("entry", app.entry.ifBlank { "index.html" })
    }.toString()
    return ToolboxManifest.parse(fallback)
}

// ======================================================================
// 路径 / 目录
// ======================================================================

/**
 * 应用安装根目录：`Android/data/<包名>/files/apps/`（用户 2026-10-10 指定）。
 * 走 `getExternalFilesDir` —— 不需要任何存储权限，卸载 App 时系统会一起清掉。
 */
fun toolboxAppsRoot(ctx: Context): File =
    File(ctx.getExternalFilesDir(null), "apps").apply { mkdirs() }

/** 单个应用的安装目录。**覆盖更新时会整个重建**，所以应用自己写的文件不要放这里。 */
fun toolboxAppDir(ctx: Context, appId: String): File =
    File(toolboxAppsRoot(ctx), appId)

/**
 * 单个应用的**数据目录**（应用自己写的文件放这里）。
 *
 * 和安装目录分开是必须的：news.md §10 要求「同 id 覆盖更新时保留用户数据」，
 * 而更新要清掉旧安装文件 —— 数据放一起就会被一起删掉。
 * 卸载应用时这个目录才跟着删。
 */
fun toolboxAppDataDir(ctx: Context, appId: String): File =
    File(ctx.getExternalFilesDir(null), "appdata/$appId").apply { mkdirs() }

/** 每个应用独立的 WebView 数据目录（localStorage / cookies 隔离，news.md §8）。 */
fun toolboxAppWebViewDir(ctx: Context, appId: String): File =
    File(ctx.getExternalFilesDir(null), "webview/$appId").apply { mkdirs() }

/** 错误日志目录：`filesDir/logs/`（news.md §12）。 */
fun toolboxLogDir(ctx: Context): File =
    File(ctx.filesDir, "logs").apply { mkdirs() }

// ======================================================================
// 日志（news.md §12：只写 filesDir/logs/，只保留 2 天，只查看不上传）
// ======================================================================

object ToolboxLog {

    private const val KEEP_DAYS = 2

    @Synchronized
    fun write(ctx: Context, tag: String, message: String, tr: Throwable? = null) {
        try {
            val dir = toolboxLogDir(ctx)
            prune(dir)
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val f = File(dir, "toolbox-$day.log")
            val sb = StringBuilder()
            sb.append('[')
                .append(SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date()))
                .append("] [").append(tag).append("] ").append(message).append('\n')
            tr?.let { sb.append(android.util.Log.getStackTraceString(it)).append('\n') }
            f.appendText(sb.toString())
        } catch (_: Exception) {
            // 日志本身失败不能影响主流程
        }
    }

    /** 删除超过 2 天的日志文件。 */
    private fun prune(dir: File) {
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 3600_000L
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.lastModified() < cutoff) f.delete()
        }
    }

    /** 读取现存日志（按时间正序），供工具箱内「查看日志」用。 */
    fun readAll(ctx: Context): String {
        val dir = toolboxLogDir(ctx)
        prune(dir)
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }.orEmpty()
        if (files.isEmpty()) return "（暂无日志）"
        return buildString {
            files.forEach { f ->
                append("===== ").append(f.name).append(" =====\n")
                append(runCatching { f.readText() }.getOrDefault("（读取失败）"))
                append('\n')
            }
        }
    }
}
