package com.phonehub

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * 支持左右滑动切换页面的容器（**不跟手**）。
 *
 * 只做手势识别：抬手时若判定为一次左右滑，就通过 [onSwipe] 告诉宿主方向，
 * 页面切换完全交给宿主自己的转场动画（`switchTab(slide = true)`）。
 *
 * 只有 [swipeEnabled] 为 true、且这串手势**以水平位移为主**时才拦截。
 * 垂直滚动（ScrollView / ListView）照常由子 View 处理，不会被误吞；多指手势直接放行。
 */
class SwipeFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : FrameLayout(context, attrs, defStyle) {

    /** 是否允许左右滑动切换（只在首页/设置这两页之间开启）。 */
    var swipeEnabled: Boolean = false

    /** 手势完成回调：+1 向右滑（回首页），-1 向左滑（进设置）。 */
    var onSwipe: ((Int) -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    /** 触发切换的最小水平位移：比 touchSlop 大一截，避免轻蹭就翻页。 */
    private val minDistance = touchSlop * 3

    /** 水平位移必须是垂直位移的这么多倍，才算「左右滑」。 */
    private val horizontalBias = 1.6f

    private var downX = 0f
    private var downY = 0f
    private var swiping = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!swipeEnabled || ev.pointerCount > 1) {
            swiping = false
            return false
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                swiping = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (swiping) return true
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (abs(dx) > touchSlop && abs(dx) > abs(dy) * horizontalBias) {
                    swiping = true
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> swiping = false
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!swipeEnabled || ev.pointerCount > 1) {
            swiping = false
            return super.onTouchEvent(ev)
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_UP -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (swiping && abs(dx) > minDistance && abs(dx) > abs(dy) * horizontalBias) {
                    try {
                        onSwipe?.invoke(if (dx > 0) 1 else -1)
                    } catch (_: Exception) {
                        // 手势回调里抛异常会直接崩掉 Activity，这里兜住
                    }
                }
                swiping = false
            }
            MotionEvent.ACTION_CANCEL -> swiping = false
        }
        return true
    }
}