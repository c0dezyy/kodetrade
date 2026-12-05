package com.patient.trader

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Named candle patterns, judged IN CONTEXT. A hammer in the middle of nowhere is noise; a hammer after a
 * down-leg, sitting on a swing low or outside the Bollinger band is a signal. Every reversal pattern
 * therefore needs (1) a leg before it and (2) a location (swing level / band / RSI extreme).
 * Continuation patterns need the trend (EMA stack, higher timeframe) to agree.
 *
 * Votes use the same Vote type as the other strategies (kind: 1 trend following, -1 reversal).
 */
object Patterns {

    private fun body(k: Candle) = abs(k.close - k.open)
    private fun rng(k: Candle) = k.high - k.low
    private fun upper(k: Candle) = k.high - max(k.open, k.close)
    private fun lower(k: Candle) = min(k.open, k.close) - k.low
    private fun dirOf(k: Candle) = if (k.green) 1 else -1

    /** Move of the last `k` closed candles before index `end` (inclusive) in ATRs, signed (+ = up). */
    private fun leg(c: List<Candle>, end: Int, k: Int, atr: Float): Float {
        val s = end - k
        if (s < 0) return 0f
        return (c[end].close - c[s].close) / atr
    }

    /** Is the candle sitting at a place where a reversal makes sense? side = the direction we would trade. */
    private fun atLocation(x: Ctx, k: Candle, i: Int, side: Int): Boolean {
        var s = 0
        if (side > 0) {
            if (k.low <= x.swingLow + 0.6f * x.atr) s++
            if (k.low <= x.bb.lo[i] || x.c[max(0, i - 1)].low <= x.bb.lo[max(0, i - 1)]) s++
            if (x.rsi[i] < 40f) s++
        } else {
            if (k.high >= x.swingHigh - 0.6f * x.atr) s++
            if (k.high >= x.bb.up[i] || x.c[max(0, i - 1)].high >= x.bb.up[max(0, i - 1)]) s++
            if (x.rsi[i] > 60f) s++
        }
        return s >= 1
    }

    /** Reversal patterns: hammer / shooting star, tweezer, piercing / dark cloud, harami, exhaustion. */
    fun reversal(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        if (n < 8) return null
        val a = x.atr
        val k = c[n - 1]
        val p = c[n - 2]
        val i = n - 1

        // ---- hammer (after a down-leg) / shooting star (after an up-leg)
        val rg = rng(k)
        if (rg >= 0.6f * a && body(k) > 0f) {
            if (lower(k) >= 2f * body(k) && upper(k) <= 0.35f * body(k) + 0.05f * rg && leg(c, n - 2, 4, a) <= -1.0f &&
                atLocation(x, k, i, 1) && k.close >= k.low + 0.6f * rg
            ) return Vote(1, 1.2f, "Hammer", -1)
            if (upper(k) >= 2f * body(k) && lower(k) <= 0.35f * body(k) + 0.05f * rg && leg(c, n - 2, 4, a) >= 1.0f &&
                atLocation(x, k, i, -1) && k.close <= k.high - 0.6f * rg
            ) return Vote(-1, 1.2f, "Shooting star", -1)
        }

        // ---- tweezer bottom / top: two candles that stop at the same level
        if (abs(k.low - p.low) <= 0.12f * a && !p.green && k.green && body(k) >= 0.3f * a &&
            leg(c, n - 3, 4, a) <= -0.8f && atLocation(x, k, i, 1)
        ) return Vote(1, 1.3f, "Tweezer", -1)
        if (abs(k.high - p.high) <= 0.12f * a && p.green && !k.green && body(k) >= 0.3f * a &&
            leg(c, n - 3, 4, a) >= 0.8f && atLocation(x, k, i, -1)
        ) return Vote(-1, 1.3f, "Tweezer", -1)

        // ---- piercing line / dark cloud cover
        val pMid = (p.open + p.close) / 2f
        if (!p.green && body(p) >= 0.8f * a && k.green && k.open <= p.close && k.close > pMid && k.close < p.open &&
            body(k) >= 0.5f * a && atLocation(x, k, i, 1)
        ) return Vote(1, 1.3f, "Piercing", -1)
        if (p.green && body(p) >= 0.8f * a && !k.green && k.open >= p.close && k.close < pMid && k.close > p.open &&
            body(k) >= 0.5f * a && atLocation(x, k, i, -1)
        ) return Vote(-1, 1.3f, "Dark cloud", -1)

        // ---- harami: a small candle inside a big one, colour flips, with RSI on the right side
        if (body(p) >= 1.0f * a && body(k) <= 0.4f * body(p) &&
            max(k.open, k.close) <= max(p.open, p.close) && min(k.open, k.close) >= min(p.open, p.close)
        ) {
            if (!p.green && k.green && x.rsi[i] < 42f && atLocation(x, k, i, 1)) return Vote(1, 0.9f, "Harami", -1)
            if (p.green && !k.green && x.rsi[i] > 58f && atLocation(x, k, i, -1)) return Vote(-1, 0.9f, "Harami", -1)
        }

        // ---- exhaustion: 4+ candles one way, the last one smaller and rejected by a wick, RSI stretched
        var run = 0
        var q = n - 2
        while (q >= 0 && c[q].green == p.green && body(c[q]) >= 0.15f * a) {
            run++
            q--
        }
        if (run >= 4 && body(k) < 0.6f * body(p) && rg > 0f) {
            if (p.green && upper(k) >= 0.4f * rg && x.rsi[i] > 66f && !k.green) return Vote(-1, 1.2f, "Exhaustion", -1)
            if (!p.green && lower(k) >= 0.4f * rg && x.rsi[i] < 34f && k.green) return Vote(1, 1.2f, "Exhaustion", -1)
        }
        return null
    }

