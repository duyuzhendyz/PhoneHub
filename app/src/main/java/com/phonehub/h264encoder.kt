package com.phonehub

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
/**
 * 硬件 H.264 编码器（2026-10-18 新增，投屏改用硬编码）。
 *
 * 【为什么要它】原来投屏走「ImageReader → Bitmap → 软件 JPEG 编码」：
 *   荣耀 9X（麒麟 810）上每帧 60~90ms，只能到 11~20fps，而且手机发热。
 *   而系统「无线显示器」投屏能稳定 60fps、网速不到 1MB/s —— 因为它用的是
 *   **硬件 H.264 编码器**（`OMX.hisi.video.encoder.avc`），专用芯片编码，
 *   几乎不占 CPU，且有帧间压缩（只传变化部分）。
 *
 * 【做法】把 VirtualDisplay 直接渲染到 MediaCodec 的 input Surface：
 *   `createInputSurface()` → 交给 createVirtualDisplay
 *   屏幕内容由系统直接送进编码器，**不经过 Bitmap、不经过 JPEG**。
 *   编码产物是 Annex-B 格式的 H.264 裸流（每个 NAL 前有 00 00 00 01 起始码），
 *   电脑端用 ffmpeg 解码。
 *
 * 【关键参数】
 *   · I 帧间隔 = 1 秒：投屏要的是"随时能显示"，间隔太大会导致中途接入等很久
 *   · bitrate 由调用方按分辨率给（540p 约 2Mbps，肉眼已很清晰）
 *   · **只保留最基础的 4 个参数**（COLOR_FORMAT / BIT_RATE / FRAME_RATE /
 *     I_FRAME_INTERVAL）。⛔ 不要加 `KEY_PREPEND_HEADER_TO_SYNC_FRAMES` /
 *     `KEY_LATENCY` / `KEY_PRIORITY` —— 实测荣耀 9X（麒麟810 / Android 10）
 *     的 OMX 编码器不认识，configure 直接抛 CodecException: Error 0x80001001。
 *     SPS/PPS 由编码器在 CODEC_CONFIG buffer 里随 I 帧一起吐，见 drain 循环。
 */
