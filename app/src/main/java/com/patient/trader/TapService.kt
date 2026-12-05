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

        /** True when the accessibility service is switched on and connected. */
        fun ready(): Boolean = instance != null

        /**
         * Taps at (x, y). Reports the real outcome through [done] (true = Android finished the
         * gesture). A cancelled gesture is retried up to twice.
         */
        fun tap(x: Float, y: Float, done: ((Boolean) -> Unit)? = null): Boolean {
            val s = instance ?: return false
            s.main.post { s.attempt(x, y, 70, 2, done) }
            return true
        }

        fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durMs: Long): Boolean {
            val s = instance ?: return false
            val path = Path()
            path.moveTo(x1, y1)
            path.lineTo(x2, y2)
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durMs))
                .build()
            s.main.post { s.dispatchGesture(g, null, null) }
            return true
        }

        /**
         * Two-finger horizontal pinch around (cx, cy). half0 / half1 = distance of each finger from the
         * centre at the start / end. half1 < half0 = fingers come together (ZOOM OUT: more candles),
         * half1 > half0 = fingers spread (ZOOM IN: fewer, bigger candles).
         */
        fun pinch(cx: Float, cy: Float, half0: Float, half1: Float, durMs: Long, done: ((Boolean) -> Unit)? = null): Boolean {
            val s = instance ?: return false
            val l = Path()
            l.moveTo(cx - half0, cy)
            l.lineTo(cx - half1, cy)
            val r = Path()
            r.moveTo(cx + half0, cy)
            r.lineTo(cx + half1, cy)
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(l, 0, durMs))
                .addStroke(GestureDescription.StrokeDescription(r, 0, durMs))
                .build()
            s.main.post {
                val ok = s.dispatchGesture(g, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) { done?.invoke(true) }
                    override fun onCancelled(gestureDescription: GestureDescription?) { done?.invoke(false) }
                }, null)
                if (!ok) done?.invoke(false)
            }
            return true
        }

        fun back(): Boolean {
            val s = instance ?: return false
            return s.performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    private fun attempt(x: Float, y: Float, durMs: Long, retries: Int, done: ((Boolean) -> Unit)?) {
        val path = Path()
        path.moveTo(x, y)
        path.lineTo(x + 0.5f, y + 0.5f)   // a 0-length path is dropped by some devices
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durMs))
            .build()
        val accepted = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                done?.invoke(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (retries > 0) main.postDelayed({ attempt(x, y, durMs, retries - 1, done) }, 120)
                else done?.invoke(false)
            }
        }, null)
        if (!accepted) {
            if (retries > 0) main.postDelayed({ attempt(x, y, durMs, retries - 1, done) }, 120)
            else done?.invoke(false)
        }
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}
}
