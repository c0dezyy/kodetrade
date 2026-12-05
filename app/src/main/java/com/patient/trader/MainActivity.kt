package com.patient.trader

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val reqCapture = 1001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(pad, pad, pad, pad)

        val info = TextView(this)
        info.textSize = 15f
        info.text = "PatientTrader setup - do these in order:\n\n" +
            "1) Allow drawing over other apps.\n" +
            "2) Turn on the PatientTrader accessibility service (needed for auto tap). " +
            "If Android says 'restricted setting', open Settings > Apps > PatientTrader > menu > Allow restricted settings.\n" +
            "3) Tap Start overlay, accept screen capture, then open your trading app.\n" +
            "4) Drag the BUY circle onto the Buy button and the SELL circle onto the Sell button.\n" +
            "   Drag TIME (purple) onto the clock icon of the Time box and ZOOM (orange) to the middle of the chart.\n" +
            "5) Set Loss limit and (optional) Trade sec, pick SAFE, BALANCED or RISKY. Press START. " +
            "It begins in DEMO (signals only). Tap DEMO to switch to LIVE. HIDE shrinks the panel.\n" +
            "6) Candle timeframe is read from the screen. Trade sec 0 = read from the screen too. " +
            "When the market is bad the bot stops and says CHANGE MARKET - change it yourself, then press START.\n\n"
        root.addView(info)

        fun add(text: String, action: () -> Unit) {
            val b = Button(this)
            b.text = text
            b.setOnClickListener { action() }
            root.addView(b)
        }

        add("1. Allow draw over other apps") {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
        add("2. Open Accessibility settings") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        add("3. Start overlay") {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Do step 1 first", Toast.LENGTH_LONG).show()
            } else {
                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
            }
        }
        add("Stop overlay") {
            stopService(Intent(this, OverlayService::class.java))
        }

        val sv = ScrollView(this)
        sv.addView(root)
        setContentView(sv)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqCapture) {
            if (resultCode == RESULT_OK && data != null) {
                val i = Intent(this, OverlayService::class.java)
                i.putExtra("code", resultCode)
                i.putExtra("data", data)
                startForegroundService(i)
                Toast.makeText(this, "Overlay started. Open Pocket Option now.", Toast.LENGTH_LONG).show()
                moveTaskToBack(true)
            } else {
                Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_LONG).show()
            }
        }
    }
}
