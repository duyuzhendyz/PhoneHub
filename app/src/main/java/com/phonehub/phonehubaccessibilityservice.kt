package com.phonehub

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 无障碍服务：
 * - 媒体键注入（播放/暂停/上一首/下一首）
 * - 全局键（锁屏/最近任务/通知栏）
 * - 提供给 ConnectionManager 调用执行反向控制
 *
 * Manifest 已声明该服务，需用户在系统设置中开启。
 */
class PhoneHubAccessibilityService : AccessibilityService() {
    companion object {
        private const val TAG = "PHAccessibility"
        @Volatile
        var instance: PhoneHubAccessibilityService? = null
            private set

        /**
         * 系统设置里是否已启用本应用的无障碍服务。
         *
         * 用它而不是只看 [instance]：服务还没连上时 instance 也可能是 null，
         * 而"用户到底有没有授权"要看系统里那条 enabled_accessibility_services 记录。
         * 投屏时自动点掉系统授权框就靠这个判断（没授权就老老实实让用户手点）。
         */
        fun isEnabled(context: android.content.Context): Boolean {
            return try {
                val am = context.getSystemService(android.content.Context.ACCESSIBILITY_SERVICE)
                    as? android.view.accessibility.AccessibilityManager
                if (am == null || !am.isEnabled) return false
                val me = android.content.ComponentName(context, PhoneHubAccessibilityService::class.java)
                val enabled = android.provider.Settings.Secure.getString(
                    context.contentResolver,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                enabled.split(':').any {
                    android.content.ComponentName.unflattenFromString(it) == me
                }
            } catch (e: Exception) {
                Log.w(TAG, "检查无障碍开关失败: ${e.message}")
                false
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        LogUtil.accI("无障碍服务已连接")
        val sdkInt = android.os.Build.VERSION.SDK_INT
        LogUtil.accI("设备信息: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, API $sdkInt")
        LogUtil.accI("服务配置: ${packageName}")
        
        // 检查全局操作支持情况
        LogUtil.accI("支持的全局操作:")
        LogUtil.accI("  GLOBAL_ACTION_BACK: $GLOBAL_ACTION_BACK")
        LogUtil.accI("  GLOBAL_ACTION_HOME: $GLOBAL_ACTION_HOME")
        LogUtil.accI("  GLOBAL_ACTION_RECENTS: $GLOBAL_ACTION_RECENTS")
        LogUtil.accI("  GLOBAL_ACTION_NOTIFICATIONS: $GLOBAL_ACTION_NOTIFICATIONS")
        LogUtil.accI("  GLOBAL_ACTION_QUICK_SETTINGS: $GLOBAL_ACTION_QUICK_SETTINGS")
        LogUtil.accI("  GLOBAL_ACTION_LOCK_SCREEN: $GLOBAL_ACTION_LOCK_SCREEN")
        
        // 检查dispatchGesture支持
        LogUtil.accI("dispatchGesture 可用性: ${if (sdkInt >= 26) "支持(API26+)" else "可能不支持(API<26)"}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 当前不需要响应事件，仅用于执行全局手势
    }

    override fun onInterrupt() {
        LogUtil.accW("无障碍服务被中断")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        LogUtil.accW("无障碍服务断开")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        LogUtil.accI("无障碍服务已销毁")
    }

    /** 媒体键 */
    fun performMediaKey(keyCode: Int) {
        val keyName = when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "PLAY_PAUSE"
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "PREVIOUS"
            KeyEvent.KEYCODE_MEDIA_NEXT -> "NEXT"
            else -> "UNKNOWN($keyCode)"
        }
        LogUtil.accI("执行媒体键: $keyName")
        // 模拟媒体键：通过 AudioManager dispatchMediaKeyEvent（部分 ROM 需系统签名）
        // 这里使用无障碍全局快捷键 fallback
        try {
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    // 使用 GestureDescription 暂无媒体键映射，改用 AudioManager 派发
                    dispatchMediaKeyViaAudio(keyCode)
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> dispatchMediaKeyViaAudio(keyCode)
                KeyEvent.KEYCODE_MEDIA_NEXT -> dispatchMediaKeyViaAudio(keyCode)
            }
            LogUtil.accI("媒体键发送成功: $keyName")
        } catch (e: Exception) {
            LogUtil.accE("performMediaKey 失败: $keyName", e)
        }
    }

    private fun dispatchMediaKeyViaAudio(keyCode: Int) {
        try {
            val am = getSystemService(AUDIO_SERVICE) as? android.media.AudioManager
            if (am == null) {
                LogUtil.accE("无法获取 AUDIO_SERVICE")
                return
            }
            @Suppress("DEPRECATION")
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            @Suppress("DEPRECATION")
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            LogUtil.accD("AudioManager 媒体键派发成功: $keyCode")
        } catch (e: Exception) {
            LogUtil.accE("dispatchMediaKey 失败", e)
        }
    }

    /**
     * 执行全局操作公共方法
     */
    private fun performGlobalActionSafe(action: Int, actionName: String) {
        LogUtil.accI("执行全局操作: $actionName")
        try {
            val success = performGlobalAction(action)
            LogUtil.accI("${actionName}操作结果: $success")
            if (!success) {
                LogUtil.accW("${actionName}操作不被支持")
            }
        } catch (e: Exception) {
            LogUtil.accE("performGlobalAction [$actionName] 失败", e)
        }
    }

    /** 锁屏 */
    fun performGlobalLock() {
        performGlobalActionSafe(GLOBAL_ACTION_LOCK_SCREEN, "锁屏")
    }

    /**
     * 唤起：手机黑屏/熄屏时点亮屏幕到锁屏界面（等于按一下电源键），**不解锁**。
     *
     * 只能用 ACQUIRE_CAUSES_WAKEUP 的屏幕锁实现：MediaProjection/无障碍都没有"按电源键"的接口，
     * GLOBAL_ACTION_LOCK_SCREEN 只有"锁"没有"开"。拿一次短锁点亮后立刻释放，
     * 避免长期持有亮屏锁导致屏幕永不熄灭。
     */
    fun performWake() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val lock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP
                        or PowerManager.ON_AFTER_RELEASE,
                "PhoneHub:WakeScreen"
            )
            lock.setReferenceCounted(false)
            lock.acquire(3000L)      // 3 秒足够点亮，超时自动释放
            LogUtil.accI("performWake：已请求点亮屏幕")
        } catch (e: Exception) {
            LogUtil.accE("performWake 失败", e)
        }
    }

    /** 回到桌面 */
    fun performHome() {
        performGlobalActionSafe(GLOBAL_ACTION_HOME, "Home键")
    }

    /** 最近任务 */
    fun performRecents() {
        performGlobalActionSafe(GLOBAL_ACTION_RECENTS, "最近任务")
    }

    /** 通知栏 */
    fun openNotifications() {
        performGlobalActionSafe(GLOBAL_ACTION_NOTIFICATIONS, "通知栏")
    }

    /** 控制中心（快速设置面板） */
    fun openQuickSettings() {
        performGlobalActionSafe(GLOBAL_ACTION_QUICK_SETTINGS, "控制中心")
    }

    /** 模拟点击坐标 */
    fun performTap(x: Float, y: Float) {
        LogUtil.inpI("执行点击: ($x, $y)")
        try {
            // 关键：必须 moveTo + lineTo（即便同一点）。仅 moveTo 的路径在部分 ROM（如 EMUI）
            // 会被 framework 判定为"空手势"直接丢弃——返回 true 但实际不点击。
            val path = Path().apply { moveTo(x, y); lineTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0, 100)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            LogUtil.inpD("GestureDescription 构建成功, 持续时间: 100ms")
            
            // dispatchGesture 同步返回是否发送成功
            val success = dispatchGesture(gesture, null, null)
            LogUtil.inpI("点击手势发送结果: $success")
            if (!success) {
                LogUtil.inpE("dispatchGesture 返回false，手势未发送")
            } else {
                LogUtil.inpI("点击手势发送成功")
            }
        } catch (e: Exception) {
            LogUtil.inpE("performTap 异常", e)
        }
    }

    /** 模拟滑动 */
    fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, duration: Long = 300) {
        LogUtil.inpI("执行滑动: ($x1,$y1) -> ($x2,$y2), 持续时间: ${duration}ms")
        try {
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            LogUtil.inpD("滑动路径构建成功, 起点: ($x1,$y1), 终点: ($x2,$y2)")
            
            val stroke = GestureDescription.StrokeDescription(path, 0, duration)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            
            // dispatchGesture 同步返回是否发送成功
            val success = dispatchGesture(gesture, null, null)
            LogUtil.inpI("滑动手势发送结果: $success")
            
            // 计算滑动距离
            val dx = Math.abs(x2 - x1)
            val dy = Math.abs(y2 - y1)
            val distance = Math.sqrt((dx * dx + dy * dy).toDouble())
            LogUtil.inpD("滑动距离: $distance 像素")
            
            if (!success) {
                LogUtil.inpE("dispatchGesture 返回false，滑动未发送")
            } else {
                LogUtil.inpI("滑动手势发送成功")
            }
        } catch (e: Exception) {
            LogUtil.inpE("performSwipe 异常", e)
        }
    }

    /** 返回键 */
    fun performBack() {
        performGlobalActionSafe(GLOBAL_ACTION_BACK, "返回键")
    }

    /** 键盘输入（电脑遥控手机键盘） */
    @Suppress("UNUSED_PARAMETER")
    fun performKeyInput(key: String, mods: List<String>) {
        LogUtil.inpI("键盘输入: key='$key', mods=$mods")
        try {
            val special = mapOf(
                "enter" to KeyEvent.KEYCODE_ENTER,
                "backspace" to KeyEvent.KEYCODE_DEL,
                "esc" to KeyEvent.KEYCODE_ESCAPE,
                "tab" to KeyEvent.KEYCODE_TAB,
                "space" to KeyEvent.KEYCODE_SPACE,
                "up" to KeyEvent.KEYCODE_DPAD_UP,
                "down" to KeyEvent.KEYCODE_DPAD_DOWN,
                "left" to KeyEvent.KEYCODE_DPAD_LEFT,
                "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
                "delete" to KeyEvent.KEYCODE_FORWARD_DEL,
                "home" to KeyEvent.KEYCODE_HOME,
                "end" to KeyEvent.KEYCODE_MOVE_END
            )
            val k = key.lowercase()
            val keyCode = special[k]
            if (keyCode != null) {
                LogUtil.inpI("发送特殊键: $key -> keyCode=$keyCode")
                sendKeyEvent(keyCode)
            } else if (k.length == 1) {
                // 普通字符：尝试直接设置到焦点输入框
                LogUtil.inpD("普通字符输入: '$k'")
                val root = rootInActiveWindow
                if (root == null) {
                    LogUtil.inpW("rootInActiveWindow 为空，无法获取焦点")
                    sendKeyEvent(KeyEvent.keyCodeFromString("KEYCODE_$k").takeIf { it != KeyEvent.KEYCODE_UNKNOWN } ?: -1)
                    return
                }
                val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null && focused.isEditable) {
                    LogUtil.inpI("找到可编辑焦点: ${focused.className}")
                    val oldText = focused.text?.toString() ?: ""
                    // ⚠️ 用原始 key 而不是 lowercase 过的 k：否则电脑发 "A" 会写成 "a"，
                    // 大写字母全部静默丢失（2026-10-05 修）。
                    val newText = oldText + key
                    LogUtil.inpD("旧文本长度: ${oldText.length}, 追加: '$key'")
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
                    }
                    val result = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    LogUtil.inpI("SET_TEXT 结果: $result")
                } else {
                    // 没有可编辑焦点时，尝试发送字符键码
                    LogUtil.inpW("无可编辑焦点或不可编辑，尝试发送键码")
                    val char = k[0]
                    val vk = KeyEvent.keyCodeFromString("KEYCODE_$char")
                    if (vk != KeyEvent.KEYCODE_UNKNOWN) {
                        LogUtil.inpI("找到键码: KEYCODE_$char -> $vk")
                        sendKeyEvent(vk)
                    } else {
                        LogUtil.inpW("未找到 '$char' 对应的键码")
                    }
                }
            } else if (key.length > 1 && !isFunctionKeyName(k)) {
                // 整段文本（电脑端「发送文本」）：一次 SET_TEXT 追加进去。
                // 以前多字符会掉进下面的 F1-F12 分支被当「无法识别的输入」丢弃，
                // 什么都不发生 —— 电脑端文本框整段发送就靠这个分支（2026-10-05 加）。
                // 中文/英文/混合都走这里；SET_TEXT 是无输入法直写，中文不会被 IME 拦截。
                LogUtil.inpD("整段文本输入（${key.length} 字符）")
                val root = rootInActiveWindow
                val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (focused != null && focused.isEditable) {
                    val oldText = focused.text?.toString() ?: ""
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, oldText + key)
                    }
                    // 把光标挪到追加后的末尾，符合「打字」的直觉
                    val cursorArgs = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, (oldText + key).length)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, (oldText + key).length)
                    }
                    val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    if (ok) focused.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, cursorArgs)
                    LogUtil.inpI("整段 SET_TEXT 结果: $ok")
                } else {
                    LogUtil.inpW("整段文本输入失败：无可编辑焦点（先点一下手机上的输入框再发）")
                }
            } else {
                // 尝试解析功能键 F1-F12
                LogUtil.inpD("尝试解析功能键: $key")
                if (k.startsWith("f") && k.length > 1) {
                    val num = k.substring(1).toIntOrNull()
                    val fKeyCode = when (num) {
                        1 -> KeyEvent.KEYCODE_F1; 2 -> KeyEvent.KEYCODE_F2; 3 -> KeyEvent.KEYCODE_F3
                        4 -> KeyEvent.KEYCODE_F4; 5 -> KeyEvent.KEYCODE_F5; 6 -> KeyEvent.KEYCODE_F6
                        7 -> KeyEvent.KEYCODE_F7; 8 -> KeyEvent.KEYCODE_F8; 9 -> KeyEvent.KEYCODE_F9
                        10 -> KeyEvent.KEYCODE_F10; 11 -> KeyEvent.KEYCODE_F11; 12 -> KeyEvent.KEYCODE_F12
                        else -> null
                    }
                    if (fKeyCode != null) {
                        LogUtil.inpI("发送功能键: F$num -> $fKeyCode")
                        sendKeyEvent(fKeyCode)
                    } else {
                        LogUtil.inpW("无效的功能键编号: $num")
                    }
                } else {
                    LogUtil.inpW("无法识别的输入: '$key'")
                }
            }
            LogUtil.inpI("键盘输入完成: '$key'")
        } catch (e: Exception) {
            LogUtil.inpE("performKeyInput 异常", e)
        }
    }

    /** 是否是功能键名字（f1-f12），用于区分「多字符文本」和「功能键」 */
    private fun isFunctionKeyName(k: String): Boolean {
        if (k.length < 2 || !k.startsWith("f")) return false
        val n = k.substring(1).toIntOrNull() ?: return false
        return n in 1..12
    }

    private fun sendKeyEvent(keyCode: Int) {
        try {
            LogUtil.inpD("尝试发送键码: $keyCode")
            // ⚠️ 2026-10-25 修（#19）：`AudioManager.dispatchMediaKeyEvent` **只处理媒体键**。
            //    以前这里对回车/退格/Tab/方向键也这么发，Android 直接丢弃，
            //    但日志照样打"派发成功" → 用户按了没反应、我们查日志还以为发出去了
            //    （真机日志实测：DPAD_RIGHT(22) 也报"成功"）。现在按类型分流、失败如实记录：
            //      · 媒体键（播放/暂停/上一首/下一首）→ AudioManager 可用；
            //      · 其它键 → 本服务**没有**注入能力（需要系统签名/root），
            //        正确通道是 PhoneHub 输入法的 InputConnection.sendKeyEvent()。
            //        走不到输入法时明确报失败，让电脑端能据此提示用户切输入法。
            val isMediaKey = keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS ||
                keyCode == KeyEvent.KEYCODE_MEDIA_NEXT ||
                keyCode == KeyEvent.KEYCODE_MEDIA_STOP ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE
            if (!isMediaKey) {
                LogUtil.inpW(
                    "键码 $keyCode 不是媒体键：无障碍服务无法注入（需 PhoneHub 输入法通道）"
                )
                return
            }
            val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
            val am = getSystemService(AUDIO_SERVICE) as? android.media.AudioManager
            if (am == null) {
                LogUtil.inpE("无法获取 AUDIO_SERVICE，媒体键注入失败")
                return
            }
            @Suppress("DEPRECATION")
            am.dispatchMediaKeyEvent(down)
            @Suppress("DEPRECATION")
            am.dispatchMediaKeyEvent(up)
            LogUtil.inpI("媒体键已通过 AudioManager 派发: $keyCode")
        } catch (e: Exception) {
            LogUtil.inpE("sendKeyEvent 失败 (keyCode=$keyCode)", e)
        }
    }
}
