package com.patient.trader

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class Bands(val mid: FloatArray, val up: FloatArray, val lo: FloatArray)
class Macd(val line: List<Float>, val signal: List<Float>, val hist: List<Float>)
class Stoch(val k: FloatArray, val d: FloatArray)

/** Plain indicator maths. Candle values are "price-like" (bigger = higher on screen). */
object Ind {

    fun ema(v: List<Float>, p: Int): List<Float> {
        if (v.isEmpty()) return emptyList()
        val k = 2f / (p + 1)
        val out = ArrayList<Float>(v.size)
        var e = v[0]
        for (x in v) {
            e = x * k + e * (1 - k)
            out.add(e)
        }
        return out
    }

    private fun rsiVal(ag: Float, al: Float): Float {
        if (al == 0f) return if (ag == 0f) 50f else 100f
        return 100f - 100f / (1f + ag / al)
    }

    fun rsi(v: List<Float>, p0: Int = 14): List<Float> {
        val out = ArrayList<Float>(v.size)
        val p = minOf(p0, v.size - 2)      // shorter period when few candles are visible
        if (p < 3) {
            for (i in v.indices) out.add(50f)
            return out
        }
        if (v.size <= p) {
            for (i in v.indices) out.add(50f)
            return out
        }
        var ag = 0f
        var al = 0f
        for (i in 1..p) {
            val d = v[i] - v[i - 1]
            if (d >= 0) ag += d else al -= d
        }
        ag /= p
        al /= p
        for (i in 0 until p) out.add(50f)
        out.add(rsiVal(ag, al))
        for (i in p + 1 until v.size) {
            val d = v[i] - v[i - 1]
            ag = (ag * (p - 1) + (if (d > 0) d else 0f)) / p
            al = (al * (p - 1) + (if (d < 0) -d else 0f)) / p
            out.add(rsiVal(ag, al))
        }
        return out
    }

    fun bollinger(v: List<Float>, p: Int = 20, k: Float = 2f): Bands {
        val n = v.size
        val mid = FloatArray(n)
        val up = FloatArray(n)
        val lo = FloatArray(n)
        for (i in 0 until n) {
            val s = max(0, i - p + 1)
            var sum = 0f
            for (j in s..i) sum += v[j]
            val m = sum / (i - s + 1)
            var sq = 0f
            for (j in s..i) sq += (v[j] - m) * (v[j] - m)
            val sd = sqrt(sq / (i - s + 1))
            mid[i] = m
            up[i] = m + k * sd
            lo[i] = m - k * sd
        }
        return Bands(mid, up, lo)
    }

    fun macd(v: List<Float>): Macd {
        val e12 = ema(v, 12)
        val e26 = ema(v, 26)
        val line = v.indices.map { e12[it] - e26[it] }
        val sig = ema(line, 9)
        val hist = v.indices.map { line[it] - sig[it] }
        return Macd(line, sig, hist)
    }

    fun stoch(c: List<Candle>, p: Int = 14): Stoch {
        val n = c.size
        val raw = FloatArray(n)
        for (i in 0 until n) {
            val s = max(0, i - p + 1)
            var hh = -Float.MAX_VALUE
            var ll = Float.MAX_VALUE
            for (j in s..i) {
                hh = max(hh, c[j].high)
                ll = min(ll, c[j].low)
            }
            raw[i] = if (hh - ll <= 0f) 50f else (c[i].close - ll) / (hh - ll) * 100f
        }
        val k = FloatArray(n)
        for (i in 0 until n) {
            val s = max(0, i - 2)
            var sum = 0f
            for (j in s..i) sum += raw[j]
            k[i] = sum / (i - s + 1)
        }
        val d = FloatArray(n)
        for (i in 0 until n) {
            val s = max(0, i - 2)
            var sum = 0f
            for (j in s..i) sum += k[j]
            d[i] = sum / (i - s + 1)
        }
        return Stoch(k, d)
    }

    fun atr(c: List<Candle>, p: Int = 14): Float {
        val n = c.size
        val s = max(1, n - p)
        var sum = 0f
        var k = 0
        for (i in s until n) {
            val tr = maxOf(
                c[i].high - c[i].low,
                abs(c[i].high - c[i - 1].close),
                abs(c[i].low - c[i - 1].close)
            )
            sum += tr
            k++
        }
        return if (k == 0) 0f else sum / k
    }

    /** Wilder ADX series. Needs at least 2*p+2 candles, otherwise all zeros. */
    fun adx(c: List<Candle>, p0: Int = 14): FloatArray {
        val n = c.size
        val out = FloatArray(n)
        // shorter period when fewer candles are visible (zoomed-in chart) so ADX still works
        val p = minOf(p0, (n - 2) / 2)
        if (p < 5) return out
        val tr = FloatArray(n)
        val pdm = FloatArray(n)
        val mdm = FloatArray(n)
        for (i in 1 until n) {
            val up = c[i].high - c[i - 1].high
            val dn = c[i - 1].low - c[i].low
            pdm[i] = if (up > dn && up > 0f) up else 0f
            mdm[i] = if (dn > up && dn > 0f) dn else 0f
            tr[i] = maxOf(
                c[i].high - c[i].low,
                abs(c[i].high - c[i - 1].close),
                abs(c[i].low - c[i - 1].close)
            )
        }
        var sTr = 0f
        var sP = 0f
        var sM = 0f
        for (i in 1..p) {
            sTr += tr[i]
            sP += pdm[i]
            sM += mdm[i]
        }
        val dx = FloatArray(n)
        dx[p] = dxOf(sTr, sP, sM)
        for (i in p + 1 until n) {
            sTr = sTr - sTr / p + tr[i]
            sP = sP - sP / p + pdm[i]
            sM = sM - sM / p + mdm[i]
            dx[i] = dxOf(sTr, sP, sM)
        }
        var a = 0f
        for (i in p until 2 * p) a += dx[i]
        a /= p
        out[2 * p - 1] = a
        for (i in 2 * p until n) {
            a = (a * (p - 1) + dx[i]) / p
            out[i] = a
        }
        return out
    }

    private fun dxOf(sTr: Float, sP: Float, sM: Float): Float {
        if (sTr <= 0f) return 0f
        val pi = 100f * sP / sTr
        val mi = 100f * sM / sTr
        val s = pi + mi
        return if (s <= 0f) 0f else 100f * abs(pi - mi) / s
    }

    /** Kaufman efficiency ratio: 1 = straight line, 0 = pure noise. */
    fun er(v: List<Float>, p0: Int): Float {
        val n = v.size
        val p = minOf(p0, n - 1)
        if (p < 3) return 0f
        var path = 0f
        for (i in n - p until n) path += abs(v[i] - v[i - 1])
        if (path <= 0f) return 0f
        return abs(v[n - 1] - v[n - 1 - p]) / path
    }
}
