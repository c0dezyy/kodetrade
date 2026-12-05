package com.patient.trader

import kotlin.math.abs

/**
 * Knows when each candle opens. Timeframe comes from the on-screen label (S15 / M1),
 * else from the time axis + candle spacing, else from the user's setting.
 * Phase comes from the on-screen server clock, else from the countdown label.
 */
object CandleClock {
    @Volatile var tfSec = 60
    @Volatile var source = "manual"
    @Volatile var synced = false
    @Volatile private var anchor = 0L

    fun reset(userTf: Int) {
        tfSec = if (userTf > 0) userTf else 60
        source = "manual"
        anchor = 0L
        synced = false
    }

    fun update(si: ScreenInfo, ts: Long, userTf: Int, pitch: Float) {
        var tf = tfSec
        var src = source
        if (si.labelTf > 0) {
            tf = si.labelTf
            src = "screen"
        } else {
            val a = ScreenReader.tfFromAxis(si, pitch)
            if (a > 0) {
                tf = a
                src = "axis"
            } else if (src == "manual" && userTf > 0) {
                tf = userTf
            }
        }
        if (tf != tfSec) {
            synced = false
            anchor = 0L
        }

        val tfMs = tf * 1000L
        var na = 0L
        var how = ""
        if (si.serverSec >= 0) {
            na = ts - ((si.serverSec % tf) * 1000L + 500L)
            how = "clock"
        } else if (si.countdown in 0..tf) {
            na = ts - ((tf - si.countdown) * 1000L + 500L)
            how = "timer"
        }
        if (how.isNotEmpty()) {
            if (!synced) {
                anchor = na
            } else {
                var diff = Math.floorMod(na - anchor, tfMs)
                if (diff > tfMs / 2) diff -= tfMs
                if (abs(diff) > 1500L) anchor = na else anchor += diff * 3 / 10
            }
            synced = true
            src = "$src+$how"
        }
        tfSec = tf
        source = src
    }

    /** Milliseconds since the current candle opened. */
    fun into(now: Long): Long {
        val t = tfSec * 1000L
        val a = if (synced) anchor else 0L
        return Math.floorMod(now - a, t)
    }

    fun slot(now: Long): Long {
        val t = tfSec * 1000L
        val a = if (synced) anchor else 0L
        return Math.floorDiv(now - a, t)
    }
}
