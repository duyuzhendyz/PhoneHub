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
        val bg = GradientDrawable()
        val radius = 22f.dp
        if (primary) {
            bg.setColor(accent)
            bg.cornerRadius = radius
            bg.setStroke(0, Color.TRANSPARENT)
        } else {
            bg.setColor(Color.parseColor("#FF262A31"))
            bg.cornerRadius = radius
            bg.setStroke(1f.dp.toInt(), Color.parseColor("#40FFFFFF"))
        }

        val rippleColor = if (primary) Color.parseColor("#33000000") else Color.parseColor("#30FFFFFF")
        val rippleDrawable = RippleDrawable(
            ColorStateList.valueOf(rippleColor),
            bg,
            null
        )
        background = rippleDrawable

        // 实心主题色上必须用深色文字，否则「浅蓝底 + 白字」对比度不足
        setTextColor(if (primary) Color.parseColor("#FF10243B") else Color.parseColor("#FFE2E2E9"))
    } catch (e: Exception) {
        // 忽略样式失败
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