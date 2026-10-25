package com.phonehub

import android.content.Context
import android.inputmethodservice.InputMethodService
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.LinearLayout
import android.widget.TextView

/**
 * PhoneHub 输入法 —— 电脑键盘打字的通用入口。
 *
 * ## 为什么需要它
 * 电脑发来的文字原先走无障碍 `ACTION_SET_TEXT` 直写焦点框：
 *   - 备忘录等**原生 EditText**：有效 ✔
 *   - **微信聊天框（X5 WebView）/ 浏览器 / 自绘输入框**：无障碍树里 isEditable 常为
 *     false 或 SET_TEXT 被 chromium 忽略 → 写不进 ✘（2026-10-05 用户实测）
 *
 * `InputConnection.commitText` 是 Android **所有**输入框的唯一通用入口 ——
 * 任何 App 最终都从输入法拿字。所以把"电脑打字"接到输入法上，全场景通吃
 * （scrcpy 的 ADBKeyBoard 同款思路）。
 *
 * ## 使用流程（用户一次性设置）
 * 1. 系统设置 → 系统和更新 → 语言和输入法 → 启用「PhoneHub 输入法」
 * 2. 点开任意输入框 → 切换到「PhoneHub 输入法」（键盘区域会显示提示条）
 * 3. 电脑端打字 → 这里 commitText 进当前输入框
 *
 * ## 与电脑指令的关系
 * connectionmanager 收到电脑 "key" 指令后：先试 [commitText]/[commitKey]（IME 绑定中
 * 才成功）；没绑定（用户没切换输入法）就回退无障碍 SET_TEXT 老路。
 *
 * ⚠️ view 全部用**代码构建**，不新增布局资源 id —— public.xml 是锁死的 id 表，
 * 能不动就不动。
 */
class PhoneHubIME : InputMethodService() {

    companion object {
        private const val TAG = "PhoneHubIME"
        @Volatile
        var instance: PhoneHubIME? = null
            private set

        /** 与 phonehubaccessibilityservice.performKeyInput 一致的特殊键映射 */
        private val SPECIAL_KEYS = mapOf(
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
        )

        /**
         * 本输入法在系统里的完整 id（`包名/完整类名`）。
         * ⚠️ 必须与 AndroidManifest.xml 里 `<service android:name=".PhoneHubIME">` 一致，
         *    写错会导致 `ime set` / `settings put` 后系统找不到输入法、静默回退到别的 IME。
         */
        const val IME_ID = "com.phonehub/.PhoneHubIME"

        /** 输入法是否已**绑定到当前输入框**（= commitText 可用）。无输入框/未选中本输入法时为 false。 */
        fun isBound(): Boolean = instance?.currentInputConnection != null

        /** 当前系统默认输入法是不是 PhoneHubIME。 */
        fun isDefault(ctx: Context): Boolean = try {
            Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD
            ) == IME_ID
        } catch (_: Throwable) {
            false
        }

        /** [ensureDefault] 的结果，调用方据此决定"回执 ok / 弹选择器 / 提示用户"。 */
        enum class EnsureResult {
            /** 本来就是默认输入法（幂等路径，最常见）。 */
            ALREADY,
            /** 刚切过去，InputConnection 需要一拍才重新绑定。 */
            SWITCHED,
            /** 没有 WRITE_SECURE_SETTINGS（未执行过 adb shell pm grant）→ 只能弹系统选择器。 */
            NO_PERMISSION,
            /** 有权限但写设置失败（个别 ROM 加固）。 */
            FAILED
        }

        /**
         * **幂等**：确保 PhoneHub 输入法是系统默认输入法（2026-10-25，#19 的核心）。
         *
         * 为什么必须由本应用来切：切换默认输入法要 `WRITE_SECURE_SETTINGS`（signature 级），
         * 普通应用拿不到；但**装机后执行一次** `adb shell pm grant <pkg> android.permission.WRITE_SECURE_SETTINGS`
         * 就能拿到，之后 `Settings.Secure.putString` 直接生效（不需要 adb 常驻、也不限 scrcpy 模式）。
         *
         * 幂等语义（Lead 定案）：已经是默认 → 立刻返回 [EnsureResult.ALREADY]，
         * 不弹任何 UI、不打断用户正在用的输入法（本输入法自己就是默认时无需动作）。
         *
         * @return 见 [EnsureResult]；**无权限时不抛异常**，由调用方降级为弹选择器 + 提示。
         */
        fun ensureDefault(ctx: Context): EnsureResult {
            if (isDefault(ctx)) {
                Log.i(TAG, "ensureDefault: 已经是默认输入法（幂等，无动作）")
                return EnsureResult.ALREADY
            }
            return try {
                val cr = ctx.contentResolver
                // ① 先确保它在"已启用输入法"列表里：只设 default 但没 enable 的话，
                //    系统会拒绝加载（表现为切完没反应、仍然用旧输入法）。
                val enabled = Settings.Secure.getString(
                    cr, Settings.Secure.ENABLED_INPUT_METHODS
                ) ?: ""
                val list = enabled.split(":").map { it.trim() }.filter { it.isNotEmpty() }
                if (list.none { it == IME_ID }) {
                    Settings.Secure.putString(
                        cr, Settings.Secure.ENABLED_INPUT_METHODS,
                        (list + IME_ID).joinToString(":")
                    )
                    Log.i(TAG, "ensureDefault: 已把 $IME_ID 补进 enabled_input_methods")
                }
                // ② 设为默认
                val written = Settings.Secure.putString(
                    cr, Settings.Secure.DEFAULT_INPUT_METHOD, IME_ID
                )
                // ③ 回读校验：putString 返回 true 也不代表 ROM 真的接受了
                val nowDefault = isDefault(ctx)
                Log.i(TAG, "ensureDefault: put=$written 回读已生效=$nowDefault")
                if (written && nowDefault) EnsureResult.SWITCHED else EnsureResult.FAILED
            } catch (e: SecurityException) {
                Log.w(TAG, "ensureDefault 缺少 WRITE_SECURE_SETTINGS: ${e.message}")
                EnsureResult.NO_PERMISSION
            } catch (e: Throwable) {
                Log.w(TAG, "ensureDefault 失败: ${e.javaClass.simpleName}: ${e.message}")
                EnsureResult.FAILED
            }
        }

