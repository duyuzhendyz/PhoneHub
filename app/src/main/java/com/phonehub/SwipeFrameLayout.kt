package com.phonehub

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * 支持左右滑动切换页面的容器（**跟手拖动**）。
 *
 * 手势识别与之前相同：只有 [swipeEnabled] 为 true、且这串手势**以水平位移为主**时才拦截，
 * 垂直滚动（ScrollView / ListView）照常由子 View 处理；多指手势直接放行。
 *
 * 区别在拦截之后的报告方式：
 *   1. 判定成立的那一刻回调 [onDragStart]（宿主把两页摆到位，准备跟手）；
 *   2. 之后每个 MOVE 回调 [onDrag]（宿主按 dx 实时平移两页）；
 *   3. 抬手回调 [onDragEnd]（宿主按位移/速度决定切页还是弹回）；
 *      被系统或子控件打断则回调 [onDragCancel]（宿主弹回原位）。
 *
 * 只设置了 [onSwipe]（如引导页）时，行为与旧版完全一致：抬手判定成功才通知一次方向。
 */
class SwipeFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : FrameLayout(context, attrs, defStyle) {

    /** 是否允许左右滑动切换（只在首页/设置这两页之间开启）。 */
    var swipeEnabled: Boolean = false

    /** 手势完成回调：+1 向右滑（回首页），-1 向左滑（进设置）。无跟手回调时走这条老路径。 */
    var onSwipe: ((Int) -> Unit)? = null

    /** 跟手开始：本串手势已判定为左右滑，[dir] +1 向右 / -1 向左（宿主据此挑目标页）。 */
    var onDragStart: ((Int) -> Unit)? = null

    /** 跟手进行中：[dx] = 相对按下点的水平位移（px，右滑为正）。 */
    var onDrag: ((Float) -> Unit)? = null

    /** 抬手：[dx] 总位移（px），[velocityPxSec] 水平甩动速度（px/s，右滑为正）。 */
    var onDragEnd: ((Float, Float) -> Unit)? = null

