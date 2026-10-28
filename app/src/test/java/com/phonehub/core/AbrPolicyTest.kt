package com.phonehub.core

import com.phonehub.core.mirror.AbrPolicy
import com.phonehub.core.mirror.AbrSignal
import com.phonehub.core.mirror.FlowSignal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ABR 纯策略的回归测试（纯 JVM，不需要 Robolectric / 模拟器）。
 *
 * 参数全部取自 `PhoneHubMirrorService` 的 companion 实际取值 —— 测试故意**不要**
 * 自己编一套参数，否则改常量时测试不会红，等于没守住。
 *
 * 这些用例钉的都是**真踩过的坑**（见 mirror_abr.kt 的注释）：
 *   · 亚毫秒 RTT 必须按下限计入，不能丢；
 *   · 码率下限必须夹在上限一半以内，否则 coerceIn 抛异常；
 *   · 抗抖动档任何路径都不许超过 800k；
 *   · 码率不变时 streak 也要回写（否则升档永远攒不够）。
 */
class AbrPolicyTest {

    // ── 与 Phonemirrorservice 的 companion 常量保持一致 ──
    private val rttGood = 25.0
    private val rttHigh = 45.0
    private val upStable = 12
    private val downFactor = 0.8
    private val upFactor = 1.1
    private val rttFloor = 1.0
    private val rttMax = 2000.0
    private val minBps = 800_000
    private val maxBps = 14_000_000
    private val perPx = 10        // 与 ABR_MIN_BPS_PER_PX 一致（Int）
    private val ecoMax = 800_000

    private fun decide(
        current: Int,
        rtt: Double,
        streak: Int = 0,
        eco: Boolean = false,
        min: Int = minBps,
        max: Int = maxBps
    ) = AbrPolicy.decide(
        currentBps = current, rttEwmaMs = rtt, goodStreak = streak,
        minBps = min, maxBps = max, ecoActive = eco, ecoMaxBps = ecoMax,
        rttHighMs = rttHigh, rttGoodMs = rttGood, upStable = upStable,
        downFactor = downFactor, upFactor = upFactor
    )

    // ── sanitizeRtt ──────────────────────────────────────────────

    @Test
    fun `rtt 等于 0 时丢弃样本`() {
        // 时钟回拨 / 两次 elapsedRealtime() 读数相等
        assertNull(AbrPolicy.sanitizeRtt(0.0, rttFloor, rttMax))
    }

    @Test
    fun `rtt 为负时丢弃样本`() {
        assertNull(AbrPolicy.sanitizeRtt(-3.0, rttFloor, rttMax))
    }

    @Test
    fun `rtt 超过上限时丢弃样本`() {
        // 超时失败，不代表链路速度
        assertNull(AbrPolicy.sanitizeRtt(2500.0, rttFloor, rttMax))
    }

    @Test
    fun `亚毫秒 rtt 抬到下限而不是丢弃`() {
        // 这是最关键的一条：好链路本来采样就 <1ms，丢掉会导致 ABR 永远升不上去
        assertEquals(1.0, AbrPolicy.sanitizeRtt(0.2, rttFloor, rttMax)!!, 1e-9)
    }

    @Test
    fun `正常 rtt 原样返回`() {
        assertEquals(12.5, AbrPolicy.sanitizeRtt(12.5, rttFloor, rttMax)!!, 1e-9)
    }

    // ── ewma ─────────────────────────────────────────────────────

    @Test
    fun `第一个样本直接作为基准`() {
        assertEquals(30.0, AbrPolicy.ewma(prev = 999.0, sample = 30.0, count = 0), 1e-9)
    }

    @Test
    fun `后续样本按 0_8 与 0_2 加权`() {
        // 10*0.8 + 30*0.2 = 14
        assertEquals(14.0, AbrPolicy.ewma(prev = 10.0, sample = 30.0, count = 5), 1e-9)
    }

    // ── floorBps ─────────────────────────────────────────────────

    @Test
    fun `低分辨率时下限就是常量下限`() {
        // 320x240 = 76,800 px；*10 = 768,000 < 800k → 用常量下限
        assertEquals(minBps, AbrPolicy.floorBps(76_800L, minBps, perPx, maxBps))
    }

