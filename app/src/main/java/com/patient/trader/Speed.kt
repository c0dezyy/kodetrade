package com.patient.trader

import kotlin.math.abs

/**
 * Speed detection. Reads how fast price is moving right now at three time scales (0.4 s, 1.2 s, 3 s),
 * whether it is speeding up or slowing down (acceleration), and how fast the forming candle is growing
 * compared with how much of the candle has passed (pace).
 *
 * States:
 *  SURGE  - fast and still accelerating in one direction
 *  STEADY - moving one way at a normal pace
 *  STALL  - was moving, now slowing down (the push is running out)
 *  TURN   - the last 0.4 s moved against the 1.2 s direction (reversing)
 *  DEAD   - price is barely moving
 *  NONE   - not enough live data yet
 *
 * Speeds are in ATR per second, signed (+ = price going up).
 */
object Speed {

    class Read(
        val a400: Float,
        val a1200: Float,
        val a3000: Float,
        val dir: Int,            // direction of the 1.2 s move: 1 up, -1 down, 0 none
        val accel: Float,        // (a400 - a1200) in the direction of travel; > 0 = speeding up
        val pace: Float,         // forming candle range projected to the candle end, in ATR (-1 = unknown)
        val state: String
    ) {
        val live: Boolean get() = state != "NONE"
        fun tag(): String = if (!live) "spd ?" else "spd $state ${"%.2f".format(abs(a1200))}ATR/s" +
            (if (pace >= 0f) " pace${"%.1f".format(pace)}" else "")
    }

    private val NONE = Read(0f, 0f, 0f, 0, 0f, -1f, "NONE")

    fun read(candles: List<Candle>, now: Long): Read {
        if (candles.size < MIN_CANDLES) return NONE
        val c = candles.dropLast(1)
        val atr = Ind.atr(c, 14)
        if (atr < 1f) return NONE
        val v4 = Sneak.velocity(now, 400L)
        val v12 = Sneak.velocity(now, 1200L)
        val v30 = Sneak.velocity(now, 3000L)
        if (v12 == null) return NONE
        val a400 = if (v4 == null) v12 / atr / 1.2f else v4 / atr / 0.4f
        val a1200 = v12 / atr / 1.2f
        val a3000 = if (v30 == null) a1200 else v30 / atr / 3.0f
        val dir = if (abs(a1200) >= 0.04f) (if (a1200 > 0f) 1 else -1) else 0
        val accel = if (dir == 0) 0f else (a400 - a1200) * dir

        // how fast is the forming candle growing compared with the time that has passed?
        var pace = -1f
        if (CandleClock.synced) {
            val f = candles.last()
            val el = (CandleClock.into(now).toFloat() / (CandleClock.tfSec * 1000f)).coerceIn(0.12f, 1f)
            pace = ((f.high - f.low) / atr) / el
        }

        val along = a400 * dir
        val state = when {
            dir == 0 && abs(a3000) < 0.05f -> "DEAD"
            dir == 0 -> "STALL"
            along < 0f && abs(a400) >= 0.06f -> "TURN"
            abs(a1200) >= 0.25f && accel >= 0.05f && along > 0f -> "SURGE"
            along >= 0.5f * abs(a1200) && abs(a1200) >= 0.08f -> "STEADY"
            else -> "STALL"
        }
        return Read(a400, a1200, a3000, dir, accel, pace, state)
    }

    /**
     * Why the speed does NOT support a trade in `side`, or null when it does (or when there is no live data,
     * in which case the other checks decide).
     */
    fun gate(r: Read, side: Int): String? {
        if (!r.live) return null
        if (r.state == "TURN" && r.dir == side) return "speed turning against the trade"
        if (r.dir == -side && (r.state == "SURGE" || r.state == "STEADY")) return "speed running against the trade"
        if (r.state == "SURGE" && r.pace > 3.2f) return "speed spike (pace ${"%.1f".format(r.pace)})"
        return null
    }

    /** Small conviction nudge: with a surge +, a stalling push -, otherwise 0. */
    fun bonus(r: Read, side: Int): Float {
        if (!r.live || r.dir != side) return 0f
        return when (r.state) {
            "SURGE" -> 0.08f
            "STEADY" -> 0.04f
            "STALL" -> -0.05f
            else -> 0f
        }
    }
}
