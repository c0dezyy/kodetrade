package com.patient.trader

import kotlin.math.abs

/** Context layer: describes market regime and candle conviction without creating a trade signal. */
object HumanIntel {
    enum class Regime { TRENDING, RANGING, TRANSITIONAL, UNSTABLE, INSUFFICIENT }

    data class CandleRead(
        val direction: Int,
        val bodyAtr: Float,
        val closeLocation: Float,
        val opposingWickShare: Float,
        val strong: Boolean,
        val rejection: Boolean
    )

    data class Report(
        val regime: Regime,
        val candle: CandleRead?,
        val potential: Float,
        val confidence: Int,
        val reasons: List<String>
    )

    fun candleRead(c: Candle, atr: Float): CandleRead {
        val range = (c.high - c.low).coerceAtLeast(0.0001f)
        val body = abs(c.close - c.open)
        val direction = when { c.close > c.open -> 1; c.close < c.open -> -1; else -> 0 }
        val closeLocation = ((c.close - c.low) / range).coerceIn(0f, 1f)
        val opposing = if (direction > 0) (c.high - maxOf(c.open, c.close)) / range
            else if (direction < 0) (minOf(c.open, c.close) - c.low) / range else 1f
        val strong = atr > 0f && body >= 0.65f * atr &&
            (if (direction > 0) closeLocation >= 0.72f else if (direction < 0) closeLocation <= 0.28f else false) &&
            opposing <= 0.22f
        val rejection = opposing >= 0.48f && body / range <= 0.48f
        return CandleRead(direction, if (atr > 0f) body / atr else 0f, closeLocation, opposing, strong, rejection)
    }

    fun assess(candles: List<Candle>): Report {
        val closed = candles.dropLast(1)
        if (closed.size < 16) return Report(Regime.INSUFFICIENT, null, 0f, 0, listOf("Need more closed candles"))
        val closes = closed.map { it.close }
        val er = Ind.er(closes, 14)
        val pot = Potential.look(candles)
        val atr = Ind.atr(closed, 14)
        val read = candleRead(candles.last(), atr)
        val recent = closed.takeLast(8)
        val flips = recent.zipWithNext().count { it.first.green != it.second.green }
        val ranges = recent.map { it.high - it.low }.sorted()
        val median = ranges[ranges.size / 2].coerceAtLeast(0.0001f)
        val spike = (candles.last().high - candles.last().low) > 2.8f * median && !Rhythm.liveConsistent(closed, candles.last(), median)
        val regime = when {
            spike -> Regime.UNSTABLE
            pot.strong || er >= 0.38f -> Regime.TRENDING
            flips >= 6 || er < 0.18f -> Regime.RANGING
            else -> Regime.TRANSITIONAL
        }
        val reasons = buildList {
            add("Regime: ${regime.name.lowercase()}")
            if (read.strong) add("Forming candle has strong body and close")
            if (read.rejection) add("Forming candle shows rejection")
            if (pot.strong) add("Directional potential detected")
            if (spike) add("Unusual live range: wait for stability")
        }
        val confidence = (100f * (0.45f * er.coerceIn(0f, 1f) + 0.35f * pot.score + 0.20f * if (read.strong) 1f else 0f)).toInt().coerceIn(0, 100)
        return Report(regime, read, pot.score, confidence, reasons)
    }
}
