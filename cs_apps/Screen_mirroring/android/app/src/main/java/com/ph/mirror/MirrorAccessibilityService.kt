package com.ph.mirror

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.provider.Settings
import android.util.Log

/**
 * 无障碍服务：反向控制的触摸注入通道。
 *
 * App 没有系统权限不能直接注入触摸事件，唯一合法途径是无障碍服务的
 * dispatchGesture()（需要在系统设置里手动开启本服务）。
 * PC 端预览上点鼠标 → 命令经上传响应捎带到手机 → 这里在真实屏幕坐标
 * 注入一次短按，同时由 MirrorService 的悬浮窗标记点击位置。
 */
class MirrorAccessibilityService : AccessibilityService() {
    companion object {
        private const val TAG = "MirrorAcc"

        @Volatile
        var instance: MirrorAccessibilityService? = null
            private set

        fun isServiceEnabled(ctx: Context): Boolean {
            return try {
                val enabled = Settings.Secure.getString(
                    ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
                val id = "${ctx.packageName}/${MirrorAccessibilityService::class.java.name}"
                enabled.contains(id)
            } catch (e: Exception) { false }
        }

        /** 在真实屏幕坐标 (x,y) 注入一次短按。无障碍未开启时返回 false。 */
        fun tap(x: Float, y: Float): Boolean {
            val svc = instance ?: return false
            return try {
                val path = Path().apply {
                    moveTo(x, y)
                    lineTo(x, y)   // 必须带 lineTo：零长度路径（只有 moveTo 的点）
                                   // 在很多 ROM（尤其 EMUI）上会被系统直接丢弃，
                                   // dispatchGesture 返回 true 但手势根本不执行
                }
                val stroke = GestureDescription.StrokeDescription(path, 0, 100)
                svc.dispatchGesture(
                    GestureDescription.Builder().addStroke(stroke).build(),
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            MirrorLog.i(TAG, "tap 已执行")
                        }
                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            MirrorLog.w(TAG, "tap 被系统取消")
                        }
                    }, null)
            } catch (e: Throwable) {
                MirrorLog.w(TAG, "注入点击失败: ${e.message}")
                false
            }
        }

        /** 注入一次从 (x1,y1) 到 (x2,y2) 的直线滑动，时长 ms。 */
        fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean {
            val svc = instance ?: return false
            return try {
                val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
                val stroke = GestureDescription.StrokeDescription(path, 0, ms)
                svc.dispatchGesture(
                    GestureDescription.Builder().addStroke(stroke).build(), null, null)
            } catch (e: Throwable) {
                MirrorLog.w(TAG, "注入滑动失败: ${e.message}")
                false
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        MirrorLog.i(TAG, "connected")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {}
    override fun onInterrupt() {}
}
