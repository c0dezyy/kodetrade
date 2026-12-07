package com.patient.trader

import kotlin.math.abs
import kotlin.math.max

/**
 * "Does this market have potential?" A market can look slow or quiet on average and still be worth
 * keeping if it prints LONG candles and runs of long candles in one direction (several sequences = the
 * market keeps trending in bursts). Those markets used to be rejected as "many short candles" or
 * "no setups". This detector finds them so they are kept, and it can also enter on a running sequence.
 *
 * A spike (one huge candle, or a forming candle growing far too fast) cancels the potential: that is
 * danger, not opportunity.
 */
object Potential {

    class Pot(
        val score: Float,        // 0..1
        val longShare: Float,    // share of the last 20 closed candles that are long
        val seqs: Int,           // number of long same-direction sequences in the last 30 candles
        val bestRun: Int,        // longest solid same-direction run
        val liveRun: Int,        // solid same-direction run ending at the last closed candle
        val liveDir: Int,
        val recentLong: Boolean, // a long candle among the last 6 closed
        val spike: Boolean
    ) {
        /** Worth keeping and acting on: strong score, a long candle recently, and no spike. */
        val strong: Boolean get() = score >= 0.55f && recentLong && !spike
        fun tag(): String = "POT ${"%.2f".format(score)} (long ${(longShare * 100).toInt()}%, seq $seqs, best $bestRun, live $liveRun${if (liveDir > 0) "↑" else if (liveDir < 0) "↓" else ""})"
    }

    private val EMPTY = Pot(0f, 0f, 0, 0, 0, 0, false, false)

    private fun body(k: Candle) = abs(k.close - k.open)
    private fun clamp(v: Float) = v.coerceIn(0f, 1f)

    fun look(candles: List<Candle>): Pot {
        val c = candles.dropLast(1)
        val n0 = c.size
        if (c.size < 16) return EMPTY
        val atr = Ind.atr(c, 14)
        if (atr < 1f) return EMPTY
        val span = (candles.maxOf { it.high } - candles.minOf { it.low }).coerceAtLeast(1f)
        val w = c.takeLast(30)
        val n = w.size

        // long = clearly bigger than a normal candle AND big compared with the whole visible chart
        fun isLong(k: Candle) = body(k) >= 0.9f * atr && body(k) >= 0.04f * span
        fun solid(k: Candle) = body(k) >= 0.5f * atr

        val ranges = w.map { it.high - it.low }.sorted()
        val med = ranges[ranges.size / 2]
        val medS = max(med, 1f)
        val f = candles.last()
        // big candles that belong to a consistent run are the potential itself, not a spike
        val spikeClosed = (n0 - 3 until n0).any { i ->
            i >= 0 && (c[i].high - c[i].low) > 3.0f * medS && !Rhythm.consistentBig(c, i, medS, f)
        }
        val spikeLive = (f.high - f.low) > 2.6f * medS && !Rhythm.liveConsistent(c, f, medS)
        val spike = spikeClosed || spikeLive

        val last20 = w.takeLast(20)
        val longShare = last20.count { isLong(it) } / last20.size.toFloat()

        // runs of solid candles in one direction; a run counts as a long sequence if >= 3 long and 2+ are long
        var seqs = 0
        var best = 0
        var i = 0
        while (i < n) {
            if (!solid(w[i])) {
                i++
                continue
            }
            var e = i
            while (e + 1 < n && solid(w[e + 1]) && w[e + 1].green == w[i].green) e++
            val len = e - i + 1
            val longs = (i..e).count { isLong(w[it]) }
            if (len >= 3 && longs >= 2) seqs++
            if (len > best) best = len
            i = e + 1
        }

        // the run that is alive right now
        var live = 0
        var liveDir = 0
        if (solid(w[n - 1])) {
            liveDir = if (w[n - 1].green) 1 else -1
            var q = n - 1
            while (q >= 0 && solid(w[q]) && w[q].green == w[n - 1].green) {
                live++
                q--
            }
        }
        val recentLong = w.takeLast(6).any { isLong(it) }

        val score = 0.30f * clamp(longShare / 0.30f) +
            0.35f * clamp(seqs / 2f) +
            0.15f * clamp((best - 2) / 2f) +
            0.20f * clamp((live - 1) / 2f)
        return Pot(if (spike) score * 0.4f else score, longShare, seqs, best, live, liveDir, recentLong, spike)
    }

    /**
     * Enter on a long sequence that is running now (2+ solid candles one way) in a market that has shown it
     * trends in bursts. Same safety net as the other entries: clean wicks, not exhausted, not stretched, live
     * candle and price speed agree, not choppy, higher timeframe not against.
     */
    fun entry(
        candles: List<Candle>, p: Params, bump: Float, now: Long, lossStreak: Int, quality: Int
    ): Decision? {
        if (candles.size < MIN_CANDLES + 8) return null
        if (quality < p.minQuality) return null
        val pot = look(candles)
        if (!pot.strong || pot.liveRun < 2 || pot.liveDir == 0) return null
        if (Sneak.choppy(candles) != null) return null
        val c = candles.dropLast(1)
        val f = candles.last()
        val n = c.size
        val atr = Ind.atr(c, 14)
        if (atr < 1f) return null
        val d = pot.liveDir

        val last2 = c.takeLast(2)
        if (last2.any { body(it) < 0.7f * atr }) return null
        if (last2.any { k ->
                val rg = k.high - k.low
                rg > 0f && (if (d > 0) k.high - k.close else k.close - k.low) / rg > 0.35f
            }
        ) return null
        val runSize = (c[n - 1].close - c[n - pot.liveRun].open) * d / atr
        if (runSize > 5.5f || runSize < 1.2f) return null

        val closes = c.map { it.close }
        val e21 = Ind.ema(closes, 21)
        val e9 = Ind.ema(closes, 9)
        if ((e9[n - 1] - e21[n - 1]) * d <= 0f) return null
        if ((closes[n - 1] - e21[n - 1]) * d / atr > 3.0f) return null
        val rsi = Ind.rsi(closes, 14)[n - 1]
        if ((d > 0 && rsi > 80f) || (d < 0 && rsi < 20f)) return null
        val htf = Strategy.htfTrend(closes)
        if (htf == -d && (p.htfStrict || lossStreak > 0)) return null
        val er = Ind.er(closes, 10.coerceAtMost(n - 1))

        val mv = (f.close - f.open) * d / atr
        if (mv < -0.05f || mv > 1.4f) return null
        val rgf = f.high - f.low
        val against = if (d > 0) f.high - max(f.open, f.close) else minOf(f.open, f.close) - f.low
        if (rgf > 0.6f * atr && against > 0.5f * rgf) return null

        val sp = Speed.read(candles, now)
        if (Speed.gate(sp, d) != null) return null
        if (Forming.check(candles, atr, now, d, p) != null) return null

        val conv = (0.35f + 0.30f * pot.score + 0.10f * (if (htf == d) 1f else 0f) +
            0.10f * ((er - 0.2f) / 0.4f).coerceIn(0f, 1f) + Speed.bonus(sp, d)).coerceIn(0f, 1f)
        val need = 0.58f + 0.06f * bump + 0.04f * lossStreak
        if (conv < need) return null
        val tag = if (d > 0) "BUY" else "SELL"
        return Decision(
            d,
            "$tag seq ride ${"%.2f".format(conv)}/${"%.2f".format(need)} run${pot.liveRun} ${pot.tag()} ${sp.tag()}",
            quality, conv, listOf("Seq ride"), false, true
        )
    }
}