        /** 弹系统输入法选择器（无权限时的保底路径；不会崩，最多是系统页没弹出来）。 */
        fun showPicker(ctx: Context): Boolean {
            return try {
                val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                imm?.showInputMethodPicker()
                imm != null
            } catch (e: Throwable) {
                Log.w(TAG, "showInputMethodPicker 失败: ${e.message}")
                false
            }
        }

        /**
         * 切回另一个输入法（电脑端「切换输入法」按钮的兜底路径用）。
         *
         * 关键点：**切换输入法本来需要 WRITE_SECURE_SETTINGS**，普通应用拿不到，
         * 所以手机端没法随便切。但 PhoneHubIME 作为**当前活动输入法**是有这个权限的
         * （switchToNextInputMethod 就是给 IME 自己用的）——
         * 于是"从 PhoneHub 输入法切回默认"这条路在手机端也能走通，不必依赖 adb。
         *
         * @return true = 已经切走；false = 当前不是 PhoneHubIME（调用方应改为弹系统选择器）
         */
        fun switchBack(): Boolean {
            val svc = instance ?: return false
            return try {
                svc.switchToNextInputMethod(false)
            } catch (e: Exception) {
                Log.w(TAG, "switchToNextInputMethod 失败", e)
                false
            }
        }

        /**
         * 电脑发来一段文字 → commitText 提交进当前输入框。
         * @return true = 已通过输入法提交；false = IME 未绑定（调用方回退无障碍路径）
         */
        fun commitText(text: String): Boolean {
            val ic: InputConnection = instance?.currentInputConnection ?: return false
            return try {
                val ok = ic.commitText(text, 1)
                Log.i(TAG, "commitText(${text.length} 字符): $ok")
                ok
            } catch (e: Exception) {
                Log.w(TAG, "commitText 失败", e)
                false
            }
        }

        /**
         * 电脑发来特殊键（enter/backspace/方向键…）→ 转成 KeyEvent 走输入法通道。
         * @return true = 已处理；false = 不认识的键名或 IME 未绑定
         */
        fun commitKey(keyName: String): Boolean {
            val svc = instance ?: return false
            val keyCode = SPECIAL_KEYS[keyName.lowercase()] ?: return false
            val ic = svc.currentInputConnection ?: return false
            return try {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
                Log.i(TAG, "commitKey($keyName) 完成")
                true
            } catch (e: Exception) {
                Log.w(TAG, "commitKey 失败", e)
                false
            }
        }

        /** F1-F12 等扩展键：IME 通道同样能发 */
        fun commitFunctionKey(num: Int): Boolean {
            val svc = instance ?: return false
            val keyCode = when (num) {
                1 -> KeyEvent.KEYCODE_F1; 2 -> KeyEvent.KEYCODE_F2; 3 -> KeyEvent.KEYCODE_F3
                4 -> KeyEvent.KEYCODE_F4; 5 -> KeyEvent.KEYCODE_F5; 6 -> KeyEvent.KEYCODE_F6
                7 -> KeyEvent.KEYCODE_F7; 8 -> KeyEvent.KEYCODE_F8; 9 -> KeyEvent.KEYCODE_F9
                10 -> KeyEvent.KEYCODE_F10; 11 -> KeyEvent.KEYCODE_F11; 12 -> KeyEvent.KEYCODE_F12
                else -> return false
            }
            val ic = svc.currentInputConnection ?: return false
            return try {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
                true
            } catch (e: Exception) {
                Log.w(TAG, "commitFunctionKey 失败", e)
                false
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.i(TAG, "PhoneHub 输入法已创建")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * 极简键盘视图：一条提示文字。这个输入法不是给人用手指打的，
     * 只承载电脑发来的 commitText —— 越小越好，别挡屏幕。
     */
    override fun onCreateInputView(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 24)
            setBackgroundColor(0xFF1A1C22.toInt())
        }
        val tip = TextView(this).apply {
            text = "⌨ PhoneHub 输入法 — 电脑键盘输入中；打字请在电脑端进行，手机点击此处上方输入框即可。"
            setTextColor(0xFFA9C7FF.toInt())
            textSize = 13f
        }
        box.addView(tip)
        return box
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        Log.d(TAG, "绑定输入框: ${attribute?.packageName}")
    }
}
