package com.patient.trader

import android.content.Context
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Technical floor only (the maths cannot read a chart with 3 candles). Every indicator and strategy
 * below shrinks its look-back to what is on screen, so any zoom level works, zoomed in or out.
 */
const val MIN_CANDLES = 8

/** side: 1 = BUY, -1 = SELL, 0 = WAIT */
data class Decision(
    val side: Int,
    val reason: String,
    val quality: Int = 0,
    val score: Float = 0f,
    val names: List<String> = emptyList(),
    val ride: Boolean = false,     // trend-ride entry: may enter later in the candle
    val gut: Boolean = false       // decided on the live (forming) candle: may enter any time in the candle
)

/**
 * Strictness preset.
 * conflict = how much opposing weight (as a share of the winning weight) we tolerate.
 * htfStrict = refuse trades against the higher-timeframe trend unless the setup is very strong.
 */
class Params(
    val minScore: Float,
    val minVotes: Int,
    val minQuality: Int,
    val label: String,
    val conflict: Float,
    val htfStrict: Boolean,
    val rideMin: Float,
    val gutMin: Float = 0.7f,      // conviction needed for a pure live instinct entry
    val perCandle: Int = 2,        // max trades inside one candle
    // ---- forming-candle discipline (Forming.kt) and strong-candle entries, per mode
    val settleFrac: Float = 0.10f, // share of the candle timeframe to wait before deciding on the live candle
    val settleMinMs: Long = 2000L, // ... but at least this long
    val maxCross: Int = 2,         // times the live candle may cross its own open before it counts as flipping
    val calmMs: Long = 1800L,      // calm time after the last flip before a strong move is trusted
    val minMove: Float = 0.14f,    // ATR the live candle must already have moved WITH the trade
    val longMv: Float = 0.9f,      // ATR move that makes the forming candle a "long candle" entry
    val longCap: Float = 2.2f,     // ... and the size where it is too late to chase
    val retrace: Float = 0.25f,    // share of the move the long candle may give back and still count as strong
    val longCounterHtf: Boolean = false,  // long-candle entry allowed against the higher-timeframe trend
    // ---- early "follow" entry: previous candle confident + live candle already a proper-size body
    val followMv: Float = 0.32f,   // ATR body the live candle needs to be a proper (not super long) confident candle
    val followPrev: Float = 0.45f  // ATR body the previous closed candle needs to count as confident
)

/** kind: 1 = trend following, -1 = reversal / mean reversion */
class Vote(val side: Int, val w: Float, val name: String, val kind: Int)

class Ctx(
    val c: List<Candle>,
    val atr: Float,
    val closes: List<Float>,
    val e9: List<Float>,
    val e21: List<Float>,
    val rsi: List<Float>,
    val bb: Bands,
    val macd: Macd,
    val st: Stoch,
    val adx: FloatArray,
    val swingHigh: Float,
    val swingLow: Float,
    val sup: IntArray,
    val htf: Int
)

/** Remembers which strategies have been winning lately and nudges their weight. */
object Learner {
    private val w = HashMap<String, Float>()
    private val l = HashMap<String, Float>()

    @Synchronized
    fun record(names: List<String>, win: Boolean) {
        for (n in names) {
            w[n] = (w[n] ?: 0f) * 0.96f
            l[n] = (l[n] ?: 0f) * 0.96f
            if (win) w[n] = (w[n] ?: 0f) + 1f else l[n] = (l[n] ?: 0f) + 1f
        }
    }

    /** 1.0 with no history, about 1.3 for a strategy that keeps winning, about 0.7 for one that keeps losing. */
    @Synchronized
    fun mult(name: String): Float {
        val ww = w[name] ?: 0f
        val ll = l[name] ?: 0f
        return 0.5f + (ww + 3f) / (ww + ll + 6f)
    }

    @Synchronized
    fun reset() {
        w.clear()
        l.clear()
    }

    private const val PREFS = "patient_learner"

