package com.fvig.irclient

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel

/** Sends inputs to the target and receives the bottom screen from cc3dsfs. */
class Session(
    private val input: Input, private val targetIp: String, private val pcIp: String?,
    private val motion: Boolean, private val onFrame: (Bitmap?) -> Unit
) : Thread() {
    @Volatile private var running = true
    private val raw = ByteArray(153600)
    private val seen = BooleanArray(128)
    private var frameId = 0
    private var got = 0
    private var count = 128
    private var size = 0
    private var haveId = false
    private var sending = false

    @Volatile private var waiter: java.nio.channels.Selector? = null

    /** Input changed: send now instead of at the next 4 ms tick. */
    fun poke() { waiter?.wakeup() }

    fun finish() { running = false; join(500) }

    override fun run() {
        try { loop() } catch (e: Exception) { android.util.Log.e("irclient", "session", e) }
    }

    private fun loop() {
        val target = InetSocketAddress(targetIp, 4950)
        val pc = pcIp?.let { InetSocketAddress(it, 4952) }
        DatagramChannel.open().use { out ->
            DatagramChannel.open().use { net ->
                out.configureBlocking(false)
                net.configureBlocking(false)
                net.setOption(StandardSocketOptions.SO_RCVBUF, 1 shl 20)
                // Also answers LAN discovery on 4951, like the 3DS client.
                try { net.bind(InetSocketAddress(4951)) } catch (e: Exception) { net.bind(null) }

                val selector = java.nio.channels.Selector.open()
                waiter = selector
                net.register(selector, java.nio.channels.SelectionKey.OP_READ)

                val rx = ByteBuffer.allocate(1300).order(ByteOrder.LITTLE_ENDIAN)
                var last = ByteArray(0)
                var lastSend = 0L; var lastPing = 0L; var lastReply = 0L
                var lastFrag = 0L; var lastNack = 0L
                var rounds = 0; var asked = 0; var nackId = -1
                var nonce = 0
                var lastPad = ByteArray(0)
                var lastPadTime = 0L
                var lastState = 0L
                while (running) {
                    val now = System.nanoTime() / 1_000_000

                    // Send only on change; sticks and motion are capped at about 120 Hz.
                    val p = input.packet(motion && !input.motionOff)
                    val since = now - lastSend
                    val changed = !p.contentEquals(last)
                    val urgent = changed && (last.size != p.size ||
                        (0..19).any { (it < 8 || it == 13 || it >= 16) && p[it] != last[it] })
                    if (urgent || (changed && since >= 8) || (motion && since >= 200)) {
                        if (out.send(ByteBuffer.wrap(p), target) > 0) { last = p; lastSend = now }
                    }

                    if (pc != null && now - lastPing >= 1000) {
                        net.send(message(1, ++nonce), pc); lastPing = now
                    }

                    if (pc != null) {
                        val pad = ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN)
                        pad.put("IRBS".toByteArray()).put(1).put(6).putShort(0)
                        pad.put(((if (input.l3) 1 else 0) or (if (input.r3) 2 else 0)).toByte()).put(0)
                        pad.putShort((input.rx.coerceIn(-1f, 1f) * 32767).toInt().toShort())
                        pad.putShort((input.ry.coerceIn(-1f, 1f) * 32767).toInt().toShort())
                        val bytes = pad.array()
                        if (now - lastPadTime >= 200 || (now - lastPadTime >= 8 && !bytes.contentEquals(lastPad))) {
                            net.send(ByteBuffer.wrap(bytes), pc); lastPad = bytes; lastPadTime = now
                        }
                        if (now - lastState > 1000) { input.mouse = false; input.remoteTouch = -1; input.motionOff = false }
                    }

                    for (i in 0 until 512) {
                        rx.clear()
                        val from = net.receive(rx) as InetSocketAddress? ?: break
                        rx.flip()
                        val n = rx.limit()
                        if (String(rx.array(), 0, n) == "IR3DS_DISCOVER_V1") {
                            net.send(ByteBuffer.wrap("IR3DS_CLIENT_V1".toByteArray()), from)
                            continue
                        }
                        if (pc == null || from.address != pc.address || n < 8 ||
                            String(rx.array(), 0, 4) != "IRBS" || rx.get(4).toInt() != 1) continue
                        val type = rx.get(5).toInt()
                        if (type == 2 && n >= 20) {
                            lastReply = now
                            val ok = rx.get(12).toInt() == 1
                            if (sending && !ok) onFrame(null)
                            sending = ok
                        } else if (type == 7 && n >= 14) {
                            lastState = now
                            val f = rx.get(8).toInt()
                            input.mouse = f and 1 != 0
                            input.motionOff = f and 4 != 0
                            input.remoteTouch = if (f and 2 == 0) -1 else
                                (rx.getShort(12).toInt().coerceIn(0, 239) shl 16) or rx.getShort(10).toInt().coerceIn(0, 319)
                        } else if (type == 3 && n >= 24) {
                            if (fragment(rx, n)) lastFrag = now
                        }
                    }

                    if (sending && now - lastReply > 3500) { sending = false; haveId = false; onFrame(null) }

                    // Ask for lost fragments.
                    if (pc != null && haveId && got in 1 until count) {
                        if (frameId != nackId) { nackId = frameId; rounds = 0 }
                        val stalled = now - lastFrag >= 20
                        val due = if (rounds == 0) stalled || seen[count - 1]
                                  else stalled && now - lastNack >= 10 + asked / 4
                        if (rounds < 2 && due) {
                            val m = ByteArray(16)
                            for (i in 0 until count) if (!seen[i])
                                m[i shr 3] = (m[i shr 3].toInt() or (1 shl (i and 7))).toByte()
                            asked = count - got
                            net.send(message(4, frameId, m), pc)
                            rounds++; lastNack = now
                        }
                    }
                    selector.select(4)        // wakes as soon as data arrives
                    selector.selectedKeys().clear()
                }

                selector.close()

                // Release everything on the target and tell cc3dsfs we are leaving.
                val idle = Input().packet(false)
                repeat(3) {
                    out.send(ByteBuffer.wrap(idle), target)
                    if (pc != null) net.send(message(5, ++nonce), pc)
                    sleep(5)
                }
            }
        }
    }

    private fun message(type: Int, value: Int, extra: ByteArray = ByteArray(0)): ByteBuffer {
        val b = ByteBuffer.allocate(12 + extra.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("IRBS".toByteArray()).put(1).put(type.toByte()).putShort(3) /* 1 = fast receiver, 2 = takes JPEG */.putInt(value).put(extra)
        b.flip()
        return b
    }

    private fun fragment(b: ByteBuffer, n: Int): Boolean {
        val id = b.getInt(8)
        val index = b.getShort(12).toInt()
        val len = b.getShort(22).toInt()
        val total = b.getShort(14).toInt()
        val format = b.get(20).toInt()
        if (total !in 1..128 || index !in 0 until total || format !in 0..1 ||
            len !in 1..1200 || (index < total - 1 && len != 1200) || n != 24 + len) return false
        if (!haveId || id - frameId > 0) {
            frameId = id; haveId = true; got = 0; size = 0; count = total; seen.fill(false)
        }
        if (id != frameId || total != count || seen[index]) return false
        System.arraycopy(b.array(), 24, raw, index * 1200, len)
        seen[index] = true
        if (index == total - 1) size = index * 1200 + len
        if (++got == total && sending) {
            val bmp = if (format == 1) BitmapFactory.decodeByteArray(raw, 0, size)
                else if (size == raw.size) Bitmap.createBitmap(320, 240, Bitmap.Config.RGB_565)
                    .apply { copyPixelsFromBuffer(ByteBuffer.wrap(raw)) }
                else null
            if (bmp != null) onFrame(bmp)
        }
        return true
    }
}
