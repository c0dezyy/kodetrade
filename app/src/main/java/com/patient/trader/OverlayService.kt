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
import android.os.VibrationEffect
import android.os.Vibrator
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
        private const val NO_CANDLES_MS = 20000L
        private const val RISKY_FOR_MS = 8000L
        private const val BAD_MARKET_MS = 600000L
        private const val MAX_SWITCHES = 6
        private const val EVAL_MS = 15000L
    }

    private class Pending(
        val side: Int,
        val entryPrice: Double,
        val balance0: Double,
        val live: Boolean,
        val checkAt: Long,
        val names: List<String>,
        val slot: Long
    )

    private val modes = listOf(
        Params(4.6f, 3, 62, "SAFE", 0.25f, true, 0.78f, 0.80f, 2),
        Params(3.4f, 2, 52, "BALANCED", 0.35f, false, 0.68f, 0.70f, 3),
        Params(2.5f, 2, 40, "RISKY", 0.50f, false, 0.58f, 0.60f, 4)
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
    private lateinit var modeBtn: Button      // DEMO / LIVE
    private lateinit var infoTv: TextView
    private lateinit var secEt: EditText
    private lateinit var lossEt: EditText
    private lateinit var headerTv: TextView
    private lateinit var hideBtn: Button
    private lateinit var inputsBox: LinearLayout
    private val levelBtns = ArrayList<Button>()  // SAFE / BALANCED / RISKY

    @Volatile private var running = false
    @Volatile private var demo = true
    @Volatile private var autoTradeSec = 0     // always read from the order panel
    @Volatile private var tradeSetting = 0     // 0 = read from the order panel, else seconds typed in
    @Volatile private var lossLimit = 3
    @Volatile private var modeIdx = 1
    @Volatile private var bump = 0f            // extra strictness after losses
    @Volatile private var lastAct = ""
    @Volatile private var masks: List<Rect> = emptyList()
    @Volatile private var circleRects: List<Rect> = emptyList()
    @Volatile private var tradesDone = 0
    @Volatile private var streak = 0
    @Volatile private var lastSide = 0
    @Volatile private var lastTradeSlot = -1L
    @Volatile private var cooldownUntil = 0L   // ms
    // per-candle discipline (several trades per candle are allowed, but never revenge / flip-flop)
    @Volatile private var slotId = -1L
    @Volatile private var slotTrades = 0
    @Volatile private var slotSide = 0
    @Volatile private var slotLost = false
    @Volatile private var slotWon = false
    // market picker
    private lateinit var mktView: CircleView
    private lateinit var mktLp: WindowManager.LayoutParams
    private lateinit var controlsBox: LinearLayout
    private lateinit var autoMktBtn: Button
    private lateinit var copyBtn: Button
    private lateinit var urlEt: EditText
    @Volatile private var autoMkt = true
    @Volatile private var copyOn = false
    @Volatile private var ms = 0               // 0 idle, 1 open list, 2 scan list, 3 wait after pick, 4 evaluate new market
    @Volatile private var msAt = 0L
    @Volatile private var msTries = 0
    @Volatile private var msScrolls = 0
    @Volatile private var msSwitches = 0
    @Volatile private var msRetap = 0
    @Volatile private var msListSig = ""
    @Volatile private var msOldPair: String? = null
    @Volatile private var msNew: String? = null
    @Volatile private var msPickX = 0
    @Volatile private var msPickY = 0
    @Volatile private var msEvalStart = 0L
    @Volatile private var msGoodSince = 0L
    @Volatile private var msBadSince = 0L
    @Volatile private var riskySince = 0L
    private val badMarkets = HashMap<String, Long>()
    private val triedNow = HashSet<String>()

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

    private fun makeDraggable(handle: View, target: View, p: WindowManager.LayoutParams, onTap: (() -> Unit)? = null) {
        var sx = 0
        var sy = 0
        var tx = 0f
        var ty = 0f
        var moved = false
        handle.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    sx = p.x
                    sy = p.y
                    tx = e.rawX
                    ty = e.rawY
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (Math.abs(e.rawX - tx) > dp(6).toFloat() || Math.abs(e.rawY - ty) > dp(6).toFloat()) moved = true
                    p.x = sx + (e.rawX - tx).toInt()
                    p.y = sy + (e.rawY - ty).toInt()
                    wm.updateViewLayout(target, p)
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) onTap?.invoke()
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

    private fun numberField(def: String, number: Boolean = true): EditText {
        val et = EditText(this)
        et.setText(def)
        et.inputType = if (number) InputType.TYPE_CLASS_NUMBER else (InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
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
            if (::lossEt.isInitialized && ::secEt.isInitialized) readInputs()
            true
        }
        return et
    }

    private fun row(label: String, et: EditText, etW: Int = 70): LinearLayout {
        val l = LinearLayout(this)
        l.orientation = LinearLayout.HORIZONTAL
        l.gravity = Gravity.CENTER_VERTICAL
        val t = TextView(this)
        t.text = label
        t.textSize = 12f
        t.setTextColor(Color.LTGRAY)
        l.addView(t, LinearLayout.LayoutParams(dp(125), LinearLayout.LayoutParams.WRAP_CONTENT))
        l.addView(et, LinearLayout.LayoutParams(dp(etW), LinearLayout.LayoutParams.WRAP_CONTENT))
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

    private fun hdr() = "≡ PatientTrader  W$wins L$losses · tap=menu"

    private fun buildOverlay() {
        val m = realMetrics()
        val green = Color.rgb(46, 204, 113)
        val red = Color.rgb(231, 76, 60)
        val blue = Color.rgb(52, 152, 219)
        val size = dp(56)
        val msize = dp(40)

        buyView = CircleView(this, "BUY", green)
        sellView = CircleView(this, "SELL", red)
        mktView = CircleView(this, "MKT", blue)
        buyLp = params(size, size, (m.widthPixels * 0.25f).toInt(), (m.heightPixels * 0.8f).toInt())
        sellLp = params(size, size, (m.widthPixels * 0.65f).toInt(), (m.heightPixels * 0.8f).toInt())
        mktLp = params(msize, msize, (m.widthPixels * 0.05f).toInt(), (m.heightPixels * 0.13f).toInt())
        wm.addView(buyView, buyLp)
        wm.addView(sellView, sellLp)
        wm.addView(mktView, mktLp)
        makeDraggable(buyView, buyView, buyLp)
        makeDraggable(sellView, sellView, sellLp)
        makeDraggable(mktView, mktView, mktLp)

        panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.setBackgroundColor(Color.argb(225, 20, 24, 32))
        panel.setPadding(dp(8), dp(4), dp(8), dp(6))

        headerTv = TextView(this)
        val header = headerTv
        header.text = hdr()
        header.textSize = 12f
        header.setTextColor(Color.WHITE)
        val miniStop = smallBtn("■", Color.rgb(192, 57, 43))
        miniStop.setOnClickListener { doStop() }
        val headRow = LinearLayout(this)
        headRow.orientation = LinearLayout.HORIZONTAL
        headRow.gravity = Gravity.CENTER_VERTICAL
        headRow.addView(header)
        val mlp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        mlp.leftMargin = dp(8)
        headRow.addView(miniStop, mlp)
        panel.addView(headRow)

        val prefs = getSharedPreferences("pt", MODE_PRIVATE)
        secEt = numberField("0")
        lossEt = numberField("3")
        urlEt = numberField(prefs.getString("feed", "") ?: "", false)
        CopyFeed.url = urlEt.text.toString().trim()
        inputsBox = LinearLayout(this)
        inputsBox.orientation = LinearLayout.VERTICAL
        inputsBox.addView(row("Trade sec (0=auto)", secEt))
        inputsBox.addView(row("Loss limit", lossEt))
        inputsBox.addView(row("Copy feed URL", urlEt, 110))
        panel.addView(inputsBox)

        controlsBox = LinearLayout(this)
        controlsBox.orientation = LinearLayout.VERTICAL

        val startBtn = smallBtn("START", Color.rgb(39, 174, 96))
        val stopBtn = smallBtn("STOP", Color.rgb(192, 57, 43))
        val resetBtn = smallBtn("RESET", Color.rgb(52, 73, 94))
        hideBtn = smallBtn("HIDE", Color.rgb(99, 110, 114))
        val btnRow = LinearLayout(this)
        btnRow.orientation = LinearLayout.HORIZONTAL
        for (b in listOf(startBtn, stopBtn, resetBtn, hideBtn)) {
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(dp(2), dp(4), dp(2), 0)
            btnRow.addView(b, lp)
        }
        controlsBox.addView(btnRow)

        // SAFE / BALANCED / RISKY selector
        val lvRow = LinearLayout(this)
        lvRow.orientation = LinearLayout.HORIZONTAL
        for ((idx, md) in modes.withIndex()) {
            val b = smallBtn(md.label, Color.rgb(127, 140, 141))
            b.setOnClickListener {
                modeIdx = idx
                paintLevels()
                statusTv.text = "Mode: ${modes[idx].label}"
            }
            levelBtns.add(b)
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(dp(2), dp(4), dp(2), 0)
            lvRow.addView(b, lp)
        }
        controlsBox.addView(lvRow)
        paintLevels()

        // AUTO MKT / COPY toggles
        autoMktBtn = smallBtn("AUTO MKT", Color.rgb(41, 128, 185))
        copyBtn = smallBtn("COPY", Color.rgb(127, 140, 141))
        val tgRow = LinearLayout(this)
        tgRow.orientation = LinearLayout.HORIZONTAL
        for (b in listOf(autoMktBtn, copyBtn)) {
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(dp(2), dp(4), dp(2), 0)
            tgRow.addView(b, lp)
        }
        controlsBox.addView(tgRow)
        paintToggles()

        modeBtn = smallBtn("DEMO", Color.rgb(127, 140, 141))
        val lp2 = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp2.setMargins(dp(2), dp(4), dp(2), 0)
        controlsBox.addView(modeBtn, lp2)
        panel.addView(controlsBox)

        infoTv = TextView(this)
        infoTv.text = "-"
        infoTv.textSize = 10f
        infoTv.setTextColor(Color.rgb(149, 165, 166))
        infoTv.maxWidth = dp(260)
        panel.addView(infoTv)

        statusTv = TextView(this)
        statusTv.text = "Stopped. Put BUY/SELL on the trade buttons and MKT on the market button, then START."
        statusTv.textSize = 11f
        statusTv.setTextColor(Color.rgb(241, 196, 15))
        statusTv.maxWidth = dp(260)
        panel.addView(statusTv)

        startBtn.setOnClickListener {
            readInputs()
            if (!demo && !TapService.ready()) {
                statusTv.text = "LIVE needs the accessibility service ON (Settings > Accessibility > PatientTrader)."
                return@setOnClickListener
            }
            if (losses >= lossLimit) {
                statusTv.text = "Loss limit already reached (W$wins L$losses). Press RESET first."
                return@setOnClickListener
            }
            // counts and learning are kept (e.g. after CHANGE MARKET); only the live state restarts
            pending = null
            info = null
            streak = 0
            lastSide = 0
            cooldownUntil = 0L
            poorSince = 0L
            riskySince = 0L
            noCandlesSince = 0L
            slotId = -1L
            ms = 0
            Gut.reset()
            CopyFeed.clear()
            lastSetupAt = System.currentTimeMillis()
            CandleClock.reset(0)
            running = true
            setCirclesTouchable(false)
            statusTv.text = "Running (${if (demo) "DEMO" else "LIVE"}) - reading screen..."
        }
        stopBtn.setOnClickListener { doStop() }
        resetBtn.setOnClickListener {
            resetSession()
            statusTv.text = "Reset. W0 L0 - counters and learning cleared."
            headerTv.text = hdr()
            showInfo(info)
        }
        hideBtn.setOnClickListener { toggleHide() }
        autoMktBtn.setOnClickListener {
            autoMkt = !autoMkt
            paintToggles()
            statusTv.text = if (autoMkt) "Auto market ON (needs the MKT circle on the market button)."
            else "Auto market OFF: bot stops and asks you to change the market."
        }
        copyBtn.setOnClickListener {
            readInputs()
            val pro = CopyFeed.provider()
            if (copyOn) {
                copyOn = false
                paintToggles()
                statusTv.text = "Copy trade OFF."
            } else if (pro == null) {
                paintToggles()
                statusTv.text = "No professional provider available right now - copy trade cannot be turned on yet."
            } else {
                CopyFeed.clear()
                copyOn = true
                paintToggles()
                statusTv.text = "Copy trade ON: $pro (verified pro). Every signal is still checked against the chart."
            }
        }
        modeBtn.setOnClickListener {
            demo = !demo
            modeBtn.text = if (demo) "DEMO" else "LIVE"
            modeBtn.setBackgroundColor(if (demo) Color.rgb(127, 140, 141) else Color.rgb(230, 126, 34))
            if (demo) {
                statusTv.text = "DEMO: signals only, no trade taps (market switching still taps)."
            } else if (!TapService.ready()) {
                statusTv.text = "LIVE selected, but the accessibility service is OFF - taps cannot work."
            } else {
                statusTv.text = "LIVE: real taps on your circles!"
            }
        }

        panelLp = params(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, dp(8), dp(80))
        wm.addView(panel, panelLp)
        makeDraggable(header, panel, panelLp) { toggleHide() }
        CopyFeed.start()
        ui.post(object : Runnable {
            override fun run() {
                paintToggles()
                ui.postDelayed(this, 3000)
            }
        })
    }

    private fun paintToggles() {
        autoMktBtn.text = if (autoMkt) "AUTO MKT: ON" else "AUTO MKT: OFF"
        autoMktBtn.setBackgroundColor(if (autoMkt) Color.rgb(41, 128, 185) else Color.rgb(99, 110, 114))
        val pro = CopyFeed.provider()
        copyBtn.text = when {
            copyOn && pro != null -> "COPY: ON ($pro)"
            copyOn -> "COPY: ON (no provider)"
            pro != null -> "COPY: OFF ($pro ready)"
            else -> "COPY: NO PROVIDER"
        }
        copyBtn.setBackgroundColor(
            if (copyOn) Color.rgb(142, 68, 173) else if (pro != null) Color.rgb(39, 174, 96) else Color.rgb(99, 110, 114)
        )
    }

    private fun doStop() {
        running = false
        ms = 0
        setCirclesTouchable(true)
        statusTv.text = "Stopped."
    }

    /** Compact mode: only the title line and the report log stay on screen (tap the title to open the menu again). */
    private fun toggleHide() {
        val hide = controlsBox.visibility == View.VISIBLE
        readInputs()
        controlsBox.visibility = if (hide) View.GONE else View.VISIBLE
        inputsBox.visibility = if (hide) View.GONE else View.VISIBLE
        infoTv.visibility = if (hide) View.GONE else View.VISIBLE
        hideBtn.text = if (hide) "SHOW" else "HIDE"
        setCircleSize(buyView, buyLp, if (hide) dp(40) else dp(56))
        setCircleSize(sellView, sellLp, if (hide) dp(40) else dp(56))
        wm.updateViewLayout(panel, panelLp)
    }

    private fun setCircleSize(v: View, p: WindowManager.LayoutParams, sz: Int) {
        val d = (p.width - sz) / 2
        p.x += d
        p.y += d
        p.width = sz
        p.height = sz
        wm.updateViewLayout(v, p)
    }

    private fun setCirclesTouchable(touchable: Boolean) {
        val f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val pairs = listOf(Pair(buyView, buyLp), Pair(sellView, sellLp), Pair(mktView, mktLp))
        for ((v, p) in pairs) {
            p.flags = if (touchable) p.flags and f.inv() else p.flags or f
            wm.updateViewLayout(v, p)
        }
    }

    /** Reads the two typed values. Trade sec: any seconds you like (0 = read from the screen). */
    private fun readInputs() {
        tradeSetting = (secEt.text.toString().toIntOrNull() ?: 0).coerceIn(0, 3600)
        lossLimit = (lossEt.text.toString().toIntOrNull() ?: 3).coerceIn(1, 99)
        if (::urlEt.isInitialized) {
            CopyFeed.url = urlEt.text.toString().trim()
            getSharedPreferences("pt", MODE_PRIVATE).edit().putString("feed", CopyFeed.url).apply()
        }
    }

    private fun paintLevels() {
        val cols = listOf(Color.rgb(39, 174, 96), Color.rgb(41, 128, 185), Color.rgb(211, 84, 0))
        for ((i, b) in levelBtns.withIndex()) {
            b.setBackgroundColor(if (i == modeIdx) cols[i] else Color.rgb(99, 110, 114))
            b.alpha = if (i == modeIdx) 1f else 0.7f
        }
    }

    /** Clears win/loss counts, streaks, pending trade, learned weights and strictness bump. */
    private fun resetSession() {
        wins = 0
        losses = 0
        lossStreak = 0
        tradesDone = 0
        streak = 0
        lastSide = 0
        lastTradeSlot = -1L
        slotId = -1L
        slotTrades = 0
        slotSide = 0
        slotLost = false
        slotWon = false
        Gut.reset()
        cooldownUntil = 0L
        pending = null
        info = null
        startBalance = -1.0
        poorSince = 0L
        noCandlesSince = 0L
        lastSetupAt = System.currentTimeMillis()
        bump = 0f
        lastAct = ""
        ms = 0
        riskySince = 0L
        badMarkets.clear()
        Gut.reset()
        CopyFeed.clear()
        Learner.reset()
    }

    private fun buzz() {
        try {
            val v = getSystemService(VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 300, 150, 300, 150, 500), -1))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(longArrayOf(0, 300, 150, 300, 150, 500), -1)
            }
        } catch (_: Throwable) {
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
            worker?.postDelayed(this, 250)
        }
    }

    // ---------------------------------------------------------------- brain

    private fun tradeSecs(): Int =
        if (tradeSetting > 0) tradeSetting else if (autoTradeSec > 0) autoTradeSec else 60

    /** How long after a candle opens we are still willing to enter. */
    private fun entryEndMs(tf: Int): Long = (tf * 250L).coerceIn(2500L, 20000L)

    private fun readScreen(f: Frame, fresh: Boolean) {
        lastOcrAt = System.currentTimeMillis()
        val si = ScreenReader.read(f, masks) ?: return
        if (si.pair == null) si.pair = info?.pair
        info = si
        if (fresh) CandleClock.update(si, f.ts, 0, lastPitch)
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
        return CandleReader.read(f.bytes, f.stride, 0, top, right, bottom, masks)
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
        if (pt.slot == slotId) {
            if (res < 0) slotLost = true
            if (res > 0) slotWon = true
        }
        if (res > 0) {
            wins++
            lossStreak = 0
            bump = (bump - 0.2f).coerceAtLeast(0f)
            Learner.record(pt.names, true)
        } else if (res < 0) {
            losses++
            lossStreak++
            bump = (bump + 0.35f).coerceAtMost(1.05f)
            Learner.record(pt.names, false)
            // a disciplined trader takes a breath after a loss
            cooldownUntil = maxOf(cooldownUntil, System.currentTimeMillis() + 5000L)
        }
        val nm = if (pt.side > 0) "BUY" else "SELL"
        val word = if (res > 0) "WIN" else if (res < 0) "LOSS" else "RESULT ?"
        lastAct = "$word $nm"
        say("$word $nm $detail  W$wins L$losses")

        if (losses >= lossLimit) {
            buzz()
            stopRun("LOSS LIMIT reached ($lossLimit). W$wins L$losses - press RESET to go again.")
        }
    }

    /** Switches market by itself when AUTO MKT is on and the accessibility service works; otherwise stops and asks you. */
    private fun changeMarket(why: String) {
        if (autoMkt && TapService.ready()) {
            beginSwitch(why, System.currentTimeMillis())
            return
        }
        buzz()
        stopRun("CHANGE MARKET: $why. Pick another market, then press START.")
    }

    private fun beginSwitch(why: String, now: Long) {
        val cur = info?.pair
        msOldPair = cur
        if (cur != null) badMarkets[cur] = now + BAD_MARKET_MS
        triedNow.clear()
        msTries = 0
        msScrolls = 0
        msSwitches = 0
        msRetap = 0
        msListSig = ""
        msNew = null
        streak = 0
        lastSide = 0
        ms = 1
        msAt = now
        say("Changing market ($why)...")
    }

    private fun marketFail(msg: String) {
        ms = 0
        buzz()
        stopRun("CHANGE MARKET: $msg. Pick another market yourself, then press START.")
    }

    private fun tapCircle(v: View) {
        ui.post {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            TapService.tap(loc[0] + v.width / 2f, loc[1] + v.height / 2f)
        }
    }

    /** Rows of the open market list that are visible (not under our own panel). */
    private fun listRows(si: ScreenInfo, h: Int): List<Asset> =
        si.assets.filter { it.cy > h * 0.14f && it.cy < h * 0.80f }.sortedBy { it.cy }

    private fun marketStep(f: Frame, fresh: Boolean, now: Long) {
        when (ms) {
            1 -> {
                if (now < msAt) return
                if (msTries >= 3) {
                    marketFail("could not open the market list - put the MKT circle on the market button")
                    return
                }
                msTries++
                tapCircle(mktView)
                ms = 2
                msAt = now + 1500L
                say("Opening market list ($msTries)...")
            }
            2 -> {
                if (now < msAt || f.ts < msAt) return
                val si = ScreenReader.read(f, masks) ?: return
                val rows = listRows(si, f.h)
                if (rows.size < 3) {            // list is not open yet
                    ms = 1
                    msAt = now + 300L
                    return
                }
                val cur = msOldPair
                val known = rows.any { it.payout > 0 }
                val ok = rows.filter {
                    (it.payout >= MIN_PAYOUT || (!known && it.payout == 0)) &&
                        it.name != cur &&
                        (badMarkets[it.name] ?: 0L) < now &&
                        !triedNow.contains(it.name)
                }
                if (ok.isEmpty()) {
                    val sig = rows.joinToString("|") { it.name }
                    if (msScrolls >= 8 || (msScrolls > 0 && sig == msListSig)) {
                        marketFail("no good market found in the list")
                        return
                    }
                    msListSig = sig
                    msScrolls++
                    val x = f.w / 2f
                    TapService.swipe(x, rows.last().cy.toFloat(), x, rows.first().cy.toFloat(), 500L)
                    msAt = now + 1000L
                    say("Scrolling the market list ($msScrolls)...")
                    return
                }
                val pick = ok.sortedByDescending { it.payout }.first()
                triedNow.add(pick.name)
                msNew = pick.name
                msPickX = pick.cx
                msPickY = pick.cy
                TapService.tap(pick.cx.toFloat(), pick.cy.toFloat())
                ms = 3
                msAt = now + 2500L
                say("Switching to ${pick.name} (${pick.payout}%)...")
            }
            3 -> {
                if (now < msAt || f.ts < msAt) return
                // the chart has reloaded: start reading it from scratch
                info = null
                CandleClock.reset(0)
                Gut.reset()
                CopyFeed.clear()
                poorSince = 0L
                riskySince = 0L
                noCandlesSince = 0L
                lastOcrAt = 0L
                msEvalStart = now
                msGoodSince = 0L
                msBadSince = 0L
                ms = 4
            }
            4 -> evalMarket(f, fresh, now)
        }
    }

    private fun rejectNew(pair: String?, now: Long) {
        val nm = pair ?: msNew
        if (nm != null) badMarkets[nm] = now + BAD_MARKET_MS
        msSwitches++
        if (msSwitches >= MAX_SWITCHES) {
            marketFail("tried $msSwitches markets and none looked safe")
            return
        }
        ms = 1
        msTries = 0
        msScrolls = 0
        msRetap = 0
        msListSig = ""
        msAt = now
        msOldPair = nm
        say("${nm ?: "Market"} rejected (poor / risky) - trying the next one...")
    }

    /** Watches the new market for a few seconds: keep it only if the candles are clean and safe. */
    private fun evalMarket(f: Frame, fresh: Boolean, now: Long) {
        if (info == null || now - lastOcrAt >= 1200L) readScreen(f, fresh)
        val si = info ?: return
        if (listRows(si, f.h).size >= 3) {          // the list is still open: the pick did not land
            if (msRetap >= 1) {
                marketFail("could not select a market from the list")
                return
            }
            msRetap++
            TapService.tap(msPickX.toFloat(), msPickY.toFloat())
            ms = 3
            msAt = now + 2500L
            return
        }
        val newPair = si.pair
        if (newPair != null && newPair == msOldPair && now - msEvalStart > 3000L) {
            msSwitches++
            if (msSwitches >= MAX_SWITCHES) {
                marketFail("the market did not change")
                return
            }
            ms = 1
            msTries = 0
            msScrolls = 0
            msRetap = 0
            msListSig = ""
            msAt = now
            return
        }
        val po = si.payout
        val candles = readCandles(f, si)
        if (candles.size >= MIN_CANDLES) {
            val q = MarketQuality.assess(candles)
            lastQuality = q.score
            val good = !q.block && q.score >= modes[modeIdx].minQuality + 6
            if (good) {
                if (msGoodSince == 0L) msGoodSince = now
                msBadSince = 0L
            } else {
                msGoodSince = 0L
                if (msBadSince == 0L) msBadSince = now
            }
            if (msGoodSince != 0L && now - msGoodSince >= 4000L && !(po in 1 until MIN_PAYOUT)) {
                ms = 0
                msSwitches = 0
                val nm = si.pair ?: msNew ?: "?"
                lastAct = "MKT $nm"
                lastSetupAt = now
                poorSince = 0L
                riskySince = 0L
                noCandlesSince = 0L
                streak = 0
                lastSide = 0
                cooldownUntil = 0L
                say("Market changed to $nm (Q${q.score}). Trading resumes.")
                return
            }
        }
        val bad = (msBadSince != 0L && now - msBadSince >= 3000L) ||
            now - msEvalStart > EVAL_MS || (po in 1 until MIN_PAYOUT)
        if (bad) rejectNew(si.pair, now)
        else say("Checking ${si.pair ?: msNew ?: "new market"} (Q${lastQuality})...")
    }

    private fun showInfo(si: ScreenInfo?) {
        val tf = CandleClock.tfSec
        val into = CandleClock.into(System.currentTimeMillis()) / 1000
        val sync = if (CandleClock.synced) "sync" else "unsynced"
        val mk = si?.pair ?: "?"
        val po = if ((si?.payout ?: 0) > 0) " ${si?.payout}%" else ""
        val bal = if (balance > 0) " | ${String.format("%,.2f", balance)}" else ""
        val last = if (lastAct.isNotEmpty()) " | $lastAct" else ""
        val strict = if (bump > 0f) " | +${"%.1f".format(bump)}" else ""
        val t = "TF ${tf}s [${CandleClock.source}, $sync] candle ${into}s | $mk$po | Q$lastQuality | W$wins L$losses$bal$strict$last"
        ui.post {
            infoTv.text = t
            headerTv.text = hdr()
        }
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

        // ---- switching market: no trading until the new one looks safe ----
        if (ms != 0) {
            marketStep(f, fresh, now)
            return
        }

        // ---- screen understanding (OCR): gentle cadence, never while a decision is confirming ----
        val inWin = CandleClock.synced && CandleClock.into(now) < entryEndMs(tf) + 1000
        val pt0 = pending
        val resultDue = pt0 != null && now >= pt0.checkAt
        if (info == null || !CandleClock.synced || resultDue ||
            (!inWin && streak == 0 && now - lastOcrAt >= OCR_EVERY_MS)
        ) {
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
            if (pending == null && now - noCandlesSince > NO_CANDLES_MS) changeMarket("no candles on this chart")
            return
        }
        noCandlesSince = 0L

        val slotNow = CandleClock.slot(now)
        if (slotNow != slotId) {
            slotId = slotNow
            slotTrades = 0
            slotSide = 0
            slotLost = false
            slotWon = false
        }
        Gut.observe(slotNow, now, candles.last().close)
        val prm = modes[modeIdx]
        val tsec = tradeSecs()
        val base = Strategy.decide(candles, prm, bump)
        // gut (always on): judges the live candle now; picky after losses and for long trade times
        var d = Gut.feel(candles, base, prm, bump, now, lossStreak, tsec)

        // ---- copy trading: professional providers only, still checked against the live chart ----
        if (copyOn) {
            val cs = CopyFeed.current(now, si?.pair)
            if (cs != null && (d.side == 0 || d.side == cs.side)) {
                val tag = if (cs.side > 0) "BUY" else "SELL"
                val cd = Gut.confirm(
                    candles, cs.side,
                    "$tag COPY ${cs.provider} ${cs.winRate}%/${cs.trades}t",
                    listOf("Copy"), prm, now
                )
                if (cd.side != 0) d = cd
            }
        }

        lastQuality = d.quality
        if (d.quality in 1 until POOR_Q) {
            if (poorSince == 0L) poorSince = now
        } else {
            poorSince = 0L
        }
        if (d.quality in 1..30) {
            if (riskySince == 0L) riskySince = now
        } else {
            riskySince = 0L
        }
        if (d.side != 0) lastSetupAt = now
        showInfo(si)

        // ---- bad / very risky market? change it (or stop and let the user pick another one) ----
        if (pending == null && now >= cooldownUntil) {
            val po = si?.payout ?: 0
            val why = when {
                riskySince != 0L && now - riskySince >= RISKY_FOR_MS -> "market is very risky (spikes / flat / chop)"
                poorSince != 0L && now - poorSince >= POOR_FOR_MS -> "candles are poor"
                now - lastSetupAt >= NO_SETUP_MS -> "no setups for ${NO_SETUP_MS / 1000}s"
                po in 1 until MIN_PAYOUT -> "payout only ${po}%"
                else -> null
            }
            if (why != null) {
                changeMarket(why)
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
        val tsMs = tsec * 1000L
        val into = CandleClock.into(now)
        // entry window: live decisions may fire any time in the candle, but only while enough of the
        // candle is left for the trade time (so the live read is still valid when the trade runs)
        val lo = if (d.gut) 1000L else if (d.ride) 1500L else 300L
        val hi = if (d.gut) maxOf(minOf(tf * 850L, tfMs - tsMs * 6 / 10), 2500L)
        else if (d.ride) (tf * 550L).coerceIn(4000L, 40000L) else entryEndMs(tf)
        if (into < lo || into > hi) {
            streak = 0
            lastSide = 0
            say("$name setup seen - outside the safe entry window (candle ${into / 1000}s of ${tf}s). ${d.reason}")
            return
        }

        if (d.side == lastSide) streak++ else {
            lastSide = d.side
            streak = 1
        }
        val needStreak = if (d.names.any { it.startsWith("Gut") }) 2 else 3
        if (streak < needStreak) {
            say("$name confirming... ${d.reason}")
            return
        }
        val slot = slotNow
        // candle discipline: no revenge after a loss, no flip-flop, only press a winner in the same direction
        if (slotLost) {
            say("$name skipped: already lost in this candle - sitting out")
            return
        }
        if (slotTrades >= prm.perCandle) {
            say("$name skipped: ${prm.perCandle} trades already taken in this candle")
            return
        }
        if (slotTrades > 0 && (d.side != slotSide || !slotWon)) {
            say("$name skipped: second entry in a candle needs a won trade in the same direction")
            return
        }
        if (now < cooldownUntil || pending != null) {
            say("Cooldown until trade ends...")
            return
        }
        val po = si?.payout ?: 0
        if (po in 1 until MIN_PAYOUT) {
            say("$name skipped: payout ${po}% is too low")
            return
        }
        tradesDone++
        lastTradeSlot = slot
        slotTrades++
        slotSide = d.side
        slotWon = false
        if (d.names.contains("Copy")) CopyFeed.current(now, si?.pair)?.let { CopyFeed.consume(it) }
        cooldownUntil = now + tsMs + 2000L
        streak = 0
        lastSide = 0
        val count = tradesDone
        val checkAt = now + tsMs + 3000L

        if (demo) {
            // signal only: price the entry from this same frame so the signal can be paper-scored
            readScreen(f, fresh)
            pending = Pending(d.side, priceOf(candles), -1.0, false, checkAt, d.names, slot)
            say("SIGNAL $name #$count (no tap) - ${d.reason}")
            return
        }
        pending = Pending(d.side, Double.NaN, balance, true, checkAt, d.names, slot)
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(now))
        ui.post {
            val v = if (d.side > 0) buyView else sellView
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val cx = loc[0] + v.width / 2f
            val cy = loc[1] + v.height / 2f
            val sent = TapService.tap(cx, cy) { ok ->
                lastAct = if (ok) "TAP $name $stamp" else "TAP $name FAILED $stamp"
                say(if (ok) "TAPPED $name #$count - ${d.reason}" else "Tap $name was cancelled by Android - check circle position")
            }
            if (!sent) {
                lastAct = "NO TAP SERVICE"
                pending = null
                cooldownUntil = 0L
                stopRun("Cannot tap: turn ON PatientTrader in Settings > Accessibility, then START again.")
            } else {
                statusTv.text = "Tapping $name #$count..."
            }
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
        try { wm.removeView(mktView) } catch (_: Throwable) {}
        CopyFeed.stop()
        try { vDisplay?.release() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        super.onDestroy()
    }
}
