package com.fvig.irclient

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View

/** One 3DS screen, centred. White until a picture arrives. Touch is forwarded on the bottom screen. */
class MirrorView(context: Context, private val input: Input, val top: Boolean) : View(context) {
    private val screenWidth = if (top) 400 else 320
    var frame: Bitmap? = null
        set(value) { field = value; invalidate() }
    private val area = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { color = Color.WHITE }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val s = minOf(w / screenWidth.toFloat(), h / 240f)
        area.set((w - screenWidth * s) / 2, (h - 240 * s) / 2, (w + screenWidth * s) / 2, (h + 240 * s) / 2)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        frame?.let { canvas.drawBitmap(it, null, area, paint) } ?: canvas.drawRect(area, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (top) return false
        val up = e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL
        if (e.actionMasked == MotionEvent.ACTION_DOWN && !area.contains(e.x, e.y)) return false
        input.touch = if (up) -1 else {
            val x = ((e.x - area.left) * 320 / area.width()).toInt().coerceIn(0, 319)
            val y = ((e.y - area.top) * 240 / area.height()).toInt().coerceIn(0, 239)
            (y shl 16) or x
        }
        return true
    }
}
