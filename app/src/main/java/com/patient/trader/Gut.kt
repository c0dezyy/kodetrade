package com.patient.trader

import kotlin.math.abs
import kotlin.math.max

/**
 * "Human gut" layer, always on. A trader does not wait for a candle to close: he watches the
 * candle that is forming right now, feels whether it is being pushed or rejected, and acts, but
 * he also has rules he never breaks. This object does the same:
 *
 *  1. LIVE CONFIRM - a closed-candle setup is checked against the forming candle and fires at once
 *                    if the live candle agrees (not reversing, not rejecting, not already run far).
 *  PAST CANDLES - before any entry the gut reads the closed candles (streak, trend, wicks, exhaustion)
 *                    to judge if the forming candle will CONTINUE or FLIP, and blocks trades that do not fit.
 *  2. INSTINCT     - with no classic setup it still acts on what the forming candle shows:
 *                    a live breakout with the trend, a fast push (momentum plunge / surge), or a
 *                    stop-hunt rejection at an extreme.
 *
 * Safety: market-quality gate, trend / higher-timeframe alignment, exhaustion checks, a conviction
 * score that must beat the mode threshold (raised after losses and for longer trade times), and the
 * price velocity of the last seconds must agree with the trade.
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
        while (hist.size > 60) hist.removeAt(0)
    }

    @Synchronized
    fun reset() {
        hist.clear()
        histSlot = -1L
        Sneak.reset()
        Forming.reset()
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

    /** Why the live candle does NOT support this side, or null if it does. */
    private fun liveBadOf(f: Candle, atr: Float, side: Int, vel: Float?): String? {
        val rg = f.high - f.low
        val upper = f.high - max(f.open, f.close)
        val lower = minOf(f.open, f.close) - f.low
        val mv = (f.close - f.open) * side / atr
        if (mv < -0.15f) return "live candle moving against"
        if (mv > 1.7f) return "already ran, not chasing"
        if (vel != null && vel * side / atr < -0.2f) return "price turning against"
        val against = if (side > 0) upper else lower
        if (rg > 0.6f * atr && against > 0.5f * rg) return "live candle rejecting"
        return null
    }

    /**
     * What the PAST candles say about the candle forming now.
     * prev = colour of the last real closed candle (1 up, -1 down, 0 = indecision, nothing to lean on).
     * dir  = expected colour of the forming candle: prev (CONTINUE), -prev (FLIP) or 0 (UNSURE).
     * cont / flip = the two scores (0..1) behind that call.
     */
    private class Outlook(val prev: Int, val dir: Int, val cont: Float, val flip: Float, val tag: String)

    private fun outlookOf(c: List<Candle>, atr: Float): Outlook {
        val n = c.size
        if (n < 4) return Outlook(0, 0, 0f, 0f, "past unclear")
        fun body(k: Candle) = abs(k.close - k.open)
        // last closed candle that is a real candle, not a doji
        val li = if (body(c[n - 1]) >= 0.12f * atr) n - 1 else if (body(c[n - 2]) >= 0.12f * atr) n - 2 else -1
        if (li < 0) return Outlook(0, 0, 0f, 0f, "past indecision")
        val last = c[li]
        val d = if (last.green) 1 else -1

        val closes = c.map { it.close }
        val e9 = Ind.ema(closes, 9)
        val e21 = Ind.ema(closes, 21)
        val rsi = Ind.rsi(closes, 14)[n - 1]
        val adx = Ind.adx(c, 14)[n - 1]
        val er = Ind.er(closes, 14)
        val htf = Strategy.htfTrend(closes)
        val trendDir = if (e9[n - 1] > e21[n - 1]) 1 else -1

        var streak = 0
        var i = li
        while (i >= 0 && c[i].green == last.green && body(c[i]) >= 0.08f * atr) {
            streak++
            i--
        }
        val rg = last.high - last.low
        val bd = body(last)
        val closePos = if (rg <= 0f) 0.5f else (if (d > 0) last.close - last.low else last.high - last.close) / rg
        val counterWick = if (rg <= 0f) 0f else (if (d > 0) last.high - last.close else last.close - last.low) / rg
        val stretch = (c[n - 1].close - e21[n - 1]) * d / atr
        val shrinking = streak >= 3 && li >= 1 && bd < 0.6f * body(c[li - 1])

        // ---- reasons the move CONTINUES ----
        val streakOk = when (streak) {
            1 -> 0.5f
            2, 3 -> 1f
            4 -> 0.4f
            else -> 0.1f
        }
        val cont = 0.25f * (if (trendDir == d) 1f else 0f) +
            0.15f * (if (htf == d) 1f else if (htf == 0) 0.5f else 0f) +
            0.15f * clamp01((er - 0.2f) / 0.4f) +
            0.15f * clamp01((closePos - 0.5f) / 0.35f) +
            0.10f * streakOk +
            0.10f * clamp01(1f - counterWick / 0.4f) +
            0.10f * clamp01((adx - 15f) / 15f)

        // ---- reasons the move is TIRED and flips ----
        var flip = 0f
        if (streak >= 4) flip += 0.25f
        if (streak >= 5) flip += 0.15f
        if (bd > 2.0f * atr) flip += 0.20f
        if ((d > 0 && rsi > 70f) || (d < 0 && rsi < 30f)) flip += 0.20f
        if (stretch > 2.2f) flip += 0.20f
        if (rg > 0.6f * atr && counterWick > 0.45f) flip += 0.20f
        if (shrinking) flip += 0.10f
        if (htf == -d) flip += 0.10f
        flip = clamp01(flip)

        return when {
            cont >= 0.62f && flip <= 0.25f ->
                Outlook(d, d, cont, flip, "past: CONTINUE ${"%.2f".format(cont)} streak$streak")
            flip >= 0.5f && cont <= 0.5f ->
                Outlook(d, -d, cont, flip, "past: FLIP ${"%.2f".format(flip)} streak$streak")
            else -> Outlook(d, 0, cont, flip, "past: unsure c${"%.2f".format(cont)}/f${"%.2f".format(flip)}")
        }
    }

    /**
     * Super-safe rule: the trade must fit what the past candles say.
     *  - trading WITH the last candle needs the past to say CONTINUE (or at least no flip pressure)
     *  - trading AGAINST it needs the past to say FLIP and the live candle must already be flipping
     * Returns why not, or null when it fits.
     */
    private fun outlookBlock(o: Outlook, f: Candle, atr: Float, side: Int, vel: Float?): String? {
        if (o.prev == 0) return "past candles undecided"
        if (side == o.prev) {
            if (o.dir == -side) return "past says it flips, not continuing"
            if (o.dir == 0 && o.flip >= 0.35f) return "past unsure, flip risk"
            return null
        }
        if (o.dir != side) return "past says it still continues, not reversing"
        val mv = (f.close - f.open) * side / atr
        if (mv < 0.2f) return "flip not confirmed by live candle yet"
        if (vel == null || vel * side / atr < 0.05f) return "flip not confirmed by price speed"
        return null
    }

    /** Checks an outside signal (copy trading) against the live chart with the same safety rules. */
    fun confirm(candles: List<Candle>, side: Int, reason: String, names: List<String>, p: Params, now: Long): Decision {
        if (candles.size < MIN_CANDLES) return Decision(0, "Copy: learning chart")
        val q = MarketQuality.assess(candles)
        if (q.block || q.score < p.minQuality) return Decision(0, "Copy skipped: ${q.reason}", q.score)
        val c = candles.dropLast(1)
        val atr = Ind.atr(c, 14)
        if (atr < 1f) return Decision(0, "Copy skipped: candles flat", q.score)
        val cv = velocity(now, 2000L)
        val bad = liveBadOf(candles.last(), atr, side, cv)
        if (bad != null) return Decision(0, "Copy waiting: $bad", q.score)
        val ob = outlookBlock(outlookOf(c, atr), candles.last(), atr, side, cv)
        if (ob != null) return Decision(0, "Copy waiting: $ob", q.score)
        val fq = Forming.check(candles, atr, now, side, p)
        if (fq != null) return Decision(0, "Copy waiting: $fq", q.score)
        val htf = Strategy.htfTrend(c.map { it.close })
        if (p.htfStrict && htf == -side) return Decision(0, "Copy skipped: against higher trend", q.score)
        return Decision(side, reason, q.score, 1f, names, false, true)
    }

    fun feel(
        candles: List<Candle>,
        base: Decision,
        p: Params,
        bump: Float,
        now: Long,
        lossStreak: Int,
        tsec: Int
    ): Decision {
        if (candles.size < MIN_CANDLES) return base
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
        val vel = velocity(now, 2000L)

        fun liveBad(side: Int): String? = liveBadOf(f, atr, side, vel)

        // ---- 1. live confirmation of a classic / ride setup ----
        val ol = outlookOf(c, atr)
        val sp = Speed.read(candles, now)
        if (base.side != 0) {
            val bad = liveBad(base.side)
            if (bad != null) return Decision(0, "WAIT live: $bad", q.score)
            val ob = outlookBlock(ol, f, atr, base.side, vel)
            if (ob != null) return Decision(0, "WAIT $ob", q.score)
            val sg = Speed.gate(sp, base.side)
            if (sg != null) return Decision(0, "WAIT $sg", q.score)
            val fq = Forming.check(candles, atr, now, base.side, p)
            if (fq != null) return Decision(0, "WAIT $fq", q.score)
            return base.copy(reason = base.reason + " | live ok | " + ol.tag + " | " + sp.tag(), gut = true)
        }

        // ---- 2. instinct (no classic setup) ----
        val br = base.reason
        if (br.contains("blocked") || br.contains("Counter-trend") || br.contains("Against")) return base
        // classic signals disagreeing (usually a reversal vote against a running trend) no longer silences the
        // live read completely: only the continuation "Gut follow" entry may still act, and it must be extra sure
        val conflictOnly = br.contains("conflict")

        // trade time decides how picky the gut is: long trades need more proof, very short ones need momentum
        val need = p.gutMin + 0.1f * bump + 0.04f * lossStreak + (if (tsec >= 60) 0.05f else 0f)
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

        fun offer(side: Int, conv: Float, name: String) {
            if (conflictOnly && name != "Gut follow") return
            if (conv < need + (if (conflictOnly) 0.05f else 0f)) return
            if (bestSide != 0 && bestSide != side) conflict = true
            if (conv > bestConv) {
                bestSide = side
                bestConv = conv
                bestName = name
            }
        }

        for (side in intArrayOf(1, -1)) {
            if (side > 0 && rsi > 78f) continue
            if (side < 0 && rsi < 22f) continue
            if (liveBad(side) != null) continue
            if (outlookBlock(ol, f, atr, side, vel) != null) continue
            if (Speed.gate(sp, side) != null) continue
            if (Forming.check(candles, atr, now, side, p) != null) continue
            val oBonus = (if (ol.dir == side) 0.08f * (if (ol.dir == ol.prev) ol.cont else ol.flip) else -0.04f) +
                Speed.bonus(sp, side)
            if (tsec >= 60 && htf != side) continue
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
                offer(side, conv + oBonus, "Gut break")
            }

            // fast push: strong one-way move right now (e.g. price dropping fast), still with room to run
            val room = if (side > 0) hh10 - f.close else f.close - ll10
            if (tsec < 60 && mv in 0.6f..1.5f && bodyShare >= 0.7f && vs >= 0.15f &&
                adx >= 22f && er >= 0.3f && trendDir == side && htf != -side && room >= 0.8f * atr
            ) {
                val conv = 0.25f * clamp01((mv - 0.5f) / 0.8f) +
                    0.20f * clamp01((adx - 20f) / 15f) +
                    0.20f * clamp01((bodyShare - 0.6f) / 0.3f) +
                    0.15f * htfAgree +
                    0.20f * clamp01(vs / 0.4f) - 0.03f
                offer(side, conv + oBonus, "Gut push")
            }

            // strong forming candle: a LONG candle being made right now (not only at the open).
            // Every limit comes from the mode: how big it must be, how much it may give back, whether it may go
            // against the higher timeframe, and where it is too late to chase.
            run {
                val agWick = if (rg <= 0f) 1f else (if (side > 0) upper else lower) / rg
                val peak = if (side > 0) f.high - f.open else f.open - f.low
                val cur = fMove * side
                val retr = if (peak > 0f) ((peak - cur) / peak).coerceAtLeast(0f) else 1f
                val roomL = if (side > 0) hh10 - f.close else f.close - ll10
                val trendOk = if (p.htfStrict) (trendDir == side && htf != -side) else (htf != -side || p.longCounterHtf)
                val exhausted = side == ol.prev && ol.flip >= 0.6f
                val spOk = sp.live && sp.dir == side && (sp.state == "SURGE" || sp.state == "STEADY")
                if (mv >= p.longMv && mv <= p.longCap && bodyShare >= 0.72f && agWick <= 0.2f &&
                    retr <= p.retrace && trendOk && !exhausted && spOk && (roomL <= 0f || roomL >= 0.4f * atr) &&
                    Forming.flips() <= p.maxCross
                ) {
                    val sizeScore = clamp01((mv - 0.8f * p.longMv) / 0.6f)
                    val chase = clamp01((mv - 1.6f) / 0.8f)
                    val conv = 0.25f * sizeScore +
                        0.20f * clamp01((bodyShare - 0.65f) / 0.3f) +
                        0.20f * clamp01(1f - retr / maxOf(p.retrace, 0.05f)) +
                        0.15f * htfAgree +
                        0.20f * clamp01(abs(sp.a1200) / 0.35f) - 0.08f * chase
                    offer(side, conv + oBonus, "Gut long")
                }
            }

            // early follow: the previous candle was confident one way and the candle forming now is already a
            // PROPER-size body the same way. No need to wait for it to become super long, and no need to wait for
            // the next candle: decide as soon as the body, its shape, the speed and the pace all say it is solid.
            run {
                val last = c[n - 1]
                val pb = abs(last.close - last.open) / atr
                val prevSame = last.green == (side > 0)
                val agWick = if (rg <= 0f) 1f else (if (side > 0) upper else lower) / rg
                val peak = if (side > 0) f.high - f.open else f.open - f.low
                val cur = fMove * side
                val retr = if (peak > 0f) ((peak - cur) / peak).coerceAtLeast(0f) else 1f
                val roomF = if (side > 0) hh10 - f.close else f.close - ll10
                val trendOk = if (p.htfStrict) (trendDir == side && htf != -side) else (htf != -side || p.longCounterHtf)
                // past says CONTINUE (not tired, not flipping) and the last candle itself was a real, confident body
                val pastOk = ol.prev == side && ol.dir == side && ol.flip <= 0.25f && prevSame && pb >= p.followPrev
                // the speed must not be turning / stalling against the push
                val spFollow = !sp.live || (sp.state != "TURN" && !(sp.state == "DEAD") &&
                    !(sp.state == "STALL" && sp.dir != side))
                // on pace to become a proper long candle (a slow candle late in its life is not confident)
                val onPace = if (CandleClock.synced) {
                    val el = (CandleClock.into(now).toFloat() / (CandleClock.tfSec * 1000f)).coerceIn(0.12f, 1f)
                    mv / el >= 0.8f * p.longMv
                } else true
                if (pastOk && mv >= p.followMv && mv < p.longMv && bodyShare >= 0.68f && agWick <= 0.25f &&
                    retr <= p.retrace && trendOk && spFollow && onPace &&
                    (roomF <= 0f || roomF >= 0.25f * atr) && Forming.flips() <= p.maxCross
                ) {
                    val sizeScore = clamp01((mv - 0.6f * p.followMv) / (0.8f * p.followMv))
                    val conv = 0.25f * sizeScore +
                        0.20f * clamp01((bodyShare - 0.6f) / 0.3f) +
                        0.20f * clamp01((ol.cont - 0.5f) / 0.4f) +
                        0.15f * htfAgree +
                        0.20f * clamp01(sp.a1200 * side / 0.25f) +
                        0.10f * clamp01(1f - retr / maxOf(p.retrace, 0.05f)) - 0.10f
                    offer(side, conv + oBonus, "Gut follow")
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
                offer(side, conv + oBonus, "Gut sweep")
            }
        }

        if (bestSide == 0 || conflict) return base
        val tag = if (bestSide > 0) "BUY" else "SELL"
        return Decision(
            bestSide,
            "$tag ${bestName.uppercase()} ${"%.2f".format(bestConv)}/${"%.2f".format(need)} ADX${adx.toInt()} Q${q.score} | ${ol.tag}",
            q.score, bestConv, listOf(bestName), false, true
        )
    }
}
