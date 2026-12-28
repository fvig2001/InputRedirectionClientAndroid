package com.fvig.irclient

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Streams the microphone to cc3dsfs: 16 kHz mono, 20 ms per packet. The caller holds RECORD_AUDIO. */
class MicSender(private val pcIp: String, private val gain: Float) : Thread() {
    @Volatile private var running = true

    fun finish() { running = false; join(500) }

    @SuppressLint("MissingPermission")
    override fun run() {
        var record: AudioRecord? = null
        try {
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,   /* no noise suppression or auto gain */ RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(min, SAMPLES * 4))
            record = rec
            rec.startRecording()
            DatagramSocket().use { socket ->
                val target = InetSocketAddress(pcIp, 4952)
                val samples = ShortArray(SAMPLES)
                val out = ByteBuffer.allocate(16 + SAMPLES * 2).order(ByteOrder.LITTLE_ENDIAN)
                var seq = 0
                while (running) {
                    val n = rec.read(samples, 0, SAMPLES)
                    if (n <= 0) break
                    out.clear()
                    out.put("IRBS".toByteArray()).put(1).put(8).putShort(0)
                    out.putInt(seq++).putShort(RATE.toShort()).putShort(n.toShort())
                    for (i in 0 until n)
                        out.putShort((samples[i] * gain).toInt().coerceIn(-32768, 32767).toShort())
                    // A lost packet is just a short gap; keep going if the network drops for a moment
                    try { socket.send(DatagramPacket(out.array(), out.position(), target)) }
                    catch (e: java.io.IOException) { sleep(100) }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("irclient", "mic", e)
        } finally {
            record?.release()
        }
    }

    private companion object {
        const val RATE = 16000
        const val SAMPLES = 320
    }
}
