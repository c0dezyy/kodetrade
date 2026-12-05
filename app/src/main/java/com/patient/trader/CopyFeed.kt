package com.patient.trader

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class CopySignal(
    val id: String,
    val pair: String,
    val side: Int,
    val provider: String,
    val winRate: Int,
    val trades: Int,
    val arrived: Long
)

/**
 * Copy-trading input. It polls a signal feed URL that YOU supply (JSON) once a second and only
 * accepts signals from providers that pass the "professional" filter (verified win rate and number
 * of trades are required in the feed). Accepted signals are never traded blindly: OverlayService
 * still checks them against the live chart, market quality, payout, loss limit and candle rules.
 *
 * Feed format - a JSON array (or {"signals":[...]}) of objects:
 *   {"id":"123","pair":"CHF/JPY OTC","side":"buy" | "sell" (or call/put/up/down),
 *    "provider":"name","winRate":78,"trades":420,"ts":1700000000000}
 * "ts" is optional (seconds or milliseconds); without it the arrival time is used.
 */
object CopyFeed {
    @Volatile var url = ""
    @Volatile var minWin = 72
    @Volatile var minTrades = 150
    @Volatile var maxAgeMs = 4000L
    @Volatile var status = "off"

    @Volatile private var enabled = false
    @Volatile private var latest: CopySignal? = null
    private val seen = LinkedHashSet<String>()
    private var thread: Thread? = null

    private fun normPair(s: String): String = s.uppercase().filter { it in 'A'..'Z' }

    @Synchronized
    fun start() {
        if (enabled) return
        enabled = true
        status = "starting"
        val t = Thread {
            while (enabled) {
                pollOnce()
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                }
            }
        }
        t.isDaemon = true
        t.start()
        thread = t
    }

    @Synchronized
    fun stop() {
        enabled = false
        thread?.interrupt()
        thread = null
        latest = null
        status = "off"
    }

    @Synchronized
    fun clear() {
        latest = null
        seen.clear()
    }

    private fun pollOnce() {
        val u = url
        if (u.isBlank()) {
            status = "no feed URL"
            return
        }
        var c: HttpURLConnection? = null
        try {
            c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = 2000
            c.readTimeout = 2000
            val body = c.inputStream.bufferedReader().use { it.readText() }
            parse(body, System.currentTimeMillis())
            status = "ok"
        } catch (_: Throwable) {
            status = "feed error"
        } finally {
            try {
                c?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun sideOf(o: JSONObject): Int {
        val s = (o.optString("side", "") + o.optString("direction", "")).lowercase()
        if (s.contains("buy") || s.contains("call") || s.contains("up") || s.contains("long")) return 1
        if (s.contains("sell") || s.contains("put") || s.contains("down") || s.contains("short")) return -1
        val n = o.optInt("side", 0)
        return if (n > 0) 1 else if (n < 0) -1 else 0
    }

    @Synchronized
    private fun parse(body: String, now: Long) {
        val txt = body.trim()
        val arr: JSONArray = if (txt.startsWith("[")) JSONArray(txt)
        else JSONObject(txt).optJSONArray("signals") ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val side = sideOf(o)
            val pair = o.optString("pair", "")
            if (side == 0 || pair.isBlank()) continue
            val win = o.optInt("winRate", 0)
            val trades = o.optInt("trades", 0)
            if (win < minWin || trades < minTrades) continue          // not a proven professional
            var ts = o.optLong("ts", 0L)
            if (ts in 1..9_999_999_999L) ts *= 1000L
            val arrived = if (ts > 0L) ts else now
            val age = now - arrived
            if (age > maxAgeMs || age < -3000L) continue
            val provider = o.optString("provider", "pro")
            val id = o.optString("id", "$provider-$pair-$arrived")
            if (!seen.add(id)) continue
            while (seen.size > 200) seen.remove(seen.first())
            latest = CopySignal(id, pair, side, provider, win, trades, arrived)
        }
    }

    /** Returns the newest fresh signal for the market on screen (or null). It stays available until it ages out. */
    @Synchronized
    fun current(now: Long, screenPair: String?): CopySignal? {
        val s = latest ?: return null
        if (now - s.arrived > maxAgeMs) {
            latest = null
            return null
        }
        if (screenPair != null && normPair(screenPair) != normPair(s.pair)) return null
        return s
    }

    @Synchronized
    fun consume(s: CopySignal) {
        if (latest === s) latest = null
    }
}
