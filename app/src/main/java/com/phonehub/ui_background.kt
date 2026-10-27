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

    /** 把背景和强调色重新刷到当前所有已建页面（包括缓存页）。 */
    internal fun MainActivity.refreshBackground() {
        try {
            AppBackground.applyTo(rootFrame)
            for (i in 0 until pageContainer.childCount) {
                AppBackground.applyTo(pageContainer.getChildAt(i))
            }
            for (vv in pageCache.values) AppBackground.applyTo(vv)
            refreshAccentWidgets(rootFrame)
            for (vv in pageCache.values) refreshAccentWidgets(vv)
            // 上面的通用刷新会把按钮配色重置成单值（投屏页两个链路按钮的**禁用态灰**会丢），
            // 所以这里按当前配色再套一次（2026-10-24）。
            mirrorButtonsRefresh?.invoke()
            buildBottomBar()
        } catch (e: Exception) {
        }
    }

    /**
     * 调色板变化后同步已创建控件，而不是只刷新背景和底栏。
     * 旧实现只重刷 AppBackground + bottomBar，缓存页里的主按钮、开关、Spinner、进度条仍留着旧色。
     */
    /**
     * 按当前背景自动反色：把**直接画在大背景上**的文字与图标改成前景色。
     *
     * 需求：「UI 和图标都做上按照背景颜色自动反色」。
     * 背景色由用户任意指定（纯色 / 渐变 / 图片），固定白字在浅色背景上会糊掉。
     *
     * 只处理「祖先里没有自带背景容器」的控件 —— 一旦某个祖先有卡片背景
     * （bg_card / roundedBg / MaterialCardView），那里的底色是主题 surface，
     * 文字应按 surface 反色而不是按大背景反色，否则浅色背景下卡片里会变成深字压深底。
     */
    internal fun MainActivity.autoInvertFg(root: View) {
        val bg = AppBackground.effectiveBgColor(this)
        val fg = AppBackground.autoFg(bg)
        val fgMuted = AppBackground.autoFgMuted(bg)
        applyAutoInvert(root, fg, fgMuted, onCard = false)
    }

    /** 祖先链里是否存在「自带背景的容器」（卡片 / 圆角面板）。 */
    internal fun MainActivity.isInsideCard(v: View): Boolean {
        var p = v.parent as? View ?: return false
        while (p != null) {
            if (p is com.google.android.material.card.MaterialCardView) return true
            // roundedBg 生成的 GradientDrawable 卡片、以及 @drawable/bg_card
            if (p.background is android.graphics.drawable.GradientDrawable) return true
            p = p.parent as? View ?: break
        }
        return false
    }

    internal fun MainActivity.applyAutoInvert(v: View, fg: Int, fgMuted: Int, onCard: Boolean) {
        // 已在卡片里的一律不动，保持卡片自身的主题配色。
        // 递归时把「是否在卡片里」往下传，避免每个节点都重走一遍祖先链（O(n²)）。
        val inCard = onCard || isInsideCard(v)
        if (!inCard) {
            when (v) {
                is android.widget.TextView -> {
                    // 只改「普通正文/说明文字」：当前颜色等于 M3 主题文字色时换成自动前景色；
                    // 强调色/状态色（按钮文字、错误红等）保持原样，否则语义就丢了。
                    val cur = v.currentTextColor
                    val themed = resolveAttrColor(android.R.attr.textColorPrimary)
                    val secondary = resolveAttrColor(android.R.attr.textColorSecondary)
                    if (cur == themed || cur == secondary) {
                        v.setTextColor(fg)
                    } else if (android.graphics.Color.alpha(cur) in 1..250) {
                        v.setTextColor(fgMuted)
                    }
                }
                is android.widget.ImageView -> {
                    // 只染色矢量图标，位图/照片不动
                    if (v.drawable is android.graphics.drawable.VectorDrawable) {
                        v.setColorFilter(fg)
                    }
                }
            }
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                applyAutoInvert(v.getChildAt(i), fg, fgMuted, inCard)
            }
        }
    }

    internal fun MainActivity.refreshAccentWidgets(root: View?) {
        root ?: return
        if (root is Button) root.refreshPhoneHubButtonTheme()
        // ===== 自动反色：文字/图标跟随当前背景亮暗 =====
        // 需求：「UI 和图标都做上按照背景颜色自动反色」。
        // 用户可以任意换背景（纯色/渐变/图片），固定的白字在浅色背景上会看不见。
        // 这里只处理**直接画在大背景上**的 TextView / ImageView；
        // 卡片内部（自带 bg_card 背景）的控件不碰 —— 那里的底色仍是主题 surface，
        // 由 refreshPhoneHubButtonTheme 之类按固定规则处理，动它反而会弄错对比度。
        autoInvertFg(root)
        when (root) {
            is com.google.android.material.materialswitch.MaterialSwitch -> {
                // Material You（M3）开关：造型（轨道描边、滑块缩放动画）由 MaterialSwitch 自己负责，
                // 这里只按 M3 语义给两态配色 —— 选中=主题色轨道 + 深色滑块，
                // 未选中=surfaceContainerHighest 轨道 + outline 滑块，跟 M3 深色主题一致。
                // 未选中态不再用 colorOnSurfaceVariant 当滑块色（那是文字色，偏亮，像被选中的半态）。
                val accent = AppBackground.accent
                val onAccent = 0xFF10131A.toInt()   // 浅色轨道上的滑块：取背景同色阶的深色，对比度最高
                val trackOff = resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHighest)
                val thumbOff = resolveAttrColor(com.google.android.material.R.attr.colorOutline)
                root.thumbTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(onAccent, thumbOff)
                )
                root.trackTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(accent, trackOff)
                )
                // 轨道描边也走 M3 语义色，否则默认描边会跟自定义主题色打架
                root.trackDecorationTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(accent, thumbOff)
                )
            }
            is android.widget.Spinner -> {
                root.backgroundTintList = android.content.res.ColorStateList.valueOf(AppBackground.accent)
                // 用显式 setter：Kotlin 把 popupBackground 解析成只读属性（赋值会报 Val cannot be reassigned），
                // 对应的写入方法是 setPopupBackgroundDrawable。
                root.setPopupBackgroundDrawable(android.graphics.drawable.ColorDrawable(
                    resolveAttrColor(com.google.android.material.R.attr.colorSurface)
                ))
            }
            is android.widget.SeekBar -> {
                // ⚠️ 之前完全没给 SeekBar 配色。
                // AppTheme 走 Theme.Material3，滑块拿到的是 M3 默认 track/progress 色，
                // 在深色卡片上那条轨道只剩一根几乎看不见的细横线 —— 就是用户报的
                // 「显示设置里有一条横向的细横线」。这里按 M3 语义补上：
                //   已走过的部分 = 主题色；未走过 = surfaceContainerHighest（暗但可见）。
                val accent = AppBackground.accent
                val track = resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHighest)
                root.progressTintList = android.content.res.ColorStateList.valueOf(accent)
                root.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(track)
                root.thumbTintList = android.content.res.ColorStateList.valueOf(accent)
                // 涟漪/波纹也跟主题（不设的话是旧的绿色高光）
                root.backgroundTintList = android.content.res.ColorStateList.valueOf(track)
            }
            is android.widget.ProgressBar -> {
                root.progressTintList = android.content.res.ColorStateList.valueOf(AppBackground.accent)
                root.indeterminateTintList = android.content.res.ColorStateList.valueOf(AppBackground.accent)
            }
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) refreshAccentWidgets(root.getChildAt(i))
        }
    }

    /** 从 SharedPreferences 加载 URL 历史 */
    internal fun MainActivity.loadUrlHistory() {
        urlHistory.clear()
        val prefs = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("push_url_history", "") ?: ""
        if (raw.isEmpty()) return
        for (line in raw.split("\n")) {
            if (line.isBlank()) continue
            val parts = line.split("\t", limit = 3)
            if (parts.size == 3) {
                val ts = parts[0].toLongOrNull() ?: continue
                urlHistory.add(UrlHistoryItem(parts[2], parts[1], ts))
            }
        }
    }

    /** 保存 URL 历史到 SharedPreferences */
    internal fun MainActivity.saveUrlHistory() {
        val prefs = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        val raw = urlHistory.joinToString("\n") { "${it.timestamp}\t${it.direction}\t${it.url}" }
        prefs.edit().putString("push_url_history", raw).apply()
    }

    /** 添加一条 URL 历史并去重、限制数量、持久化 */
    internal fun MainActivity.addUrlHistory(url: String, direction: String) {
        // 去重：移除同 URL 同方向的旧记录
        urlHistory.removeAll { it.url == url && it.direction == direction }
        urlHistory.add(0, UrlHistoryItem(url, direction, System.currentTimeMillis()))
        if (urlHistory.size > 50) urlHistory.subList(50, urlHistory.size).clear()
        saveUrlHistory()
    }