    @Test
    fun `中等分辨率时下限按像素放大且未被夹`() {
        // 1280x720 = 921,600 px；*10 = 9,216,000 > maxBps/2 → 夹到 7,000,000
        assertEquals(maxBps / 2, AbrPolicy.floorBps(921_600L, minBps, perPx, maxBps))
    }

    @Test
    fun `高分辨率时下限按像素放大`() {
        // 1080x2340 像素数 2,527,200；*10 = 25,272,000 → 夹到 maxBps/2 = 7,000,000
        assertEquals(maxBps / 2, AbrPolicy.floorBps(2_527_200L, minBps, perPx, maxBps))
    }

    @Test
    fun `下限永远不超过上限的一半`() {
        // 否则 coerceIn(min, max) 在 min > max 时会抛异常（Kotlin 契约）
        val f = AbrPolicy.floorBps(99_999_999L, minBps, perPx, maxBps)
        assertTrue(f <= maxBps / 2)
    }

    // ── decide：降档 ─────────────────────────────────────────────

    @Test
    fun `拥塞时立即降档到 0_8 且清零计数`() {
        val d = decide(current = 2_000_000, rtt = 50.0, streak = 7)
        assertEquals(1_600_000, d.nextBitrateBps)
        assertEquals(0, d.goodStreak)
        assertTrue(d.changed)
    }

    @Test
    fun `降档不会低于下限`() {
        val d = decide(current = minBps, rtt = 50.0)
        assertEquals(minBps, d.nextBitrateBps)
        assertFalse(d.changed)   // 已经在下限，码率没变
    }

    // ── decide：升档 ─────────────────────────────────────────────

    @Test
    fun `好样本不够时不动也不清零`() {
        val d = decide(current = 2_000_000, rtt = 10.0, streak = 3)
        assertEquals(2_000_000, d.nextBitrateBps)
        assertEquals(4, d.goodStreak)    // 计数要涨
        assertFalse(d.changed)
    }

    @Test
    fun `连续够好样本才升一档并清零`() {
        val d = decide(current = 2_000_000, rtt = 10.0, streak = upStable - 1)
        assertEquals(2_200_000, d.nextBitrateBps)   // 2_000_000 * 1.1
        assertEquals(0, d.goodStreak)
        assertTrue(d.changed)
    }

    @Test
    fun `升档不会超过上限`() {
        val d = decide(current = maxBps, rtt = 10.0, streak = upStable - 1)
        assertEquals(maxBps, d.nextBitrateBps)
        assertFalse(d.changed)
    }

    // ── decide：中间区间 ─────────────────────────────────────────

    @Test
    fun `中间区间码率不动且计数缓慢回落`() {
        val d = decide(current = 3_000_000, rtt = 35.0, streak = 5)
        assertEquals(3_000_000, d.nextBitrateBps)
        assertEquals(4, d.goodStreak)
        assertFalse(d.changed)
    }

    @Test
    fun `中间区间计数已为 0 时不会变成负数`() {
        val d = decide(current = 3_000_000, rtt = 35.0, streak = 0)
        assertEquals(0, d.goodStreak)
    }

    // ── decide：抗抖动档硬顶 ─────────────────────────────────────

    @Test
    fun `抗抖动档下即使上限很高也被硬顶`() {
        // 模拟"abrMax 残留在 14M、但用户开着抗抖动档"的异常路径
        val d = decide(current = 6_000_000, rtt = 10.0, streak = upStable - 1, eco = true)
        assertTrue("抗抖动档必须硬顶到 800k，实际 ${d.nextBitrateBps}", d.nextBitrateBps <= ecoMax)
    }

    @Test
    fun `抗抖动档下当前码率已低于硬顶时保持不变`() {
        val d = decide(current = 500_000, rtt = 35.0, streak = 0, eco = true, min = 100_000)
        assertEquals(500_000, d.nextBitrateBps)
    }

    // ══════════════════════════════════════════════════════════════
    // 积压判据（2026-10-28，借鉴 LinkOS 的 video_feedback）
    // ──────────────────────────────────────────────────────────────
    // 为什么必须单测这一段：它取代 RTT 成为主判据，而 PC 端真实积压很难在
    // 开发机上复现（要真投屏 + 真卡顿）。阈值一旦写错，表现是「码率乱跳」，
    // 或者「积压再多也不降档」—— 后者会让延迟一路涨到不可用。
    // ══════════════════════════════════════════════════════════════

