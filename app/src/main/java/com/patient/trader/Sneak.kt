package com.patient.trader

import kotlin.math.abs
import kotlin.math.max

/**
 * Fast trend entries and a "is this market going back and forth?" detector.
 *
 *  trend()  - the last closed candles run one way with real bodies and clean wicks, the candle forming
 *             now agrees and price speed agrees: sneak in with the move, right away.
 *  ultra()  - for trade times of 5 s or less: decides from the live push (price speed over ~1 s) plus the
 *             candles around it, as fast as the movement, with a spike / reversal guard.
 *  choppy() - null when the market trends, else why it is going back and forth (change market).
 */
object Sneak {
    private val hist = ArrayList<Pair<Long, Float>>()

    @Synchronized
    fun observe(ts: Long, price: Float) {
        hist.add(Pair(ts, price))
        while (hist.size > 0 && ts - hist[0].first > 10000L) hist.removeAt(0)
        while (hist.size > 240) hist.removeAt(0)
    }

    @Synchronized
    fun reset() {
        hist.clear()
    }

    /** Price change over about the last windowMs (null when there is not enough live data). */
    @Synchronized
    private fun vel(now: Long, windowMs: Long): Float? {
        if (hist.size < 3) return null
        val old = hist.firstOrNull { now - it.first <= windowMs } ?: return null
        val last = hist.last()
        if (last.first - old.first < windowMs / 3) return null
        return last.second - old.second
    }

    /** Signed price change over about the last windowMs, null without enough live data. */
    @Synchronized
    fun velocity(now: Long, windowMs: Long): Float? = vel(now, windowMs)

    /** How fast the price is moving right now (absolute change over ~windowMs), null without live data. */
    @Synchronized
    fun speed(now: Long, windowMs: Long): Float? {
        val v = vel(now, windowMs) ?: return null
        return abs(v)
    }

    private fun body(k: Candle) = abs(k.close - k.open)

    /** Wick on the side AGAINST the direction, as a share of the candle range (0 = clean). */
    private fun counterWick(k: Candle, dir: Int): Float {
        val rg = k.high - k.low
        if (rg <= 0f) return 0f
        val w = if (dir > 0) k.high - k.close else k.close - k.low
        return w / rg
    }

    /** Why this market is going back and forth, or null when it is trending / usable. */
    fun choppy(candles: List<Candle>): String? {
        val c = candles.dropLast(1)
        val n = c.size
        if (n < 10) return null
        val last = c.takeLast(10)
        var flips = 0
        for (i in 1 until last.size) if (last[i].green != last[i - 1].green) flips++
        if (flips >= 7) return "candles flip every bar ($flips/9)"
        val atr = Ind.atr(c, 14)
        if (atr < 1f) return null
        val closes = c.map { it.close }
        val er = Ind.er(closes, 12.coerceAtMost(n - 1))
        if (er < 0.10f) return "no direction (ER ${"%.2f".format(er)})"
        // price turned around: the last 5 closes moved one way by > 1 ATR, the 5 before the other way
        if (n >= 11) {
            val a = closes[n - 1] - closes[n - 6]
            val b = closes[n - 6] - closes[n - 11]
            if (abs(a) > 1.2f * atr && abs(b) > 1.2f * atr && a * b < 0f) return "price turned around"
        }
        return null
    }

