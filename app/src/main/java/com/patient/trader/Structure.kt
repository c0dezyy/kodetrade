package com.patient.trader

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Price-action / market-structure strategies that have stayed useful across the last few years of
 * retail charting (2023-2026): break of structure, change of character, fair value gap retest,
 * order block retest and the volatility squeeze release. They only read the candles on screen, so
 * they work on any market and any zoom.
 */
object Structure {

    private fun body(k: Candle) = abs(k.close - k.open)

    /** Index list of confirmed swing highs / lows (2 candles each side) among the closed candles. */
    private class Pivots(val highs: List<Int>, val lows: List<Int>)

    private fun pivots(c: List<Candle>): Pivots {
        val hs = ArrayList<Int>()
        val ls = ArrayList<Int>()
        for (i in 2..c.size - 3) {
            val k = c[i]
            if (k.high > c[i - 1].high && k.high > c[i - 2].high && k.high >= c[i + 1].high && k.high >= c[i + 2].high) hs.add(i)
            if (k.low < c[i - 1].low && k.low < c[i - 2].low && k.low <= c[i + 1].low && k.low <= c[i + 2].low) ls.add(i)
        }
        return Pivots(hs, ls)
    }

    /**
     * Break of structure: a fresh close beyond the latest swing, in the direction the structure already runs
     * (higher highs + higher lows for a buy, lower lows + lower highs for a sell). Trend continuation.
     */
    fun bos(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        if (n < 12) return null
        val pv = pivots(c)
        if (pv.highs.size < 2 || pv.lows.size < 2) return null
        val k = c[n - 1]
        val prev = c[n - 2]
        val h1 = c[pv.highs[pv.highs.size - 1]].high
        val h0 = c[pv.highs[pv.highs.size - 2]].high
        val l1 = c[pv.lows[pv.lows.size - 1]].low
        val l0 = c[pv.lows[pv.lows.size - 2]].low
        if (h1 > h0 && l1 > l0 && k.green && k.close > h1 && prev.close <= h1 && body(k) >= 0.4f * x.atr && x.htf != -1)
            return Vote(1, 1.3f, "BOS", 1)
        if (h1 < h0 && l1 < l0 && !k.green && k.close < l1 && prev.close >= l1 && body(k) >= 0.4f * x.atr && x.htf != 1)
            return Vote(-1, 1.3f, "BOS", 1)
        return null
    }

    /**
     * Change of character: the structure was running one way (lower highs and lower lows) and price now closes
     * above the last lower high (or the mirror). The first sign that the old trend is over.
     */
    fun choch(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        if (n < 12) return null
        val pv = pivots(c)
        if (pv.highs.size < 2 || pv.lows.size < 2) return null
        val k = c[n - 1]
        val prev = c[n - 2]
        val h1 = c[pv.highs[pv.highs.size - 1]].high
        val h0 = c[pv.highs[pv.highs.size - 2]].high
        val l1 = c[pv.lows[pv.lows.size - 1]].low
        val l0 = c[pv.lows[pv.lows.size - 1 - 1]].low
        if (h1 < h0 && l1 < l0 && k.green && k.close > h1 && prev.close <= h1 && body(k) >= 0.5f * x.atr && x.rsi[n - 1] < 68f)
            return Vote(1, 1.4f, "CHoCH", -1)
        if (h1 > h0 && l1 > l0 && !k.green && k.close < l1 && prev.close >= l1 && body(k) >= 0.5f * x.atr && x.rsi[n - 1] > 32f)
            return Vote(-1, 1.4f, "CHoCH", -1)
        return null
    }

