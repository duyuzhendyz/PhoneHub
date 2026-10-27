package com.phonehub.core.model

/**
 * 界面用的纯数据（不含 View）。
 *
 * 纯 Kotlin 数据：**不引用任何 Android 类型**（无 Android import），因此可以在纯 JVM 单测里直接构造。
 * 由 2026-10-28 的 core 分层重构从 ConnectionManager / MainActivity /
 * PhoneHubMirrorService 的嵌套类型搬出，字段与默认值一字未改。
 */

// 首页功能项定义：name=显示名，icon=颜文字图标，tabIndex=对应tab索引（-1=文字弹窗）
internal data class FuncInfo(val name: String, val icon: String, val tabIndex: Int)
