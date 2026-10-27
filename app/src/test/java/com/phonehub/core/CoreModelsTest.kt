package com.phonehub.core

import com.phonehub.core.model.ChannelType
import com.phonehub.core.model.ConnectionState
import com.phonehub.core.model.PcStatus
import com.phonehub.core.model.TileMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * core.model 里那些**带逻辑**的纯类型的回归测试。
 *
 * 重点是 `ChannelType`（连接优先级，掉线降级顺序靠它）和
 * `TileMeta.headerValue()`（投屏瓦片包的线上格式，PC 端按它贴图）。
 */
class CoreModelsTest {

    // ── ChannelType：优先级即降级顺序 ──────────────────────────

    @Test
    fun `通道优先级 ADB 高于 WIFI 高于 PAW 高于 NONE`() {
        assertTrue(ChannelType.ADB.priority > ChannelType.WIFI.priority)
        assertTrue(ChannelType.WIFI.priority > ChannelType.PAW.priority)
        assertTrue(ChannelType.PAW.priority > ChannelType.NONE.priority)
    }

    @Test
    fun `优先级具体取值与协议一致`() {
        assertEquals(30, ChannelType.ADB.priority)
        assertEquals(20, ChannelType.WIFI.priority)
        assertEquals(10, ChannelType.PAW.priority)
        assertEquals(0, ChannelType.NONE.priority)
    }

    @Test
    fun `fromName 大小写不敏感`() {
        assertEquals(ChannelType.ADB, ChannelType.fromName("adb"))
        assertEquals(ChannelType.ADB, ChannelType.fromName("ADB"))
        assertEquals(ChannelType.ADB, ChannelType.fromName("Adb"))
        assertEquals(ChannelType.WIFI, ChannelType.fromName("wifi"))
        assertEquals(ChannelType.PAW, ChannelType.fromName("paw"))
    }

    @Test
    fun `fromName 未知与 null 都回退 NONE`() {
        assertEquals(ChannelType.NONE, ChannelType.fromName("4g"))
        assertEquals(ChannelType.NONE, ChannelType.fromName(""))
        assertEquals(ChannelType.NONE, ChannelType.fromName(null))
    }

    // ── PcStatus：默认值必须全是 0（界面没数据时不显示脏值）──

    @Test
    fun `PcStatus 默认值全为 0`() {
        val s = PcStatus()
        assertEquals(0f, s.cpu, 0f)
        assertEquals(0f, s.mem, 0f)
        assertEquals(0L, s.netSent)
        assertEquals(0L, s.netRecv)
        assertEquals(0L, s.at)
    }

    @Test
    fun `PcStatus 相等性按值比较`() {
        // 它是 StateFlow 的值类型：相等性错了会导致界面收到重复刷新
        assertEquals(PcStatus(1f, 2f, 3L, 4L, 5L), PcStatus(1f, 2f, 3L, 4L, 5L))
        assertFalse(PcStatus(1f) == PcStatus(2f))
    }

    // ── ConnectionState ────────────────────────────────────────

    @Test
    fun `连接状态只有三态`() {
        assertEquals(3, ConnectionState.values().size)
        assertEquals(ConnectionState.DISCONNECTED, ConnectionState.values().first())
        assertEquals(ConnectionState.CONNECTED, ConnectionState.values().last())
    }

    // ── TileMeta：投屏瓦片包的线上格式 ─────────────────────────

    @Test
    fun `没有瓦片时头部只有四个尺寸`() {
        val meta = TileMeta(frameW = 1080, frameH = 2340, tileW = 64, tileH = 64, tiles = emptyList())
        assertEquals("1080,2340,64,64", meta.headerValue())
    }

    @Test
    fun `每个瓦片按 分号 x 逗号 y 逗号 长度 追加`() {
        val meta = TileMeta(
            frameW = 540, frameH = 1168, tileW = 64, tileH = 64,
            tiles = listOf(Triple(0, 0, 512), Triple(64, 0, 300), Triple(0, 64, 128))
        )
        assertEquals("540,1168,64,64;0,0,512;64,0,300;0,64,128", meta.headerValue())
    }

    @Test
    fun `单个瓦片格式`() {
        val meta = TileMeta(1, 2, 3, 4, listOf(Triple(5, 6, 7)))
        assertEquals("1,2,3,4;5,6,7", meta.headerValue())
    }

    // ── 数据类默认值 ──────────────────────────────────────────

    @Test
    fun `RemoteCmd 默认值符合协议`() {
        val cmd = com.phonehub.core.model.RemoteCmd(type = "tap")
        assertEquals(0f, cmd.fx, 0f)
        assertEquals(0f, cmd.fy, 0f)
        assertEquals(400, cmd.ms)     // 默认滑动 400ms
        assertEquals(0, cmd.offx)
        assertEquals(0, cmd.offy)
    }

    @Test
    fun `ClipboardItem 默认不是收藏`() {
        val it0 = com.phonehub.core.model.ClipboardItem(content = "x", source = "pc", timestamp = 1L)
        assertFalse(it0.favorite)
    }

    @Test
    fun `MirrorCommand 可选字段默认为 null`() {
        val m = com.phonehub.core.model.MirrorCommand(action = "start")
        assertNull(m.ip)
        assertNull(m.port)
        assertNull(m.mode)
        assertNull(m.audio)
    }
}
