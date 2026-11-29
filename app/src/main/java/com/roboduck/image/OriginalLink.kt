package com.roboduck.image

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import android.os.SystemClock
import com.roboduck.image.lossless.OfdmReceiver
import com.roboduck.image.lossless.ReceiverSession
import com.roboduck.image.lossless.SenderSession
import kotlin.math.sqrt

/**
 * Original mode's audio link: one thread keeps the speaker fed from the
 * session (sender or receiver), the microphone thread feeds the OFDM
 * receiver, and the two take turns. While this phone is talking (and a
 * moment after) the microphone's sound is replaced by silence, so it never
 * decodes itself.
 */
class OriginalLink(
    audioManager: AudioManager,
    private val sender: SenderSession?,
    private val receiver: ReceiverSession?,
    private val cb: Callback
) {
    interface Callback {
        fun onLevel(rms: Float)
        fun onSpectrum(columns: List<FloatArray>)
        fun onMicError()
    }

    private val lock = Any()
    @Volatile private var running = true
    @Volatile private var talking = false
    @Volatile private var quietUntil = 0L

    private val ofdm = OfdmReceiver(object : OfdmReceiver.Listener {
        override fun onFrame(kind: Int, payload: ByteArray?, quality: Float) {
            val now = SystemClock.elapsedRealtime()
            synchronized(lock) {
                sender?.onFrame(kind, payload, quality, now)
                receiver?.onFrame(kind, payload, quality, now)
            }
        }

        override fun onProbe(phaseErrorDeg: Double) {
            synchronized(lock) { receiver?.onProbe(phaseErrorDeg) }
        }
    })

    private val silence = FloatArray(4096)

    private val recorder = Recorder(audioManager, { f, n ->
        val deaf = talking || SystemClock.elapsedRealtime() < quietUntil
        if (deaf) ofdm.feed(if (n <= silence.size) silence else FloatArray(n), n) else ofdm.feed(f, n)
    }, object : Recorder.Callback {
        override fun onLevel(rms: Float) = cb.onLevel(rms)
        override fun onSpectrum(columns: List<FloatArray>) = cb.onSpectrum(columns)
        override fun onError() = cb.onMicError()
    })

    private val speaker = object : Thread("original-speaker") {
        override fun run() = speak()
    }

    fun start() {
        recorder.start()
        speaker.start()
    }

    fun stop() {
        running = false
        recorder.cancel()
    }

    /** Runs [block] with the session locked (for reading its state from the UI). */
    fun <T> read(block: () -> T): T = synchronized(lock) { block() }

    private fun next(): FloatArray? {
        val now = SystemClock.elapsedRealtime()
        return synchronized(lock) { sender?.next(now) ?: receiver?.next(now) }
    }

    private fun speak() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rate = 44100
        val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, 16384))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            return
        }
        val buf = ShortArray(2205)
        var written = 0L
        try {
            track.play()
            while (running) {
                var wave = next()
                if (wave == null) { SystemClock.sleep(20); continue }
                talking = true
                // a moment of silence first: some phones fade the speaker in after a pause
                val lead = ShortArray(if (written == 0L) rate / 5 else rate / 8)
                track.write(lead, 0, lead.size); written += lead.size
                // play everything the session has to say in one go
                while (wave != null && running) {
                    var i = 0
                    while (i < wave.size && running) {
                        val n = minOf(buf.size, wave.size - i)
                        var sum = 0.0
                        for (j in 0 until n) {
                            val v = wave[i + j]
                            buf[j] = (v * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                            sum += v * v
                        }
                        var off = 0
                        while (off < n && running) {
                            val w = track.write(buf, off, n - off)
                            if (w < 0) { running = false; break }
                            off += w
                        }
                        written += off
                        i += n
                        cb.onLevel(sqrt(sum / n).toFloat())
                    }
                    wave = next()
                }
                // wait until it has really left the speaker
                val deadline = SystemClock.elapsedRealtime() + 3000
                while (running && (track.playbackHeadPosition.toLong() and 0xFFFFFFFFL) < written &&
                    SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(10)
                val now = SystemClock.elapsedRealtime()
                quietUntil = now + 150
                talking = false
                synchronized(lock) { sender?.played(now); receiver?.played(now) }
            }
        } finally {
            try { track.stop() } catch (_: Exception) {}
            track.release()
        }
    }
}
