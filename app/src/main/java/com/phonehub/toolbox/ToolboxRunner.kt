package com.phonehub.toolbox

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.phonehub.R
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale

/**
 * 应用运行器（news.md §8）：WebView 加载 `entry`，顶部是**应用自己的**标题栏。
 *
 * 关键设计：
 *  - **每个应用独立 localStorage**：不能靠 `file://`（所有本地文件同源，localStorage 会串）。
 *    这里给每个应用一个**独立的 https 主机名** `https://<slug>.toolbox.local/...`，
 *    由 [ToolboxWebHost] 在 `shouldInterceptRequest` 里映射到安装目录。
 *    浏览器按「协议+主机+端口」隔离存储，所以不同应用天然互不干扰，`fetch` 也能用。
 *  - **应用自己的标题栏**：按 `manifest.titleBar` 画一条原生栏，压在 WebView 之上。
 *  - **返回键**：先 WebView 后退，没有历史才退出应用。
 *  - 运行期间隐藏宿主**顶部栏**、保留**底部栏**。
 *
 * ⚠️ 每次 [open] 都会**重建 WebView**：复用同一个 WebView 会让上一个应用的历史、JS 上下文
 * 残留到下一个应用里。
 */
class ToolboxRunner(
    private val host: AppCompatActivity,
    private val onExit: () -> Unit
) : FrameLayout(host) {

    private var webView: WebView? = null
    private var bridge: ToolboxBridge? = null
    private var webHost: ToolboxWebHost? = null
    private var current: ToolboxApp? = null

    /** 应用自己的标题栏。 */
    private val titleBar = LinearLayout(host).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }

    init {
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        setBackgroundColor(Color.BLACK)
        addView(titleBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(52)))
    }

    /** 是否正在运行某个应用。 */
    fun isRunning(): Boolean = visibility == View.VISIBLE && current != null

    /** 打开应用（或应用的设置页）。[entryRelative] 相对安装目录。 */
    @SuppressLint("SetJavaScriptEnabled")
    fun open(app: ToolboxApp, entryRelative: String) {
        current = app
        webHost = ToolboxWebHost(app)

        // 换应用就重建 WebView，避免上一个应用的 JS 上下文/历史残留
        webView?.let { old ->
            (old.parent as? ViewGroup)?.removeView(old)
            old.removeJavascriptInterface(ToolboxBridge.NAME)
            old.destroy()
        }
        val wv = createWebView(app)
        webView = wv
        // 后加的 View 画在上层 —— 标题栏必须 bringToFront，否则被 WebView 盖住
        bringChildToFront(titleBar)

        val b = ToolboxBridge(host, wv, app, db)
        bridge = b
        wv.addJavascriptInterface(b, ToolboxBridge.NAME)
        // shim 走 HTML 同步注入（见 ToolboxWebHost.injectJs），必须在 loadUrl 之前设好
        webHost?.let { it.injectJs = ToolboxBridge.SHIM }
        // 应用间通信：注册进消息总线，补投排队中的消息
        ToolboxMessageBus.register(app.id) { from, action, data -> b.deliverMessage(from, action, data) }

        renderTitleBar(app)
        wv.loadUrl(webHost!!.urlFor(entryRelative))
        visibility = View.VISIBLE
    }

    /** @return true 表示这次返回被消费掉了。 */
    fun handleBack(): Boolean {
        if (visibility != View.VISIBLE) return false
        val wv = webView
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
            return true
        }
        close()
        return true
    }

    /** 退出应用，回到工具箱主界面。 */
    fun close() {
        webView?.let { wv ->
            runCatching { wv.stopLoading() }
            runCatching { wv.loadUrl("about:blank") }
            runCatching { wv.clearHistory() }
        }
        current?.let { ToolboxMessageBus.unregister(it.id) }
        visibility = View.GONE
        current = null
        onExit()
    }

    /** 离开工具箱页面：暂停（未列入 keepRun 的能力会被 bridge 停掉）。 */
    fun onPageHidden() {
        webView?.onPause()
        bridge?.onPageHidden()
    }

    /** 回到工具箱页面。 */
    fun onPageShown() {
        webView?.onResume()
    }

    /** Activity 销毁时调，避免 WebView 泄漏。 */
    fun destroy() {
        bridge?.destroy()
        current?.let { ToolboxMessageBus.unregister(it.id) }
        webView?.let { wv ->
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.removeJavascriptInterface(ToolboxBridge.NAME)
            wv.destroy()
        }
        webView = null
        bridge = null
        webHost = null
        current = null
    }

    // ==================================================================

    private val db by lazy { ToolboxDb(host) }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(app: ToolboxApp): WebView {
        val policy = manifestOf(app).network
        val wv = WebView(host)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            // 走 https 拦截，不需要 file:// 的宽松开关
            allowFileAccess = false
            allowContentAccess = false
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = if (policy.allowHttp) {
                WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            } else {
                WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView, request: WebResourceRequest
            ): WebResourceResponse? {
                val url = request.url ?: return null
                webHost?.intercept(url)?.let { return it }
                // 非本应用资源的网络请求：按 network 策略放行或拦掉
                return if (allowExternal(app, url)) null else BLOCKED
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                bridge?.injectShim()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                bridge?.injectShim()
            }
        }
        addView(
            wv,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        return wv
    }

    /** 应用自己的标题栏（news.md §8）：按 manifest 的 `titleBar` 配置画。 */
    private fun renderTitleBar(app: ToolboxApp) {
        val cfg = manifestOf(app).titleBar
        titleBar.removeAllViews()
        if (!cfg.show) {
            titleBar.visibility = View.GONE
            return
        }
        titleBar.visibility = View.VISIBLE
        titleBar.setBackgroundColor(parseColor(cfg.background, 0xFF1B1E24.toInt()))
        val fg = parseColor(cfg.color, 0xFFFFFFFF.toInt())

        if (cfg.showBack) {
            titleBar.addView(
                ImageView(host).apply {
                    setImageResource(R.drawable.ic_ph_prev)
                    setColorFilter(fg)
                    setPadding(dp(13), dp(13), dp(13), dp(13))
                    contentDescription = "返回"
                    setOnClickListener { handleBack() }
                },
                LinearLayout.LayoutParams(dp(48), dp(48))
            )
        }
        titleBar.addView(
            TextView(host).apply {
                text = cfg.title.ifBlank { app.name }
                setTextColor(fg)
                textSize = 16f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTypeface(typeface, Typeface.BOLD)
                setPadding(if (cfg.showBack) 0 else dp(16), 0, dp(16), 0)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
    }

    /** manifest 解析失败时不崩（坏数据只影响标题栏/网络策略，不影响能不能打开）。 */
    private fun manifestOf(app: ToolboxApp): ToolboxManifest = manifestOfOrDefault(app)

    private fun allowExternal(app: ToolboxApp, url: Uri): Boolean = runCatching {
        val n = manifestOf(app).network
        if (!n.allow) return@runCatching false
        if (!n.allowHttp && url.scheme == "http") return@runCatching false
        if (n.domains.isNotEmpty() && n.domains.none { it == "*" }) {
            val h = url.host.orEmpty()
            return@runCatching n.domains.any { h == it || h.endsWith(".$it") }
        }
        true
    }.getOrDefault(true)

    private fun parseColor(s: String, fallback: Int): Int =
        runCatching { Color.parseColor(s) }.getOrDefault(fallback)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private val BLOCKED: WebResourceResponse = WebResourceResponse(
            "text/plain", "utf-8", 403, "Blocked by toolbox network policy",
            emptyMap(), ByteArrayInputStream(ByteArray(0))
        )
    }
}

