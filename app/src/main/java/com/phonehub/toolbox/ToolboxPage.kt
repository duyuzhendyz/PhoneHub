package com.phonehub.toolbox

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.phonehub.AppBackground
import com.phonehub.R
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 工具箱需要宿主（MainActivity）提供的能力。
 *
 * 为什么要接口：工具箱页面拿到的是 `AppCompatActivity`，直接调宿主自己的方法编译不过；
 * 而且把依赖收成一个接口，宿主那边要改的东西一眼可见（就这 5 个方法）。
 */
interface ToolboxHost {
    /** 打开系统文件选择器挑一个 `.ptim`。 */
    fun pickToolboxPtim(onPicked: (Uri) -> Unit)

    /**
     * 申请屏幕录制（MediaProjection）授权。
     * 必须由 Activity 发起，所以只能让宿主代劳；回调在主线程。
     */
    fun requestToolboxMediaProjection(onResult: (resultCode: Int, data: android.content.Intent?) -> Unit)

    /** 运行态显隐宿主**顶部栏**（底部栏按需求保持可见）。 */
    fun setHostTopBarVisible(visible: Boolean)

    fun showSoftKeyboard(view: View)

    fun hideSoftKeyboard(view: View)
}

/**
 * 工具箱主界面（news.md §3）。
 *
 * 铁律（news.md §0.4 / §3）：**顶部栏、底部栏是宿主的，工具箱一个控件都不往里放**；
 * 所有控件都在**内容区**，以浮动按钮形式呈现：
 *
 * ```
 * |                       [🔍] [☰] |   内容区右上角：搜索、视图切换 {2}
 * |         应用列表 / 大图标        |
 * |                            [+] |   内容区右下角：添加应用 {1}
 * ```
 *
 * 搜索栏展开时占一行，排序按钮在搜索栏右侧。
 */
class ToolboxPage(private val host: AppCompatActivity) : FrameLayout(host) {

    companion object {
        private const val PREF = "toolbox_prefs"
        private const val KEY_VIEW = "view_mode"      // grid / list
        private const val KEY_SORT = "sort_field"     // name / installed / recent
        private const val MODE_GRID = "grid"
        private const val MODE_LIST = "list"
    }

    private val db = ToolboxDb(host)
    private val prefs = host.getSharedPreferences(PREF, Context.MODE_PRIVATE)
    /** 宿主能力（见 [ToolboxHost]，由 MainActivity 实现）。 */
    private val api: ToolboxHost = host as ToolboxHost

    /**
     * 应用运行器。它是本页的**全屏覆盖层**（本页是 FrameLayout）：
     * 盖住列表，但盖不到宿主的底部栏 —— 正好符合「运行态隐藏顶栏、保留底栏」。
     */
    private val runner: ToolboxRunner by lazy {
        ToolboxRunner(host) {
            // 退出应用：恢复宿主顶栏，并把列表刷新一遍（最近使用时间变了）
            api.setHostTopBarVisible(true)
            refresh()
        }
    }

    /** 全部应用（未过滤）。 */
    private var allApps: List<ToolboxApp> = emptyList()
    private var viewMode: String = prefs.getString(KEY_VIEW, MODE_GRID) ?: MODE_GRID
    private var sortField: String = prefs.getString(KEY_SORT, "name") ?: "name"
    private var query: String = ""

    // ---------------- 视图 ----------------

    private lateinit var titleText: TextView
    private lateinit var countText: TextView

    private val contentColumn = LinearLayout(host).apply {
        orientation = LinearLayout.VERTICAL
    }

