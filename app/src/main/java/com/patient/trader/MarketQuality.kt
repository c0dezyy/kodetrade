package com.patient.trader

import kotlin.math.abs
import kotlin.math.sqrt

class Quality(val score: Int, val block: Boolean, val reason: String)

/**
 * Scores how readable / tradeable the candles of the current market are (0-100).
 * block = true means "do not trade right now" (spike, flat, choppy, indecision).
 */
object MarketQuality {

    fun assess(c: List<Candle>): Quality {
        if (c.size < MIN_CANDLES) return Quality(0, true, "Too few candles (${c.size})")
        val closed = c.dropLast(1)
        val forming = c.last()
        val recent = closed.takeLast(20)
        val ranges = recent.map { it.high - it.low }
        val sorted = ranges.sorted()
        val med = sorted[sorted.size / 2]
        if (med < 2f) return Quality(5, true, "Candles too small / flat")

        val spikes = ranges.count { it > 2.5f * med }
        val recentSpike = closed.takeLast(3).any { it.high - it.low > 2.5f * med }
        val fast = forming.high - forming.low > 2.2f * med

        val l8 = closed.takeLast(8)
        var flips8 = 0
        for (i in 1 until l8.size) if (l8[i].green != l8[i - 1].green) flips8++
        val l12 = closed.takeLast(12)
        var flips12 = 0
        for (i in 1 until l12.size) if (l12[i].green != l12[i - 1].green) flips12++
        val flipRatio = flips12 / (l12.size - 1).toFloat()

        fun wickShare(k: Candle): Float {
            val rg = k.high - k.low
            return if (rg <= 0f) 1f else (rg - abs(k.open - k.close)) / rg
        }
        val wick4 = closed.takeLast(4).map { wickShare(it) }.average().toFloat()
        val wick10 = closed.takeLast(10).map { wickShare(it) }.average().toFloat()

        val er = Ind.er(closed.map { it.close }, 14)
        val mean = ranges.average().toFloat()
        var v = 0f
        for (r in ranges) v += (r - mean) * (r - mean)
        val cv = if (mean <= 0f) 2f else sqrt(v / ranges.size) / mean

        val sSize = if (med < 4f) 0.5f else if (med > 220f) 0.6f else 1f
        val sSpike = (1f - spikes * 0.25f).coerceIn(0f, 1f)
        val sChop = (1f - (flipRatio - 0.5f) / 0.4f).coerceIn(0f, 1f)
        val sWick = (1f - (wick10 - 0.45f) / 0.3f).coerceIn(0f, 1f)
        val sTrend = (er / 0.35f).coerceIn(0.2f, 1f)
        val sCv = (1f - (cv - 0.5f) / 0.8f).coerceIn(0f, 1f)
        val score = (100f * (0.15f * sSize + 0.25f * sSpike + 0.20f * sChop +
            0.15f * sWick + 0.15f * sTrend + 0.10f * sCv)).toInt()

        if (recentSpike) return Quality(minOf(score, 30), true, "Spike candle - unsafe")
        if (fast) return Quality(minOf(score, 30), true, "Fast move - unsafe")
        if (flips8 >= 6) return Quality(minOf(score, 35), true, "Choppy market")
        if (wick4 > 0.7f) return Quality(minOf(score, 35), true, "Indecision (long wicks)")
        return Quality(score, false, "ok")
    }
}