    /**
     * Keeps what the strategies learned between sessions. Results from earlier sessions are loaded at 70%
     * weight, so today's results count more than yesterday's, and yesterday's more than last month's.
     */
    @Synchronized
    fun save(ctx: Context) {
        val sb = StringBuilder()
        for (n in w.keys + l.keys.filter { it !in w.keys }) {
            sb.append(n).append('=').append(w[n] ?: 0f).append(',').append(l[n] ?: 0f).append(';')
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("memory", sb.toString()).apply()
    }

    @Synchronized
    fun load(ctx: Context) {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("memory", null) ?: return
        w.clear()
        l.clear()
        for (part in raw.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val nums = part.substring(eq + 1).split(',')
            if (nums.size < 2) continue
            val a = nums[0].toFloatOrNull() ?: continue
            val b = nums[1].toFloatOrNull() ?: continue
            w[part.substring(0, eq)] = a * 0.7f
            l[part.substring(0, eq)] = b * 0.7f
        }
    }
}

object Strategy {

    private fun body(k: Candle) = abs(k.close - k.open)

    private val all: List<(Ctx) -> Vote?> = listOf(
        { x -> pullback(x) },
        { x -> emaCross(x) },
        { x -> macdMomentum(x) },
        { x -> rsiReversal(x) },
        { x -> bollingerBounce(x) },
        { x -> bollingerBreakout(x) },
        { x -> stochCross(x) },
        { x -> engulfing(x) },
        { x -> pinBar(x) },
        { x -> srRejection(x) },
        { x -> donchianBreakout(x) },
        { x -> heikinAshi(x) },
        { x -> threeCandleMomentum(x) },
        { x -> supertrend(x) },
        { x -> liquiditySweep(x) },
        { x -> starPattern(x) },
        { x -> insideBreak(x) },
        { x -> rsiDivergence(x) },
        // candle patterns judged in context + market-structure strategies
        { x -> Patterns.reversal(x) },
        { x -> Patterns.continuation(x) },
        { x -> Structure.bos(x) },
        { x -> Structure.choch(x) },
        { x -> Structure.fvg(x) },
        { x -> Structure.orderBlock(x) },
        { x -> Structure.squeeze(x) }
    )

    private val patternNames = setOf(
        "Hammer", "Shooting star", "Tweezer", "Piercing", "Dark cloud", "Harami", "Exhaustion",
        "3 soldiers", "3 crows", "Rising 3", "Falling 3", "Bull flag", "Bear flag", "Marubozu"
    )
    private val structNames = setOf("BOS", "CHoCH", "FVG", "Order block", "Squeeze fire")

    /** Indicator votes, pattern votes and structure votes agreeing = independent confirmation. */
    private fun families(names: List<String>): Int {
        var f = 0
        if (names.any { it !in patternNames && it !in structNames }) f++
        if (names.any { it in patternNames }) f++
        if (names.any { it in structNames }) f++
        return f
    }

    // ------------------------------------------------------------ strategies

    /** Trend + finished pullback + room to run (the original strategy). */
    private fun pullback(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        val last = c[n - 1]
        val p2 = c[n - 2]
        val p3 = c[n - 3]
        val price = last.close
        val sk = minOf(5, n - 1)
        val slope = (x.e21[n - 1] - x.e21[n - 1 - sk]) / (sk * x.atr)
        val b = body(last)
        val r = x.rsi[n - 1]
        if (x.e9[n - 1] > x.e21[n - 1] && x.swingHigh - price > 0.8f * x.atr) {
            var s = 0
            if (slope > 0.06f) s++
            if (r in 42f..68f) s++
            if (last.green && (!p2.green || !p3.green) && b >= 0.3f * x.atr) s++
            if (price - x.e9[n - 1] < 1.2f * x.atr) s++
            if (s >= 3) return Vote(1, 1.6f + 0.25f * (s - 3), "Pullback", 1)
        }
        if (x.e9[n - 1] < x.e21[n - 1] && price - x.swingLow > 0.8f * x.atr) {
            var s = 0
            if (slope < -0.06f) s++
            if (r in 32f..58f) s++
            if (!last.green && (p2.green || p3.green) && b >= 0.3f * x.atr) s++
            if (x.e9[n - 1] - price < 1.2f * x.atr) s++
            if (s >= 3) return Vote(-1, 1.6f + 0.25f * (s - 3), "Pullback", 1)
        }
        return null
    }

