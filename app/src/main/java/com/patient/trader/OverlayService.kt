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

internal class Frame(val bytes: ByteArray, val w: Int, val h: Int, val stride: Int)

class OverlayService : Service() {

    companion object {
        private const val MAX_TRADES = 10   // per START press
    }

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

    @Volatile private var running = false
    @Volatile private var demo = true
    @Volatile private var tfSec = 60
    @Volatile private var tradeSec = 60
    @Volatile private var masks: List<Rect> = emptyList()
    @Volatile private var circleRects: List<Rect> = emptyList()
    @Volatile private var tradesDone = 0
    @Volatile private var streak = 0
    @Volatile private var lastSide = 0
    @Volatile private var lastTradeSlot = -1L
    @Volatile private var cooldownUntil = 0L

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
                lastFrame = Frame(bytes, img.width, img.height, p.rowStride)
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
        l.addView(t, LinearLayout.LayoutParams(dp(105), LinearLayout.LayoutParams.WRAP_CONTENT))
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

        tfEt = numberField("60")
        tradeEt = numberField("60")
        panel.addView(row("Candle TF (sec)", tfEt))
        panel.addView(row("Trade time (sec)", tradeEt))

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

        statusTv = TextView(this)
        statusTv.text = "Stopped. Place circles on BUY / SELL, then START."
        statusTv.textSize = 11f
        statusTv.setTextColor(Color.rgb(241, 196, 15))
        statusTv.maxWidth = dp(230)
        panel.addView(statusTv)

        startBtn.setOnClickListener {
            tfSec = (tfEt.text.toString().toIntOrNull() ?: 60).coerceIn(5, 3600)
            tradeSec = (tradeEt.text.toString().toIntOrNull() ?: 60).coerceIn(5, 3600)
            tradesDone = 0
            streak = 0
            lastSide = 0
            lastTradeSlot = -1L
            cooldownUntil = 0L
            running = true
            setCirclesTouchable(false)
            statusTv.text = "Running (${if (demo) "DEMO" else "LIVE"}) TF ${tfSec}s ..."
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
            worker?.postDelayed(this, 1000)
        }
    }

    private fun step() {
        ensureCapture()
        val f = grab()
        if (f == null) {
            say("Waiting for screen frames...")
            return
        }
        val w = f.w
        val h = f.h
        val top = (h * 0.12f).toInt()
        val bottom = (h * 0.75f).toInt()
        var right = (w * 0.88f).toInt()
        for (r in circleRects) {
            if (r.centerY() in top..bottom) right = minOf(right, r.left - 20)
        }
        if (right < (w * 0.3f).toInt()) right = (w * 0.88f).toInt()

        val candles = CandleReader.read(f.bytes, f.stride, 0, top, right, bottom, masks)
        if (candles.isEmpty()) {
            streak = 0
            lastSide = 0
            say("No candles found. Show the chart (screen may be protected).")
            return
        }

        val d = Strategy.decide(candles)
        if (d.side == 0) {
            streak = 0
            lastSide = 0
            say("WAIT: ${d.reason} [${candles.size} candles]")
            return
        }

        val name = if (d.side > 0) "BUY" else "SELL"
        val now = System.currentTimeMillis() / 1000
        val tf = tfSec.toLong()
        val slot = now / tf
        val into = now % tf
        val lo = maxOf(2L, tf / 20)
        val hi = maxOf(lo + 3, tf / 5)
        if (into < lo || into > hi) {
            streak = 0
            lastSide = 0
            say("$name setup seen - waiting for next candle open. ${d.reason}")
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
        if (slot == lastTradeSlot) return
        if (now < cooldownUntil) {
            say("Cooldown until trade ends...")
            return
        }
        if (tradesDone >= MAX_TRADES) {
            running = false
            ui.post {
                setCirclesTouchable(true)
                statusTv.text = "Session limit ($MAX_TRADES trades) reached. Stopped."
            }
            return
        }

        tradesDone++
        lastTradeSlot = slot
        cooldownUntil = now + tradeSec + 2
        streak = 0
        lastSide = 0
        val count = tradesDone

        if (demo) {
            say("DEMO $name #$count (no tap) - ${d.reason}")
            return
        }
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
