package com.patient.trader

import kotlin.math.abs
import kotlin.math.max

/**
 * "Human gut" layer. A trader does not wait for a candle to close: he watches the candle that
 * is forming right now, feels whether it is being pushed or rejected, and acts, but he also has
 * rules he never breaks. This object does the same:
 *
 *  1. LIVE CONFIRM  - a normal closed-candle setup is no longer parked until the next candle.
 *                     It is checked against the forming candle and fires immediately if the live
 *                     candle agrees (not reversing, not rejecting, not already run too far).
 *  2. INSTINCT      - with no classic setup it can still act on what the forming candle shows:
 *                     a strong breakout in the trend direction, or a stop-hunt rejection at an
 *                     extreme (price pokes past a level and snaps back).
 *
 * Safety is built in: market-quality gate, trend/HTF alignment, exhaustion checks, a real
 * conviction score that must beat the mode threshold (raised after losses), and the price
 * velocity of the last seconds must agree with the trade.
 */
object Gut {
    private val hist = ArrayList<Pair<Long, Float>>()
    private var histSlot = -1L

    /** Call every tick with the forming candle's last price. */
    @Synchronized
    fun observe(slot: Long, ts: Long, price: Float) {
        if (slot != histSlot) {
            hist.clear()
            histSlot = slot
        }
        hist.add(Pair(ts, price))
        while (hist.size > 40) hist.removeAt(0)
    }

    @Synchronized
    fun reset() {
        hist.clear()
        histSlot = -1L
    }

    /** Price change over about the last windowMs, or null when there is not enough live data yet. */
    @Synchronized
    private fun velocity(ts: Long, windowMs: Long): Float? {
        if (hist.size < 3) return null
        val old = hist.firstOrNull { ts - it.first <= windowMs } ?: return null
        val last = hist.last()
        if (last.first - old.first < windowMs / 2) return null
        return last.second - old.second
    }

    private fun clamp01(v: Float) = v.coerceIn(0f, 1f)

    fun feel(
        candles: List<Candle>,
        base: Decision,
        p: Params,
        bump: Float,
        now: Long,
        instinctOk: Boolean
    ): Decision {
        if (candles.size < 30) return base
        val q = MarketQuality.assess(candles)
        if (q.block || q.score < p.minQuality) return base

        val c = candles.dropLast(1)
        val f = candles.last()
        val n = c.size
        val atr = Ind.atr(c, 14)
        if (atr < 1f) return base

        val closes = c.map { it.close }
        val e9 = Ind.ema(closes, 9)
        val e21 = Ind.ema(closes, 21)
        val rsi = Ind.rsi(closes, 14)[n - 1]
        val adx = Ind.adx(c, 14)[n - 1]
        val er = Ind.er(closes, 14)
        val htf = Strategy.htfTrend(closes)
        val trendDir = if (e9[n - 1] > e21[n - 1]) 1 else -1

        val rg = f.high - f.low
        val fMove = f.close - f.open
        val upper = f.high - max(f.open, f.close)
        val lower = minOf(f.open, f.close) - f.low
        val vel = velocity(now, 3000L)

        /** Returns why the live candle does NOT support this side, or null if it does. */
        fun liveBad(side: Int): String? {
            val mv = fMove * side / atr
            if (mv < -0.15f) return "live candle moving against"
            if (mv > 1.7f) return "already ran, not chasing"
            if (vel != null && vel * side / atr < -0.2f) return "price turning against"
            val against = if (side > 0) upper else lower
            if (rg > 0.6f * atr && against > 0.5f * rg) return "live candle rejecting"
            return null
        }

        // ---- 1. live confirmation of a classic / ride setup ----
        if (base.side != 0) {
            val bad = liveBad(base.side)
            if (bad != null) return Decision(0, "WAIT live: $bad", q.score)
            return base.copy(reason = base.reason + " | live ok", gut = true)
        }

        // ---- 2. instinct (no classic setup) ----
        if (!instinctOk) return base
        val br = base.reason
        if (br.contains("conflict") || br.contains("blocked") || br.contains("Counter-trend") || br.contains("Against")) return base

        val need = p.gutMin + 0.1f * bump
        val prev10 = c.takeLast(10)
        val hh10 = prev10.maxOf { it.high }
        val ll10 = prev10.minOf { it.low }
        val prev12 = c.takeLast(12)
        val hh12 = prev12.maxOf { it.high }
        val ll12 = prev12.minOf { it.low }
        val v = vel ?: return base
        val bodyShare = if (rg <= 0f) 0f else abs(fMove) / rg

        var bestSide = 0
        var bestConv = 0f
        var bestName = ""
        var conflict = false

        for (side in intArrayOf(1, -1)) {
            if (side > 0 && rsi > 78f) continue
            if (side < 0 && rsi < 22f) continue
            if (liveBad(side) != null) continue
            val vs = v * side / atr
            if (vs < 0.05f) continue
            val mv = fMove * side / atr
            val htfAgree = if (htf == side) 1f else if (htf == 0) 0.6f else 0f

            // live breakout with the trend
            val brk = if (side > 0) f.close - hh10 else ll10 - f.close
            if (mv in 0.8f..1.7f && brk >= 0.05f * atr && bodyShare >= 0.6f &&
                adx >= 20f && er >= 0.3f && trendDir == side && htf != -side
            ) {
                val conv = 0.25f * clamp01((mv - 0.6f) / 0.8f) +
                    0.20f * clamp01((adx - 18f) / 17f) +
                    0.20f * clamp01((bodyShare - 0.5f) / 0.4f) +
                    0.20f * htfAgree +
                    0.15f * clamp01(vs / 0.3f)
                if (conv > bestConv) {
                    if (bestSide != 0 && bestSide != side && conv >= need && bestConv >= need) conflict = true
                    bestSide = side; bestConv = conv; bestName = "Gut break"
                }
            }

            // live stop-hunt rejection (poke past a level, snap back)
            val wick = if (rg <= 0f) 0f else (if (side > 0) lower else upper) / rg
            val pierce = if (side > 0) ll12 - f.low else f.high - hh12
            val back = if (side > 0) f.close - ll12 else hh12 - f.close
            if (pierce > 0f && back >= 0.15f * atr && wick >= 0.5f && rg >= 0.7f * atr &&
                htf != -side && (adx < 32f || trendDir == side)
            ) {
                val rsiHelp = if ((side > 0 && rsi < 45f) || (side < 0 && rsi > 55f)) 1f else 0.4f
                val conv = 0.35f * clamp01((wick - 0.45f) / 0.3f) +
                    0.20f * clamp01(pierce / (0.5f * atr)) +
                    0.20f * (if (htf == side) 1f else 0.6f) +
                    0.15f * clamp01(vs / 0.3f) +
                    0.10f * rsiHelp
                if (conv > bestConv) {
                    if (bestSide != 0 && bestSide != side && conv >= need && bestConv >= need) conflict = true
                    bestSide = side; bestConv = conv; bestName = "Gut sweep"
                }
            }
        }

        if (bestSide == 0 || conflict || bestConv < need) return base
        val tag = if (bestSide > 0) "BUY" else "SELL"
        return Decision(
            bestSide,
            "$tag ${bestName.uppercase()} ${"%.2f".format(bestConv)}/${"%.2f".format(need)} ADX${adx.toInt()} Q${q.score}",
            q.score, bestConv, listOf(bestName), false, true
        )
    }
}
