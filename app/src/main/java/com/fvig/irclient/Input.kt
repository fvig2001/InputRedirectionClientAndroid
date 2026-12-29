package com.fvig.irclient

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** Live controller state: written by the UI and sensor callbacks, read by the network thread. */
class Input {
    @Volatile var keys = 0          // 3DS order: A B Select Start Right Left Up Down R L X Y
    @Volatile var hat = 0
    @Volatile var lx = 0f; @Volatile var ly = 0f
    @Volatile var rx = 0f; @Volatile var ry = 0f
    @Volatile var zlKey = false; @Volatile var zrKey = false
    @Volatile var zlAxis = false; @Volatile var zrAxis = false
    @Volatile var homeKey = false
    @Volatile var touch = -1        // -1 = none, else y shl 16 or x
    val accel = ShortArray(3)
    val gyro = ShortArray(3)
    @Volatile var l3 = false
    @Volatile var r3 = false
    @Volatile var mouse = false      // cc3dsfs virtual mouse is on: the right stick belongs to it
    @Volatile var touchKeys = false  // cc3dsfs touch key mode: the D-pad chooses slides, the game doesn't get it
    var dpad = 0                     // What packet() last saw: right, left, up, down
    @Volatile var motionOff = false  // switched off with L3 in cc3dsfs
    @Volatile var remoteTouch = -1   // click in the cc3dsfs window
    @Volatile var remap = IntArray(Remap.SOURCES)   // from cc3dsfs, never modified in place
    private var homeLatched = false
    // What packet() sent after reassignment, for takeForSerial (same thread)
    private var outLx = 0f; private var outLy = 0f; private var outCy = 0f

    fun reset() {
        keys = 0; hat = 0; lx = 0f; ly = 0f; rx = 0f; ry = 0f; touch = -1
        zlKey = false; zrKey = false; zlAxis = false; zrAxis = false; homeKey = false
        l3 = false; r3 = false; mouse = false; touchKeys = false; motionOff = false; remoteTouch = -1
        homeLatched = false
    }

    /** Same wire format as source/packet.c. */
    fun packet(motion: Boolean): ByteArray {
        var k = keys or hat
        val combo = (k and HOME_COMBO) == HOME_COMBO
        if (combo) homeLatched = true else if (k and HOME_COMBO == 0) homeLatched = false
        if (homeLatched) k = k and HOME_COMBO.inv()
        // After the HOME combo, which only counts the real buttons
        val m = Remap.apply(remap, zlKey || zlAxis, zrKey || zrAxis, rx, ry, mouse)
        k = k or m.keys
        dpad = (k shr 4) and 0xF
        if (touchKeys) k = k and 0xF0.inv()

        val b = ByteBuffer.allocate(if (motion) 36 else 20).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(k.inv() and 0xFFF)

        val t = if (touch >= 0) touch else remoteTouch
        b.putInt(if (t < 0) 0x2000000 else
            (1 shl 24) or ((0xFFF * (t shr 16) / 240) shl 12) or (0xFFF * (t and 0xFFFF) / 320))

        val x = (lx + m.padX).coerceIn(-1f, 1f); val y = (ly + m.padY).coerceIn(-1f, 1f)
        outLx = x; outLy = y; outCy = m.cy
        b.putInt(if (x == 0f && y == 0f) 0x7FF7FF else
            (clamp(y * 0x5D0 + 0x800, 0xFFF) shl 12) or clamp(x * 0x5D0 + 0x800, 0xFFF))

        val cx = m.cx
        val cy = m.cy
        val ir = (if (m.zr) 2 else 0) or (if (m.zl) 4 else 0)
        val s = sqrt(0.5f) * 127
        b.putInt(if (cx == 0f && cy == 0f && ir == 0) 0x80800081.toInt() else
            (clamp(s * (cy - cx) + 128, 255) shl 24) or (clamp(s * (cx + cy) + 128, 255) shl 16) or
            (ir shl 8) or 0x81)

        b.putInt(if (combo || homeKey || m.home) 1 else 0)
        if (motion) {
            accel.forEach { b.putShort(it) }
            gyro.forEach { b.putShort(it) }
            b.putInt(3)
        }
        return b.array()
    }

    /**
     * For a consolizer with a serial pad: takes the buttons and circle pad out of a packet() result (which is left
     * neutral for those) and returns them as the pad's mask, x and y. HOME only moves if [homeOverSerial].
     */
    fun takeForSerial(p: ByteArray, homeOverSerial: Boolean, dsMode: Boolean): SerialInput {
        val b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        val pressed = b.getInt(0).inv() and 0xFFF
        var mask = 0
        for (i in SERIAL_BITS.indices) if (pressed and (1 shl i) != 0) mask = mask or SERIAL_BITS[i]
        var x = 0
        var y = 0
        if (b.getInt(8) != 0x7FF7FF) {
            x = (outLx * 100).toInt()
            y = (outLy * 100).toInt()
        }
        if (homeOverSerial && (b.getInt(16) and 1) != 0) {
            mask = mask or 0x0800
            b.putInt(16, b.getInt(16) and 1.inv())
        }
        b.putInt(0, 0xFFF)
        b.putInt(8, 0x7FF7FF)
        // ZL, ZR and the right stick also go to the consolizer; in its DS mode they are only for the consolizer
        val ir = if (b.getInt(12) == 0x80800081.toInt()) 0 else p[13].toInt()
        val extra = (if (ir and 4 != 0) 1 else 0) or (if (ir and 2 != 0) 2 else 0)
        val cstickY = if (b.getInt(12) == 0x80800081.toInt()) 0 else (outCy.coerceIn(-1f, 1f) * 100).toInt()
        if (dsMode) b.putInt(12, 0x80800081.toInt())
        return SerialInput(mask, x, y, extra, cstickY)
    }

    private fun clamp(v: Float, max: Int) = v.toInt().coerceIn(0, max)

    data class SerialInput(val mask: Int = 0, val x: Int = 0, val y: Int = 0, val extra: Int = 0, val ry: Int = 0)

    companion object {
        /** Pad bit for each 3DS bit: A B Select Start Right Left Up Down R L X Y */
        private val SERIAL_BITS = intArrayOf(0x0010, 0x0040, 0x1000, 0x0400, 0x8000, 0x0002,
            0x0001, 0x4000, 0x0200, 0x2000, 0x0008, 0x0020)
        const val HOME_COMBO = 0x308   // L + R + Start
        const val STOP_COMBO = 0x248   // Up + L + Start
    }
}
