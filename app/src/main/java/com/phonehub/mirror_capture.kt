package com.phonehub



import com.phonehub.PhoneHubMirrorService.Companion.TAG
import com.phonehub.PhoneHubMirrorService.Companion.ACTION_APPLY_SETTINGS
import com.phonehub.PhoneHubMirrorService.Companion.ECO_MAX_BPS
import com.phonehub.PhoneHubMirrorService.Companion.INITIAL_MAX_BPS
import com.phonehub.PhoneHubMirrorService.Companion.NO_FRAME_NOTICE_MS
import com.phonehub.PhoneHubMirrorService.Companion.MODE_AUDIO_ONLY
import com.phonehub.PhoneHubMirrorService.Companion.MODE_VIDEO_ONLY
import com.phonehub.PhoneHubMirrorService.Companion.isCaptureVideo
import com.phonehub.PhoneHubMirrorService.Companion.mirrorMode
import com.phonehub.PhoneHubMirrorService.Companion.pendingResultCode
import com.phonehub.PhoneHubMirrorService.Companion.pendingResultData
import com.phonehub.PhoneHubMirrorService.Companion.heldProjection
import com.phonehub.PhoneHubMirrorService.Companion.setQualityLevel
import com.phonehub.PhoneHubMirrorService.Companion.setEcoTier
import com.phonehub.core.model.FramePacket
import com.phonehub.core.model.TileMeta
import com.phonehub.PhoneHubMirrorService.PcSender
import com.phonehub.core.model.AudioChunk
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

    /** 常驻通知里的投屏状态文案 */
    internal fun PhoneHubMirrorService.mirrorStatusText(): String =
        if (senders.isEmpty()) "投屏已就绪（未连接电脑）"
        else "正在向 ${senders.size} 台电脑发送画面帧: ${senders.joinToString("、") { it.ip }}"

    internal fun PhoneHubMirrorService.startMirror() {
        if (isRunning) return

        val resultCode = pendingResultCode
        val resultData = pendingResultData
        if (resultData == null) {
            LogUtil.scrE("[投屏][MIR] 没有 MediaProjection 授权，无法开始投屏")
            sendResult("请先授权屏幕录制（点击'开始投屏录制'）")
            return
        }

        isRunning = true
        okCount = 0
        failCount = 0
        capturedCount = 0
        droppedCount = 0
        lastOkSnapshot = 0
        lastOkSnapshotTs = SystemClock.elapsedRealtime()
        windowFrames = 0
        // ⚠️ 必须与 reportStats 收到的时间基准一致（同样的 elapsedRealtime 绝对时刻）：
        // 见 [reportStats] 的说明。这里如果用相对时刻会算出负的 span，状态行永不刷新。
        statsWindowStart = SystemClock.elapsedRealtime()
        seqGen.set(0)

        // 从设置中加载画质和音频参数
        currentJpegQuality = PhoneHubMirrorService.getCurrentJpegQuality(this)
        currentMaxFrameSize = PhoneHubMirrorService.getCurrentMaxFrameSize(this)
        currentAudioSampleRate = PhoneHubMirrorService.getCurrentAudioSampleRate(this)
        currentAudioChunkMs = PhoneHubMirrorService.getCurrentAudioChunkMs(this)
        mirrorMode = PhoneHubMirrorService.getMirrorMode(this)
        showDebugInfo = PhoneHubMirrorService.getDebugInfo(this)   // 调试信息开关（默认关）

        // 目标 PC：**就用 intent 传进来的那一个地址**。
        //
        // 2026-10-06：这里原来会优先用「已保存的电脑列表」（多 PC 同时推流），
        // 但主工程已定案 1:1（多 PC 扇出 CUT），而且那份列表一旦有旧数据，
        // 就会**盖掉**手机端按当前连接方式自动推导出来的地址 ——
        // 表现为「明明连着 WiFi，画面却推去一个早就失效的旧 IP」。
        // 现在地址只有一个来源：连接通道推导 → startMirrorFlow → intent。
        // 2026-10-25（P2-H）：写入加锁；后台线程一律用 senderSnapshot() 读快照，
        // 否则 clear/add 与 for(s in senders) 并发会 CME → 未捕获异常直接杀进程。
        synchronized(senders) {
            senders.clear()
            senders.add(PcSender(pcIp, pcPort))
        }
        Log.i(TAG, "目标 PC: $senders")
        // senders 就位后刷新常驻通知文案（"正在向 N 台电脑发送画面帧: …"）
        SharedNotificationHelper.setMirror(this, mirrorStatusText())

        Log.i(TAG, "当前设置: 画质级别=${PhoneHubMirrorService.getQualityLevel(this)} (JPEG质量=$currentJpegQuality, 分辨率宽度=${PhoneHubMirrorService.getCurrentResolutionWidth(this)}), 音频级别=${PhoneHubMirrorService.getAudioLevel(this)} (采样率=$currentAudioSampleRate, 块大小=${currentAudioChunkMs}ms)")

        try {
            val mpMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            var mp = heldProjection
            if (mp == null) {
                mp = mpMgr.getMediaProjection(resultCode, resultData)
                heldProjection = mp
                mp?.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        // P1-1：系统终止 MediaProjection 时必须完整收尾——只置
                        // isRunning=false 会让 uploadersRunning 仍为 true → upload
                        // 线程 3ms 轮询空队列永不停止、H.264 drain 线程空转、
                        // 虚拟屏/编码器/位图全部泄漏、PC 端收不到 /stop 一直显示
                        // "等待画面"。stopMirror 内部幂等（releaseCapture+stopUploaders
                        // +notifyPcStop 全做完），此处不再单独置 isRunning。
                        heldProjection = null
                        sendResult("系统已终止投屏，需重新授权")
                        stopMirror()
                    }
                }, mainHandler)
            }
            mediaProjection = mp
            if (mp == null) {
                sendResult("投屏异常: 获取 MediaProjection 失败")
                finishLoop()
                return
            }

            mirrorStartMs = SystemClock.elapsedRealtime()
            sendResult("正在启动投屏...")

            // 2026-10-24：画面要不要采集 = 链路(capture_video) 且 模式(mirror_mode != 仅音频)。
            //   仅音频模式下即使选了「原始投屏」链路也不采集画面（任务要求：由本服务保证）。
            val wantVideo = wantsVideoCapture()
            if (wantVideo) {
                if (!setupDisplay()) {
                    sendResult("投屏异常: 创建虚拟屏失败")
                    finishLoop()
                    return
                }
                // 记住这次按哪个 H.264 开关建的（applySettingsAndRebuild 的差异判断基准）
                appliedH264Wanted = PhoneHubMirrorService.isH264Enabled(this)
            } else {
                // 不采集画面：不建虚拟屏、不起编码器。
                // 两种可能：① scrcpy 链路（画面由电脑端 scrcpy 提供）② 模式=仅音频。
                capW = 0
                capH = 0
                usingH264 = false
                Log.i(TAG, if (PhoneHubMirrorService.isCaptureVideo(this))
                    "仅音频模式：手机不采集画面（只传内录音频）"
                else "画面交给电脑端 scrcpy：手机端跳过画面采集（只传内录音频）")
            }

            acquireKeepAwake()             // 退后台/灭屏防卡顿：CPU + Wi-Fi 双锁
            startRotationWatch()           // 横竖屏切换时自动重建虚拟屏

            // ★ P1-1（2026-10-25 审核确认）：链路必须在**开始上传之前**告诉电脑端。
            //   以前放在 startAudioCapture 之后（整整晚了两步），于是每个原始投屏会话的
            //   前 0.5~2 秒，PC 端的 _capture_video 还是上次 /stop 留下的 False：
            //   /upload 被 204 丢弃（画面丢帧）+ PC 按"scrcpy 链路"去起 scrcpy 窗口。
            //   链路是"开始之前就该知道的事"，不该等上传线程跑起来再报。
            notifyPcMode(PhoneHubMirrorService.getMirrorMode(this))
            // ★ Round2 #1（2026-10-26）：**仅音频时不再启动画面上传线程**。
            //   以前 startUploaders() 无条件执行 → 只传音频时也起 3 个帧上传线程，
            //   它们在 `pollFirst(3ms)` 上空转（3 个线程 × ~333 次/秒唤醒），纯烧 CPU；
            //   虽然队列没帧、不会真的发 /upload，但"看起来像还在上传"且费电。
            //   帧上传线程只服务画面；音频有独立的 `audioSenderLoop`（在 startAudioCapture 里起）。
            if (wantVideo) {
                startUploaders()
                startEncoder()             // 优化 #4：编码独立线程（采集不再被编码阻塞）
            } else {
                uploadersRunning = false   // 防御：上个会话的残留标志
                Log.i(TAG, "仅音频模式：不启动画面上传线程（uploaders=0）")
            }
            startAudioCapture(mp)          // 内部录音：复用同一个 MediaProjection，无需二次授权
            sendResult(
                if (wantVideo) "投屏中 · ${capW}x$capH（采集/发送已解耦）"
                else if (PhoneHubMirrorService.isCaptureVideo(this))
                    "投屏中 · 仅音频（手机不采集画面）"
                else "投屏中 · 仅音频（画面由电脑端 scrcpy 提供）"
            )


            mainHandler.postDelayed({
                // 只在"调试信息开"时提示：这是排查用的话术，平时不该冒出来。
                // 另外**先确认它指的是当前这次投屏**：capturedCount 是本次启动后累计的，
                // 只要期间出过帧就不该再报"没出帧"（否则会留下一条早就过时的错提示）。
                if (isRunning && showDebugInfo && capturedCount == 0) {
                    sendResult("虚拟屏 ${capW}x$capH 已 3 秒没出帧，可能这个机型不支持该尺寸")
                }
            }, NO_FRAME_NOTICE_MS)
        } catch (e: Throwable) {
            Log.e(TAG, "启动投屏失败", e)
            sendResult("投屏异常: ${e.javaClass.simpleName}: ${e.message}")
            finishLoop()
        }
    }

    /**
     * 建虚拟屏。尺寸从设置中读取（按真机比例算高，dpi 同比缩放），
     * AUTO_MIRROR 会负责把主屏内容缩放到这个 surface 上。
     */
    internal fun PhoneHubMirrorService.setupDisplay(): Boolean {
        val mp = mediaProjection ?: return false

        // ★ 2026-10-28：流纪元 +1（随每批帧的 `X-Gen` 上行）。
        //
        // 为什么在这里：setupDisplay 是**每一次开始投屏 / 切清晰度重建虚拟屏**的唯一入口。
        // PC 端用纪元判断"这批帧属于哪一代流"：
        //   · 纪元变大 → 新流开始，要求一个 IDR 起解；
        //   · 纪元比它当前的小 → 重建前那一刻还在路上的旧帧，**直接丢弃**。
        // 没有这个字段时，切清晰度会在新底图上贴一帧旧尺寸的图，表现为"花一下"。
        // 放在最前面（而不是成功建好虚拟屏之后）：这样即使本次重建失败回退，
        // 纪元也已经前进了，PC 端不会把"上一代的残余帧"当成当前流。
        streamGeneration++

        val dm = resources.displayMetrics
        var realW = dm.widthPixels
        var realH = dm.heightPixels
        val realDpi = dm.densityDpi

        // 横竖屏：以物理旋转为准（服务里的 displayMetrics 可能滞后），保证采集方向跟随手机
        val rot = currentRotation()
        val landscape = (rot == android.view.Surface.ROTATION_90 ||
                         rot == android.view.Surface.ROTATION_270)
        if (landscape != (realW > realH)) {
            val t = realW; realW = realH; realH = t
        }
        lastAppliedRotation = rot

        // 从设置中读取目标分辨率宽度
        val targetWidth = PhoneHubMirrorService.getCurrentResolutionWidth(this)

        if (realW <= targetWidth) {
            capW = realW
            capH = realH
        } else {
            capW = targetWidth
            capH = (realH.toLong() * targetWidth / realW).toInt().coerceAtLeast(1)
        }
        appliedTargetWidth = targetWidth
        // dpi 同比缩小，保持逻辑尺寸不变，避免内容被当成另一块屏幕重新布局
        val capDpi = if (realW > targetWidth) {
            (realDpi.toLong() * targetWidth / realW).toInt().coerceAtLeast(1)
        } else {
            realDpi
        }

        return try {
            // ══════════════════════════════════════════════════════════════
            // 【H.264 硬编码优先，2026-10-18】
            // 让 VirtualDisplay 直接渲染进 MediaCodec 的 input Surface：
            // 屏幕内容 → 硬件编码器（专用芯片）→ H.264 裸流，全程不碰 CPU 的
            // Bitmap 拷贝和 JPEG 压缩。这是把 11~20fps 拉到 60fps 的关键。
            // 失败（机型不支持/被占用）→ 自动回退到下面的 JPEG 路径。
            // ══════════════════════════════════════════════════════════════
            val useH264 = PhoneHubMirrorService.isH264Enabled(this)
            if (useH264) {
                // ⚠️⚠️ 不再预先"收敛"尺寸（2026-10-19 第二次修正）。
                //
                //   上一版在这里查 `MediaCodecInfo.VideoCapabilities` 预判尺寸，
                //   结果**该机能力表不准**：能正常编码的 540x1170 被判成不支持，
                //   于是每次重建都被缩成 484x1052 / 500x1088 这类怪尺寸 →
                //   电脑端窗口按新宽高比反复变形（"窗口乱闪"），重建也变慢（"帧率抖"）。
                //
                //   现在：**原尺寸直接上**，由 H264Encoder.start() 内部逐个候选
                //   真 configure；只有真抛异常才降级。绝大多数重建都能拿到完全一致的
                //   尺寸 → 窗口不再乱闪。
                //
                //   虚拟屏尺寸必须用**编码器实际选中的** outW/outH：
                //   两者不一致时 VirtualDisplay 会把画面缩放后送进 surface（变形/发虚）。
                val px0 = capW.toLong() * capH
                val est0 = (px0 * 60 / 18).toInt()   // 约 0.33 bit/像素/帧 @60fps
                val eco = PhoneHubMirrorService.isEcoTier(this)
                val bps0 = if (eco) ECO_MAX_BPS
                           else est0.coerceIn(800_000, INITIAL_MAX_BPS)
                Log.i(TAG, "[H264] 尝试启动: ${capW}x$capH @60fps ${bps0/1000}kbps"
                        + if (eco) "（抗抖动档）" else "")
                val enc = H264Encoder(
                    width = capW, height = capH, bitrate = bps0, fps = 60,
                    onNal = { data, key, ts, isConfig -> onH264Nal(data, key, ts, isConfig) },
                    onError = { msg -> Log.e(TAG, "H264: $msg") }
                )
                // ══════════════════════════════════════════════════════════
                // 【P0-1】H.264 启动失败必须**干净地**回退，否则全黑屏。
                //  1) configure/createInputSurface/start 抛 CodecException 时
                //     setupDisplay 不能继续往下走 —— 必须把 h264/usingH264 收敛。
                //  2) createVirtualDisplay 失败时不能只 stop()（老实现不幂等，
                //     teardownDisplay() 再 stop 一次会二次 release codec）。
                //  3) 异常从 createVirtualDisplay 抛出时，不能跳到最外层 catch →
                //     teardownDisplay() → return false（那样调用方 startMirror() 判
                //     false 就 finishLoop()，**连 JPEG 回退都不会走**）。
                //
                // 现在：所有失败路径都显式收敛状态（h264=null / usingH264=false /
                // 输出尺寸清 0），并统一从「H.264 分支」内部落到 JPEG 路径。
                // ══════════════════════════════════════════════════════════
                val surface = enc.start()
                if (surface != null) {
                    // 用编码器**真正采用**的尺寸（可能因降级与请求值不同）
                    val encW = enc.alignedOutW()
                    val encH = enc.alignedOutH()
                    val encFps = enc.actualFps()
                    // dpi 同比缩放，保证逻辑尺寸不变（否则内容会被当成另一块屏幕重新布局）
                    val encDpi = if (capW > 0) {
                        (capDpi.toLong() * encW / capW).toInt().coerceAtLeast(1)
                    } else capDpi
                    // 码率按**实际**尺寸重算（降级后尺寸小了，原来的码率偏高）
                    val px = encW.toLong() * encH
                    val bps = if (eco) ECO_MAX_BPS
                              else (px * encFps / 18).toInt().coerceIn(800_000, INITIAL_MAX_BPS)
                    val vd = try {
                        mp.createVirtualDisplay(
                            "mirror-display-h264",
                            encW, encH, encDpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            surface, null, null
                        )
                    } catch (e: Throwable) {
                        Log.w(TAG, "H.264 虚拟屏创建异常，回退 JPEG: ${e.javaClass.simpleName}: ${e.message}")
                        null
                    }
                    if (vd != null) {
                        // 自适应码率的初始状态：以这个档位为起点，运行中按 RTT 上下调。
                        // ⚠️ 走 [resetAbrState] 而不是内联 synchronized：
                        //    P1-2 —— abrGoodStreak / abrRttCount 必须在**每次**建虚拟屏时
                        //    清零。它们是跨投屏会话累积的，不复位会让下一次投屏
                        //    "继承"上一次的好样本计数，第一个好样本就可能凑够升档次数。
                        resetAbrState(bps, eco, px)
                        // P1-3：记住本次投屏实际生效的抗抖动状态，供 maybeAdaptBitrate()
                        //       做硬顶判断（不直接读 SharedPreferences，见 isEcoTierActive）
                        isEcoTierActive = eco
                        virtualDisplay = vd
                        h264 = enc
                        usingH264 = true
                        Log.i(TAG, "虚拟屏 ${encW}x$encH @${encDpi}dpi —— H.264 硬编码 ${bps/1000}kbps")
                        sendResult("投屏中 · ${encW}x$encH（H.264 硬件编码）")
                        return true
                    }
                    // 虚拟屏建失败 → 收掉编码器再回退（releaseQuietly 幂等，重复调用安全）
                    enc.releaseQuietly()
                } else {
                    Log.w(TAG, "H.264 编码器启动失败，回退 JPEG 路径")
                }
                // 收敛状态：宁可之后上报 0 尺寸让 PC 跳过，也不要把上一次的
                // 残留值当成"当前画面尺寸"发出去。
                h264 = null
                usingH264 = false
                Log.w(TAG, "H.264 不可用，回退 JPEG 路径")
            }

            usingH264 = false
            val reader = ImageReader.newInstance(capW, capH, android.graphics.PixelFormat.RGBA_8888, 3)
            imageReader = reader

            captureThread = HandlerThread("mirror-capture").apply { start() }
            captureHandler = Handler(captureThread!!.looper)

            // 采集回调里只做"转换+压缩+入队"，绝不碰网络。
            // 关键：即使"仅音频"模式也要先把图像取出来再立刻关闭（只是不编码）——
            // 否则 ImageReader 的 3 个缓冲会被占满、之后彻底不再回调，
            // 切回"音视频"时画面就永远卡住出不来。
            reader.setOnImageAvailableListener({ r ->
                if (!isRunning) return@setOnImageAvailableListener
                val img: Image? = try {
                    r.acquireLatestImage()
                } catch (e: Exception) {
                    null
                }
                if (img == null) return@setOnImageAvailableListener
                // 【优化 #4，2026-10-17】采集与编码解耦：
                // 原来在这里**同步**调 encodeAndEnqueue，编码耗时直接变成产帧间隔
                // （视频场景每帧 60~90ms → 只有 11fps）。现在只把 Image 转成 Bitmap
                // 塞进有界队列（丢弃策略保最新），编码交给独立线程做。
                // 注意：Image 必须在回调里就 close，所以转换必须在这里同步做完
                // （imageToSendBitmap 是内存拷贝，几 ms，可接受）；重活是后面的编码。
                if (mirrorMode != MODE_AUDIO_ONLY) {
                    val capturedAt = SystemClock.elapsedRealtime() - mirrorStartMs
                    val bmp = try {
                        imageToSendBitmap(img)
                    } catch (e: Throwable) {
                        Log.e(TAG, "帧转换失败", e)
                        null
                    }
                    if (bmp != null) encodeQueuePush(bmp, capturedAt)
                }
                img.close()
            }, captureHandler)

            virtualDisplay = mp.createVirtualDisplay(
                "mirror-display",
                capW, capH, capDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null, null
            )
            if (virtualDisplay == null) {
                teardownDisplay()
                return false
            }
            Log.i(TAG, "虚拟屏 ${capW}x$capH @${capDpi}dpi（真机 ${realW}x$realH @${realDpi}dpi）")
            true
        } catch (e: Throwable) {
            Log.e(TAG, "创建虚拟屏失败", e)
            teardownDisplay()
            false
        }
    }

    // ───────────────────────── 采集 ─────────────────────────

    /** 压缩整帧，并在超过帧上限时降级（沿用原来的两段式策略）。 */
    internal fun PhoneHubMirrorService.compressFrameWithCap(src: Bitmap): ByteArray {
        var data = compressJpeg(src, currentJpegQuality)
        if (data.size > currentMaxFrameSize) {
            val smaller = Bitmap.createScaledBitmap(
                src,
                (src.width * 7 / 10).coerceAtLeast(1),
                (src.height * 7 / 10).coerceAtLeast(1),
                false
            )
            data = compressJpeg(smaller, 25)
            smaller.recycle()
        }
        return data
    }

    /** 把当前帧留作下一帧的比对基准。 */
    internal fun PhoneHubMirrorService.rememberFrame(src: Bitmap) {
        val cur = prevFrameBitmap
        if (cur == null || cur.isRecycled || cur.width != src.width || cur.height != src.height) {
            cur?.recycle()
            prevFrameBitmap = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        }
        // 用 copyPixelsToBuffer 走整块内存拷贝，比逐像素 setPixel 快得多
        val px = IntArray(src.width * src.height)
        src.getPixels(px, 0, src.width, 0, 0, src.width, src.height)
        prevFrameBitmap!!.setPixels(px, 0, src.width, 0, 0, src.width, src.height)
        prevFrameW = src.width
        prevFrameH = src.height
        prevPixels = px
    }

    /** 画质档位的分辨率变化时重建虚拟屏（JPEG 质量/帧上限已即时生效，无需重建） */
    fun PhoneHubMirrorService.requestRebuildDisplay() {
        mainHandler.post {
            if (!isRunning) return@post
            // ⚠️ 2026-10-24：不采集画面时（scrcpy 链路 / 仅音频）**绝不能**重建虚拟屏。
            //    这个函数除了改清晰度，还会被**旋转监听**触发（每秒轮询兜底），
            //    以前只判 isRunning，结果 scrcpy 链路上转一下手机就会 teardown+setup，
            //    凭空建出虚拟屏开始上传画面 —— 用户选的 scrcpy 链路被悄悄改回原始投屏。
            if (!wantsVideoCapture()) {
                Log.i(TAG, "当前不采集画面（scrcpy 链路 / 仅音频），跳过重建虚拟屏")
                return@post
            }
            // ⚠️ 串行化（2026-10-19）：重建要几百毫秒（teardown + setup + 编码器 configure），
            //   期间如果又排进来一次（旋转抖动 / 连续改设置），两次 teardown/setup 会交错，
            //   表现为「窗口乱闪、帧率忽高忽低」。这里直接丢弃重叠请求 ——
            //   最后一次请求结束后，状态反正是最新的设置，不会丢配置
            //   （setQualityLevel/setEcoTier 都是先写 SharedPreferences 再请求重建）。
            if (rebuildInFlight) {
                Log.i(TAG, "已有重建在进行，跳过本次请求")
                return@post
            }
            rebuildInFlight = true
            try {
                sendResult("切换分辨率：重建虚拟屏...")
                teardownDisplay()
                if (setupDisplay()) {
                    // ⚠️ 上传线程数必须跟着编码路径重建（2026-10-19，与 applySettingsAndRebuild 同理）：
                    //    旋转/换分辨率后 H.264 可能因新尺寸不支持而回退 JPEG，
                    //    startUploaders() 是按 usingH264 决定起 1 个还是 3 个线程的。
                    //    不重建的话：H.264(1线程) → JPEG 回退后仍只有 1 线程，
                    //    JPEG 路径失去并行上传能力 → 帧率掉一截；
                    //    反过来 JPEG(3线程) → H.264 成功后残留 3 线程 → 帧序被打乱 → 撕裂复现。
                    stopUploaders()
                    startUploaders()
                    startEncoder()
                    // 重建后同步"当前按哪个 H.264 开关建的"，供 applySettingsAndRebuild 做差异判断
                    appliedH264Wanted = PhoneHubMirrorService.isH264Enabled(this)
                    sendResult("投屏中 · ${capW}x$capH（已切换分辨率）")
                } else {
                    sendResult("虚拟屏重建失败，停止投屏")
                    finishLoop()
                }
            } finally {
                rebuildInFlight = false
            }
        }
    }

    /** 当前物理旋转（服务里拿不到 Activity 的 configChanges，直接读 Display） */
    @Suppress("DEPRECATION")
    internal fun PhoneHubMirrorService.currentRotation(): Int = try {
        (getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager)
            .defaultDisplay.rotation
    } catch (_: Throwable) { android.view.Surface.ROTATION_0 }

    /** 读到（可能还在抖的）新方向：排一次稳定确认。 */
    internal fun PhoneHubMirrorService.onRotationMaybeChanged(r: Int) {
        if (r == lastAppliedRotation && pendingRotation == -1) return
        if (r == pendingRotation) return                  // 同一方向已在确认中
        pendingRotation = r
        mainHandler.removeCallbacks(rotationSettleRunnable)
        mainHandler.postDelayed(rotationSettleRunnable, ROTATION_SETTLE_MS)
    }

    internal fun PhoneHubMirrorService.startRotationWatch() {
        // ① 事件驱动（快路径）：旋转后通常立即回调，能省掉最多 1 秒的重建延迟。
        try {
            if (displayListener == null) {
                val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                if (dm != null) {
                    displayManager = dm
                    val listener = object : DisplayManager.DisplayListener {
                        override fun onDisplayAdded(displayId: Int) {}
                        override fun onDisplayRemoved(displayId: Int) {}
                        override fun onDisplayChanged(displayId: Int) {
                            if (displayId == android.view.Display.DEFAULT_DISPLAY) {
                                // DisplayListener 可能在任意线程回调，回主线程统一处理
                                mainHandler.post(rotationChangedHandler)
                            }
                        }
                    }
                    displayListener = listener
                    dm.registerDisplayListener(listener, mainHandler)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "注册旋转监听失败，仅用轮询: ${e.message}")
        }
        // ② ⚠️⚠️ 轮询兜底**必须无条件启动**（2026-10-19 修「横屏不自动切换窗口」）。
        //
        //   旧代码把轮询只放在 catch 分支里 —— 假设"注册成功就一定会有回调"。
        //   但华为 EMUI（本机荣耀 9X / Android 10）实测：registerDisplayListener
        //   **不抛异常**，而 onDisplayChanged 对「屏幕旋转」经常不回调
        //   （只有亮度/分辨率/显示模式变化才回调）→ 事件永远不来、轮询又没启动
        //   → 横竖屏切换完全检测不到 → 电脑端窗口永远不变形。
        //   （2026-09-13 这功能本来就是每秒轮询，后来改事件驱动时把兜底一起收窄了。）
        //
        //   现在：事件当快路径，轮询当保底，两者都指向同一个 rotationChangedHandler
        //   且 handler 内部有 `r != lastAppliedRotation` 去重，重复触发不会重建两次。
        //   轮询开销就是每秒读一次 rotation 整数，可忽略。
        mainHandler.removeCallbacks(rotationPollRunnable)
        mainHandler.postDelayed(rotationPollRunnable, 1000)
    }

    internal fun PhoneHubMirrorService.stopRotationWatch() {
        try {
            displayManager?.let { dm ->
                displayListener?.let { dm.unregisterDisplayListener(it) }
            }
        } catch (_: Exception) {
        }
        displayManager = null
        displayListener = null
        mainHandler.removeCallbacks(rotationPollRunnable)
        mainHandler.removeCallbacks(rotationChangedHandler)
        // 稳定确认回调也要撤掉，否则投屏停了它还会醒来跑一次
        mainHandler.removeCallbacks(rotationSettleRunnable)
        pendingRotation = -1
    }

    /**
     * 本次是否**真的**要采集画面（2026-10-24，两条正交开关）。
     *
     *   · `capture_video`（**链路**）：true = 原始投屏（手机采集画面 → /upload），
     *     false = scrcpy 投屏（画面由电脑端 scrcpy 提供，手机只传内录音频）。
     *   · `mirror_mode`（**模式**）：0 音视频 / 1 仅音频 / 2 仅画面。
     *
     * 「仅音频」模式下画面本来就不该要 —— 此时链路怎么选都视作**不采集**。
     * 所有"要不要建虚拟屏/起编码器"的地方都必须走这里，别再单独读 isCaptureVideo：
     * 否则 scrcpy 链路下只要转一下屏幕（旋转监听会请求重建虚拟屏），
     * 就会凭空建出虚拟屏开始上传画面，等于把用户选的链路悄悄改回原始投屏。
     */
    internal fun PhoneHubMirrorService.wantsVideoCapture(): Boolean =
        PhoneHubMirrorService.isCaptureVideo(this) && mirrorMode != MODE_AUDIO_ONLY

    /**
     * 运行中应用新设置（ACTION_APPLY_SETTINGS）：重读 清晰度、音质、模式、**链路**，
     * **只在真的需要时**重建对应那一路（2026-10-25 二改，用户 #9/#10）。
     *
     * ## 为什么必须"条件化重建"（上一版的错）
     * 上一版对音频/画面都是**无条件 stop + start**：
     *   · 音频：每次切模式都 `stopAudioCapture()+startAudioCapture()` →
     *     #10「音视频→仅音频 声音不能断」直接被违反，而且旧缓冲和新波形接在一起
     *     就是 #1「爆破音」的来源之一；
     *   · 画面：`wantVideo` 为真就 teardown+setup → #9「音视频→仅画面 画面显示不能断」
     *     直接卡 0.5~2 秒。
     *
     * ## 现在的规则（日志 tag `PhoneHubMirror`，关键字 `rebuild-*-*`，便于 logcat 核对）
     *   1. **音频**：只有采集参数（采样率/块大小）真的变了才重建 AudioRecord。
     *      模式切换**不重建** —— `audioLoop` 每块实时读 `mirrorMode` 决定发不发
     *      （MODE_VIDEO_ONLY 不发），缓冲与波形自然延续。
     *   2. **画面**：
     *      · 链路/模式让 `wantVideo` 从 false→true：新建虚拟屏（reason=link-on）；
     *      · true→false：拆掉（reason=link-off，必须真的停止产帧，配合 PC 端清最后一帧）；
     *      · 仍为 true 且**参数变了**（清晰度宽度/H.264 开关/屏幕方向）：拆旧建新（reason=params）；
     *      · 仍为 true 且参数没变（纯模式切换，如 音视频↔仅画面）：**什么都不动**
     *        （reason=not-needed）—— 采集线程继续跑，靠 `mirrorMode` 决定要不要编码/入队。
     *   3. **上传/编码线程**：只有画面真重建时才重建（线程数依赖 usingH264），
     *      否则保持不动，避免中途丢帧。
     */
    internal fun PhoneHubMirrorService.applySettingsAndRebuild() {
        if (!isRunning) return
        mainHandler.post {
            if (!isRunning) return@post
            // 先留一份旧值：下面全靠"差异"决定谁需要重建
            val oldRate = currentAudioSampleRate
            val oldChunk = currentAudioChunkMs
            val oldWantVideo = virtualDisplay != null
            val oldWantedH264 = appliedH264Wanted
            val oldRotation = lastAppliedRotation

            sendResult("正在应用新设置…")
            // 重新读取全部设置
            currentJpegQuality = PhoneHubMirrorService.getCurrentJpegQuality(this)
            currentMaxFrameSize = PhoneHubMirrorService.getCurrentMaxFrameSize(this)
            currentAudioSampleRate = PhoneHubMirrorService.getCurrentAudioSampleRate(this)
            currentAudioChunkMs = PhoneHubMirrorService.getCurrentAudioChunkMs(this)
            mirrorMode = PhoneHubMirrorService.getMirrorMode(this)
            showDebugInfo = PhoneHubMirrorService.getDebugInfo(this)   // 调试信息开关（默认关）

            val wantVideo = wantsVideoCapture()
            val hasDisplay = virtualDisplay != null
            val h264Wanted = PhoneHubMirrorService.isH264Enabled(this)
            val resWidth = PhoneHubMirrorService.getCurrentResolutionWidth(this)
            val rotationNow = currentRotation()

            val audioParamsChanged = oldRate != currentAudioSampleRate ||
                oldChunk != currentAudioChunkMs
            val videoParamsChanged = resWidth != appliedTargetWidth ||
                h264Wanted != oldWantedH264 ||
                rotationNow != oldRotation
            Log.i(
                TAG,
                "[应用设置] capture_video=${PhoneHubMirrorService.isCaptureVideo(this)}" +
                    " mode=$mirrorMode → wantVideo=$wantVideo(旧=${oldWantVideo})" +
                    " audio=${oldRate}Hz/${oldChunk}ms→${currentAudioSampleRate}Hz/${currentAudioChunkMs}ms" +
                    " res=${appliedTargetWidth}→$resWidth h264=$h264Wanted(旧=$oldWantedH264)" +
                    " rot=$rotationNow(旧=$oldRotation)"
            )

            // ① 音频：只在采集参数真的变了时重建（模式切换不重启，#10）
            if (audioParamsChanged) {
                Log.i("PhoneHubMirror", "rebuild-audio reason=params old=${oldRate}Hz/${oldChunk}ms" +
                    " new=${currentAudioSampleRate}Hz/${currentAudioChunkMs}ms")
                stopAudioCapture()
                try {
                    mediaProjection?.let { startAudioCapture(it) }
                } catch (e: Throwable) {
                    Log.w(TAG, "重启音频采集失败: ${e.message}")
                }
            } else {
                Log.i("PhoneHubMirror", "rebuild-audio skipped reason=params-unchanged" +
                    "（mode=$mirrorMode，采集通道保持连续，#10）")
            }

            // ② 画面：按"要不要 + 参数有没有变"决定建/拆/不动
            var videoRebuilt = false
            if (wantVideo && !hasDisplay) {
                Log.i("PhoneHubMirror", "rebuild-video reason=link-on（新建虚拟屏）")
                if (!setupDisplay()) {
                    sendResult("重建虚拟屏失败，停止投屏")
                    // P1-4：用 stopMirror 而非 finishLoop——前面已发过帧，
                    // PC 端必须收到 /stop 否则一直显示"等待画面"。
                    stopMirror()
                    return@post
                }
                videoRebuilt = true
            } else if (wantVideo && hasDisplay && videoParamsChanged) {
                Log.i("PhoneHubMirror", "rebuild-video reason=params" +
                    " res=${appliedTargetWidth}→$resWidth h264=$oldWantedH264→$h264Wanted" +
                    " rot=$oldRotation→$rotationNow")
                teardownDisplay()
                if (!setupDisplay()) {
                    sendResult("重建虚拟屏失败，停止投屏")
                    stopMirror()
                    return@post
                }
                videoRebuilt = true
            } else if (!wantVideo && hasDisplay) {
                Log.i("PhoneHubMirror", "rebuild-video reason=link-off（拆虚拟屏，确保手机立刻停止产帧）")
                teardownDisplay()
                capW = 0
                capH = 0
                videoRebuilt = true
            } else {
                Log.i("PhoneHubMirror", "rebuild-video skipped reason=not-needed" +
                    " want=$wantVideo has=$hasDisplay（模式切换不断画面，#9）")
            }
            // 记住"想要"的编码路径，供下次差异判断（不能读 usingH264：它是"实际生效"）
            if (videoRebuilt) appliedH264Wanted = if (wantVideo) h264Wanted else false

            // ③ 上传/编码线程：只有画面重建过才重建（线程数依赖 usingH264）
            //    ★ Round2 #1：切成仅音频时必须**停掉**帧上传线程并**不再重启**，
            //      否则 3 个线程在空队列上 3ms 轮询空转（不是网络流量，但烧 CPU/唤醒，
            //      且让"仅音频还在上传"的怀疑很难排除）。音频发送线程不受影响。
            if (videoRebuilt) {
                stopUploaders()
                if (wantVideo) {
                    startEncoder()
                    startUploaders()
                } else {
                    Log.i(TAG, "仅音频模式：帧上传线程已停且不重启（uploaders=0，audioSender 独立）")
                }
            } else {
                Log.i("PhoneHubMirror", "rebuild-uploaders skipped reason=video-unchanged")
            }

            // ④ 通知电脑端当前**模式 + 链路**（video 由 capture_video 决定，与 mode 正交）：
            //    仅音频 → PC 把残留画面换成占位图；切链路 → PC 据此决定要不要起 scrcpy。
            notifyPcMode(mirrorMode)
            sendResult(
                when {
                    wantVideo -> "已按新设置重新投屏 · ${capW}x$capH"
                    mirrorMode == MODE_AUDIO_ONLY -> "已按新设置重新投屏 · 仅音频（手机不采集画面）"
                    else -> "已按新设置重新投屏 · 仅音频（画面由电脑端 scrcpy 提供）"
                }
            )
        }
    }

    /**
     * 通知每台电脑当前的 **模式 + 链路**（2026-10-24 起两个参数一起上报）。
     *
     *   `mode`  = 0 音视频 / 1 仅音频 / 2 仅画面（=要不要声音/画面）
     *   `video` = 1 原始投屏链路（手机采集画面并上传，PC **不该**起 scrcpy）
     *             0 scrcpy 链路（画面由 PC 端 scrcpy 提供，手机只传内录音频）
     *
     * ⚠️ 两个维度**正交**，不要混、不要把 video 写死：
     *    mode=1（仅音频）时手机不采集画面，但 video 仍要如实上报（原始链路照样是 1），
     *    PC 侧按 mode 决定要不要画面。只报 mode 的话 PC 不知道手机在不在推画面，
     *    就会出现「手机点的是原始投屏、PC 却去起了 scrcpy」。
     */
    internal fun PhoneHubMirrorService.notifyPcMode(mode: Int) {
        val video = if (PhoneHubMirrorService.isCaptureVideo(this)) 1 else 0
        // Round2 #1：额外诊断参数（PC 侧 Flask 忽略未知 query 参数，不影响既有解析）：
        //   capture=手机**实际**是否在采画面（=链路 && 模式≠仅音频）; uploaders=帧上传线程数
        //   期望：mode=1 时 capture=0、uploaders=0 → 手机端不可能产生 /upload 视频流量。
        val captureNow = if (wantsVideoCapture()) 1 else 0
        val uploaderCount = uploaders.size
        Log.i(TAG, "[上报 PC] mode=$mode video=$video capture=$captureNow uploaders=$uploaderCount（1=原始链路 0=scrcpy 链路）")
        Thread {
            for (s in senderSnapshot()) {
                try {
                    val conn = URL(
                        "${s.base}/mode?mode=$mode&video=$video" +
                            "&capture=$captureNow&uploaders=$uploaderCount"
                    ).openConnection() as HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Authorization", "Bearer ${ConnectionManager.getSecretToken()}")
                    conn.connectTimeout = 2000
                    conn.readTimeout = 2000
                    conn.setFixedLengthStreamingMode(0)
                    conn.responseCode
                    conn.disconnect()
                } catch (e: Exception) {
                    Log.w(TAG, "通知 $s 模式失败: ${e.message}")
                }
            }
        }.start()
    }

    internal fun PhoneHubMirrorService.teardownDisplay() {
        // ① 先摘监听：阻止**新的**采集回调被投递到采集线程。
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        // ② 释放虚拟屏：停止产生新帧。
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null

        // ③ ⚠️⚠️ 必须等采集线程把手上的回调跑完，**然后**才能关 ImageReader（2026-10-19）。
        //
        //   原来的顺序是「先 close(imageReader) 再 quitSafely(captureThread)」，中间有个
        //   致命窗口：mirror-capture 线程可能正在 onImageAvailable 里执行
        //   `imageToSendBitmap()` → `Bitmap.copyPixelsFromBuffer()`，
        //   而主线程这边已经把 ImageReader 关掉、底层 graphic buffer 归还/释放。
        //   于是 copyPixelsFromBuffer 读到已释放的原生内存 →
        //     Fatal signal 11 (SIGSEGV) in tid mirror-capture
        //     #02 libandroid_runtime Bitmap_copyPixelsFromBuffer
        //   这是**原生崩溃**，Java 的 try/catch 拦不住，进程直接被杀
        //   （用户看到的「切后台就闪退」就是它，logcat 已抓到完整 backtrace）。
        //
        //   先 quitSafely 让队列里排着的回调跑完，再 join 等线程真正退出，
        //   此后绝不可能再有人碰 ImageReader，close 才安全。
        val ct = captureThread
        captureHandler = null
        captureThread = null
        if (ct != null && ct !== Thread.currentThread()) {
            try { ct.quitSafely() } catch (_: Throwable) {}
            try { ct.join(800) } catch (_: Throwable) {}
        }
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null

        // H.264 编码器：必须先释放（它持有 input Surface），否则下次重建会拿不到
        // ⚠️ 用 releaseQuietly()（彻底释放）而不是 stop()：
        //    P0-3/P1-4 —— teardownDisplay 之后这个实例再也不会被 start，
        //    只 stop 会留下 codec 句柄（下次 createEncoderByType 失败 → 全黑屏）。
        try { h264?.releaseQuietly() } catch (_: Throwable) {}
        h264 = null
        usingH264 = false
        // P1-3：抗抖动状态随编码器一起失效，避免下次投屏误套硬顶
        isEcoTierActive = false
    }

    internal fun PhoneHubMirrorService.releaseCapture() {
        stopAudioCapture()
        // teardownDisplay 现在会 join 采集线程，之后再没人会往 encodeQueue 里推帧
        teardownDisplay()
        // ⚠️ 收尾再清一次编码队列（2026-10-19）：stopEncoder() 之后、采集线程真正
        //    停掉之前，可能又推进来一两帧；这些位图如果不回收会泄漏，
        //    如果留下则在 releasePaddedBitmap() 之后变成悬空引用。
        //    此时编码线程已退出，recycle 安全。
        while (true) {
            val it = encodeQueue.pollFirst() ?: break
            if (it.first !== paddedBitmap) it.first.recycle()
        }
        mediaProjection = null
        // ⚠️ 必须在采集线程 + 编码线程都退出之后才能回收位图（见上面的 SIGSEGV 注释）
        releasePaddedBitmap()
        releaseKeepAwake()
    }

    /** 投屏期间持有 CPU 唤醒锁 + 低延迟 Wi-Fi 锁，防退后台/灭屏后周期性卡顿 */
    internal fun PhoneHubMirrorService.acquireKeepAwake() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneHub:MirrorCpu")
                    .apply { setReferenceCounted(false); acquire(KEEP_AWAKE_TIMEOUT_MS) } // 4h 兜底
                // 启动续期，避免 4 小时后超时失效（长时间投屏）
                mainHandler.removeCallbacks(keepAwakeRenew)
                mainHandler.postDelayed(keepAwakeRenew, KEEP_AWAKE_RENEW_MS)
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (wifiLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY      // API29+：灭屏低延迟
                else
                    @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wm.createWifiLock(mode, "PhoneHub:MirrorWifi")
                    .apply { setReferenceCounted(false); acquire() }
            }
            Log.i(TAG, "防卡顿双锁已持有 (CPU + Wi-Fi LowLatency)")
        } catch (e: Throwable) {
            Log.w(TAG, "持有双锁失败: ${e.message}")
        }
    }

    internal fun PhoneHubMirrorService.releaseKeepAwake() {
        try { mainHandler.removeCallbacks(keepAwakeRenew) } catch (_: Throwable) {}
        try { wakeLock?.release() } catch (_: Throwable) {}
        wakeLock = null
        try { wifiLock?.release() } catch (_: Throwable) {}
        wifiLock = null
    }

    /** 真实物理屏尺寸。不能用 resources.displayMetrics —— 建了 400 宽虚拟屏后，
     * 部分 ROM 的 displayMetrics 会被配置变更污染成虚拟屏尺寸，坐标被缩到角落。 */
    @Suppress("DEPRECATION")
    internal fun PhoneHubMirrorService.realScreenSize(): Pair<Int, Int> {
        val dm = android.util.DisplayMetrics()
        (applicationContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.getRealMetrics(dm)
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    internal fun PhoneHubMirrorService.compressJpeg(bmp: Bitmap, quality: Int): ByteArray =
        ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
            out.toByteArray()
        }
