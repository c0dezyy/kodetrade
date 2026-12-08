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
        private const val OCR_EVERY_MS = 2000L
        private const val MIN_PAYOUT = 80
        private const val POOR_Q = 42
        private const val POOR_FOR_MS = 8000L
        private const val NO_SETUP_MS = 60000L
        private const val NO_CANDLES_MS = 20000L
        private const val RISKY_FOR_MS = 5000L
        private const val BAD_MARKET_MS = 240000L          // a rejected market may be looked at again after 4 min
        private const val MAX_SWITCHES = 14
        private const val CHOP_FOR_MS = 5000L
        private const val UGLY_FOR_MS = 12000L       // ugly / unstable pattern for this long (leaky meter) = change market
        private const val EVAL_MS = 30000L
        private const val OBSERVE_MS = 10000L        // watch a market this long before the first trade
        private const val SHORT_FOR_MS = 4000L       // many short candles for this long = change market
        private const val ZOOM_MIN = 28          // fewer candles than this = zoom out
        private const val ZOOM_MAX = 80          // more candles than this = zoom in
        private const val ZOOM_TARGET = 45f
        private const val STALE_FRAME_MS = 4000L
        private const val TICK_MS = 150L
    }

    private class Pending(
        val side: Int,
        val entryPrice: Double,       // from the price axis (NaN when the axis was not readable)
        val entryPix: Float,          // candle close in chart pixels (always available)
        val balance0: Double,
        val live: Boolean,
        val expireAt: Long,           // when the trade ends
        val checkAt: Long,            // when the result is judged
        val names: List<String>,
        val slot: Long
    ) {
        var exitPrice = Double.NaN
        var exitPix = Float.NaN
        var firstJudgeAt = 0L        // when settle() first looked at this trade (balance may still be updating)
        var lowSeenAt = 0L           // when the balance first looked lower than before the trade (may just be the stake)
    }

    private val modes = listOf(
        Params(4.6f, 3, 62, "SAFE", 0.25f, true, 0.78f, 0.80f, 2,
            settleFrac = 0.15f, settleMinMs = 3000L, maxCross = 1, calmMs = 2500L, minMove = 0.22f,
            longMv = 1.1f, longCap = 1.9f, retrace = 0.18f, longCounterHtf = false,
            followMv = 0.42f, followPrev = 0.55f),
        Params(3.4f, 2, 52, "BALANCED", 0.35f, false, 0.68f, 0.70f, 3,
            settleFrac = 0.10f, settleMinMs = 2000L, maxCross = 2, calmMs = 1800L, minMove = 0.14f,
            longMv = 0.9f, longCap = 2.2f, retrace = 0.25f, longCounterHtf = false,
            followMv = 0.32f, followPrev = 0.45f),
        Params(2.5f, 2, 40, "RISKY", 0.50f, false, 0.58f, 0.60f, 4,
            settleFrac = 0.06f, settleMinMs = 1200L, maxCross = 3, calmMs = 1200L, minMove = 0.07f,
            longMv = 0.7f, longCap = 2.6f, retrace = 0.33f, longCounterHtf = true,
            followMv = 0.24f, followPrev = 0.35f)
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
    // TIME circle (opens the trade-time picker) and ZOOM circle (centre of the pinch gesture)
    private lateinit var timeView: CircleView
    private lateinit var timeLp: WindowManager.LayoutParams
    private lateinit var zoomView: CircleView
    private lateinit var zoomLp: WindowManager.LayoutParams
    private lateinit var autoTimeBtn: Button
    private lateinit var autoZoomBtn: Button
    @Volatile private var timeAuto = true
    @Volatile private var zoomAuto = true
    @Volatile private var pixMasks: List<Rect> = emptyList()   // everything of ours on screen (for candle pixels)
    @Volatile private var zoomCx = 0
    @Volatile private var zoomCy = 0
    // trade-time machine: 0 idle, 1 tap TIME circle, 2 pick preset, 3 verify, 4 close picker
    @Volatile private var ts = 0
    @Volatile private var tsAt = 0L
    @Volatile private var tsTarget = 0
    @Volatile private var tsChosen = 0
    @Volatile private var tsTries = 0
    @Volatile private var tsClose = 0
    @Volatile private var tsCloseOnly = false
    @Volatile private var lastTsStart = 0L
    @Volatile private var timeFails = 0
    @Volatile private var timeBrokenUntil = 0L
    // zoom
    @Volatile private var zoomSettleUntil = 0L
    @Volatile private var zoomPauseUntil = 0L
    @Volatile private var zoomTries = 0
    @Volatile private var zoomPrevN = 0
    @Volatile private var zoomLastOut = false
    @Volatile private var zoomInvert = false
    @Volatile private var zoomChecked = true
    @Volatile private var streakSince = 0L
    @Volatile private var mktW = 0               // wins / losses on THIS market
    @Volatile private var mktL = 0
    @Volatile private var choppySince = 0L
    @Volatile private var switchAfterLoss = false
    @Volatile private var msCycles = 0
    @Volatile private var lastResult = "-"       // shown in the title line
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
    @Volatile private var uglyAcc = 0L          // leaky meter: grows while the pattern is ugly, drains slowly when it is not
    @Volatile private var uglyAt = 0L
    @Volatile private var shortSince = 0L
    @Volatile private var observeUntil = 0L
    @Volatile private var lastScanAt = 0L
    @Volatile private var scanN = 0
    @Volatile private var scanPotSum = 0f            // market potential (long candles / long sequences) while observing
    @Volatile private var lastPot = 0f
    private val mktPot = HashMap<String, Float>()     // best potential seen per market
    @Volatile private var scanGood = 0
    @Volatile private var scanShortSum = 0f
    @Volatile private var scanSpeedSum = 0f
    @Volatile private var scanSpeedN = 0
    @Volatile private var msDir = 1                  // market list scroll direction: 1 forward, -1 back
    @Volatile private var msFlips = 0
    private val mktScore = HashMap<String, Int>()     // last observed score per market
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
            Learner.load(this)                    // strategy memory from earlier sessions (older results weigh less)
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

    private fun hdr() = "≡ PatientTrader  W$wins L$losses · $lastResult · tap=menu"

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
        timeView = CircleView(this, "TIME", Color.rgb(155, 89, 182))
        zoomView = CircleView(this, "ZOOM", Color.rgb(243, 156, 18))
        timeLp = params(dp(36), dp(36), (m.widthPixels * 0.40f).toInt(), (m.heightPixels * 0.71f).toInt())
        zoomLp = params(dp(44), dp(44), (m.widthPixels * 0.40f).toInt(), (m.heightPixels * 0.38f).toInt())
        wm.addView(timeView, timeLp)
        wm.addView(zoomView, zoomLp)
        makeDraggable(timeView, timeView, timeLp)
        makeDraggable(zoomView, zoomView, zoomLp)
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
        inputsBox.addView(row("Trade sec (0=auto pick)", secEt))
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

        // AUTO TIME / AUTO ZOOM toggles + manual pinch buttons
        autoTimeBtn = smallBtn("AUTO TIME", Color.rgb(142, 68, 173))
        autoZoomBtn = smallBtn("AUTO ZOOM", Color.rgb(211, 84, 0))
        val tgRow2 = LinearLayout(this)
        tgRow2.orientation = LinearLayout.HORIZONTAL
        for (b in listOf(autoTimeBtn, autoZoomBtn)) {
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(dp(2), dp(4), dp(2), 0)
            tgRow2.addView(b, lp)
        }
        controlsBox.addView(tgRow2)
        val zOutBtn = smallBtn("ZOOM OUT", Color.rgb(99, 110, 114))
        val zInBtn = smallBtn("ZOOM IN", Color.rgb(99, 110, 114))
        val tBtn = smallBtn("SET TIME", Color.rgb(99, 110, 114))
        val zRow = LinearLayout(this)
        zRow.orientation = LinearLayout.HORIZONTAL
        for (b in listOf(zOutBtn, zInBtn, tBtn)) {
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(dp(2), dp(4), dp(2), 0)
            zRow.addView(b, lp)
        }
        controlsBox.addView(zRow)
        zOutBtn.setOnClickListener { manualZoom(true) }
        zInBtn.setOnClickListener { manualZoom(false) }
        tBtn.setOnClickListener { manualSetTime() }
        autoTimeBtn.setOnClickListener {
            timeAuto = !timeAuto
            timeBrokenUntil = 0L
            timeFails = 0
            paintToggles()
            statusTv.text = if (timeAuto) "Auto time ON: the bot picks S15/S30/M1... per trade (needs the TIME circle on the time box)."
            else "Auto time OFF: the time set in the app / Trade sec is used."
        }
        autoZoomBtn.setOnClickListener {
            zoomAuto = !zoomAuto
            zoomTries = 0
            zoomPauseUntil = 0L
            paintToggles()
            statusTv.text = if (zoomAuto) "Auto zoom ON: pinches the chart around the ZOOM circle until $ZOOM_MIN-$ZOOM_MAX candles show."
            else "Auto zoom OFF."
        }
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
            ts = 0
            mktW = 0
            mktL = 0
            choppySince = 0L
            switchAfterLoss = false
            timeFails = 0
            timeBrokenUntil = 0L
            zoomTries = 0
            zoomPauseUntil = 0L
            zoomSettleUntil = 0L
            Gut.reset()
            Sneak.reset()
            CopyFeed.clear()
            lastSetupAt = System.currentTimeMillis()
            observeUntil = System.currentTimeMillis() + OBSERVE_MS   // watch the market first, then trade
            shortSince = 0L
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
        autoTimeBtn.text = if (timeAuto) "AUTO TIME: ON" else "AUTO TIME: OFF"
        autoTimeBtn.setBackgroundColor(if (timeAuto) Color.rgb(142, 68, 173) else Color.rgb(99, 110, 114))
        autoZoomBtn.text = if (zoomAuto) "AUTO ZOOM: ON" else "AUTO ZOOM: OFF"
        autoZoomBtn.setBackgroundColor(if (zoomAuto) Color.rgb(211, 84, 0) else Color.rgb(99, 110, 114))
    }

    private fun doStop() {
        running = false
        ms = 0
        ts = 0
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
        val pairs = listOf(
            Pair(buyView, buyLp), Pair(sellView, sellLp), Pair(mktView, mktLp),
            Pair(timeView, timeLp), Pair(zoomView, zoomLp)
        )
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
        Learner.save(this)
        mktW = 0
        mktL = 0
        choppySince = 0L
        switchAfterLoss = false
        lastResult = "-"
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
        val tag = CandleClock.tag(System.currentTimeMillis())
        ui.post { statusTv.text = "$tag $s" }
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
                val z = rect(zoomView, dp(4))
                val mk = rect(mktView, dp(4))
                val tm = rect(timeView, dp(4))
                circleRects = listOf(b, s)
                // OCR masks: not the MKT / TIME circles - they sit on text we need (market name, time value)
                masks = listOf(b, s, p, z)
                pixMasks = listOf(b, s, p, z, mk, tm)
                zoomCx = z.centerX()
                zoomCy = z.centerY()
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
            worker?.postDelayed(this, if (tradeSetting in 1..5) 50L else TICK_MS)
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
        // the order panel (Time / Amount boxes) starts ~5.5% of the screen above the time value
        val tb = si?.tradeBox
        if (tb != null && tb.top > h * 0.5f) bottom = minOf(bottom, tb.top - (h * 0.055f).toInt())
        if (bottom - top < h * 0.2f) {
            top = (h * 0.12f).toInt()
            bottom = (h * 0.75f).toInt()
        }
        return CandleReader.read(f.bytes, f.stride, 0, top, right, bottom, pixMasks)
    }

    private fun priceOf(c: List<Candle>): Double {
        val ax = info?.axis ?: return Double.NaN
        if (c.isEmpty()) return Double.NaN
        return ax.price((-c.last().close).toDouble())
    }

    private fun stopRun(msg: String) {
        running = false
        ts = 0
        ui.post {
            setCirclesTouchable(true)
            statusTv.text = msg
        }
    }

    /** Chart verdict, same for BUY and SELL: +1 = price went our way, -1 = against us, 0 = unknown/tie. */
    private fun chartVerdict(pt: Pending): Int {
        var d = Double.NaN
        var minMove = 0.0
        if (!pt.exitPrice.isNaN() && !pt.entryPrice.isNaN()) d = (pt.exitPrice - pt.entryPrice) * pt.side
        else if (!pt.exitPix.isNaN()) {
            d = ((pt.exitPix - pt.entryPix) * pt.side).toDouble()
            minMove = 0.5
        }
        if (d.isNaN()) return 0
        return if (d > minMove) 1 else if (d < -minMove) -1 else 0
    }

    private fun settle(pt: Pending, candles: List<Candle>) {
        val nowMs = System.currentTimeMillis()
        if (pt.firstJudgeAt == 0L) pt.firstJudgeAt = nowMs
        var res = 0
        var detail = ""
        val chart = chartVerdict(pt)
        // 1) LIVE: the balance is the truth once it has changed (same rule for BUY and SELL)
        if (pt.live) {
            val b = info?.balance ?: -1.0
            // a balance that jumped by more than half is an OCR misread: ignore it, the chart decides
            if (b > 0 && pt.balance0 > 0 && Math.abs(b - pt.balance0) <= 0.5 * pt.balance0) {
                val diff = b - pt.balance0
                if (diff > 0.005) {
                    res = 1
                    detail = String.format("%+.2f bal", diff)
                } else if (diff < -0.005) {
                    // The stake leaves the balance when the trade opens and the payout of a WIN lands a moment
                    // after it ends. A lower balance is a LOSS only when the chart agrees, or when it stays lower.
                    if (pt.lowSeenAt == 0L) pt.lowSeenAt = nowMs
                    val waited = nowMs - pt.firstJudgeAt
                    val stayed = nowMs - pt.lowSeenAt >= 2500L
                    if (chart < 0 || (chart == 0 && stayed) || waited >= 8000L && chart <= 0) {
                        res = -1
                        detail = String.format("%+.2f bal", diff)
                    } else if (chart > 0 && waited >= 6000L) {
                        res = 1                      // still no payout after waiting, chart clearly won
                        detail = "chart (balance late)"
                    } else {
                        return                       // payout may still be on its way: look again next tick
                    }
                }
                if (!detail.startsWith("chart")) balance = b
            }
        }
        pending = null
        // 2) balance hidden / unchanged: judge by the chart, entry price vs the price at expiry
        //    (win = price moved the way we traded: BUY up, SELL down)
        if (res == 0) {
            res = chart
            if (chart != 0 || !pt.exitPrice.isNaN() || !pt.exitPix.isNaN()) detail = if (pt.live) "chart" else "paper"
        }
        if (pt.slot == slotId) {
            if (res < 0) slotLost = true
            if (res > 0) slotWon = true
        }
        if (res > 0) {
            wins++
            mktW++
            lossStreak = 0
            bump = (bump - 0.2f).coerceAtLeast(0f)
            Learner.record(pt.names, true)
            Learner.save(this)
        } else if (res < 0) {
            losses++
            mktL++
            lossStreak++
            bump = (bump + 0.35f).coerceAtMost(1.05f)
            Learner.record(pt.names, false)
            Learner.save(this)
            // a disciplined trader takes a breath after a loss
            cooldownUntil = maxOf(cooldownUntil, System.currentTimeMillis() + 3000L)
            // losing on this market: do not hesitate, change it
            if (mktL >= 2 && mktL > mktW) switchAfterLoss = true
            else if (lossStreak >= 2) switchAfterLoss = true
            else if (Sneak.choppy(candles) != null) switchAfterLoss = true
            else if (Rhythm.ugly(candles.dropLast(1)).ugly) switchAfterLoss = true
        }
        val nm = if (pt.side > 0) "BUY" else "SELL"
        val word = if (res > 0) "WIN" else if (res < 0) "LOSS" else "TIE/?"
        lastAct = "$word $nm"
        lastResult = "$word $nm"
        say("$word $nm $detail  W$wins L$losses")

        if (losses >= lossLimit) {
            buzz()
            stopRun("LOSS LIMIT reached ($lossLimit). W$wins L$losses - press RESET to go again.")
        }
    }

    /** Switches market by itself when AUTO MKT is on and the accessibility service works; otherwise stops and asks you. */
    private fun changeMarket(why: String) {
        uglyAcc = 0L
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
        if (cur != null) {
            mktPot[cur] = maxOf(mktPot[cur] ?: 0f, lastPot)
            badMarkets[cur] = now + banFor(lastPot)
        }
        triedNow.clear()
        msTries = 0
        msScrolls = 0
        msSwitches = 0
        msCycles = 0
        msRetap = 0
        msListSig = ""
        msDir = 1
        msFlips = 0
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
                        // end of the list: turn around; after a full sweep forget the rejects and scan again
                        msDir = -msDir
                        msScrolls = 0
                        msListSig = ""
                        msFlips++
                        if (msFlips >= 3) {
                            msFlips = 0
                            badMarkets.clear()
                            triedNow.clear()
                            msCycles++
                            msAt = now + 4000L
                            say("No good market yet - starting the scan cycle again (#$msCycles)...")
                            return
                        }
                    }
                    msListSig = sig
                    msScrolls++
                    val x = f.w / 2f
                    if (msDir > 0) TapService.swipe(x, rows.last().cy.toFloat(), x, rows.first().cy.toFloat(), 500L)
                    else TapService.swipe(x, rows.first().cy.toFloat(), x, rows.last().cy.toFloat(), 500L)
                    msAt = now + 1000L
                    say("Scrolling the market list ($msScrolls)...")
                    return
                }
                // payout first; among similar payouts prefer markets that looked lively last time
                val pick = ok.sortedByDescending { it.payout + (mktScore[it.name] ?: 50) / 5.0 + (mktPot[it.name] ?: 0f) * 6.0 }.first()
                msFlips = 0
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
                Sneak.reset()
                CopyFeed.clear()
                poorSince = 0L
                riskySince = 0L
                noCandlesSince = 0L
                shortSince = 0L
                lastOcrAt = 0L
                scanN = 0
                scanPotSum = 0f
                lastPot = 0f
                scanGood = 0
                scanShortSum = 0f
                scanSpeedSum = 0f
                scanSpeedN = 0
                lastScanAt = 0L
                msEvalStart = now
                msGoodSince = 0L
                msBadSince = 0L
                ms = 4
            }
            4 -> evalMarket(f, fresh, now)
        }
    }

    /** A rejected market that showed long candles / long sequences is looked at again sooner (1 min, not 4). */
    private fun banFor(pot: Float): Long = if (pot >= 0.45f) BAD_MARKET_MS / 4 else BAD_MARKET_MS

    private fun rejectNew(pair: String?, now: Long) {
        val nm = pair ?: msNew
        if (nm != null) {
            mktPot[nm] = maxOf(mktPot[nm] ?: 0f, lastPot)
            badMarkets[nm] = now + banFor(lastPot)
        }
        msSwitches++
        if (msSwitches >= MAX_SWITCHES) {
            // keep hunting forever: forget the rejects and run the whole cycle again, markets keep moving
            msCycles++
            badMarkets.clear()
            triedNow.clear()
            msSwitches = 0
            say("Scan cycle #$msCycles done - nothing good yet, scanning again...")
        }
        ms = 1
        msTries = 0
        msScrolls = 0
        msRetap = 0
        msListSig = ""
        msAt = now
        msOldPair = nm
        say("${nm ?: "Market"} rejected - trying the next one...")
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
        var scanReject: String? = null
        if (candles.size >= MIN_CANDLES) {
            val q = MarketQuality.assess(candles)
            lastQuality = q.score
            Sneak.observe(now, candles.last().close)
            val chopNew = Sneak.choppy(candles)
            val sc = MarketScan.look(candles, now)
            // long candles / runs of long candles = a market with potential: keep it instead of calling it slow
            val pot = Potential.look(candles)
            lastPot = pot.score
            val scWhy = if (pot.strong) null else sc.reason
            val ugNew = Rhythm.ugly(candles.dropLast(1))
            val good = !q.block && q.score >= modes[modeIdx].minQuality + 6 && chopNew == null && scWhy == null &&
                !ugNew.ugly
            if (now - lastScanAt >= 400L) {            // one sample every ~0.4 s
                lastScanAt = now
                scanN++
                scanPotSum += pot.score
                if (good) scanGood++
                scanShortSum += sc.shortShare
                if (sc.speed >= 0f) {
                    scanSpeedSum += sc.speed
                    scanSpeedN++
                }
            }
            if (good) {
                if (msGoodSince == 0L) msGoodSince = now
                msBadSince = 0L
            } else {
                msGoodSince = 0L
                if (msBadSince == 0L) msBadSince = now
                scanReject = scWhy ?: chopNew ?: (if (ugNew.ugly) "ugly pattern (${ugNew.tag})" else q.reason)
            }
            val watched = now - msEvalStart
            val goodShare = if (scanN > 0) scanGood / scanN.toFloat() else 0f
            val avgShort = if (scanN > 0) scanShortSum / scanN else 1f
            val avgPot = if (scanN > 0) scanPotSum / scanN else 0f
            val hasPot = avgPot >= 0.5f                 // potential seen in most of the samples
            // decide only after watching the candles and the speed for OBSERVE_MS, never at first sight
            if (watched >= OBSERVE_MS && scanN >= 8 && msGoodSince != 0L && now - msGoodSince >= 3000L &&
                goodShare >= (if (hasPot) 0.6f else 0.7f) && (avgShort < 0.5f || hasPot) && !(po in 1 until MIN_PAYOUT)
            ) {
                val nm = si.pair ?: msNew ?: "?"
                mktScore[nm] = (goodShare * 100f).toInt()
                mktPot[nm] = maxOf(mktPot[nm] ?: 0f, avgPot)
                ms = 0
                msSwitches = 0
                mktW = 0
                mktL = 0
                choppySince = 0L
                shortSince = 0L
                observeUntil = 0L
                uglyAcc = 0L
                switchAfterLoss = false
                lastAct = "MKT $nm"
                lastSetupAt = now
                poorSince = 0L
                riskySince = 0L
                noCandlesSince = 0L
                streak = 0
                lastSide = 0
                cooldownUntil = 0L
                val spd = if (scanSpeedN > 0) String.format("%.2f", scanSpeedSum / scanSpeedN) else "?"
                say("Market changed to $nm (Q${q.score}, ${(goodShare * 100).toInt()}% clean, speed $spd ATR/3s${if (hasPot) ", POTENTIAL ${"%.2f".format(avgPot)}" else ""}). Trading resumes.")
                return
            }
            if (watched >= OBSERVE_MS && scanN >= 8 && goodShare < (if (hasPot) 0.6f else 0.7f)) {
                val nm = si.pair ?: msNew
                if (nm != null) mktScore[nm] = (goodShare * 100f).toInt()
                scanReject = scanReject ?: "only ${(goodShare * 100).toInt()}% clean while watching"
                rejectNew(si.pair, now)
                return
            }
        }
        val bad = (msBadSince != 0L && now - msBadSince >= 4000L) ||
            now - msEvalStart > EVAL_MS || (po in 1 until MIN_PAYOUT)
        if (bad) {
            if (scanReject != null) say("${si.pair ?: msNew ?: "Market"}: $scanReject")
            val nm = si.pair ?: msNew
            if (nm != null) mktScore[nm] = 0
            rejectNew(si.pair, now)
        } else {
            val left = ((OBSERVE_MS - (now - msEvalStart)).coerceAtLeast(0L)) / 1000
            say("Observing ${si.pair ?: msNew ?: "new market"} (Q${lastQuality}) - candles + speed, ${left}s...")
        }
    }

    // ---------------------------------------------------------------- trade time (TIME circle)

    private val presets = intArrayOf(3, 15, 30, 60, 180, 300, 1800, 3600, 14400)

    private fun snap(sec: Int): Int {
        var best = presets[0]
        var bd = Double.MAX_VALUE
        for (p in presets) {
            val d = Math.abs(Math.log(sec.coerceAtLeast(1).toDouble() / p))
            if (d < bd) {
                bd = d
                best = p
            }
        }
        return best
    }

    private fun fmtSec(sec: Int): String = when {
        sec < 60 -> "S$sec"
        sec < 3600 -> "M${sec / 60}"
        else -> "H${sec / 3600}"
    }

    /** Trade time that fits the decision: instinct = short, trend ride = longer, classic setup = one candle. */
    private fun wantFor(d: Decision?, tf: Int): Int {
        if (tradeSetting > 0) return snap(tradeSetting)
        val raw = when {
            d == null -> tf.toDouble()
            d.names.contains("Gut sneak") -> tf * 0.75
            d.gut -> tf * 0.5
            d.ride -> tf * 1.5
            else -> tf.toDouble()
        }
        return snap(Math.round(raw).toInt().coerceIn(15, 300))
    }

    private fun timeAutoOk(now: Long): Boolean = timeAuto && !demo && TapService.ready() && now >= timeBrokenUntil

    /** The trade time this decision is judged and result-checked with. */
    private fun tsecFor(d: Decision?, tf: Int, now: Long): Int =
        if (timeAuto && (demo || timeAutoOk(now))) wantFor(d, tf) else tradeSecs()

    private fun startTimeSet(want: Int, now: Long) {
        ts = 1
        tsAt = now
        tsTarget = want
        tsChosen = 0
        tsTries = 0
        tsClose = 0
        tsCloseOnly = false
        lastTsStart = now
        streak = 0
        lastSide = 0
        say("Setting trade time ${fmtSec(want)}...")
    }

    private fun startPickerClose(now: Long) {
        ts = 4
        tsAt = now
        tsClose = 0
        tsCloseOnly = true
        tsChosen = 0
        say("Closing the trade-time picker...")
    }

    private fun timeFail(msg: String, now: Long) {
        ts = 0
        timeFails++
        if (timeFails >= 2) {
            timeBrokenUntil = now + 300000L
            say("TIME circle not working ($msg). Using the time shown in the app for 5 min - put the TIME circle on the time box, then STOP/START.")
        } else {
            say("Trade time not set: $msg (retrying later)")
        }
    }

    private fun frameReady(f: Frame, now: Long) = now >= tsAt && (f.ts >= tsAt || now >= tsAt + 2000L)

    private fun timeStep(f: Frame, now: Long) {
        when (ts) {
            1 -> {
                if (now < tsAt) return
                tapCircle(timeView)
                ts = 2
                tsAt = now + 800L
            }
            2 -> {
                if (!frameReady(f, now)) return
                readScreen(f, false)
                val si = info ?: return
                if (!si.pickerOpen) {
                    tsTries++
                    if (tsTries >= 3) {
                        timeFail("the picker did not open", now)
                        return
                    }
                    ts = 1
                    tsAt = now + 150L
                    return
                }
                var key = tsTarget
                if (si.chips[key] == null) {
                    key = si.chips.keys.minByOrNull { Math.abs(Math.log(it.toDouble() / tsTarget)) } ?: run {
                        timeFail("no time buttons found", now)
                        return
                    }
                }
                val box = si.chips[key]!!
                tsChosen = key
                TapService.tap(box.centerX().toFloat(), box.centerY().toFloat())
                ts = 3
                tsAt = now + 800L
            }
            3 -> {
                if (!frameReady(f, now)) return
                readScreen(f, false)
                val si = info ?: return
                val shown = si.tradeSec
                if (shown > 0 && shown != tsChosen) {
                    tsTries++
                    if (tsTries >= 3) {
                        timeFail("the box shows ${shown}s, wanted ${tsChosen}s", now)
                        return
                    }
                    ts = 2
                    tsAt = now
                    return
                }
                autoTradeSec = tsChosen          // verified, or the box is hidden under the circle: trust the tap
                timeFails = 0
                ts = 4
                tsAt = now
                tsClose = 0
            }
            4 -> {
                if (!frameReady(f, now)) return
                readScreen(f, false)
                val si = info ?: return
                if (!si.pickerOpen) {
                    ts = 0
                    if (tsCloseOnly) say("Picker closed.") else say("Trade time ${fmtSec(tsChosen)} set")
                    return
                }
                when (tsClose) {
                    0 -> tapCircle(timeView)
                    1 -> TapService.tap(f.w * 0.5f, f.h * 0.30f)
                    2 -> TapService.tap(f.w * 0.5f, f.h * 0.22f)
                    else -> {
                        timeFail("could not close the picker", now)
                        return
                    }
                }
                tsClose++
                tsAt = now + 800L
            }
        }
    }

    // ---------------------------------------------------------------- zoom (ZOOM circle = pinch centre)

    private fun doPinch(out: Boolean, ratio: Float): Boolean {
        val cx = zoomCx.toFloat()
        val cy = zoomCy.toFloat()
        val a = minOf(dp(110).toFloat(), cx - 24f, capW - 24f - cx).coerceAtLeast(dp(40).toFloat())
        val r = ratio.coerceIn(1.3f, 2.6f)
        val small = maxOf(dp(16).toFloat(), a / r)
        val together = out != zoomInvert        // fingers together = zoom out (unless this chart is inverted)
        return if (together) TapService.pinch(cx, cy, a, small, 380L) else TapService.pinch(cx, cy, small, a, 380L)
    }

    /** True while a pinch is under way / settling: no trading in that time. */
    private fun autoZoom(n: Int, pitch: Float, now: Long): Boolean {
        if (!zoomAuto || !TapService.ready()) return false
        if (!zoomChecked && now >= zoomSettleUntil) {
            zoomChecked = true
            if (zoomPrevN > 0 && n > 0) {
                val grew = n > zoomPrevN * 1.12f
                val shrank = n < zoomPrevN * 0.88f
                if ((zoomLastOut && shrank) || (!zoomLastOut && grew)) {
                    zoomInvert = !zoomInvert
                    say("Pinch went the wrong way - direction flipped for this chart.")
                }
            }
        }
        if (now < zoomSettleUntil) return true
        if (now < zoomPauseUntil || n <= 0) return false
        val tooFew = n < ZOOM_MIN
        val tooMany = n > ZOOM_MAX || (pitch in 0.5f..5.5f)
        if (!tooFew && !tooMany) {
            zoomTries = 0
            return false
        }
        if (zoomTries >= 4) {
            zoomTries = 0
            zoomPauseUntil = now + 30000L
            say("Zoom: could not reach a good level, leaving it ($n candles).")
            return false
        }
        zoomTries++
        val out = tooFew
        val ratio = if (out) ZOOM_TARGET / n else n / ZOOM_TARGET
        if (!doPinch(out, ratio)) return false
        zoomPrevN = n
        zoomLastOut = out
        zoomChecked = false
        zoomSettleUntil = now + 1500L
        say("Zoom ${if (out) "OUT" else "IN"} ($n candles now, want $ZOOM_MIN-$ZOOM_MAX)...")
        return true
    }

    /** Lets a gesture pass through our own circles while the bot is stopped. */
    private fun passThrough(block: () -> Unit) {
        val wasRunning = running
        if (!wasRunning) setCirclesTouchable(false)
        block()
        if (!wasRunning) ui.postDelayed({ if (!running) setCirclesTouchable(true) }, 900L)
    }

    private fun manualZoom(out: Boolean) {
        if (!TapService.ready()) {
            statusTv.text = "Zoom needs the accessibility service ON (Settings > Accessibility > PatientTrader)."
            return
        }
        zoomPrevN = 0
        passThrough { ui.postDelayed({ doPinch(out, 1.7f) }, 250L) }
        statusTv.text = "Pinch ${if (out) "OUT (more candles)" else "IN (fewer candles)"} around the ZOOM circle."
    }

    private fun manualSetTime() {
        if (!TapService.ready()) {
            statusTv.text = "Needs the accessibility service ON."
            return
        }
        if (running) {
            statusTv.text = "Press STOP first (the bot sets the time by itself while running)."
            return
        }
        val want = wantFor(null, CandleClock.tfSec)
        setCirclesTouchable(false)          // taps must pass through our circles
        ui.postDelayed({
            startTimeSet(want, System.currentTimeMillis())
            manualTimeLoop()
        }, 250L)
    }

    private fun manualTimeLoop() {
        worker?.postDelayed({
            if (running) {
                ts = 0
                return@postDelayed
            }
            if (ts == 0) {
                ui.post { if (!running) setCirclesTouchable(true) }
                return@postDelayed
            }
            val f = grab()
            if (f != null) {
                try {
                    timeStep(f, System.currentTimeMillis())
                } catch (_: Throwable) {
                    ts = 0
                }
            }
            manualTimeLoop()
        }, 200L)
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
        val intoD = CandleClock.into(System.currentTimeMillis()) / 100 / 10.0
        val clk = if (CandleClock.lastClockSec >= 0) " clk ${CandleClock.lastClockText}" else ""
        val cdn = if (CandleClock.lastCountdown >= 0) " cd${CandleClock.lastCountdown}s" else ""
        val dr = CandleClock.driftMs?.let { " Δ${String.format("%+.1f", it / 1000.0)}s" } ?: ""
        val exp = if (autoTradeSec > 0) " | exp ${fmtSec(autoTradeSec)}" else ""
        val t = "TF ${tf}s [${CandleClock.source}, $sync] candle ${intoD}s$clk$cdn$dr | $mk$po$exp | Q$lastQuality | W$wins L$losses$bal$strict$last"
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

        // ---- setting the trade time: nothing else happens until the picker is done and closed ----
        if (ts != 0) {
            timeStep(f, now)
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

        // ---- what is on the screen right now? the chart may be covered ----
        if (si != null && si.pickerOpen) {
            if (!demo && TapService.ready() && pending == null) {
                startPickerClose(now)
            } else {
                say("Trade-time picker is covering the chart - close it (or wait for the trade to end).")
            }
            return
        }
        if (si != null && ms == 0 && listRows(si, f.h).size >= 3) {
            say("Market list is open - waiting for the chart.")
            return
        }

        val candles = readCandles(f, si)
        lastPitch = CandleReader.pitch(candles)

        // ---- result of the previous trade ----
        val pt = pending
        if (pt != null && pt.exitPix.isNaN() && now >= pt.expireAt && candles.isNotEmpty()) {
            pt.exitPix = candles.last().close          // the price at the moment the trade ended
            pt.exitPrice = priceOf(candles)
        }
        if (pt != null && now >= pt.checkAt) settle(pt, candles)
        if (running && switchAfterLoss && pending == null) {
            switchAfterLoss = false
            changeMarket("lost $mktL on this market (W$mktW L$mktL)")
            return
        }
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

        // ---- frames must be live: never decide on an old picture ----
        if (now - f.ts > STALE_FRAME_MS) {
            streak = 0
            lastSide = 0
            say("Screen frame is ${(now - f.ts) / 1000}s old - waiting for a live picture.")
            return
        }

        // ---- zoom the chart until enough candles are readable (pinch around the ZOOM circle) ----
        if (pending == null && !inWin && streak == 0) {
            if (autoZoom(candles.size, lastPitch, now)) return
        } else if (now < zoomSettleUntil) {
            return
        }

        // ---- pre-set the usual trade time between candles so a trade never waits for the picker ----
        if (timeAutoOk(now) && pending == null && now >= cooldownUntil && CandleClock.synced && !inWin &&
            tf >= 20 && now - lastTsStart > 8000L
        ) {
            val into0 = CandleClock.into(now)
            val classic = wantFor(null, tf)
            if (into0 > entryEndMs(tf) + 1500L && into0 < tf * 1000L - 4500L && autoTradeSec != classic) {
                startTimeSet(classic, now)
                return
            }
        }

        val slotNow = CandleClock.slot(now)
        if (slotNow != slotId) {
            slotId = slotNow
            slotTrades = 0
            slotSide = 0
            slotLost = false
            slotWon = false
        }
        Gut.observe(slotNow, now, candles.last().close)
        Forming.observe(slotNow, now, candles.last(), Ind.atr(candles.dropLast(1), 14), lastPitch)
        Sneak.observe(now, candles.last().close)
        val prm = modes[modeIdx]
        val tsec0 = tsecFor(null, tf, now)
        val base = Strategy.decide(candles, prm, bump)
        // gut (always on): judges the live candle now; picky after losses and for long trade times
        var d = Gut.feel(candles, base, prm, bump, now, lossStreak, tsec0)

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

        // ---- going back and forth? no entries, and leave if it stays that way ----
        val chop = Sneak.choppy(candles)
        val humanRead = HumanIntel.assess(candles)
        if (chop != null && humanRead.regime != HumanIntel.Regime.TRENDING) {
            if (choppySince == 0L) choppySince = now
            if (d.side != 0) d = Decision(0, "WAIT market going back and forth: $chop", d.quality)
        } else {
            choppySince = 0L
        }
        // ---- many short candles / market too slow? no entries, and leave quickly ----
        val scan = MarketScan.look(candles, now)
        val pot = Potential.look(candles)
        lastPot = pot.score
        // a market printing long candles / long sequences has potential: do not call it slow or short-candled
        val scanWhy = if (pot.strong) null else scan.reason
        if (scanWhy != null) {
            if (shortSince == 0L) shortSince = now
        } else {
            shortSince = 0L
        }
        // ---- sneak in when candles run consistently one way; ultra-fast for 3 s style trades ----
        val q0 = d.quality
        if (scanWhy != null) {
            d = Decision(0, "WAIT $scanWhy", q0)
        } else if (tradeSetting in 1..5) {
            val u = Sneak.ultra(candles, prm, bump, now, lossStreak, q0)
            d = u ?: Decision(0, "FAST ${tradeSetting}s: waiting for a clean push (${chop ?: d.reason})", q0)
        } else if (d.side == 0) {
            val sn = Sneak.trend(candles, prm, bump, now, lossStreak, q0)
            if (sn != null) d = sn
        }
        // long sequence running in a market that trends in bursts: ride it
        if (d.side == 0 && scanWhy == null && tradeSetting !in 1..5) {
            val sr = Potential.entry(candles, prm, bump, now, lossStreak, q0)
            if (sr != null) d = sr
        }

        // only short candles going nowhere: skip this entry, but never change the market because of it
        if (d.side != 0 && candles.size > MIN_CANDLES) {
            val rc = Rhythm.chop(candles.dropLast(1), Ind.atr(candles.dropLast(1), 14))
            if (rc.chop) d = Decision(0, "WAIT only short candles going nowhere (${rc.tag})", d.quality)
        }
        // no entry against a big run before a real reversal shows (the bounce in the tail of a run is noise)
        if (d.side != 0) {
            val cr = Rhythm.counterRun(candles.dropLast(1), d.side)
            if (cr != null) d = Decision(0, "WAIT $cr", d.quality)
        }
        // ugly / unstable / risky pattern: a leaky meter (flicker does not reset it) decides when to leave
        val ugNow = Rhythm.ugly(candles.dropLast(1))
        val uglyDt = if (uglyAt == 0L) 0L else (now - uglyAt).coerceIn(0L, 1000L)
        uglyAt = now
        if (ugNow.ugly || d.quality in 1..30 || chop != null) uglyAcc += uglyDt
        else uglyAcc = (uglyAcc - uglyDt / 2).coerceAtLeast(0L)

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
            // a market with potential gets 3x longer to deliver a setup before we give up on it
            val noSetupMs = if (pot.score >= 0.5f && !pot.spike) NO_SETUP_MS * 3 else NO_SETUP_MS
            val why = when {
                shortSince != 0L && now - shortSince >= (if (mktL > 0) SHORT_FOR_MS / 2 else SHORT_FOR_MS) ->
                    scanWhy ?: "many short candles"
                choppySince != 0L && now - choppySince >= (if (mktL > 0) CHOP_FOR_MS / 2 else CHOP_FOR_MS) ->
                    "market going back and forth ($chop)"
                uglyAcc >= (if (mktL > 0) UGLY_FOR_MS / 2 else UGLY_FOR_MS) ->
                    "pattern ugly / unstable (${if (ugNow.ugly) ugNow.tag else chop ?: d.reason})"
                riskySince != 0L && now - riskySince >= RISKY_FOR_MS -> "market is very risky (spikes / flat / chop)"
                poorSince != 0L && now - poorSince >= POOR_FOR_MS -> "candles are poor"
                now - lastSetupAt >= noSetupMs -> "no setups for ${noSetupMs / 1000}s"
                po in 1 until MIN_PAYOUT -> "payout only ${po}%"
                else -> null
            }
            if (why != null) {
                changeMarket(why)
                return
            }
        }

        // ---- never decide at first sight of a market: watch the candles and the speed first ----
        if (now < observeUntil) {
            streak = 0
            lastSide = 0
            say("Analyzing market first (candles + speed), ${(observeUntil - now) / 1000}s... ${d.reason}")
            return
        }

        if (d.side == 0) {
            streak = 0
            lastSide = 0
            say("WAIT: ${d.reason} [${candles.size} candles]${if (pot.score >= 0.3f) " " + pot.tag() else ""}")
            return
        }

        val name = if (d.side > 0) "BUY" else "SELL"
        val tfMs = tf * 1000L
        val tsec = tsecFor(d, tf, now)
        val tsMs = tsec * 1000L
        val into = CandleClock.into(now)
        // entry window: live decisions may fire any time in the candle, but only while enough of the
        // candle is left for the trade time (so the live read is still valid when the trade runs)
        val ultra = d.names.contains("Gut ultra")
        val lo = if (ultra) 250L else if (d.gut) 1000L else if (d.ride) 1500L else 300L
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
            streakSince = now
        }
        // confirmation is measured in time, not ticks, so a faster loop does not make it less careful
        val isGut = d.names.any { it.startsWith("Gut") }
        val needMs = if (ultra) 150L else (if (isGut) 350L else 450L) + (1 - modeIdx) * 150L
        if (streak < 2 || now - streakSince < needMs) {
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
        // trade time must match this decision before the tap (LIVE + AUTO TIME)
        if (timeAutoOk(now) && autoTradeSec != tsec) {
            if (hi - into < 3000L) {
                say("$name setup: not enough candle left to change the time to ${fmtSec(tsec)} - skipped")
                return
            }
            startTimeSet(tsec, now)
            return
        }
        tradesDone++
        lastTradeSlot = slot
        slotTrades++
        slotSide = d.side
        slotWon = false
        if (d.names.contains("Copy")) CopyFeed.current(now, si?.pair)?.let { CopyFeed.consume(it) }
        val fastTrade = tsec <= 5
        cooldownUntil = now + tsMs + (if (fastTrade) 700L else 1500L)
        streak = 0
        lastSide = 0
        val count = tradesDone
        val expireAt = now + tsMs + 400L          // tap latency
        val checkAt = expireAt + 2200L            // let the balance update before judging

        if (demo) {
            // signal only: price the entry from this same frame so the signal can be paper-scored
            readScreen(f, fresh)
            pending = Pending(d.side, priceOf(candles), candles.last().close, -1.0, false, expireAt, checkAt, d.names, slot)
            say("SIGNAL $name #$count (no tap) - ${d.reason}")
            return
        }
        pending = Pending(d.side, priceOf(candles), candles.last().close, balance, true, expireAt, checkAt, d.names, slot)
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(now)) +
            " @" + (into / 1000) + "s/" + tf + "s"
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
        try { wm.removeView(timeView) } catch (_: Throwable) {}
        try { wm.removeView(zoomView) } catch (_: Throwable) {}
        CopyFeed.stop()
        try { vDisplay?.release() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        try { projection?.stop() } catch (_: Throwable) {}
        super.onDestroy()
    }
}
