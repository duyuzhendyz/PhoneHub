package com.phonehub

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 投屏全屏「进出」后主容器布局的回归测试。
 *
 * ## 为什么要有它
 * 用户报过一个几何现象：**退出投屏全屏后，底部导航栏跑到了屏幕最上面。**
 *
 * 成因是一个很容易反复踩的坑：`mainContainer` 是竖向 LinearLayout，顺序固定为
 *
 * ```
 * 顶栏(0)  →  pageContainer(1)  →  底栏(2)
 * ```
 *
 * 底栏能待在底部，**完全依赖 `pageContainer` 的 `layout_weight=1`**；
 * 一旦 `pageContainer` 的布局参数被别的模式改坏（weight 丢失 / height 不为 0），
 * 它就塌成 0 高，底栏上面只剩顶栏 —— 视觉上就是「蹦到最上面」。
 *
 * 这个测试用**反射调真实的 enterMirrorFullscreen / exitMirrorFullscreen**
 *（不是复制一份逻辑），把这条路径跑一遍，然后检查三个孩子的最终状态。
 * 这样以后任何人改动全屏代码，只要把这个不变式弄坏就会立刻红。
 *
 * 纯 JVM（Robolectric），不需要模拟器 —— 这台机器没有 VT-x。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "zh-rCN-w360dp-h780dp-xxhdpi")
class MirrorFullscreenLayoutTest {

    private class Refl(val activity: MainActivity) {
        fun call(name: String, vararg args: Any?): Any? {
            val m = MainActivity::class.java.declaredMethods
                .first { it.name == name && it.parameterTypes.size == args.size }
            m.isAccessible = true
            return m.invoke(activity, *args)
        }
    }

    private fun buildActivity(): MainActivity {
        val c = Robolectric.buildActivity(MainActivity::class.java)
        return c.create().get()
    }

    /** 主容器三个孩子的布局快照，便于断言与失败时打印。 */
    private data class Snap(
        val titleVis: Int, val pcVis: Int, val barVis: Int,
        val pcHeight: Int, val pcWeight: Float,
        val pcIdx: Int, val barIdx: Int,
        val pcTop: Int, val pcBottom: Int, val barTop: Int
    ) {
        override fun toString() =
            "顶栏vis=$titleVis pageContainer(idx=$pcIdx vis=$pcVis h=$pcHeight w=$pcWeight top=$pcTop bottom=$pcBottom) 底栏(idx=$barIdx vis=$barVis top=$barTop)"
    }

    private fun snap(a: MainActivity): Snap {
        val main = a.findViewById<LinearLayout>(R.id.mainContainer)
        val pc = a.findViewById<FrameLayout>(R.id.pageContainer)
        val bar = a.findViewById<FrameLayout>(R.id.bottomBar)
        val lp = pc.layoutParams as LinearLayout.LayoutParams
        return Snap(
            main.getChildAt(0).visibility, pc.visibility, bar.visibility,
            lp.height, lp.weight,
            main.indexOfChild(pc), main.indexOfChild(bar),
            pc.top, pc.bottom, bar.top
        )
    }

    private fun measureLayout(a: MainActivity) {
        val main = a.findViewById<LinearLayout>(R.id.mainContainer)
        val w = 1080
        val h = 2340
        main.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        )
        main.layout(0, 0, w, h)
    }

    @Test
    fun `退出投屏全屏后 底栏必须仍在底部且页面容器撑满`() {
        val a = buildActivity()

        // 进投屏页（创建页面视图，enterMirrorFullscreen 要用 pageCache[8]）
        @Suppress("UNCHECKED_CAST")
        val pageView = (Refl(a).call("getPageView", 8) as? View)
            ?: throw AssertionError("getPageView(8) 返回空，投屏页没建出来")
        val mirrorFrame = pageView.findViewById<FrameLayout>(R.id.mirrorFrame)
            ?: throw AssertionError("投屏页里没有 mirrorFrame")

        // 与真实点击路径一致：hideViews = 页面里除 mirrorFrame 之外的全部孩子
        val hideViews = ArrayList<View?>()
        (pageView as? android.view.ViewGroup)?.let { rg ->
            for (i in 0 until rg.childCount) {
                val c = rg.getChildAt(i)
                if (c !== mirrorFrame) hideViews.add(c)
            }
        }

        println("[测试] 进入全屏前: " + snap(a))

        // === 进入全屏 ===
        val enter = MainActivity::class.java.declaredMethods
            .first { it.name == "enterMirrorFullscreen" }
        enter.isAccessible = true
        enter.invoke(a, mirrorFrame, hideViews)
        measureLayout(a)
        println("[测试] 全屏中  : " + snap(a))

        // === 退出全屏 ===
        val exit = MainActivity::class.java.declaredMethods.first { it.name == "exitMirrorFullscreen" }
        exit.isAccessible = true
        exit.invoke(a)
        measureLayout(a)

        val s = snap(a)
        println("[测试] 退出全屏后: $s")

        // ---- 不变式 ----
        //
        // ⚠️ 顺序断言是**这个 bug 的核心**：对 LinearLayout 的孩子调 bringToFront()
        //    会把孩子移到列表末尾，于是 [顶栏, 页面区, 底栏] 变成 [顶栏, 底栏, 页面区]，
        //    底栏就被排到了页面区上面 —— 用户看到的就是「底栏蹦到最上面」。
        assertEquals("pageContainer 必须仍是第 1 个孩子（不能被杀到末尾）", 1, s.pcIdx)
        assertEquals("底栏必须仍是第 2 个孩子", 2, s.barIdx)
        assertEquals("顶栏必须恢复可见（它是 child0）", View.VISIBLE, s.titleVis)
        assertEquals("pageContainer 必须可见", View.VISIBLE, s.pcVis)
        assertEquals("底栏必须可见", View.VISIBLE, s.barVis)
        assertEquals("pageContainer 高度必须是 0dp（靠 weight 撑开）", 0, s.pcHeight)
        assertEquals("pageContainer 权重必须是 1 —— 这是底栏能待在底部的唯一依靠", 1f, s.pcWeight, 0.001f)

        assertTrue(
            "pageContainer 必须真的占满剩余高度，实际 top=${s.pcTop} bottom=${s.pcBottom}",
            s.pcBottom - s.pcTop > 1000
        )
        assertTrue(
            "底栏必须排在页面容器下方（现在 bottomBar.top=${s.barTop}，pageContainer.bottom=${s.pcBottom}）",
            s.barTop >= s.pcBottom
        )
    }
}
