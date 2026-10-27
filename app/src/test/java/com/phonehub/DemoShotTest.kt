package com.phonehub

import com.phonehub.core.model.ChannelType
import com.phonehub.core.model.ConnectionState
import com.phonehub.core.model.PcStatus


import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.time.Duration

/**
 * 演示素材生成：用 Robolectric 的 **NATIVE 图形模式**（真实 Skia 渲染，
 * 不是 mock canvas）把手机端界面渲染成 PNG。
 *
 * ## 为什么要有这个
 * 这台机器没有 VT-x，Android 模拟器起不来；Robolectric 4.10+ 的
 * `GraphicsMode.NATIVE` 会加载真实的 native 图形库，`View.draw(Canvas)` 走的是
 * **和真机同一条渲染路径**，用来做演示视频配图比手绘 HTML 复刻靠谱得多。
 *
 * ⚠️ Windows 上必须用 Robolectric 4.16+：4.11.1 自带的 nativeruntime 只有
 *    linux/mac 的 .so/.dylib，开 NATIVE 会报 dll not found；
 *    单独把 nativeruntime-dist-compat 覆盖到 1.0.19 也不行（JNI 不匹配，进程直接崩）。
 *
 * ⚠️ 千万不要用 `ShadowLooper.idleMainLooper()`：Activity 里有自我投递的动画/轮询
 *    任务，"idle 到消息队列为空"会变成永不结束的死循环（实测卡死 20 分钟）。
 *    只用 `idleFor(固定时长)` 推进。
 *
 * ⚠️ 启动画面的「延续层」(zVSplashScreen) 会盖住整个界面，渐显动画在测试里也不会
 *    自己跑完，所以截图前必须显式隐藏它并把所有 View 的 alpha 强制回 1。
 *
 * 用法：
 *   cd F:/PhoneHub && gradle-dist/gradle-8.9/bin/gradle.bat :app:testDebugUnitTest
 *       --tests "com.phonehub.DemoShotTest" -Pkotlin.compiler.execution.strategy=in-process
 * 产物：app/build/demo_shots/ 目录下的 png
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "zh-rCN-w360dp-h780dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DemoShotTest {

    private val outDir = File("build/demo_shots")
    private val W = 1080
    private val H = 2340

    // ============================================================ 工具

    private fun shoot(view: View, name: String) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, W, H)
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        outDir.mkdirs()
        val f = File(outDir, "$name.png")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("SHOT -> ${f.absolutePath}")
    }

    private fun tick(ms: Long = 400) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    /** 渐显动画在测试环境不会推进 → 强制整棵树不透明，否则截出来是一片空白。 */
    private fun forceAlpha(v: View) {
        v.alpha = 1f
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) forceAlpha(v.getChildAt(i))
        }
    }

    /** 拆掉启动画面「延续层」/加载遮罩，并切到主界面（否则截到的是 logo）。 */
    private fun prepareUi(activity: Activity) {
        val root = activity.window.decorView
        for (id in listOf(R.id.zVSplashScreen, R.id.pawLoadingOverlay)) {
            try {
                root.findViewById<View>(id)?.visibility = View.GONE
            } catch (_: Throwable) {
            }
        }
        try {
            root.findViewById<View>(R.id.setupScreen)?.visibility = View.GONE
            root.findViewById<View>(R.id.mainContainer)?.visibility = View.VISIBLE
        } catch (_: Throwable) {
        }
        forceAlpha(root)
    }

    /** 注入「已连接」状态，让界面显示真实的工作态而不是空壳。 */
    private fun injectConnected() {
        val cm = ConnectionManager
        setFlow(cm, "_connectionState", ConnectionState.CONNECTED)
        setFlow(cm, "_currentChannel", ChannelType.WIFI)
        setFlow(cm, "_connectionMessage", "已连接 — WiFi 直连")
        setFlow(cm, "_connectionLatency", 12L)
        setFlow(cm, "_phoneMemUsage", 38f)
        setFlow(
            cm, "_pcStatus",
            PcStatus(
                cpu = 23f, mem = 45f,
                netSent = 131072L, netRecv = 2516582L,
                at = System.currentTimeMillis()
            )
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun setFlow(target: Any, field: String, value: Any) {
        val f = target.javaClass.getDeclaredField(field)
        f.isAccessible = true
        (f.get(target) as MutableStateFlow<Any>).value = value
    }

    /** 反射调用 MainActivity 的私有 switchTab(index, forward, anchor, slide)。 */
    private fun switchTo(activity: Activity, index: Int) {
        val m = MainActivity::class.java.declaredMethods.first { it.name == "switchTab" }
        m.isAccessible = true
        m.invoke(activity, index, true, null, false)
    }

    /** 给画面区塞一张图（投屏/摄像头预览在测试里没有真实流，否则是黑块）。 */
    private fun setImage(root: View, id: Int, path: String) {
        try {
            val bmp = android.graphics.BitmapFactory.decodeFile(path) ?: return
            val v = root.findViewById<View>(id) ?: return
            if (v is android.widget.ImageView) {
                v.setImageBitmap(bmp)
                v.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            } else {
                v.background = android.graphics.drawable.BitmapDrawable(root.resources, bmp)
            }
        } catch (_: Throwable) {
        }
    }

    private fun setText(root: View, id: Int, text: String) {
        try {
            (root.findViewById<View>(id) as? android.widget.TextView)?.text = text
        } catch (_: Throwable) {
        }
    }

    /** 投屏画面是动态创建的私有 ImageView（mirrorImageView），只能反射拿到。 */
    private fun injectMirrorImage(activity: Activity, path: String) {
        try {
            val f = MainActivity::class.java.getDeclaredField("mirrorImageView")
            f.isAccessible = true
            val iv = f.get(activity) as? android.widget.ImageView ?: return
            val bmp = android.graphics.BitmapFactory.decodeFile(path) ?: return
            iv.setImageBitmap(bmp)
            iv.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        } catch (_: Throwable) {
        }
    }

    /** 往列表里灌几条演示数据（真实运行时这些来自手机端，测试里是空的）。 */
    private fun fillList(root: View, id: Int, items: List<String>) {
        try {
            val v = root.findViewById<View>(id) ?: return
            val ctx = root.context
            val adapter = object : android.widget.BaseAdapter() {
                override fun getCount() = items.size
                override fun getItem(p: Int) = items[p]
                override fun getItemId(p: Int) = p.toLong()
                override fun getView(p: Int, cv: View?, parent: ViewGroup): View {
                    val tv = (cv as? android.widget.TextView)
                        ?: android.widget.TextView(ctx).apply {
                            setPadding(48, 34, 48, 34)
                            textSize = 13.5f
                            setTextColor(0xFFDDE3EC.toInt())
                        }
                    tv.text = items[p]
                    return tv
                }
            }
            when (v) {
                is android.widget.ListView -> v.adapter = adapter
                is androidx.recyclerview.widget.RecyclerView -> {
                    v.adapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder>() {
                        override fun onCreateViewHolder(p: ViewGroup, t: Int) =
                            object : androidx.recyclerview.widget.RecyclerView.ViewHolder(
                                adapter.getView(0, null, p)
                            ) {}

                        override fun onBindViewHolder(h: androidx.recyclerview.widget.RecyclerView.ViewHolder, pos: Int) {
                            (h.itemView as android.widget.TextView).text = items[pos]
                        }

                        override fun getItemCount() = items.size
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ============================================================ 用例

    /** 渲染链路自检：只 inflate 一个静态布局并画出来（不启动 Activity）。 */
    @Test(timeout = 180_000)
    fun `渲染链路自检`() {
        val ctx = android.view.ContextThemeWrapper(
            org.robolectric.RuntimeEnvironment.getApplication(), R.style.AppTheme
        )
        val view = android.view.LayoutInflater.from(ctx).inflate(R.layout.page_power, null)
        shoot(view, "00_selfcheck")
    }

    /** 启动真实 MainActivity，逐页渲染手机端全部功能界面。 */
    @Test(timeout = 900_000)
    fun `渲染全部页面`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.create().get()
        tick(600)
        injectConnected()
        tick(600)
        prepareUi(activity)
        tick(400)

        // tabIndex → 输出文件名（顺序与 allFuncList 一致）
        val pages = listOf(
            0 to "01_home",
            1 to "02_files",
            4 to "03_clipboard",
            2 to "04_media",
            8 to "05_mirror",
            9 to "06_camera",
            10 to "07_notifications",
            6 to "08_map",
            11 to "09_filemanager",
            14 to "10_power",
            15 to "11_push",
            16 to "12_settings",
        )

        val root = activity.window.decorView
        for ((idx, name) in pages) {
            try {
                switchTo(activity, idx)
                tick(700)
                when (name) {
                    "02_files" -> fillList(
                        root, R.id.fileHistoryList, listOf(
                            "[10:31] 上传完成 PhoneHub_Demo.mp4 · 312.4 MB · 18.6 MB/s",
                            "[10:29] 上传完成 报告_2026Q4.docx · 2.1 MB · 12.3 MB/s",
                            "[10:27] 下载完成 IMG_20261006_102233.jpg · 4.8 MB · 9.7 MB/s",
                            "[10:25] 上传完成 song_playlist.zip · 86.2 MB · 15.1 MB/s",
                            "[10:21] 下载完成 Screenshot_20261006.png · 1.3 MB · 8.2 MB/s",
                            "[10:11] 上传完成 PhoneHub-debug.apk · 24.7 MB · 14.8 MB/s",
                        )
                    )
                    "05_mirror" -> {
                        // 画面是 getMirrorView() 里**动态创建**的 ImageView（私有字段 mirrorImageView），
                        // 不在布局里，所以只能反射拿。
                        injectMirrorImage(activity, "F:/PhoneHub/demo_build/shots/desktop/01_dashboard.png")
                        setText(root, R.id.mirStatus, "投屏中 → 192.168.3.9:5423")
                        setText(root, R.id.mirFps, "60 FPS")
                    }
                    "06_camera" -> setImage(root, R.id.cameraPreview, "F:/PhoneHub/demo_build/assets/camera.jpg")
                    "07_notifications" -> {
                        // 默认停在「当前通知」，要切到「历史记录」才会显示历史列表
                        root.findViewById<View>(R.id.btnNotifHistoryTab)?.performClick()
                        tick(300)
                        fillList(
                            root, R.id.notifHistoryList, listOf(
                                "[10:43:20] [微信] 张工 — 方案我改完了，你看看第 3 节的数据",
                                "[10:40:11] [微信] 项目群 — [图片] 现场测试照片 3 张",
                                "[10:34:02] [信息] 10086 — 您本月流量已使用 8.6GB，剩余 11.4GB",
                                "[10:28:47] [支付宝] 账单助手 — 您有一笔 32.00 元支出",
                                "[10:19:33] [淘宝] 物流助手 — 您的包裹已到达【菜鸟驿站】",
                                "[10:08:15] [网易云音乐] 私人雷达 — 为你更新了 30 首新歌",
                            )
                        )
                        root.findViewById<View>(R.id.notifEmpty)?.visibility = View.GONE
                    }
                    "09_filemanager" -> {
                        fillList(
                            root, R.id.fmList, listOf(
                                "📁  DCIM/",
                                "📁  Download/",
                                "📁  PhoneHub/",
                                "🖼️  IMG_20261006_102233.jpg      4.8 MB",
                                "🖼️  Screenshot_20261006.png      1.3 MB",
                                "📄  notes.md                     18 KB",
                                "🎵  Voice_1024.m4a               3.6 MB",
                            )
                        )
                        root.findViewById<View>(R.id.fmEmpty)?.visibility = View.GONE
                    }
                    "11_push" -> fillList(
                        root, R.id.urlHistoryList, listOf(
                            "github.com/duyuzhendyz/PhoneHub        10:35 来自电脑",
                            "chat.deepseek.com/a/chat/s/c9fd2806   10:22 来自电脑",
                            "www.xiaomi.com                        09:14 来自电脑",
                            "www.baidu.com                         09:12 来自电脑",
                        )
                    )
                }
                prepareUi(activity)     // 切页后渐显会把元素 alpha 归零，重新压平
                shoot(activity.window.decorView, name)
            } catch (e: Throwable) {
                println("!! 页面 $name (tab=$idx) 渲染失败: ${e.message}")
            }
        }
    }
}
