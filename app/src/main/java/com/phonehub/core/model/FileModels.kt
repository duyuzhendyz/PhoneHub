package com.phonehub.core.model

/**
 * 文件传输相关的纯数据。
 *
 * 纯 Kotlin 数据：**不引用任何 Android 类型**（无 Android import），因此可以在纯 JVM 单测里直接构造。
 * 由 2026-10-28 的 core 分层重构从 ConnectionManager / MainActivity /
 * PhoneHubMirrorService 的嵌套类型搬出，字段与默认值一字未改。
 */

data class FileReceiveState(
    val fileId: String,
    val fileName: String,
    val fileSize: Long,
    @Volatile var received: Long = 0,
    @Volatile var partNum: Int = 0
)

// 暂存待下载的文件信息（用户点击"开始下载"后用于触发下载）
data class PendingFileTransfer(
    val fileId: String,
    val fileName: String,
    val fileSize: Long
)

data class TransferProgress(
    val fileId: String,
    val fileName: String,
    val sent: Long,
    val total: Long,
    val receiving: Boolean
)

data class PcDriveInfo(
    val name: String,
    val label: String,
    val total: Long,
    val used: Long,
    val free: Long
)

data class PcFileInfo(
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val modified: Long
)
