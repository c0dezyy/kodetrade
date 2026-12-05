package com.patient.trader

import kotlin.math.abs

/**
 * Judges the candle that is forming right now. The first seconds of a candle are noise: it opens, ticks
 * up, ticks down, crosses its own open several times. A decision taken there is a coin flip, so:
 *
 *  1. SETTLE   - no decision until the candle has lived long enough (share of the timeframe, mode based).
 *  2. FLIPPING - if the candle keeps crossing its own open (flip count above the mode limit) there is no
 *                decision, unless it has been calm for a while AND is now clearly moving one way.
 *  3. MOVING   - the candle must already be moving WITH the trade by a mode-based minimum.
 *  4. CLEAN    - a candle with a big range but a tiny body (long wicks both sides) is indecision.
 *
 * Counters restart every candle, and also when the forming candle turns out to be a different candle
 * than the one we were tracking (the chart scrolled / the old candle was still drawn at the open).
 */
object Forming {
    private var slot = -1L
    private var openAt = 0L
    private var side = 0
    private var crosses = 0
    private var lastCross = 0L
    private var lastX = Int.MIN_VALUE

    @Synchronized
    fun reset() {
        slot = -1L
        openAt = 0L
        side = 0
        crosses = 0
        lastCross = 0L
        lastX = Int.MIN_VALUE
    }

    @Synchronized
    private fun restart(ts: Long) {
        side = 0
        crosses = 0
        lastCross = 0L
        openAt = ts
    }

    /** Call every tick with the forming candle (last in the list). */
    @Synchronized
    fun observe(slotNow: Long, ts: Long, f: Candle, atr: Float, pitch: Float) {
        if (slotNow != slot) {
            slot = slotNow
            restart(ts)
            lastX = f.x
        }
        // a different candle than before (the old one was still drawn at the open, or the chart scrolled)
        if (pitch > 0f && lastX != Int.MIN_VALUE && abs(f.x - lastX) >= 0.8f * pitch) {
            restart(ts)
        }
        lastX = f.x
        if (atr < 1f) return
        val mv = (f.close - f.open) / atr
        val s = if (mv >= 0.06f) 1 else if (mv <= -0.06f) -1 else 0
        if (s != 0) {
            if (side != 0 && s != side) {
                crosses++
                lastCross = ts
            }
            side = s
        }
    }

    @Synchronized
    fun flips(): Int = crosses

    /**
     * Why the forming candle is NOT good enough to decide on, or null when it is.
     * settle / needMove can be switched off for the very fast "ultra" mode, which has its own push logic.
     */
    @Synchronized
    fun check(
        candles: List<Candle>, atr: Float, now: Long, dir: Int, p: Params,
        settle: Boolean = true, needMove: Boolean = true
    ): String? {
        if (candles.isEmpty() || atr < 1f) return null
        val f = candles.last()
        val tfMs = CandleClock.tfSec * 1000L
        val age = if (CandleClock.synced) CandleClock.into(now) else now - openAt
        if (settle) {
            val need = minOf(maxOf(p.settleMinMs, (tfMs * p.settleFrac).toLong()), tfMs / 4)
            if (age < need) return "candle just opened (${age / 1000}s of ${need / 1000}s) - letting it settle"
        }
        val mv = (f.close - f.open) * dir / atr
        if (crosses > p.maxCross) {
            val calm = now - lastCross >= p.calmMs
            if (!(calm && mv >= 0.3f)) return "candle flipping around its open ($crosses flips)"
        }
        val rg = f.high - f.low
        if (rg > 0.6f * atr && abs(f.close - f.open) < 0.3f * rg) return "live candle indecisive (big range, small body)"
        if (needMove && mv < p.minMove) return "live candle not moving with the trade yet (${"%.2f".format(mv)} ATR)"
        return null
    }
}