    private val scroll = ScrollView(host).apply {
        isFillViewport = true
        overScrollMode = View.OVER_SCROLL_NEVER
        scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
        addView(
            contentColumn,
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private val btnSearch = ImageView(host).apply {
        setImageResource(R.drawable.ic_ph_search)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setColorFilter(onSurfaceVariant())
        background = circleSurface()
        foreground = selectableBorderless()
        setPadding(dp(10), dp(10), dp(10), dp(10))
        contentDescription = "搜索"
    }

    private val btnViewToggle = ImageView(host).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        setColorFilter(onSurfaceVariant())
        background = circleSurface()
        foreground = selectableBorderless()
        setPadding(dp(10), dp(10), dp(10), dp(10))
        contentDescription = "切换视图"
    }

    private val searchInput = EditText(host).apply {
        hint = "搜索应用名或描述"
        setHintTextColor(onSurfaceVariant())
        setTextColor(onSurface())
        textSize = 14f
        maxLines = 1
        background = roundedSurface(10)
        setPadding(dp(14), dp(10), dp(14), dp(10))
    }

    private val btnSort = TextView(host).apply {
        text = "排序"
        textSize = 13f
        setTextColor(AppBackground.accent)
        gravity = Gravity.CENTER
        background = roundedSurface(10)
        setPadding(dp(14), dp(10), dp(14), dp(10))
    }

    private val searchRow = LinearLayout(host).apply {
        orientation = LinearLayout.HORIZONTAL
        visibility = View.GONE
        setPadding(dp(16), 0, dp(16), dp(8))
        addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(
            btnSort,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
        )
    }

    private val btnAdd = ImageView(host).apply {
        setImageResource(R.drawable.ic_ph_add)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setColorFilter(0xFF10131A.toInt())
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(AppBackground.accent)
        }
        // FAB 之前没有触摸反馈，按下去「像没反应」。加无边界水波纹。
        foreground = selectableBorderless()
        elevation = dp(6).toFloat()
        contentDescription = "添加应用"
    }