    /** 手势被打断（多指 / 系统 CANCEL）：宿主把页面弹回原位。 */
    var onDragCancel: (() -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    /** 触发切换的最小水平位移：比 touchSlop 大一点即可（用户要「更跟手」），避免极轻蹭就翻页。 */
    private val minDistance = touchSlop * 2

    /** 水平位移必须是垂直位移的这么多倍，才算「左右滑」。
     *  之前 1.6 太「钝」，用户反映灵敏度低 —— 降到 1.0：只要横向比纵向多就翻页，
     *  但仍能区分竖向滚动（竖向多时不会误翻）。 */
    private val horizontalBias = 1.0f

    private var downX = 0f
    private var downY = 0f
    private var swiping = false

    /** 本次手势是否已经通知过 onDragStart（一个手势只通知一次）。 */
    private var dragNotified = false

    /** 速度采样：最近一次 MOVE 的坐标与时刻，抬手时用它算甩动速度。 */
    private var lastMoveX = 0f
    private var lastMoveT = 0L

    /** 本次手势起点落在「自己消费横向拖动」的控件上（拖动条等），整串手势都让给它。 */
    private var blockedByChild = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!swipeEnabled || ev.pointerCount > 1) {
            // 多指落下时若正在跟手，当作打断处理（宿主弹回），别把页面晾在半路
            if (swiping && ev.pointerCount > 1) cancelDrag()
            swiping = false
            return false
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                lastMoveX = ev.x
                lastMoveT = ev.eventTime
                swiping = false
                dragNotified = false
                // 起点压在拖动条 / 横向滚动容器上时，这串手势归它们自己处理。
                // 否则在设置页拖 SeekBar，水平位移会被这里当成翻页，直接切走页面。
                blockedByChild = wantsHorizontalDrag(hitChild(this, ev.x, ev.y))
            }
            MotionEvent.ACTION_MOVE -> {
                if (blockedByChild) return false
                if (swiping) {
                    notifyDragStart(ev)
                    return true
                }
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (abs(dx) > touchSlop && abs(dx) > abs(dy) * horizontalBias) {
                    swiping = true
                    notifyDragStart(ev)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                swiping = false
                blockedByChild = false
            }
        }
        return false
    }

    /** 判定成立时通知宿主跟手开始（一个手势只通知一次），并补记速度采样。 */
    private fun notifyDragStart(ev: MotionEvent) {
        lastMoveX = ev.x
        lastMoveT = ev.eventTime
        if (dragNotified) return
        dragNotified = true
        try {
            onDragStart?.invoke(if (ev.x - downX > 0) 1 else -1)
        } catch (_: Exception) {
            // 手势回调里抛异常会直接崩掉 Activity，这里兜住
        }
    }

    private fun cancelDrag() {
        if (!dragNotified) return
        try {
            onDragCancel?.invoke()
        } catch (_: Exception) {
        }
        dragNotified = false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!swipeEnabled || ev.pointerCount > 1 || blockedByChild) {
            if (swiping) cancelDrag()
            swiping = false
            return super.onTouchEvent(ev)
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (swiping) {
                    lastMoveX = ev.x
                    lastMoveT = ev.eventTime
                    try {
                        onDrag?.invoke(ev.x - downX)
                    } catch (_: Exception) {
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (swiping && dragNotified) {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    if (onDragEnd != null) {
                        // 跟手路径：宿主按位移/速度决定切页还是弹回
                        val dt = (ev.eventTime - lastMoveT).coerceAtLeast(1L)
                        val velocity = (ev.x - lastMoveX) / dt * 1000f
                        try {
                            onDragEnd?.invoke(dx, velocity)
                        } catch (_: Exception) {
                        }
                    } else if (abs(dx) > minDistance && abs(dx) > abs(dy) * horizontalBias) {
                        // 老路径（引导页）：只在抬手时通知一次方向
                        try {
                            onSwipe?.invoke(if (dx > 0) 1 else -1)
                        } catch (_: Exception) {
                        }
                    }
                }
                swiping = false
                dragNotified = false
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelDrag()
                swiping = false
                blockedByChild = false
            }
        }
        return true
    }

    /**
     * 找出 [x],[y]（本容器坐标）落在哪个子 View 上，用于判断手势起点。
     * 递归到最深的那个可见子 View。
     */
    private fun hitChild(parent: android.view.ViewGroup, x: Float, y: Float): View? {
        for (i in parent.childCount - 1 downTo 0) {
            val c = parent.getChildAt(i)
            if (c.visibility != View.VISIBLE) continue
            val l = c.left.toFloat()
            val t = c.top.toFloat()
            if (x >= l && x < l + c.width && y >= t && y < t + c.height) {
                if (c is android.view.ViewGroup) {
                    // 进入子容器时把点换算到它的内容坐标：减去 left/top，再加上它自己的滚动偏移。
                    // 少了 scrollX/scrollY 这一步，页面（ScrollView）滚动过之后就会命中错位。
                    hitChild(c, x - l + c.scrollX, y - t + c.scrollY)?.let { return it }
                }
                return c
            }
        }
        return null
    }

    /**
     * 从命中的子 View 往上找（直到本容器），看它是不是「自己消费横向拖动」的控件。
     *
     * 覆盖：SeekBar / RatingBar（AbsSeekBar）、横向滚动容器、ViewPager 系列。
     * 这些控件上的水平拖动必须让给它们，不能被翻页手势吞掉。
     */
    private fun wantsHorizontalDrag(v: View?): Boolean {
        var cur = v
        while (cur != null && cur !== this) {
            if (cur is android.widget.AbsSeekBar ||
                cur is android.widget.HorizontalScrollView ||
                cur.javaClass.name.contains("ViewPager")
            ) return true
            cur = cur.parent as? View
        }
        return false
    }
}
