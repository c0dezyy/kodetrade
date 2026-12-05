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
 * Copy-trading input.
 *
 * A background scout watches every signal source for a PROFESSIONAL provider (verified win rate and
 * number of trades are required). Until one is available the COPY button shows "NO PROVIDER" and
 * cannot be switched on. Accepted signals are never traded blindly: OverlayService still checks them
 * against the live chart, market quality, payout, loss limit and candle rules.
 *
 * [BUILTIN_SOURCES] is the list of feeds bundled with the app. It is EMPTY on purpose: no public,
 * verifiable professional feed for Quotex/OTC binary options exists that we could confirm, and we do
 * not invent one. Add a feed URL here (or in the optional 'Copy feed URL' box) when a trustworthy
 * provider exists. Feed format - a JSON array (or {"signals":[...],"providers":[...]}):
 *   {"id":"123","pair":"CHF/JPY OTC","side":"buy" | "sell" (or call/put/up/down),
 *    "provider":"name","winRate":78,"trades":420,"ts":1700000000000}
 */
object CopyFeed {
    val BUILTIN_SOURCES: List<String> = emptyList()

    @Volatile var url = ""                 // optional extra source typed by the user
    @Volatile var minWin = 72
    @Volatile var minTrades = 150
    @Volatile var maxAgeMs = 4000L
    @Volatile var status = "no provider"

    @Volatile private var running = false
    @Volatile private var latest: CopySignal? = null
    @Volatile private var proName: String? = null
    @Volatile private var proAt = 0L
    private val seen = LinkedHashSet<String>()
    private var thread: Thread? = null

    private fun normPair(s: String): String = s.uppercase().filter { it in 'A'..'Z' }

    private fun sources(): List<String> {
        val u = url.trim()
        return (BUILTIN_SOURCES + (if (u.isNotEmpty()) listOf(u) else emptyList())).distinct()
    }

    /** Name of a verified professional provider seen in the last 2 minutes, or null = no provider. */
    fun provider(): String? {
        val n = proName ?: return null
        return if (System.currentTimeMillis() - proAt < 120000L) n else null
    }

    /** Starts the background scout (safe to call many times). */
    @Synchronized
    fun start() {
        if (running) return
        running = true
        val t = Thread {
            while (running) {
                val src = sources()
                if (src.isEmpty()) {
                    status = "no provider"
                    sleepMs(5000)
                } else {
                    for (u in src) pollOnce(u)
                    if (provider() == null) status = "no professional provider"
                    sleepMs(1000)
                }
            }
        }
        t.isDaemon = true
        t.start()
        thread = t
    }

    private fun sleepMs(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
        }
    }

    @Synchronized
    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        latest = null
    }

    @Synchronized
    fun clear() {
        latest = null
        seen.clear()
    }

    private fun pollOnce(u: String) {
        var c: HttpURLConnection? = null
        try {
            c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = 2000
            c.readTimeout = 2000
            val body = c.inputStream.bufferedReader().use { it.readText() }
            parse(body, System.currentTimeMillis())
            status = if (provider() != null) "provider ok" else "no professional provider"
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

    private fun isPro(o: JSONObject): Boolean =
        o.optInt("winRate", 0) >= minWin && o.optInt("trades", 0) >= minTrades

    @Synchronized
    private fun parse(body: String, now: Long) {
        val txt = body.trim()
        var arr: JSONArray? = null
        if (txt.startsWith("[")) {
            arr = JSONArray(txt)
        } else {
            val root = JSONObject(txt)
            arr = root.optJSONArray("signals")
            val provs = root.optJSONArray("providers")
            if (provs != null) {
                for (i in 0 until provs.length()) {
                    val o = provs.optJSONObject(i) ?: continue
                    if (isPro(o)) {
                        proName = o.optString("name", o.optString("provider", "pro"))
                        proAt = now
                    }
                }
            }
        }
        if (arr == null) return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val side = sideOf(o)
            val pair = o.optString("pair", "")
            if (side == 0 || pair.isBlank()) continue
            if (!isPro(o)) continue                                   // not a proven professional
            val provider = o.optString("provider", "pro")
            proName = provider
            proAt = now
            var ts = o.optLong("ts", 0L)
            if (ts in 1..9_999_999_999L) ts *= 1000L
            val arrived = if (ts > 0L) ts else now
            val age = now - arrived
            if (age > maxAgeMs || age < -3000L) continue
            val id = o.optString("id", "$provider-$pair-$arrived")
            if (!seen.add(id)) continue
            while (seen.size > 200) seen.remove(seen.first())
            latest = CopySignal(
                id, pair, side, provider,
                o.optInt("winRate", 0), o.optInt("trades", 0), arrived
            )
        }
    }

    /** Newest fresh signal for the market on screen (or null). It stays available until it ages out. */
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
