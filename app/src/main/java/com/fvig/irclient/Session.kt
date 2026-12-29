package com.fvig.irclient

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Sends inputs to the target and receives the screens and audio from cc3dsfs. */
class Session(
    private val input: Input, private val targetIp: String, private val pcIp: String?,
    private val motion: Boolean, private val wantAudio: Boolean,
    audioManager: AudioManager, audioOutput: Int, private val onStatus: (String) -> Unit,
    private val onRemap: (IntArray) -> Unit,
    private val onFrame: (top: Boolean, Bitmap?, x: Int, y: Int) -> Unit
) : Thread() {
    @Volatile private var running = true
    @Volatile private var sending = false
    /** Which screens are on display right now; asked for with the next ping. */
    @Volatile var wantTop = false
    @Volatile var wantBottom = true

    private val bottom = Screen(false, 3, 4)
    private val top = Screen(true, 9, 10)

    /** Reassembly of one screen's pictures. Decoding has its own thread so it never delays inputs. */
    private inner class Screen(val isTop: Boolean, val fragmentType: Int, val nackType: Int) {
        val raw = ByteArray(153600)
        val seen = BooleanArray(128)
        var frameId = 0
        var originX = 0
        var originY = 0
        var got = 0
        var count = 128
        var size = 0
        var haveId = false
        var lastFrag = 0L
        var lastNack = 0L
        var rounds = 0
        var asked = 0
        var nackId = -1
        private val decoder = Executors.newSingleThreadExecutor()
        private val newest = AtomicReference<Pair<ByteArray, Int>?>(null)

        /** Hands the finished picture to the decoder. If it is busy, only the newest one is kept. */
        fun show(format: Int) {
            val x = originX; val y = originY
            if (newest.getAndSet(raw.copyOf(size) to format) == null) decoder.execute {
                val (data, kind) = newest.getAndSet(null) ?: return@execute
                val bmp = if (kind == 1) BitmapFactory.decodeByteArray(data, 0, data.size)
                    else if (!isTop && data.size == raw.size) Bitmap.createBitmap(320, 240, Bitmap.Config.RGB_565)
                        .apply { copyPixelsFromBuffer(ByteBuffer.wrap(data)) }
                    else null
                if (bmp != null && sending) onFrame(isTop, bmp, x, y)
            }
        }

        fun close() { decoder.shutdown(); decoder.awaitTermination(200, TimeUnit.MILLISECONDS) }
    }

    @Volatile private var waiter: java.nio.channels.Selector? = null

    /** Input changed: send now instead of at the next 4 ms tick. */
    fun poke() { waiter?.wakeup() }

    fun finish() { running = false; join(500) }

    override fun run() {
        try { loop() } catch (e: Exception) { android.util.Log.e("irclient", "session", e) }
        finally { bottom.close(); top.close(); audio.release() }
    }

    private val audio = AudioPlayer(audioManager, audioOutput, onStatus)

    private fun clearScreens() {
        bottom.haveId = false; top.haveId = false
        onFrame(false, null, 0, 0); onFrame(true, null, 0, 0)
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

                val rx = ByteBuffer.allocate(1500).order(ByteOrder.LITTLE_ENDIAN)
                var last = ByteArray(0)
                var lastSend = 0L; var lastPing = 0L; var lastReply = 0L
                var nonce = 0
                var firstReply = 0L
                var gotAudio = false; var warnedNoAudio = false
                var lastPad = ByteArray(0)
                var lastPadTime = 0L
                var lastState = 0L
                // Serial pad on the consolizer
                var serialUp = false; var serialHome = false; var serialDs = false; var lastSerialState = 0L
                var routed = false; var serialSeq = 0; var lastSerialSend = 0L
                var lastSerial = Input.SerialInput()
                fun sendSerial(s: Input.SerialInput, copies: Int) {
                    val m = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN)
                    m.put("IRBS".toByteArray()).put(1).put(12).putShort(0).putInt(++serialSeq)
                    m.putShort(s.mask.toShort()).put(s.x.toByte()).put(s.y.toByte())
                    m.put(s.extra.toByte()).put(s.ry.toByte())
                    repeat(copies) { m.rewind(); net.send(m, pc!!) }
                }
                while (running) {
                    val now = System.nanoTime() / 1_000_000

                    // Send only on change; sticks and motion are capped at about 120 Hz.
                    val p = input.packet(motion && !input.motionOff)
                    val route = pc != null && serialUp && now - lastSerialState < 3500
                    if (route) {
                        // Before the direct packet is built into "changed": it must not carry these inputs too
                        val s = input.takeForSerial(p, serialHome, serialDs)
                        val differs = !routed || s != lastSerial
                        if (differs || now - lastSerialSend >= 50) {
                            sendSerial(s, if (differs) 2 else 1)   // twice: a lost tap can't be repeated
                            lastSerial = s; lastSerialSend = now
                        }
                    } else if (routed && pc != null) {
                        sendSerial(Input.SerialInput(), 2)
                    }
                    if (route != routed) {
                        routed = route
                        onStatus(if (route) "Buttons go through the consolizer's serial pad"
                                 else "Buttons go directly to the 3DS")
                    }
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
                        pad.put(((if (input.l3) 1 else 0) or (if (input.r3) 2 else 0)).toByte()).put(input.dpad.toByte())
                        pad.putShort((input.rx.coerceIn(-1f, 1f) * 32767).toInt().toShort())
                        pad.putShort((input.ry.coerceIn(-1f, 1f) * 32767).toInt().toShort())
                        val bytes = pad.array()
                        if (now - lastPadTime >= 200 || (now - lastPadTime >= 8 && !bytes.contentEquals(lastPad))) {
                            net.send(ByteBuffer.wrap(bytes), pc); lastPad = bytes; lastPadTime = now
                        }
                        if (now - lastState > 1000) { input.mouse = false; input.touchKeys = false; input.remoteTouch = -1; input.motionOff = false }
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
                            if (firstReply == 0L) firstReply = now
                            val ok = rx.get(12).toInt() == 1
                            val was = sending
                            sending = ok
                            if (was && !ok) clearScreens()
                        } else if (type == 14 && n >= 14) {
                            val map = Remap.parse((0 until Remap.SOURCES).joinToString(",") { rx.get(8 + it).toString() })
                            if (!map.contentEquals(input.remap)) { input.remap = map; onRemap(map) }
                        } else if (type == 13 && n >= 12) {
                            val f = rx.get(8).toInt()
                            serialUp = f and 1 != 0
                            serialHome = f and 2 != 0
                            serialDs = f and 4 != 0
                            lastSerialState = now
                        } else if (type == 7 && n >= 14) {
                            lastState = now
                            val f = rx.get(8).toInt()
                            input.mouse = f and 1 != 0
                            input.motionOff = f and 4 != 0
                            input.touchKeys = f and 8 != 0
                            input.remoteTouch = if (f and 2 == 0) -1 else
                                (rx.getShort(12).toInt().coerceIn(0, 239) shl 16) or rx.getShort(10).toInt().coerceIn(0, 319)
                        } else if ((type == bottom.fragmentType || type == top.fragmentType) && n >= 24) {
                            val screen = if (type == top.fragmentType) top else bottom
                            if (fragment(screen, rx, n)) screen.lastFrag = now
                        } else if (type == 11 && n >= 20 && wantAudio) {
                            gotAudio = true
                            audio.play(rx, n)
                        }
                    }

                    if (sending && now - lastReply > 3500) { sending = false; clearScreens() }

                    if (wantAudio && !gotAudio && !warnedNoAudio && firstReply != 0L && now - firstReply > 5000) {
                        warnedNoAudio = true
                        onStatus("cc3dsfs answers, but sends no audio. Check that it is the patched build, " +
                            "runs without --no_audio and has a window open.")
                    }

                    // Ask for lost fragments.
                    if (pc != null) for (s in arrayOf(bottom, top)) with(s) {
                        if (haveId && got in 1 until count) {
                            if (frameId != nackId) { nackId = frameId; rounds = 0 }
                            val stalled = now - lastFrag >= 20
                            val due = if (rounds == 0) stalled || seen[count - 1]
                                      else stalled && now - lastNack >= 10 + asked / 4
                            if (rounds < 2 && due) {
                                val m = ByteArray(16)
                                for (i in 0 until count) if (!seen[i])
                                    m[i shr 3] = (m[i shr 3].toInt() or (1 shl (i and 7))).toByte()
                                asked = count - got
                                net.send(message(nackType, frameId, m), pc)
                                rounds++; lastNack = now
                            }
                        }
                    }
                    selector.select(4)        // wakes as soon as data arrives
                    selector.selectedKeys().clear()
                }

                selector.close()

                // Release everything on the target and tell cc3dsfs we are leaving.
                val idle = Input().packet(false)
                if (routed) sendSerial(Input.SerialInput(), 3)
                repeat(3) {
                    out.send(ByteBuffer.wrap(idle), target)
                    if (pc != null) net.send(message(5, ++nonce), pc)
                    sleep(5)
                }
            }
        }
    }

    /** 1 = fast receiver, 2 = takes JPEG, 4 = top screen, 8 = audio, 16 = no bottom screen, 32 = serial pad state, 64 = cropped pictures, 128 = button reassignment. */
    private fun requestFlags() = (3 or (if (wantTop) 4 else 0) or (if (wantAudio) 8 else 0) or
        (if (wantBottom) 0 else 16) or 32 or 64 or 128).toShort()

    private fun message(type: Int, value: Int, extra: ByteArray = ByteArray(0)): ByteBuffer {
        val b = ByteBuffer.allocate(12 + extra.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("IRBS".toByteArray()).put(1).put(type.toByte()).putShort(requestFlags()).putInt(value).put(extra)
        b.flip()
        return b
    }

    private fun fragment(s: Screen, b: ByteBuffer, n: Int): Boolean = with(s) {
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
        originX = b.get(6).toInt() and 255
        originY = b.get(7).toInt() and 255
        System.arraycopy(b.array(), 24, raw, index * 1200, len)
        seen[index] = true
        if (index == total - 1) size = index * 1200 + len
        if (++got == total && sending) show(format)
        return true
    }
}