    private fun decideFlow(
        current: Int,
        queued: Long,
        age: Long,
        streak: Int = 0,
        eco: Boolean = false,
        min: Int = minBps,
        max: Int = maxBps
    ) = AbrPolicy.decide(
        currentBps = current, rttEwmaMs = 0.0, goodStreak = streak,
        minBps = min, maxBps = max, ecoActive = eco, ecoMaxBps = ecoMax,
        rttHighMs = rttHigh, rttGoodMs = rttGood, upStable = upStable,
        downFactor = downFactor, upFactor = upFactor,
        flow = FlowSignal(queuedBytes = queued, receiverAgeMs = age)
    )

    @Test
    fun `积压超过 512KiB 立即降档`() {
        val d = decideFlow(current = 2_000_000, queued = 524_288, age = 10)
        assertEquals(1_600_000, d.nextBitrateBps)
        assertEquals(AbrSignal.FLOW, d.signal)
        assertEquals(0, d.goodStreak)
    }

    @Test
    fun `接收端延迟超过 180ms 也降档（即使积压很小）`() {
        // RTT 判据抓不到的场景：网络很快，但 PC 端解码/渲染跟不上
        val d = decideFlow(current = 2_000_000, queued = 1024, age = 180)
        assertEquals(1_600_000, d.nextBitrateBps)
        assertEquals(AbrSignal.FLOW, d.signal)
    }

    @Test
    fun `积压与延迟都健康时攒好样本`() {
        val d = decideFlow(current = 2_000_000, queued = 65_535, age = 59, streak = 3)
        assertEquals(2_000_000, d.nextBitrateBps)   // 没攒够 12 次，不升
        assertEquals(4, d.goodStreak)
        assertFalse(d.changed)
        assertEquals(AbrSignal.FLOW, d.signal)
    }

    @Test
    fun `积压判据下连续好样本也会升档`() {
        val d = decideFlow(current = 2_000_000, queued = 1024, age = 20, streak = upStable - 1)
        assertEquals(2_200_000, d.nextBitrateBps)
        assertEquals(0, d.goodStreak)
        assertTrue(d.changed)
    }

    @Test
    fun `积压在中间区时不动并回落计数`() {
        // 100 KiB / 100 ms 落在 [64KiB,512KiB) 与 [60ms,180ms) 之间
        val d = decideFlow(current = 3_000_000, queued = 102_400, age = 100, streak = 5)
        assertEquals(3_000_000, d.nextBitrateBps)
        assertEquals(4, d.goodStreak)
        assertFalse(d.changed)
    }

    @Test
    fun `积压判据同样受抗抖动档硬顶约束`() {
        val d = decideFlow(current = 6_000_000, queued = 0, age = 0,
                           streak = upStable - 1, eco = true)
        assertTrue("抗抖动档必须硬顶到 800k，实际 ${d.nextBitrateBps}", d.nextBitrateBps <= ecoMax)
    }

    @Test
    fun `没有积压反馈时退回 RTT 判据`() {
        // flow = null = 老 PC 端 / 反馈已过期，行为必须与迁移前完全一致
        val d = decide(current = 2_000_000, rtt = 50.0, streak = 7)
        assertEquals(1_600_000, d.nextBitrateBps)
        assertEquals(AbrSignal.RTT, d.signal)
    }

    @Test
    fun `给了积压就完全忽略 RTT`() {
        // RTT 爆表但积压健康 → 不该降档（这正是"链路快但对端慢"的反向情形）
        val d = AbrPolicy.decide(
            currentBps = 2_000_000, rttEwmaMs = 999.0, goodStreak = 0,
            minBps = minBps, maxBps = maxBps, ecoActive = false, ecoMaxBps = ecoMax,
            rttHighMs = rttHigh, rttGoodMs = rttGood, upStable = upStable,
            downFactor = downFactor, upFactor = upFactor,
            flow = FlowSignal(queuedBytes = 1024, receiverAgeMs = 20)
        )
        assertEquals(AbrSignal.FLOW, d.signal)
        assertEquals(2_000_000, d.nextBitrateBps)
        assertEquals(1, d.goodStreak)
    }

    @Test
    fun `积压降档不会跌破下限`() {
        val d = decideFlow(current = minBps, queued = 999_999, age = 500)
        assertEquals(minBps, d.nextBitrateBps)
        assertFalse(d.changed)
    }
}
