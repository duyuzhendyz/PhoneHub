package com.phonehub.core.input

/**
 * 归一化坐标 → 像素坐标。
 *
 * 电脑端下发的是 0~1 的归一化坐标（屏幕尺寸无关），手机端要换算成像素再交给
 * 无障碍服务做 tap/swipe。换算本身是纯算术，从
 * `cm_device.kt` 的 `performScreenTouch()` 里抽出来（2026-10-28 core 分层）。
 *
 * 公式保持迁移前完全一致：`(norm * extent).toInt() + offset`
 * （先乘后转 Int 再叠加校准偏移，**不是**先加偏移）。
 *
 * ⚠️ 边界：**不做 clamp**。负数或 >1 的归一化值会算出界外坐标，
 *    原实现就是这样（越界点击由系统丢弃）。要改行为请先看 PITFALLS 里
 *    关于反控坐标校准的记录 —— 桌面端有 `offx/offy` 微调，别在这里偷偷夹住。
 */
data class ScreenPoint(val x: Int, val y: Int)

/** 单点换算。 */
fun toPixel(norm: Float, extent: Int, offset: Int = 0): Int = (norm * extent).toInt() + offset

/** 成对换算（`offx`/`offy` 是桌面端的像素级校准偏移）。 */
fun mapNormalizedToPixel(
    normX: Float,
    normY: Float,
    screenWidth: Int,
    screenHeight: Int,
    offx: Int = 0,
    offy: Int = 0
): ScreenPoint = ScreenPoint(
    toPixel(normX, screenWidth, offx),
    toPixel(normY, screenHeight, offy)
)
