package com.patient.trader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class OverlayService : Service() {

    companion object {
        private const val OCR_EVERY_MS = 2500L
        private const val MIN_PAYOUT = 80
        private const val POOR_Q = 42
        private const val POOR_FOR_MS = 15000L
        private const val NO_SETUP_MS = 150000L
        private const val MAX_LOSS_STREAK = 3
        private const val SWITCH_COOLDOWN_MS = 60000L
        private const val ACCEPT_Q = 55
    }

    private class Pending(
        val side: Int,
        val entryPrice: Double,
        val balance0: Double,
        val live: Boolean,
        val checkAt: Long
    )

    private val modes = listOf(
        Params(4.2f, 3, 60, "SAFE"),
        Params(3.2f, 2, 50, "BALANCED"),
        Params(2.4f, 2, 40, "ACTIVE")
    )

    private lateinit var wm: WindowManager
    private val ui = Handler(Looper.getMainLooper())
    private var thread: HandlerThread? = null
    private var worker: Handler? = null

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vDisplay: VirtualDisplay? = null
    private var capW = 0
    private var capH = 0
    private var dpi = 0
    private var lastFrame: Frame? = null

    private lateinit var panel: LinearLayout
    private lateinit var panelLp: WindowManager.LayoutParams
    private lateinit var buyView: CircleView
    private lateinit var sellView: CircleView
    private lateinit var buyLp: WindowManager.LayoutParams
    private lateinit var sellLp: WindowManager.LayoutParams
    private lateinit var statusTv: TextView
    private lateinit var tfEt: EditText
    private lateinit var tradeEt: EditText
    private lateinit var modeBtn: Button

    private lateinit var infoTv: TextView
    private lateinit var maxEt: EditText
    private lateinit var slEt: EditText
    private lateinit var mktBtn: Button
    private lateinit var strictBtn: Button
    private var switcher: MarketSwitcher? = null

    @Volatile private var running = false
    @Volatile private var demo = true
    @Volatile private var tfSetting = 0        // 0 = auto-detect from the screen
    @Volatile private var tradeSetting = 0     // 0 = read from the order panel
    @Volatile private var autoTradeSec = 0
    @Volatile private var maxTrades = 10
    @Volatile private var slPct = 10
    @Volatile private var modeIdx = 1
    @Volatile private var autoMarket = false
    @Volatile private var switching = false
    @Volatile private var masks: List<Rect> = emptyList()
    @Volatile private var circleRects: List<Rect> = emptyList()
    @Volatile private var tradesDone = 0
    @Volatile private var streak = 0
    @Volatile private var lastSide = 0
    @Volatile private var lastTradeSlot = -1L
    @Volatile private var cooldownUntil = 0L   // ms

    @Volatile private var info: ScreenInfo? = null
    @Volatile private var lastOcrAt = 0L
    @Volatile private var lastPitch = 0f
    @Volatile private var balance = -1.0
    @Volatile private var startBalance = -1.0
    @Volatile private var wins = 0
    @Volatile private var losses = 0
    @Volatile private var lossStreak = 0
    @Volatile private var pending: Pending? = null
    @Volatile private var poorSince = 0L
    @Volatile private var lastSetupAt = 0L
    @Volatile private var noCandlesSince = 0L
    @Volatile private var nextSwitchAt = 0L
    @Volatile private var lastQuality = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (projection != null || intent == null) return START_NOT_STICKY
        try {
            startFg()
            val code = intent.getIntExtra("code", 0)
            @Suppress("DEPRECATION")
            val data = intent.getParcelableExtra<Intent>("data")
            if (data == null) {
                stopSelf()
                return START_NOT_STICKY
            }
            wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = mpm.getMediaProjection(code, data)
            projection!!.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    ui.post { stopSelf() }
                }
            }, ui)
            setupCapture()
            buildOverlay()
            thread = HandlerThread("pt-worker").also { it.start() }
            worker = Handler(thread!!.looper)
            switcher = MarketSwitcher(
                frame = { grab() },
                stopped = { !running },
                masks = { circleRects },
                candles = { fr, si -> readCandles(fr, si) },
                say = { t -> say(t) }
            )
            worker!!.post(tick)
            ui.post(maskTick)
        } catch (t: Throwable) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("pt", "PatientTrader", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, "pt")
            .setContentTitle("PatientTrader overlay active")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    // ---------------------------------------------------------------- capture

    @Suppress("DEPRECATION")
    private fun realMetrics(): DisplayMetrics {
        val m = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(m)
        return m
    }

    private fun setupCapture() {
        val m = realMetrics()
        capW = m.widthPixels
        capH = m.heightPixels
        dpi = m.densityDpi
        val r = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        reader = r
        vDisplay = projection!!.createVirtualDisplay(
            "pt-cap", capW, capH, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface, null, null
        )
    }

    /** Handles screen rotation (e.g. Pocket Option in landscape). */
    private fun ensureCapture() {
        val m = realMetrics()
        if (m.widthPixels == capW && m.heightPixels == capH) return
        capW = m.widthPixels
        capH = m.heightPixels
        val old = reader
        val nr = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        vDisplay?.resize(capW, capH, dpi)
        vDisplay?.surface = nr.surface
        reader = nr
        old?.close()
        lastFrame = null
    }

    private fun grab(): Frame? {
        val r = reader ?: return lastFrame
        val img = r.acquireLatestImage()
        if (img != null) {
            try {
                val p = img.planes[0]
                val buf = p.buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                lastFrame = Frame(bytes, img.width, img.height, p.rowStride, System.currentTimeMillis())
            } finally {
                img.close()
            }
        }
        return lastFrame
    }

    // ---------------------------------------------------------------- overlay UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun params(w: Int, h: Int, x: Int, y: Int): WindowManager.LayoutParams {
        val f = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        val p = WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, f, PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP or Gravity.START
        p.x = x
        p.y = y
        return p
    }

    private fun makeDraggable(handle: View, target: View, p: WindowManager.LayoutParams) {
        var sx = 0
        var sy = 0
        var tx = 0f
        var ty = 0f
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = p.x
                    sy = p.y
                    tx = e.rawX
                    ty = e.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    p.x = sx + (e.rawX - tx).toInt()
                    p.y = sy + (e.rawY - ty).toInt()
                    wm.updateViewLayout(target, p)
                }
            }
            true
        }
    }

    private fun setPanelFocusable(on: Boolean) {
        val f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        panelLp.flags = if (on) panelLp.flags and f.inv() else panelLp.flags or f
        wm.updateViewLayout(panel, panelLp)
    }

    private fun numberField(def: String): EditText {
        val et = EditText(this)
        et.setText(def)
        et.inputType = InputType.TYPE_CLASS_NUMBER
        et.textSize = 12f
        et.setTextColor(Color.WHITE)
        et.setSingleLine(true)
        et.imeOptions = EditorInfo.IME_ACTION_DONE
        et.setPadding(dp(6), 0, dp(6), 0)
        et.minHeight = 0
        et.minimumHeight = 0
        et.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN) {
                setPanelFocusable(true)
                ui.postDelayed({
                    et.requestFocus()
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(et, 0)
                }, 150)
            }
            false
        }
        et.setOnEditorActionListener { v, _, _ ->
            v.clearFocus()
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(v.windowToken, 0)
            setPanelFocusable(false)
            true
        }
        return et
    }

    private fun row(label: String, et: EditText): LinearLayout {
        val l = LinearLayout(this)
        l.orientation = LinearLayout.HORIZONTAL
        l.gravity = Gravity.CENTER_VERTICAL
        val t = TextView(this)
        t.text = label
        t.textSize = 12f
        t.setTextColor(Color.LTGRAY)
        l.addView(t, LinearLayout.LayoutParams(dp(125), LinearLayout.LayoutParams.WRAP_CONTENT))
        l.addView(et, LinearLayout.LayoutParams(dp(70), LinearLayout.LayoutParams.WRAP_CONTENT))
        return l
    }

    private fun smallBtn(t: String, bg: Int): Button {
        val b = Button(this)
        b.text = t
        b.textSize = 11f
        b.setTextColor(Color.WHITE)
        b.setBackgroundColor(bg)
        b.minHeight = 0
        b.minimumHeight = 0
        b.minWidth = 0
        b.minimumWidth = 0
        b.setPadding(dp(6), dp(4), dp(6), dp(4))
        return b
    }

    private fun buildOverlay() {
        val m = realMetrics()
        val green = Color.rgb(46, 204, 113)
        val red = Color.rgb(231, 76, 60)
        val size = dp(56)

        buyView = CircleView(this, "BUY", green)
        sellView = CircleView(this, "SELL", red)
        buyLp = params(size, size, (m.widthPixels * 0.25f).toInt(), (m.heightPixels * 0.8f).toInt())
        sellLp = params(size, size, (m.widthPixels * 0.65f).toInt(), (m.heightPixels * 0.8f).toInt())
        wm.addView(buyView, buyLp)
        wm.addView(sellView, sellLp)
        makeDraggable(buyView, buyView, buyLp)
        makeDraggable(sellView, sellView, sellLp)

        panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setBackgroundColor(Color.argb(225, 20, 24, 32))
        panel.setPadding(dp(8), dp(4), dp(8), dp(6))

        val header = TextView(this)
        header.text = "≡ PatientTrader (drag here)"
        header.textSize = 12f
        header.setTextColor(Color.WHITE)
        panel.addView(header)

        tfEt = numberField("0")
        tradeEt = numberField("0")
        maxEt = numberField("10")
        slEt = numberField("10")
        panel.addView(row("Candle TF (0=auto)", tfEt))
        panel.addView(row("Trade sec (0=auto)", tradeEt))
        panel.addView(row("Max trades", maxEt))
        panel.addView(row("Stop-loss %", slEt))

        val startBtn = smallBtn("START", Color.rgb(39, 174, 96))
        val stopBtn = smallBtn("STOP", Color.rgb(192, 57, 43))
        modeBtn = smallBtn("DEMO", Color.rgb(127, 140, 141))
        val btnRow = LinearLayout(this)
        btnRow.orientation = LinearLayout.HORIZONTAL
        for (b in listOf(startBtn, stopBtn, modeBtn)) {
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(dp(2), dp(4), dp(2), 0)
            btnRow.addView(b, lp)
        }
        panel.addView(btnRow)

        mktBtn = smallBtn("MKT: OFF", Color.rgb(127, 140, 141))
        strictBtn = smallBtn("MODE: BALANCED", Color.rgb(41, 128, 185))
        val btnRow2 = LinearLayout(this)
        btnRow2.orientation = LinearLayout.HORIZONTAL
        for (b in listOf(mktBtn, strictBtn)) {
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(dp(2), dp(4), dp(2), 0)
            btnRow2.addView(b, lp)
        }
        panel.addView(btnRow2)

        infoTv = TextView(this)
        infoTv.text = "-"
        infoTv.textSize = 10f
        infoTv.setTextColor(Color.rgb(149, 165, 166))
        infoTv.maxWidth = dp(260)
        panel.addView(infoTv)

        statusTv = TextView(this)
        statusTv.text = "Stopped. Place circles on BUY / SELL, then START."
        statusTv.textSize = 11f
        statusTv.setTextColor(Color.rgb(241, 196, 15))
        statusTv.maxWidth = dp(260)
        panel.addView(statusTv)

        startBtn.setOnClickListener {
            tfSetting = (tfEt.text.toString().toIntOrNull() ?: 0).coerceIn(0, 3600)
            tradeSetting = (tradeEt.text.toString().toIntOrNull() ?: 0).coerceIn(0, 3600)
            maxTrades = (maxEt.text.toString().toIntOrNull() ?: 10).coerceIn(1, 200)
            slPct = (slEt.text.toString().toIntOrNull() ?: 10).coerceIn(1, 100)
            tradesDone = 0
            streak = 0
            lastSide = 0
            lastTradeSlot = -1L
            cooldownUntil = 0L
            wins = 0
            losses = 0
            lossStreak = 0
            pending = null
            info = null
            startBalance = -1.0
            poorSince = 0L
            noCandlesSince = 0L
            nextSwitchAt = 0L
            lastSetupAt = System.currentTimeMillis()
            CandleClock.reset(tfSetting)
            running = true
            setCirclesTouchable(false)
            statusTv.text = "Running (${if (demo) "DEMO" else "LIVE"}) - reading screen..."
        }
        mktBtn.setOnClickListener {
            autoMarket = !autoMarket
            mktBtn.text = if (autoMarket) "MKT: AUTO" else "MKT: OFF"
            mktBtn.setBackgroundColor(if (autoMarket) Color.rgb(142, 68, 173) else Color.rgb(127, 140, 141))
        }
        strictBtn.setOnClickListener {
            modeIdx = (modeIdx + 1) % modes.size
            strictBtn.text = "MODE: ${modes[modeIdx].label}"
        }
        stopBtn.setOnClickListener {
            running = false
            setCirclesTouchable(true)
            statusTv.text = "Stopped."
        }
        modeBtn.setOnClickListener {
            demo = !demo
            modeBtn.text = if (demo) "DEMO" else "LIVE"
            modeBtn.setBackgroundColor(if (demo) Color.rgb(127, 140, 141) else Color.rgb(230, 126, 34))
            statusTv.text = if (demo) "DEMO: signals only, no taps." else "LIVE: real taps on your circles!"
        }

        panelLp = params(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, dp(8), dp(80))
        wm.addView(panel, panelLp)
        makeDraggable(header, panel, panelLp)
    }

    private fun setCirclesTouchable(touchable: Boolean) {
        val f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val pairs = listOf(Pair(buyView, buyLp), Pair(sellView, sellLp))
        for ((v, p) in pairs) {
            p.flags = if (touchable) p.flags and f.inv() else p.flags or f
            wm.updateViewLayout(v, p)
        }
    }

    private fun say(s: String) {
        ui.post { statusTv.text = s }
    }

    // ---------------------------------------------------------------- loops

    private val maskTick = object : Runnable {
        override fun run() {
            try {
                val loc = IntArray(2)
                fun rect(v: View, pad: Int): Rect {
                    v.getLocationOnScreen(loc)
                    return Rect(loc[0] - pad, loc[1] - pad, loc[0] + v.width + pad, loc[1] + v.height + pad)
                }
                val b = rect(buyView, dp(6))
                val s = rect(sellView, dp(6))
                val p = rect(panel, dp(4))
                circleRects = listOf(b, s)
                masks = listOf(b, s, p)
            } catch (_: Throwable) {
            }
            ui.postDelayed(this, 500)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            try {
                if (running) step()
            } catch (t: Throwable) {
                say("Error: ${t.javaClass.simpleName}")
            }
            worker?.postDelayed(this, 500)
        }
    }

    // ---------------------------------------------------------------- brain

    private fun tradeSecs(): Int =
        if (tradeSetting > 0) tradeSetting else if (autoTradeSec > 0) autoTradeSec else 60

    /** How long after a candle opens we are still willing to enter. */
    private fun entryEndMs(tf: Int): Long = (tf * 250L).coerceIn(2500L, 20000L)

    private fun readScreen(f: Frame, fresh: Boolean) {
        lastOcrAt = System.currentTimeMillis()
        val si = ScreenReader.read(f, if (switching) circleRects else masks) ?: return
        info = si
        if (fresh) CandleClock.update(si, f.ts, tfSetting, lastPitch)
        if (si.balance > 0) {
            balance = si.balance
            if (startBalance < 0 && running) startBalance = si.balance
        }
        if (si.tradeSec > 0) autoTradeSec = si.tradeSec
    }

    /** Finds the chart area from what the OCR located, then reads the candles in it. */
    private fun readCandles(f: Frame, si: ScreenInfo?): List<Candle> {
        val w = f.w
        val h = f.h
        var top = (h * 0.12f).toInt()
        val pb = si?.pairBox
        if (pb != null) top = maxOf(top, pb.bottom + 4)
        var right = (w * 0.88f).toInt()
        if (si != null && si.axisLeft > w * 0.5f) right = minOf(right, si.axisLeft - 6)
        var bottom = (h * 0.75f).toInt()
        val ct = circleRects.filter { it.centerY() > h * 0.5f }.minOfOrNull { it.top }
        if (ct != null) bottom = minOf(bottom, ct - 4)
        if (bottom - top < h * 0.2f) {
            top = (h * 0.12f).toInt()
            bottom = (h * 0.75f).toInt()
        }
        return CandleReader.read(f.bytes, f.stride, 0, top, right, bottom, if (switching) circleRects else masks)
    }

    private fun priceOf(c: List<Candle>): Double {
        val ax = info?.axis ?: return Double.NaN
        if (c.isEmpty()) return Double.NaN
        return ax.price((-c.last().close).toDouble())
    }

    private fun stopRun(msg: String) {
        running = false
        ui.post {
            setCirclesTouchable(true)
            statusTv.text = msg
        }
    }

    private fun settle(pt: Pending, candles: List<Candle>) {
        pending = null
        var res = 0
        var detail = ""
        if (pt.live) {
            val b = info?.balance ?: -1.0
            if (b > 0 && pt.balance0 > 0) {
                val diff = b - pt.balance0
                res = if (diff > 0.005) 1 else if (diff < -0.005) -1 else 0
                detail = String.format("%+.2f", diff)
                balance = b
            }
        } else {
            val p1 = priceOf(candles)
            if (!p1.isNaN() && !pt.entryPrice.isNaN()) {
                val diff = (p1 - pt.entryPrice) * pt.side
                res = if (diff > 0) 1 else if (diff < 0) -1 else 0
                detail = "(paper)"
            }
        }
        if (res > 0) {
            wins++
            lossStreak = 0
        } else if (res < 0) {
            losses++
            lossStreak++
        }
        val nm = if (pt.side > 0) "BUY" else "SELL"
        val word = if (res > 0) "WIN" else if (res < 0) "LOSS" else "RESULT ?"
        say("$word $nm $detail  W$wins L$losses")

        if (pt.live) {
            if (lossStreak >= MAX_LOSS_STREAK) {
                stopRun("STOPPED: $MAX_LOSS_STREAK losses in a row. W$wins L$losses")
            } else if (startBalance > 0 && balance > 0 && balance <= startBalance * (1 - slPct / 100.0)) {
                stopRun("STOPPED: stop-loss ${slPct}% reached. W$wins L$losses")
            }
        }
    }

    private fun setOverlayHidden(hide: Boolean) {
        ui.post {
            val f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            panelLp.flags = if (hide) panelLp.flags or f else panelLp.flags and f.inv()
            panel.visibility = if (hide) View.INVISIBLE else View.VISIBLE
            wm.updateViewLayout(panel, panelLp)
        }
        try {
            Thread.sleep(300)
        } catch (_: InterruptedException) {
        }
    }

    private fun canSwitch(now: Long): Boolean =
        autoMarket && now >= nextSwitchAt && now >= cooldownUntil && pending == null

    private fun doSwitch(why: String) {
        switching = true
        say("Changing market ($why)...")
        setOverlayHidden(true)
        val res = try {
            switcher?.run(info, MIN_PAYOUT, ACCEPT_Q) ?: "Market switch unavailable"
        } catch (t: Throwable) {
            "Market switch failed: ${t.javaClass.simpleName}"
        }
        setOverlayHidden(false)
        switching = false
        val now = System.currentTimeMillis()
        info = null
        streak = 0
        lastSide = 0
        poorSince = 0L
        noCandlesSince = 0L
        lastSetupAt = now
        nextSwitchAt = now + SWITCH_COOLDOWN_MS
        say(res)
    }

    private fun showInfo(si: ScreenInfo?) {
        val tf = CandleClock.tfSec
        val into = CandleClock.into(System.currentTimeMillis()) / 1000
        val sync = if (CandleClock.synced) "sync" else "unsynced"
        val mk = si?.pair ?: "?"
        val po = if ((si?.payout ?: 0) > 0) " ${si?.payout}%" else ""
        val bal = if (balance > 0) " | ${String.format("%,.2f", balance)}" else ""
        val t = "TF ${tf}s [${CandleClock.source}, $sync] candle ${into}s | $mk$po | Q$lastQuality | W$wins L$losses$bal"
        ui.post { infoTv.text = t }
    }

    private fun step() {
        ensureCapture()
        val f = grab()
        if (f == null) {
            say("Waiting for screen frames...")
            return
        }
        val now = System.currentTimeMillis()
        val fresh = now - f.ts < 1500
        val tf = CandleClock.tfSec

        // ---- screen understanding (OCR): gentle cadence, never inside the entry window ----
        val inWin = CandleClock.synced && CandleClock.into(now) < entryEndMs(tf) + 1000
        val pt0 = pending
        val resultDue = pt0 != null && now >= pt0.checkAt
        if (info == null || !CandleClock.synced || resultDue || (!inWin && now - lastOcrAt >= OCR_EVERY_MS)) {
            readScreen(f, fresh)
        }
        val si = info

        val candles = readCandles(f, si)
        lastPitch = CandleReader.pitch(candles)

        // ---- result of the previous trade ----
        val pt = pending
        if (pt != null && now >= pt.checkAt) settle(pt, candles)
        if (!running) return

        if (candles.isEmpty()) {
            streak = 0
            lastSide = 0
            if (noCandlesSince == 0L) noCandlesSince = now
            say("No candles found. Show the chart (screen may be protected).")
            if (canSwitch(now) && now - noCandlesSince > 20000L) doSwitch("no candles")
            return
        }
        noCandlesSince = 0L

        val d = Strategy.decide(candles, modes[modeIdx])
        lastQuality = d.quality
        if (d.quality in 1 until POOR_Q) {
            if (poorSince == 0L) poorSince = now
        } else {
            poorSince = 0L
        }
        if (d.side != 0) lastSetupAt = now
        showInfo(si)

        // ---- bad market? find a better one ----
        if (canSwitch(now)) {
            val po = si?.payout ?: 0
            val why = when {
                poorSince != 0L && now - poorSince >= POOR_FOR_MS -> "poor candles"
                now - lastSetupAt >= NO_SETUP_MS -> "no setups for ${NO_SETUP_MS / 1000}s"
                po in 1 until MIN_PAYOUT -> "payout ${po}%"
                else -> null
            }
            if (why != null) {
                doSwitch(why)
                return
            }
        }

        if (d.side == 0) {
            streak = 0
            lastSide = 0
            say("WAIT: ${d.reason} [${candles.size} candles]")
            return
        }

        val name = if (d.side > 0) "BUY" else "SELL"
        val tfMs = tf * 1000L
        val into = CandleClock.into(now)
        if (into < 300L || into > entryEndMs(tf)) {
            streak = 0
            lastSide = 0
            say("$name setup seen - next candle in ${(tfMs - into) / 1000}s. ${d.reason}")
            return
        }

        if (d.side == lastSide) streak++ else {
            lastSide = d.side
            streak = 1
        }
        if (streak < 2) {
            say("$name confirming... ${d.reason}")
            return
        }
        val slot = CandleClock.slot(now)
        if (slot == lastTradeSlot) return
        if (now < cooldownUntil || pending != null) {
            say("Cooldown until trade ends...")
            return
        }
        val po = si?.payout ?: 0
        if (po in 1 until MIN_PAYOUT) {
            say("$name skipped: payout ${po}% is too low")
            return
        }
        if (tradesDone >= maxTrades) {
            stopRun("Session limit ($maxTrades trades) reached. W$wins L$losses")
            return
        }

        tradesDone++
        lastTradeSlot = slot
        val tsec = tradeSecs()
        cooldownUntil = now + tsec * 1000L + 2000L
        streak = 0
        lastSide = 0
        val count = tradesDone
        val checkAt = now + tsec * 1000L + 3000L

        if (demo) {
            // signal only: price the entry from this same frame so the signal can be paper-scored
            readScreen(f, fresh)
            pending = Pending(d.side, priceOf(candles), -1.0, false, checkAt)
            say("SIGNAL $name #$count (no tap) - ${d.reason}")
            return
        }
        pending = Pending(d.side, Double.NaN, balance, true, checkAt)
        ui.post {
            val v = if (d.side > 0) buyView else sellView
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val ok = TapService.tap(loc[0] + v.width / 2f, loc[1] + v.height / 2f)
            statusTv.text = if (ok) "TAPPED $name #$count - ${d.reason}"
            else "Cannot tap: enable the PatientTrader accessibility service"
        }
    }

    // ---------------------------------------------------------------- cleanup

    override fun onDestroy() {
        running = false
        ui.removeCallbacksAndMessages(null)
        worker?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        try { wm.removeView(panel) } catch (_: Throwable) {}
        try { wm.removeView(buyView) } catch (_: Throwable) {}
        try { wm.removeView(sellView) } catch (_: Throwable) {}
        try { vDisplay?.release() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        super.onDestroy()
    }
}
