package com.phonehub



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
import com.phonehub.PhoneHubMirrorService.Companion.ABR_MIN_BPS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_MIN_BPS_PER_PX
import com.phonehub.PhoneHubMirrorService.Companion.ABR_MAX_BPS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_ECO_MIN_BPS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_RTT_FLOOR_MS
import com.phonehub.PhoneHubMirrorService.Companion.ABR_RTT_MAX_MS
import com.phonehub.PhoneHubMirrorService.Companion.getDebugInfo
import com.phonehub.PhoneHubMirrorService.Companion.setDebugInfo
import com.phonehub.PhoneHubMirrorService.Companion.isEcoTier
import com.phonehub.PhoneHubMirrorService.FramePacket
import com.phonehub.PhoneHubMirrorService.TileMeta
import com.phonehub.PhoneHubMirrorService.PcSender
import com.phonehub.PhoneHubMirrorService.AudioChunk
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
        var rtt = (t1 - t0).toDouble()
        if (rtt <= 0.0 || rtt > ABR_RTT_MAX_MS) return   // 时钟异常 / 超时失败：丢弃
        // 亚毫秒采样记成下限值（见上面的说明），否则好链路永远采不到样本
        if (rtt < ABR_RTT_FLOOR_MS) rtt = ABR_RTT_FLOOR_MS
        synchronized(abrLock) {
            if (abrRttCount == 0) {
                abrRttEwma = rtt            // 第一个样本直接当基准
            } else {
                abrRttEwma = abrRttEwma * 0.8 + rtt * 0.2
            }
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
                val pxFloor = (px * ABR_MIN_BPS_PER_PX)
                val safeFloor = minOf(maxOf(ABR_MIN_BPS.toLong(), pxFloor),
                                      (ABR_MAX_BPS / 2).toLong())
                abrMin = safeFloor.toInt()
                abrMax = ABR_MAX_BPS
            }
            abrRttCount = 0
            abrRttEwma = 0.0
            abrGoodStreak = 0
            abrLastChangeAt = 0L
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
            if (abrRttCount < ABR_MIN_SAMPLES) return     // 样本不够，先攒
            val now = SystemClock.elapsedRealtime()
            if (now - abrLastChangeAt < ABR_MIN_INTERVAL_MS) return

            val rtt = abrRttEwma
            var target = abrBitrate
            if (rtt > ABR_RTT_HIGH_MS) {
                // 拥塞：立即降（0.8），并清零"连续好"计数
                target = (target * ABR_DOWN_FACTOR).toInt()
                abrGoodStreak = 0
            } else if (rtt < ABR_RTT_GOOD_MS) {
                abrGoodStreak++
                if (abrGoodStreak >= ABR_UP_STABLE) {
                    // 连续够多次"好"才升一档（1.1），升完清零重新攒
                    target = (target * ABR_UP_FACTOR).toInt()
                    abrGoodStreak = 0
                }
            } else {
                // 中间区间：不动；同时让好样本计数缓慢回落，
                // 避免"好一下坏一下"也能攒够升档次数
                if (abrGoodStreak > 0) abrGoodStreak--
            }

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
            target = target.coerceIn(abrMin, abrMax)
            if (isEcoTierActive) target = minOf(target, ECO_MAX_BPS)
            if (target == abrBitrate) return
            abrBitrate = target
            abrLastChangeAt = now
            enc.setBitrate(target)
            Log.i(TAG, "[ABR] RTT ewma=%.1fms → 码率 %d kbps%s"
                    .format(rtt, target / 1000,
                            if (isEcoTierActive) "（抗抖动档硬顶 ${ECO_MAX_BPS / 1000}k）" else ""))
        }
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
