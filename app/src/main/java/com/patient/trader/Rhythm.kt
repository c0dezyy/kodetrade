package com.patient.trader

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Tells a GOOD long candle from a BAD one, and a clean run from chop.
 *
 *  - A long candle is good when it belongs to a consistent run: same colour as its neighbour, a real body,
 *    a clean wick against the move. That is a trend, not a spike. A long candle with a big wick, or one
 *    that is followed by the opposite colour, or one that is far too big, is still a spike.
 *  - Chop is what a market prints after a run runs out: small candles of mixed colour that overlap each other
 *    and go nowhere. It is scored on colour flips, efficiency of the last 8 closes, candle overlap and how
 *    many bodies are small compared with the normal candle size. A fresh run of 2 solid candles cancels it.
 */
object Rhythm {
    private fun body(k: Candle) = abs(k.close - k.open)
    private fun range(k: Candle) = k.high - k.low

    /** Wick against the candle's own direction, as a share of its range (0 = clean). */
    private fun counterWick(k: Candle): Float {
        val rg = range(k)
        if (rg <= 0f) return 1f
        return (if (k.green) k.high - k.close else k.close - k.low) / rg
    }

    /**
     * True when the big closed candle closed[i] is part of a consistent run and not a spike:
     * not absurdly big, mostly body, clean wick, and the candle before it (or after it, or the forming one
     * for the last closed candle) has the same colour with a real body.
     */
    fun consistentBig(closed: List<Candle>, i: Int, med: Float, forming: Candle? = null): Boolean {
        if (i < 0 || i >= closed.size) return false
        val k = closed[i]
        val rg = range(k)
        if (rg <= 0f || rg > 4.5f * med) return false
        if (body(k) / rg < 0.6f) return false
        if (counterWick(k) > 0.25f) return false
        val prevSame = i > 0 && closed[i - 1].green == k.green && body(closed[i - 1]) >= 0.8f * med
        val next: Candle? = if (i < closed.size - 1) closed[i + 1] else forming
        val nextSame = next != null && next.green == k.green && body(next) >= 0.8f * med
        return prevSame || nextSame
    }

    /** True when the forming candle is a clean continuation of the last closed candle (not a spike). */
    fun liveConsistent(closed: List<Candle>, f: Candle, med: Float): Boolean {
        if (closed.isEmpty()) return false
        val last = closed[closed.size - 1]
        val rg = range(f)
        if (rg <= 0f || rg > 4f * med) return false
        if (last.green != f.green || body(last) < 0.8f * med) return false
        return body(f) / rg >= 0.65f && counterWick(f) <= 0.25f
    }

    /** The last 2 closed candles are the same colour, solid and mostly body: a run has just started. */
    fun freshRun(closed: List<Candle>, atr: Float): Boolean {
        if (closed.size < 2 || atr < 1f) return false
        val a = closed[closed.size - 2]
        val b = closed[closed.size - 1]
        fun ok(k: Candle): Boolean {
            val rg = range(k)
            return rg > 0f && body(k) >= 0.8f * atr && body(k) / rg >= 0.6f
        }
        return a.green == b.green && ok(a) && ok(b)
    }

    class Chop(val chop: Boolean, val points: Int, val tag: String)

    private val NO_CHOP = Chop(false, 0, "")

    /**
     * Is the market printing ONLY small, mixed, overlapping candles that go nowhere? (closed candles only)
     * A window that also holds a long candle is a normal mix and is never chop.
     */
    fun chop(closed: List<Candle>, atr: Float): Chop {
        if (closed.size < 12 || atr < 1f) return NO_CHOP
        if (freshRun(closed, atr)) return NO_CHOP
        val w = closed.takeLast(8)
        // a mix of long and short candles is fine: only a window made of short candles only can be "going nowhere"
        if (w.any { body(it) >= 0.8f * atr && range(it) > 0f && body(it) / range(it) >= 0.5f }) return NO_CHOP
        var flips = 0
        for (i in 1 until w.size) if (w[i].green != w[i - 1].green) flips++
        val er8 = Ind.er(closed.takeLast(9).map { it.close }, 8)
        var ovSum = 0f
        for (i in 1 until w.size) {
            val den = min(range(w[i]), range(w[i - 1]))
            val ov = max(0f, min(w[i].high, w[i - 1].high) - max(w[i].low, w[i - 1].low))
            ovSum += if (den <= 0f) 1f else min(1f, ov / den)
        }
        val overlap = ovSum / (w.size - 1)
        val small = w.count { body(it) < 0.35f * atr } / w.size.toFloat()

        val pts = (if (flips >= 4) 2 else if (flips == 3) 1 else 0) +
            (if (er8 < 0.25f) 2 else if (er8 < 0.38f) 1 else 0) +
            (if (overlap >= 0.55f) 2 else if (overlap >= 0.42f) 1 else 0) +
            (if (small >= 0.5f) 1 else 0)
        val tag = "flips $flips/7, ER ${"%.2f".format(er8)}, overlap ${"%.2f".format(overlap)}, small ${(small * 100).toInt()}%"
        return Chop(pts >= 4, pts, tag)
    }
}
