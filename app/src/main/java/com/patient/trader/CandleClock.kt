package com.patient.trader

import kotlin.math.abs

/**
 * Knows when each candle opens. Timeframe comes from the on-screen label (S15 / M1),
 * else from the time axis + candle spacing, else from the user's setting.
 * Phase comes from the on-screen server clock AND the candle countdown label. When both are
 * readable they must agree (within ~1.5 s) before they are trusted; a single misread digit can
 * not move the anchor (a big jump has to be seen twice in a row).
 */
object CandleClock {
    @Volatile var tfSec = 60
    @Volatile var source = "manual"
    @Volatile var synced = false
    @Volatile private var anchor = 0L

    /** Seconds of the last server clock read, the last countdown read and how far they disagree (ms, null = only one source). */
    @Volatile var lastClockSec = -1
    @Volatile var lastCountdown = -1
    @Volatile var driftMs: Long? = null
    @Volatile var lastSyncAt = 0L
    @Volatile var lastClockText = ""

    @Volatile private var base = "manual"
    private var candAnchor = 0L
    private var candCount = 0

    fun reset(userTf: Int) {
        tfSec = if (userTf > 0) userTf else 60
        source = "manual"
        base = "manual"
        anchor = 0L
        synced = false
        candCount = 0
        driftMs = null
        lastClockSec = -1
        lastCountdown = -1
        lastSyncAt = 0L
    }

    fun update(si: ScreenInfo, ts: Long, userTf: Int, pitch: Float) {
        var tf = tfSec
        var src = base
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
            candCount = 0
        }

        val tfMs = tf * 1000L
        var fromClock = Long.MIN_VALUE
        var fromTimer = Long.MIN_VALUE
        if (si.serverSec >= 0) fromClock = ts - ((si.serverSec % tf) * 1000L + 500L)
        if (si.countdown in 0..tf) fromTimer = ts - ((tf - si.countdown) * 1000L + 500L)
        lastClockSec = si.serverSec
        lastCountdown = si.countdown
        if (si.clockText.isNotEmpty()) lastClockText = si.clockText

        var na = Long.MIN_VALUE
        var how = ""
        var agree = false
        if (fromClock != Long.MIN_VALUE && fromTimer != Long.MIN_VALUE) {
            var d = Math.floorMod(fromClock - fromTimer, tfMs)
            if (d > tfMs / 2) d -= tfMs
            driftMs = d
            if (abs(d) <= 1500L) {
                na = fromClock - d / 2
                how = "clock+timer"
                agree = true
            } else {
                // they disagree: the clock (top of the screen, never covered by the chart) wins
                na = fromClock
                how = "clock"
            }
        } else if (fromClock != Long.MIN_VALUE) {
            na = fromClock
            how = "clock"
            driftMs = null
        } else if (fromTimer != Long.MIN_VALUE) {
            na = fromTimer
            how = "timer"
            driftMs = null
        }

        if (na != Long.MIN_VALUE) {
            if (!synced) {
                anchor = na
                synced = true
                candCount = 0
            } else {
                var diff = Math.floorMod(na - anchor, tfMs)
                if (diff > tfMs / 2) diff -= tfMs
                if (abs(diff) > 1500L) {
                    // big jump: trust it at once only when clock and timer agree, else it must repeat
                    if (agree) {
                        anchor = na
                        candCount = 0
                    } else {
                        var cd = Math.floorMod(na - candAnchor, tfMs)
                        if (cd > tfMs / 2) cd -= tfMs
                        if (candCount > 0 && abs(cd) <= 900L) candCount++ else {
                            candAnchor = na
                            candCount = 1
                        }
                        if (candCount >= 2) {
                            anchor = na
                            candCount = 0
                        }
                    }
                } else {
                    candCount = 0
                    anchor += diff * 3 / 10
                }
            }
            lastSyncAt = ts
            base = src
            source = "$src+$how"
        } else {
            base = src
            source = src
        }
        tfSec = tf
    }

    /** True when the phase was confirmed recently (clock and timer agreeing counts as strong). */
    fun fresh(now: Long): Boolean = synced && now - lastSyncAt < 8000L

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

    /** Short tag for the log: seconds into the candle, timeframe and how sure we are. */
    fun tag(now: Long): String {
        val s = into(now) / 1000
        val mark = when {
            !synced -> "?"
            (driftMs != null && abs(driftMs!!) <= 1500L) -> "✓"
            else -> "~"
        }
        return "⏱${s}/${tfSec}s$mark"
    }
}