    private fun emaCross(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        val last = c[n - 1]
        val d1 = x.e9[n - 1] - x.e21[n - 1]
        val d2 = x.e9[n - 2] - x.e21[n - 2]
        val d3 = x.e9[n - 3] - x.e21[n - 3]
        if (d1 > 0f && (d2 <= 0f || d3 <= 0f) && last.green) return Vote(1, 1.2f, "EMA cross", 1)
        if (d1 < 0f && (d2 >= 0f || d3 >= 0f) && !last.green) return Vote(-1, 1.2f, "EMA cross", 1)
        return null
    }

    private fun macdMomentum(x: Ctx): Vote? {
        val n = x.c.size
        val h = x.macd.hist
        val h1 = h[n - 1]
        val h2 = h[n - 2]
        val h3 = h[n - 3]
        val thr = 0.03f * x.atr
        if (h1 > thr && h2 <= 0f) return Vote(1, 1.0f, "MACD cross", 1)
        if (h1 < -thr && h2 >= 0f) return Vote(-1, 1.0f, "MACD cross", 1)
        if (h1 > h2 && h2 > h3 && h1 > thr && x.macd.line[n - 1] > 0f) return Vote(1, 0.8f, "MACD mom", 1)
        if (h1 < h2 && h2 < h3 && h1 < -thr && x.macd.line[n - 1] < 0f) return Vote(-1, 0.8f, "MACD mom", 1)
        return null
    }

    private fun rsiReversal(x: Ctx): Vote? {
        val n = x.c.size
        val last = x.c[n - 1]
        val r1 = x.rsi[n - 1]
        val lowBefore = min(x.rsi[n - 2], x.rsi[n - 3])
        val highBefore = max(x.rsi[n - 2], x.rsi[n - 3])
        if (lowBefore <= 30f && r1 > 30f && last.green) return Vote(1, 1.5f, "RSI rev", -1)
        if (highBefore >= 70f && r1 < 70f && !last.green) return Vote(-1, 1.5f, "RSI rev", -1)
        return null
    }

    private fun bollingerBounce(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        val last = c[n - 1]
        val p2 = c[n - 2]
        val b = body(last)
        if ((p2.low <= x.bb.lo[n - 2] || last.low <= x.bb.lo[n - 1]) &&
            last.green && last.close > x.bb.lo[n - 1] && b >= 0.25f * x.atr
        ) return Vote(1, 1.5f, "BB bounce", -1)
        if ((p2.high >= x.bb.up[n - 2] || last.high >= x.bb.up[n - 1]) &&
            !last.green && last.close < x.bb.up[n - 1] && b >= 0.25f * x.atr
        ) return Vote(-1, 1.5f, "BB bounce", -1)
        return null
    }

    /** Volatility squeeze followed by a close outside the band. */
    private fun bollingerBreakout(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        if (n < 25) return null
        val last = c[n - 1]
        var minW = Float.MAX_VALUE
        for (i in n - 21 until n - 1) minW = min(minW, x.bb.up[i] - x.bb.lo[i])
        val prevW = x.bb.up[n - 2] - x.bb.lo[n - 2]
        if (prevW > minW * 1.15f) return null
        if (last.green && last.close > x.bb.up[n - 1]) return Vote(1, 1.3f, "BB squeeze", 1)
        if (!last.green && last.close < x.bb.lo[n - 1]) return Vote(-1, 1.3f, "BB squeeze", 1)
        return null
    }

    private fun stochCross(x: Ctx): Vote? {
        val n = x.c.size
        val k = x.st.k
        val d = x.st.d
        if (k[n - 1] > d[n - 1] && k[n - 2] <= d[n - 2] && k[n - 2] < 30f) return Vote(1, 1.2f, "Stoch", -1)
        if (k[n - 1] < d[n - 1] && k[n - 2] >= d[n - 2] && k[n - 2] > 70f) return Vote(-1, 1.2f, "Stoch", -1)
        return null
    }

