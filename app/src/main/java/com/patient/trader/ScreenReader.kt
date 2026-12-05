package com.patient.trader

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ln

class Frame(val bytes: ByteArray, val w: Int, val h: Int, val stride: Int, val ts: Long)

class Line(val text: String, val box: Rect)

class Asset(val name: String, val payout: Int, val cx: Int, val cy: Int)

/** price = a * pixelY + b */
class PriceAxis(private val a: Double, private val b: Double) {
    fun price(y: Double): Double = a * y + b
}

/** Everything we understand about the screen from OCR. Unknown numbers are -1 / 0 / null. */
class ScreenInfo {
    var pair: String? = null
    var pairBox: Rect? = null
    var payout = 0
    var balance = -1.0
    var serverSec = -1          // seconds of day from the on-screen server clock
    var countdown = -1          // seconds left on the candle countdown label
    var labelTf = 0             // timeframe from a label such as S15 / M1
    var tradeSec = 0            // trade time shown in the order panel
    var axisLeft = -1           // left edge of the price axis
    var axis: PriceAxis? = null
    var axisTimes: List<Pair<Int, Int>> = emptyList()   // (x, minute of day)
    var assets: List<Asset> = emptyList()
    var textCount = 0
    var tradeBox: Rect? = null  // where the trade-time value sits in the order panel
    var countdownBox: Rect? = null
    var chips: Map<Int, Rect> = emptyMap()   // time-picker preset buttons: seconds -> box (S15 -> 15, M1 -> 60 ...)
    var pickerOpen = false      // the trade-time picker is covering the chart
    var clockText = ""          // server clock as read, e.g. 17:30:11
}

object ScreenReader {

    private val STD = intArrayOf(5, 10, 15, 30, 60, 120, 180, 300, 600, 900, 1800, 3600)

    private val reClock = Regex("""(\d{1,2}):(\d{2}):(\d{2})""")
    private val reMs = Regex("""(\d{1,2}):(\d{2})""")
    private val rePair = Regex("""([A-Z]{3})\s*/\s*([A-Z]{3})""")
    private val rePct = Regex("""(\d{2,3})\s*%""")
    private val reTf = Regex("""([SMH])(\d{1,2})""")
    private val reBal = Regex("""\d{1,3}(,\d{3})*\.\d{2}""")
    private val reTwo = Regex("[0-9]{2}")
    private val rePrice = Regex("""\d{1,5}\.\d{2,5}""")

    private class Ocr(val lines: List<Line>, val tokens: List<Line>)

    private val rec by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private fun norm(s: String): String =
        s.replace('O', '0').replace('o', '0').replace('I', '1').replace('l', '1').replace(" ", "")

    fun pairName(text: String): String? {
        val up = text.uppercase()
        val m = rePair.find(up) ?: return null
        var s = m.groupValues[1] + "/" + m.groupValues[2]
        if (up.contains("OTC")) s += " OTC"
        return s
    }