/** Plays the captured audio. Keeps the delay short: what doesn't fit in the small buffer is dropped. */
private class AudioPlayer(
    private val manager: AudioManager, private val output: Int, private val onStatus: (String) -> Unit
) {
    private var track: AudioTrack? = null
    private var rate = 0
    private var lastSeq = 0
    private var packets = 0
    private var failed = false
    private val samples = ShortArray(600)

    fun play(b: ByteBuffer, n: Int) {
        val seq = b.getInt(8)
        val hz = b.getInt(12)
        val frames = b.getShort(16).toInt()
        if (failed || hz !in 8000..48000 || frames !in 1..300 || b.getShort(18).toInt() != 2 ||
            n != 20 + frames * 4) return
        if (lastSeq - seq in 0..999) return      // late or repeated
        lastSeq = seq
        // A sound problem must never end the session: inputs and pictures carry on
        try {
            if (hz != rate) open(hz)
            val t = track ?: return
            for (i in 0 until frames * 2) samples[i] = b.getShort(20 + i * 2)
            if (t.write(samples, 0, frames * 2, AudioTrack.WRITE_NON_BLOCKING) < 0) {
                release()                        // e.g. the output changed: reopen with the next packet
                return
            }
            if (++packets == 200) report(t)      // a second or two in, when the route is known
        } catch (e: Exception) {
            android.util.Log.e("irclient", "audio", e)
            failed = true
            onStatus("Audio can't play: ${e.message}")
        }
    }

    private fun report(t: AudioTrack) {
        val to = t.routedDevice?.let { "${typeName(it.type)} (${it.productName})" } ?: "no output"
        val volume = manager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val stopped = if (t.playbackHeadPosition == 0) ", but playback has not started" else ""
        onStatus("Audio: $rate Hz to $to, media volume $volume/$max$stopped")
    }

    private fun typeName(type: Int) = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "headphones"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
        else -> "device type $type"
    }

    /** The device for the "Audio output" setting, null to let Android choose. Order: see AUDIO_OUTPUTS. */
    private fun chosenDevice(): AudioDeviceInfo? {
        val types = when (output) {
            1 -> intArrayOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            2 -> intArrayOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
            3 -> intArrayOf(AudioDeviceInfo.TYPE_HDMI)
            else -> return null
        }
        val found = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type in types }
        if (found == null) onStatus("The chosen audio output isn't there, using the system default")
        return found
    }

    private fun open(hz: Int) {
        release()
        rate = hz
        val format = AudioFormat.Builder().setSampleRate(hz)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val least = AudioTrack.getMinBufferSize(hz, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val wanted = hz * 120 / 1000 * 4         // 120 ms, in whole frames of 4 bytes
        track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(least, wanted))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build().apply {
                chosenDevice()?.let { setPreferredDevice(it) }
                // Start after 40 ms instead of waiting for a full buffer
                if (android.os.Build.VERSION.SDK_INT >= 31) setStartThresholdInFrames(hz * 40 / 1000)
                play()
            }
    }

    fun release() {
        track?.release()
        track = null
        rate = 0
    }
}
