package com.fvig.irclient

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.opengl.GLSurfaceView

/** One 3DS screen, centred. White until a picture arrives. Touch is forwarded on the bottom screen. */
class MirrorView(context: Context, private val input: Input, val top: Boolean) : GLSurfaceView(context) {
    private val screenWidth = if (top) 400 else 320
    var frame: Bitmap? = null
        private set
    private var originX = 0
    private var originY = 0
    private val area = RectF()
    private val integer = context.getSharedPreferences("cfg", Context.MODE_PRIVATE).getBoolean("integer", false)

    init {
        setEGLContextClientVersion(2)
        setRenderer(Renderer(context, this, area, integer))
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    /** A cropped picture is smaller than the screen; x and y say where on the screen it sits. */
    fun show(picture: Bitmap?, x: Int, y: Int) {
        frame = picture; originX = x; originY = y
        layoutPicture(width, height)
        requestRender()
    }

    private val pictureWidth get() = frame?.width ?: screenWidth
    private val pictureHeight get() = frame?.height ?: 240

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = layoutPicture(w, h)

    private fun layoutPicture(w: Int, h: Int) {
        var s = minOf(w / pictureWidth.toFloat(), h / pictureHeight.toFloat())
        if (integer && s >= 1) s = s.toInt().toFloat()
        area.set((w - pictureWidth * s) / 2, (h - pictureHeight * s) / 2, (w + pictureWidth * s) / 2, (h + pictureHeight * s) / 2)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (top) return false
        val up = e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL
        if (e.actionMasked == MotionEvent.ACTION_DOWN && !area.contains(e.x, e.y)) return false
        input.touch = if (up) -1 else {
            val x = ((e.x - area.left) * pictureWidth / area.width()).toInt().coerceIn(0, pictureWidth - 1) + originX
            val y = ((e.y - area.top) * pictureHeight / area.height()).toInt().coerceIn(0, pictureHeight - 1) + originY
            (y shl 16) or x
        }
        return true
    }
}