    private fun toBitmap(f: Frame): Bitmap {
        val need = f.stride * f.h
        val arr = if (f.bytes.size >= need) f.bytes else f.bytes.copyOf(need)
        val full = Bitmap.createBitmap(f.stride / 4, f.h, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(ByteBuffer.wrap(arr))
        if (f.stride / 4 == f.w) return full
        val cropped = Bitmap.createBitmap(full, 0, 0, f.w, f.h)
        full.recycle()
        return cropped
    }

    private fun ocr(f: Frame): Ocr? {
        var bmp: Bitmap? = null
        return try {
            bmp = toBitmap(f)
            val res = Tasks.await(rec.process(InputImage.fromBitmap(bmp, 0)), 5, TimeUnit.SECONDS)
            val lines = ArrayList<Line>()
            val toks = ArrayList<Line>()
            for (b in res.textBlocks) {
                for (l in b.lines) {
                    val bb = l.boundingBox ?: continue
                    lines.add(Line(l.text.trim(), bb))
                    for (e in l.elements) {
                        val eb = e.boundingBox ?: continue
                        toks.add(Line(e.text.trim(), eb))
                    }
                }
            }
            Ocr(lines, toks)
        } catch (t: Throwable) {
            null
        } finally {
            bmp?.recycle()
        }
    }

    /** Reads the whole screen. Text that sits under our own overlay (masks) is ignored. */
    fun read(f: Frame, masks: List<Rect>): ScreenInfo? {
        val o = ocr(f) ?: return null
        val lines = o.lines.filter { l -> masks.none { Rect.intersects(it, l.box) } }
        val toks = o.tokens.filter { l -> masks.none { Rect.intersects(it, l.box) } }
        val w = f.w
        val h = f.h
        val si = ScreenInfo()
        si.textCount = lines.size

        // market name (header)
        for (l in lines.sortedBy { it.box.top }) {
            if (l.box.top < h * 0.04f || l.box.bottom > h * 0.30f) continue
            val nm = pairName(l.text) ?: continue
            si.pair = nm
            si.pairBox = l.box
            break
        }

        // ---- trade-time picker: a row of S3 S15 S30 M1 ... buttons. Those must never be mistaken
        // for the chart's timeframe label, and while it is open the chart is partly covered.
        val chipMap = HashMap<Int, Rect>()
        val chipCand = toks.filter {
            val c = it.box.centerY()
            c > h * 0.3f && c < h * 0.92f && reTf.matchEntire(it.text.uppercase()) != null
        }
        for (a in chipCand) {
            val row = chipCand.filter { abs(it.box.centerY() - a.box.centerY()) <= 14 }
            if (row.size >= 4) {
                for (t in row) {
                    val m = reTf.matchEntire(t.text.uppercase()) ?: continue
                    val n = m.groupValues[2].toInt()
                    val sec = when (m.groupValues[1]) { "S" -> n; "M" -> n * 60; else -> n * 3600 }
                    chipMap[sec] = t.box
                }
                break
            }
        }
        // the trade-time picker also shows a 00 : 00 : 03 spinner right above the buttons; a plain
        // chart-timeframe menu has none, so it is not mistaken for it
        if (chipMap.size >= 4) {
            val rowY = chipMap.values.map { it.centerY() }.average().toInt()
            val spin = toks.count {
                val c = it.box.centerY()
                c in (rowY - 300)..(rowY - 30) && (it.text.trim() == ":" || reTwo.matches(it.text.trim()))
            }
            if (spin < 3) chipMap.clear()
        }
        si.chips = chipMap
        si.pickerOpen = chipMap.size >= 4
        val chipBoxes = chipMap.values.toList()
        val tfCands = ArrayList<Pair<Int, Rect>>()

        var bal = -1.0
        var left = Int.MAX_VALUE
        val axisPts = ArrayList<Pair<Double, Double>>()
        val times = ArrayList<Pair<Int, Int>>()

        for (t in toks) {
            val cx = t.box.centerX()
            val cy = t.box.centerY()
            val s = norm(t.text)

            if (cy < h * 0.2f && reBal.matches(s)) {
                val v = s.replace(",", "").toDoubleOrNull()
                if (v != null && v > bal) bal = v
                continue
            }

            val mc = reClock.matchEntire(s)
            if (mc != null) {
                val hh = mc.groupValues[1].toInt()
                val mm = mc.groupValues[2].toInt()
                val ss = mc.groupValues[3].toInt()
                if (hh < 24 && mm < 60 && ss < 60) {
                    if (cy < h * 0.35f && si.serverSec < 0) {
                        si.serverSec = hh * 3600 + mm * 60 + ss
                        si.clockText = s
                    } else if (cy > h * 0.6f && cy < h * 0.92f && si.tradeSec == 0) {
                        si.tradeSec = hh * 3600 + mm * 60 + ss
                        si.tradeBox = t.box
                    }
                }
                continue
            }

            val mt = reMs.matchEntire(s)
            if (mt != null) {
                val a = mt.groupValues[1].toInt()
                val b = mt.groupValues[2].toInt()
                if (b < 60) {
                    if (cy > h * 0.8f) {
                        if (a < 24) times.add(Pair(cx, a * 60 + b))
                    } else if (cx > w * 0.45f && cy > h * 0.15f && cy < h * 0.75f && a < 60 && si.countdown < 0) {
                        si.countdown = a * 60 + b
                        si.countdownBox = t.box
                    }
                }
                continue
            }

            val tf = reTf.matchEntire(t.text.uppercase())
            if (tf != null && cx > w * 0.45f && cy > h * 0.15f && cy < h * 0.75f) {
                if (chipBoxes.any { it === t.box }) continue      // picker button, not the chart label
                val n = tf.groupValues[2].toInt()
                val sec = when (tf.groupValues[1]) {
                    "S" -> n
                    "M" -> n * 60
                    else -> n * 3600
                }
                if (STD.contains(sec) || sec == 3) tfCands.add(Pair(sec, t.box))
                continue
            }

            val pc = rePct.matchEntire(s)
            if (pc != null && cy > h * 0.65f && cy < h * 0.92f) {
                val v = pc.groupValues[1].toInt()
                if (v > si.payout) si.payout = v
                continue
            }

            if (cx > w * 0.8f && rePrice.matches(s)) {
                val v = s.toDoubleOrNull()
                if (v != null) {
                    axisPts.add(Pair(cy.toDouble(), v))
                    if (t.box.left < left) left = t.box.left
                }
            }
        }

        // chart timeframe label = the S30 / M1 text that sits right above the candle countdown
        run {
            val cd = si.countdownBox
            var best: Pair<Int, Rect>? = null
            if (cd != null) {
                var bd = Int.MAX_VALUE
                for (c in tfCands) {
                    val dx = abs(c.second.centerX() - cd.centerX())
                    val dy = cd.centerY() - c.second.centerY()
                    if (dx <= 90 && dy in -10..90 && dx + abs(dy) < bd) {
                        bd = dx + abs(dy)
                        best = c
                    }
                }
            } else if (!si.pickerOpen) {
                best = tfCands.firstOrNull()
            }
            if (best != null && STD.contains(best.first)) si.labelTf = best.first
        }

        si.balance = bal
        if (left != Int.MAX_VALUE) si.axisLeft = left
        si.axis = fitAxis(axisPts)
        si.axisTimes = times

        // market list rows (used while the asset list is open)
        val assets = ArrayList<Asset>()
        for (l in lines) {
            val nm = pairName(l.text) ?: continue
            var po = 0
            val m = rePct.find(norm(l.text))
            if (m != null) {
                po = m.groupValues[1].toInt()
            } else {
                var bestDx = Int.MAX_VALUE
                for (t in toks) {
                    val pm = rePct.matchEntire(norm(t.text)) ?: continue
                    val sameRow = abs(t.box.centerY() - l.box.centerY()) <= maxOf(l.box.height(), 24)
                    val dx = t.box.centerX() - l.box.centerX()
                    if (sameRow && dx > 0 && dx < bestDx) {
                        bestDx = dx
                        po = pm.groupValues[1].toInt()
                    }
                }
            }
            assets.add(Asset(nm, po, l.box.centerX(), l.box.centerY()))
        }
        si.assets = assets
        return si
    }

    /** Fits price = a*y + b from the right-hand axis labels (needs 3 that agree on one line). */
    private fun fitAxis(pts: List<Pair<Double, Double>>): PriceAxis? {
        if (pts.size < 3) return null
        var best: PriceAxis? = null
        var bestN = 0
        for (i in pts.indices) {
            for (j in i + 1 until pts.size) {
                val dy = pts[j].first - pts[i].first
                if (abs(dy) < 20.0) continue
                val a = (pts[j].second - pts[i].second) / dy
                if (a == 0.0) continue
                val b = pts[i].second - a * pts[i].first
                var n = 0
                for (p in pts) if (abs(a * p.first + b - p.second) < abs(a) * 3.0) n++
                if (n > bestN) {
                    bestN = n
                    best = PriceAxis(a, b)
                }
            }
        }
        return if (bestN >= 3) best else null
    }

    /** Candle timeframe from the time-axis labels and the candle spacing. 0 = unknown. */
    fun tfFromAxis(si: ScreenInfo, pitch: Float): Int {
        val t = si.axisTimes.sortedBy { it.first }
        if (t.size < 3 || pitch < 3f) return 0
        val rates = ArrayList<Float>()
        for (i in 1 until t.size) {
            val dx = (t[i].first - t[i - 1].first).toFloat()
            var dm = t[i].second - t[i - 1].second
            if (dm < 0) dm += 1440
            if (dx < 20f || dm <= 0) continue
            rates.add(dm * 60f / dx)
        }
        if (rates.size < 2) return 0
        rates.sort()
        val raw = rates[rates.size / 2] * pitch
        if (raw <= 0f) return 0
        var best = 0
        var bd = 1e9f
        for (s in STD) {
            val d = abs(ln(raw / s))
            if (d < bd) {
                bd = d
                best = s
            }
        }
        return if (bd < 0.28f) best else 0
    }
}