    init {
        setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))

        // ---- 内容区顶部：左标题+数量，右 [搜索] [视图切换] ----
        // 之前只有右上角两个裸图标按钮，页面没有标题、也没有数量反馈，
        // 整页看起来「没头」。加一行 M3 风格的大标题，信息层级才立得住。
        titleText = TextView(host).apply {
            text = "工具箱"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(onSurface())
        }
        countText = TextView(host).apply {
            textSize = 12.5f
            setTextColor(onSurfaceVariant())
        }
        val titleColumn = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleText)
            addView(countText, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) })
        }
        val topRow = LinearLayout(host).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(16), dp(6))
            addView(titleColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(btnSearch, LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(
                btnViewToggle,
                LinearLayout.LayoutParams(dp(40), dp(40)).apply { leftMargin = dp(8) }
            )
        }

        val column = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            addView(topRow, LinearLayout.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(searchRow, LinearLayout.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(
                scroll,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            )
        }
        addView(column, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        // ---- 内容区右下角：添加应用 FAB ----
        addView(
            btnAdd,
            LayoutParams(dp(56), dp(56)).apply {
                gravity = Gravity.END or Gravity.BOTTOM
                rightMargin = dp(20)
                bottomMargin = dp(20)
            }
        )

        // 运行器覆盖层最后加 → 画在最上层（盖住列表，但盖不到宿主底栏）
        addView(runner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        btnSearch.setOnClickListener { toggleSearch() }
        btnViewToggle.setOnClickListener { switchViewMode() }
        btnAdd.setOnClickListener { pickPtim() }
        // 长按 FAB = 工具箱自己的菜单。这样内容区仍然只有「右上两个浮动按钮 + 右下 FAB」，
        // 不破坏 news.md §3 的布局约定，又能有「查看日志」入口（news.md §12 要求有）。
        btnAdd.setOnLongClickListener { showToolsMenu(); true }
        btnSort.setOnClickListener { showSortDialog() }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty().trim()
                render()
            }
        })

        refreshViewToggleIcon()
        refresh()
    }

    // ==================================================================
    // 刷新 / 渲染
    // ==================================================================

    /** 重新读库并渲染。页面每次显示、导入/卸载/禁用后都要调。 */
    fun refresh() {
        allApps = runCatching { db.listApps() }.getOrDefault(emptyList())
        render()
    }

    /** 切到工具箱 tab 时调。 */
    fun onPageShown() {
        runner.onPageShown()
        // 顶栏显隐 = 「本页可见 且 正在跑应用」时才隐藏。
        // 这样从别的 tab 切回来也能自动恢复正确状态，不依赖上次留下的标记。
        api.setHostTopBarVisible(!runner.isRunning())
        if (!runner.isRunning()) refresh()
    }

    /** 切走时调（未列入 keepRun 的能力会被停掉）。 */
    fun onPageHidden() {
        runner.onPageHidden()
        // 离开工具箱，别的页面要用顶栏，必须还回去
        api.setHostTopBarVisible(true)
    }

    /** 系统返回键。@return true = 这次返回被消费掉了（运行中的应用后退了一步）。 */
    fun handleBack(): Boolean = runner.handleBack()

    /** Activity 销毁时调，释放 WebView。 */
    fun destroy() {
        runner.destroy()
    }

    private fun render() {
        contentColumn.removeAllViews()

        val shown = visibleApps()
        // 标题下的数量行：全部/过滤后的个数一眼可见（原来这页没有任何数量反馈）
        countText.text = when {
            query.isNotEmpty() -> "匹配 ${shown.size} 个应用"
            else -> "${shown.size} 个应用"
        }
        if (shown.isEmpty()) {
            contentColumn.addView(emptyView())
            return
        }
        if (viewMode == MODE_GRID) renderGrid(shown) else renderList(shown)
    }

    private fun visibleApps(): List<ToolboxApp> {
        val filtered = if (query.isEmpty()) allApps else allApps.filter {
            it.name.contains(query, ignoreCase = true) ||
                it.description.contains(query, ignoreCase = true)
        }
        return when (sortField) {
            "installed" -> filtered.sortedByDescending { it.installedAt }
            "recent" -> filtered.sortedByDescending { it.lastUsedAt }
            else -> filtered.sortedBy { it.name.lowercase(Locale.getDefault()) }
        }
    }

    private fun emptyView(): View = TextView(host).apply {
        text = if (query.isEmpty()) {
            "还没有应用\n点右下角 + 导入 .ptim"
        } else {
            "没有匹配「$query」的应用"
        }
        gravity = Gravity.CENTER
        setTextColor(onSurfaceVariant())
        textSize = 14f
        setPadding(dp(32), dp(72), dp(32), dp(32))
    }

    /** 大图标视图：中间图标、下面名称、不显示描述（news.md §3）。 */
    private fun renderGrid(apps: List<ToolboxApp>) {
        val grid = GridLayout(host).apply {
            columnCount = 3
            setPadding(dp(12), dp(6), dp(12), dp(80))
        }
        apps.forEach { app ->
            // 每格一张圆角卡片：之前是裸单元格（无底色无反馈），看着「糊成一片」。
            // 卡片底 = surfaceContainerHigh，水波纹盖在卡片上，按下去有明确响应。
            val cell = LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isLongClickable = true
                background = roundedSurface(16)
                foreground = selectableBorderless()
                setPadding(dp(8), dp(18), dp(8), dp(16))
                if (!app.enabled) alpha = 0.38f
                addView(
                    iconView(app, dp(52)),
                    LinearLayout.LayoutParams(dp(52), dp(52))
                )
                addView(TextView(host).apply {
                    text = app.name
                    textSize = 12.5f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    setTextColor(onSurface())
                    setPadding(0, dp(10), 0, 0)
                })
            }
            cell.setOnClickListener { if (app.enabled) openApp(app) else toastDisabled() }
            cell.setOnLongClickListener { showAppMenu(app); true }
            grid.addView(
                cell,
                GridLayout.LayoutParams().apply {
                    width = 0
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
            )
        }
        contentColumn.addView(grid)
    }

    /** 列表视图：左图标、右上名称、右下描述（news.md §3）。 */
    private fun renderList(apps: List<ToolboxApp>) {
        val column = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(80))
        }
        apps.forEach { app ->
            val row = LinearLayout(host).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isLongClickable = true
                background = roundedSurface(14)
                foreground = selectableBorderless()
                setPadding(dp(14), dp(13), dp(14), dp(13))
                if (!app.enabled) alpha = 0.38f
                addView(iconView(app, dp(44)), LinearLayout.LayoutParams(dp(44), dp(44)))
                val texts = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), 0, 0, 0)
                    addView(TextView(host).apply {
                        text = app.name
                        textSize = 15f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setTextColor(onSurface())
                        setTypeface(typeface, Typeface.BOLD)
                    })
                    addView(TextView(host).apply {
                        text = app.description.ifBlank { "（无描述）" }
                        textSize = 12f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setTextColor(onSurfaceVariant())
                        setPadding(0, dp(3), 0, 0)
                    })
                }
                addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            row.setOnClickListener { if (app.enabled) openApp(app) else toastDisabled() }
            row.setOnLongClickListener { showAppMenu(app); true }
            column.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            )
        }
        contentColumn.addView(column)
    }

    private fun iconView(app: ToolboxApp, size: Int): ImageView = ImageView(host).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        val f = File(app.iconPath)
        if (app.iconPath.isNotBlank() && f.isFile) {
            runCatching { setImageURI(Uri.fromFile(f)) }
                .onFailure { setImageResource(R.drawable.ic_ph_app_placeholder); setColorFilter(onSurfaceVariant()) }
        } else {
            // 图标缺省 → 占位图（news.md §3）
            setImageResource(R.drawable.ic_ph_app_placeholder)
            setColorFilter(onSurfaceVariant())
        }
        background = roundedSurface(12)
        setPadding(dp(6), dp(6), dp(6), dp(6))
        layoutParams = LinearLayout.LayoutParams(size, size)
    }

    // ==================================================================
    // 搜索 / 视图切换 / 排序
    // ==================================================================

    private fun toggleSearch() {
        val opening = searchRow.visibility != View.VISIBLE
        searchRow.visibility = if (opening) View.VISIBLE else View.GONE
        btnSearch.setColorFilter(if (opening) AppBackground.accent else onSurfaceVariant())
        if (opening) {
            searchInput.requestFocus()
            api.showSoftKeyboard(searchInput)
        } else {
            searchInput.setText("")
            api.hideSoftKeyboard(searchInput)
        }
    }

    /** 大图标视图显示 `☰`（点击切列表），列表视图显示 `▦`（点击切大图标）。 */
    private fun switchViewMode() {
        viewMode = if (viewMode == MODE_GRID) MODE_LIST else MODE_GRID
        prefs.edit().putString(KEY_VIEW, viewMode).apply()
        refreshViewToggleIcon()
        render()
        // 渐显动画（news.md §3：点击立刻切换，带渐显动画）
        contentColumn.alpha = 0f
        contentColumn.animate().alpha(1f).setDuration(180L).start()
    }

    private fun refreshViewToggleIcon() {
        // 当前是大图标视图 → 显示"列表"符号，提示点了会切到列表；反之亦然
        btnViewToggle.setImageResource(
            if (viewMode == MODE_GRID) R.drawable.ic_ph_view_list else R.drawable.ic_ph_view_grid
        )
    }

    private fun showSortDialog() {
        val fields = arrayOf("名称", "安装时间", "最近使用")
        val keys = arrayOf("name", "installed", "recent")
        val checked = keys.indexOf(sortField).coerceAtLeast(0)
        AlertDialog.Builder(host)
            .setTitle("排序")
            .setSingleChoiceItems(fields, checked) { dialog, which ->
                sortField = keys[which]
                prefs.edit().putString(KEY_SORT, sortField).apply()
                render()
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ==================================================================
    // 工具箱自己的菜单（长按右下 FAB）
    // ==================================================================

    private fun showToolsMenu() {
        val items = arrayOf("查看日志", "关于工具箱")
        AlertDialog.Builder(host)
            .setTitle("工具箱")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showLogDialog()
                    1 -> showAboutDialog()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 查看错误日志（news.md §12：只查看，不导出不上传）。 */
    private fun showLogDialog() {
        val text = runCatching { ToolboxLog.readAll(host) }.getOrDefault("（读取日志失败）")
        val tv = TextView(host).apply {
            this.text = text
            textSize = 11.5f
            setTextColor(onSurfaceVariant())
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val sv = ScrollView(host).apply {
            addView(
                tv,
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val container = FrameLayout(host).apply {
            addView(
                sv,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(420)
                )
            )
        }
        AlertDialog.Builder(host)
            .setTitle("日志（${toolboxLogDir(host).absolutePath}）")
            .setView(container)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun showAboutDialog() {
        val msg = buildString {
            append("PhoneHub 工具箱\n\n")
            append("宿主版本：").append(TOOLBOX_HOST_VERSION).append('\n')
            append("应用安装目录：\n").append(toolboxAppsRoot(host).absolutePath).append("\n\n")
            append("应用数据目录：\n").append(ctxFilesDir("appdata")).append("\n\n")
            append("日志目录：\n").append(toolboxLogDir(host).absolutePath).append("\n\n")
            append("导入格式：.ptim（ZIP 改后缀，根目录放 manifest.json）")
        }
        AlertDialog.Builder(host)
            .setTitle("关于工具箱")
            .setMessage(msg)
            .setPositiveButton("确定", null)
            .show()
    }

    private fun ctxFilesDir(sub: String): String =
        File(host.getExternalFilesDir(null), sub).absolutePath

    // ==================================================================
    // 长按菜单：禁用 / 详情 / 卸载 / 设置（news.md §3、§10 + 用户 2026-10-10 追加「设置」）
    // ==================================================================

    private fun showAppMenu(app: ToolboxApp) {
        val items = arrayOf(
            if (app.enabled) "禁用" else "启用",
            "详情",
            "设置",
            "卸载"
        )
        AlertDialog.Builder(host)
            .setTitle(app.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> toggleEnabled(app)
                    1 -> showDetail(app)
                    2 -> openSettings(app)
                    3 -> confirmUninstall(app)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toggleEnabled(app: ToolboxApp) {
        db.setEnabled(app.id, !app.enabled)
        refresh()
    }

    /** 详情：展示 manifest 元信息（news.md §10）。 */
    private fun showDetail(app: ToolboxApp) {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val text = buildString {
            append("名称：").append(app.name).append('\n')
            append("ID：").append(app.id).append('\n')
            append("版本：").append(app.version).append('\n')
            append("作者：").append(app.author).append('\n')
            append("描述：").append(app.description.ifBlank { "（无）" }).append('\n')
            append("入口：").append(app.entry).append('\n')
            append("设置页：").append(app.settings.ifBlank { "（无）" }).append('\n')
            append("能力：").append(
                if (app.capabilities.isEmpty()) "（无）" else app.capabilities.joinToString("、")
            ).append('\n')
            append("安装于：").append(fmt.format(Date(app.installedAt))).append('\n')
            append("最近使用：").append(
                if (app.lastUsedAt <= 0L) "（未使用过）" else fmt.format(Date(app.lastUsedAt))
            ).append('\n')
            append("状态：").append(if (app.enabled) "已启用" else "已禁用").append('\n')
            append("目录：").append(app.installPath)
        }
        AlertDialog.Builder(host)
            .setTitle("应用详情")
            .setMessage(text)
            .setPositiveButton("确定", null)
            .show()
    }

    /** 打开应用**自己的**设置页（manifest 的可选 `settings` 字段）。 */
    private fun openSettings(app: ToolboxApp) {
        val f = app.settingsFile()
        if (f == null || !f.isFile) {
            Toast.makeText(host, "该应用没有设置页", Toast.LENGTH_SHORT).show()
            return
        }
        openApp(app, entryOverride = app.settings)
    }

    private fun confirmUninstall(app: ToolboxApp) {
        AlertDialog.Builder(host)
            .setTitle("卸载 ${app.name}")
            .setMessage("会删除应用文件、该应用的数据和设置，不可恢复。")
            .setNegativeButton("取消", null)
            .setPositiveButton("卸载") { _, _ ->
                ToolboxInstaller.uninstall(host, app.id)
                refresh()
                Toast.makeText(host, "已卸载 ${app.name}", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun toastDisabled() {
        Toast.makeText(host, "该应用已被禁用，长按可重新启用", Toast.LENGTH_SHORT).show()
    }

    // ==================================================================
    // 打开应用 / 导入 .ptim
    // ==================================================================

    private fun openApp(app: ToolboxApp, entryOverride: String? = null) {
        val target = entryOverride ?: app.entry
        val file = File(app.installPath, target)
        if (!file.isFile) {
            AlertDialog.Builder(host)
                .setTitle("打不开")
                .setMessage("入口文件不存在：$target")
                .setPositiveButton("确定", null)
                .show()
            return
        }
        db.touchLastUsed(app.id)
        // 运行态：隐藏宿主顶部栏、保留底部栏（用户指定）
        api.setHostTopBarVisible(false)
        runner.open(app, target)
    }

    private fun pickPtim() {
        api.pickToolboxPtim { uri -> importPtim(uri) }
    }

    private fun importPtim(uri: Uri) {
        // 解压是 IO，放后台线程；进度回调切回主线程刷进度条
        val progress = android.app.ProgressDialog(host).apply {
            setTitle("正在导入")
            setMessage("校验 manifest.json …")
            setProgressStyle(android.app.ProgressDialog.STYLE_HORIZONTAL)
            isIndeterminate = true
            setCancelable(false)
            show()
        }
        Thread {
            try {
                val validation = ToolboxInstaller.readAndValidate(host, uri)
                host.runOnUiThread {
                    progress.isIndeterminate = false
                    progress.max = validation.entryCount.coerceAtLeast(1)
                    progress.setMessage("正在解压 ${validation.manifest.name} …")
                }
                val app = ToolboxInstaller.extract(host, uri, validation) { done, _ ->
                    host.runOnUiThread { progress.progress = done }
                }
                db.upsert(app)
                host.runOnUiThread {
                    progress.dismiss()
                    refresh()
                    Toast.makeText(host, "已安装 ${app.name} ${app.version}", Toast.LENGTH_SHORT).show()
                }
            } catch (e: ToolboxInstaller.InstallError) {
                ToolboxLog.write(host, "install", "导入失败：${e.message}")
                host.runOnUiThread {
                    progress.dismiss()
                    AlertDialog.Builder(host)
                        .setTitle("导入失败")
                        .setMessage(e.message)
                        .setPositiveButton("确定", null)
                        .show()
                }
            } catch (e: Exception) {
                ToolboxLog.write(host, "install", "导入异常", e)
                host.runOnUiThread {
                    progress.dismiss()
                    // 找不到匹配的问题描述时，弹原始报错（news.md §13）
                    AlertDialog.Builder(host)
                        .setTitle("导入失败")
                        .setMessage(e.message ?: e.toString())
                        .setPositiveButton("确定", null)
                        .show()
                }
            }
        }.start()
    }

    // ==================================================================
    // 小工具
    // ==================================================================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun resolveAttrColor(attr: Int): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(attr, tv, true)) {
            if (tv.resourceId != 0) androidx.core.content.ContextCompat.getColor(context, tv.resourceId)
            else tv.data
        } else 0xFFFFFFFF.toInt()
    }

    private fun onSurface(): Int = resolveAttrColor(android.R.attr.textColorPrimary)

    private fun onSurfaceVariant(): Int =
        resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant)

    private fun roundedSurface(radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
    }

    /** 圆形底（搜索/视图切换按钮用）：与 roundedSurface 同色，圆角 = 半径。 */
    private fun circleSurface(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
    }

    /** 系统的无边界水波纹（`?attr/selectableItemBackgroundBorderless`），给浮动按钮做触摸反馈。 */
    private fun selectableBorderless(): android.graphics.drawable.Drawable? {
        val tv = TypedValue()
        val ok = context.theme.resolveAttribute(
            android.R.attr.selectableItemBackgroundBorderless, tv, true
        )
        return if (ok && tv.resourceId != 0) {
            androidx.core.content.ContextCompat.getDrawable(context, tv.resourceId)
        } else null
    }
}
