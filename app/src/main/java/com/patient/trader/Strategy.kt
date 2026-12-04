package com.patient.trader

import kotlin.math.abs

/** side: 1 = BUY, -1 = SELL, 0 = WAIT */
data class Decision(val side: Int, val reason: String)

object Strategy {

    private fun ema(v: List<Float>, p: Int): List<Float> {
        val k = 2f / (p + 1)
        val out = ArrayList<Float>(v.size)
        var e = v[0]
        for (x in v) {
            e = x * k + e * (1 - k)
            out.add(e)
        }
        return out
    }

    private fun rsi(v: List<Float>, p: Int = 14): Float {
        if (v.size <= p) return 50f
        var gain = 0f
        var loss = 0f
        for (i in 1..p) {
            val d = v[i] - v[i - 1]
            if (d >= 0) gain += d else loss -= d
        }
        var ag = gain / p
        var al = loss / p
        for (i in p + 1 until v.size) {
            val d = v[i] - v[i - 1]
            val gg = if (d > 0) d else 0f
            val ll = if (d < 0) -d else 0f
            ag = (ag * (p - 1) + gg) / p
            al = (al * (p - 1) + ll) / p
        }
        if (al == 0f) return 100f
        return 100f - 100f / (1f + ag / al)
    }

    private fun median(v: List<Float>): Float {
        val s = v.sorted()
        return s[s.size / 2]
    }

    fun decide(c: List<Candle>): Decision {
        if (c.size < 26) return Decision(0, "Learning chart (${c.size}/26 candles)")

        val closed = c.dropLast(1)          // last one is still forming
        val forming = c.last()
        val recent = closed.takeLast(20)
        val ranges = recent.map { it.high - it.low }
        val med = median(ranges)
        if (med < 3f) return Decision(0, "Candles too small or flat to read")
        val atr = ranges.takeLast(14).average().toFloat()

        // ---- safety filters: stay out when the chart is unstable ----
        if (closed.takeLast(3).any { it.high - it.low > 2.5f * med }) {
            return Decision(0, "Spike candle - unsafe")
        }
        if (forming.high - forming.low > 2.2f * med) {
            return Decision(0, "Fast move - unsafe")
        }
        val last8 = closed.takeLast(8)
        var flips = 0
        for (i in 1 until last8.size) if (last8[i].green != last8[i - 1].green) flips++
        if (flips >= 6) return Decision(0, "Choppy market")

        val wick = closed.takeLast(4).map {
            val rg = it.high - it.low
            if (rg <= 0f) 1f else (rg - abs(it.open - it.close)) / rg
        }.average()
        if (wick > 0.7) return Decision(0, "Indecision (long wicks)")

        // ---- indicators ----
        val n = closed.size
        val closes = closed.map { it.close }
        val e9 = ema(closes, 9)
        val e21 = ema(closes, 21)
        val slope = (e21[n - 1] - e21[n - 6]) / (5f * atr)
        val r = rsi(closes)
        val price = closes.last()
        val lastC = closed[n - 1]
        val prev2 = closed[n - 2]
        val prev3 = closed[n - 3]
        val body = abs(lastC.close - lastC.open)
        val swingHigh = recent.maxOf { it.high }
        val swingLow = recent.minOf { it.low }

        // ---- BUY: uptrend, pullback finished, room to run ----
        if (e9[n - 1] > e21[n - 1] && swingHigh - price > 0.8f * atr) {
            var s = 0
            if (slope > 0.06f) s++
            if (r in 42f..68f) s++
            if (lastC.green && (!prev2.green || !prev3.green) && body >= 0.3f * atr) s++
            if (price - e9[n - 1] < 1.2f * atr) s++
            if (s >= 3) return Decision(1, "BUY setup $s/4, RSI ${r.toInt()}")
        }

        // ---- SELL: downtrend, bounce finished, room to fall ----
        if (e9[n - 1] < e21[n - 1] && price - swingLow > 0.8f * atr) {
            var s = 0
            if (slope < -0.06f) s++
            if (r in 32f..58f) s++
            if (!lastC.green && (prev2.green || prev3.green) && body >= 0.3f * atr) s++
            if (e9[n - 1] - price < 1.2f * atr) s++
            if (s >= 3) return Decision(-1, "SELL setup $s/4, RSI ${r.toInt()}")
        }

        return Decision(0, "No clean setup (RSI ${r.toInt()})")
    }
}
