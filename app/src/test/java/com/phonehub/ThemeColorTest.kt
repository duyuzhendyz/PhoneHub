package com.phonehub

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 主题关键值自检 —— 锁住「不能被顺手改坏」的那些数字。
 *
 * ## 为什么锁这些
 * 这个 App 是 **强制深色**（`AppTheme` parent = `Theme.Material3.Dark.NoActionBar`），
 * 不是 DayNight 双主题。改 `values/styles.xml` 里的这几个色值，等于一次性改掉整个 App 的观感，
 * 而且改完在真机上「差点闪瞎眼」这种反馈很难定位到具体是哪个值。
 *
 * 锁住的关键事实（与项目记忆一致）：
 *  - 页面底色 `PAGE_BG = #FF111318`
 *  - 按钮底色**唯一色源 = `?attr/colorPrimary`（#A9C7FF）**
 *  - 状态栏/导航栏 = 页面底色（否则系统栏与页面之间出现一条缝）
 *
 * ⚠️ `values/styles.xml` 里这些字面量**是故意的**，不是"待清理的硬编码"。
 *    本测试存在的意义就是让后来人（或 AI）别再"顺手清理"它们。
 *    真正要改配色时，改这里并同步更新本测试的预期值。
 */
class ThemeColorTest {

    private val stylesFile = File("src/main/res/values/styles.xml")
    private val nightStylesFile = File("src/main/res/values-night/styles.xml")

    private fun stylesText(): String {
        assertTrue(
            "找不到 ${stylesFile.path}（测试要从 app/ 模块目录下跑）",
            stylesFile.exists()
        )
        return stylesFile.readText(Charsets.UTF_8)
    }

    /** 页面底色：启动画面与首帧必须跟它一致，否则交接那帧必闪 */
    @Test
    fun `页面底色是 #FF111318`() {
        val text = stylesText()
        assertTrue(
            "AppTheme 里应同时设定 android:colorBackground 与 android:windowBackground 为 #ff111318",
            text.contains("<item name=\"android:colorBackground\">#ff111318</item>") &&
                text.contains("<item name=\"android:windowBackground\">#ff111318</item>")
        )
        // 状态栏/导航栏跟页面同色，否则窗口顶部/底部会露出系统默认色的一条缝
        assertTrue(
            "statusBarColor / navigationBarColor 应与页面底色同为 #ff111318",
            text.contains("<item name=\"android:statusBarColor\">#ff111318</item>") &&
                text.contains("<item name=\"android:navigationBarColor\">#ff111318</item>")
        )
    }

    /**
     * 按钮底色的**唯一色源** = `?attr/colorPrimary`（#A9C7FF）。
     *
     * ⚠️ 绝不能用 `AppBackground.accent` —— accent 只做点击/选中反馈。
     * 这条是项目 UI 铁律，改了会全盘走样。
     */
    @Test
    fun `colorPrimary 是 #A9C7FF`() {
        val text = stylesText()
        assertTrue(
            "colorPrimary 应为 #ffa9c7ff（按钮底色的唯一色源）",
            text.contains("<item name=\"colorPrimary\">#ffa9c7ff</item>")
        )
    }

    /** 主文字色是浅色 —— 深色主题下写死黑色文字会完全看不见 */
    @Test
    fun `主文字色是浅色不是黑色`() {
        val text = stylesText()
        val m = Regex("""<item name="android:textColorPrimary">(#[0-9a-fA-F]{8})</item>""")
            .find(text)
        assertTrue("styles.xml 里没找到 android:textColorPrimary", m != null)
        val hex = m!!.groupValues[1]
        val r = hex.substring(1, 3).toInt(16)
        val g = hex.substring(3, 5).toInt(16)
        val b = hex.substring(5, 7).toInt(16)
        val luma = (r * 299 + g * 587 + b * 114) / 1000.0
        assertTrue(
            "textColorPrimary=$hex 亮度 $luma 太暗 —— 深色主题下文字会看不见",
            luma > 140
        )
    }

    /**
     * AppTheme 必须是 **Dark** 变体，不能是 Light。
     *
     * 本项目是强制深色（跟桌面端那 11 套主题无关，手机端只有深色一套）。
     */
    @Test
    fun `AppTheme 用的是 Dark 变体`() {
        val manifest = File("src/main/AndroidManifest.xml")
        assertTrue("找不到 AndroidManifest.xml", manifest.exists())
        val m = Regex("""android:theme="@style/(AppTheme[A-Za-z]*)"""")
            .findAll(manifest.readText(Charsets.UTF_8))
            .map { it.groupValues[1] }
            .toList()
        assertTrue("Manifest 里没找到 AppTheme", m.isNotEmpty())
        // AppThemeStarting 继承 AppTheme（只覆盖 windowBackground），
        // 所以两个名字里都不该出现 Light
        val light = m.filter { it.contains("Light", ignoreCase = true) }
        assertTrue(
            "Activity 引用了 Light 主题：$light（手机端是强制深色，只有 Dark 一套）",
            light.isEmpty()
        )
    }

    /**
     * `values-night/` 里把 **Material3** 的 DayNight 全部指向 `Theme.Material3.Dark`。
     *
     * ## 为什么只查 Material3 这一族
     * 本项目是**强制深色**，`values/styles.xml` 里的基主题本身就已是深色：
     *   - `Theme.AppCompat`     → `Base.Theme.AppCompat`（深色基座）
     *   - `Theme.MaterialComponents` → `Base.Theme.MaterialComponents`（深色基座）
     * 所以 values-night 里这两族指向**不带 `.Dark` 后缀**是正确的，不该报错。
     * （这是我最初把断言写错的地方 —— 一刀切要求全部带 Dark 会误报 40 个。）
     *
     * 但 **Material3 不同**：它的基座（`Theme.Material3`）原本是**亮色**，
     * 不显式指向 `.Dark` 就会在深色上下文里露出亮色。
     */
    @Test
    fun `Material3 的 DayNight 主题在 night 下指向 Dark`() {
        if (!nightStylesFile.exists()) {
            throw AssertionError("找不到 values-night/styles.xml，深色兜底就没了")
        }
        val text = nightStylesFile.readText(Charsets.UTF_8)
        val m3 = Regex("""<style name="Theme\.Material3\.[^"]*DayNight[^"]*"\s+parent="@style/([^"]+)"""")
            .findAll(text)
            .map { it.groupValues[1] }
            .toList()
        assertTrue("values-night 里没找到 Material3 的 DayNight 主题", m3.isNotEmpty())

        val notDark = m3.filter { !it.startsWith("Theme.Material3.Dark") && !it.startsWith("Theme.Material3.DynamicColors.Dark") }
        assertTrue(
            "Material3 的 DayNight 主题没指向 Dark（Material3 基座默认是亮色，漏了会露亮色）：\n" +
                notDark.joinToString("\n") { "  -> $it" },
            notDark.isEmpty()
        )
    }
}
