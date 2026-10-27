package com.phonehub.core.model

/**
 * 投屏/音频/摄像头命令与传输包。
 *
 * 纯 Kotlin 数据：**不引用任何 Android 类型**（无 Android import），因此可以在纯 JVM 单测里直接构造。
 * 由 2026-10-28 的 core 分层重构从 ConnectionManager / MainActivity /
 * PhoneHubMirrorService 的嵌套类型搬出，字段与默认值一字未改。
 */

// S5: 手机投屏命令（启动/停止）- PC→手机方向
// ip/port 是电脑端随命令带下来的投屏目标（电脑可能不在默认网段），可为空
// mode: 0=音视频 1=仅音频 2=仅画面；audio: 0=标准48k 1=高96k 2=很高192k（PC 端两个下拉下发）
data class MirrorCommand(
    val action: String,
    val ip: String? = null,
    val port: Int? = null,
    val mode: Int? = null,
    val audio: Int? = null
) // "start" or "stop"

// S8a: 摄像头推送命令（启动/停止）- PC→手机方向
data class CameraPushCommand(val action: String) // "start" or "stop"

// S8b: 电脑摄像头推送命令（启动/停止）- 手机→PC方向  
data class PcCameraPushCommand(val action: String) // "start" or "stop"

// S6: 声音传输命令（启动/停止）- PC→手机方向
data class AudioControlCommand(val action: String) // "start" or "stop"

// 反向控制：手机端处理 PC 发来的点击/滑动（归一化坐标 + 偏移校准）
data class RemoteCmd(
    val type: String,
    val fx: Float = 0f, val fy: Float = 0f,
    val fx2: Float = 0f, val fy2: Float = 0f,
    val ms: Int = 400,
    val offx: Int = 0, val offy: Int = 0
)

/**
 * 一帧待发送的数据。
 *
 * [tiles] 为 null 表示**整帧**（老格式：body 就是一张完整 JPEG）——
 * 首帧、尺寸变化、以及任何拿不到上一帧可比较的场景都走这条。
 * 非 null 时 body 是**瓦片包**，由 [TilePacket] 打包，电脑端按坐标贴回帧缓冲。
 *
 * [isH264] 为 true 表示 [data] 是 **H.264 Annex-B 裸流片段**（2026-10-18 新增），
 * 此时 [tiles] 必为 null，电脑端走 ffmpeg 解码而不是 JPEG 解码。
 */
internal class FramePacket(
    val seq: Long,
    val tsMs: Long,
    val data: ByteArray,
    val tiles: TileMeta? = null,
    val isH264: Boolean = false,
    val isKey: Boolean = false
)

/**
 * 瓦片包的元信息（随 `X-Tiles` 头一起发）。
 *
 * 格式（都走 ASCII，逗号/分号分隔，避免引入 JSON 解析开销）：
 *   `fw,fh,tw,th,[x,y,len];[x,y,len];...`
 * 电脑端据此把每个瓦片 JPEG 贴到 (x,y)。
 */
internal class TileMeta(
    val frameW: Int,
    val frameH: Int,
    val tileW: Int,
    val tileH: Int,
    /** 每个元素 = (x, y, byteLen)，顺序与 body 里拼接的瓦片一致 */
    val tiles: List<Triple<Int, Int, Int>>
) {
    fun headerValue(): String {
        val sb = StringBuilder(64 + tiles.size * 16)
        sb.append(frameW).append(',').append(frameH).append(',')
            .append(tileW).append(',').append(tileH)
        for ((x, y, len) in tiles) {
            sb.append(';').append(x).append(',').append(y).append(',').append(len)
        }
        return sb.toString()
    }
}

internal class AudioChunk(val seq: Long, val data: ByteArray)
