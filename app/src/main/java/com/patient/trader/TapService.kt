package com.patient.trader

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent

class TapService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())

    companion object {
        @Volatile
        var instance: TapService? = null

        fun tap(x: Float, y: Float): Boolean = stroke(x, y, x, y, 60)

        fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durMs: Long): Boolean =
            stroke(x1, y1, x2, y2, durMs)

        fun back(): Boolean {
            val s = instance ?: return false
            return s.performGlobalAction(GLOBAL_ACTION_BACK)
        }

        private fun stroke(x1: Float, y1: Float, x2: Float, y2: Float, durMs: Long): Boolean {
            val s = instance ?: return false
            val path = Path()
            path.moveTo(x1, y1)
            if (x1 != x2 || y1 != y2) path.lineTo(x2, y2)
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durMs))
                .build()
            s.main.post { s.dispatchGesture(gesture, null, null) }
            return true
        }
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}
}
