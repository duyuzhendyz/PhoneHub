package com.phonehub.core

import com.phonehub.core.input.mapNormalizedToPixel
import com.phonehub.core.input.toPixel
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 归一化坐标 → 像素坐标的回归测试。
 *
 * 这是反控（电脑点手机屏幕）的换算核心。公式刻意保持"先乘后取整再加偏移"，
 * 因为桌面端的 `offx/offy` 是针对**取整后像素**校准的：
 * 若改成先加偏移再取整，同一组校准值会整体偏 1 像素。
 */
class CoordinateMapperTest {

    @Test
    fun `中心点映射到屏幕中心`() {
        assertEquals(540, toPixel(0.5f, 1080))
        assertEquals(1200, toPixel(0.5f, 2400))
    }

    @Test
    fun `两端点分别映射到 0 与最后一个像素`() {
        assertEquals(0, toPixel(0f, 1080))
        // 1.0 * 1080 = 1080（越界 1 像素是原实现行为，不做 clamp）
        assertEquals(1080, toPixel(1f, 1080))
    }

    @Test
    fun `偏移量在取整之后叠加`() {
        // 0.5*1080 = 540，+3 → 543
        assertEquals(543, toPixel(0.5f, 1080, offset = 3))
        assertEquals(537, toPixel(0.5f, 1080, offset = -3))
    }

    @Test
    fun `带小数的归一化值向零取整`() {
        // 0.3333 * 1080 = 359.964 → 359（toInt 是截断不是四舍五入）
        assertEquals(359, toPixel(0.3333f, 1080))
    }

    @Test
    fun `成对映射与单独映射一致`() {
        val p = mapNormalizedToPixel(0.25f, 0.75f, 1080, 2400, offx = 2, offy = -5)
        assertEquals(toPixel(0.25f, 1080, 2), p.x)
        assertEquals(toPixel(0.75f, 2400, -5), p.y)
    }

    @Test
    fun `横竖屏切换只影响宽高参数不影响公式`() {
        // 同一个归一化点，横屏竖屏算出的像素不同
        val portrait = mapNormalizedToPixel(0.5f, 0.5f, 1080, 2400)
        val landscape = mapNormalizedToPixel(0.5f, 0.5f, 2400, 1080)
        assertEquals(540, portrait.x)
        assertEquals(1200, portrait.y)
        assertEquals(1200, landscape.x)
        assertEquals(540, landscape.y)
    }
}
