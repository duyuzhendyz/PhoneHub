package com.phonehub

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.Button

/**
 * Button 统一样式扩展函数（跟随 AppTheme 的 colorPrimary）
 *
 * 统一观感 = **浅色底（?attr/colorPrimary）+ 纯黑文字**，任何主题下对比度都够。
 * 与 XML 里的 @style/Widget.PhoneHub.Button（backgroundTint=?attr/colorPrimary、
 * textColor=#FF000000、圆角 26dp、minHeight 52dp）完全同一套色源，保证
 * 「Kotlin 动态建的按钮」和「XML 里的按钮」颜色一致。
 *
 * 保留 [primary] 形参只是为了不动那 60+ 处调用点；现在两态都走同一套实心样式
 * （原来「次级 = 深蓝灰面 + 浅色文字」的设计正是「浅底浅字看不清」的来源）。
 */
fun Button.applyDarkTheme(@Suppress("UNUSED_PARAMETER") primary: Boolean = false) {
    try {
        // 用主题的 colorPrimary（= #A9C7FF），**不用 AppBackground.accent**。
        //
        // 色源必须只有一个：XML 里的 <Button> 走全局 materialButtonStyle
        // （Widget.PhoneHub.Button 的 backgroundTint=?attr/colorPrimary），
        // XML 里显式带 style 的三个按钮也一样。之前这里用 accent，
        // 于是「用户选过青色主题 → 走 Kotlin 的按钮是青色、走 XML 的是浅蓝」，
        // 同屏两种底色（用户报的「按钮颜色不统一」就是这个）。
        // accent 的定位是「点击/选中反馈颜色」（底栏指示块、选中图标、主题色预览），
        // 不该拿来刷按钮底。
        val btnColor = themeColor(context, com.google.android.material.R.attr.colorPrimary, AppBackground.accent)

        // 只走 backgroundTintList 上色，**绝不动 background**。
        //
        // 这是唯一在 MaterialButton 和普通 Button 上都稳定的做法 —— XML 里的
        // Widget.PhoneHub.Button / .Tonal / .Outlined 就是 backgroundTint=?attr/colorPrimary
        // + textColor=#FF000000，实测渲染正常。
        //
        // ⚠️ 之前踩过的坑（用户报「一进入的那个连接按钮炸了」= 背景整片消失、只剩一行字）：
        //     backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)   // 先设透明 tint
        //     ...
        //     background = RippleDrawable(...)                                  // 再设背景
        //   设置 background 时系统会把「当前 tint」重新应用到新 drawable 上（SRC_IN），
        //   那个 TRANSPARENT 就把整个背景涂没了。顺序反过来也不行 —— tint 一旦落在
        //   drawable 上，再把 View 的 tint 设成 null 并不会把它清掉。
        //   所以正确做法是：不设 background，只设 tint。
        backgroundTintList = ColorStateList.valueOf(btnColor)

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

/**
 * 解析主题属性色（Button 扩展用）。
 *
 * styles.xml 里 colorPrimary 是字面色（`#ffa9c7ff`），此时 resolveAttribute 返回
 * resourceId==0、颜色在 data 里；如果是 `@color/xxx` 引用则要用 ContextCompat 取。
 * 两种都兜住，失败回退 [fallback]。
 */
private fun themeColor(c: android.content.Context, attr: Int, fallback: Int): Int {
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