/**
 * 把 `https://<slug>.toolbox.local/<相对路径>` 映射到应用安装目录里的文件。
 *
 * 为什么不用 `file://`：所有本地文件同源 → 每个应用的 localStorage 会互相污染，
 * 且 `fetch`/`XHR` 读本地文件在 file:// 下默认被拦。
 * 「一个应用一个主机名」后，源不同 → localStorage 天然隔离。
 */
class ToolboxWebHost(private val app: ToolboxApp) {

    /**
     * 要**同步注入**到每个 HTML 页面最前面的脚本（JS Bridge 的 shim）。
     *
     * 为什么不靠 `evaluateJavascript`：那是异步的，页面里的内联脚本很可能先跑，
     * 那时 `window.DyuzNative` 还不存在。直接在 HTML 响应里插 `<script>` 才是确定性的。
     */
    var injectJs: String = ""

    private val slug: String = app.id.lowercase(Locale.US)
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')

    fun urlFor(relative: String): String =
        "https://$slug.toolbox.local/" + relative.replace('\\', '/').trimStart('/')

    /** 命中本应用的资源返回响应；否则返回 null（交给上层按网络策略处理）。 */
    fun intercept(url: Uri): WebResourceResponse? {
        if (url.host != "$slug.toolbox.local") return null

        val rel = url.path.orEmpty().trimStart('/')
        val root = try {
            File(app.installPath).canonicalFile
        } catch (e: IOException) {
            return notFound()
        }
        val target = try {
            File(root, rel.ifEmpty { "index.html" }).canonicalFile
        } catch (e: IOException) {
            return notFound()
        }
        // 路径穿越防护：解析后必须仍在安装目录内
        if (target.path != root.path && !target.path.startsWith(root.path + File.separator)) {
            return notFound()
        }
        if (!target.isFile) return notFound()

        val mime = guessMime(target.name)
        val headers = mapOf("Access-Control-Allow-Origin" to "*")
        return try {
            // HTML 页面：把 shim 同步插到 <head> 之后，保证应用脚本一跑就能用 DyuzNative
            if (mime == "text/html" && injectJs.isNotEmpty()) {
                val injected = injectHtml(target.readText(), injectJs)
                WebResourceResponse(
                    "text/html", "utf-8", 200, "OK", headers,
                    ByteArrayInputStream(injected.toByteArray(Charsets.UTF_8))
                )
            } else {
                val charset = if (mime.startsWith("text/") ||
                    mime.contains("json") || mime.contains("javascript") || mime.contains("svg")
                ) "utf-8" else null
                WebResourceResponse(mime, charset, 200, "OK", headers, FileInputStream(target))
            }
        } catch (e: Exception) {
            notFound()
        }
    }

    private fun injectHtml(html: String, js: String): String {
        val tag = "<script>" + js + "</script>"
        val headAt = html.indexOf("<head", ignoreCase = true)
        if (headAt >= 0) {
            val gt = html.indexOf('>', headAt)
            if (gt >= 0) return html.substring(0, gt + 1) + tag + html.substring(gt + 1)
        }
        return tag + html
    }

    private fun notFound(): WebResourceResponse = WebResourceResponse(
        "text/plain", "utf-8", 404, "Not Found", emptyMap(),
        ByteArrayInputStream("404".toByteArray())
    )

    private fun guessMime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return when (ext) {
            "html", "htm" -> "text/html"
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            "ico" -> "image/x-icon"
            "mp3" -> "audio/mpeg"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "txt" -> "text/plain"
            "wasm" -> "application/wasm"
            else -> android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }
}