class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val bitrate: Int,
    private val fps: Int,
    /**
     * 收到一段编码数据。
     *
     * @param data Annex-B 字节（含 00 00 00 01 起始码）
     * @param key  是否是关键帧（含 IDR）
     * @param ts   时间戳（毫秒）
     * @param isConfig 是否是 **CODEC_CONFIG**（SPS/PPS 参数集）而不是真正的图像帧。
     *   参数集也是必须发给电脑端的（ffmpeg 靠它初始化解码器），但它**不是一帧**，
     *   统计帧率/序号时必须排除，否则手机端显示的「采集fps」会虚高
     *   （每个 I 帧前都多算一帧）。这里显式标出来，由调用方决定怎么记账。
     */
    private val onNal: (ByteArray, Boolean, Long, Boolean) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        /**
         * 编码器实际使用的宽度（= 传入 width 按 4 向下对齐）。
         * ⚠️ 上报给电脑端的 `X-Frame-W` 必须用这个值，不能用采集尺寸：
         *    本机要求 4 对齐，540x1170 实际编成 540x1168，差 2 行。
         */
        fun alignedW(width: Int) = (width / 4) * 4

        /** 编码器实际使用的高度（= 传入 height 按 4 向下对齐）。 */
        fun alignedH(height: Int) = (height / 4) * 4

        /**
         * 一组候选编码参数（尺寸 / 帧率 / 码率），由 [candidateSpecs] 生成。
         */
        data class EncodeSpec(val width: Int, val height: Int, val fps: Int, val bitrate: Int)

        /**
         * 生成按优先级排列的候选编码参数（2026-10-19 重写）。
         *
         * ⚠️⚠️ 为什么**不再**查 `MediaCodecInfo.VideoCapabilities`：
         *   上一版用 `areSizeAndRateSupported()` 预筛尺寸，结果**该机能力表不准**：
         *   实测能正常编码的 `540x1170` 被判成"不支持"，于是每次重建都被
         *   "收敛"成 `484x1052` / `500x1088` 这类怪尺寸。后果正是用户报的：
         *     · 尺寸每次重建都不一样 → 电脑端窗口按新宽高比反复变形（"窗口乱闪"）；
         *     · 每次切画质/横竖屏都要多试几轮 → 重建变慢、期间掉帧（"帧率忽高忽低"）；
         *     · 横屏 2340x1080 被缩到 1904x876、竖屏缩到 500x1084，两个宽高比差 4 倍多
         *       → 窗口在两种形状之间疯狂切换。
         *   能力表只能当"参考"，**真话只有 configure 说了算**。所以现在直接按
         *   原尺寸发起真实 configure，只有真抛异常才降级到下一组候选。
         *
         * 顺序（**保清晰度优先于保帧率**，投屏 30fps 完全够用、糊是硬伤）：
         *   ① 原尺寸 @ 期望帧率
         *   ② 原尺寸 @ 30fps
         *   ③ 逐级缩到 85%，每级同样先试期望帧率再试 30fps（最多 8 级）
         *
         * 码率按面积等比缩放，避免降到小尺寸还发高码率（白占带宽、挤延迟预算）。
         */
        fun candidateSpecs(width: Int, height: Int, wantFps: Int, bitrate: Int): List<EncodeSpec> {
            val aw = alignedW(width)
            val ah = alignedH(height)
            val out = ArrayList<EncodeSpec>()
            if (aw < 64 || ah < 64) return out
            val basePx = aw.toLong() * ah
            fun bpsFor(w: Int, h: Int): Int {
                if (basePx <= 0) return bitrate
                val scaled = (bitrate.toLong() * (w.toLong() * h) / basePx).toInt()
                return scaled.coerceAtLeast(200_000)
            }
            fun add(w: Int, h: Int, f: Int) {
                if (w < 64 || h < 64) return
                if (out.any { it.width == w && it.height == h && it.fps == f }) return
                out.add(EncodeSpec(w, h, f, bpsFor(w, h)))
            }
            add(aw, ah, wantFps)
            if (wantFps != 30) add(aw, ah, 30)
            // ★ 2026-10-28：**长边封顶 1920 的候选**。
            //   实测荣耀 9X（麒麟 810）的 H.264 编码器会拒绝高度 2340：
            //   1080×2340、918×1988 configure 全部失败，780×1688 才过 ——
            //   它的限制是**长边 ≤ 1920**，不是按面积。
            //   原候选梯是 0.85 等比缩放，第一跳仍超高，于是"原生档"实际跑在
            //   780×1688（约 72%），白白丢清晰度。
            //   这里补一个"长边正好 1920、保持原比例"的候选（1080×2340 → 886×1920）。
            //   configure 失败会自动落到后面的 0.85 梯，行为仍然安全。
            run {
                val capLong = 1920
                val longSide = maxOf(aw, ah)
                if (longSide > capLong) {
                    val k = capLong.toDouble() / longSide
                    val cw = alignedW((aw * k).toInt())
                    val ch = alignedH((ah * k).toInt())
                    add(cw, ch, wantFps)
                    if (wantFps != 30) add(cw, ch, 30)
                }
            }
            var scale = 0.85
            repeat(8) {
                val w = alignedW((aw * scale).toInt())
                val h = alignedH((ah * scale).toInt())
                add(w, h, wantFps)
                if (wantFps != 30) add(w, h, 30)
                scale *= 0.85
            }
            return out
        }

        private const val TAG = "PhH264"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        // 等待编码器出数据的超时（微秒）。太小会空转，太大会拖延迟。
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        /**
         * drainOutput 单轮最多搬运多少段 NAL（P0-2 修复）。
         *
         * 编码器一次 dequeue 常连续吐多段，必须一次性把它们全部搬走再回到等待：
         * 留一截在编码器里会让后续帧的 dequeue 顺序错乱，且旧 buffer 不 release
         * 会被编码器判定为「没人消费」而停止产出（表现为越来越卡）。
         * 取 64 是权衡：一轮搬不完的极端情况交给下一轮，单轮不会长时间霸占线程。
         */
        private const val MAX_DRAIN_PER_PASS = 64
    }

    @Volatile private var running = false
    /** P0-3：release/stop 幂等标志。MediaCodec 二次 release 会抛
     *  IllegalStateException（已释放），stop() 之后再走到 release() 路径时
     *  必须直接返回，否则投屏重建 / 异常收尾会崩。 */
    @Volatile private var released = false
    private var codec: MediaCodec? = null
    private var drainThread: Thread? = null
    private var inputSurface: Surface? = null
    /** 编码器实际输出的尺寸（configure 时按 4 对齐后的值），见 [alignedOutW]。 */
    @Volatile private var outW = 0
    @Volatile private var outH = 0
    /** 编码器实际采用的帧率（候选降级时可能与请求值不同，如 60 → 30）。 */
    @Volatile private var outFps = 0

    /**
     * 编码器实际输出宽度（configure 成功后才非 0，失败为 0）。
     *
     * ⚠️ 上报 `X-Frame-W/H` 必须用这两个值而不是采集尺寸：本机编码器要求
     *    4 对齐，540x1170 实际编成 540x1168，差 2 行。电脑端把这个值当
     *    画面尺寸用，报大了会让 /status 与窗口缩放拿到错的尺寸。
     */
    fun alignedOutW(): Int = outW
    fun alignedOutH(): Int = outH

    /** 编码器实际采用的帧率（0 表示尚未启动）。 */
    fun actualFps(): Int = outFps

    /**
     * 待办的关键帧请求标志（2026-10-19）。
     *
     * ⚠️ 不在 [requestKeyFrame] 里直接 `codec.setParameters()`：调用方
     *    （`enqueue()` 队列满 / `flushH264Batch()` 上传失败）可能就跑在
     *    **采集回调或上传线程**上，而 setParameters 在个别 OMX 编码器实现里
     *    会同步等编码器响应；若此时 drain 线程正在 dequeue 同一个 codec，
     *    就有互相等待的风险。
     *    改成「置标志 + drain 线程在自己循环里消化」，setParameters 永远
     *    只由持有 codec 的 drain 线程调用，天然串行、不会和 dequeue 抢。
     */
    @Volatile private var keyFramePending = false

    /** 请求立刻编一个 I 帧（电脑端新接入 / 尺寸变化 / 丢帧补救时用）。 */
    fun requestKeyFrame() {
        keyFramePending = true
    }

    /** drain 线程内部调用：把待办的关键帧请求真正下发（失败只记日志）。 */
    private fun flushKeyFrameRequest() {
        if (!keyFramePending) return
        keyFramePending = false
        try {
            val b = Bundle()
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            codec?.setParameters(b)
        } catch (e: Throwable) {
            Log.w(TAG, "请求关键帧失败: ${e.message}")
        }
    }

    /** 动态改码率（画质档位切换时用，不重建编码器）。 */
    fun setBitrate(bps: Int) {
        try {
            val b = Bundle()
            b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps)
            codec?.setParameters(b)
        } catch (e: Throwable) {
            Log.w(TAG, "设置码率失败: ${e.message}")
        }
    }

    /**
     * 启动编码器，返回可交给 createVirtualDisplay 的 Surface。
     * 失败返回 null（调用方应回退到 JPEG 路径）。
     *
     * ⚠️ 2026-10-19 重写：**按候选表逐个真 configure**，不再信能力表。
     *   第一个候选永远是最原始（最大）的尺寸 —— 只有它真的抛异常才降级，
     *   这样绝大多数重建都会拿到**完全一致**的尺寸，
     *   电脑端窗口就不会因为尺寸抖动而反复变形/乱闪。
     *   实际选中的尺寸写进 outW/outH，供上报 X-Frame-W/H。
     */
    fun start(): Surface? {
        if (running) return inputSurface
        val specs = candidateSpecs(width, height, fps, bitrate)
        if (specs.isEmpty()) {
            onError("尺寸不合法: ${width}x$height")
            return null
        }
        for ((i, spec) in specs.withIndex()) {
            val ok = tryStart(spec)
            if (ok) {
                if (i > 0) {
                    Log.w(TAG, "原始尺寸 ${alignedW(width)}x${alignedH(height)}@${fps} 不可用，" +
                            "降级到 ${spec.width}x${spec.height}@${spec.fps} ${spec.bitrate / 1000}kbps")
                }
                Log.i(TAG, "H.264 硬编码启动 ${spec.width}x${spec.height} " +
                        "@${spec.fps}fps ${spec.bitrate / 1000}kbps")
                return inputSurface
            }
        }
        onError("所有候选尺寸都配置失败（原始 ${alignedW(width)}x${alignedH(height)}）")
        release()
        return null
    }

    /** 用一组参数做一次真实 configure/start；成功返回 true 并收敛内部状态。 */
    private fun tryStart(spec: EncodeSpec): Boolean {
        var c: MediaCodec? = null
        return try {
            val format = MediaFormat.createVideoFormat(MIME, spec.width, spec.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps)
                // 1 秒一个 I 帧：中途接入最多等 1 秒；再短会明显增加码率
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                // ⚠️ 不要加下面这些"优化"参数 —— 实测荣耀 9X（麒麟 810 / Android 10）
                //    的 OMX 编码器不认识，configure 直接抛 CodecException: Error 0x80001001
                //    （"不支持的配置"）：
                //      KEY_PREPEND_HEADER_TO_SYNC_FRAMES / KEY_LATENCY / KEY_PRIORITY
                //    所以只保留最基础的 4 个参数（COLOR_FORMAT/BIT_RATE/FRAME_RATE/I_FRAME_INTERVAL），
                //    这是所有 Android 编码器都保证支持的集合。
            }
            c = MediaCodec.createEncoderByType(MIME)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = c.createInputSurface()
            c.start()
            codec = c
            inputSurface = surface
            running = true
            released = false
            // 记住编码器**实际**输出的尺寸（这一组 configure 成功了就是它）
            outW = spec.width
            outH = spec.height
            outFps = spec.fps
            startDrain()
            true
        } catch (e: Throwable) {
            // 这一组不行：把刚建的 codec 收干净（否则句柄泄漏，下一组也起不来），
            // 然后由 start() 继续试下一组。**这里不能调 release()** ——
            // release() 会把 released 置 true 并清空 outW/outH，
            // 那样后续候选即使成功也会被当成"已释放"而永远起不来。
            Log.w(TAG, "候选 ${spec.width}x${spec.height}@${spec.fps} 配置失败: " +
                    "${e.javaClass.simpleName}: ${e.message}")
            try { c?.release() } catch (_: Throwable) {}
            running = false
            codec = null
            inputSurface = null
            false
        }
    }

    private fun startDrain() {
        drainThread = Thread({
            // ★ 2026-10-28：把编码 drain 线程提到**高优先级**。
            //
            //   背景（实测）：切应用 / 播视频时手机 CPU 被系统抢满，
            //   我们的 drain 线程拿不到时间片 → 编码器输出堆积 → 帧率从 60 掉到
            //   20~30（"画面大幅变化时卡"）。像素已经降到 540 宽仍无改善，说明
            //   瓶颈是**调度**而不是算力。
            //   用 URGENT_DISPLAY(-8) 而不是 URGENT_AUDIO(-16)：编码是"显示"类工作，
            //   给到 -8 已能与前台应用同档竞争，又不会饿死系统合成线程。
            try {
                android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Exception) {
            }
            val info = MediaCodec.BufferInfo()
            // ══════════════════════════════════════════════════════════
            // 【P0-2】正确的 drain 循环。老代码三个问题：
            //
            //  1) 每轮只处理**一个**输出 buffer。编码器一次 dequeue 常连续吐
            //     多段 NAL，剩在编码器里的旧 buffer 不 release，编码器会认为
            //     "没人消费"而停止产出 → 表现为投屏越来越卡、最后全黑。
            //  2) `getOutputBuffer(idx)` 返回 null（少数机型在 flush/reset
            //     边界上会）时**直接跳过** releaseOutputBuffer —— 那个 buffer
            //     永远回不到编码器的空闲池，几个之后 dequeue 全部返回
            //     INFO_TRY_AGAIN_LATER，画面冻结。
            //  3) 没有把 INFO_OUTPUT_FORMAT_CHANGED / INFO_TRY_AGAIN_LATER
            //     分开处理，格式变化只被打印一次就再无感知。
            //
            // 现在：内层 while 一次搬完 [MAX_DRAIN_PER_PASS] 段；无论数据
            // 有没有取到，buffer 一定在 finally 里 release；三种负返回值
            // 各自显式处理（FORMAT_CHANGED 记日志后继续搬，TRY_AGAIN 直接
            // 回到外层等待）。
            // ══════════════════════════════════════════════════════════
            while (running) {
                val c = codec ?: break
                // 先把待办的关键帧请求下发（只由本线程调 setParameters，见 keyFramePending）
                flushKeyFrameRequest()
                var moved = 0          // 本轮实际搬运的段数
                // ⚠️ 不用 return@Thread 退出：finally 里的 return 会吞掉正在传播的
                //    异常，排障时看不到真正的根因。用标志位逐层 break 出来。
                var bailOut = false    // 编码器已停止 → 结束整个 drain 线程
                try {
                    while (running && moved < MAX_DRAIN_PER_PASS) {
                        val idx = c.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                        if (idx >= 0) {
                            moved++
                            var delivered = false
                            try {
                                val buf: ByteBuffer? = c.getOutputBuffer(idx)
                                if (buf != null && info.size > 0) {
                                    buf.position(info.offset)
                                    buf.limit(info.offset + info.size)
                                    val out = ByteArray(info.size)
                                    buf.get(out)
                                    // flags 里带 CODEC_CONFIG 的是 SPS/PPS，不是图像帧。
                                    // 参数集仍要送给电脑端（ffmpeg 靠它初始化解码器），
                                    // 但统计帧率时必须排除，否则「采集fps」虚高。
                                    val isConfig =
                                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                    val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    onNal(out, key, System.currentTimeMillis(), isConfig)
                                    delivered = true
                                }
                            } finally {
                                // ⚠️ 无论数据取没取到都必须 release：漏一次就可能
                                //    让编码器停摆（老代码在 getOutputBuffer
                                //    返回 null 时漏 release，实测画面冻结）。
                                try {
                                    c.releaseOutputBuffer(idx, false)
                                } catch (e: IllegalStateException) {
                                    // 编码器刚好被 stop/release：置标志，逐层退出
                                    Log.w(TAG, "releaseOutputBuffer 时编码器已停止: ${e.message}")
                                    bailOut = true
                                }
                            }
                            if (bailOut) break
                            if (!delivered && info.size > 0) {
                                // 取到了 buffer 却拿不到内容：极少数机型边界情况，
                                // 记一笔便于排障，不影响后续帧。
                                Log.w(TAG, "output buffer $idx 无内容（size=${info.size}），已跳过")
                            }
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                bailOut = true
                                break
                            }
                        } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            // 格式变化（含 SPS/PPS 变化）：只记日志，不搬数据。
                            // ⚠️ 这一支**不能 break**：它后面往往还跟着真实帧。
                            Log.i(TAG, "输出格式: ${c.outputFormat}")
                        } else if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                            // 编码器暂时没数据：回到外层等待下一次超时。
                            break
                        } else {
                            // 未知负返回值：不猜语义，直接退避，避免死循环烧 CPU。
                            Log.w(TAG, "dequeueOutputBuffer 未知返回值 $idx")
                            break
                        }
                    }
                } catch (e: IllegalStateException) {
                    // 编码器已释放 / 已 stop：正常收尾路径
                    Log.i(TAG, "drain 结束（编码器已停止）: ${e.message}")
                    break
                } catch (e: Throwable) {
                    if (running) Log.e(TAG, "取编码数据失败", e)
                    break
                }
                if (bailOut) break
            }
        }, "mirror-h264-drain")
        drainThread?.isDaemon = true
        drainThread?.start()
    }

    /**
     * 停止编码器（保留实例可再次 [start]）。
     *
     * ⚠️ 与 [release] 的区别：stop() 之后实例仍可用（分辨率/码率不变时
     *    start() 会重新建 codec）；release() 是彻底收摊。两者都幂等。
     */
    fun stop() {
        // ══════════════════════════════════════════════════════════
        // 【P0-3】幂等化。老代码没有 released 标志：
        //  · teardownDisplay() 调 stop()，start() 失败路径调 release()，
        //    投屏停止时两者可能都走到 → codec.release() 二次调用抛
        //    IllegalStateException，且 drain 线程还在跑时会踩
        //    "dequeueOutputBuffer on a released MediaCodec"。
        //  · 现在：release() 先判 released 直接返回；stop() 复用同一标志，
        //    二次调用变成空操作。
        // ══════════════════════════════════════════════════════════
        running = false
        if (released) return
        try { drainThread?.interrupt() } catch (_: Throwable) {}
        drainThread = null
        // 先停 codec 再放 surface（surface 由 codec 持有，顺序反了会抛）
        try { codec?.stop() } catch (_: Throwable) {}
        try { inputSurface?.release() } catch (_: Throwable) {}
        inputSurface = null
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
    }

    /**
     * 对外的「彻底释放」入口（P0-1 / P0-3）。
     *
     * 为什么要有这个公开包装：setupDisplay() 的回退路径必须能在任何
     * 时刻（start 成功/失败、虚拟屏建成/没建成、已经 stop 过）把编码器
     * 收干净。直接调 stop() 语义上是「停但可重启」，而回退 JPEG 路径后
     * 这个实例再也不会被 start —— 必须走彻底释放，否则 codec 句柄泄漏
     * （表现为下一次投屏 createEncoderByType 失败 / 全黑屏）。
     * 内部就是 [release]，幂等。
     */
    fun releaseQuietly() {
        release()
    }

    /**
     * 彻底释放（P0-3：幂等）。
     *
     * 调用方无需关心之前有没有 stop 过 / start 有没有失败过 ——
     * 重复调用是空操作，不会抛 IllegalStateException。
     */
    private fun release() {
        if (released) {
            // 已经收过摊：确保关键状态仍然收敛，直接返回
            running = false
            codec = null
            inputSurface = null
            drainThread = null
            outW = 0
            outH = 0
            outFps = 0
            return
        }
        released = true
        running = false
        // 先收 drain 线程：它拿着 codec 引用，晚一步就可能踩已释放的 codec
        try { drainThread?.interrupt() } catch (_: Throwable) {}
        drainThread = null
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        try { inputSurface?.release() } catch (_: Throwable) {}
        inputSurface = null
        outW = 0
        outH = 0
        outFps = 0
    }
}