    /** Several closed candles in one direction + the live candle and price speed agree. */
    fun trend(candles: List<Candle>, p: Params, bump: Float, now: Long, lossStreak: Int, quality: Int): Decision? {
        if (candles.size < MIN_CANDLES + 2) return null
        if (quality < p.minQuality) return null
        if (choppy(candles) != null) return null
        val c = candles.dropLast(1)
        val f = candles.last()
        val n = c.size
        val atr = Ind.atr(c, 14)
        if (atr < 1f) return null

        val l3 = c.takeLast(3)
        val dir = if (l3.all { it.green }) 1 else if (l3.none { it.green }) -1 else 0
        if (dir == 0) return null
        val bodies = l3.map { body(it) / atr }
        if (bodies.any { it < 0.25f }) return null                       // real candles only
        if (bodies.last() < 0.5f * (bodies.sum() / 3f)) return null       // not fading out
        if (l3.any { counterWick(it, dir) > 0.4f }) return null           // clean, no rejection wicks
        val run = (l3.last().close - l3.first().open) * dir / atr
        if (run < 0.9f || run > 4.2f) return null                         // enough move, not exhausted

        val closes = c.map { it.close }
        val e9 = Ind.ema(closes, 9)
        val e21 = Ind.ema(closes, 21)
        if ((e9[n - 1] - e21[n - 1]) * dir <= 0f) return null
        if ((e9[n - 1] - e9[n - 3]) * dir <= 0f) return null
        val stretch = (closes[n - 1] - e21[n - 1]) * dir / atr
        if (stretch > 2.8f) return null
        val rsi = Ind.rsi(closes, 14)[n - 1]
        if (dir > 0 && rsi > 78f) return null
        if (dir < 0 && rsi < 22f) return null
        val er = Ind.er(closes, 10.coerceAtMost(n - 1))
        if (er < 0.35f) return null
        val htf = Strategy.htfTrend(closes)
        if (htf == -dir && (p.htfStrict || lossStreak > 0)) return null

        // the candle forming now
        val mv = (f.close - f.open) * dir / atr
        if (mv < -0.05f || mv > 1.3f) return null
        val rg = f.high - f.low
        val against = if (dir > 0) f.high - max(f.open, f.close) else minOf(f.open, f.close) - f.low
        if (rg > 0.6f * atr && against > 0.5f * rg) return null
        val v = vel(now, 1500L)
        if (v != null && v * dir / atr < -0.03f) return null
        if (Speed.gate(Speed.read(candles, now), dir) != null) return null
        if (Forming.check(candles, atr, now, dir, p) != null) return null     // opening noise / flipping candle

        val conv = (0.3f + 0.15f * (er - 0.35f) / 0.4f + 0.1f * (if (htf == dir) 1f else 0f) +
            0.1f * (bodies.sum() / 3f).coerceAtMost(1f)).coerceIn(0f, 1f)
        val need = 0.35f + 0.08f * bump + 0.04f * lossStreak
        if (conv < need) return null
        val tag = if (dir > 0) "BUY" else "SELL"
        return Decision(dir, "$tag sneak: 3 clean candles ${"%.1f".format(run)}ATR, ER ${"%.2f".format(er)}, live ok", quality, conv, listOf("Gut sneak"), false, true)
    }

    /** For trade times of a few seconds: follow the live push, as fast as it moves, with a spike guard. */
    fun ultra(candles: List<Candle>, p: Params, bump: Float, now: Long, lossStreak: Int, quality: Int): Decision? {
        if (candles.size < MIN_CANDLES + 2) return null
        if (quality < p.minQuality) return null
        if (choppy(candles) != null) return null
        val c = candles.dropLast(1)
        val f = candles.last()
        val n = c.size
        val atr = Ind.atr(c, 14)
        if (atr < 1f) return null

        val v1 = vel(now, 1000L) ?: return null
        val dir = if (v1 > 0f) 1 else -1
        val push = abs(v1) / atr
        val need = 0.12f + 0.05f * bump + 0.03f * lossStreak
        if (push < need) return null
        if (push > 1.2f) return null                                      // spike: do not chase
        val v2 = vel(now, 350L)
        if (v2 != null && v2 * dir < 0f) return null                      // the push is already stalling / turning
        val sp = Speed.read(candles, now)
        if (Speed.gate(sp, dir) != null) return null                      // slowing, turning or spiking
        if (Forming.check(candles, atr, now, dir, p, settle = false, needMove = false) != null) return null   // flipping candle
        if (sp.live && sp.dir == dir && sp.state == "STALL") return null  // the push ran out of steam

        val mv = (f.close - f.open) * dir / atr
        if (mv < 0.05f || mv > 1.4f) return null                           // live candle must agree, not be stretched
        val l1 = c[n - 1]
        if (l1.green != (dir > 0) && body(l1) > 0.8f * atr) return null   // a big candle just went the other way
        val agree = c.takeLast(3).count { it.green == (dir > 0) }
        if (agree < 2) return null                                         // surroundings must lean the same way
        val closes = c.map { it.close }
        val htf = Strategy.htfTrend(closes)
        if (htf == -dir && p.htfStrict) return null
        val rsi = Ind.rsi(closes, 14)[n - 1]
        if ((dir > 0 && rsi > 82f) || (dir < 0 && rsi < 18f)) return null
        val rg = f.high - f.low
        val against = if (dir > 0) f.high - max(f.open, f.close) else minOf(f.open, f.close) - f.low
        if (rg > 0.6f * atr && against > 0.5f * rg) return null

        val tag = if (dir > 0) "BUY" else "SELL"
        return Decision(dir, "$tag fast push ${"%.2f".format(push)}ATR/s, $agree/3 candles agree", quality, push, listOf("Gut ultra"), false, true)
    }
}
