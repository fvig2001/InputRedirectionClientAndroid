package com.fvig.irclient

import android.content.SharedPreferences
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs

/**
 * Treats a separately paired left and right Joy-Con as one controller.
 * A source is "L:K304" (a key on the left one) or "R:+0" (positive direction of axis 0 on the right one).
 */
class JoyCon(private val input: Input, private val prefs: SharedPreferences) {
    private val active = HashSet<String>()

    companion object {
        val BUTTONS = arrayOf("A", "B", "Select (-)", "Start (+)", "D-pad Right", "D-pad Left", "D-pad Up",
            "D-pad Down", "R", "L", "X", "Y", "ZL", "ZR", "HOME", "L3", "R3")
        val STICKS = arrayOf("LEFT stick UP", "LEFT stick RIGHT", "RIGHT stick UP", "RIGHT stick RIGHT")
        val TARGETS = BUTTONS + STICKS
        // Measured on Joy-Cons held upright: their axes are turned a quarter, in opposite ways
        private val STICK_DEFAULTS = arrayOf("L:-0", "L:+1", "R:+0", "R:+1")

        fun side(d: InputDevice?) = when {
            d == null || d.vendorId != 0x057E -> null
            d.productId == 0x2006 -> "L"
            d.productId == 0x2007 -> "R"
            else -> null
        }

        fun keySource(side: String, e: KeyEvent) =
            if (e.scanCode != 0) "$side:K${e.scanCode}" else "$side:C${e.keyCode}"
    }

    private fun binding(target: Int): String = prefs.getString("joy$target", null)
        ?: if (target >= BUTTONS.size) STICK_DEFAULTS[target - BUTTONS.size] else ""

    private val configured get() = BUTTONS.indices.any { binding(it).isNotEmpty() }

    fun release() {
        active.toList().forEach { set(it, false) }
    }

    /** False: not set up yet, so let the normal gamepad handling have the key. */
    fun key(side: String, e: KeyEvent): Boolean {
        if (!configured) return false
        set(keySource(side, e), e.action == KeyEvent.ACTION_DOWN)
        return true
    }

    fun motion(side: String, e: MotionEvent) {
        // Buttons that arrive as a hat
        for (i in BUTTONS.indices) {
            val s = binding(i)
            if (s.startsWith("$side:+") || s.startsWith("$side:-"))
                set(s, value(e, s) > 0.5f)
        }
        fun stick(n: Int): Float? {
            val s = binding(BUTTONS.size + n)
            if (!s.startsWith(side)) return null
            val v = value(e, s)
            // Dead zone, and reach full tilt a bit early as these sticks often stop short of 1
            val m = ((abs(v) - 0.12f) / 0.75f).coerceIn(0f, 1f)
            return if (v < 0) -m else m
        }
        stick(0)?.let { input.ly = it }
        stick(1)?.let { input.lx = it }
        stick(2)?.let { input.ry = it }
        stick(3)?.let { input.rx = it }
    }

    private fun value(e: MotionEvent, source: String) =
        e.getAxisValue(source.substring(3).toInt()) * (if (source[2] == '+') 1 else -1)

    private fun set(source: String, down: Boolean) {
        if (if (down) !active.add(source) else !active.remove(source)) return
        for (i in BUTTONS.indices) {
            if (binding(i) != source) continue
            when (i) {
                in 0..11 -> input.keys = if (down) input.keys or (1 shl i) else input.keys and (1 shl i).inv()
                12 -> input.zlKey = down
                13 -> input.zrKey = down
                14 -> input.homeKey = down
                15 -> input.l3 = down
                16 -> input.r3 = down
            }
        }
    }
}
