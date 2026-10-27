package com.phonehub.core.model

/**
 * 剪贴板条目。
 *
 * 纯 Kotlin 数据：**不引用任何 Android 类型**（无 Android import），因此可以在纯 JVM 单测里直接构造。
 * 由 2026-10-28 的 core 分层重构从 ConnectionManager / MainActivity /
 * PhoneHubMirrorService 的嵌套类型搬出，字段与默认值一字未改。
 */

data class ClipboardItem(
    val content: String,
    val source: String,        // phone / pc / unknown
    val timestamp: Long,
    val favorite: Boolean = false
)
