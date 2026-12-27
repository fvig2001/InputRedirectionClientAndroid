package com.fvig.irclient

import android.app.Activity
import android.content.SharedPreferences
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.*
import kotlin.math.abs

/** Asks for every button and stick direction in turn. Nothing is saved unless the end is reached. */
class JoyConSetup(activity: Activity, private val prefs: SharedPreferences, private val done: () -> Unit) {
    private var step = 0
    private val result = Array(JoyCon.TARGETS.size) { "" }
    private var held: String? = null   // axis that must return to the centre before the next capture
    private val prompt = TextView(activity).apply { textSize = 24f }
    val view = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(64, 64, 64, 64)
        addView(prompt)
        addView(Button(activity).apply { text = "Skip this one"; setOnClickListener { next("") } })
        addView(Button(activity).apply { text = "Cancel"; setOnClickListener { done() } })
    }

    init { show() }

    private val isStick get() = step >= JoyCon.BUTTONS.size

    private fun show() {
        prompt.text = (if (isStick) "Push and hold, then let go: " else "Press: ") +
            JoyCon.TARGETS[step] + "  (${step + 1}/${JoyCon.TARGETS.size})"
    }

    private fun next(source: String) {
        // Skipped sticks keep their default
        result[step] = source
        if (++step < JoyCon.TARGETS.size) { show(); return }
        val edit = prefs.edit()
        result.forEachIndexed { i, s ->
            if (s.isEmpty() && i >= JoyCon.BUTTONS.size) edit.remove("joy$i") else edit.putString("joy$i", s)
        }
        edit.apply()
        done()
    }

    fun key(side: String, e: KeyEvent) {
        if (!isStick && e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) next(JoyCon.keySource(side, e))
    }

    fun motion(side: String, e: MotionEvent) {
        held?.let {
            if (it.startsWith(side) && abs(e.getAxisValue(it.substring(2).toInt())) < 0.3f) held = null
            return
        }
        // Buttons can only be a hat; sticks can be any axis. Take the one pushed furthest.
        val axes = if (isStick) intArrayOf(MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z,
            MotionEvent.AXIS_RX, MotionEvent.AXIS_RY, MotionEvent.AXIS_RZ)
            else intArrayOf(MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y)
        val axis = axes.maxByOrNull { abs(e.getAxisValue(it)) } ?: return
        val v = e.getAxisValue(axis)
        if (abs(v) < 0.6f) return
        held = "$side:$axis"
        next("$side:${if (v > 0) '+' else '-'}$axis")
    }
}
