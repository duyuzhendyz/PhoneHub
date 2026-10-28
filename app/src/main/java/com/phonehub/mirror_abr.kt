package com.phonehub
import com.phonehub.core.mirror.AbrPolicy
import com.phonehub.core.mirror.AbrSignal
import com.phonehub.core.mirror.FlowSignal



import com.phonehub.PhoneHubMirrorService.Companion.TAG
import com.phonehub.PhoneHubMirrorService.Companion._fpsFlow
import com.phonehub.PhoneHubMirrorService.Companion.ECO_MAX_BPS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_RTT_GOOD_MS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_RTT_HIGH_MS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_MIN_SAMPLES
import com.phonehub.PhoneHubMirrorService.Companion.ABR_UP_STABLE
import com.phonehub.PhoneHubMirrorService.Companion.ABR_DOWN_FACTOR
import com.phonehub.PhoneHubMirrorService.Companion.ABR_UP_FACTOR
import com.phonehub.PhoneHubMirrorService.Companion.ABR_MIN_INTERVAL_MS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_BACKLOG_SAMPLE_MS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_MIN_DWELL_MS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_FLOW_FRESH_MS
import com.phonehub.PhoneHubMirrorService.Companion.KEY_REQ_MIN_INTERVAL_MS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_MIN_BPS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_MIN_BPS_PER_PX
import com.phonehub.PhoneHubMirrorService.Companion.ABR_MAX_BPS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_ECO_MIN_BPS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_RTT_FLOOR_MS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_RTT_MAX_MS
import com.phonehub.PhoneHubMirrorService.Companion.getDebugInfo
import com.phonehub.PhoneHubMirrorService.Companion.setDebugInfo
import com.phonehub.PhoneHubMirrorService.Companion.isEcoTier
import com.phonehub.core.model.FramePacket
import com.phonehub.core.model.TileMeta
import com.phonehub.PhoneHubMirrorService.PcSender
import com.phonehub.core.model.AudioChunk
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.Manifest
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

    /** 记录一次上传请求的 RTT。 */
    /**
     * 记录一次上传请求的 RTT（P1-1：补下限保护）。
     *
     * ⚠️ 为什么必须设下限：`uploadFrame()` 里 t0/t1 都用
     *    `SystemClock.elapsedRealtime()`，而这是**毫秒级**时钟。
     *    局域网内一个 32KB 批次的 POST 常常 **< 1ms**（连接复用 + 本地回环），
     *    于是 elapsedRealtime() 两次读数相等 → rtt == 0.0。
     *    老代码 `if (rtt <= 0.0) return` 把这批样本**整批丢弃**，
     *    后果不是"少几个样本"而是：链路越好、丢得越干净 ——
     *    弱网时反而能正常采样（RTT 大），好链路时一个样本都不进，
     *    EWMA 长期停在很久以前的高位值上 → ABR 永远认为在拥塞 →
     *    码率被打到底（[ABR_MIN_BPS]）且再也升不回来。
     *
     *    现在：0 < rtt < 下限 的样本按 [ABR_RTT_FLOOR_MS] 计入
     *    （它们确实代表"很快"，这正是升档需要的证据），
     *    只有 rtt <= 0（时钟回拨/异常）和 > 上限（超时失败）才丢弃。
     */
    internal fun PhoneHubMirrorService.measureRtt(t0: Long, t1: Long) {
        if (!usingH264) return
        // 过滤（≤0 / 超时丢弃）+ 亚毫秒下限：见 core/mirror/AbrPolicy.sanitizeRtt 注释
        val rtt = AbrPolicy.sanitizeRtt((t1 - t0).toDouble(), ABR_RTT_FLOOR_MS, ABR_RTT_MAX_MS)
            ?: return
        synchronized(abrLock) {
            abrRttEwma = AbrPolicy.ewma(abrRttEwma, rtt, abrRttCount)
            abrRttCount++
        }
    }

    /**
     * ABR 状态复位（P1-2）。
     *
     * ⚠️ 为什么需要：`abrGoodStreak`（连续"好"样本次数）在**跨投屏会话**
     *    之间不会自动清零。上一次投屏攒到 11 次好样本，用户停止投屏、
     *    换个网络重新开始，第二次第 1 个好样本就让 streak 到 12 →
     *    **立刻升档**，"谨慎进攻"的语义完全失效（网络还没探明白就加码率，
     *    紧接着又拥塞降档，画面质量"呼吸"）。
     *
     *    setupDisplay() 每次建虚拟屏都会调它，所以"重置分辨率/方向/
     *    H.264 开关"这些重建路径也一并覆盖到了。
     */
    /**
     * @param px 本次虚拟屏/编码器的实际像素数（w*h），用来算**与分辨率无关**的码率下限。
     *           2026-10-25（#4）：以前下限恒 800k，1080×2340@60 一旦被 ABR 降到 800k
     *           就是 0.017 bit/px/帧 → 糊成一坨且永远升不回来。现在下限＝max(800k, px*10)
     *           （≈0.17 bit/px/帧），并**夹在码率上限的一半以内**，避免 min>max
     *           让 coerceIn 抛异常（Kotlin 的 coerceIn(min,max) 在 min>max 时会抛）。
     */
    internal fun PhoneHubMirrorService.resetAbrState(bps: Int, eco: Boolean, px: Long) {
        synchronized(abrLock) {
            abrBitrate = bps
            if (eco) {
                // 省带宽档是刻意的 800k 硬顶，不参与像素换算
                abrMin = ABR_ECO_MIN_BPS
                abrMax = ECO_MAX_BPS
            } else {
                abrMin = AbrPolicy.floorBps(px, ABR_MIN_BPS, ABR_MIN_BPS_PER_PX, ABR_MAX_BPS)
                abrMax = ABR_MAX_BPS
            }
            abrRttCount = 0
            abrRttEwma = 0.0
            abrGoodStreak = 0
            abrLastChangeAt = 0L
            // ★ 2026-10-28 修：下限不得高于"本次实际能跑起来的码率"。
            //   实测原生档：编码器退到 884x1920 后按面积算出 bps=5.66M，
            //   而按像素算的下限算出来是 7M（ABR_MAX_BPS/2 封顶）→ min > 起点。
            //   后果：ABR 第一次决策就把码率**猛抬到 7M**（coerceIn 的力量），
            //   画面会"开投屏几百毫秒后突然变清晰并抖一下"，还更容易顶满带宽。
            //   现在：下限最多让步到起点码率，宁可少一点保守。
            if (bps < abrMin) abrMin = bps
            abrBitrate = bps.coerceIn(abrMin, abrMax)
            // ★ 2026-10-28：流控状态也必须复位 —— 上一次投屏残留的积压水位
            //   如果不清，新会话第一个决策就会拿旧值判（可能一上来就误降档）。
            lastQueuedBytes = -1L
            lastReceiverAgeMs = -1L
            lastFlowAt = 0L
            abrLastBacklogSampleAt = 0L
            lastKeyReqAt = 0L
            Log.i("PhoneHubMirror", "abr-reset bitrate=$bps min=$abrMin max=$abrMax px=$px eco=$eco")
        }
    }

    /**
     * 根据 RTT 决定是否改码率。每次上传成功后调用。
     *
     * ⚠️ 限流：两次改码至少隔 [ABR_MIN_INTERVAL_MS]。
     *    编码器 setParameters 不是零成本，且改太频会让画面质量"呼吸"。
     */
    internal fun PhoneHubMirrorService.maybeAdaptBitrate() {
        if (!usingH264) return
        val enc = h264 ?: return
        synchronized(abrLock) {
            val now = SystemClock.elapsedRealtime()

            // ── 判据选择（2026-10-28）：有新鲜的积压反馈就用它，否则退回 RTT ──
            // 为什么优先积压：RTT 只反映"链路快不快"，不反映"对端吃不吃得下"。
            // PC 解码慢时 RTT 依然很低，RTT 判据会误判为链路良好 → 继续升码率
            // → 积压更高 → 延迟涨 → 最后整段延迟爆掉（就是我们 28fps 那一类）。
            val flowFresh = lastFlowAt > 0 && (now - lastFlowAt) <= ABR_FLOW_FRESH_MS
            val flow = if (flowFresh && lastQueuedBytes >= 0)
                FlowSignal(lastQueuedBytes, lastReceiverAgeMs) else null

            if (flow == null) {
                // 老路径（与迁移前逐字一致）：样本够 + 距上次改码 ≥ 500ms
                if (abrRttCount < ABR_MIN_SAMPLES) return     // 样本不够，先攒
                if (now - abrLastChangeAt < ABR_MIN_INTERVAL_MS) return
            } else {
                // 新路径：1Hz 采样 + 换档后 5s 驻留（积压是瞬时量，不管住会来回横跳）
                if (now - abrLastBacklogSampleAt < ABR_BACKLOG_SAMPLE_MS) return
                abrLastBacklogSampleAt = now
                if (now - abrLastChangeAt < ABR_MIN_DWELL_MS) return
            }

            val rtt = abrRttEwma
            // 纯策略在 core/mirror/AbrPolicy.kt（可单测）：升降档 + clamp + 抗抖动硬顶
            val decision = AbrPolicy.decide(
                currentBps = abrBitrate,
                rttEwmaMs = rtt,
                goodStreak = abrGoodStreak,
                minBps = abrMin,
                maxBps = abrMax,
                ecoActive = isEcoTierActive,
                ecoMaxBps = ECO_MAX_BPS,
                rttHighMs = ABR_RTT_HIGH_MS,
                rttGoodMs = ABR_RTT_GOOD_MS,
                upStable = ABR_UP_STABLE,
                downFactor = ABR_DOWN_FACTOR,
                upFactor = ABR_UP_FACTOR,
                flow = flow
            )
            // 好样本计数无论如何都要回写（迁移前的行为：码率没变也更新 streak）
            abrGoodStreak = decision.goodStreak

            // ══════════════════════════════════════════════════════════
            // 【P1-3】抗抖动档必须**硬顶** ECO_MAX_BPS。
            //
            // 老代码只 `coerceIn(abrMin, abrMax)`，而 abrMax 是在
            // setupDisplay() 里按 eco 开关设的。问题是 abrMax/abrMin 是
            // **跨会话残留的实例字段**：用户开着抗抖动档投一次（abrMax=800k），
            // 停止 → 关掉抗抖动档 → 重新开始，setupDisplay() 确实会重设
            // abrMax=6M；但若中途只切了画质档位（走 applySettingsAndRebuild →
            // teardownDisplay → setupDisplay）且此时 eco 仍开着，
            // 那么 abrMax 仍是 800k —— 这是对的。
            //
            // 真正的漏洞在**回退/异常路径**：万一 setupDisplay 没被走到
            // （例如上次投屏以异常收尾、abrMax 停在旧值），或者用户
            // 在 ABR 已经升上去之后才打开抗抖动档，abrBitrate 可能是 6M，
            // 而降档是 ×0.8 逐级往下走 —— 要连续 4~5 次拥塞判定才压到 800k，
            // 这段时间里"抗抖动"档实际跑在 6M/3.8M/2.4M/1.5M，
            // 完全违背这一档"恒定 800k"的设计目标。
            //
            // 现在：除了 coerceIn，再显式取一次 min(ECO_MAX_BPS)，
            // 保证抗抖动档下**任何路径**都不会超过 800k。
            // ══════════════════════════════════════════════════════════
            if (!decision.changed) return
            abrBitrate = decision.nextBitrateBps
            abrLastChangeAt = now
            enc.setBitrate(decision.nextBitrateBps)
            // 判据来源写进日志：排障时一眼看出是"积压"判的还是"RTT"判的
            val why = if (decision.signal == AbrSignal.FLOW)
                "积压 ${lastQueuedBytes / 1024}KB/延迟 ${lastReceiverAgeMs}ms" else "RTT ewma=%.1fms".format(rtt)
            Log.i(TAG, "[ABR] $why → 码率 %d kbps%s"
                    .format(decision.nextBitrateBps / 1000,
                            if (isEcoTierActive) "（抗抖动档硬顶 ${ECO_MAX_BPS / 1000}k）" else ""))
        }
    }

    /**
     * 请求编码器立刻编一个 IDR（关键帧）。
     *
     * 由 PC 端的 `X-Need-Key: 1` 响应头触发（2026-10-28，借鉴 LinkOS 的 video_keyframe）。
     *
     * 为什么需要：原来丢帧/花屏只能等 `i-frame-interval=1` 的下一个 I 帧，
     * **最长要糊 1 秒**；PC 端 ffmpeg 中途吐错数据时也没有任何恢复手段。
     * 现在 PC 端一说"要关键帧"，下一帧立刻是 IDR。
     *
     * ⚠️ 必须限流（[KEY_REQ_MIN_INTERVAL_MS]）：IDR 比 P 帧大 2~3 倍，
     *    连续请求会把"恢复"本身变成拥塞源。真正下 `setParameters` 的动作
     *    由 [H264Encoder.requestKeyFrame] 转交给 drain 线程（见那里关于 OMX 的说明）。
     */
    internal fun PhoneHubMirrorService.maybeRequestKeyFrame(reason: String = "") {
        val enc = h264 ?: return
        val now = SystemClock.elapsedRealtime()
        synchronized(abrLock) {
            if (now - lastKeyReqAt < KEY_REQ_MIN_INTERVAL_MS) return
            lastKeyReqAt = now
        }
        enc.requestKeyFrame()
        Log.i(TAG, "[自救] PC 请求关键帧 → 已排队 IDR${if (reason.isEmpty()) "" else "（$reason）"}")
    }

    /**
     * 抗抖动档是否处于生效状态（P1-3）。
     *
     * 与 [isEcoTier]（静态读 SharedPreferences）的区别：这里看的是
     * **当前这次投屏**实际生效的档位，由 setupDisplay() 在建虚拟屏时
     * 写入。用它的原因：SharedPreferences 可能在投屏运行中被用户改掉，
     * 而 ABR 决策必须基于"当前编码器实际在跑的档位"，否则会把
     * 用户刚关掉的档位限制继续套在编码器上。
     */
    @Volatile internal var isEcoTierActive = false

    // ── NAL 批量合并（2026-10-18）──
    // ⚠️ 批状态**不是**类字段：每个上传线程在 uploadLoop 里各持一份局部变量。
    //    共享类字段会导致多线程互相清空列表 → NoSuchElementException 崩溃（踩过）。

    /** 取 senders 的**快照**（2026-10-25 审核修 P2-H）。
     *
     * ⚠️ senders 是普通 mutableList：主线程会 clear()/add()，而 notifyPcMode / 音频发送 /
     *   统计等**后台线程**一直在 `for (s in senderSnapshot())` 迭代。两者撞上就抛
     *   ConcurrentModificationException —— Android 默认未捕获异常处理器**直接杀进程**，
     *   表现就是"投屏中莫名闪退"，日志还看不出原因。
     *   所有后台线程一律改用本函数拿快照；写入侧继续用 sendersSync 包着。
     */
    internal fun PhoneHubMirrorService.senderSnapshot(): List<PcSender> = synchronized(senders) { ArrayList(senders) }

    /** 清空投屏页那行长统计（设置页关掉调试信息时调用，见 setDebugInfo）。 */
    fun PhoneHubMirrorService.clearStatsLine() {
        _fpsFlow.value = ""
    }

    internal fun PhoneHubMirrorService.reportStats(now: Long) {
        // ⚠️ 调试信息默认**关闭**（设置页可开，见 getDebugInfo）：这行长统计只用于
        //    排查卡顿，平时会把投屏页占得很乱。关掉时直接不更新状态行。
        if (!showDebugInfo) return
        windowFrames++
        // ⚠️⚠️ 时间基准必须与 [statsWindowStart] 一致（2026-10-17 修的真 bug）：
        //   原来传进来的 `now` 是 `capturedAt = elapsedRealtime() - mirrorStartMs`
        //   （**相对**时刻，沿投屏起点），而基准是 elapsedRealtime()（**绝对**时刻）。
        //   两者相减得到一个很大的负数 → `span < 1000` 永远成立 → 早年直接 return，
        //   **整行统计信息从来不刷新**，手机投屏页那一栏永远是空白。
        //   现在整函数统一用 elapsedRealtime() 绝对时刻：调用方传 capturedAt 也没关系，
        //   这里自己取一次绝对时刻即可（取一次开销可忽略）。
        val nowAbs = SystemClock.elapsedRealtime()
        val span = nowAbs - statsWindowStart
        if (span < 1000) return

        val captureFps = windowFrames * 1000.0 / span
        windowFrames = 0
        statsWindowStart = nowAbs

        val dt = nowAbs - lastOkSnapshotTs
        val deliverFps = if (dt > 0) (okCount - lastOkSnapshot) * 1000.0 / dt else 0.0
        lastOkSnapshot = okCount
        lastOkSnapshotTs = nowAbs

        // 状态回传界面（替代参考工程的 LocalBroadcastManager 广播）
        // 增量传输时把「变化瓦片/总瓦片 + 合并后矩形数」也显示出来，
        // 一眼能看出省了多少（矩形数远小于脏瓦片数就说明"合并"在起作用）。
        val tileInfo = if (lastTotalTiles > 0) {
            " | 瓦片 $lastDirtyTiles/$lastTotalTiles→${lastLastDirtyRects}块"
        } else ""
        val dropInfo = if (encodeDropped > 0) " 编码丢${encodeDropped}" else ""
        _fpsFlow.value = String.format(
            "采集 %.1f | 送达 %.1f | ok %d / 失败 %d / 丢 %d | 队列 %d | %dx%d | 转换 %d 压缩 %d 上传 %d ms | %.0fKB%s%s",
            captureFps, deliverFps, okCount, failCount, droppedCount,
            senders.sumOf { it.frameQ.size }, capW, capH,
            msConvert, msCompress, msUpload, lastFrameBytes / 1024.0, tileInfo, dropInfo
        )
    }

    // ───────────────────────── 停止 / 释放 ─────────────────────────
