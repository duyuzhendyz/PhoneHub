package com.phonehub.core.mirror

/**
 * 自适应码率（ABR）的**纯策略**。
 *
 * 从 `mirror_abr.kt` 的 `measureRtt` / `resetAbrState` / `maybeAdaptBitrate` 里
 * 把「算术 + 分支」抽出来（2026-10-28 core 分层）。留在原地的只有副作用：
 * 读时钟、加锁、写 `abrBitrate` 字段、调 `enc.setBitrate()`、打日志。
 *
 * 为什么值得单独抽：这三段是投屏体验的核心策略，却原来只能靠真机投屏观察
 * 「画面糊不糊」来验证。抽成纯函数后可以用单测钉住这些**曾经踩过坑**的边界：
 *
 *  · 亚毫秒 RTT 必须按下限计入，不能丢弃（否则好链路一个样本都采不到，
 *    EWMA 停在旧高位 → ABR 认为一直拥塞 → 码率被打到底再也升不回来）；
 *  · 码率下限要按像素数缩放，且必须**夹在上限的一半以内**
 *    （否则 `coerceIn(min, max)` 在 min > max 时抛异常）；
 *  · 抗抖动档必须**硬顶**，任何路径都不许超过 `ecoMaxBps`。
 */
data class AbrDecision(
    /** 决策后的目标码率（已 clamp） */
    val nextBitrateBps: Int,
    /** 决策后的「连续好样本」计数（无论码率是否变化都要回写） */
    val goodStreak: Int,
    /** 码率是否真的变了；false 表示调用方不必重设编码器、不必更新"上次变更时间" */
    val changed: Boolean
)

object AbrPolicy {

    /**
     * 校验一次 RTT 采样。
     *
     * @return 可用的 RTT（已按下限抬升）；`null` 表示该样本必须丢弃
     *         —— 时钟回拨/异常（≤0）或超时失败（> [maxMs]）。
     */
    fun sanitizeRtt(rawMs: Double, floorMs: Double, maxMs: Double): Double? {
        if (rawMs <= 0.0 || rawMs > maxMs) return null
        return if (rawMs < floorMs) floorMs else rawMs
    }

    /**
     * EWMA 更新。`count == 0` 表示这是第一个样本，直接当基准（不衰减）。
     */
    fun ewma(prev: Double, sample: Double, count: Int): Double {
        return if (count == 0) sample else prev * 0.8 + sample * 0.2
    }

    /**
     * 与分辨率无关的码率下限。
     *
     * `max(minBps, px * perPx)`，再夹到 `maxBps / 2` 以内。
     * 夹上限是必须的：`coerceIn(min, max)` 在 `min > max` 时会**抛异常**
     * （Kotlin 契约），而 px 很大时 `px * perPx` 能超过 `maxBps`。
     *
     * 全程用 Long 整数运算 —— 与原实现一致（`ABR_MIN_BPS_PER_PX` 是 Int=10，
     * 所以 `px * perPx` 本来就是整数乘）。改成 Double 会引入四舍五入差异。
     */
    fun floorBps(px: Long, minBps: Int, perPx: Int, maxBps: Int): Int {
        val pxFloor = px * perPx
        return minOf(maxOf(minBps.toLong(), pxFloor), (maxBps / 2).toLong()).toInt()
    }

    /**
     * 一次 ABR 决策（纯算术，无副作用）。
     *
     * 规则（与迁移前逐字一致）：
     *   rtt > [rttHighMs] → 立即降 `downFactor`，好样本计数清零；
     *   rtt < [rttGoodMs] → 好样本 +1，攒够 [upStable] 次才升 `upFactor` 并清零；
     *   中间区间        → 码率不动，好样本计数缓慢回落（避免"好一下坏一下"也攒够）。
     *
     * 之后一律 clamp 到 `[minBps, maxBps]`；`ecoActive` 时再硬顶 [ecoMaxBps]。
     */
    fun decide(
        currentBps: Int,
        rttEwmaMs: Double,
        goodStreak: Int,
        minBps: Int,
        maxBps: Int,
        ecoActive: Boolean,
        ecoMaxBps: Int,
        rttHighMs: Double,
        rttGoodMs: Double,
        upStable: Int,
        downFactor: Double,
        upFactor: Double
    ): AbrDecision {
        var target = currentBps
        var streak = goodStreak
        when {
            rttEwmaMs > rttHighMs -> {
                target = (target * downFactor).toInt()
                streak = 0
            }
            rttEwmaMs < rttGoodMs -> {
                streak++
                if (streak >= upStable) {
                    target = (target * upFactor).toInt()
                    streak = 0
                }
            }
            else -> {
                if (streak > 0) streak--
            }
        }
        target = target.coerceIn(minBps, maxBps)
        if (ecoActive) target = minOf(target, ecoMaxBps)
        return AbrDecision(target, streak, target != currentBps)
    }
}
