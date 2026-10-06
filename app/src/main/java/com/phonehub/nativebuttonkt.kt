package com.phonehub

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.Button

private const val BUTTON_ROLE_PRIMARY = 1
private const val BUTTON_ROLE_SECONDARY = 2
private const val BUTTON_ROLE_CUSTOM = 3
private const val BUTTON_ROLE_PALETTE = 4
private const val BUTTON_ROLE_FLAT = 5

/** 主按钮用当前主题色，普通操作按钮用中性容器色；保存角色用于主题切换后原位刷新。 */
fun Button.applyDarkTheme(primary: Boolean = false) {
    setTag(R.id.ph_button_theme_role, if (primary) BUTTON_ROLE_PRIMARY else BUTTON_ROLE_SECONDARY)
    refreshPhoneHubButtonTheme()
}

/**
 * 文字按钮：**无底色、无描边**，只有强调色前景。
 *
 * 用于次要/低频操作。一个页面里按钮一多，每个都顶一块实心色块会非常臃肿
 * （投屏页最典型：十几个按钮排下来像一堵墙）。改成「只有主操作实心，其余纯文字」后
 * 视觉层次清楚、页面也轻。
 *
 * 和 applyDarkTheme 一样存角色 tag —— 这样设置页改主题色时它也会跟着刷新。
 */
fun Button.applyFlatStyle() {
    setTag(R.id.ph_button_theme_role, BUTTON_ROLE_FLAT)
    refreshPhoneHubButtonTheme()
}

/** 主题色切换时刷新已显式套用 PhoneHub 样式的按钮。 */
fun Button.refreshPhoneHubButtonTheme() {
    when (getTag(R.id.ph_button_theme_role) as? Int) {
        // 主按钮改用 M3 tonal 容器色（深蓝灰底 + 亮蓝字），跟 XML 的
        // @style/Widget.PhoneHub.Button 同一套色源。原来「亮蓝实心 + 黑字」
        // 在深色背景上太亮、和卡片不是一个色阶。
        BUTTON_ROLE_PRIMARY -> setPhoneHubColors(
            themedColor(context, com.google.android.material.R.attr.colorPrimaryContainer, AppBackground.accent),
            themedColor(context, com.google.android.material.R.attr.colorOnPrimaryContainer, Color.parseColor("#FFA9C7FF"))
        )
        BUTTON_ROLE_SECONDARY -> setPhoneHubColors(
            themedColor(context, com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFF292D34.toInt()),
            themedColor(context, com.google.android.material.R.attr.colorOnSurface, 0xFFE2E2E9.toInt())
        )
        // 文字按钮：底色透明 + 强调色文字。⚠️ 不能走 setPhoneHubColors ——
        // 那个函数会给非黑前景补一圈 strokeWidth=1 的描边，文字按钮不需要描边。
        BUTTON_ROLE_FLAT -> {
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            val fg = themedColor(context, com.google.android.material.R.attr.colorPrimary, AppBackground.accent)
            setTextColor(fg)
            if (this is com.google.android.material.button.MaterialButton) {
                strokeWidth = 0
                iconTint = ColorStateList.valueOf(fg)
            }
        }
        BUTTON_ROLE_CUSTOM, BUTTON_ROLE_PALETTE -> Unit
        else -> Unit
    }
}

private fun Button.setPhoneHubColors(backgroundColor: Int, foregroundColor: Int) {
    backgroundTintList = ColorStateList.valueOf(backgroundColor)
    setTextColor(foregroundColor)
    if (this is com.google.android.material.button.MaterialButton) {
        iconTint = ColorStateList.valueOf(foregroundColor)
        if (foregroundColor == Color.BLACK) {
            strokeWidth = 0
        } else {
            strokeWidth = 1f.dp.toInt()
            strokeColor = ColorStateList.valueOf(
                themedColor(context, com.google.android.material.R.attr.colorOutlineVariant, 0xFF454B55.toInt())
            )
        }
    }
}

/** 自定义两态筛选按钮保留自己的颜色。 */
fun Button.applySolidStyle(bgColor: Int, textColor: Int = Color.BLACK) {
    setTag(R.id.ph_button_theme_role, BUTTON_ROLE_CUSTOM)
    backgroundTintList = ColorStateList.valueOf(bgColor)
    setTextColor(textColor)
}

/** 主题调色板色块使用自有颜色，不参与通用控件主题刷新。 */
fun Button.markThemePaletteSwatch() {
    setTag(R.id.ph_button_theme_role, BUTTON_ROLE_PALETTE)
}

private fun themedColor(c: android.content.Context, attr: Int, fallback: Int): Int {
    return try {
        val tv = android.util.TypedValue()
        if (!c.theme.resolveAttribute(attr, tv, true)) return fallback
        if (tv.resourceId != 0) androidx.core.content.ContextCompat.getColor(c, tv.resourceId) else tv.data
    } catch (_: Exception) {
        fallback
    }
}

private val Float.dp: Float
    get() = this * android.content.res.Resources.getSystem().displayMetrics.density

/** 给动态卡片/输入框设置统一圆角背景。 */
fun android.view.View.roundedBg(color: Int, radiusDp: Float = 20f, strokeColor: Int? = null) {
    try {
        val bg = GradientDrawable()
        bg.setColor(color)
        bg.cornerRadius = radiusDp.dp
        if (strokeColor != null) bg.setStroke(1f.dp.toInt(), strokeColor)
        background = bg
    } catch (_: Exception) {
    }
}
