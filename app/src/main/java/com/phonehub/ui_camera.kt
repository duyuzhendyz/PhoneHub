package com.phonehub


import com.phonehub.MainActivity.UrlHistoryItem
import com.phonehub.MainActivity.PageDrag
import com.phonehub.MainActivity.FuncInfo
import com.phonehub.MainActivity.RevealSnapshot
import com.phonehub.MainActivity.SlideSnapshot
import com.phonehub.MainActivity.FileHistoryItem
import com.phonehub.MainActivity.BrushOp
import com.phonehub.MainActivity.ArrowOp
import com.phonehub.MainActivity.RectOp
import com.phonehub.MainActivity.TextOp
import com.phonehub.MainActivity.MosaicOp
import com.phonehub.MainActivity.PcAudioBridge
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.CountDownTimer
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebSettings
import android.webkit.JavascriptInterface
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.util.Log
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.text.Editable
import android.content.res.Configuration
import java.net.HttpURLConnection
import java.net.URL
import android.text.InputType
import android.text.TextWatcher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.drawerlayout.widget.DrawerLayout
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.Manifest
import android.graphics.Typeface
import com.phonehub.livemap.SyncApi
import com.phonehub.livemap.TrackService
import com.phonehub.livemap.TrackViewActivity
import java.util.Calendar

    internal fun MainActivity.getCameraView(): View {
        val v = LayoutInflater.from(this).inflate(R.layout.page_camera, null)
        val btnStart = v.findViewById<Button>(R.id.btnCameraStart)
        val btnSwitch = v.findViewById<Button>(R.id.btnCameraSwitch)
        // btnPcCam was removed per M12/S8c
        btnStart?.applyDarkTheme()
        btnSwitch?.applyDarkTheme()

        val status = v.findViewById<TextView>(R.id.cameraStatus)
        val previewView = v.findViewById<androidx.camera.view.PreviewView>(R.id.cameraPreview)
        cameraPreviewView = previewView
        
        // 设置按钮初始文本 per S8c
        btnStart?.text = "启动推流"

        // S8b: 初始化摄像头ImageView用于显示电脑摄像头画面
        val pcCameraImg = android.widget.ImageView(this)
        pcCameraImg.id = View.generateViewId()
        pcCameraImg.layoutParams = android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
        pcCameraImg.visibility = android.view.View.GONE
        // 添加到根布局
        if (v is android.view.ViewGroup) {
            v.addView(pcCameraImg)
        }
        cameraImageView = pcCameraImg

        btnStart?.setOnClickListener {
            if (cameraPreviewRunning) {
                stopCameraPush()
            } else {
                startCameraPush()
            }
        }

        // S8c: 长按按钮弹出菜单，包含电脑摄像头控制选项
        btnStart?.setOnLongClickListener {
            showCameraControlPopup()
            true
        }

        // 摄像头推流命令的接收器已提到全局（onCreate 里收集）。
        // 原先挂在这里 → 手机没打开过本页就收不到电脑端的 camera_start，
        // 于是「电脑端主动查看手机摄像头」永远不生效。

        // 本地切换摄像头
        fun doSwitchCamera() {
            cameraLensFacing = when (cameraLensFacing) {
                androidx.camera.core.CameraSelector.LENS_FACING_BACK ->
                    androidx.camera.core.CameraSelector.LENS_FACING_FRONT
                else -> androidx.camera.core.CameraSelector.LENS_FACING_BACK
            }
            // Restart preview to apply new lens facing
            if (cameraPreviewRunning && cameraInstance != null) {
                stopCameraPreview()
                startCameraPreview(CAMERA_TARGET_W, CAMERA_TARGET_H, previewView)
            }
            status.text = "镜头已切换: ${if (cameraLensFacing == androidx.camera.core.CameraSelector.LENS_FACING_BACK) "后置" else "前置"}"
        }

        btnSwitch?.setOnClickListener { doSwitchCamera() }

        // Removed btnCameraStop (分享相机画面 button) per M12/S8c

        // 电脑摄像头帧的显示统一由全局那个收集器负责（见 onCreate 里
        // lifecycleScope.launch(Dispatchers.IO) { ConnectionManager.pcCameraFrame.collect ... }）。
        // 这里原先又挂了一个收集器，而且跑在主线程上 decodeByteArray —— 同一帧被解码两次，
        // 其中一次还卡界面线程（电脑摄像头 10fps 时明显掉帧）。已删除，避免重复解码与主线程解码。

        return v

    }

    // ============================== S8c: 摄像头控制弹窗 ==============================

    /**
     * S8c: 弹出摄像头控制对话框，包含电脑摄像头启动/停止选项
     */
    internal fun MainActivity.showCameraControlPopup() {
        // 需求：长按「启动推流」弹出的窗口按当前主题规范修正。
        // 用 MaterialAlertDialogBuilder + ThemeOverlay.Material3，跟随主题（原来是 AppCompat 默认对话框）。
        val builder = com.google.android.material.dialog.MaterialAlertDialogBuilder(
            this, com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog
        )
        builder.setTitle("摄像头选项")
        builder.setNegativeButton("取消", null)

        // 动态创建列表项：电脑摄像头推流 启动/停止（按当前状态显示，去掉 emoji）
        val pcCamRunning = ConnectionManager.isPcCameraPolling()
        val options = arrayOf(
            if (pcCamRunning) "停止电脑摄像头推流" else "启动电脑摄像头推流"
        )
        
        builder.setItems(options) { _, which ->
            when (which) {
                0 -> if (pcCamRunning) stopPcCameraPush() else startPcCameraPush()
            }
        }

        val dialog = builder.create()
        // 设置深色主题
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(resolveAttrColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)))
        dialog.show()
    }

    /**
     * 启动CameraX摄像头预览并开始推流
     */
    internal fun MainActivity.startCameraPreview(width: Int, height: Int, previewView: androidx.camera.view.PreviewView) {
        val self: MainActivity = this
        if (cameraPreviewRunning) {
            stopCameraPreview()
        }

        val futureProvider = androidx.camera.lifecycle.ProcessCameraProvider.getInstance(this)
        // 必须使用主线程Executor，bindToLifecycle 标注了 @MainThread
        futureProvider.addListener({
            cameraProvider = futureProvider.get()

            val resolutionSelector = androidx.camera.core.resolutionselector.ResolutionSelector.Builder()
                .setResolutionStrategy(androidx.camera.core.resolutionselector.ResolutionStrategy(
                    android.util.Size(width, height),
                    androidx.camera.core.resolutionselector.ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                ))
                .build()

            val preview = androidx.camera.core.Preview.Builder()
                .setResolutionSelector(resolutionSelector)
                .build()

            val imageAnalyzer = androidx.camera.core.ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setOutputImageFormat(androidx.camera.core.ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(androidx.camera.core.ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            cameraExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
            imageAnalyzer.setAnalyzer(cameraExecutor!!,
                object : androidx.camera.core.ImageAnalysis.Analyzer {
                    internal var frameCount = 0L
                    internal var lastFrameTime = 0L
                    internal var localFrameTimeoutRunnable: Runnable? = null
                    override fun analyze(image: androidx.camera.core.ImageProxy) {
                        frameCount++
                        // 跳帧：每 2 帧处理 1 帧（原来是每 3 帧 1 帧，配合分辨率下调后
                        // 单帧成本已降下来，这里就不用砍那么狠了，观感更跟手）
                        if (frameCount % 2 != 0L) {
                            image.close()
                            return
                        }
                        try {
                            val plane = image.planes[0]
                            val buffer = plane.buffer
                            val pixelStride = plane.pixelStride
                            val rowStride = plane.rowStride
                            val rowPadding = rowStride - pixelStride * image.width

                            val rawBitmap = if (rowPadding == 0) {
                                android.graphics.Bitmap.createBitmap(
                                    image.width, image.height,
                                    android.graphics.Bitmap.Config.ARGB_8888
                                ).also {
                                    buffer.rewind()
                                    it.copyPixelsFromBuffer(buffer)
                                }
                            } else {
                                val paddedWidth = image.width + rowPadding / pixelStride
                                val padded = android.graphics.Bitmap.createBitmap(
                                    paddedWidth, image.height,
                                    android.graphics.Bitmap.Config.ARGB_8888
                                )
                                buffer.rewind()
                                padded.copyPixelsFromBuffer(buffer)
                                android.graphics.Bitmap.createBitmap(padded, 0, 0, image.width, image.height).also {
                                    padded.recycle()
                                }
                            }

                            val rotation = image.imageInfo.rotationDegrees
                            val needMirror = cameraLensFacing == androidx.camera.core.CameraSelector.LENS_FACING_FRONT
                            val orientedBitmap = if (rotation != 0 || needMirror) {
                                val matrix = android.graphics.Matrix()
                                if (rotation != 0) matrix.postRotate(rotation.toFloat())
                                if (needMirror) matrix.postScale(-1f, 1f)
                                android.graphics.Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true).also {
                                    if (it !== rawBitmap) rawBitmap.recycle()
                                }
                            } else {
                                rawBitmap
                            }

                            val baos = java.io.ByteArrayOutputStream()
                            orientedBitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, baos)
                            val jpegData = baos.toByteArray()
                            // 异步发送，避免阻塞分析线程。加「单飞」闸门：上一帧还没传完就丢掉本帧，
                            // 宁可掉帧也不让请求堆积 —— 堆积会让画面延迟持续累积（越看越滞后）。
                            if (cameraUploadInFlight.compareAndSet(false, true)) {
                                lifecycleScope.launch(Dispatchers.IO) {
                                    try {
                                        ConnectionManager.sendFrameToPc(jpegData, type = "camera")
                                    } finally {
                                        cameraUploadInFlight.set(false)
                                    }
                                }
                            }
                            orientedBitmap.recycle()
                            // 本地摄像头帧超时检测：2秒无新帧则停止推流
                            lastFrameTime = System.currentTimeMillis()
                            localFrameTimeoutRunnable?.let { frameTimeoutHandler.removeCallbacks(it) }
                            localFrameTimeoutRunnable = Runnable {
                                if (cameraPreviewRunning) {
                                    stopCameraPreview()
                                    // 这里原本误发 mirror_stop（会顺带把投屏状态搞乱），应为 camera_stop
                                    ConnectionManager.sendMediaCommand("camera_stop")
                                    runOnUiThread {
                                        pageCache[9]?.findViewById<Button>(R.id.btnCameraStart)?.text = "启动推流"
                                        pageCache[9]?.findViewById<TextView>(R.id.cameraStatus)?.text = "摄像头已断开"
                                    }
                                }
                            }.also { frameTimeoutHandler.postDelayed(it, 2000) }
                        } catch (e: Exception) {
                            // ignore
                        } finally {
                            image.close()
                        }
                    }
                }
            )

            val cameraSelector = androidx.camera.core.CameraSelector.Builder()
                .requireLensFacing(cameraLensFacing)
                .build()

            preview.setSurfaceProvider(previewView.surfaceProvider)

            cameraInstance = cameraProvider?.bindToLifecycle(
                self,
                cameraSelector,
                preview,
                imageAnalyzer
            )
            cameraPreviewRunning = true
        }, androidx.core.content.ContextCompat.getMainExecutor(this))
    }

    /**
     * 停止摄像头预览和推流
     */
    internal fun MainActivity.stopCameraPreview() {
        cameraPreviewRunning = false
        cameraProvider?.unbindAll()
        cameraProvider = null
        cameraInstance = null
        cameraExecutor?.shutdown()
        cameraExecutor = null
        // 清理超时回调
        frameTimeoutHandler.removeCallbacksAndMessages(null)
        mirrorFrameTimeoutRunnable = null
        cameraFrameTimeoutRunnable = null
    }

    /**
     * 切换前后摄像头
     */
    internal fun MainActivity.switchCameraLens() {
        cameraLensFacing = if (cameraLensFacing == androidx.camera.core.CameraSelector.LENS_FACING_BACK) {
            androidx.camera.core.CameraSelector.LENS_FACING_FRONT
        } else {
            androidx.camera.core.CameraSelector.LENS_FACING_BACK
        }
        // 重新启动会自动切换
    }

    /**
     * S8a: 启动手机摄像头推流（持续发送画面给电脑）
     */
    internal fun MainActivity.startCameraPush() {
        if (cameraPreviewRunning) return
        // CameraX 预览视图存在于页面中
        cameraPreviewView?.let { startCameraPreview(CAMERA_TARGET_W, CAMERA_TARGET_H, it) }
        runOnUiThread { 
            pageCache[9]?.findViewById<Button>(R.id.btnCameraStart)?.text = "停止推流"
            pageCache[9]?.findViewById<TextView>(R.id.cameraStatus)?.text = "摄像头推流中..."
        }
    }

    /**
     * S8a: 停止摄像头推流
     */
    internal fun MainActivity.stopCameraPush() {
        if (!cameraPreviewRunning) return
        stopCameraPreview()
        runOnUiThread { 
            pageCache[9]?.findViewById<Button>(R.id.btnCameraStart)?.text = "启动推流"
            pageCache[9]?.findViewById<TextView>(R.id.cameraStatus)?.text = "摄像头已停止"
        }
        ConnectionManager.sendMediaCommand("camera_stop")
    }

    /**
     * S8b: 启动电脑摄像头推流（请求PC开始推送摄像头画面到手机）
     */
    internal fun MainActivity.startPcCameraPush() {
        ConnectionManager.startPcCameraPush()
        ConnectionManager.startPcCameraPolling()
        runOnUiThread { 
            pageCache[9]?.findViewById<TextView>(R.id.cameraStatus)?.text = "电脑摄像头连接中..."
        }
    }

    /**
     * S8b: 停止电脑摄像头推流
     */
    internal fun MainActivity.stopPcCameraPush() {
        ConnectionManager.stopPcCameraPush()
        ConnectionManager.stopPcCameraPolling()
        runOnUiThread { 
            pageCache[9]?.findViewById<TextView>(R.id.cameraStatus)?.text = "电脑摄像头已停止"
            cameraImageView?.visibility = View.GONE
        }
    }

    /**
     * 执行摄像头切换（类级方法，可供全局 cameraSwitchRequest 收集器调用）
     * @param isStreaming 当前是否正在推流
     */
    internal fun MainActivity.performCameraSwitch(@Suppress("UNUSED_PARAMETER") isStreaming: Boolean) {
        // 无论当前是否在推流，都切换镜头方向
        switchCameraLens()
        if (cameraPreviewRunning) {
            // 正在推流：停止当前预览，用新镜头重新启动。
            // **必须隔一小会儿再重启**：CameraX 的 unbind 是异步收尾的，解绑还没落定就立刻
            // bind 新镜头，常常静默失败（表现就是"点了切换但画面没变"）。300ms 足够，
            // 又不至于让用户觉得切换很慢。
            stopCameraPreview()
            val view = cameraPreviewView
            if (view != null) {
                view.postDelayed({
                    try {
                        if (cameraPreviewRunning || pageCache[9] != null) {
                            startCameraPreview(CAMERA_TARGET_W, CAMERA_TARGET_H, view)
                        }
                    } catch (e: Exception) {
                        LogUtil.scrE("[相机] 切换后重启预览失败", e)
                    }
                }, 300)
            }
        }
        val facing = if (cameraLensFacing == androidx.camera.core.CameraSelector.LENS_FACING_BACK) "back" else "front"
        ConnectionManager.sendCameraSwitch(facing)
        Toast.makeText(this, "Switched to $facing camera", Toast.LENGTH_SHORT).show()
    }

    // ============================== 通知 ==============================