    private fun engulfing(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        val last = c[n - 1]
        val p = c[n - 2]
        val bl = body(last)
        val bp = body(p)
        if (bl < 0.5f * x.atr || bl < bp) return null
        val reds = (n - 4 until n - 1).count { !c[it].green }
        val greens = (n - 4 until n - 1).count { c[it].green }
        if (last.green && !p.green && last.close >= p.open && last.open <= p.close && reds >= 2)
            return Vote(1, 1.3f, "Engulfing", -1)
        if (!last.green && p.green && last.close <= p.open && last.open >= p.close && greens >= 2)
            return Vote(-1, 1.3f, "Engulfing", -1)
        return null
    }

    private fun pinBar(x: Ctx): Vote? {
        val last = x.c[x.c.size - 1]
        val rg = last.high - last.low
        if (rg < 0.8f * x.atr) return null
        val bd = body(last)
        val lower = min(last.open, last.close) - last.low
        val upper = last.high - max(last.open, last.close)
        if (lower >= 0.6f * rg && bd <= 0.3f * rg && last.low <= x.swingLow + 0.5f * x.atr)
            return Vote(1, 1.4f, "Pin bar", -1)
        if (upper >= 0.6f * rg && bd <= 0.3f * rg && last.high >= x.swingHigh - 0.5f * x.atr)
            return Vote(-1, 1.4f, "Pin bar", -1)
        return null
    }

    /** Rejection from a swing low / swing high that price has respected before. */
    private fun srRejection(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        val last = c[n - 1]
        val start = max(2, n - 40)
        var sup = 0
        var res = 0
        for (i in start..n - 3) {
            val k = c[i]
            if (k.low < c[i - 1].low && k.low < c[i - 2].low && k.low < c[i + 1].low && k.low < c[i + 2].low) {
                if (abs(last.low - k.low) <= 0.4f * x.atr) sup++
            }
            if (k.high > c[i - 1].high && k.high > c[i - 2].high && k.high > c[i + 1].high && k.high > c[i + 2].high) {
                if (abs(last.high - k.high) <= 0.4f * x.atr) res++
            }
        }
        val rg = last.high - last.low
        if (sup > 0 && last.green && body(last) >= 0.25f * x.atr && last.close > last.low + 0.5f * rg)
            return Vote(1, min(1.8f, 1.2f + 0.3f * (sup - 1)), "Support", -1)
        if (res > 0 && !last.green && body(last) >= 0.25f * x.atr && last.close < last.high - 0.5f * rg)
            return Vote(-1, min(1.8f, 1.2f + 0.3f * (res - 1)), "Resistance", -1)
        return null
    }

    private fun donchianBreakout(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        if (n < 6) return null
        val last = c[n - 1]
        val prev = c.subList(maxOf(0, n - 11), n - 1)
        val hh = prev.maxOf { it.high }
        val ll = prev.minOf { it.low }
        if (x.adx[n - 1] < 18f || body(last) < 0.7f * x.atr) return null
        if (last.green && last.close > hh) return Vote(1, 1.2f, "Breakout", 1)
        if (!last.green && last.close < ll) return Vote(-1, 1.2f, "Breakout", 1)
        return null
    }

    private fun heikinAshi(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        val s = maxOf(0, n - 12)
        if (n - s < 5) return null
        var hoPrev = (c[s].open + c[s].close) / 2f
        var hcPrev = (c[s].open + c[s].high + c[s].low + c[s].close) / 4f
        val ho = ArrayList<Float>()
        val hc = ArrayList<Float>()
        val hh = ArrayList<Float>()
        val hl = ArrayList<Float>()
        for (i in s + 1 until n) {
            val k = c[i]
            val close = (k.open + k.high + k.low + k.close) / 4f
            val open = (hoPrev + hcPrev) / 2f
            ho.add(open)
            hc.add(close)
            hh.add(max(k.high, max(open, close)))
            hl.add(min(k.low, min(open, close)))
            hoPrev = open
            hcPrev = close
        }
        val m = ho.size
        val r = x.rsi[n - 1]
        var bull = true
        var bear = true
        for (i in m - 3 until m) {
            if (hc[i] <= ho[i]) bull = false
            if (hc[i] >= ho[i]) bear = false
        }
        val noLower = (m - 2 until m).all { ho[it] - hl[it] <= 0.12f * x.atr }
        val noUpper = (m - 2 until m).all { hh[it] - ho[it] <= 0.12f * x.atr }
        if (bull && noLower && r in 40f..72f) return Vote(1, 1.0f, "Heikin-Ashi", 1)
        if (bear && noUpper && r in 28f..60f) return Vote(-1, 1.0f, "Heikin-Ashi", 1)
        return null
    }

