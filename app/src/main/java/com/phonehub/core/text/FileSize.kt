package com.phonehub.core.text

/**
 * 文件大小的可读格式。
 *
 * 纯函数：不碰 Android、不碰状态，输入 `Long` 输出字符串 ——
 * 这也是它能进纯 JVM 单测的原因（本机没有虚拟化，跑不了模拟器）。
 *
 * 规则沿用迁移前的实现，一字未改：
 *   ≥ 1 GiB → `%.2f GB`；≥ 1 MiB → `%.1f MB`；≥ 1 KiB → `%.0f KB`；否则 `"$b B"`。
 *
 * ⚠️ `%.1f MB` 这类格式化依赖默认 Locale：在 `Locale.FRANCE` 下小数点会变成逗号。
 *    纯 JVM 单测里断言要用 `Locale.ROOT`，否则换 region 就红。
 */
fun formatFileSize(bytes: Long): String {
    return when {
        bytes >= 1024L * 1024 * 1024 -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
        bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }
}
