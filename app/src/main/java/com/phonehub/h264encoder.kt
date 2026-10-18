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
 *   · 用 `KEY_PREPEND_HEADER_TO_SYNC_FRAMES` 让每个 I 帧自带 SPS/PPS，
 *     这样电脑端**任何时刻**接流都能立刻解出画面（不用等参数集）
 */
class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val bitrate: Int,
    private val fps: Int,
    private val onNal: (ByteArray, Boolean, Long) -> Unit,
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
        private const val TAG = "PhH264"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        // 等待编码器出数据的超时（微秒）。太小会空转，太大会拖延迟。
        private const val DEQUEUE_TIMEOUT_US = 10_000L
    }

    @Volatile private var running = false
    private var codec: MediaCodec? = null
    private var drainThread: Thread? = null
    private var inputSurface: Surface? = null

    /** 请求立刻编一个 I 帧（电脑端新接入 / 尺寸变化时用）。 */
    fun requestKeyFrame() {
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
     */
    fun start(): Surface? {
        if (running) return inputSurface
        return try {
            // ⚠️ 分辨率必须按 4 对齐（该机 <Limit name="alignment" value="4x4"/>）。
            //    非 4 倍数会让 configure 抛 CodecException: Error 0x80001001。
            //    对齐后的值由 H264Encoder.alignedW/H 暴露，供上报 X-Frame-W/H 用。
            val w4 = alignedW(width)
            val h4 = alignedH(height)
            val format = MediaFormat.createVideoFormat(MIME, w4, h4).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                // 1 秒一个 I 帧：中途接入最多等 1 秒；再短会明显增加码率
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                // ⚠️ 不要加下面这些"优化"参数 —— 实测荣耀 9X（麒麟 810 / Android 10）
                //    的 OMX 编码器不认识，configure 直接抛 CodecException: Error 0x80001001
                //    （"不支持的配置"）：
                //      KEY_PREPEND_HEADER_TO_SYNC_FRAMES / KEY_LATENCY / KEY_PRIORITY
                //    所以只保留最基础的 4 个参数（COLOR_FORMAT/BIT_RATE/FRAME_RATE/I_FRAME_INTERVAL），
                //    这是所有 Android 编码器都保证支持的集合。
            }
            val c = MediaCodec.createEncoderByType(MIME)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = c.createInputSurface()
            c.start()
            codec = c
            inputSurface = surface
            running = true
            startDrain()
            Log.i(TAG, "H.264 硬编码启动 ${width}x$height @${fps}fps ${bitrate / 1000}kbps")
            surface
        } catch (e: Throwable) {
            Log.e(TAG, "H.264 编码器启动失败", e)
            onError("${e.javaClass.simpleName}: ${e.message}")
            release()
            null
        }
    }

    private fun startDrain() {
        drainThread = Thread({
            val info = MediaCodec.BufferInfo()
            while (running) {
                val c = codec ?: break
                try {
                    val idx = c.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                    if (idx >= 0) {
                        val buf: ByteBuffer? = c.getOutputBuffer(idx)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val out = ByteArray(info.size)
                            buf.get(out)
                            // flags 里带 CODEC_CONFIG 的是 SPS/PPS，和帧一起送
                            val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            onNal(out, key, System.currentTimeMillis())
                        }
                        c.releaseOutputBuffer(idx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        Log.i(TAG, "输出格式: ${c.outputFormat}")
                    }
                    // INFO_TRY_AGAIN_LATER 就继续等，不用处理
                } catch (e: IllegalStateException) {
                    break          // 编码器已释放
                } catch (e: Throwable) {
                    if (running) Log.e(TAG, "取编码数据失败", e)
                    break
                }
            }
        }, "mirror-h264-drain")
        drainThread?.isDaemon = true
        drainThread?.start()
    }

    fun stop() {
        running = false
        try { drainThread?.interrupt() } catch (_: Throwable) {}
        drainThread = null
        try { inputSurface?.release() } catch (_: Throwable) {}
        inputSurface = null
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
    }

    private fun release() {
        running = false
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        try { inputSurface?.release() } catch (_: Throwable) {}
        inputSurface = null
    }
}