    private fun threeCandleMomentum(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        val a = c[n - 3]
        val b = c[n - 2]
        val d = c[n - 1]
        val minB = minOf(body(a), body(b), body(d))
        if (minB < 0.4f * x.atr || body(d) > 2.2f * x.atr) return null
        if (a.green && b.green && d.green && b.close > a.close && d.close > b.close && x.rsi[n - 1] < 74f)
            return Vote(1, 0.9f, "3-candle", 1)
        if (!a.green && !b.green && !d.green && b.close < a.close && d.close < b.close && x.rsi[n - 1] > 26f)
            return Vote(-1, 0.9f, "3-candle", 1)
        return null
    }


    // ------------------------------------------------------------ advanced strategies

    /** Direction series of an ATR-band Supertrend (period 10, x2.5): 1 up, -1 down, 0 not ready. */
    fun supertrendDir(c: List<Candle>, p: Int = 10, m: Float = 2.5f): IntArray {
        val n = c.size
        val out = IntArray(n)
        if (n <= p + 1) return out
        val tr = FloatArray(n)
        for (i in 1 until n) {
            tr[i] = maxOf(
                c[i].high - c[i].low,
                abs(c[i].high - c[i - 1].close),
                abs(c[i].low - c[i - 1].close)
            )
        }
        var fu = 0f
        var fl = 0f
        var dir = 1
        for (i in p until n) {
            var sum = 0f
            for (j in i - p + 1..i) sum += tr[j]
            val a = sum / p
            val hl2 = (c[i].high + c[i].low) / 2f
            val ub = hl2 + m * a
            val lb = hl2 - m * a
            if (i == p) {
                fu = ub
                fl = lb
                dir = if (c[i].close > hl2) 1 else -1
            } else {
                fu = if (ub < fu || c[i - 1].close > fu) ub else fu
                fl = if (lb > fl || c[i - 1].close < fl) lb else fl
                if (dir == 1 && c[i].close < fl) dir = -1
                else if (dir == -1 && c[i].close > fu) dir = 1
            }
            out[i] = dir
        }
        return out
    }

    /** Trend of the chart seen through 4x bigger candles: 1 up, -1 down, 0 unclear. */
    fun htfTrend(closes: List<Float>): Int {
        val n = closes.size
        val pts = ArrayList<Float>()
        // 4x candles on a full chart, smaller steps when fewer candles are visible (zoomed in)
        val step = ((n - 1) / 5).coerceIn(1, 4)
        var i = n - 1
        while (i >= 0) {
            pts.add(closes[i])
            i -= step
        }
        pts.reverse()
        if (pts.size < 6) return 0
        val e = Ind.ema(pts, 5)
        val m = pts.size
        val up = pts[m - 1] > e[m - 1] && e[m - 1] > e[m - 3]
        val dn = pts[m - 1] < e[m - 1] && e[m - 1] < e[m - 3]
        return if (up) 1 else if (dn) -1 else 0
    }

    /** Fresh Supertrend flip that the candle colour confirms. */
    private fun supertrend(x: Ctx): Vote? {
        val n = x.c.size
        val last = x.c[n - 1]
        val d = x.sup
        if (d[n - 1] == 0 || d[n - 3] == 0) return null
        if (d[n - 1] == 1 && (d[n - 2] == -1 || d[n - 3] == -1) && last.green) return Vote(1, 1.3f, "Supertrend", 1)
        if (d[n - 1] == -1 && (d[n - 2] == 1 || d[n - 3] == 1) && !last.green) return Vote(-1, 1.3f, "Supertrend", 1)
        return null
    }

