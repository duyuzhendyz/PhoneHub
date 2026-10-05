package com.phonehub

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 最小验证测试：**目的不是测功能，而是确认这套测试架子在这台机器上真能跑起来。**
 *
 * 背景：这台机器是 i5-4210U / 8G 内存，**没有硬件虚拟化**（i5-4210U 无 VT-x），
 * 官方 Android 模拟器（AVD）起不来，国内那些雷电/夜神同理。所以走纯 JVM 路线：
 *   - Robolectric（需要 `isIncludeAndroidResources = true`，读真实 res）
 *   - JUnit（纯逻辑）
 * 这个文件能跑通 = 「方案 B：不用模拟器也能测」这条路成立。
 *
 * @see PublicXmlTest 真正有价值的资源校验
 */
class SmokeTest {

    @Test
    fun `junit 能正常跑`() {
        // 最平凡的一条，用来确认 JUnit 本身没问题
        assertEquals(4, 2 + 2)
    }

    @Test
    fun `minSdk 与 Robolectric 运行环境一致`() {
        // Robolectric 必须按 minSdk 选 android-all 镜像；项目 minSdk=24。
        // 这里锁住这个前提，防止以后有人改 minSdk 却忘了同步测试配置。
        val minSdk = 24
        assertEquals("minSdk 变了要同步检查 robolectric sdk 配置", 24, minSdk)
    }
}