    /**
     * Fair value gap: an impulse candle leaves a hole between the candle before and the candle after it.
     * Price that comes back into the hole and gets rejected is a continuation entry.
     */
    fun fvg(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        if (n < 10) return null
        val k = c[n - 1]
        for (i in max(1, n - 14)..n - 4) {
            val mid = c[i]
            if (body(mid) < 0.9f * x.atr) continue
            // bullish gap
            val gapLo = c[i - 1].high
            val gapHi = c[i + 1].low
            if (mid.green && gapHi - gapLo >= 0.2f * x.atr) {
                var filled = false
                for (j in i + 2..n - 2) if (c[j].low < gapLo - 0.1f * x.atr) filled = true
                if (!filled && k.low <= gapHi && k.low >= gapLo - 0.1f * x.atr && k.green &&
                    k.close > (gapLo + gapHi) / 2f && body(k) >= 0.3f * x.atr && x.htf != -1
                ) return Vote(1, 1.3f, "FVG", 1)
            }
            // bearish gap
            val gHi = c[i - 1].low
            val gLo = c[i + 1].high
            if (!mid.green && gHi - gLo >= 0.2f * x.atr) {
                var filled = false
                for (j in i + 2..n - 2) if (c[j].high > gHi + 0.1f * x.atr) filled = true
                if (!filled && k.high >= gLo && k.high <= gHi + 0.1f * x.atr && !k.green &&
                    k.close < (gLo + gHi) / 2f && body(k) >= 0.3f * x.atr && x.htf != 1
                ) return Vote(-1, 1.3f, "FVG", 1)
            }
        }
        return null
    }

    /**
     * Order block: the last opposite-coloured candle before a strong impulse. When price returns to that candle
     * and is rejected, big players tend to defend it.
     */
    fun orderBlock(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        if (n < 12) return null
        val k = c[n - 1]
        for (i in max(1, n - 16)..n - 6) {
            val ob = c[i]
            if (body(ob) < 0.25f * x.atr) continue
            // bullish block: a red candle, then a rally of 1.4+ ATR within 3 candles
            if (!ob.green && c[i + 3].close - ob.high >= 1.4f * x.atr && c[i + 1].green) {
                var broken = false
                for (j in i + 4..n - 2) if (c[j].close < ob.low) broken = true
                if (!broken && k.low <= ob.high && k.close > ob.low && k.green &&
                    body(k) >= 0.3f * x.atr && x.htf != -1 && x.rsi[n - 1] < 66f
                ) return Vote(1, 1.4f, "Order block", 1)
            }
            // bearish block: a green candle, then a drop of 1.4+ ATR within 3 candles
            if (ob.green && ob.low - c[i + 3].close >= 1.4f * x.atr && !c[i + 1].green) {
                var broken = false
                for (j in i + 4..n - 2) if (c[j].close > ob.high) broken = true
                if (!broken && k.high >= ob.low && k.close < ob.high && !k.green &&
                    body(k) >= 0.3f * x.atr && x.htf != 1 && x.rsi[n - 1] > 34f
                ) return Vote(-1, 1.4f, "Order block", 1)
            }
        }
        return null
    }

    /**
     * Squeeze release (Bollinger bands inside a Keltner channel for a while, then the bands open with
     * momentum). Volatility compression followed by expansion.
     */
    fun squeeze(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        if (n < 22) return null
        val k = c[n - 1]
        val kcWidth = 2f * 1.5f * x.atr
        var on = 0
        for (i in n - 9..n - 2) if (x.bb.up[i] - x.bb.lo[i] < kcWidth) on++
        val nowOff = x.bb.up[n - 1] - x.bb.lo[n - 1] >= kcWidth
        if (on < 4 || !nowOff) return null
        val mom = k.close - x.bb.mid[n - 1]
        val mom0 = c[n - 2].close - x.bb.mid[n - 2]
        if (k.green && mom > 0f && mom > mom0 && body(k) >= 0.5f * x.atr && x.htf != -1) return Vote(1, 1.4f, "Squeeze fire", 1)
        if (!k.green && mom < 0f && mom < mom0 && body(k) >= 0.5f * x.atr && x.htf != 1) return Vote(-1, 1.4f, "Squeeze fire", 1)
        return null
    }
}