    /** Stop-hunt: price spikes past a recent extreme, then closes back inside with a long wick. */
    private fun liquiditySweep(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        val last = c[n - 1]
        val prev = c.subList(maxOf(0, n - 12), n - 1)
        val hh = prev.maxOf { it.high }
        val ll = prev.minOf { it.low }
        val rg = last.high - last.low
        if (rg < 0.7f * x.atr) return null
        val lower = min(last.open, last.close) - last.low
        val upper = last.high - max(last.open, last.close)
        if (last.low < ll && last.close > ll && lower >= 0.5f * rg && last.green)
            return Vote(1, 1.6f, "Sweep", -1)
        if (last.high > hh && last.close < hh && upper >= 0.5f * rg && !last.green)
            return Vote(-1, 1.6f, "Sweep", -1)
        return null
    }

    /** Morning star / evening star three-candle reversals. */
    private fun starPattern(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        val a = c[n - 3]
        val m = c[n - 2]
        val d = c[n - 1]
        if (body(m) > 0.3f * x.atr) return null
        val mid = (a.open + a.close) / 2f
        if (!a.green && body(a) >= 0.6f * x.atr && d.green && body(d) >= 0.5f * x.atr && d.close > mid)
            return Vote(1, 1.4f, "Star", -1)
        if (a.green && body(a) >= 0.6f * x.atr && !d.green && body(d) >= 0.5f * x.atr && d.close < mid)
            return Vote(-1, 1.4f, "Star", -1)
        return null
    }

    /** Inside bar (pause) followed by a decisive close beyond the mother bar. */
    private fun insideBreak(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        val mother = c[n - 3]
        val inside = c[n - 2]
        val last = c[n - 1]
        if (inside.high > mother.high || inside.low < mother.low) return null
        if (x.adx[n - 1] < 15f || body(last) < 0.4f * x.atr) return null
        if (last.green && last.close > mother.high) return Vote(1, 1.0f, "Inside-bar", 1)
        if (!last.green && last.close < mother.low) return Vote(-1, 1.0f, "Inside-bar", 1)
        return null
    }

    /** Price makes a new extreme but RSI does not: momentum is fading. */
    private fun rsiDivergence(x: Ctx): Vote? {
        val c = x.c
        val n = c.size
        val last = c[n - 1]
        val lows = ArrayList<Int>()
        val highs = ArrayList<Int>()
        for (i in max(2, n - 24)..n - 3) {
            val k = c[i]
            if (k.low < c[i - 1].low && k.low < c[i - 2].low && k.low < c[i + 1].low && k.low < c[i + 2].low) lows.add(i)
            if (k.high > c[i - 1].high && k.high > c[i - 2].high && k.high > c[i + 1].high && k.high > c[i + 2].high) highs.add(i)
        }
        if (lows.size >= 2) {
            val a = lows[lows.size - 2]
            val b = lows[lows.size - 1]
            if (c[b].low < c[a].low && x.rsi[b] > x.rsi[a] + 3f && last.green && x.rsi[n - 1] < 55f)
                return Vote(1, 1.5f, "RSI div", -1)
        }
        if (highs.size >= 2) {
            val a = highs[highs.size - 2]
            val b = highs[highs.size - 1]
            if (c[b].high > c[a].high && x.rsi[b] < x.rsi[a] - 3f && !last.green && x.rsi[n - 1] > 45f)
                return Vote(-1, 1.5f, "RSI div", -1)
        }
        return null
    }

    // ------------------------------------------------------------ decision

