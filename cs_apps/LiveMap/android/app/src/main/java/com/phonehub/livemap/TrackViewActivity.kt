package com.phonehub.livemap

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.Toast

/**
 * 手机端查看轨迹（规格八/十）
 * ==========================
 * 复用与电脑端完全相同的 `assets/map.html`（离线自绘 + 瓦片兜底），
 * 数据不经过页面 fetch，而是由本 Activity 注入：
 *   PhoneHub.query(start,end)      → 走 7 天缓存，命中就不请求电脑
 *   PhoneHub.queryFresh(start,end) → 强制问电脑（页面「刷新」按钮）
 *   PhoneHub.toast(msg)            → 弹个原生 Toast
 * 地图页已不提供删除/清空入口，所以这里不再暴露 deleteIds / clearAll。
 */
class TrackViewActivity : Activity() {

    private lateinit var web: WebView
    private var kind = "today"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        kind = intent.getStringExtra("kind") ?: "today"

        web = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            // 缩放完全交给页面里的 Canvas（双指捏合）：关掉 WebView 自带的缩放，
            // 否则它会同时缩放整页，出现画面被拉扯/错位
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            // 关掉滚动条与边缘发光，避免手机上出现一圈蓝/灰色高亮
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            overScrollMode = View.OVER_SCROLL_NEVER
            webViewClient = WebViewClient()
            addJavascriptInterface(Bridge(), "PhoneHub")
        }
        setContentView(web)
        web.loadUrl("file:///android_asset/map.html")
    }

    override fun onDestroy() {
        try {
            web.destroy()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun toast(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    /** JS 桥。方法运行在 WebView 的 JavaBridge 线程，可以直接做网络请求。 */
    private inner class Bridge {

        @JavascriptInterface
        fun query(start: String, end: String): String =
            SyncApi.query(this@TrackViewActivity, kind, start.toLongOrNull() ?: 0L, end.toLongOrNull() ?: 0L)

        @JavascriptInterface
        fun queryFresh(start: String, end: String): String =
            SyncApi.query(
                this@TrackViewActivity, kind,
                start.toLongOrNull() ?: 0L, end.toLongOrNull() ?: 0L, force = true
            )

        @JavascriptInterface
        fun toast(msg: String) = this@TrackViewActivity.toast(msg)
    }
}
