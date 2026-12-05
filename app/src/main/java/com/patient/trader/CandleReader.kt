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

    private fun cls(b: ByteArray, i: Int, loose: Boolean = false): Int {
        val r = b[i].toInt() and 0xFF
        val g = b[i + 1].toInt() and 0xFF
        val bl = b[i + 2].toInt() and 0xFF
        if (loose) {
            // dim / anti-aliased candles (thin wicks, small zoom): accept weaker colours
            if (g > 85 && g > r + 25 && g > bl + 12) return 1
            if (r > 105 && r > g + 38 && r > bl + 28) return -1
            return 0
        }
        if (g > 110 && g > r + 40 && g > bl + 25) return 1
        if (r > 130 && r > g + 60 && r > bl + 50) return -1
        return 0
    }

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
        val strict = readPass(b, stride, left, top, right, bottom, masks, false)
        if (strict.size >= 20) return strict
        // too few candles found: look again with weaker colour limits and keep the better read
        val loose = readPass(b, stride, left, top, right, bottom, masks, true)
        return if (loose.size > strict.size) loose else strict
    }

    private fun readPass(
        b: ByteArray, stride: Int,
        left: Int, top: Int, right: Int, bottom: Int,
        masks: List<Rect>, loose: Boolean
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
                val t = cls(b, base + x * 4, loose)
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
                            if (cls(b, y * stride + x * 4, loose) == t && !masked(masks, x, y)) c++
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
        val mw = medI(raw.map { it.w })
        val kept = raw.filter { it.w >= mw * 0.4f && it.w <= mw * 2.2f }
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
