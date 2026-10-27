package com.phonehub.core.model

/**
 * 截图批注操作（不含 Path/RectF 的那几种）。
 *
 * 纯 Kotlin 数据：**不引用任何 Android 类型**（无 Android import），因此可以在纯 JVM 单测里直接构造。
 * 由 2026-10-28 的 core 分层重构从 ConnectionManager / MainActivity /
 * PhoneHubMirrorService 的嵌套类型搬出，字段与默认值一字未改。
 */

internal class ArrowOp(val sx: Float, val sy: Float, var ex: Float, var ey: Float, val color: Int, val width: Float)

internal class TextOp(val text: String, val x: Float, val y: Float, val color: Int, val size: Float)

internal class MosaicOp(val points: MutableList<Pair<Float, Float>>)
