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

    /**
     * 合并后的剪贴板页：
     * - 上方：当前剪贴板内容显示 + 复制/发送按钮
     * - 下方：剪贴板历史列表（带搜索、来源标注、收藏标记），点击复制，长按收藏
     */
    internal fun MainActivity.getClipboardView(): View {
        // 结构说明（2026-10-03 改，前两版都闪退）：
        //
        // v1 整页塞进 ScrollView —— ❌ ScrollView 里放 ListView，两边都想滚，
        //    测量/嵌套滚动的冲突在进入页面时就炸（用户报「一点就闪退」）。
        // v2 ScrollView.addView(root, 自建 LayoutParams) —— ❌ ScrollView 不接受
        //    自建 LayoutParams，只认自己 generateDefaultLayoutParams() 产出的那个。
        //
        // 现在 v3：根容器回到 match_parent 的 LinearLayout（页面框架不动），
        // **只有上方内容区**（「当前剪贴板」+ 历史/收藏切换 + 搜索框）放进
        // NestedScrollView 独立滚动；历史列表占满剩下的高度、自己滚。
        // 这样「内容很长时能把整页往下拖看到下面组件」的效果由上方滚动区提供，
        // 列表区始终在屏且固定可见，也不会出现 ScrollView 套 ListView 的崩溃。
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        // 上方可滚动区
        val topScroll = androidx.core.widget.NestedScrollView(this).apply {
            // 上限：不给上限的话内容一长就把下方列表整个顶出屏幕。
            // 给个高度上限后，超长内容在这个区内滚动，下方组件始终可见。
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            clipToPadding = false
            overScrollMode = android.widget.ScrollView.OVER_SCROLL_NEVER
            isFillViewport = false
        }
        val topScrollContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        // ⚠️ NestedScrollView 同样只接受自己生成的 LayoutParams，必须单参 addView。
        topScroll.addView(topScrollContent)
        root.addView(topScroll)

        // ===== 标题 =====
        val title = TextView(this).apply {
            text = "剪贴板"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(16))
        }
        topScrollContent.addView(title)

        // ===== 上方：当前剪贴板内容 =====
        val topBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            roundedBg(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val curLabel = TextView(this).apply {
            text = "当前剪贴板:"
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        // 复用 R.id.currentClipText，便于 receivedClipboard flow / onResume 更新
        val currentClipText = TextView(this).apply {
            id = R.id.currentClipText
            text = ""
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            minHeight = dp(60)
            // 当前剪贴板内容很长时，给它一个有上限的滚动区域：
        // 整页已经是 ScrollView 了，但内容框仍限高 —— 否则一段很长的文本会把
        // 下面的「搜索 / 历史列表」推得很远，每次都要拖很远才看得到。
        // 限高 + 框内滚动后，长内容在框内就能看完，下方组件也近得多。
            maxHeight = dp(180)
            maxLines = 12
            ellipsize = android.text.TextUtils.TruncateAt.END
            isVerticalScrollBarEnabled = true
            movementMethod = android.text.method.ScrollingMovementMethod()
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
        }
        // 初始化为系统剪贴板当前内容
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
            if (t.isNotEmpty()) currentClipText.text = t
        } catch (e: Exception) {
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val copyClipBtn = Button(this).apply {
            text = "复制内容"
            applyDarkTheme()
        }
        val sendClipBtn = Button(this).apply {
            text = "推送到电脑"
            applyDarkTheme(primary = true)
        }
        btnRow.addView(copyClipBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(8) })
        btnRow.addView(sendClipBtn, LinearLayout.LayoutParams(0, dp(48), 1f))

        copyClipBtn.setOnClickListener {
            val text = currentClipText.text?.toString() ?: ""
            if (text.isNotEmpty()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("PhoneHub", text))
                Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
            }
        }
        sendClipBtn.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
            if (text.isNotEmpty()) {
                ConnectionManager.sendClipboard(text)
                Toast.makeText(this, "已推送", Toast.LENGTH_SHORT).show()
            }
        }

        topBox.addView(curLabel)
        topBox.addView(currentClipText)
        topBox.addView(btnRow)
        // 卡片挂进上方滚动区（它带背景，渐显时会被整体收成一项）
        topScrollContent.addView(topBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })

        // ===== 下方：剪贴板历史 / 收藏 =====
        val histTitle = TextView(this).apply {
            text = "剪贴板历史 / 收藏"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        }
        topScrollContent.addView(histTitle)

        // 搜索 + 历史/收藏切换行
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            roundedBg(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            setPadding(dp(8), dp(8), dp(8), dp(8)
            )
        }
        val search = EditText(this).apply {
            hint = "搜索..."
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
            setPadding(dp(8), 0, dp(8), 0)
            textSize = 12f
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val btnHist = Button(this).apply { text = "历史" }
        val btnFav = Button(this).apply { text = "收藏" }
        btnHist.applyDarkTheme(primary = true)
        btnFav.applyDarkTheme()
        searchRow.addView(search, LinearLayout.LayoutParams(0, dp(40), 1f))
        searchRow.addView(btnHist, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)
        ).apply { leftMargin = dp(4) })
        searchRow.addView(btnFav, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)
        ).apply { leftMargin = dp(4) })
        topScrollContent.addView(searchRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        // 历史列表：直接挂 root，占满上方滚动区之外的全部剩余空间。
        // root 又是 match_parent 的普通 LinearLayout（不是 ScrollView），
        // 所以 height=0 + weight=1 这里**是生效的** —— 列表始终占满、始终可见，
        // 内容多时自己滚。既避免了 ScrollView 套 ListView 的崩溃，也不用写死高度。
        val list = ListView(this)
        val empty = TextView(this).apply {
            text = "暂无记录"
            setTextColor(resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            textSize = 13f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        root.addView(list, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0
        ).apply { weight = 1f })
        root.addView(empty)

        // 列表刷新逻辑
        fun refresh() {
            val q = search.text?.toString() ?: ""
            val items = if (clipViewMode == "history") {
                if (q.isEmpty()) ConnectionManager.clipboardHistory.value
                else ConnectionManager.searchClipboardHistory(q)
            } else {
                if (q.isEmpty()) ConnectionManager.clipboardFavorites.value
                else ConnectionManager.searchClipboardFavorites(q)
            }
            if (items.isEmpty()) {
                empty.visibility = View.VISIBLE
                empty.text = if (clipViewMode == "history") "暂无历史" else "暂无收藏"
                list.adapter = null
            } else {
                empty.visibility = View.GONE
                // 显示内容 + 来源标注 + 收藏标记
                val displays = items.map {
                    val favMark = if (it.favorite) " ★" else ""
                    "${it.content.take(80)}\n[${it.source}] ${SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it.timestamp))}$favMark"
                }
                list.adapter = ArrayAdapter(this, R.layout.item_simple_list, displays)
                // 点击历史条目直接复制到系统剪贴板
                list.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
                    val item = items[pos]
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("PhoneHub", item.content))
                    Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
                }
                // 长按切换收藏
                list.onItemLongClickListener = android.widget.AdapterView.OnItemLongClickListener { _, _, pos, _ ->
                    val item = items[pos]
                    ConnectionManager.toggleFavorite(item)
                    Toast.makeText(this, if (!item.favorite) "已收藏" else "取消收藏", Toast.LENGTH_SHORT).show()
                    refresh()
                    true
                }
            }
        }

        btnHist.setOnClickListener {
            clipViewMode = "history"
            btnHist.applyDarkTheme(primary = true)
            btnFav.applyDarkTheme()
            refresh()
        }
        btnFav.setOnClickListener {
            clipViewMode = "favorite"
            btnFav.applyDarkTheme(primary = true)
            btnHist.applyDarkTheme()
            refresh()
        }
        search.setOnEditorActionListener { _, _, _ -> refresh(); true }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                refresh()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        // 初次进入刷新
        list.post { refresh() }
        return root
    }

    // ============================== 路线图 ==============================