    /** Continuation patterns: three soldiers / crows, rising-falling three methods, flag breakout, marubozu. */
    fun continuation(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        if (n < 8) return null
        val a = x.atr
        val k = c[n - 1]
        val trend = if (x.e9[n - 1] > x.e21[n - 1]) 1 else -1
        val htfOk = { s: Int -> x.htf != -s }

        // ---- three white soldiers / three black crows
        val k1 = c[n - 3]
        val k2 = c[n - 2]
        val d = dirOf(k)
        if (dirOf(k1) == d && dirOf(k2) == d && trend == d && htfOk(d)) {
            val bodiesOk = body(k1) >= 0.5f * a && body(k2) >= 0.5f * a && body(k) >= 0.5f * a
            val opensInside = if (d > 0)
                k2.open >= k1.open && k2.open <= k1.close && k.open >= k2.open && k.open <= k2.close
            else
                k2.open <= k1.open && k2.open >= k1.close && k.open <= k2.open && k.open >= k2.close
            val cleanTop = listOf(k1, k2, k).all { (if (d > 0) upper(it) else lower(it)) <= 0.3f * rng(it) }
            val progress = if (d > 0) k2.close > k1.close && k.close > k2.close else k2.close < k1.close && k.close < k2.close
            val rsiOk = if (d > 0) x.rsi[n - 1] < 78f else x.rsi[n - 1] > 22f
            if (bodiesOk && opensInside && cleanTop && progress && rsiOk) {
                return Vote(d, 1.3f, if (d > 0) "3 soldiers" else "3 crows", 1)
            }
        }

        // ---- rising / falling three methods: long candle, small pause inside it, long candle again
        if (n >= 6) {
            val first = c[n - 5]
            val df = dirOf(first)
            if (body(first) >= 0.9f * a && dirOf(k) == df && trend == df && htfOk(df) && body(k) >= 0.6f * a) {
                var inside = true
                var small = true
                for (j in n - 4..n - 2) {
                    if (c[j].high > first.high || c[j].low < first.low) inside = false
                    if (body(c[j]) > 0.55f * body(first)) small = false
                }
                val beyond = if (df > 0) k.close > first.close else k.close < first.close
                val pause = (n - 4..n - 2).count { dirOf(c[it]) != df } >= 2
                if (inside && small && beyond && pause) {
                    return Vote(df, 1.4f, if (df > 0) "Rising 3" else "Falling 3", 1)
                }
            }
        }

        // ---- flag: a strong pole, a short tight pause against it, then a close through the pause
        if (n >= 8) {
            for (pause in 2..4) {
                val pEnd = n - 1 - pause
                if (pEnd - 1 < 0) break
                val pole0 = c[pEnd - 1]
                val pole1 = c[pEnd]
                val dp = dirOf(pole1)
                if (dirOf(pole0) != dp || trend != dp || !htfOk(dp)) continue
                val poleSize = (pole1.close - pole0.open) * dp
                if (poleSize < 1.8f * a) continue
                var tight = true
                var fHigh = -Float.MAX_VALUE
                var fLow = Float.MAX_VALUE
                for (j in pEnd + 1..n - 2) {
                    if (rng(c[j]) > 0.9f * a) tight = false
                    fHigh = max(fHigh, c[j].high)
                    fLow = min(fLow, c[j].low)
                }
                if (!tight) continue
                val retrace = if (dp > 0) (pole1.close - fLow) / poleSize else (fHigh - pole1.close) / poleSize
                if (retrace > 0.5f) continue
                val broke = if (dp > 0) k.green && k.close > fHigh else !k.green && k.close < fLow
                if (broke && dirOf(k) == dp && body(k) >= 0.4f * a) {
                    return Vote(dp, 1.5f, if (dp > 0) "Bull flag" else "Bear flag", 1)
                }
            }
        }

        // ---- marubozu: a full-bodied candle in the trend direction
        val rgk = rng(k)
        if (rgk > 0f && body(k) >= 1.1f * a && body(k) >= 0.85f * rgk && body(k) <= 2.2f * a &&
            trend == d && htfOk(d) && x.adx[n - 1] >= 18f
        ) {
            val prevOpp = dirOf(c[n - 2]) != d && body(c[n - 2]) > 0.9f * a
            if (!prevOpp) return Vote(d, 1.0f, "Marubozu", 1)
        }
        return null
    }
}