    private fun classic(candles: List<Candle>, p: Params, bump: Float): Decision {
        if (candles.size < MIN_CANDLES) return Decision(0, "Learning chart (${candles.size}/$MIN_CANDLES candles)")

        val q = MarketQuality.assess(candles)
        if (q.block) return Decision(0, q.reason, q.score)
        if (q.score < p.minQuality) return Decision(0, "Market quality low (${q.score})", q.score)

        val c = candles.dropLast(1)   // last one is still forming
        val n = c.size
        val atr = Ind.atr(c, 14)
        if (atr < 1f) return Decision(0, "Candles too flat", q.score)

        val closes = c.map { it.close }
        val recent = c.takeLast(20)
        val htf = htfTrend(closes)
        val x = Ctx(
            c, atr, closes,
            Ind.ema(closes, 9), Ind.ema(closes, 21), Ind.rsi(closes, 14),
            Ind.bollinger(closes, 20, 2f), Ind.macd(closes), Ind.stoch(c, 14), Ind.adx(c, 14),
            recent.maxOf { it.high }, recent.minOf { it.low },
            supertrendDir(c), htf
        )

        val adxNow = x.adx[n - 1]
        val er = Ind.er(closes, 14)
        val regime = if (adxNow >= 22f && er >= 0.28f) 1 else if (adxNow < 17f || er < 0.18f) -1 else 0
        val regimeTag = if (regime == 1) "TREND" else if (regime == -1) "RANGE" else "MIX"
        val htfTag = if (htf > 0) "HTF up" else if (htf < 0) "HTF down" else "HTF flat"

        var buy = 0f
        var sell = 0f
        val bNames = ArrayList<String>()
        val sNames = ArrayList<String>()
        for (f in all) {
            val v = (try {
                f(x)
            } catch (e: IndexOutOfBoundsException) {
                null
            }) ?: continue
            var m = if (v.kind == 1) {
                if (regime == 1) 1.25f else if (regime == -1) 0.55f else 1f
            } else {
                if (regime == 1) 0.6f else if (regime == -1) 1.25f else 1f
            }
            if (htf != 0) m *= if (v.side == htf) 1.15f else 0.8f
            m *= Learner.mult(v.name)
            val w = v.w * m
            if (v.side > 0) {
                buy += w
                bNames.add(v.name)
            } else {
                sell += w
                sNames.add(v.name)
            }
        }

        val side = if (buy > sell) 1 else if (sell > buy) -1 else 0
        if (side == 0) return Decision(0, "No clean setup ($regimeTag, $htfTag, Q${q.score})", q.score)

        val names = if (side > 0) bNames else sNames
        val fam = families(names)
        val conf = if (fam >= 3) 1.12f else if (fam == 2) 1.04f else 1f
        if (side > 0) buy *= conf else sell *= conf
        val win = max(buy, sell)
        val lose = min(buy, sell)
        val need = p.minScore + bump
        if (lose > p.conflict * win) return Decision(0, "Signals conflict ($regimeTag, Q${q.score})", q.score)
        if (win < need || names.size < p.minVotes) {
            return Decision(0, "Weak setup ${"%.1f".format(win)}/${"%.1f".format(need)} ${names.joinToString("+")} (Q${q.score})", q.score)
        }
        val r = x.rsi[n - 1]
        if (side > 0 && r > 80f) return Decision(0, "BUY blocked: RSI ${r.toInt()} exhausted", q.score)
        if (side < 0 && r < 20f) return Decision(0, "SELL blocked: RSI ${r.toInt()} exhausted", q.score)
        if (adxNow >= 32f) {
            val dir = if (x.e9[n - 1] > x.e21[n - 1]) 1 else -1
            if (side != dir) return Decision(0, "Counter-trend in strong trend", q.score)
        }
        // do not chase a candle that already ran very far
        val lastClosed = c[n - 1]
        if (body(lastClosed) > 2.2f * atr && (lastClosed.green == (side > 0))) {
            return Decision(0, "Not chasing a big candle", q.score)
        }
        if (p.htfStrict && htf != 0 && side != htf && win < need + 1.0f) {
            return Decision(0, "Against $htfTag - need a stronger setup", q.score)
        }

        val tag = if (side > 0) "BUY" else "SELL"
        return Decision(
            side,
            "$tag ${"%.1f".format(win)} ${names.joinToString("+")} | $regimeTag $htfTag Q${q.score}",
            q.score, win, names.toList()
        )
    }

    // ------------------------------------------------------------ trend ride

    private fun wickShare(k: Candle): Float {
        val rg = k.high - k.low
        return if (rg <= 0f) 1f else (rg - body(k)) / rg
    }

