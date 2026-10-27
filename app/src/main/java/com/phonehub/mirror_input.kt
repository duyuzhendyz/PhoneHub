package com.phonehub



import com.phonehub.PhoneHubMirrorService.Companion.TAG
import com.phonehub.PhoneHubMirrorService.FramePacket
import com.phonehub.PhoneHubMirrorService.TileMeta
import com.phonehub.PhoneHubMirrorService.PcSender
import com.phonehub.PhoneHubMirrorService.AudioChunk
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.Manifest
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

    internal fun PhoneHubMirrorService.ctrlReady(): Boolean {
        return PhoneHubAccessibilityService.instance != null &&
            android.provider.Settings.canDrawOverlays(this)
    }

    /**
     * 解析 PC 响应里捎带的命令并执行。
     * PC 把待执行命令排在 /upload、/audio 的响应里带回（延迟 ≤ 一帧间隔）。
     */
    internal fun PhoneHubMirrorService.execRemoteCmds(body: ByteArray?) {
        if (body == null || body.size < 8) return
        try {
            val s = String(body, Charsets.UTF_8)
            if (!s.contains("\"cmds\"")) return
            val arr = org.json.JSONObject(s).optJSONArray("cmds") ?: return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val offx = o.optInt("offx", 0)
                val offy = o.optInt("offy", 0)
                when (o.optString("type")) {
                    "tap" -> handleRemoteTap(
                        o.optDouble("fx", -1.0).toFloat(),
                        o.optDouble("fy", -1.0).toFloat(),
                        offx, offy
                    )
                    "swipe" -> handleRemoteSwipe(
                        o.optDouble("fx1", -1.0).toFloat(),
                        o.optDouble("fy1", -1.0).toFloat(),
                        o.optDouble("fx2", -1.0).toFloat(),
                        o.optDouble("fy2", -1.0).toFloat(),
                        o.optInt("ms", 300), offx, offy
                    )
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** 归一化坐标 (0..1，相对镜像画面) → 真实屏幕坐标：悬浮标记 + 无障碍注入点击 */
    internal fun PhoneHubMirrorService.handleRemoteTap(fx: Float, fy: Float, offx: Int = 0, offy: Int = 0) {
        if (fx.isNaN() || fy.isNaN()) return
        val dm = realScreenSize()
        val x = (fx.coerceIn(0f, 1f) * dm.first).toInt() + offx
        val y = (fy.coerceIn(0f, 1f) * dm.second).toInt() + offy
        showTapMarker(x.toFloat(), y.toFloat())
        // 主工程的无障碍服务由 PhoneHubAccessibilityService 提供（原参考工程是自带的
        // MirrorAccessibilityService，已废掉，全 app 只保留一个无障碍服务）
        val acc = PhoneHubAccessibilityService.instance
        if (acc == null) {
            Log.w(TAG, "点击注入失败：无障碍服务未开启（设置→辅助功能→PhoneHub）")
            sendResult("点击注入失败：请开启 PhoneHub 无障碍服务")
        } else {
            acc.performTap(x.toFloat(), y.toFloat())
        }
    }

    /** 归一化起止坐标 → 真实屏幕坐标：标记起止点 + 无障碍注入直线滑动 */
    internal fun PhoneHubMirrorService.handleRemoteSwipe(fx1: Float, fy1: Float, fx2: Float, fy2: Float,
                                  ms: Int, offx: Int = 0, offy: Int = 0) {
        if (fx1.isNaN() || fy1.isNaN() || fx2.isNaN() || fy2.isNaN()) return
        val dm = realScreenSize()
        val x1 = (fx1.coerceIn(0f, 1f) * dm.first).toInt() + offx
        val y1 = (fy1.coerceIn(0f, 1f) * dm.second).toInt() + offy
        val x2 = (fx2.coerceIn(0f, 1f) * dm.first).toInt() + offx
        val y2 = (fy2.coerceIn(0f, 1f) * dm.second).toInt() + offy
        showTapMarker(x1.toFloat(), y1.toFloat())
        mainHandler.postDelayed({ showTapMarker(x2.toFloat(), y2.toFloat()) }, ms.toLong().coerceAtMost(3000))
        val acc = PhoneHubAccessibilityService.instance
        if (acc == null) {
            Log.w(TAG, "滑动注入失败：无障碍服务未开启（设置→辅助功能→PhoneHub）")
            sendResult("滑动注入失败：请开启 PhoneHub 无障碍服务")
        } else {
            acc.performSwipe(
                x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(),
                ms.toLong().coerceIn(150, 3000))
        }
    }

    /** 悬浮窗标记点击位置：绿色圆圈闪现 ~450ms（需悬浮窗权限） */
    internal fun PhoneHubMirrorService.showTapMarker(x: Float, y: Float) {
        mainHandler.post {
            try {
                val wm = applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val size = 56
                val v = android.view.View(this).apply {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(0x3300E676)
                        setStroke(4, 0xFF7BD88F.toInt())
                    }
                }
                val lp = android.view.WindowManager.LayoutParams(
                    size, size,
                    android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    android.graphics.PixelFormat.TRANSLUCENT
                )
                lp.gravity = android.view.Gravity.TOP or android.view.Gravity.START
                // ⚠️ 必须加这两个 flag，否则 (x, y) 的原点不是屏幕左上角：
                // TYPE_APPLICATION_OVERLAY 默认被系统栏内缩（状态栏/导航栏），
                // 于是绿圈会比真实注入点**低一个状态栏的高度** —— 看起来就是"点击位置有偏移"，
                // 但实际 dispatchGesture 用的是真实屏幕坐标、点的位置是对的。
                // 加上之后绿圈和注入点才在同一个坐标系里，能直接对照。
                lp.flags = lp.flags or
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                lp.x = (x - size / 2).toInt().coerceAtLeast(0)
                lp.y = (y - size / 2).toInt().coerceAtLeast(0)
                wm.addView(v, lp)
                mainHandler.postDelayed({
                    try { wm.removeView(v) } catch (_: Throwable) {}
                }, 450)
            } catch (e: Throwable) {
                Log.w(TAG, "悬浮标记失败: ${e.message}")
            }
        }
    }
