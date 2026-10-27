package com.phonehub.core.model

/**
 * 连接通道、电脑状态、位置点。
 *
 * 纯 Kotlin 数据：**不引用任何 Android 类型**（无 Android import），因此可以在纯 JVM 单测里直接构造。
 * 由 2026-10-28 的 core 分层重构从 ConnectionManager / MainActivity /
 * PhoneHubMirrorService 的嵌套类型搬出，字段与默认值一字未改。
 */

/** 电脑端状态（CPU / 内存 / 累计上传 / 累计下载），由电脑端 pc_status 消息驱动。 */
data class PcStatus(
    val cpu: Float = 0f,
    val mem: Float = 0f,
    val netSent: Long = 0L,
    val netRecv: Long = 0L,
    val at: Long = 0L
)

enum class ConnectionState {
    DISCONNECTED, CONNECTING, CONNECTED
}

enum class ChannelType(val priority: Int) {
    NONE(0), ADB(30), WIFI(20), PAW(10);

    companion object {
        fun fromName(s: String?): ChannelType =
            when (s?.lowercase()) {
                "adb" -> ADB
                "wifi" -> WIFI
                "paw" -> PAW
                else -> NONE
            }
    }
}

data class LocationPoint(
    val lat: Double,
    val lon: Double,
    val timestamp: Long,
    val uploaded: Boolean = false
)
