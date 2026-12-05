package com.patient.trader

import android.graphics.Rect

/** y grows upward here (price-like): value = -pixelY. */
data class Candle(
    val x: Int,
    val w: Int,
    val green: Boolean,
    val high: Float,
    val low: Float,
    val open: Float,
    val close: Float
)

object CandleReader {

    /** Palette learned from the chart itself (average green / red candle colour). */
    private val calG = IntArray(3)
    private val calR = IntArray(3)
    @Volatile private var calOk = false
    @Volatile private var calAt = 0L

    /** 0..1 how trustworthy the last read was (enough candles, even spacing, sane heights). */
    @Volatile var confidence = 0f

    /** mode 0 = strict colours, 1 = loose colours, 2 = colours learned from this chart. */
    private fun cls(b: ByteArray, i: Int, mode: Int = 0): Int {
        val r = b[i].toInt() and 0xFF
        val g = b[i + 1].toInt() and 0xFF
        val bl = b[i + 2].toInt() and 0xFF
        if (mode == 2) {
            if (!calOk) return 0
            val dg = sq(r - calG[0]) + sq(g - calG[1]) + sq(bl - calG[2])
            val dr = sq(r - calR[0]) + sq(g - calR[1]) + sq(bl - calR[2])
            if (dg < 4200 && dg < dr) return 1
            if (dr < 4200 && dr < dg) return -1
            return 0
        }
        if (mode == 1) {
            // dim / anti-aliased candles (thin wicks, small zoom): accept weaker colours
            if (g > 85 && g > r + 25 && g > bl + 12) return 1
            if (r > 105 && r > g + 38 && r > bl + 28) return -1
            return 0
        }
        if (g > 110 && g > r + 40 && g > bl + 25) return 1
        if (r > 130 && r > g + 60 && r > bl + 50) return -1
        return 0
    }

    private fun sq(v: Int) = v * v

    /** Samples the chart and learns the exact green / red this app uses for its candles. */
    private fun calibrate(
        b: ByteArray, stride: Int, left: Int, top: Int, right: Int, bottom: Int, masks: List<Rect>
    ) {
        var gn = 0
        var gr = 0L
        var gg = 0L
        var gb = 0L
        var rn = 0
        var rr = 0L
        var rg = 0L
        var rb = 0L
        var y = top
        while (y < bottom) {
            val base = y * stride
            var x = left
            while (x < right) {
                val i = base + x * 4
                val r = b[i].toInt() and 0xFF
                val g = b[i + 1].toInt() and 0xFF
                val bl = b[i + 2].toInt() and 0xFF
                val mx = maxOf(r, g, bl)
                val mn = minOf(r, g, bl)
                if (mx - mn >= 70 && mx >= 110 && !masked(masks, x, y)) {
                    if (g >= r && g >= bl && g - maxOf(r, bl) >= 40) {
                        gn++; gr += r; gg += g; gb += bl
                    } else if (r >= g && r >= bl && r - maxOf(g, bl) >= 50) {
                        rn++; rr += r; rg += g; rb += bl
                    }
                }
                x += 2
            }
            y += 2
        }
        if (gn >= 40 && rn >= 40) {
            calG[0] = (gr / gn).toInt(); calG[1] = (gg / gn).toInt(); calG[2] = (gb / gn).toInt()
            calR[0] = (rr / rn).toInt(); calR[1] = (rg / rn).toInt(); calR[2] = (rb / rn).toInt()
            calOk = true
        }
        calAt = System.currentTimeMillis()
    }

    /** Even candle spacing and plausible sizes: 1 = textbook chart, 0 = probably noise. */
    private fun regularity(c: List<Candle>): Float {
        if (c.size < 6) return 0f
        val d = (1 until c.size).map { (c[it].x - c[it - 1].x).toFloat() }
        val m = d.average().toFloat()
        if (m <= 0f) return 0f
        var v = 0f
        for (x in d) v += (x - m) * (x - m)
        val cv = Math.sqrt((v / d.size).toDouble()).toFloat() / m
        return (1f - cv / 0.5f).coerceIn(0f, 1f)
    }

    private fun passScore(c: List<Candle>): Float = c.size * (0.5f + 0.5f * regularity(c))

    private fun masked(m: List<Rect>, x: Int, y: Int): Boolean {
        for (r in m) if (r.contains(x, y)) return true
        return false
    }

    private fun medI(v: List<Int>): Int {
        val s = v.sorted()
        return s[s.size / 2]
    }

    fun read(
        b: ByteArray, stride: Int,
        left: Int, top: Int, right: Int, bottom: Int,
        masks: List<Rect>
    ): List<Candle> {
        val strict = readPass(b, stride, left, top, right, bottom, masks, 0)
        var best = strict
        // clean read: keep it (the common case, cheap)
        if (strict.size >= 28 && regularity(strict) >= 0.6f) {
            confidence = conf(strict, top, bottom)
            return strict
        }
        // too few / uneven candles: look again with weaker colour limits
        val loose = readPass(b, stride, left, top, right, bottom, masks, 1)
        if (passScore(loose) > passScore(best)) best = loose
        // still weak: learn this chart's own candle colours and read once more
        if (best.size < 24 || regularity(best) < 0.5f) {
            val now = System.currentTimeMillis()
            if (!calOk || now - calAt > 4000L) calibrate(b, stride, left, top, right, bottom, masks)
            if (calOk) {
                val cal = readPass(b, stride, left, top, right, bottom, masks, 2)
                if (passScore(cal) > passScore(best)) best = cal
            }
        }
        confidence = conf(best, top, bottom)
        return best
    }

