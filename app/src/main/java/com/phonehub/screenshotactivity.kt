package com.phonehub

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.media.MediaScannerConnection
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 截图 Activity（功能 5 双向截图）
 *
 * - 使用 MediaProjection 截图（无障碍/Root 不需要）
 * - 相册存一份
 * - 回传电脑（通过 ConnectionManager.sendFile）
 *
 * 注：MediaProjection 必须由用户授权，故本 Activity 为透明引导界面。
 */
class ScreenshotActivity : AppCompatActivity() {
    companion object {
        private const val TAG = "PHScreenshot"
        private const val REQ_MEDIA_PROJECTION = 5001
    }

    private var projectionManager: MediaProjectionManager? = null
    private var projection: MediaProjection? = null
    private var projectionService: ScreenCaptureService? = null
    //: 本次截图是**借用投屏服务缓存的授权**（不是自己申请来的）。
    //  ⚠️ 借来的投影**绝对不能 stop()** —— 一停就把正在进行的投屏也杀了，
    //     而且下次投屏又要重新授权。释放时只还 VirtualDisplay/ImageReader。
    private var borrowedHeldProjection = false
    // 提为成员：Activity 中途销毁（onDestroy）时兜底释放，避免 VirtualDisplay/ImageReader 泄漏
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null
    private var imageReader: android.media.ImageReader? = null
    private lateinit var container: LinearLayout
    private lateinit var hint: TextView
    private lateinit var progress: ProgressBar

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.parseColor("#cc000000"))
        }
        hint = TextView(this).apply {
            text = "正在请求截屏权限..."
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(0, 0, 0, 24)
        }
        progress = ProgressBar(this).apply {
            isIndeterminate = true
        }
        container.addView(hint)
        container.addView(progress)
        setContentView(container)

        projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (projectionManager == null) {
            hint.text = "当前设备不支持截屏"
            progress.visibility = View.GONE
            Handler(Looper.getMainLooper()).postDelayed({ finish() }, 1500)
            return
        }
        try {
            // ★ 2026-10-21 用户要求：**投屏授权过一次就复用**，不要每次都弹框。
            //   投屏服务把 MediaProjection 缓存在 heldProjection（进程级），
            //   有就直接借来截图；没有才走系统授权。
            val held = PhoneHubMirrorService.heldProjection
            if (held != null) {
                Log.i(TAG, "复用投屏已缓存的 MediaProjection 授权，不弹框")
                borrowedHeldProjection = true
                projection = held
                hint.text = "正在截图..."
                doScreenshot()
                return
            }
            Log.i(TAG, "没有可复用的投屏授权，请求系统截屏授权")
            startActivityForResult(projectionManager!!.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
        } catch (e: Exception) {
            Log.e(TAG, "createScreenCaptureIntent failed", e)
            finish()
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MEDIA_PROJECTION) {
            if (resultCode != Activity.RESULT_OK || data == null) {
                // 静默处理：权限被拒绝时不弹 Toast，直接退出
                finish()
                return
            }
            try {
                // 缓存 token 供后台静默截图复用（下次无需再弹授权界面）
                ConnectionManager.cacheMediaProjectionToken(resultCode, data)
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    // Android 10+ 同样要求先有 mediaProjection 类型前台服务，再创建投影。
                    ConnectionManager.attachScreenCaptureService(
                        this, resultCode, data,
                        onProjectionReady = {
                            if (!isFinishing && !isDestroyed) {
                                projectionService = ScreenCaptureService.instance
                                projection = projectionService?.acquireProjection(this)
                                if (projection != null) doScreenshot() else finish()
                            }
                        },
                        onFailure = { reason ->
                            Log.e(TAG, "初始化截图失败: $reason")
                            finish()
                        }
                    )
                } else {
                    projection = projectionManager?.getMediaProjection(resultCode, data)
                    doScreenshot()
                }
            } catch (e: SecurityException) {
                Log.e(TAG, "getMediaProjection failed", e)
                finish()
            }
        } else {
            finish()
        }
    }

    private fun doScreenshot() {
        try {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            val w = metrics.widthPixels
            val h = metrics.heightPixels
            val dpi = metrics.densityDpi

            // 通过 ImageReader 拿到一帧
            val ir = android.media.ImageReader.newInstance(w, h, android.graphics.PixelFormat.RGBA_8888, 2)
            imageReader = ir
            // 借来的投影不注册回调控件（同一个 MediaProjection 上反复注册会累积回调）
            if (!borrowedHeldProjection) {
                projection?.registerCallback(object : MediaProjection.Callback() {}, Handler(Looper.getMainLooper()))
            }
            val vd = projection?.createVirtualDisplay(
                "PhoneHubScreenshot", w, h, dpi,
                android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                ir.surface, null, null
            )
            virtualDisplay = vd
            if (vd == null) {
                ir.close()
                imageReader = null
                // 借来的授权用不了（例如系统要求 mediaProjection 前台服务）→ 退回弹框
                if (borrowedHeldProjection) {
                    fallbackToConsent()
                    return
                }
                releaseProjection()
                finish()
                return
            }

            ir.setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val planes = image.planes
                    val buffer = planes[0].buffer
                    val pixelStride = planes[0].pixelStride
                    val rowStride = planes[0].rowStride
                    val rowPadding = rowStride - pixelStride * w
                    val bmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
                    buffer.rewind()
                    bmp.copyPixelsFromBuffer(buffer)
                    val cropped = Bitmap.createBitmap(bmp, 0, 0, w, h)
                    // 原始全尺寸位图（含 rowPadding）用后即回收，避免峰值双份全屏位图导致 OOM
                    bmp.recycle()
                    onScreenshotCaptured(cropped)
                } catch (e: Exception) {
                    Log.e(TAG, "Image available handle failed", e)
                } finally {
                    image.close()
                    virtualDisplay?.release()
                    virtualDisplay = null
                    releaseProjection()
                    reader.close()
                    imageReader = null
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: RuntimeException) {
            Log.e(TAG, "doScreenshot failed", e)
            // 借来的授权用不了 → 退回正常授权流程，别直接失败
            if (borrowedHeldProjection) {
                fallbackToConsent()
                return
            }
            releaseProjection()
            finish()
        }
    }

    private fun onScreenshotCaptured(bmp: Bitmap) {
        try {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            val pngName = "screenshot_${ts}.png"
            val jpgName = "screenshot_${ts}.jpg"

            // 1. 相册存一份（PNG 高清）
            saveToGallery(bmp, pngName)

            // 2. 写入临时文件（JPEG 压缩，传输体积缩小 80-90%），回传电脑
            val outFile = File(getExternalFilesDir(null), jpgName)
            FileOutputStream(outFile).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
            }
            ConnectionManager.sendFile(outFile)
            // 静默截图：不弹 Toast，避免 Activity finish 后 Toast 崩溃
        } catch (e: Exception) {
            Log.e(TAG, "onScreenshotCaptured failed", e)
        } finally {
            // 截图位图用后回收
            if (!bmp.isRecycled) bmp.recycle()
            // 延迟 finish，确保 ImageReader 回调中的资源全部释放完毕
            Handler(Looper.getMainLooper()).postDelayed({ finish() }, 100)
        }
    }

    private fun saveToGallery(bmp: Bitmap, fileName: String) {
        try {
            // 确保 Pictures/Computer 目录存在
            val computerDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Computer")
            if (!computerDir.exists()) {
                computerDir.mkdirs()
            }
            val resolver = contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Computer")
            }
            val uri: Uri? = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            uri?.let {
                resolver.openOutputStream(it)?.use { os ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, os)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "saveToGallery failed", e)
        }
    }

    /**
     * 归还截图对投影的使用权；旧系统仍由 Activity 直接停止实例。
     *
     * ⚠️ 若引用是借来的投屏授权（[borrowedHeldProjection]），**绝不能 stop**：
     *    一停会把正在进行的投屏一起杀掉，而且下次投屏又要重新授权。
     *    这种情况只清掉本类的引用，VirtualDisplay / ImageReader 由调用方释放。
     */
    private fun releaseProjection() {
        if (borrowedHeldProjection) {
            borrowedHeldProjection = false
            projection = null
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            projectionService?.releaseProjection(this)
            projectionService = null
        } else {
            try { projection?.stop() } catch (_: RuntimeException) {}
        }
        projection = null
    }

    /**
     * 复用投屏授权失败 → 退回正常的系统授权流程。
     *
     * 典型原因：Android 10+ 要求调用方有 `mediaProjection` 类型的前台服务在跑，
     * 而投屏已停、前台服务也没了 → `createVirtualDisplay` 抛 SecurityException。
     * 这种情况下让用户重新点一次授权框，比直接失败好。
     */
    private fun fallbackToConsent() {
        borrowedHeldProjection = false
        projection = null
        try {
            hint.text = "需要截屏权限..."
            startActivityForResult(projectionManager!!.createScreenCaptureIntent(), REQ_MEDIA_PROJECTION)
        } catch (e: Exception) {
            Log.e(TAG, "fallback createScreenCaptureIntent failed", e)
            finish()
        }
    }

    override fun onDestroy() {
        releaseProjection()
        // 兜底释放：回调未触达就被销毁时，保证 VirtualDisplay/ImageReader 不泄漏
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
        super.onDestroy()
    }
}