    /**
     * Sneaks into a developing long trend. It only fires when everything lines up:
     * EMA stack + slope, higher-timeframe agreement, efficiency ratio, ADX rising, a run of
     * real candles in the trend direction, higher-lows / lower-highs structure, clean wicks,
     * building momentum, price not stretched from the EMA, RSI not exhausted, and the
     * candle that is forming right now moving with the trend (not reversing against it).
     */
    private fun trendRide(candles: List<Candle>, p: Params, bump: Float): Decision? {
        if (candles.size < MIN_CANDLES) return null
        val c = candles.dropLast(1)
        val forming = candles.last()
        val n = c.size
        if (n < 7) return null
        val atr = Ind.atr(c, 14)
        if (atr < 1f) return null
        val closes = c.map { it.close }
        val e9 = Ind.ema(closes, 9)
        val e21 = Ind.ema(closes, 21)
        val adx = Ind.adx(c, 14)
        val rsi = Ind.rsi(closes, 14)
        val er = Ind.er(closes, 10)

        val dir = if (e9[n - 1] > e21[n - 1] && e21[n - 1] > e21[n - 5]) 1
        else if (e9[n - 1] < e21[n - 1] && e21[n - 1] < e21[n - 5]) -1 else 0
        if (dir == 0) return null
        if (htfTrend(closes) != dir) return null
        if (er < 0.35f || adx[n - 1] < 20f) return null

        val r = rsi[n - 1]
        if (dir > 0 && (r > 76f || r < 45f)) return null
        if (dir < 0 && (r < 24f || r > 55f)) return null
        val dist = (closes[n - 1] - e21[n - 1]) * dir / atr
        if (dist > 2.4f || dist < 0.1f) return null

        // the forming candle must agree with the trend and not be a spike
        val fMove = (forming.close - forming.open) * dir
        if (fMove < -0.35f * atr) return null
        if (forming.high - forming.low > 2.2f * atr) return null

        val sEr = ((er - 0.3f) / 0.4f).coerceIn(0f, 1f)
        val sAdx = ((adx[n - 1] - 18f) / 17f).coerceIn(0f, 1f) * (if (adx[n - 1] >= adx[n - 3]) 1f else 0.6f)
        val withDir = c.takeLast(6).count { (it.green == (dir > 0)) && body(it) >= 0.3f * atr }
        val sSeq = ((withDir - 2) / 3f).coerceIn(0f, 1f)
        val struct = if (dir > 0) (c[n - 1].low >= c[n - 3].low && c[n - 2].low >= c[n - 4].low)
        else (c[n - 1].high <= c[n - 3].high && c[n - 2].high <= c[n - 4].high)
        val sStruct = if (struct) 1f else 0.3f
        val wick = c.takeLast(4).map { wickShare(it) }.average().toFloat()
        val sClean = (1f - (wick - 0.25f) / 0.35f).coerceIn(0f, 1f)
        val b3 = c.takeLast(3).map { body(it) }.average().toFloat()
        val b3p = c.subList(n - 6, n - 3).map { body(it) }.average().toFloat()
        val sMom = ((b3 / (b3p + 0.001f) - 0.6f) / 0.6f).coerceIn(0f, 1f)
        val sForm = if (fMove >= 0.05f * atr) 1f else 0.6f

        val score = 0.22f * sEr + 0.18f * sAdx + 0.16f * sSeq + 0.12f * sStruct +
            0.12f * sClean + 0.10f * sMom + 0.10f * sForm
        val need = p.rideMin + bump * 0.1f
        if (score < need) return null

        val tag = if (dir > 0) "BUY" else "SELL"
        return Decision(
            dir,
            "$tag RIDE ${"%.2f".format(score)}/${"%.2f".format(need)} ER${"%.2f".format(er)} ADX${adx[n - 1].toInt()}",
            0, score, listOf("Trend ride"), true
        )
    }

    fun decide(candles: List<Candle>, p: Params, bump: Float = 0f): Decision {
        val cl = classic(candles, p, bump)
        if (candles.size < MIN_CANDLES) return cl
        val q = MarketQuality.assess(candles)
        if (q.block || q.score < p.minQuality) return cl      // bad candles: never ride
        val ride = trendRide(candles, p, bump) ?: return cl
        if (cl.side != 0 && cl.side != ride.side) {
            return Decision(0, "Trend vs reversal conflict (Q${q.score})", q.score)
        }
        val names = (ride.names + cl.names).distinct()
        return Decision(ride.side, ride.reason, q.score, ride.score, names, true)
    }
}
