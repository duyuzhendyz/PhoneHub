package com.phonehub


import com.phonehub.MainActivity.UrlHistoryItem
import com.phonehub.MainActivity.PageDrag
import com.phonehub.MainActivity.FuncInfo
import com.phonehub.MainActivity.RevealSnapshot
import com.phonehub.MainActivity.SlideSnapshot
import com.phonehub.MainActivity.FileHistoryItem
import com.phonehub.MainActivity.BrushOp
import com.phonehub.MainActivity.ArrowOp
import com.phonehub.MainActivity.RectOp
import com.phonehub.MainActivity.TextOp
import com.phonehub.MainActivity.MosaicOp
import com.phonehub.MainActivity.PcAudioBridge
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.CountDownTimer
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebSettings
import android.webkit.JavascriptInterface
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.util.Log
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.text.Editable
import android.content.res.Configuration
import java.net.HttpURLConnection
import java.net.URL
import android.text.InputType
import android.text.TextWatcher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.drawerlayout.widget.DrawerLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.Manifest
import android.graphics.Typeface
import com.phonehub.livemap.SyncApi
import com.phonehub.livemap.TrackService
import com.phonehub.livemap.TrackViewActivity
import java.util.Calendar

    internal fun MainActivity.getPowerView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_power, null)
        v.findViewById<Button>(R.id.btnPowerShutdown)?.applyDarkTheme(primary = true)
        v.findViewById<Button>(R.id.btnPowerReboot)?.applyDarkTheme(primary = true)
        v.findViewById<Button>(R.id.btnPowerHibernate)?.applyDarkTheme()
        v.findViewById<Button>(R.id.btnPowerLock)?.applyDarkTheme()
        v.findViewById<Button>(R.id.btnPowerCancel)?.applyDarkTheme()

        v.findViewById<Button>(R.id.btnPowerShutdown)?.setOnClickListener {
            showPowerCountdown("关机", "shutdown")
        }
        v.findViewById<Button>(R.id.btnPowerReboot)?.setOnClickListener {
            showPowerCountdown("重启", "reboot")
        }
        v.findViewById<Button>(R.id.btnPowerHibernate)?.setOnClickListener {
            ConnectionManager.sendPowerCommand("hibernate", 0L)
            Toast.makeText(this, "已发送休眠指令", Toast.LENGTH_SHORT).show()
        }
        v.findViewById<Button>(R.id.btnPowerLock)?.setOnClickListener {
            ConnectionManager.sendPowerCommand("lock", 0L)
            Toast.makeText(this, "已发送锁定指令", Toast.LENGTH_SHORT).show()
        }
        v.findViewById<Button>(R.id.btnPowerCancel)?.setOnClickListener {
            ConnectionManager.sendPowerCommand("cancel", 0L)
            Toast.makeText(this, "已发送取消指令", Toast.LENGTH_SHORT).show()
        }
        return v
    }

    internal fun MainActivity.showPowerCountdown(label: String, cmd: String) {
        val self: MainActivity = this
        val v = LayoutInflater.from(this).inflate(R.layout.dialog_power_countdown, null)
        v.findViewById<Button>(R.id.btnPowerCancel).applyDarkTheme(primary = true)
        val title = v.findViewById<TextView>(R.id.powerTitle)
        val countdown = v.findViewById<TextView>(R.id.powerCountdownText)
        val progress = v.findViewById<ProgressBar>(R.id.powerProgressBar)
        title.text = "电脑即将$label"
        progress.max = 30
        progress.progress = 30

        val dialog = AlertDialog.Builder(this).setView(v).setCancelable(false).create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()

        ConnectionManager.sendPowerCommand(cmd, 30_000L)

        val timer = object : CountDownTimer(30_000L, 1000) {
            override fun onTick(millisUntilFinished: Long) {
                val sec = (millisUntilFinished / 1000).toInt()
                countdown.text = sec.toString()
                progress.progress = sec
            }
            override fun onFinish() {
                countdown.text = "0"
                dialog.dismiss()
                Toast.makeText(self, "$label 指令已发送", Toast.LENGTH_SHORT).show()
            }
        }.start()

        v.findViewById<Button>(R.id.btnPowerCancel).setOnClickListener {
            timer.cancel()
            ConnectionManager.sendPowerCommand("cancel", 0L)
            dialog.dismiss()
            Toast.makeText(this, "已取消$label", Toast.LENGTH_SHORT).show()
        }
    }

    // ============================== 推送网页 ==============================

    internal fun MainActivity.getPushWebView(): View {
        val self: MainActivity = this
        val v = LayoutInflater.from(this).inflate(R.layout.page_push_web, null)
        v.findViewById<Button>(R.id.btnPushUrlPc)?.applyDarkTheme(primary = true)
        val urlInput = v.findViewById<EditText>(R.id.urlInput)
        val list = v.findViewById<ListView>(R.id.urlHistoryList)

        // 首次进入时从 SharedPreferences 加载历史
        if (urlHistory.isEmpty()) loadUrlHistory()

        fun refreshHistory() {
            if (urlHistory.isEmpty()) {
                list.adapter = null
            } else {
                // 显示方向标签 + URL + 时间
                val displays = urlHistory.map {
                    val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it.timestamp))
                    "[${it.direction}] ${it.url}\n$time"
                }
                list.adapter = ArrayAdapter(this, R.layout.item_simple_list, displays)
                list.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
                    urlInput.setText(urlHistory[pos].url)
                }
            }
        }
        list.post { refreshHistory() }

        v.findViewById<Button>(R.id.btnPushUrlPc)?.setOnClickListener {
            var url = urlInput.text?.toString()?.trim() ?: ""
            if (url.isEmpty()) {
                Toast.makeText(this, "请输入 URL", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                url = "https://$url"
            }
            // 按 project_memory 规定使用 Via 浏览器，不再指定 Edge；useEdge=false 让电脑用默认浏览器打开
            ConnectionManager.pushUrlToPc(url, false)
            // 手机 -> 电脑，方向标签 "电脑 <- 手机"
            addUrlHistory(url, "电脑 <- 手机")
            refreshHistory()
            Toast.makeText(this, "已发送到电脑", Toast.LENGTH_SHORT).show()
        }

        // 收集电脑推送过来的 URL，加入历史并标注方向 "电脑 -> 手机"
        lifecycleScope.launch {
            ConnectionManager.receivedUrl.collect { url ->
                if (url.isNotEmpty()) {
                    addUrlHistory(url, "电脑 -> 手机")
                    refreshUrlHistoryList()
                    Toast.makeText(self, "收到电脑推送 URL: $url", Toast.LENGTH_LONG).show()
                }
            }
        }

        // 收集电脑端发来的 URL 历史同步数据，合并到本地
        lifecycleScope.launch {
            ConnectionManager.urlHistorySync.collect { remoteHistory ->
                var changed = false
                for (item in remoteHistory) {
                    val url = item["url"] as? String ?: ""
                    val direction = item["direction"] as? String ?: ""
                    val timestamp = item["timestamp"] as? Long ?: 0L
                    if (url.isEmpty()) continue
                    // 去重：同 URL 同方向则跳过
                    val exists = urlHistory.any { it.url == url && it.direction == direction }
                    if (!exists) {
                        urlHistory.add(UrlHistoryItem(url, direction, timestamp))
                        changed = true
                    }
                }
                if (changed) {
                    // 按时间降序排序
                    urlHistory.sortByDescending { it.timestamp }
                    if (urlHistory.size > 50) urlHistory.subList(50, urlHistory.size).clear()
                    saveUrlHistory()
                    refreshUrlHistoryList()
                }
            }
        }
        return v
    }

    // ============================== 电脑声音（WebView 自动收听） ==============================

    /**
     * 电脑声音页：用 WebView 承载桌面端音频网页（http://<电脑>:4598/），
     * 关闭「需用户手势才能播放媒体」限制，实现打开即自动收听（无需手动点「开始」）。
     */
    // 说明：原 `getPcAudioWebView()`（独立「电脑声音」页）已删除 ——
    // 电脑声音已并入「远程控制」页，由 enablePcAudio() 创建并挂到后台容器，
    // 页面本身不再需要任何视图（封面/曲名走 JS 桥回传给原生控件）。

    internal fun MainActivity.configurePcAudioWebView(web: WebView) {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            try {
                // API 17+：允许免用户手势自动播放音频/视频
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
                    mediaPlaybackRequiresUserGesture = false
                }
            } catch (_: Exception) {}
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pcAudioPageLoaded = true
                LogUtil.connI("[电脑声音] 网页加载完成: $url")
            }

            override fun onReceivedError(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
                error: android.webkit.WebResourceError?
            ) {
                // 只认主文档的失败；子资源（favicon 等）失败不算
                if (request?.isForMainFrame == true) {
                    pcAudioPageLoaded = false
                    LogUtil.connW("[电脑声音] 网页加载失败: ${request.url} " +
                            "code=${error?.errorCode} ${error?.description}")
                }
            }
        }
        // JS 桥：网页里的播放/暂停/上一曲/下一曲按钮调用它来控制手机端与电脑端
        web.addJavascriptInterface(PcAudioBridge(), "PcAudioBridge")
        web.setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
        // 打开即加载电脑声音网页（网页内 WebSocket 自动连、AudioContext 自动播放）
        // Cloudflare 隧道下音频网页端口（4598）不可达，此时返回 null，明确提示而不是白屏等超时
        val audioUrl = ConnectionManager.getPcAudioWebUrl()
        if (audioUrl == null) {
            LogUtil.connW("[电脑声音] 隧道方式取不到 4598 地址，无法加载网页")
            Toast.makeText(this, "当前隧道方式不支持电脑声音（根地址直连主端口，无法访问 4598）",
                Toast.LENGTH_LONG).show()
        } else {
            LogUtil.connI("[电脑声音] 加载网页: $audioUrl")
            web.loadUrl(audioUrl)
        }
    }

    /** 创建常驻后台容器（置于 mainContainer 之下被遮挡，但 WebView 仍挂载在窗口上继续出声） */
    internal fun MainActivity.ensurePcAudioHost(): FrameLayout {
        if (pcAudioHost != null) return pcAudioHost!!
        val host = FrameLayout(this)
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ).apply { topMargin = dp(56) }
        rootFrame?.addView(host, 0, lp)
        pcAudioHost = host
        return host
    }

    /** 离开电脑声音页：把 WebView 移入后台容器，连接与播放均保持 */
    internal fun MainActivity.reparentAudioWebViewToHost() {
        val web = pcAudioWebView ?: return
        val host = ensurePcAudioHost()
        (web.parent as? ViewGroup)?.removeView(web)
        host.addView(web, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
    }

    /** 通知栏「停止播放」→ 手机端停止收听（网页 AudioContext 静音/挂起） */
    fun MainActivity.stopPcAudioListening() {
        pcAudioWebView?.evaluateJavascript("if(window.pcAudioStop)pcAudioStop();") { _ -> }
        // 互斥标志**直接清掉**，不能只指望网页回调 setPlaying(false)：
        // 网页没回调（页面被回收/JS 没跑）时 isPcAudioWebPlaying() 会一直 true，
        // 投屏就被永久挡住。这里兜底，保证"停止收听 = 解除互斥"。
        ConnectionManager.setPcAudioWebPlaying(false)
        ConnectionManager.setPcAudioKeepAlive(false)
        pcAudioListening = false
        syncPcAudioSwitch()
    }

    /** 通知栏「开启播放」→ 手机端恢复收听 */
    fun MainActivity.startPcAudioListening() {
        val web = pcAudioWebView
        if (web == null) {
            // WebView 还没建（比如通知栏点了开启、但远程控制页还没打开过）→ 直接开一次收听
            enablePcAudio()
            return
        }
        web.evaluateJavascript("if(window.pcAudioStart)pcAudioStart();") { _ -> }
    }

    /** 把开关控件同步成当前收听状态（受 guard 保护，不会递归触发监听器） */
    internal fun MainActivity.syncPcAudioSwitch() {
        val sw = pcAudioSwitchRef ?: return
        if (sw.isChecked == pcAudioListening) return
        pcAudioSwitchGuard = true
        sw.isChecked = pcAudioListening
        pcAudioSwitchGuard = false
    }

    /**
     * 打开「接收电脑声音」：首次会创建 WebView 并挂到后台容器。
     * 后台容器在 mainContainer 之下被遮挡 —— 界面上看不见（封面/曲名由原生控件显示），
     * 但保持挂载才能持续出声，切页面、退后台也不停。
     */
    internal fun MainActivity.enablePcAudio(): Boolean {
        // 互斥（防啸叫）：投屏内录 + 手机外放电脑声音会自激
        if (PhoneHubMirrorService.instance?.isMirrorRunning() == true) {
            Toast.makeText(this, "投屏中无法收听电脑声音（防止啸叫），请先停止投屏",
                Toast.LENGTH_LONG).show()
            return false
        }
        // 隧道方式下访问不到音频端口（4598），明确提示，别让用户对着空页面等超时
        if (ConnectionManager.getPcAudioWebUrl() == null) {
            Toast.makeText(this, "当前隧道方式不支持电脑声音（无法访问 4598）",
                Toast.LENGTH_LONG).show()
            return false
        }
        var web = pcAudioWebView
        if (web == null) {
            web = WebView(this)
            pcAudioWebView = web
            pcAudioPageLoaded = false
            configurePcAudioWebView(web)   // 内部会加载音频网页
        } else {
            // 已有 WebView：上次可能没加载成功（当时隧道没通 / 页面被回收 / WebView 被系统回收过）。
            // 必须补一次 loadUrl —— 否则「关掉开关再打开」永远救不回来，
            // 表现就是"开关是开的、但桌面端连一条 HTTP 请求都收不到"。
            val want = ConnectionManager.getPcAudioWebUrl()
            if (want != null && (web.url != want || !pcAudioPageLoaded)) {
                LogUtil.connI("[电脑声音] 重新加载网页: $want（上次" +
                        (if (pcAudioPageLoaded) "已加载" else "未加载成功") + "）")
                web.loadUrl(want)
            }
        }
        val host = ensurePcAudioHost()
        if (web.parent !== host) {
            (web.parent as? ViewGroup)?.removeView(web)
            host.addView(web, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT))
        }
        web.evaluateJavascript("if(window.pcAudioStart)pcAudioStart();") { _ -> }
        // 收听期间常驻的「电脑声音」媒体通知（后台也保留）
        ConnectionManager.showPcMediaNotification()
        pcAudioListening = true
        syncPcAudioSwitch()
        return true
    }

    /** 关闭「接收电脑声音」 */
    internal fun MainActivity.disablePcAudio() {
        stopPcAudioListening()
        ConnectionManager.cancelPcMediaNotification()
    }

    /** 刷新推送网页页面的历史列表显示 */
    internal fun MainActivity.refreshUrlHistoryList() {
        pageCache[15]?.let { cv ->
            cv.findViewById<ListView>(R.id.urlHistoryList)?.let { lv ->
                if (urlHistory.isEmpty()) {
                    lv.adapter = null
                } else {
                    val displays = urlHistory.map {
                        val time = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it.timestamp))
                        "[${it.direction}] ${it.url}\n$time"
                    }
                    lv.adapter = ArrayAdapter(this, R.layout.item_simple_list, displays)
                }
            }
        }
    }

    // ============================== 设置 ==============================
