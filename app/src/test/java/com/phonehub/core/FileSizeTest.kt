package com.phonehub.core

import com.phonehub.core.text.formatFileSize
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Locale

/**
 * 文件大小格式化的回归测试。
 *
 * ⚠️ `"%.1f MB".format(...)` 走默认 Locale：`Locale.FRANCE` 下会输出 `1,5 MB`。
 *    实现保持原样（不改成 Locale.ROOT 以免改变线上表现），但测试必须固定 Locale，
 *    否则换机器 region 就红 —— 这是这类测试最常见的假失败来源。
 */
class FileSizeTest {

    private lateinit var original: Locale

    @Before
    fun setUp() {
        original = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After
    fun tearDown() {
        Locale.setDefault(original)
    }

    @Test
    fun `小于 1KB 显示字节数`() {
        assertEquals("0 B", formatFileSize(0))
        assertEquals("1 B", formatFileSize(1))
        assertEquals("1023 B", formatFileSize(1023))
    }

    @Test
    fun `KB 档不带小数`() {
        assertEquals("1 KB", formatFileSize(1024))
        assertEquals("3 KB", formatFileSize(3072))
    }

    @Test
    fun `MB 档保留一位小数`() {
        assertEquals("1.0 MB", formatFileSize(1024L * 1024))
        assertEquals("1.5 MB", formatFileSize((1.5 * 1024 * 1024).toLong()))
    }

    @Test
    fun `GB 档保留两位小数`() {
        assertEquals("1.00 GB", formatFileSize(1024L * 1024 * 1024))
        assertEquals("2.50 GB", formatFileSize((2.5 * 1024 * 1024 * 1024).toLong()))
    }

    @Test
    fun `档位边界按 1024 进位`() {
        // 1024 KiB 才进 MB 档
        assertEquals("1.0 MB", formatFileSize(1024L * 1024))
        // ⚠️ 边界下面那 1 字节：1023.999 KiB 被 "%.0f" 四舍五入成 **1024 KB**。
        //    这是迁移前就有的表现（不是本次重构引入），测试如实钉住它 ——
        //    将来若改成 "1023 KB" 或加一位小数，这里会红，提醒先确认 PC 端/
        //    通知文案是否依赖这个格式。
        assertEquals("1024 KB", formatFileSize(1024L * 1024 - 1))
    }

    @Test
    fun `负数按字节档兜底不抛异常`() {
        // 现实中不会出现，但格式函数不该因为脏数据崩掉
        assertEquals("-1 B", formatFileSize(-1))
    }
}
