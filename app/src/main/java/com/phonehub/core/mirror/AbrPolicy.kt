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
/**
 * 接收端回报的拥塞信号（借鉴 LinkOS 的 `video_feedback`）。
 *
 * 为什么不能只看 RTT：RTT 小 ≠ 对端吃得下。PC 端 ffmpeg 解码慢、`/stream` 抢不到
 * GIL、窗口渲染卡的时候，POST 往返依然很快，而解码在悄悄积压 —— 此时 RTT 判据
 * 会认为"链路很好"继续升码率，把积压推得更高。
 *
 * @param queuedBytes    积压代理量：喂进解码器但还没解出成帧的字节数
 * @param receiverAgeMs  距上次成功解出帧的毫秒数（解码断供会一直涨）
 */
data class FlowSignal(val queuedBytes: Long, val receiverAgeMs: Long)

/** 这次决策用的是哪路信号（写进日志/统计，排障时一眼看出是"积压"还是"RTT"判的）。 */
enum class AbrSignal { RTT, FLOW }

data class AbrDecision(
    /** 决策后的目标码率（已 clamp） */
    val nextBitrateBps: Int,
    /** 决策后的「连续好样本」计数（无论码率是否变化都要回写） */
    val goodStreak: Int,
    /** 码率是否真的变了；false 表示调用方不必重设编码器、不必更新"上次变更时间" */
    val changed: Boolean,
    /** 本次判据来源：有积压反馈就是 FLOW，否则退回 RTT */
    val signal: AbrSignal = AbrSignal.RTT
)

object AbrPolicy {

    // ── 积压判据的阈值（来自 LinkOS 的实测经验值，2026-10-28）──────────────
    //  · 坏：积压 ≥ 512 KiB 或 距上次解帧 ≥ 180ms
    //  · 好：积压 < 64 KiB 且 距上次解帧 < 60ms
    //  这两对数字之间是"中间区"：不动码率、让好样本计数缓慢回落，
    //  避免"好一下坏一下"也攒够升档次数（与 RTT 判据的中间区语义一致）。
    const val FLOW_QUEUED_BAD_BYTES = 524_288L      // 512 KiB
    const val FLOW_QUEUED_GOOD_BYTES = 65_536L      // 64 KiB
    const val FLOW_AGE_BAD_MS = 180L
    const val FLOW_AGE_GOOD_MS = 60L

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
     * **判据优先级**：给了 [flow]（接收端回报的积压水位）就用它，否则退回 [rttEwmaMs]。
     * 这是 2026-10-28 加的分支 —— 老路径（只看 RTT）逐字未改，所以
     * PC 端没升级 / 没回报积压时行为与以前**完全一致**。
     *
     * RTT 判据（老路径）：
     *   rtt > [rttHighMs] → 立即降 `downFactor`，好样本计数清零；
     *   rtt < [rttGoodMs] → 好样本 +1，攒够 [upStable] 次才升 `upFactor` 并清零；
     *   中间区间        → 码率不动，好样本计数缓慢回落。
     *
     * 积压判据（新路径，阈值见 [FLOW_QUEUED_BAD_BYTES] 等）：
     *   坏 = 积压 ≥ [queuedBadBytes] **或** 延迟 ≥ [ageBadMs] → 立即降档 + 清零；
     *   好 = 积压 < [queuedGoodBytes] **且** 延迟 < [ageGoodMs] → 好样本 +1（攒够才升）；
     *   中间            → 不动；计数回落。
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
        upFactor: Double,
        flow: FlowSignal? = null,
        queuedBadBytes: Long = FLOW_QUEUED_BAD_BYTES,
        queuedGoodBytes: Long = FLOW_QUEUED_GOOD_BYTES,
        ageBadMs: Long = FLOW_AGE_BAD_MS,
        ageGoodMs: Long = FLOW_AGE_GOOD_MS
    ): AbrDecision {
        var target = currentBps
        var streak = goodStreak
        val signal = if (flow != null) AbrSignal.FLOW else AbrSignal.RTT
        val congested: Boolean
        val healthy: Boolean
        if (flow != null) {
            // ⚠️ 2026-10-28 修（自测发现的误判环路）：
            //   receiverAgeMs 单独变大**不代表**对端拥塞 —— 手机没在发帧（息屏、静止画面、
            //   编码器抖动）时 age 同样会涨。把它当成"坏"，会让 ABR 一路降档，
            //   降档又让编码器更吃力 → 更卡，形成正反馈。
            //   所以：只有**确实有数据积压在接收端**（queued > 0）时，age 才算证据。
            congested = flow.queuedBytes >= queuedBadBytes ||
                (flow.queuedBytes > 0 && flow.receiverAgeMs >= ageBadMs)
            healthy = flow.queuedBytes < queuedGoodBytes && flow.receiverAgeMs < ageGoodMs
        } else {
            congested = rttEwmaMs > rttHighMs
            healthy = rttEwmaMs < rttGoodMs
        }
        when {
            congested -> {
                target = (target * downFactor).toInt()
                streak = 0
            }
            healthy -> {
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
        return AbrDecision(target, streak, target != currentBps, signal)
    }
}
