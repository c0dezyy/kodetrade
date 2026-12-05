package com.patient.trader

import android.graphics.Rect

/**
 * Opens the broker's market list, picks a high-payout market that was not tried recently,
 * and keeps it only if its candles score well. Runs on the worker thread (blocking).
 */
class MarketSwitcher(
    private val frame: () -> Frame?,
    private val stopped: () -> Boolean,
    private val masks: () -> List<Rect>,
    private val candles: (Frame, ScreenInfo?) -> List<Candle>,
    private val say: (String) -> Unit
) {
    private val bad = HashMap<String, Long>()
    private val badMs = 15 * 60 * 1000L

    private fun nap(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    private fun look(): ScreenInfo? {
        val f = frame() ?: return null
        return ScreenReader.read(f, masks())
    }

    private fun choose(minPayout: Int): Asset? {
        var page = 0
        while (page < 3 && !stopped()) {
            val f = frame()
            if (f != null) {
                val si = ScreenReader.read(f, masks())
                if (si != null) {
                    val now = System.currentTimeMillis()
                    val cur = si.pair
                    val rows = si.assets.filter { a ->
                        val t = bad[a.name]
                        a.payout >= minPayout && a.name != cur && (t == null || now - t > badMs)
                    }
                    val pick = rows.maxByOrNull { it.payout }
                    if (pick != null) return pick
                }
                TapService.swipe(f.w / 2f, f.h * 0.72f, f.w / 2f, f.h * 0.36f, 450)
            }
            nap(1000)
            page++
        }
        return null
    }

    fun run(current: ScreenInfo?, minPayout: Int, acceptQ: Int): String {
        current?.pair?.let { bad[it] = System.currentTimeMillis() }
        var box: Rect? = current?.pairBox
        var tries = 0
        var lastName = current?.pair ?: "?"
        var bestQ = -1
        while (tries < 4 && !stopped()) {
            tries++
            if (box == null) box = look()?.pairBox
            val b = box ?: return "Market switch: can't find the market selector"
            say("Market switch: opening list (try $tries)...")
            TapService.tap(b.exactCenterX(), b.exactCenterY())
            nap(1400)

            val pick = choose(minPayout)
            if (pick == null) {
                TapService.back()
                nap(700)
                return "Market switch: no suitable market in the list"
            }
            say("Market switch: trying ${pick.name} (${pick.payout}%)...")
            TapService.tap(pick.cx.toFloat(), pick.cy.toFloat())
            nap(2800)

            var q = -1
            var shown: String? = null
            val deadline = System.currentTimeMillis() + 7000
            while (System.currentTimeMillis() < deadline && !stopped()) {
                val f = frame()
                if (f != null) {
                    val si = ScreenReader.read(f, masks())
                    if (si?.pair != null) shown = si.pair
                    if (si?.pairBox != null) box = si.pairBox
                    val cs = candles(f, si)
                    if (cs.size >= 30) {
                        q = MarketQuality.assess(cs).score
                        break
                    }
                }
                nap(800)
            }
            bad[pick.name] = System.currentTimeMillis()

            val s = shown
            if (s != null && s.take(7) != pick.name.take(7)) {
                // the list did not accept our tap - close it and try again
                TapService.back()
                nap(700)
                box = null
                continue
            }
            lastName = s ?: pick.name
            if (q > bestQ) bestQ = q
            if (q >= acceptQ) return "Market: $lastName (quality $q)"
            say("Market $lastName quality $q - looking further...")
        }
        return "Market: no great one found, now on $lastName (best quality $bestQ)"
    }
}
