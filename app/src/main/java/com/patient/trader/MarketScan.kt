package com.patient.trader

import kotlin.math.abs

/**
 * What a market looks like right now: how many tiny ("short") candles it prints and how fast it moves.
 * reason != null means the market is not worth trading (many short candles / too slow).
 */
class Scan(
    val shortShare: Float,   // share of the last closed candles that are short (0..1)
    val activity: Float,     // typical candle range as a share of the whole visible chart range
    val speed: Float,        // live price speed over ~3 s, in ATRs (-1 = not enough live data yet)
    val reason: String?
)

object MarketScan {

    fun look(candles: List<Candle>, now: Long): Scan {
        val c = candles.dropLast(1)
        if (c.size < 10) return Scan(0f, 0f, -1f, null)
        val last = c.takeLast(12)
        val atr = Ind.atr(c, 14)
        val span = (candles.maxOf { it.high } - candles.minOf { it.low }).coerceAtLeast(1f)

        var shorts = 0
        for (k in last) {
            val body = abs(k.close - k.open)
            if (body < maxOf(2f, 0.3f * atr)) shorts++
        }
        val share = shorts / last.size.toFloat()

        val rs = last.map { it.high - it.low }.sorted()
        val activity = rs[rs.size / 2] / span

        val v = Sneak.speed(now, 3000L)
        val speed = if (v == null || atr < 1f) -1f else v / atr

        val reason = when {
            share >= 0.6f -> "many short candles ($shorts/${last.size})"
            activity < 0.035f -> "candles tiny for the chart (market too slow)"
            speed in 0f..0.04f && share >= 0.45f -> "market barely moving"
            else -> null
        }
        return Scan(share, activity, speed, reason)
    }
}
