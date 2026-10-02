package com.phonehub

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.widget.Button

/**
 * Button 统一样式扩展函数（跟随 AppTheme / AppBackground.accent）
 * - primary = true: 主题色实心胶囊按钮（深色文字，保证对比度）
 * - primary = false: 深蓝灰面 + 细描边胶囊按钮（浅色文字）
 *
 * 与 XML 里的 @style/Widget.PhoneHub.Button（圆角 26dp、minHeight 52dp）保持同一观感。
 */
fun Button.applyDarkTheme(primary: Boolean = false) {
    try {
        val accent = AppBackground.accent
        // 关键：M3 主题会把 <Button> 换成 MaterialButton，它用 backgroundTint 自绘背景，
        // 会**覆盖**我们下面设的 background —— 这就是「按钮颜色不统一」的真正根因：
        // 被 MaterialButton 接管的那批显示 tint 色，其余显示我们设的 accent 色。
        // 先把 backgroundTint / foreground 全部清掉，再设自己的背景。
        try {
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.TRANSPARENT)
        } catch (_: Exception) {}

        val bg = GradientDrawable()
        val radius = 22f.dp
        // 统一用主题亮色（accent）实心，文字纯黑。
        bg.setColor(accent)
        bg.cornerRadius = radius
        if (primary) {
            bg.setStroke(0, Color.TRANSPARENT)
        } else {
            bg.setStroke(1f.dp.toInt(), Color.parseColor("#40000000"))
        }

        val rippleColor = Color.parseColor("#33000000")
        val rippleDrawable = RippleDrawable(
            ColorStateList.valueOf(rippleColor),
            bg,
            null
        )
        background = rippleDrawable

        // 实心主题色上必须用深色文字，否则「浅蓝底 + 白字」对比度不足
        setTextColor(Color.parseColor("#FF000000"))
    } catch (e: Exception) {
        // 忽略样式失败
    }
}

/**
 * 给 Button 设「实心底 + 对比文字色」，用于**选中/未选中两态需要区分**的小按钮
 * （通知页应用筛选条、截图批注工具条等）。
 *
 * 必须走 [backgroundTintList]：M3 主题下 Button 由 MaterialButton 自绘背景，
 * 它用 backgroundTint 整片覆盖背景 drawable —— 所以 `setBackgroundColor()` /
 * `setBackgroundResource()` 设的东西会被吃掉，表现为「所有按钮同一个浅蓝、
 * 选中态看不出来」，并且浅蓝底配浅色文字 → 看不清。
 */
fun Button.applySolidStyle(bgColor: Int, textColor: Int = Color.parseColor("#FF000000")) {
    try {
        backgroundTintList = ColorStateList.valueOf(bgColor)
        setTextColor(textColor)
    } catch (_: Exception) {
    }
}

private val Float.dp: Float
    get() = this * android.content.res.Resources.getSystem().displayMetrics.density

/**
 * 给任意 View 套一个统一圆角卡片背景。
 * 与 XML 的 @drawable/bg_card / bg_input 同一套观感，用于 Kotlin 里动态拼出来的卡片、
 * 输入框、状态块，避免「一部分圆角、一部分直角」的不统一。
 *
 * @param color    卡片底色（ARGB）
 * @param radiusDp 圆角半径，默认 20dp
 * @param strokeColor 描边色，传 null 表示不描边
 */
fun android.view.View.roundedBg(color: Int, radiusDp: Float = 20f, strokeColor: Int? = null) {
    try {
        val bg = GradientDrawable()
        bg.setColor(color)
        bg.cornerRadius = radiusDp.dp
        if (strokeColor != null) bg.setStroke(1f.dp.toInt(), strokeColor)
        background = bg
    } catch (e: Exception) {
    }
}