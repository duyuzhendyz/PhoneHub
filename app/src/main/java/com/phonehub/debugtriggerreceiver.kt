package com.phonehub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * **仅调试包生效**的自动化测试触发器（2026-10-28 加）。
 *
 * 为什么需要它：投屏性能调优必须能反复「连上 → 开始投屏 → 采样帧率」，
 * 而真机上这两个动作都只能点界面：
 *   · 「连接」按钮是唯一会触发 `ConnectionManager.connect()` 的入口；
 *   · 开始投屏要弹系统 MediaProjection 授权框（必须有 Activity 在前台）。
 * 手点既不可复现，也会被工具箱插件页挡住（WebView 盖住宿主底栏）。
 *
 * 用法（只对 debuggable 包有效，release 包直接忽略）：
 * ```
 * adb shell am broadcast -n com.phonehub/.DebugTriggerReceiver \
 *     --es token <secret_token> \
 *     --ez connect true --es ip 192.168.3.9 \
 *     --ez mirror true --ei port 5423
 * ```
 * 说明：
 *   · `connect=true` 走 `ConnectionManager.connect(ip, 58627, token)`，与点「连接」等价；
 *   · `mirror=true` 走 `MainActivity.startMirrorFlow(ip, port)`，与点「开始投屏」等价
 *     （会弹系统授权框，需要用 adb 点一下「立即开始」）。
 *
 * 安全：三重闸门 —— 非 debuggable 包直接 return；`token` 必须等于本机 secret token；
 * 无 intent-filter（只能显式广播，不能被普通 App 隐式唤起）。
 */
class DebugTriggerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) {
            Log.w(TAG, "非调试包，忽略调试触发器")
            return
        }
        val got = intent.getStringExtra("token")
        val expect = try {
            ConnectionManager.getSecretToken()
        } catch (_: Exception) {
            null
        }
        if (expect.isNullOrEmpty() || got != expect) {
            Log.w(TAG, "令牌不匹配，忽略调试触发器")
            return
        }

        val ip = intent.getStringExtra("ip")?.trim().orEmpty()
        val mirrorPort = intent.getIntExtra("port", 5423)
        val doConnect = intent.getBooleanExtra("connect", false)
        val doMirror = intent.getBooleanExtra("mirror", false)
        Log.i(TAG, "调试触发: connect=$doConnect ip=$ip mirror=$doMirror port=$mirrorPort")

        if (doConnect && ip.isNotEmpty()) {
            ConnectionManager.connect(ip, 58627, expect)
        }
        if (doMirror) {
            val act = MainActivity.instance
            if (act == null) {
                Log.w(TAG, "MainActivity 不在，无法开始投屏（先启动 App）")
                return
            }
            val ipOrNull = if (ip.isEmpty()) null else ip
            Handler(Looper.getMainLooper()).post {
                try {
                    act.startMirrorFlow(ipOrNull, mirrorPort)
                } catch (e: Exception) {
                    Log.e(TAG, "startMirrorFlow 失败: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
    }

    companion object {
        private const val TAG = "DebugTrigger"
    }
}
