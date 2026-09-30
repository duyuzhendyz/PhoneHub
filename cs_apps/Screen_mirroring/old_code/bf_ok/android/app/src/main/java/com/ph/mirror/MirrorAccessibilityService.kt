package com.ph.mirror

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.provider.Settings
import android.util.Log

class MirrorAccessibilityService : AccessibilityService() {
    companion object {
        private const val TAG = "MirrorAcc"
        fun isServiceEnabled(ctx: Context): Boolean {
            return try {
                val enabled = Settings.Secure.getString(
                    ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
                val id = "${ctx.packageName}/${MirrorAccessibilityService::class.java.name}"
                enabled.contains(id)
            } catch (e: Exception) { false }
        }
    }
    override fun onServiceConnected() { Log.i(TAG, "connected") }
    override fun onAccessibilityEvent(event: android.view.accessibility.AccessibilityEvent?) {}
    override fun onInterrupt() {}
}
