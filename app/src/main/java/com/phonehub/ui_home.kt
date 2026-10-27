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

    /** 累计字节 → 人类可读速率（两次采样差 / 时间差） */
    internal fun MainActivity.netRateText(deltaBytes: Long, deltaMs: Long): String {
        if (deltaMs <= 0L || deltaBytes < 0L) return "--"
        val bps = deltaBytes * 1000.0 / deltaMs
        return when {
            bps >= 1024 * 1024 -> "%.1f MB/s".format(bps / (1024 * 1024))
            bps >= 1024 -> "%.0f KB/s".format(bps / 1024)
            else -> "%.0f B/s".format(bps)
        }
    }

    /** 上传速率（电脑端上报的是 psutil 累计发送字节数） */
    internal fun MainActivity.fmtUploadSpeed(cumulative: Long, atMs: Long): String {
        val prevVal = lastNetSent
        val prevAt = lastNetAtSent
        lastNetSent = cumulative
        lastNetAtSent = atMs
        if (prevAt <= 0L) return "--"
        return netRateText(cumulative - prevVal, atMs - prevAt)
    }

    /** 下载速率（电脑端上报的是 psutil 累计接收字节数） */
    internal fun MainActivity.fmtDownloadSpeed(cumulative: Long, atMs: Long): String {
        val prevVal = lastNetRecv
        val prevAt = lastNetAtRecv
        lastNetRecv = cumulative
        lastNetAtRecv = atMs
        if (prevAt <= 0L) return "--"
        return netRateText(cumulative - prevVal, atMs - prevAt)
    }

    /**
     * 把一份 [ConnectionManager.PcStatus] 填进主页「电脑状态」四宫格。
     *
     * 抽出来是因为有两条路径要填同一组控件：
     *   1. pcStatus 状态流每次推送（运行期刷新）；
     *   2. 主页视图刚建好时垫一次当前值（[seedHomePcStats]）。
     * 两处格式必须一致，所以只留这一份实现，别再各写一遍。
     */
    internal fun MainActivity.fillHomePcStats(page: View, st: ConnectionManager.PcStatus) {
        page.findViewById<TextView>(R.id.pcCpuText)?.text =
            if (st.cpu > 0f) "${st.cpu.toInt()}%" else "--"
        page.findViewById<TextView>(R.id.pcMemText)?.text =
            if (st.mem > 0f) "${st.mem.toInt()}%" else "--"
        page.findViewById<TextView>(R.id.pcUpText)?.text =
            if (st.netSent > 0L) fmtUploadSpeed(st.netSent, st.at) else "--"
        page.findViewById<TextView>(R.id.pcDownText)?.text =
            if (st.netRecv > 0L) fmtDownloadSpeed(st.netRecv, st.at) else "--"
    }

    /**
     * 主页视图刚建出来时，用 pcStatus 的**当前值**先垫一遍，避免闪 "--"。
     *
     * 背景：连接状态一变就 `pageCache.remove(0)`，下次进主页会重建视图，
     * 新视图的初始文字是 "--"，要等 pcStatus 下一次推送才有数据 ——
     * 从别的页面切回主页时那一下就是用户报的「电脑信息显示会一会的消失」。
     *
     * ⚠️ 这里读的是 StateFlow 的当前值（`value`），不是 collect：
     * 视图构造期间挂收集器会拿到一个还没 addView 的视图，且会与 setupFlows 里
     * 那个收集器重复。只补一次快照，后续仍然由流负责。
     *
     * ⚠️ CPU / 内存可以直接垫（纯展示值）。**速率不能**：
     * `fmtUploadSpeed` 会写 `lastNetSent/lastNetAtSent` 这组采样点，构造期调它等于
     * 把采样点提前挪到"现在"，下一次流推送算出来的差值就被吃掉，速率会偏低甚至为 0。
     * 所以速率格只在**已经有采样点**时按差值算一次纯展示值，且不碰采样点。
     */
    internal fun MainActivity.seedHomePcStats(page: View) {
        val st = ConnectionManager.pcStatus.value
        page.findViewById<TextView>(R.id.pcCpuText)?.text =
            if (st.cpu > 0f) "${st.cpu.toInt()}%" else "--"
        page.findViewById<TextView>(R.id.pcMemText)?.text =
            if (st.mem > 0f) "${st.mem.toInt()}%" else "--"
        // 用已有采样点算一次显示值，**不更新** lastNet* —— 采样点的推进只归流那条路径
        page.findViewById<TextView>(R.id.pcUpText)?.text =
            if (st.netSent > 0L && lastNetAtSent > 0L && st.at > lastNetAtSent) {
                netRateText(st.netSent - lastNetSent, st.at - lastNetAtSent)
            } else "--"
        page.findViewById<TextView>(R.id.pcDownText)?.text =
            if (st.netRecv > 0L && lastNetAtRecv > 0L && st.at > lastNetAtRecv) {
                netRateText(st.netRecv - lastNetRecv, st.at - lastNetAtRecv)
            } else "--"
    }

    // ============================== 圆形揭示转场 ==============================