    private fun conf(c: List<Candle>, top: Int, bottom: Int): Float {
        if (c.isEmpty()) return 0f
        val cnt = (c.size / 30f).coerceIn(0f, 1f)
        val tall = c.count { (it.high - it.low) > (bottom - top) * 0.8f }
        val sane = if (tall > 0) 0.5f else 1f
        return (0.5f * cnt + 0.5f * regularity(c)) * sane
    }

    private fun readPass(
        b: ByteArray, stride: Int,
        left: Int, top: Int, right: Int, bottom: Int,
        masks: List<Rect>, mode: Int
    ): List<Candle> {
        val n = right - left
        if (n < 20 || bottom - top < 20) return emptyList()
        val g = IntArray(n)
        val r = IntArray(n)
        val mn = IntArray(n) { Int.MAX_VALUE }
        val mx = IntArray(n) { -1 }

        for (y in top until bottom) {
            val base = y * stride
            for (k in 0 until n) {
                val x = left + k
                val t = cls(b, base + x * 4, mode)
                if (t == 0 || masked(masks, x, y)) continue
                if (t == 1) g[k]++ else r[k]++
                if (y < mn[k]) mn[k] = y
                if (y > mx[k]) mx[k] = y
            }
        }

        val ty = IntArray(n) { k ->
            val tot = g[k] + r[k]
            if (tot < 2) 0 else if (g[k] >= r[k]) 1 else -1
        }

        // collect same-colour runs of columns
        val runs = ArrayList<IntArray>()          // [start, end, type]
        run {
            var q = 0
            while (q < n) {
                val t = ty[q]
                if (t == 0) {
                    q++
                    continue
                }
                var e = q
                while (e + 1 < n && ty[e + 1] == t) e++
                runs.add(intArrayOf(q, e, t))
                q = e + 1
            }
        }
        // candles that touch (zoomed in, no gap) come out as one wide run: cut it into single candles
        val single = if (runs.size >= 3)
            medI(runs.map { it[1] - it[0] + 1 }.filter { it <= n * 0.06 }.ifEmpty { listOf(1) })
        else 1
        val cut = ArrayList<IntArray>()
        for (r0 in runs) {
            val w0 = r0[1] - r0[0] + 1
            val parts = Math.round(w0 / single.toFloat())
            if (single >= 3 && parts >= 2 && parts <= 8 && w0 <= single * parts * 1.25f) {
                for (pi in 0 until parts) {
                    val s0 = r0[0] + (w0 * pi) / parts
                    val e0 = r0[0] + (w0 * (pi + 1)) / parts - 1
                    if (e0 >= s0) cut.add(intArrayOf(s0, e0, r0[2]))
                }
            } else cut.add(r0)
        }

        val raw = ArrayList<Candle>()
        for (run0 in cut) {
            val k = run0[0]
            val e = run0[1]
            val t = run0[2]
            val width = e - k + 1
            var lo = Int.MAX_VALUE
            var hi = -1
            for (j in k..e) {
                if (mn[j] < lo) lo = mn[j]
                if (mx[j] > hi) hi = mx[j]
            }
            if (width <= n * 0.06 && hi - lo >= 2) {
                var bt = -1
                var bb = -1
                if (width <= 2) {
                    bt = lo
                    bb = hi
                } else {
                    val thr = maxOf(2, (width * 0.6f).toInt())
                    for (y in lo..hi) {
                        var c = 0
                        for (j in k..e) {
                            val x = left + j
                            if (cls(b, y * stride + x * 4, mode) == t && !masked(masks, x, y)) c++
                        }
                        if (c >= thr) {
                            if (bt < 0) bt = y
                            bb = y
                        }
                    }
                    if (bt < 0) {
                        bt = (lo + hi) / 2
                        bb = bt
                    }
                }
                val green = t == 1
                val high = -lo.toFloat()
                val low = -hi.toFloat()
                val topV = -bt.toFloat()
                val botV = -bb.toFloat()
                raw.add(
                    Candle(
                        left + (k + e) / 2, width, green, high, low,
                        if (green) botV else topV,
                        if (green) topV else botV
                    )
                )
            }
        }

        if (raw.size < 5) return raw
        val areaH = (bottom - top).toFloat()
        val raw2 = raw.filter { (it.high - it.low) < areaH * 0.92f }      // crosshair / full-height lines are not candles
        if (raw2.size < 5) return raw2
        val mw = medI(raw2.map { it.w })
        val kept = raw2.filter { it.w >= mw * 0.4f && it.w <= mw * 2.2f }
        if (kept.size < 5) return kept
        val pitch = medI((1 until kept.size).map { kept[it].x - kept[it - 1].x })

        var bestStart = 0
        var bestLen = 1
        var s = 0
        for (i in 1..kept.size) {
            if (i == kept.size || kept[i].x - kept[i - 1].x > pitch * 2.2f) {
                if (i - s > bestLen) {
                    bestLen = i - s
                    bestStart = s
                }
                s = i
            }
        }
        return kept.subList(bestStart, bestStart + bestLen).toList()
    }

    /** Typical distance in pixels between neighbouring candles. */
    fun pitch(c: List<Candle>): Float {
        if (c.size < 3) return 0f
        val d = (1 until c.size).map { c[it].x - c[it - 1].x }.sorted()
        return d[d.size / 2].toFloat()
    }
}
