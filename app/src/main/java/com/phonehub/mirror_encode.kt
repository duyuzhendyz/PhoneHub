package com.phonehub



import com.phonehub.PhoneHubMirrorService.Companion.TAG
import com.phonehub.PhoneHubMirrorService.Companion.TILE_SIZE
import com.phonehub.PhoneHubMirrorService.Companion.PIXEL_DIFF_MIN
import com.phonehub.PhoneHubMirrorService.Companion.PIXEL_DIFF_BIG
import com.phonehub.PhoneHubMirrorService.Companion.TILE_DIRTY_PIXELS
import com.phonehub.PhoneHubMirrorService.Companion.PIXEL_SAMPLE_STEP
import com.phonehub.PhoneHubMirrorService.Companion.FULL_FRAME_TILE_RATIO
import com.phonehub.PhoneHubMirrorService.Companion.EARLY_FULL_FRAME_RATIO
import com.phonehub.PhoneHubMirrorService.Companion.MERGE_MAX_RECT_W
import com.phonehub.PhoneHubMirrorService.Companion.SEND_QUEUE_CAP
import com.phonehub.PhoneHubMirrorService.Companion.MODE_AUDIO_ONLY
import com.phonehub.PhoneHubMirrorService.Companion.mirrorMode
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

    /**
     * 硬件编码器吐出的一段 H.264 数据（Annex-B，含 00 00 00 01 起始码）。
     *
     * 与 JPEG 路径不同：这里**不做任何比对/差分** —— H.264 自己就有帧间压缩
     * （P 帧只描述变化），这正是它比"逐帧 JPEG + 手写瓦片差分"高效得多的原因。
     * 每段数据直接入队发送，电脑端用 ffmpeg 解码。
     *
     * @param key 是否关键帧（I 帧，自带 SPS/PPS，电脑端可从此处起解）
     */
    internal fun PhoneHubMirrorService.onH264Nal(data: ByteArray, key: Boolean, ts: Long, isConfig: Boolean) {
        if (!isRunning) return
        // ★ Round2 #1（2026-10-26）第二道保险：**仅音频模式下一律丢弃 H.264 数据**。
        //   为什么需要：JPEG 路径在采集回调 / 编码线程都有 `mirrorMode != MODE_AUDIO_ONLY` 门控，
        //   而 H.264 是「编码器直接往 surface 画」——没有任何 mode 判断，
        //   只要 VirtualDisplay/编码器还活着就会一直出 NAL → /upload 满速上传。
        //   正常路径下切仅音频会 teardownDisplay() 拆掉编码器，但"电脑端改档位没热应用"
        //   （已修）或 teardown 与在途 NAL 的竞态都会漏几帧甚至整段时间。
        //   这里一次 volatile 读的代价，换来「仅音频绝不可能有视频上行」的硬保证。
        if (mirrorMode == MODE_AUDIO_ONLY) return
        val seq = seqGen.incrementAndGet()
        h264Bytes += data.size
        lastFrameBytes = data.size
        capturedCount++
        val capturedAt = SystemClock.elapsedRealtime() - mirrorStartMs
        // ⚠️ SPS/PPS 参数集（isConfig=true）**不是一帧**（2026-10-19）：
        //   它必须照样发给电脑端（ffmpeg 靠它初始化解码器，丢了会一直黑屏/撕裂），
        //   但统计上不能当帧数 —— 原来每个 I 帧前都多算一帧「采集fps」，
        //   于是手机端显示的帧率比实际高出一截（用户反馈「显示帧率高、实际很低」）。
        //   h264Frames 只统计真正的图像帧。
        if (!isConfig) h264Frames++
        enqueue(seq, capturedAt, data, null, isH264 = true, isKey = key)
        // 参数集不计入帧率窗口，其余照常刷新统计
        if (!isConfig) reportStats(capturedAt)
    }

    /** 采集回调调用：把转好的 Bitmap 交给编码线程（满则丢最旧）。 */
    internal fun PhoneHubMirrorService.encodeQueuePush(bmp: Bitmap, capturedAt: Long) {
        if (encodeQueue.size >= 2) {
            val old = encodeQueue.pollFirst()
            // 丢掉的帧必须回收，否则每帧一张 540x1170 位图（~2.5MB）会迅速吃爆内存
            old?.first?.let { if (it !== paddedBitmap) it.recycle() }
            encodeDropped++
        }
        encodeQueue.offerLast(bmp to capturedAt)
    }

    internal fun PhoneHubMirrorService.startEncoder() {
        if (encodeRunning) return
        encodeRunning = true
        encodeThread = Thread({
            while (encodeRunning || encodeQueue.isNotEmpty()) {
                val item = try {
                    encodeQueue.pollFirst(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    break
                } ?: continue
                val (bmp, ts) = item
                try {
                    if (isRunning && mirrorMode != MODE_AUDIO_ONLY) {
                        encodeAndEnqueue(bmp, ts)
                    } else {
                        if (bmp !== paddedBitmap) bmp.recycle()
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "编码帧失败", e)
                    if (bmp !== paddedBitmap) bmp.recycle()
                }
            }
        }, "mirror-encode")
        encodeThread?.isDaemon = true
        encodeThread?.start()
    }

    internal fun PhoneHubMirrorService.stopEncoder() {
        encodeRunning = false
        val t = encodeThread
        encodeThread = null
        if (t != null && t !== Thread.currentThread()) {
            // ⚠️⚠️ 必须 join 等编码线程真正退出（2026-10-19）。
            //   原来只 interrupt 不等它结束：编码线程可能正拿着 `paddedBitmap`
            //   跑 JPEG 编码，而调用方（finishLoop/stopMirror/onDestroy）紧接着就
            //   releaseCapture() → releasePaddedBitmap() 把这块位图的**原生像素内存**
            //   recycle() 掉了 → 编码线程读到已释放内存 →
            //   Fatal signal 11 (SIGSEGV)，进程直接被杀（「切后台就闪退」的另一半原因）。
            //   poll 超时是 200ms，join 给 800ms 有充足余量。
            try { t.interrupt() } catch (_: Throwable) {}
            try { t.join(800) } catch (_: Throwable) {}
        }
        // 清掉还没编码的帧，别让位图泄漏（此时编码线程已退出，recycle 安全）
        while (true) {
            val it = encodeQueue.pollFirst() ?: break
            if (it.first !== paddedBitmap) it.first.recycle()
        }
    }

    /**
     * **瓦片差分** → 压缩 → 入队。在**编码线程**执行（优化 #4），不碰网络。
     *
     * 增量策略（向日葵那套的核心）：
     *   把画面切成 [TILE_SIZE] 见方的瓦片，和**上一帧**逐瓦片比对，
     *   只对"变了"的瓦片做 JPEG 编码和上传；没变的瓦片字节数为 0。
     *   电脑端拿上一帧的帧缓冲当地图，把收到的瓦片贴回去即可。
     *
     * 什么时候退回整帧：
     *   · 首帧（电脑端还没有底图，必须给一张完整的）
     *   · 分辨率变化（底图尺寸对不上）
     *   · 变化瓦片过多（超过 [EARLY_FULL_FRAME_RATIO]）—— 此时增量没有收益，
     *     反而多了一堆小 JPEG（每张小图还有各自的 JPEG 头开销）。
     *
     * 为什么用瓦片而不是精确到矩形：瓦片对齐后拷贝和贴图都是整块内存操作，
     * 不需要处理任意边界，CPU 开销稳定可预测；代价只是略微多传一点边缘像素。
     * （优化 #2 起，编码前会把同一行相邻脏瓦片合并成大矩形，见 [mergeDirtyRects]。）
     */
    internal fun PhoneHubMirrorService.encodeAndEnqueue(src: Bitmap, capturedAt: Long) {
        val t0 = SystemClock.elapsedRealtime()
        val t1 = t0      // 转换已在采集回调里做过（优化 #4），这里不再计时

        val w = src.width
        val h = src.height
        val seq = seqGen.incrementAndGet()

        // 需要整帧的情况：首帧 / 尺寸变化 / 上一帧快照丢了
        val sizeChanged = (w != prevFrameW || h != prevFrameH)
        if (!sentFullFrame || sizeChanged || prevFrameBitmap == null) {
            val data = compressFrameWithCap(src)
            rememberFrame(src)
            sentFullFrame = true
            lastDirtyTiles = 0
            lastTotalTiles = 0
            lastLastDirtyRects = 0
            lastFullFrameBytes = data.size
            enqueue(seq, capturedAt, data, null)
            msConvert = t1 - t0
            msCompress = SystemClock.elapsedRealtime() - t1
            lastFrameBytes = data.size
            capturedCount++
            reportStats(capturedAt)
            if (src !== paddedBitmap) src.recycle()
            return
        }

        // ---- 逐瓦片比对，挑出变化块 ----
        val t2 = SystemClock.elapsedRealtime()
        val dirty = diffTiles(src)
        val t3 = SystemClock.elapsedRealtime()

        val totalTiles = ((w + TILE_SIZE - 1) / TILE_SIZE) * ((h + TILE_SIZE - 1) / TILE_SIZE)
        lastDirtyTiles = dirty.size
        lastTotalTiles = totalTiles

        // ⚠️ 2026-10-17（优化 #1）：**变化太多就提前走整帧，不要先编瓦片再丢弃**。
        //
        // 原逻辑是"先把所有脏瓦片编完 → 发现合计字节 ≥ 整帧 → 丢掉、重新编码整帧"，
        // 等于**一帧做两遍 JPEG 编码**。播视频/滚动时这个分支几乎每帧都命中，
        // 实测手机端因此只有 11fps（荣耀 9X，540x1170）：
        //   diffTiles 6~12ms + 脏瓦片逐块编码(白干) + 整帧重编码 25~45ms
        // 现在：脏块数超过阈值就直接编整帧，那段"白干的瓦片编码"完全不存在。
        //
        // 阈值用 [FULL_FRAME_TILE_RATIO] 的**更保守**版本（0.35 而不是 0.55）：
        //   实测 720p 下 20 块（占 527 块的 3.8%）编出 14.8KB ≈ 整帧 19.4KB 的 76%，
        //   即"块数占比"远小于"字节占比"。35% 以后增量基本不可能赢，提前放弃最划算。
        val earlyFullFrameLimit = (totalTiles * EARLY_FULL_FRAME_RATIO).toInt().coerceAtLeast(1)
        if (dirty.isEmpty() || dirty.size > earlyFullFrameLimit) {
            val data = compressFrameWithCap(src)
            rememberFrame(src)
            // 变化为空也把快照更新掉（内容其实一样，更新无副作用）
            enqueue(seq, capturedAt, data, null)
            msConvert = t1 - t0
            msCompress = SystemClock.elapsedRealtime() - t3
            lastFrameBytes = data.size
            lastFullFrameBytes = data.size
            lastLastDirtyRects = 0
            capturedCount++
            reportStats(capturedAt)
            if (src !== paddedBitmap) src.recycle()
            return
        }

        // ---- 优化 #2：把脏瓦片**合并成大矩形**再编码 ----
        //
        // 原来每块 64x64 单独 compressJpeg：每块都有自己的 JPEG 头（几百字节）
        // 和独立的熵编码重置，所以"几百块小图"的合计反而**大于**一整张大图
        // （实测 391 块 = 282KB，是整帧的 5.25 倍）—— 这就是增量在视频场景
        // 完全不划算的根因。
        // 现在按行把**相邻的脏瓦片并成一条矩形**（同排连续脏块 → 一个宽矩形），
        // 于是"几百块"变成"几块~几十块"，JPEG 头开销与熵编码重置大幅减少。
        val rects = mergeDirtyRects(dirty, w, h)
        lastLastDirtyRects = rects.size
        val (body, meta) = encodeRects(src, rects)

        // 编完再兜一层：**按实际字节数**比，增量不划算就改发整帧。
        // （合并后很少走到这里；保留是为了防御"整屏渐变"这类特例。）
        if (body.size >= lastFullFrameBytes) {
            val data = compressFrameWithCap(src)
            rememberFrame(src)
            enqueue(seq, capturedAt, data, null)
            msConvert = t1 - t0
            msCompress = SystemClock.elapsedRealtime() - t3
            lastFrameBytes = data.size
            lastFullFrameBytes = data.size
            lastLastDirtyRects = 0
            capturedCount++
            reportStats(capturedAt)
            if (src !== paddedBitmap) src.recycle()
            return
        }

        rememberFrame(src)
        enqueue(seq, capturedAt, body, meta)

        msConvert = t1 - t0
        msCompress = SystemClock.elapsedRealtime() - t3
        lastFrameBytes = body.size
        capturedCount++
        reportStats(capturedAt)

        // 无 padding 的常见路径下 imageToSendBitmap 返回的就是复用的 padded 位图，
        // **不能 recycle**（下一帧还要往里拷）；只有它是新分配出来的才需要回收
        if (src !== paddedBitmap) src.recycle()
        // 让编译器/读者都看见这几个时刻都被用到了
        if (t2 < 0) Log.d(TAG, "unreachable")
    }

    /**
     * 找出和上一帧不同的瓦片，返回 (x, y) 列表（像素坐标，已按 [TILE_SIZE] 对齐）。
     *
     * 逐像素比较两个 IntArray。用 `getPixels` 一次性取整帧到 IntArray，
     * 而不是嵌套调用 `getPixel()` —— 后者每次都有 JNI 跨层开销，1080p 下慢到不可用。
     */
    internal fun PhoneHubMirrorService.diffTiles(src: Bitmap): List<Pair<Int, Int>> {
        val prev = prevFrameBitmap ?: return emptyList()
        val w = src.width
        val h = src.height
        val cur = curPixels?.takeIf { it.size == w * h } ?: IntArray(w * h).also { curPixels = it }
        src.getPixels(cur, 0, w, 0, 0, w, h)
        val old = prevPixels?.takeIf { it.size == w * h } ?: IntArray(w * h).also { prevPixels = it }
        prev.getPixels(old, 0, w, 0, 0, w, h)

        val out = ArrayList<Pair<Int, Int>>(64)
        var ty = 0
        while (ty < h) {
            val th = minOf(TILE_SIZE, h - ty)
            var tx = 0
            while (tx < w) {
                val tw = minOf(TILE_SIZE, w - tx)
                if (tileDiffers(cur, old, w, tx, ty, tw, th)) out.add(tx to ty)
                tx += TILE_SIZE
            }
            ty += TILE_SIZE
        }
        return out
    }

    /**
     * 一个瓦片是否「有实质变化」。
     *
     * 不是「有任何一个像素不同」就算变 —— JPEG 本身有损、屏幕也有噪声，
     * 那样会导致整屏永远被判为"脏"。这里要求：差异明显的像素达到一定数量，
     * 或者出现单个差异极大的像素（比如一行新文字）。
     *
     * 【优化 #3，2026-10-17】采样比对：以 [PIXEL_SAMPLE_STEP] 为步长取样，
     * 并把"需要多少个差异像素才算脏"按采样密度等比缩小。
     * 为什么可以这么做：投屏判脏只要"别漏掉明显变化"就够了，逐像素是过度精确；
     * 视频/滚动时几乎整屏都在变，漏掉几个像素也照样判脏。
     * 步长 2 时比对量降到 1/4（横竖都隔一个取），实测省 2~4ms/帧。
     */
    internal fun PhoneHubMirrorService.tileDiffers(
        cur: IntArray, old: IntArray, stride: Int,
        x0: Int, y0: Int, tw: Int, th: Int
    ): Boolean {
        val step = sampleStep
        // 采样后"有效像素数"变少，阈值等比缩小（至少 1），避免采样导致漏判
        val need = maxOf(1, TILE_DIRTY_PIXELS / (step * step))
        var changed = 0
        var y = y0
        while (y < y0 + th) {
            val row = y * stride
            var x = x0
            while (x < x0 + tw) {
                val a = cur[row + x]
                val b = old[row + x]
                if (a != b) {
                    // 分通道算差值，避免把「颜色微抖」误判成变化
                    val dr = kotlin.math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
                    val dg = kotlin.math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
                    val db = kotlin.math.abs((a and 0xFF) - (b and 0xFF))
                    val d = dr + dg + db
                    if (d >= PIXEL_DIFF_BIG) return true      // 一个像素差很多 → 立刻判脏
                    if (d >= PIXEL_DIFF_MIN) changed++
                }
                x += step
            }
            y += step
        }
        return changed >= need
    }

    /**
     * 【优化 #2，2026-10-17】把脏瓦片按行合并成**尽量少的矩形**。
     *
     * 背景：原来每个 64x64 脏瓦片单独编码。每张小 JPEG 都有自己的头
     * （几百字节）和独立的熵编码重置，所以"几百块小图"的合计反而**大于**
     * 一整张大图 —— 实测 720p 下 391 块编出 282KB，是整帧的 5.25 倍。
     * 这就是增量传输在视频/滚动场景下完全不划算、被迫退回整帧的根因。
     *
     * 做法：同一行里**连续**的脏瓦片并成一个宽矩形（宽度上限 [MERGE_MAX_RECT_W]，
     * 超过就断开），行与行之间**不做纵向合并**（纵向合并容易退化成整屏矩形，
     * 反而失去局部性）。这样"几十~几百块"通常只剩"几~几十个矩形"，
     * JPEG 头与熵编码重置的开销按矩形个数成比例下降。
     *
     * 输入 dirty 是 (x,y) 像素坐标、已按 TILE_SIZE 对齐（见 [diffTiles]）。
     * 返回 (x, y, w, h) 像素矩形列表，顺序按 y 再按 x。
     */
    internal fun PhoneHubMirrorService.mergeDirtyRects(
        dirty: List<Pair<Int, Int>>, frameW: Int, frameH: Int
    ): List<IntArray> {
        if (dirty.isEmpty()) return emptyList()
        // 按 (y, x) 排序，才能顺序扫描出"同一行连续"的块
        val sorted = dirty.sortedWith(compareBy({ it.second }, { it.first }))

        val out = ArrayList<IntArray>(sorted.size)
        var runX = -1            // 当前连续段的起始 x
        var runY = -1
        var runEnd = -1          // 当前连续段的右边界（不含）

        for ((x, y) in sorted) {
            val tw = minOf(TILE_SIZE, frameW - x)
            if (y == runY && x == runEnd && (x + tw - runX) <= MERGE_MAX_RECT_W) {
                // 与上一块同行且紧邻、且没超宽 → 延长当前段
                runEnd = x + tw
                continue
            }
            // 收掉上一段
            if (runX >= 0) {
                val rw = minOf(runEnd, frameW) - runX
                val rh = minOf(TILE_SIZE, frameH - runY)
                if (rw > 0 && rh > 0) out.add(intArrayOf(runX, runY, rw, rh))
            }
            runX = x; runY = y; runEnd = x + tw
        }
        if (runX >= 0) {
            val rw = minOf(runEnd, frameW) - runX
            val rh = minOf(TILE_SIZE, frameH - runY)
            if (rw > 0 && rh > 0) out.add(intArrayOf(runX, runY, rw, rh))
        }
        return out
    }

    /**
     * 把**合并后的矩形**编码成一个 JPEG 拼接体 + 元信息。
     *
     * 与旧的 [encodeTiles] 相比：编码次数从"脏瓦片个数"降到"矩形个数"，
     * 每个矩形的 JPEG 头/熵编码重置开销因此被摊薄。协议格式不变
     * （仍是 `fw,fh,tw,th;x,y,len;...`），电脑端无需区分"瓦片"还是"矩形"。
     */
    internal fun PhoneHubMirrorService.encodeRects(src: Bitmap, rects: List<IntArray>): Pair<ByteArray, TileMeta> {
        val w = src.width
        val h = src.height
        val out = java.io.ByteArrayOutputStream(64 * 1024)
        val metas = ArrayList<Triple<Int, Int, Int>>(rects.size)

        for (r in rects) {
            val x = r[0]; val y = r[1]; val rw = r[2]; val rh = r[3]
            // createBitmap 带子区域会新建对象；每帧几次~几十次分配交给 GC 即可，
            // 不做位图池（池化会引入跨帧生命周期 bug，收益也不大）。
            val tile = Bitmap.createBitmap(src, x, y, rw, rh)
            val bytes = compressJpeg(tile, currentJpegQuality)
            tile.recycle()
            out.write(bytes)
            metas.add(Triple(x, y, bytes.size))
        }
        // tileW/tileH 仍写 TILE_SIZE：它只是给电脑端的提示，贴图按 (x,y,len) 定位
        return out.toByteArray() to TileMeta(w, h, TILE_SIZE, TILE_SIZE, metas)
    }

    /**
     * 把变化瓦片编码成**一个** JPEG 拼接体 + 元信息（保留：未合并路径/兼容用）。
     *
     * 为什么把瓦片拼成一个 body 而不是每个瓦片一个 HTTP 请求：
     * 一次请求省掉 N 次 TCP/HTTP 往返和 N 份请求头，小图尤其明显。
     */
    internal fun PhoneHubMirrorService.encodeTiles(src: Bitmap, dirty: List<Pair<Int, Int>>): Pair<ByteArray, TileMeta> {
        val w = src.width
        val h = src.height
        val out = java.io.ByteArrayOutputStream(64 * 1024)
        val metas = ArrayList<Triple<Int, Int, Int>>(dirty.size)

        for ((x, y) in dirty) {
            val tw = minOf(TILE_SIZE, w - x)
            val th = minOf(TILE_SIZE, h - y)
            val tile = Bitmap.createBitmap(src, x, y, tw, th)
            val bytes = compressJpeg(tile, currentJpegQuality)
            tile.recycle()
            out.write(bytes)
            metas.add(Triple(x, y, bytes.size))
        }
        return out.toByteArray() to TileMeta(w, h, TILE_SIZE, TILE_SIZE, metas)
    }

    /** 统一入队（含丢旧帧策略）。 */
    internal fun PhoneHubMirrorService.enqueue(
        seq: Long, capturedAt: Long, data: ByteArray, meta: TileMeta?,
        isH264: Boolean = false, isKey: Boolean = false
    ) {
        for (s in senderSnapshot()) {
            if (!s.alive) continue
            if (s.frameQ.size >= SEND_QUEUE_CAP) {
                // ⚠️ H.264 丢一帧 P 帧 = 电脑端一直撕裂到下一个 I 帧（默认 1 秒）。
                //   单线程保序后队列几乎不会满；万一真满了，立刻请求关键帧，
                //   让编码器马上补一个 I 帧，把撕裂压到一两帧以内。
                if (isH264) h264?.requestKeyFrame()
                s.frameQ.pollFirst()
                droppedCount++
            }
            s.frameQ.offerLast(FramePacket(seq, capturedAt, data, meta, isH264, isKey))
        }
    }

    /**
     * Image → 发送尺寸的 Bitmap（新建，调用方负责 recycle）。
     *
     * 虚拟屏已经建在目标尺寸，所以这里**不需要缩放**，只要处理 rowStride padding：
     * 按 paddedWidth 建一张复用的位图直接拷贝，再裁掉右侧多出来的几列。
     * （1080 宽时 rowStride 常按 64/128 字节对齐，不处理就会出斜条纹。）
     */
    internal fun PhoneHubMirrorService.imageToSendBitmap(image: Image): Bitmap {
        val width = image.width
        val height = image.height
        val plane = image.planes[0]
        val buffer: ByteBuffer = plane.buffer
        val pixelStride = plane.pixelStride
        val paddedWidth = if (pixelStride > 0) plane.rowStride / pixelStride else width

        buffer.rewind()

        // 无 padding（400 宽时 400*4=1600 正好是 64 的倍数，通常就是这种情况）：
        // 直接拷进**复用的** padded 位图并返回它。调用方通过 `!== paddedBitmap`
        // 判断不复用，所以这里零新分配、零多余拷贝。
        if (paddedWidth == width && buffer.remaining() >= width * height * 4) {
            val padded = obtainPaddedBitmap(width, height)
            padded.copyPixelsFromBuffer(buffer)
            return padded
        }

        // rowStride 比 width 还小（异常情况）：老老实实新建一张
        if (paddedWidth < width || buffer.remaining() < paddedWidth * height * 4) {
            val b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            b.copyPixelsFromBuffer(buffer)
            return b
        }

        // 有 padding：先拷进复用的 padded 位图，再裁掉右侧多余列（这次必须新分配）
        val padded = obtainPaddedBitmap(paddedWidth, height)
        padded.copyPixelsFromBuffer(buffer)
        return Bitmap.createBitmap(padded, 0, 0, width, height)
    }

    internal fun PhoneHubMirrorService.obtainPaddedBitmap(w: Int, h: Int): Bitmap {
        val cur = paddedBitmap
        if (cur != null && !cur.isRecycled && cur.width == w && cur.height == h) return cur
        cur?.recycle()
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        paddedBitmap = b
        return b
    }

    internal fun PhoneHubMirrorService.releasePaddedBitmap() {
        try { paddedBitmap?.recycle() } catch (_: Throwable) {}
        paddedBitmap = null
        // 增量传输的帧快照也要一起释放：虚拟屏重建后尺寸可能变，旧快照没用
        // 还占着几 MB（1080p 一张就 ~8MB），留着纯浪费。
        try { prevFrameBitmap?.recycle() } catch (_: Throwable) {}
        prevFrameBitmap = null
        try { tileScratch?.recycle() } catch (_: Throwable) {}
        tileScratch = null
        prevPixels = null
        curPixels = null
        prevFrameW = 0
        prevFrameH = 0
        sentFullFrame = false
        lastDirtyTiles = 0
        lastTotalTiles = 0
        lastFullFrameBytes = 0
    }

    // ───────────────────────── 发送 ─────────────────────────

    /** 把当前攒的 H.264 批合并成**一个**请求发出去（发完清空）。 */
    internal fun PhoneHubMirrorService.flushH264Batch(s: PcSender, batch: ArrayList<FramePacket>,
                               bytesRef: IntArray, keyRef: BooleanArray) {
        // ⚠️⚠️ 批次状态必须**按线程**持有（用调用方的 batch/bytesRef/keyRef），
        //    不能共用一个字段 —— 3 个上传线程共享时会出现：
        //    线程 A 刚清空列表，线程 B 紧接着 last() → NoSuchElementException: List is empty
        //    直接崩掉上传线程、进而整个投屏进程（实测崩了三次，见 logcat crash）。
        //    这里同时做一次安全检查，双保险。
        if (batch.isEmpty()) return
        val merged = ArrayList(batch)
        val key = keyRef[0]
        val data = concatNal(merged)
        batch.clear()
        bytesRef[0] = 0
        keyRef[0] = false
        val t0 = SystemClock.elapsedRealtime()
        val err = uploadFrame(s, data, merged[merged.size - 1].tsMs,
                              merged[merged.size - 1].seq, null, true, key)
        handleUploadResult(s, err, SystemClock.elapsedRealtime() - t0)
        // ⚠️ H.264 批上传失败 = 整批（最多 8 帧）丢了，电脑端 ffmpeg 会把后面的
        //    P 帧解成撕裂，一直错到下一个 I 帧（默认 1 秒）。所以失败就立刻请
        //    编码器补一个 I 帧：下一批以关键帧开头，电脑端一两帧内自愈。
        //    （省流量档帧小、批更易攒满，一次失败丢的帧数更多，尤其需要这条。）
        if (err != null) h264?.requestKeyFrame()
    }

    /** 把若干 H.264 片段首尾相接（Annex-B 本身就是可拼接的 NAL 序列）。 */
    internal fun PhoneHubMirrorService.concatNal(packets: List<FramePacket>): ByteArray {
        var total = 0
        for (p in packets) total += p.data.size
        val out = ByteArray(total)
        var off = 0
        for (p in packets) {
            System.arraycopy(p.data, 0, out, off, p.data.size)
            off += p.data.size
        }
        return out
    }
