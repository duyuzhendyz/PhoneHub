package com.phonehub

import com.phonehub.core.model.ChannelType
import com.phonehub.core.model.ConnectionState



import com.phonehub.MainActivity.UrlHistoryItem
import com.phonehub.MainActivity.PageDrag
import com.phonehub.core.model.FuncInfo
import com.phonehub.MainActivity.RevealSnapshot
import com.phonehub.MainActivity.SlideSnapshot
import com.phonehub.MainActivity.FileHistoryItem
import com.phonehub.MainActivity.BrushOp
import com.phonehub.core.model.ArrowOp
import com.phonehub.MainActivity.RectOp
import com.phonehub.core.model.TextOp
import com.phonehub.core.model.MosaicOp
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

    internal fun MainActivity.setupTabs() {
        // Tab 栏已移除，导航改为首页功能网格 + 返回键回首页
    }

    internal fun MainActivity.switchTab(index: Int, forward: Boolean = true, anchor: View? = null, slide: Boolean = false) {
        val self: MainActivity = this
        if (currentTab == index && pageContainer.childCount > 0) return

        // 用户拖到一半点了底栏 / 按了返回：先把正在跟手的那页摘掉归位，
        // 否则临时页会留在容器里盖住转场后的画面。
        abortPageDrag()

        // 只有**底部栏切换**用平移（调用方显式传 slide = true，这也是之前明确要求的）；
        // 其余一律圆形揭示。原来还按「目标页是不是首页」分流，导致一开一关两种动画对不上。
        val useSlide = slide
        // 先把目标页拿到手（getPageView 不依赖容器）：下面的打断逻辑要用它判断
        // 「别误伤马上要复用的那一页」。
        val newView = getPageView(index)

        // ===== 打断上一次没播完的转场 =====
        // 必须在取 oldView **之前**调用：它会摘掉「正在揭示的那一层」，
        // 并返回该层此刻的揭示半径 —— 新页面就以这个半径、同一个圆心接着扩散。
        // 返回 null 表示上一次转场已经播完，没有可接管的进度。
        val resumeRadius = interruptOngoingTransition(keepInterrupted = useSlide, target = newView)

        val oldView = topPage()
        val fromTab = currentTab
        // 离开旧页面时清理后台资源
        if (currentTab != index) {
            cleanupPageResources(currentTab)
        }
        currentTab = index

        // newView 可能已经躺在容器里了（打断后要回到刚离开的那一页），先摘下来，
        // 否则下面的 addView 会抛「The specified child already has a parent」。
        if (newView.parent === pageContainer) pageContainer.removeView(newView)

        // 进入投屏页时检测无障碍服务是否开启
        if (index == 8 && PhoneHubAccessibilityService.instance == null) {
            android.os.Handler(mainLooper).postDelayed({
                Toast.makeText(self, "无障碍服务未开启，无法操控手机。请在设置→无障碍中开启 PhoneHub", Toast.LENGTH_LONG).show()
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {}
            }, 500)
        }

        
        

        // 上一次未播完的动画已在上面 interruptOngoingTransition() 里被接管掉了。
        // ⚠️ 这里**不能**再 cancel：cancel 会立刻摘掉圆形裁切、让页面「啪」地全显，
        //    那一下正是打断动画要消除的跳变。

        // 需求：「关闭动画是反向的开启动画」。
        // 圆形揭示：开启时半径 0 → 对角线（圆心 = 被点的那颗按钮），
        // 关闭时半径对角线 → 0、收回**同一个圆心**，即开启动画的倒放。
        // （useSlide 已在上面定好：只有底部栏切换用平移。）

        if (useSlide) {
            val slideMs = SLIDE_MS
            if (oldView != null && oldView !== newView) {
                // 方向规则：目标页在当前位置**左边**（index < fromTab，如设置→主页）→ 新页面
                // 从左往右推进；目标页在**右边**（如主页→设置）→ 新页面从右往左推进。
                //
                // 原来是「移旧页」而不是「移新页」：移动方向反了，而且 movingRight
                // 分支漏掉了 newView.translationX 的初始值 —— 新页面从 0 位移到 0，
                // 实际什么都没动，看着就是「动画完全不对」。
                val width = pageContainer.width.coerceAtLeast(1).toFloat()
                // 方向规则：目标页在链条上位于当前页**左侧** → 新页从左往右推入；
                // 位于**右侧** → 新页从右往左推入。
                //
                // ⚠️ 必须按**视觉链条**判断，不能比 tab 序号大小。
                // tab 序号不是单调的（主页 0 / 工具箱 18 / 设置 16），
                // 用 `index < fromTab` 会把「工具箱(18) → 设置(16)」误判成「目标在左」，
                // 于是设置页从左推进来 —— 和底栏「工具 → 设置」的右向语义正好相反。
                // 与跟手滑动共用 swipeChain / chainPos，两条路径方向必定一致。
                val fromLeft = isTargetLeftOf(fromTab, index)
                val startX = if (fromLeft) -width else width

                // ⚠️ 不再 removeAllViews()：底下那些层要留着 —— 打断时被摘掉的是
                //    「正在动的那一层」，更早的层得继续垫在下面，否则滑出去的地方会
                //    露出空背景。（每一层的移除由它自己那次转场的收尾负责。）
                //    顺序仍然成立：newView 后加 → 画在 oldView 上面。
                pageContainer.addView(newView)

                // 生硬感的来源：旧页面**完全静止**、只是被动地被新页面盖住，看着像两张图硬切。
                // 改成 iOS/M3 的联动推挤 —— 旧页面朝新页面来的反方向滑出一小段并轻微淡出，
                // 新页面走在它上面。两者同向运动，读起来才是一个连贯的「推进」动作。
                val oldEndX = if (fromLeft) width * 0.30f else -width * 0.30f
                newView.translationX = startX
                // ⚠️ alpha 也要复位：打断后 newView 可能是**被复用**的页面，
                //    它上一条动画（作为「滑出页」）已经把 alpha 压到 0.72 附近了，
                //    不复位就会半透明地滑进来。
                newView.alpha = 1f
                oldView.alpha = 1f
                // 记下正在动的两页：下一次切换打断时要把它们**快速走完**（见 interruptOngoingTransition）。
                activeSlide = SlideSnapshot(oldView, newView, oldEndX)
                newView.doOnPreDraw {
                    staggerChildrenIn(newView, animMs(40L))
                    // M3 emphasized 曲线：起步快、尾巴长，比纯减速更有「惯性」
                    val curve = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
                    newView.animate()
                        .translationX(0f)
                        .setDuration(slideMs)
                        .setInterpolator(curve)
                        .withEndAction {
                            activeSlide = null
                            if (oldView.parent != null && oldView !== newView) {
                                pageContainer.removeView(oldView)
                            }
                            newView.translationX = 0f
                            oldView.translationX = 0f
                            oldView.alpha = 1f
                        }
                        .start()
                    // 旧页面稍快一点收尾（0.85×时长），新页面还在滑、它已经让位，层次更清楚
                    // ⚠️ alpha 保持 1f，**不要淡出**：旧页半透明会把压在它下面的
                    //    缓存页透出来（用户报过「渐隐时背景出现一个网页」）。
                    //    让位感靠位移表达就够了。
                    oldView.animate()
                        .translationX(oldEndX)
                        .alpha(1f)
                        .setDuration((slideMs * 0.85f).toLong())
                        .setInterpolator(curve)
                        .start()
                }
            } else {
                showNewPageWithStagger(newView)
            }
        } else {
            // 圆形揭示：半径 0 ↔ 画面对角线。
            // 半径取「圆心到四个角的最远距离」，保证任何一个角的按钮点开都能铺满整屏
            // （原来一律用画面对角线，圆心靠边时会出现铺不满的空白）。
            val maxRadius = kotlin.math.hypot(
                pageContainer.width.toDouble(), pageContainer.height.toDouble()
            ).toFloat().coerceAtLeast(1f)

            if (forward) {
                if (oldView != null && oldView !== newView) {
                    // 圆心：接管（打断）时**沿用上一次的圆心**，圈才接得上；
                    // 全新开启时才用被点按钮的位置。顺便记下它，关闭时要沿原路收回。
                    if (resumeRadius == null) lastRevealCenter = screenCenterOf(newView, anchor)
                    pageContainer.addView(newView)
                    // doOnPreDraw 可能被触发**多次**：下面 addRevealScrim() 会往 newView 里 addView，
                    // 又一次 requestLayout，这个 lambda 就再跑一遍 —— 整套入场序列被重复启动：
                    //   · 多个 scrim 叠加，颜色越来越深
                    //   · staggerChildrenIn 把已淡入一半的项重新置 0
                    //   · 两次 circularReveal 互相 cancel
                    // 表现就是「有概率渐显直接消失、卡一会再突然出现」。
                    // 用一次性标志保证整套序列只跑一次。
                    val revealStarted = booleanArrayOf(false)
                    // doOnPreDraw：在首次绘制之前就把圆形裁切装上，避免先完整显示一帧再出现裁切
                    newView.doOnPreDraw {
                        if (newView.parent == null || revealStarted[0]) return@doOnPreDraw
                        revealStarted[0] = true
                        // 顺序很重要：先在首帧前把「菜单项」置零，再开揭示。
                        // 揭示的覆盖率过 85% 后，这些项按每项 4 帧交错淡入。
                        staggerChildrenIn(newView, STAGGER_START_MS)
                        // 层次感：在**背景层**铺一层比当前背景略深的底色。
                        // 淡出时机见下（与组件淡入重叠，避免出现纯黑空档）。
                        val scrim = addRevealScrim(newView)
                        // 起始半径：被打断过就从当时那个半径接着长，否则从圆心 0 开始。
                        revealCircle(newView, localCenterOf(newView, lastRevealCenter), resumeRadius ?: 0f, maxRadius) {}
                        // ⚠️ scrim 淡出的时机：原来等 staggerTotal（整页组件全部淡入完）
                        // 才开始淡出，而淡出本身还要 220ms —— 中间那段就是「扩散动画结束后
                        // 整页纯黑 0.几秒」。现在提前到揭示动画播到一半就开始淡出，
                        // 与后面组件的淡入**重叠**进行，全程都不会出现纯黑帧。
                        newView.postDelayed({
                            fadeOutRevealScrim(scrim)
                        }, (REVEAL_MS * 40 / 100).coerceAtLeast(80L))
                        newView.postDelayed({
                            if (oldView.parent != null && oldView !== newView) pageContainer.removeView(oldView)
                        }, REVEAL_MS + 40L)
                    }
                } else {
                    showNewPageWithStagger(newView)
                }
            } else {
                if (oldView != null && oldView !== newView) {
                    // 反向揭示：新页面先垫在下面，旧页面的圆从对角线收回圆心 → 露出新页面。
                    // 圆心优先用上次开启时记下的那个（= 原路），拿不到才退回菜单按钮。
                    val back = lastRevealCenter ?: screenCenterOf(oldView, anchor)
                    // ⚠️ 不再 removeAllViews()：newView 通常已经躺在容器最底层（上一次的页），
                    //    把它挪回最底即可；只有它已被清理过才补加。oldView 本来就在最上层，不用重加。
                    if (newView.parent === pageContainer) pageContainer.removeView(newView)
                    pageContainer.addView(newView, 0)
                    oldView.doOnPreDraw {
                        if (oldView.parent != null) {
                            // 返回时露出的新页面（通常是首页）同样逐项渐显。
                            staggerChildrenIn(newView, animMs(40L))
                            // 关闭同样是「反向的开启动画」：先铺同款深色底，
                            // 圆收回圆心的同时把深色底一起淡出，进出观感对称。
                            val scrim = addRevealScrim(oldView)
                            // 起始半径：被打断过就从当时那个半径继续收，否则从满屏开始。
                            revealCircle(oldView, localCenterOf(oldView, back), resumeRadius ?: maxRadius, 0f) {
                                fadeOutRevealScrim(scrim)
                                if (oldView.parent != null) pageContainer.removeView(oldView)
                            }
                        }
                    }
                } else {
                    showNewPageWithStagger(newView)
                }
            }
        }

        // 底栏焦点同步：切到哪个 tab，底栏高亮就跟到对应项。
        // 之前只在 buildBottomBar() 时选一次，所以从首页网格/抽屉进入别的页面后，
        // 底栏仍高亮第 0 项 —— 这就是「底部栏默认焦点错误」。
        syncBottomSelectionToTab(index)

        // 工具箱页面前后台通知：运行中的应用需要 onPause/onResume（未列入 keepRun 的能力会停）
        if (fromTab == 18 && index != 18) toolboxPage?.onPageHidden()
        if (index == 18) toolboxPage?.onPageShown()

        // 投屏页(8) 每次成为前台都要**重新拉起**「电脑→手机」推流。
        //
        // ⚠️ 为什么不能只在 getMirrorView() 里发 pc_stream_start：
        //    那个函数只在页面**第一次构造**时跑；而离开投屏页时
        //    cleanupPageResources(8) 会发 pc_stream_stop 把电脑端推流停掉。
        //    页面是缓存的（pageCache[8]），再进来不会重新构造 →
        //    推流永远不重启，画面一直卡在「未收到电脑画面」（实测 /api/frame 持续 204）。
        if (index == 8) {
            ensurePcStreamRunning()
            // 2026-10-25 审核修（P1-B）：投屏页是被**缓存**的（pageCache[8] 只是 removeView，
            //   回来看还是老 View）。期间如果电脑端发起过投屏 / 服务自动停 / 电脑改了模式，
            //   按钮和下拉都还是过期状态 → 点"原始投屏"实际会把正在跑的投屏停掉。
            try { syncMirrorUiFromPrefs() } catch (_: Exception) {}
        }

        // 左右滑动在「首页(0) ↔ 工具箱(18) ↔ 设置(16)」这条链上开启；
        // 其它页面（滚动列表、投屏画面等）必须关掉，否则会把正常垂直滚动/拖拽当成翻页。
        (pageContainer as? SwipeFrameLayout)?.swipeEnabled =
            (index == 0 || index == 16 || index == 18)
    }

    /** 三页链上某 tab 的视觉位置；不在链上返回 -1。 */
    internal fun MainActivity.chainPos(tab: Int): Int = swipeChain.indexOf(tab)

    /**
     * 目标页是否位于当前页的**视觉左侧**（决定平移动画里新页从哪一侧推入）。
     *
     * 底栏点击（[switchTab]）与跟手滑动（[beginPageDrag]）共用这一条判断，
     * 保证两条路径方向永远一致。
     *
     * 不在链上的页面（投屏、文件管理等非底栏页）退回按序号比较：
     * 它们没有固定的视觉位置，序号大小是当时唯一能拿到的线索。
     */
    internal fun MainActivity.isTargetLeftOf(fromTab: Int, target: Int): Boolean {
        val from = chainPos(fromTab)
        val to = chainPos(target)
        return if (from >= 0 && to >= 0) to < from else target < fromTab
    }

    /**
     * 三页链上「往右滑(dir>0)」和「往左滑(dir<0)」对应的目标页：
     *   主页(0) ← 工具箱(18) ← 设置(16)
     * 即 右滑 = 链上左邻，左滑 = 链上右邻；边界页再滑就不动（target == currentTab）。
     */
    internal fun MainActivity.swipeNeighbor(current: Int, dir: Int): Int {
        val pos = chainPos(current)
        if (pos < 0) return current
        val next = if (dir > 0) pos - 1 else pos + 1
        return if (next in swipeChain.indices) swipeChain[next] else current
    }

    /** 跟手开始：把目标页拉进容器、摆在手指前进方向的屏幕边上。 */
    internal fun MainActivity.beginPageDrag(dir: Int) {
        // ⚠️ 这里**不能**再用 SWIPE_DEBOUNCE_MS 拦手势。
        // 那个时间戳是给「底栏连点」防抖用的，滑动却拿它当门禁：刚切完一次页就得等
        // 460ms 才允许下一次跟手，用户从主页→工具箱后马上想划去设置就被吞掉，
        // 体感就是「必须等 2~3 秒，不然滑动无效」。
        // 跟手本身已有触摸判定（位移 + 方向），重复触发由 SwipeFrameLayout 的
        // dragNotified 保证一次手势只回调一次，不需要时间门禁。
        val target = swipeNeighbor(currentTab, dir)
        if (currentTab == target) return
        if (currentTab != 0 && currentTab != 16 && currentTab != 18) return
        val width = pageContainer.width.coerceAtLeast(1).toFloat()
        val newView = getPageView(target)
        // ⚠️ 先自己接管 activeSlide，**再**调 interruptOngoingTransition。
        //
        // 顺序很重要：那个函数内部会把 activeSlide 置空并给两页挂上「快速收尾」动画，
        // 但跟手是**手指直接接管**画面，不该再有别的动画在动那两页 ——
        // 两条动画同时改 translationX 会互相拉扯（表现就是画面抖/闪）。
        // 所以这里先把它摘掉、把上一轮的出场页收走，让跟手从干净状态开始。
        activeSlide?.let { st ->
            activeSlide = null
            st.inn.animate().cancel()
            st.out.animate().cancel()
            if (st.out !== newView && st.out.parent === pageContainer) {
                pageContainer.removeView(st.out)
            }
            st.out.translationX = 0f
            st.out.alpha = 1f
        }
        // 走到这里 activeSlide 已经是 null，这个调用只剩「处理圆形揭示层」的作用
        interruptOngoingTransition(keepInterrupted = true, target = newView)
        val oldView = topPage()
        if (oldView == null || oldView === newView) return
        oldView.animate().cancel()
        newView.animate().cancel()
        if (newView.parent === pageContainer) pageContainer.removeView(newView)
        // 目标在链上「视觉左边」还是「右边」决定它从哪一侧进：
        // 左滑(dir<0) 往右邻走 → fromLeft=false（从右进）；右滑(dir>0) 往左邻走 → fromLeft=true（从左进）。
        val fromLeft = chainPos(target) < chainPos(currentTab)
        pageContainer.addView(newView)
        newView.translationX = if (fromLeft) -width else width
        newView.alpha = 1f
        oldView.translationX = 0f
        oldView.alpha = 1f
        pageDrag = PageDrag(oldView, newView, fromLeft, width, currentTab, target)
    }

    /** 跟手进行中：新页贴着手指进，旧页同向让位（与 switchTab 的平移完全同参数）。 */
    internal fun MainActivity.updatePageDrag(dx: Float) {
        val s = pageDrag ?: return
        s.lastDx = dx
        val sign = if (s.fromLeft) 1f else -1f
        val progress = (sign * dx / s.width).coerceIn(0f, 1f)
        s.newView.translationX = (if (s.fromLeft) -s.width else s.width) * (1f - progress)
        // ⚠️ 旧页**不淡出**（alpha 恒为 1）。
        //    之前是 `1f - 0.28f * progress`：旧页半透明后，压在它下面的其它缓存页就透出来
        //    （用户看到「滑动时旧界面渐隐，渐隐时背景出现一个网页」）。
        //    推挤的手感靠位移就够了 —— 旧页朝反方向让位 30%，层次依然清楚，
        //    但没有半透明，底下压着什么都看不见。
        s.oldView.translationX = s.oldEndX * progress
        s.oldView.alpha = 1f
    }

    /** 抬手：过半程或朝切页方向甩得够快 → 走完剩下的动画；否则弹回原位。 */
    internal fun MainActivity.endPageDrag(dx: Float, velocityPxSec: Float) {
        val s = pageDrag ?: return
        pageDrag = null
        val sign = if (s.fromLeft) 1f else -1f
        val progress = (sign * dx / s.width).coerceIn(0f, 1f)
        // 位移过 30% 直接切（比之前 40% 更跟手）；没过但甩动速度够大（>600px/s）也切
        val commit = progress > 0.30f || (progress > 0.06f && velocityPxSec * sign > 600f)
        if (commit) {
            val slideMs = SLIDE_MS
            val remaining = (slideMs * (1f - progress)).toLong().coerceAtLeast(100L)
            val curve = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
            // 底栏高亮与 tab 状态立即跟上，不等动画播完
            val fromTab = s.fromTab
            currentTab = s.target
            if (fromTab != s.target) cleanupPageResources(fromTab)
            // 工具箱前后台通知（与 switchTab 一致）：离开/进入 18 页要 onPageHidden/onPageShown
            if (fromTab == 18 && s.target != 18) toolboxPage?.onPageHidden()
            if (s.target == 18) toolboxPage?.onPageShown()
            syncBottomSelectionToTab(s.target)
            activeSlide = SlideSnapshot(s.oldView, s.newView, s.oldEndX)
            s.newView.animate()
                .translationX(0f)
                .setDuration(remaining)
                .setInterpolator(curve)
                .withEndAction {
                    activeSlide = null
                    if (s.oldView.parent != null && s.oldView !== s.newView) {
                        pageContainer.removeView(s.oldView)
                    }
                    s.newView.translationX = 0f
                    s.oldView.translationX = 0f
                    s.oldView.alpha = 1f
                }
                .start()
            s.oldView.animate()
                .translationX(s.oldEndX)
                // 同样不淡出：半透明会把压在下面的缓存页（含推送页 WebView）透出来
                .alpha(1f)
                .setDuration(remaining)
                .setInterpolator(curve)
                .start()
        } else {
            springBackPageDrag(s)
        }
    }

    /** 手势被打断（多指 / 系统 CANCEL）：按当前停下的位置弹回。 */
    internal fun MainActivity.cancelPageDrag() {
        val s = pageDrag ?: return
        pageDrag = null
        springBackPageDrag(s)
    }

    internal fun MainActivity.springBackPageDrag(s: PageDrag) {
        val progress = ((if (s.fromLeft) 1f else -1f) * s.lastDx / s.width).coerceIn(0f, 1f)
        val remaining = (SLIDE_MS * progress).toLong().coerceAtLeast(100L)
        s.newView.animate()
            .translationX(if (s.fromLeft) -s.width else s.width)
            .setDuration(remaining)
            .withEndAction {
                // 弹回完成后把临时拉进来的那页摘掉，容器恢复原样
                if (s.newView.parent === pageContainer) pageContainer.removeView(s.newView)
                s.newView.translationX = 0f
            }
            .start()
        s.oldView.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(remaining)
            .start()
    }

    /**
     * switchTab 抢先把正在跟手的那一页打断掉（用户拖到一半点了底栏）：
     * 摘掉临时页、两页归位，后面的转场才能从干净状态开始。
     */
    internal fun MainActivity.abortPageDrag() {
        val s = pageDrag ?: return
        pageDrag = null
        s.newView.animate().cancel()
        s.oldView.animate().cancel()
        if (s.newView.parent === pageContainer) pageContainer.removeView(s.newView)
        s.newView.translationX = 0f
        s.newView.alpha = 1f
        s.oldView.translationX = 0f
        s.oldView.alpha = 1f
    }

    /** 让底栏高亮与当前 tab 保持一致；找不到对应项时（如剪贴板等非底栏功能）不动。 */
    internal fun MainActivity.syncBottomSelectionToTab(tabIndex: Int) {
        try {
            val idx = bottomBarFuncs.indexOfFirst { it.tabIndex == tabIndex }
            if (idx >= 0 && idx != bottomSelected) {
                selectBottomItem(idx)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 拉起「电脑→手机」画面推流（幂等：电脑端重复 start 会直接返回）。
     *
     * 进入投屏页时必须调用 —— 不管是首次构造、还是从别的页面切回来
     * （后者页面是缓存的，不会重新走 getMirrorView）。
     * 同时把按钮文案校准成「停止电脑投屏」，与真实状态一致。
     */
    internal fun MainActivity.ensurePcStreamRunning() {
        try {
            ConnectionManager.sendMediaCommand("pc_stream_start")
            ConnectionManager.startPcFramePolling(controlMode = true)
            mirrorPcStreamOn = true
            pageCache[8]?.findViewById<Button>(R.id.btnStopPcStream)?.text = "停止电脑投屏"
        } catch (_: Exception) {
        }
    }

    // syncBottomBarVisibilityToTab() 已删除（2026-10-12）：
    // 它的规则是「底栏只在 tab 0/16/18 显示」，但底栏是**所有页面共用的主导航**，
    // 只有全屏类模式（投屏全屏 / 键盘全屏）才隐藏它。按 tab 收口会把投屏页(8)、
    // 文件管理(11)、通知(10) 等页面的底栏一起藏掉 —— 用户报的
    // 「从全屏切换回来后底部栏消失了」就是这个函数干的。
    // 现在底栏可见性只有两个来源：① buildBottomBar() 初始设为 VISIBLE；
    // ② 全屏类模式进入时 GONE、退出时按**进入前的可见性快照**还原。

    internal fun MainActivity.cleanupPageResources(oldIndex: Int) {
        when (oldIndex) {
            8 -> { // 投屏页
                // 手机→电脑的投屏由 PhoneHubMirrorService 前台服务负责，离开页面不停它
                // （要停请点页面上的「停止投屏」）；这里只收掉「电脑→手机」那路。
                ConnectionManager.sendMediaCommand("pc_stream_stop")
                ConnectionManager.stopPcFramePolling()
                ConnectionManager.stopPcAudioPolling()
                // 退出全屏并清空画面
                if (isMirrorFullscreen) exitMirrorFullscreen()
                // 离开投屏页：把画面区收回 GONE。
                // 需求（用户 2026-10-11）：「投屏里的预览去掉，只留下全屏按钮」——
                // mirrorFrame 平时就不该显示，只有点全屏时才由 enterMirrorFullscreen 打开。
                // 所以这里必须设回 GONE，否则下次进页面又会出现一块预览区。
                mirrorImageView?.setImageBitmap(null)
                pageCache[8]?.findViewById<FrameLayout>(R.id.mirrorFrame)?.visibility = View.GONE
                pageCache[8]?.findViewById<TextView>(R.id.mirrorStatus)?.text = ""
            }
            9 -> { // 摄像头页
                ConnectionManager.sendAction("camera_stop", emptyMap())
            }
            10 -> { // 通知页
                // 停止通知刷新（不在通知页时不需要刷新）
            }
            11 -> { // 文件管理页
                // 按需加载，离开时无需特殊处理
            }
            // 17（电脑声音页）已并入「远程控制」页 —— 收听开关在 index 2，
            // WebView 常驻后台容器，离开远程控制页继续播放，这里无需处理
        }
    }

    internal fun MainActivity.getPageView(index: Int): View {
        pageCache[index]?.let { return it }
        val view = when (index) {
            0 -> getHomeView()
            1 -> getFilesView()
            2 -> getRemoteView()
            3 -> getFullKeyboardView()
            4 -> getClipboardView()
            // 5 剪贴板历史已合并到剪贴板页（index 4）
            5 -> getClipboardView()
            6 -> getLocationView()
            7 -> getScreenshotView()
            8 -> getMirrorView()
            9 -> getCameraView()
            10 -> getNotificationsView()
            11 -> getFileManagerView()
            12 -> {
                // APK安装已改为自动安装，不再显示此页面
                val v = LinearLayout(this)
                v.orientation = LinearLayout.VERTICAL
                v.setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
                v.setPadding(dp(32), dp(32), dp(32), dp(32))
                val tv = TextView(this)
                tv.text = "APK 安装已改为自动安装\n\n电脑端发送 APK 后，手机将自动安装"
                tv.setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
                tv.textSize = 14f
                v.addView(tv)
                v
            }
            13 -> getAppManagerView()
            14 -> getPowerView()
            15 -> getPushWebView()
            16 -> getSettingsView()
            18 -> getToolboxPage()
            // 17（电脑声音页）已并入「远程控制」页（index 2），不再单独存在；
            // 万一还有地方走到 17，回首页，不要再造一份远程控制页（否则会出现两个收听开关）
            else -> getHomeView()
        }
        pageCache[index] = view
        AppBackground.applyTo(view)
        return view
    }

    // ============================== 工具箱（底栏「工具」，tab 18）==============================

    /**
     * 转场时长。需求：主页进任意页面的圆形揭示要明显放慢（原来 480ms 一闪就完），
     * 关闭（反向揭示）同样放慢，让进出节奏对称、看得清层次。
     */
    /**
     * 动画速度倍率（设置页滑动条可调，存 SharedPreferences）。
     * 0.5x ~ 2.0x，1.0x 为默认；越小越快。所有转场/渐显/滑动时长都乘这个系数，
     * 所以改完**立即生效**，无需重启，也不需要重新进页面。
     */
    internal fun MainActivity.animScale(): Float = getSharedPreferences("phonehub_prefs", Context.MODE_PRIVATE)
        .getFloat(KEY_ANIM_SCALE, 1.0f)
        .coerceIn(MIN_ANIM_SCALE, MAX_ANIM_SCALE)

    /** 把基准时长按当前倍率换算成实际时长；留 60ms 下限，避免倍率拉到最低时动画糊成一帧。 */
    internal fun MainActivity.animMs(base: Long): Long = (base * animScale()).toLong().coerceAtLeast(60L)

    /** 容器里最上面那层 = 当前正在显示（或正在揭示）的页面。 */
    internal fun MainActivity.topPage(): View? =
        if (pageContainer.childCount > 0) pageContainer.getChildAt(pageContainer.childCount - 1) else null

    /** 取 [anchor] 中心点的屏幕坐标；拿不到时退回 [view] 自身中心。 */
    internal fun MainActivity.screenCenterOf(view: View, anchor: View?): android.graphics.PointF {
        return try {
            val a = anchor ?: findViewById<View>(R.id.menuButton)
            if (a != null) {
                val loc = IntArray(2); a.getLocationOnScreen(loc)
                android.graphics.PointF(loc[0] + a.width / 2f, loc[1] + a.height / 2f)
            } else {
                val vLoc = IntArray(2); view.getLocationOnScreen(vLoc)
                android.graphics.PointF(vLoc[0] + view.width / 2f, vLoc[1] + view.height / 2f)
            }
        } catch (_: Exception) {
            android.graphics.PointF(view.width / 2f, view.height / 2f)
        }
    }

    /** 屏幕坐标圆心 → [view] 局部坐标，并 clamp 进 view 范围内。 */
    internal fun MainActivity.localCenterOf(view: View, screen: android.graphics.PointF?): android.graphics.PointF {
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        val fallback = android.graphics.PointF(w / 2f, h / 2f)
        if (w <= 0f || h <= 0f || screen == null) return fallback
        return try {
            val vLoc = IntArray(2); view.getLocationOnScreen(vLoc)
            android.graphics.PointF(
                (screen.x - vLoc[0]).coerceIn(0f, w),
                (screen.y - vLoc[1]).coerceIn(0f, h)
            )
        } catch (_: Exception) {
            fallback
        }
    }

    /**
     * 给正在揭示的页面盖一层「比当前背景更深」的底色，做出层次感。
     *
     * 盖在页面自己的顶层（而不是整个 window），所以它会**跟着圆形裁切一起被裁** ——
     * 视觉上就是「扩散出来的那个圈比背景深」。揭示结束后由 [fadeOutRevealScrim] 淡出，
     * 颜色回到当前主题背景。
     */
    internal fun MainActivity.addRevealScrim(page: View): View? {
        try {
            // ⚠️ 绝不往页面里 addView。
            //
            // 页面根视图有两种：LayoutInflater 出来的 FrameLayout / ScrollView（远程控制、设置、
            // 电源管理等），以及 Kotlin 动态建的**垂直 LinearLayout**（剪贴板、首页、文件传输等）。
            // 往垂直 LinearLayout 的 index 0 插一个 MATCH_PARENT 子 View，会把原有内容整个
            // 往下挤走并触发重新布局，正在跑的 circularReveal 被打断 —— 表现就是
            // 「除了那几个 FrameLayout 根的页面，其它界面进入的动画都没了」。
            //
            // 正确做法：临时把**页面自己的背景**换成更深的一层。圆形揭示裁的就是整个页面
            // （含背景），所以圈内先显示深色底，组件再逐项淡入，动画完成后淡回原背景。
            val original = page.background
            page.setTag(R.id.ph_reveal_scrim, original)
            page.background = android.graphics.drawable.ColorDrawable(revealScrimColor())
            return page
        } catch (_: Exception) {
            return null
        }
    }

    /**
     * 揭示深色底的颜色。
     *
     * ⚠️ 原来是 0xC0（75% 不透明）的深色。问题：淡出动画是在**整页组件全部淡入之后**
     * 才开始的，而组件淡入期间页面底色就是这层深色 —— 于是「扩散动画播完」到
     * 「scrim 开始淡出」之间有 0.几秒整页纯黑（用户报的「动画扩散完后会有 0.几秒的纯黑时刻」）。
     *
     * 现在把 scrim 压到很淡（0x38 ≈ 22%）：仍能看出「扩散出来的圈比背景略深」的层次，
     * 但不会盖到「一片黑」，而且那 0.几秒的观感也几乎看不出来。
     */
    internal fun MainActivity.revealScrimColor(): Int =
        (resolveAttrColor(android.R.attr.colorBackground) and 0x00FFFFFF) or (0x38 shl 24)

    /** 揭示完成后把深色底淡回原背景。 */
    internal fun MainActivity.fadeOutRevealScrim(scrim: View?) {
        val page = scrim ?: return
        try {
            val original = page.getTag(R.id.ph_reveal_scrim) as? android.graphics.drawable.Drawable
            page.setTag(R.id.ph_reveal_scrim, null)
            if (original == null) return
            val dark = android.graphics.drawable.ColorDrawable(revealScrimColor())
            val td = android.graphics.drawable.TransitionDrawable(arrayOf(dark, original))
            td.isCrossFadeEnabled = true
            page.background = td
            td.startTransition(animMs(220L).toInt())
            // TransitionDrawable 播完后把背景还原成原始 drawable，
            // 否则后续主题/背景刷新会以为页面背景还是这个过渡层。
            page.postDelayed({
                try { if (page.background === td) page.background = original } catch (_: Exception) {}
            }, animMs(260L))
        } catch (_: Exception) {
            try {
                val original = page.getTag(R.id.ph_reveal_scrim) as? android.graphics.drawable.Drawable
                page.setTag(R.id.ph_reveal_scrim, null)
                page.background = original
            } catch (_: Exception) {}
        }
    }

    /**
     * 圆形揭示：以 [c] 为圆心，把 [view] 的裁切半径从 [from] 平滑扩/缩到 [to]。
     * 只裁切目标 view 自身，底层页面既不位移也不缩放。
     */
    internal fun MainActivity.revealCircle(
        view: View,
        c: android.graphics.PointF,
        from: Float,
        to: Float,
        onEnd: () -> Unit
    ) {
        // 用官方 ViewAnimationUtils.createCircularReveal。
        // 原来自绘的 ViewOutlineProvider.setOval + clipToOutline 在 Android 上
        // 圆形边缘**不做抗锯齿**，放大后就是明显的锯齿/撕裂感。
        // 官方 API 内部走 Canvas.clipPath，边缘平滑，且由系统合成器推进。
        val cx = c.x.toInt()
        val cy = c.y.toInt()
        val anim = android.view.ViewAnimationUtils.createCircularReveal(
            view, cx, cy, from.coerceAtLeast(0f), to.coerceAtLeast(0f)
        )
        revealAnimator = anim
        val duration = REVEAL_MS
        anim.duration = duration
        anim.interpolator = android.view.animation.DecelerateInterpolator(1.6f)
        // 记下这次揭示的「进度快照」：官方 Animator 读不到当前半径，
        // 打断时靠它反推（见 interruptOngoingTransition）。
        activeReveal = RevealSnapshot(from, to, duration, System.currentTimeMillis())
        anim.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(a: android.animation.Animator) {
                if (revealAnimator === a) {
                    revealAnimator = null
                    activeReveal = null
                }
                onEnd()
            }
        })
        anim.start()
    }

    /**
     * 打断上一次还没播完的转场，返回「圆形揭示此刻的半径」（没有在揭示则 null）。
     *
     * 做法**不是**「cancel 掉让它硬跳」，而是把正在揭示的那一层摘掉 ——
     * 紧接着新页面会以**同样的半径、同样的圆心**开始扩散，它的初始圆圈正好
     * 完全盖住被摘掉那层的可见区域，所以接缝看不出来（见 [switchTab] 里的 resumeRadius）。
     *
     * 平移转场则相反：把还在动的两页各自「快速走完」（ViewPropertyAnimator 从当前值
     * 继续，所以是连续加速、不是跳变），新页面紧接着从屏幕外推进来盖住它们。
     *
     * @param keepInterrupted 接下来走**平移**时传 true：被中断的揭示层留在原地自己播完
     *        （新页面从屏幕外滑进来盖住它，两层同时在动也读得通）。
     *        走**圆形揭示**时必须传 false —— 新页面以同样的半径、同样的圆心扩散，
     *        两者速度不同，留着的话旧层会从新圆圈边缘露出来。
     * @param target 本次要切过去的页面：它可能正好是被中断的那一层，别误伤。
     */
    internal fun MainActivity.interruptOngoingTransition(keepInterrupted: Boolean, target: View?): Float? {
        val snapshot = activeReveal
        val radius = snapshot?.radiusAt(System.currentTimeMillis())
        if (snapshot != null) {
            // 先解引用再处理：cancel 会触发 onAnimationEnd，那里会去动这两个字段。
            activeReveal = null
            if (!keepInterrupted) {
                revealAnimator?.cancel()
                revealAnimator = null
                if (pageContainer.childCount > 1) {
                    // 摘掉最上面那层（= 正在揭示的页）。底下那层留着 —— 它还要露在新圆圈之外。
                    val top = pageContainer.getChildAt(pageContainer.childCount - 1)
                    if (top !== target) pageContainer.removeViewAt(pageContainer.childCount - 1)
                }
            }
            // keepInterrupted = true 时**什么都不做**：让那一层按原速把圈扩散完，
            // 这是连续的，比 cancel 掉「啪」地全显自然得多；它的收尾回调会自己清理。
        }
        activeSlide?.let { st ->
            activeSlide = null
            // ⚠️ 打断的质量全在这几行，别随手改：
            //
            // 原来是这样（劣质感的来源）：
            //   st.inn.animate().cancel(); st.out.animate().cancel()
            //   st.inn.animate().translationX(0f).setDuration(RUSH_MS)...
            // 两个问题：
            //   1) `ViewPropertyAnimator.cancel()` 会把**部分属性直接跳到终值**
            //      （不是停在半路）。cancel 完立刻又 .animate() 一条新动画，
            //      起点已经不是用户看到的那个位置了 —— 画面会「啪」地跳一下。
            //      这是「打断动画太劣质」的主要来源。
            //   2) 收尾只给 RUSH_MS 且**没设插值器**（默认线性），
            //      连匀减速都没有，收得又急又硬。
            //
            // 现在：不 cancel 旧动画，而是**用新目标覆盖同一批属性**。
            //   `ViewPropertyAnimator` 对同一个 View 再次 animate() 会从
            //   「当前实际值」继续（旧的自动作废），起点连续、不跳变；
            //   配上减速曲线，读起来是「被打断后顺势收住」，而不是硬切。
            val rushCurve = android.view.animation.DecelerateInterpolator(1.8f)
            st.inn.animate()
                .translationX(0f)
                .setDuration(RUSH_MS)
                .setInterpolator(rushCurve)
                .withEndAction {
                    if (st.out !== target && st.out.parent === pageContainer) pageContainer.removeView(st.out)
                }
                .start()
            // ⚠️ 若「滑出页」正好是这次要切过去的目标，就别再把它滑走 ——
            //    它马上会被新转场重新装进容器并滑入，两个动画会互相打架。
            // ⚠️ alpha 保持 1f、**不要淡出**：半透明会把压在下面的缓存页透出来
            //    （用户报过「渐隐时背景出现一个网页」）。这处之前漏改，还是 0.72f。
            if (st.out !== target) {
                st.out.animate()
                    .translationX(st.outEndX)
                    .alpha(1f)
                    .setDuration(RUSH_MS)
                    .setInterpolator(rushCurve)
                    .start()
            }
        }
        return radius
    }

    /**
     * 菜单项等「按每项 4 帧交错淡入」。
     *
     * ⚠️ **必须在首帧绘制之前调用**（放在 doOnPreDraw 里）。
     * 上一轮这个函数被删掉，就是因为调用时机不对 —— 页面先正常画了一帧、
     * 再把 alpha 置 0 淡入，等于「内容先出现 → 被抹掉 → 再淡入」，
     * 看起来就是一闪一闪。在 doOnPreDraw 里置 0，这些 item 从没被画出来过，就不会闪。
     *
     * @param startDelayMs 整体起始延迟：等揭示动画的覆盖率过 85% 再开始交错
     */
    /**
     * 没有旧页面的切页（首次显示 / 缓存重建）：直接把新页面装上，并让它逐项渐显。
     *
     * 之前这几个分支只有 removeAllViews + addView，组件是硬出现的 ——
     * 应用启动进首页、以及任何走「无旧页」路径的切换，都会看着「没有渐显」。
     * 统一收敛到这里，保证「所有界面」进入时的观感一致。
     */
    internal fun MainActivity.showNewPageWithStagger(newView: View) {
        pageContainer.removeAllViews()
        pageContainer.addView(newView)
        newView.doOnPreDraw { staggerChildrenIn(newView, 0L) }
    }

    internal fun MainActivity.staggerChildrenIn(root: View, startDelayMs: Long): Long {
        val items = ArrayList<View>()
        collectStaggerItems(root, items, 0)
        // 收集阶段放行了 INVISIBLE 的项（为了让「进页面时还没开、之后才开」的预览区
        // 也能参与交错），但**现在必须滤掉**它们：给一个当前不可见的视图设 alpha=0，
        // 等它之后变成可见时会停在这个 0 上 —— 那就是「组件直接不见了」。
        // ⚠️ 必须用 mutableListOf：ArrayList.filter() 返回的是只读 List，
        // 下面要原地 sortBy（按屏幕 y 排序）—— 只读 List 上没有那个重载。
        val visibleItems = items.filterTo(mutableListOf()) { it.visibility == View.VISIBLE }
        android.util.Log.i("PHStagger", "stagger root=${root.javaClass.simpleName} items=${visibleItems.size} scale=${animScale()}")
        if (visibleItems.isEmpty()) return 0L
        // 需求：严格**从上到下**渐显。collectStaggerItems 是深度优先遍历，
        // 得到的顺序取决于视图树结构，跟屏幕上的上下位置并不一致；
        // 这里按每项的屏幕 y 坐标排序，保证视觉顺序真的是自顶向下。
        val loc = IntArray(2)
        visibleItems.sortBy { v ->
            try { v.getLocationOnScreen(loc); loc[1] } catch (_: Exception) { 0 }
        }
        // 每项 4 帧（64ms）；但整页项数多时按比例压缩，保证交错总时长不超过
        // STAGGER_BUDGET_MS —— 否则 16 项就是 1 秒多，整页要等很久才出现。
        val perItemMs = minOf(animMs(4L * 16L), (STAGGER_BUDGET_MS / visibleItems.size).coerceAtLeast(1L))
        val fadeMs = animMs(220L)
        for ((i, k) in visibleItems.withIndex()) {
            // 先 cancel 掉可能残留的旧动画：页面是缓存的（pageCache），上次离开时若动画没播完，
            // 这里直接 start 会和旧动画打架，alpha 停在中间值上。
            k.animate().cancel()
            k.alpha = 0f
            k.animate().alpha(1f)
                .setStartDelay(startDelayMs + i * perItemMs)
                .setDuration(fadeMs)
                .withEndAction {
                    // 兜底：无论正常结束还是被 cancel，都保证这一项最终可见，
                    // 不会因为中途被打断而永久停在 alpha=0（那就是「组件直接不见了」）。
                    k.alpha = 1f
                }
                .start()
        }
        // 返回整页渐显的结束时刻：深色底要等到这时才开始淡出，
        // 否则「背景已经变回当前色、后面的组件还在淡入」，看着同样是颜色对不上。
        return startDelayMs + (items.size - 1).coerceAtLeast(0) * perItemMs + fadeMs
    }

    /**
     * 收集需要交错进入的组件。
     *
     * 之前只收 **isClickable** 的东西，结果页面里大量纯展示组件（标题、说明文字、
     * 图标、卡片里的数值、开关、进度条）根本不参与渐显 —— 只有按钮在动，其它直接出现。
     * 现在放宽成三类都收：
     *   1. 可点击的容器 / 控件 —— 整体算一项，不再往里钻（图标+文字一起淡入，不重复）；
     *   2. 有内容的可视叶子 —— 非空 TextView、ImageView、ProgressBar、SeekBar 等；
     *   3. 其余容器继续下钻，直到找出上面的两类。
     *
     * 列表（AdapterView）的行会被复用，整个跳过；不可见的直接跳过。
     * 上限 [STAGGER_MAX_ITEMS] 项，超出部分（按屏幕 y 排序取前 N）不参与，避免整页拖太久。
     */
    internal fun MainActivity.collectStaggerItems(v: View, out: MutableList<View>, depth: Int) {
        if (out.size >= STAGGER_MAX_ITEMS || depth > 8) return
        // ⚠️ INVISIBLE（View.INVISIBLE）要照收，只有 GONE 才跳过。
        //
        // 投屏页的画面区 mirrorFrame 在 XML 里就是 `visibility="gone"`，而且**一直保持 GONE**：
        // 需求（用户 2026-10-11）是「预览去掉、只留全屏按钮」，所以它只在点全屏时由
        // enterMirrorFullscreen 临时打开。collectStaggerItems 在页面进入那一刻跑，
        // 那时它必然是 GONE —— 直接跳过是对的（它不属于页面的开场渐显内容）。
        //
        // 下面保留「GONE 才 return」这条规则：INVISIBLE 的项照收，
        // 避免把「进入时 INVISIBLE、随后转 VISIBLE」的块漏掉导致它硬出现。
        if (v.visibility == View.GONE) return
        if (v is android.widget.AdapterView<*>) {
            if (depth > 0) out.add(v)
            return
        }
        if (v is ViewGroup) {
            // 块组件（卡片容器）整体算一项：这一条是「所有块组件渐显不对」的根因。
            //
            // 页面里的大块容器（bg_card 卡片、投屏/摄像头的预览区、各种圆角盒子）
            // 既不可点击、又有一堆子 View，于是旧逻辑一路下钻，把卡片拆成
            // 「标题 / 说明 / 输入框 / 每个按钮」各自淡入 —— 卡片本身的底色和圆角
            // 瞬间就出现了，内容却在慢慢浮现，看着就是「块组件没渐显 / 显示不对」。
            //
            // 现在：**带背景的容器**（@drawable/bg_card、roundedBg 生成的 GradientDrawable、
            // 纯色背景的预览区）一律整体算一项，alpha 会连带整棵子树，一块一块往下走。
            if (depth > 0 && v.isClickable) {
                out.add(v)
                return
            }
            if (depth > 0 && v.hasBlockBackground()) {
                out.add(v)
                return
            }
            // 预览区（SurfaceView / TextureView / CameraX PreviewView）没有可淡入的内容，
            // 但它是页面最重要的可视块，不参与就会硬出现 → 也整体算一项。
            if (depth > 0 && v.isPreviewSurface()) {
                out.add(v)
                return
            }
            for (i in 0 until v.childCount) collectStaggerItems(v.getChildAt(i), out, depth + 1)
        } else if (depth > 0 && isStaggerLeaf(v)) {
            out.add(v)
        }
    }

    /**
     * 是否是「块组件」—— 带背景的容器。
     *
     * 只认真的有形状的那种：shape/gradient/纯色 drawable、以及带 card 语义的
     * MaterialCardView / CardView。列表项背景、ripple 这类不认（它们多半可点击，
     * 已由 isClickable 分支收走），否则会把每一行都收成一项、页面上百项全在动。
     */
    internal fun View.hasBlockBackground(): Boolean {
        if (this is androidx.cardview.widget.CardView) return true
        if (this is com.google.android.material.card.MaterialCardView) return true
        val bg = background ?: return false
        if (bg is android.graphics.drawable.ColorDrawable) return true
        if (bg is android.graphics.drawable.GradientDrawable) {
            // 透明/全透明的 shape 不算块（否则空容器也会被收，白占一项名额）
            return bg.alpha >= 64
        }
        if (bg is android.graphics.drawable.LayerDrawable) {
            // 卡片常见写法是 layer-list（底色 + 描边/圆角层），任一层不透明即算
            return (0 until bg.numberOfLayers).any { bg.getDrawable(it)?.alpha ?: 0 >= 64 }
        }
        return false
    }

    /** 画面预览类容器：内容是一块 Surface/Texture，本身无从逐项淡入，整体算一项。 */
    internal fun View.isPreviewSurface(): Boolean = when (this) {
        is android.view.SurfaceView -> true
        is android.view.TextureView -> true
        is androidx.camera.view.PreviewView -> true
        is android.opengl.GLSurfaceView -> true
        else -> false
    }

    /** 不可点击、但视觉上有内容的叶子控件 —— 这些同样该参与渐显。 */
    internal fun MainActivity.isStaggerLeaf(v: View): Boolean {
        return when (v) {
            // Button 也是 TextView，所以有文字的按钮会走到这里（可点击的已在上面被整体收走）。
            // ⚠️ 不能只认「有文字」：设置页的**主题色备选色块**（btnAccent0…7）就是没有文字的
            // Button，只有底色。以前它们被判定成「无内容」直接跳过 → 切换页面时那排色块
            // 硬出现、旁边其它按钮在渐显，看着就是色块那一块「渐显不对」。
            is android.widget.Button -> true
            is android.widget.TextView -> !v.text.isNullOrEmpty() || v is android.widget.EditText
            is android.widget.ImageView -> v.drawable != null
            is android.widget.ProgressBar -> true
            is android.widget.SeekBar -> true
            is android.widget.Switch -> true
            else -> false
        }
    }

    /** 解析主题属性色（用于动态创建的 View 跟随主题） */
    internal fun MainActivity.resolveAttrColor(attr: Int): Int {
        val out = android.util.TypedValue()
        return if (theme.resolveAttribute(attr, out, true)) {
            if (out.resourceId != 0) androidx.core.content.ContextCompat.getColor(this, out.resourceId) else out.data
        } else 0xFFE2E2E9.toInt()
    }

    /** dp 转 px */
    internal fun MainActivity.dpToPx(v: Float): Float = v * resources.displayMetrics.density

    /** dp 转 px（Int） */
    internal fun MainActivity.dp(v: Int): Int = dpToPx(v.toFloat()).toInt()

    /**
     * 功能图标 → 简约线性矢量图标（按 tabIndex 匹配，避免依赖中文名）。
     * 全部为 24dp 线性描边风格，统一观感，替换原来的颜文字/彩色 emoji。
     */
    internal fun MainActivity.funcIconRes(f: FuncInfo): Int = when (f.tabIndex) {
        0 -> R.drawable.ic_ph_home
        1 -> R.drawable.ic_ph_transfer
        4 -> R.drawable.ic_ph_clipboard
        -1 -> R.drawable.ic_ph_text
        2 -> R.drawable.ic_ph_remote
        8 -> R.drawable.ic_ph_cast
        9 -> R.drawable.ic_ph_camera
        10 -> R.drawable.ic_ph_bell
        6 -> R.drawable.ic_ph_map
        11 -> R.drawable.ic_ph_folder
        14 -> R.drawable.ic_ph_power
        15 -> R.drawable.ic_ph_web
        16 -> R.drawable.ic_ph_settings
        18 -> R.drawable.ic_ph_tools
        else -> R.drawable.ic_ph_home
    }

    /** 生成统一风格的线性图标 ImageView（着色为 [color]，尺寸 [sizeDp]） */
    internal fun MainActivity.makeFuncIcon(f: FuncInfo, sizeDp: Int, color: Int): android.widget.ImageView {
        return android.widget.ImageView(this).apply {
            setImageResource(funcIconRes(f))
            setColorFilter(color)
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
    }

    /** 首页：连接状态 + CPU/内存 + 最近操作 + 所有功能大图标网格 */
    internal fun MainActivity.getHomeView(): View {
        val self: MainActivity = this
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(resolveAttrColor(android.R.attr.colorBackground))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        // ===== 连接状态框 =====
        val statusBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            roundedBg(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val connLabel = TextView(this).apply {
            text = "电脑状态"
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        val connStatusHome = TextView(this).apply {
            id = R.id.connStatusHome
            text = "未连接"
            setTextColor(0xFFF2B8B5.toInt())
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val channelHome = TextView(this).apply {
            id = R.id.channelHome
            text = "通道: 无"
            setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
        }
        statusBox.addView(connLabel)
        statusBox.addView(connStatusHome)
        statusBox.addView(channelHome)

        // 电脑状态指标行：连接延迟 / 手机内存（M3 风格小卡片）
        val statRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        fun statTile(value: String, label: String, color: Int, id: Int): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                addView(TextView(self).apply {
                    this.id = id
                    text = value
                    textSize = 20f
                    setTextColor(color)
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                })
                addView(TextView(self).apply {
                    text = label
                    textSize = 11f
                    setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, 0)
                })
            }
        }
        // 需求：停止获取手机运行内存，主页「电脑状态」不再展示手机内存；
        // 电脑端 CPU / 内存 / 上传 / 下载 由 setupFlows() 里的 pcStatus 流填充到下面这行 4 个指标。
        statRow.addView(statTile("--", "电脑CPU", 0xFFA9C7FF.toInt(), R.id.pcCpuText),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statRow.addView(statTile("--", "电脑内存", 0xFF7BD88F.toInt(), R.id.pcMemText),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statRow.addView(statTile("--", "上传", 0xFFFB923C.toInt(), R.id.pcUpText),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statRow.addView(statTile("--", "下载", 0xFF22D3EE.toInt(), R.id.pcDownText),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusBox.addView(statRow)
        // 初始化为当前连接状态/通道
        initHomeStatus(connStatusHome, channelHome)
        root.addView(statusBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) })
        // ⚠️ 四宫格用**当前已知的** pcStatus 立即填一遍，不要留 "--" 等下一次推送。
        // 主页视图在连接状态变化时会被 pageCache.remove(0) 丢弃并重建，重建后若只靠
        // pcStatus 流来填，从别的页面切回主页会先闪一段 "--"（用户看到的
        // 「电脑的信息显示会一会的消失」）。这里直接读 StateFlow 的当前值垫上，
        // 视图一建出来就是完整数据。
        // ⚠️ 必须在 `root.addView(statusBox)` **之后**调用：findViewById 只能命中
        //    已经挂进 root 这棵树里的控件，放在 addView 之前会全部返回 null、白垫一次。
        seedHomePcStats(root)

        

        // ===== 最近操作（最多 6 个，按使用次数/时间排序）=====
        val recentLabel = TextView(this).apply {
            text = "最近操作"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(recentLabel)
        val recentFuncs = getRecentFunctions(3)   // 需求：最近操作只保留 3 个
        if (recentFuncs.isEmpty()) {
            val empty = TextView(this).apply {
                text = "暂无最近操作，点击下方功能开始使用"
                setTextColor(resolveAttrColor(android.R.attr.textColorSecondary))
                textSize = 12f
                setPadding(0, 0, 0, dp(12))
            }
            root.addView(empty)
        } else {
                        // 3 列等宽网格（替代原先横向滚动的一排小方块）
            var recentRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            var inRow = 0
            for (func in recentFuncs) {
                val btn = buildFuncButton(func, small = true)
                btn.setOnClickListener { onFuncClicked(func, btn) }
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                lp.setMargins(dp(4), 0, dp(4), dp(8))
                recentRow.addView(btn, lp)
                inRow++
                if (inRow == 3) {
                    root.addView(recentRow, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    recentRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    inRow = 0
                }
            }
            if (inRow > 0) {
                root.addView(recentRow, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }

        // 全部功能网格（底部栏只放首页/设置，其余功能在此进入）
        if (true) {
        val allLabel = TextView(this).apply {
            text = "所有功能"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(allLabel)

        var row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        var count = 0
        for (func in allFuncList) {
            val btn = buildFuncButton(func, small = false)
            btn.setOnClickListener { onFuncClicked(func, btn) }
            row.addView(btn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            count++
            if (count % 3 == 0) {
                root.addView(row, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) })
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            }
        }
        if (count % 3 != 0) {
            root.addView(row, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) })
        }

        }

        // 用 ScrollView 包裹，避免内容超出屏幕
        return ScrollView(this).apply { addView(root) }
    }

    /** 初始化首页连接状态/通道显示（避免 flow 未触发时显示默认值） */
    /** 构建左侧抽屉菜单：遍历全部功能，生成 M3 风格条目（图标 + 文案） */
    internal fun MainActivity.buildDrawerMenu() {
        val self: MainActivity = this
        val box = findViewById<LinearLayout>(R.id.drawerItems) ?: return
        box.removeAllViews()
        for (func in allFuncList) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                isClickable = true
                isFocusable = true
                val out = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
                background = androidx.core.content.ContextCompat.getDrawable(self, out.resourceId)
            }
            val icon = makeFuncIcon(func, 22, resolveAttrColor(android.R.attr.textColorPrimary))
            val label = TextView(this).apply {
                text = func.name
                setTextColor(resolveAttrColor(android.R.attr.textColorPrimary))
                textSize = 16f
                setPadding(dp(16), 0, 0, 0)
            }
            item.addView(icon)
            item.addView(label)
            item.setOnClickListener {
                drawerLayout.closeDrawers()
                onFuncClicked(func, item)
            }
            box.addView(item, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    // ============================== 底部导航栏 ==============================

    /**
     * 构建底部导航栏：
     * - 选中项展开显示文字标签，其余项只保留图标；
     * - 半透明圆角背景块滑动到选中位置。
     */
    internal fun MainActivity.buildBottomBar() {
        val bar = findViewById<FrameLayout>(R.id.bottomBar) ?: return
        val items = findViewById<LinearLayout>(R.id.bottomItems) ?: return
        val indicator = findViewById<View>(R.id.bottomIndicator) ?: return
        bar.visibility = View.VISIBLE
        items.removeAllViews()

        // 选中焦点 = M3 的 active indicator：横向胶囊（圆角 = 高度一半）。
        // 底色 = 强调色的 40% 叠底 + 同色 1dp 描边：
        //  · 20%（0x33）在深色底上几乎看不见，用户报的「颜色不对」就是这个；
        //  · 实心满饱和又太抢眼、把胶囊底下的东西整片糊掉；
        //  · 加描边后胶囊边界清楚，深色/浅色主题下都立得住。
        indicator.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor((AppBackground.accent and 0x00FFFFFF) or (0x40 shl 24))
            setStroke(
                dp(1).coerceAtLeast(1),
                (AppBackground.accent and 0x00FFFFFF) or (0x59 shl 24)
            )
        }

        for ((i, func) in bottomBarFuncs.withIndex()) {
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = true
                // 用户 2026-10-12：「底部栏缩小一些」。竖向内边距 14→8dp（原本 14dp×2 把
                // 整条底栏撑得很高），图标 26→23。横向保持 8dp 以免点击区太窄。
                setPadding(dp(8), dp(8), dp(8), dp(8))
            }
            val icon = makeFuncIcon(func, 23, resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant))
            cell.addView(icon)
            cell.setOnClickListener {
                // ⚠️ 这里**不再防抖吞点击**：连点要能打断正在播的转场
                // （见 interruptOngoingTransition）。转场本身已经可接管，
                // 不需要再靠「忽略后一次点击」来规避并发 add/remove。
                lastBottomSwitchAt = System.currentTimeMillis()
                selectBottomItem(i)
                // 底部栏切换一律用平移动画，不要圆形揭示
                onFuncClicked(func, cell, slide = true)
            }
            items.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        // 默认焦点修复：按当前 tab 选中对应底栏项，而不是永远选第 0 项。
        // 这样从设置/文件传输返回首页时，底栏高亮与页面内容始终一致。
        val defaultIndex = bottomBarFuncs.indexOfFirst { it.tabIndex == currentTab }.let { if (it >= 0) it else 0 }
        bottomSelected = defaultIndex
        bar.post { selectBottomItem(defaultIndex, animate = false) }
    }

    /** 更新底部栏选中态：图标着色 + 标签展开 + 指示块滑动 */
    internal fun MainActivity.selectBottomItem(index: Int, animate: Boolean = true) {
        val bar = findViewById<FrameLayout>(R.id.bottomBar) ?: return
        val items = findViewById<LinearLayout>(R.id.bottomItems) ?: return
        val indicator = findViewById<View>(R.id.bottomIndicator) ?: return
        if (index < 0 || index >= items.childCount) return

        val target = items.getChildAt(index)
        // 布局还没量完就定位，会算出 left = 0（被 coerceAtLeast 夹住）——
        // 焦点于是飘到最左边，跟当前页完全对不上。等下一帧量好了再摆。
        if (target.width <= 0 || bar.height <= 0) {
            items.post { selectBottomItem(index, animate) }
            return
        }

        bottomSelected = index
        for (i in 0 until items.childCount) {
            val cell = items.getChildAt(i) as? LinearLayout ?: continue
            val selected = i == index
            (cell.getChildAt(0) as? android.widget.ImageView)?.setColorFilter(
                // 选中 = 亮强调色（压在 40% 同色胶囊上，层级清楚）；未选中 = onSurfaceVariant
                if (selected) AppBackground.accent
                else resolveAttrColor(com.google.android.material.R.attr.colorOnSurfaceVariant)
            )
        }

        // ⚠️ 与 activity_main.xml 里 bottomIndicator 的 56dp x 28dp 保持一致
        //（用户 2026-10-12 缩小底栏：64x32 → 56x28）。这里会覆盖 XML，改一处必须改两处。
        val w = dp(56)
        val h = dp(28)
        // ⚠️ 只有尺寸**真的变了**才写 layoutParams。
        // 每次点击都赋一遍（哪怕值没变）会触发一次 requestLayout：布局在动画途中重跑，
        // 胶囊会被按新的 left 重新摆一次，跟正在跑的 x/y 动画互相打架 ——
        // 表现就是「切换动画不对」（胶囊跳一下 / 走到一半被拽回去）。
        if (indicator.layoutParams.width != w || indicator.layoutParams.height != h) {
            indicator.layoutParams = indicator.layoutParams.apply {
                width = w
                height = h
            }
        }
        val left = (target.left + (target.width - w) / 2).coerceAtLeast(0).toFloat()
        // y 也要算。只设 x 的话 indicator 会一直贴在栏底，和居中的图标错位。
        val top = ((bar.height - h) / 2).coerceAtLeast(0).toFloat()

        // ⚠️ 先取消上一次没播完的滑动，避免快速连点时两个动画同时改 x/y 打架。
        //    取消后 x/y 会停在半路，所以下面一律从**当前实际位置**起跑，不要从理论位置重置。
        indicator.animate().cancel()

        if (!animate) {
            indicator.x = left
            indicator.y = top
            return
        }

        // 平滑减速到位，不再回弹（用户反馈「去掉弹跳」）：x/y 都用同一条 M3 emphasized 曲线，
        // 时长也统一 —— 胶囊走一条直线弧线过去，横向不再冲过头再弹回来。
        val curve = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)
        // ⚠️ x/y 必须放进**同一个** AnimatorSet 一起跑。
        // 原来起两个独立的 ObjectAnimator：各自的 start 时刻差一帧、且被 cancel 时
        // 只掐断其中一个的话，另一个会把胶囊斜着拽走。合到一起才是「一条直线平移」。
        android.animation.AnimatorSet().apply {
            playTogether(
                android.animation.ObjectAnimator.ofFloat(indicator, "x", indicator.x, left),
                android.animation.ObjectAnimator.ofFloat(indicator, "y", indicator.y, top)
            )
            duration = 320L
            interpolator = curve
            start()
        }
    }

    /** 初始化首页连接状态/通道显示（避免 flow 未触发时显示默认值） */
    internal fun MainActivity.initHomeStatus(connStatusHome: TextView, channelHome: TextView) {
        val state = ConnectionManager.connectionState.value
        when (state) {
            ConnectionState.CONNECTED -> {
                connStatusHome.text = "已连接"
                connStatusHome.setTextColor(0xFF7BD88F.toInt())
            }
            ConnectionState.CONNECTING -> {
                connStatusHome.text = "连接中..."
                connStatusHome.setTextColor(0xFFFFB900.toInt())
            }
            else -> {
                connStatusHome.text = "未连接"
                connStatusHome.setTextColor(0xFFF2B8B5.toInt())
            }
        }
        val ch = ConnectionManager.currentChannel.value
        val chName = when (ch) {
            ChannelType.WIFI -> "WiFi 直连"
            ChannelType.ADB -> "adb通道"
            else -> "无"
        }
        channelHome.text = "通道: $chName"
    }

    /** 构建单个功能图标按钮（颜文字 + 文字，居中，>=80dp） */
    internal fun MainActivity.buildFuncButton(func: FuncInfo, small: Boolean): View {
        val surface = resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(12), dp(8), dp(12))
            minimumHeight = dp(84)
            // ⚠️ 原来这里先 roundedBg() 又立刻 background = GradientDrawable{}，
            // 等于同一次构建里设了两遍背景（后者覆盖前者），很容易改成直角。
            // 现在只保留 roundedBg 这一处，圆角统一走它。
            roundedBg(surface, 20f)
        }
        val iconSize = if (small) 22f else 28f
        val textSize = if (small) 10f else 11f
        // 图标与文字颜色跟着当前背景自动反色（原来是硬编码纯白，浅色背景上会看不见）
        val fg = AppBackground.autoFg(AppBackground.effectiveBgColor(this))
        val icon = makeFuncIcon(func, if (small) 26 else 30, fg)
        val label = TextView(this).apply {
            text = func.name
            setTextColor(fg)
            this.textSize = textSize
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        container.addView(icon)
        container.addView(label)
        return container
    }

    /** 点击功能：记录使用次数 + 跳转对应 tab 或弹窗 */
    internal fun MainActivity.onFuncClicked(func: FuncInfo, anchor: View? = null, slide: Boolean = false) {
        recordFunctionUse(func.name)
        // 清除首页缓存，下次返回时重新渲染最近操作
        pageCache.remove(0)
        if (func.tabIndex == -1) {
            // 文字互传 → 打开发送文字弹窗
            showSendTextDialog()
        } else {
            // 底栏切换的方向由「目标页在当前位置的前面还是后面」决定：
            // 往后（主页→设置）从右往左推，往前（设置→主页）从左往右推。
            // 原来恒传 forward=true，所以不管往哪边切都从右往左推。
            val forward = if (slide) func.tabIndex > currentTab else true
            switchTab(func.tabIndex, forward = forward, anchor = anchor, slide = slide)
        }
    }

    /** 记录功能使用次数和最后使用时间到 SharedPreferences */
    internal fun MainActivity.recordFunctionUse(name: String) {
        val prefs = getSharedPreferences("phonehub_func_usage", Context.MODE_PRIVATE)
        val count = prefs.getInt("${name}_count", 0) + 1
        prefs.edit()
            .putInt("${name}_count", count)
            .putLong("${name}_time", System.currentTimeMillis())
            .apply()
    }

    /** 读取最近使用的功能（按次数降序，次数相同按时间降序，最多 max 个） */
    internal fun MainActivity.getRecentFunctions(max: Int): List<FuncInfo> {
        val prefs = getSharedPreferences("phonehub_func_usage", Context.MODE_PRIVATE)
        return allFuncList.map { f ->
            Triple(f, prefs.getInt("${f.name}_count", 0), prefs.getLong("${f.name}_time", 0L))
        }.filter { it.second > 0 }
            .sortedWith(
                compareByDescending<Triple<FuncInfo, Int, Long>> { it.second }
                    .thenByDescending { it.third }
            )
            .take(max)
            .map { it.first }
    }

    // ============================== 文件传输 ==============================
