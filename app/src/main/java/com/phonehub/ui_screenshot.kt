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

    internal fun MainActivity.getScreenshotView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_screenshot, null)
        v.findViewById<Button>(R.id.btnTakeScreenshot)?.applyDarkTheme(primary = true)

        v.findViewById<Button>(R.id.btnTakeScreenshot)?.setOnClickListener {
            ConnectionManager.triggerScreenshot()
        }
        refreshScreenshotList(v)
        return v
    }

    internal fun MainActivity.refreshScreenshotList(v: View) {
        val list = v.findViewById<ListView>(R.id.screenshotList)
        val empty = v.findViewById<TextView>(R.id.screenshotEmpty)
        // 扫描应用内部目录（PC截图和手机截图临时文件）
        val localDir = File(getExternalFilesDir(null), "Received")
        val files = mutableListOf<File>()
        // 手机截图回传临时文件：screenshot_*.png
        localDir.listFiles { f -> f.name.endsWith(".png") && f.name.startsWith("screenshot_") }
            ?.let { files.addAll(it) }
        val sortedFiles = files.sortedByDescending { it.lastModified() }
        if (sortedFiles.isEmpty()) {
            empty.visibility = View.VISIBLE
            list.adapter = null
        } else {
            empty.visibility = View.GONE
            val names = sortedFiles.map { "${it.name}\n${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(it.lastModified()))}" }
            list.adapter = ArrayAdapter(this, R.layout.item_simple_list, names)
            list.onItemClickListener = android.widget.AdapterView.OnItemClickListener { _, _, pos, _ ->
                showScreenshotViewer(sortedFiles[pos])
            }
        }
    }

    // ============================== 截图批注 ==============================
