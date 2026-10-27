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

    internal fun MainActivity.notifKey(item: ConnectionManager.NotificationItem): String {
        return item.key.ifEmpty { "${item.packageName}|${item.sbnTag}|${item.sbnId}" }
    }

    /**
     * 通知黑名单选择弹窗：显示所有已安装应用，勾选不转发的应用
     */
    internal fun MainActivity.showNotificationBlacklistDialog() {
        val pm = packageManager
        val installed = pm.getInstalledApplications(0)
            .filter { it.packageName != "com.phonehub" }
            .sortedBy { it.loadLabel(pm).toString().lowercase() }

        val blacklist = NotificationListener.getBlacklist(this).toMutableSet()
        val appNames = installed.map { it.loadLabel(pm).toString() }
        val pkgNames = installed.map { it.packageName }
        val checked = pkgNames.map { it in blacklist }.toBooleanArray()

        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(
            this, com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog
        )
            .setTitle("选择不转发的应用")
            .setMultiChoiceItems(appNames.toTypedArray(), checked) { _, which, isChecked ->
                if (isChecked) blacklist.add(pkgNames[which]) else blacklist.remove(pkgNames[which])
            }
            .setPositiveButton("保存") { _, _ ->
                NotificationListener.setBlacklist(this, blacklist)
                Toast.makeText(this, "黑名单已更新", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
        // 底色 / 圆角 / 文字色全部交给 Material3 主题。
        // 原来这里手动 setBackgroundDrawable(纯色) + 逐行 setTextColor(白) + roundedBg
        // 是为了救 android.app.AlertDialog（走系统对话框主题、不跟 AppTheme）；
        // 换成 MaterialAlertDialog 之后这些覆盖反而有害 —— 把 M3 的圆角 surface
        // 换成直角纯色块，就是「弹窗主题不对」的观感。
    }

    internal fun MainActivity.getNotificationsView(): View {
        // 通知权限完全由用户手动点击"开启通知使用权"按钮触发，不在进入页面时自动检查或跳转
        val v = LayoutInflater.from(this).inflate(R.layout.page_notifications, null)
        v.findViewById<Button>(R.id.btnNotifWhitelist)?.applyDarkTheme()
        v.findViewById<Button>(R.id.btnNotifPermission)?.applyDarkTheme()
        v.findViewById<Button>(R.id.btnNotifRefresh)?.applyDarkTheme()
        // 两个 Tab 按钮不在这里统一刷亮色底 —— 它们要区分选中/未选中，
        // 由下面的 styleNotifTabs() 统一上色（亮底黑字 / 深底浅字）。
        val activeList = v.findViewById<ListView>(R.id.notifActiveList)
        val historyList = v.findViewById<ListView>(R.id.notifHistoryList)
        val empty = v.findViewById<TextView>(R.id.notifEmpty)
        val filterEdit = v.findViewById<EditText>(R.id.notifFilter)
        val permissionBar = v.findViewById<LinearLayout>(R.id.notifPermissionBar)
        val permissionText = v.findViewById<TextView>(R.id.notifPermissionText)
        val btnPermission = v.findViewById<Button>(R.id.btnNotifPermission)
        val btnRefresh = v.findViewById<Button>(R.id.btnNotifRefresh)
        val btnActiveTab = v.findViewById<Button>(R.id.btnNotifActiveTab)
        val btnHistoryTab = v.findViewById<Button>(R.id.btnNotifHistoryTab)
        val chipsScroll = v.findViewById<android.widget.HorizontalScrollView>(R.id.notifAppChipsScroll)
        val chipsBox = v.findViewById<LinearLayout>(R.id.notifAppChips)

        // 当前显示的 Tab："active" 或 "history"
        var currentTab = "active"
        // 当前选中的应用筛选（null = 全部）
        var filterPkg: String? = null
        // 包名 → 应用显示名缓存（getApplicationInfo 不便宜，别每行都查）
        val appLabelCache = HashMap<String, String>()

        // refresh 需要调用下面的 buildAppChips，而 buildAppChips 的点击回调又需要调用 refresh ——
        // Kotlin 的局部函数只能"先声明后用"，互相调用会 Unresolved reference，
        // 所以用函数变量做前向声明（赋值在下面 refresh 定义处）。
        var refresh: () -> Unit = {}

        fun appLabel(pkg: String): String {
            appLabelCache[pkg]?.let { return it }
            val name = try {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(ai).toString()
            } catch (_: Exception) {
                pkg.substringAfterLast('.')   // 查不到就用包名末段，别显示一长串
            }
            appLabelCache[pkg] = name
            return name
        }

        /** 按应用聚合出筛选按钮；数量多的排前面，选中的高亮。 */
        fun buildAppChips(sourceList: List<ConnectionManager.NotificationItem>) {
            chipsBox.removeAllViews()
            val counts = LinkedHashMap<String, Int>()
            for (it in sourceList) counts[it.packageName] = (counts[it.packageName] ?: 0) + 1
            // 选中的应用已经没有通知了（比如刷新后消失）→ 回到"全部"，否则会看到空列表
            if (filterPkg != null && !counts.containsKey(filterPkg)) filterPkg = null
            chipsScroll.visibility = if (counts.size <= 1) View.GONE else View.VISIBLE

            fun addChip(text: String, pkg: String?) {
                val b = Button(this)
                b.text = text
                b.textSize = 12f
                b.isAllCaps = false
                val selected = (pkg == filterPkg)
                // 通知分类（应用筛选条）：圆角 + M3 主题配色。
                // 背景/文字/描边全部引用主题变量，不硬编码颜色。
                //
                // ⚠️ 选中态底色必须是 `?attr/colorPrimary`，**不能**用 AppBackground.accent。
                // 全局规矩：按钮底色只有一个色源 = colorPrimary（#A9C7FF）；
                // accent 的定位是「点击 / 选中反馈颜色」（底栏指示块、选中图标、
                // 主题色预览色块），拿它刷按钮底会跟设置页那排色块走偏 ——
                // 这正是用户报的「显示通知分类的那个组件主题不对」。
                //
                //   选中   = colorPrimary 底 + 黑字；
                //   未选中 = colorSurfaceContainerHigh 底 + colorOnSurface 文字 + outline 描边。
                // M3 下 Button 是 MaterialButton，自绘背景，用 backgroundTintList + cornerRadius，
                // 不能靠 setBackgroundColor（会被 tint 覆盖）。
                val primary = resolveAttrColor(com.google.android.material.R.attr.colorPrimary)
                val onPrimary = 0xFF000000.toInt()
                val bgUnsel = resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)
                val fgUnsel = resolveAttrColor(com.google.android.material.R.attr.colorOnSurface)
                val strokeUnsel = resolveAttrColor(com.google.android.material.R.attr.colorOutline)
                b.applySolidStyle(
                    bgColor = if (selected) primary else bgUnsel,
                    textColor = if (selected) onPrimary else fgUnsel
                )
                if (b is com.google.android.material.button.MaterialButton) {
                    b.cornerRadius = dp(18)
                    b.strokeWidth = if (selected) 0 else dp(1)
                    if (!selected) {
                        b.strokeColor = android.content.res.ColorStateList.valueOf(strokeUnsel)
                    }
                }
                b.setPadding(26, 4, 26, 4)
                b.setOnClickListener { filterPkg = pkg; refresh() }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.rightMargin = 8
                chipsBox.addView(b, lp)
            }
            addChip("全部(${sourceList.size})", null)
            for (e in counts.entries.sortedByDescending { it.value }) {
                addChip("${appLabel(e.key)}(${e.value})", e.key)
            }
        }

        v.findViewById<Button>(R.id.btnNotifWhitelist)?.setOnClickListener {
            showNotificationBlacklistDialog()
        }

        fun checkPermissionAndTrigger() {
            // 仅更新 UI 显示权限状态，不自动触发跳转或重绑
            val enabled = ConnectionManager.isNotificationListenerEnabled()
            if (enabled) {
                if (NotificationListener.instance == null) {
                    permissionBar.visibility = View.VISIBLE
                    permissionText.text = "权限已开启但服务未连接，请关闭再重新开启「PhoneHub」开关"
                    btnPermission.text = "去重新开启"
                } else {
                    permissionBar.visibility = View.GONE
                }
            } else {
                permissionBar.visibility = View.VISIBLE
                permissionText.text = "通知监听权限未开启，无法获取通知"
                btnPermission.text = "去开启"
            }
        }

        refresh = {
            val q = filterEdit?.text?.toString()?.trim()?.lowercase() ?: ""
            val sourceList = if (currentTab == "active") activeNotifItems else notifHistoryItems
            buildAppChips(sourceList)
            var filtered: List<ConnectionManager.NotificationItem> = sourceList
            if (filterPkg != null) filtered = filtered.filter { it.packageName == filterPkg }
            if (q.isNotEmpty()) {
                filtered = filtered.filter {
                    // 搜索同时匹配：应用显示名 / 包名 / 标题 / 正文（用户想找"微信"不该只能打包名）
                    appLabel(it.packageName).lowercase().contains(q) ||
                    it.packageName.lowercase().contains(q) ||
                    it.title.lowercase().contains(q) ||
                    it.text.lowercase().contains(q)
                }
            }
            val targetList = if (currentTab == "active") activeList else historyList
            if (filtered.isEmpty()) {
                empty.visibility = View.VISIBLE
                empty.text = when {
                    sourceList.isEmpty() -> "无通知"
                    filterPkg != null -> "「${appLabel(filterPkg!!)}」无通知"
                    else -> "无匹配结果"
                }
                targetList.adapter = null
            } else {
                empty.visibility = View.GONE
                val displays = filtered.map {
                    "${it.title}\n${it.text}\n[${appLabel(it.packageName)}] ${SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(it.timestamp))}"
                }
                targetList.adapter = ArrayAdapter(this, R.layout.item_simple_list, displays)
            }
        }

        // Tab 切换
        // 两态配色都必须走 backgroundTintList：
        //   选中 = 主题亮色底 + 黑字；未选中 = 深色容器底 + 浅字。
        // 原来选中态把文字设成白色，而按钮底是 applyDarkTheme 给的浅蓝 #A9C7FF
        // —— 白字配浅底根本看不清；未选中的浅灰字同样压在浅蓝底上，两个态都是浅底浅字。
        fun styleNotifTabs(which: String) {
            val selBg = resolveAttrColor(com.google.android.material.R.attr.colorPrimary)
            val unselBg = resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)
            val unselFg = resolveAttrColor(android.R.attr.textColorPrimary)
            btnActiveTab?.applySolidStyle(
                if (which == "active") selBg else unselBg,
                if (which == "active") 0xFF000000.toInt() else unselFg
            )
            btnHistoryTab?.applySolidStyle(
                if (which == "history") selBg else unselBg,
                if (which == "history") 0xFF000000.toInt() else unselFg
            )
        }

        btnActiveTab?.setOnClickListener {
            currentTab = "active"
            activeList.visibility = View.VISIBLE
            historyList.visibility = View.GONE
            styleNotifTabs("active")
            refresh()
        }
        btnHistoryTab?.setOnClickListener {
            currentTab = "history"
            activeList.visibility = View.GONE
            historyList.visibility = View.VISIBLE
            styleNotifTabs("history")
            refresh()
        }
        // 默认选中"当前通知"Tab
        btnActiveTab.callOnClick()

        btnPermission?.setOnClickListener {
            try {
                val intent = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            } catch (e: Exception) {
                Toast.makeText(this, "无法打开设置", Toast.LENGTH_SHORT).show()
            }
        }

        btnRefresh?.setOnClickListener {
            // 刷新时清空当前通知列表，手机端会重新发送全部活动通知
            activeNotifItems.clear()
            checkPermissionAndTrigger()
            NotificationListener.instance?.reportAllActiveNotifications()
            refresh()
            val enabled = ConnectionManager.isNotificationListenerEnabled()
            val connected = NotificationListener.instance != null
            when {
                !enabled -> Toast.makeText(this, "通知权限未开启，请先开启", Toast.LENGTH_SHORT).show()
                !connected -> Toast.makeText(this, "服务未连接，请关闭再重新开启权限开关", Toast.LENGTH_LONG).show()
                else -> Toast.makeText(this, "已刷新", Toast.LENGTH_SHORT).show()
            }
        }

        filterEdit?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { refresh() }
            override fun afterTextChanged(s: Editable?) {}
        })

        activeList.post {
            checkPermissionAndTrigger()
            refresh()
        }

        lifecycleScope.launch {
            ConnectionManager.notifications.collect { item ->
                val key = notifKey(item)
                // 更新当前通知列表（替换同 key 的旧通知，新通知插入最前面）
                val existingIdx = activeNotifItems.indexOfFirst { notifKey(it) == key }
                if (existingIdx >= 0) {
                    activeNotifItems[existingIdx] = item
                } else {
                    activeNotifItems.add(0, item)
                }
                // 历史记录：只追加不重复的新通知
                if (notifHistoryItems.none { notifKey(it) == key }) {
                    notifHistoryItems.add(0, item)
                    if (notifHistoryItems.size > 200) {
                        notifHistoryItems.removeAt(notifHistoryItems.size - 1)
                    }
                }
                refresh()
            }
        }
        return v
    }

    // ============================== 文件管理 ==============================
