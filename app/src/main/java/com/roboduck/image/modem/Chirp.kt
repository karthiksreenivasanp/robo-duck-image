package com.roboduck.image.modem

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Sound design and framing shared by sender and receiver.
 *
 * Modelled on measurements of R2-D2's chatter (pitch mostly 0.8-3.6 kHz,
 * warbling 20-30 times a second, faint overtones, ~0.4 s sounds with ~80 ms
 * gaps). Each note is a 35 ms "wee-oo" warble: the pitch rises and falls
 * once across 1.0-3.6 kHz (a ~29 Hz warble). A note starts at one of 128
 * points of that warble, which carries 7 bits. Notes are joined by 2 ms
 * pitch glides, so a sentence is one smooth, click-free warble, and the
 * sentences are separated by short gaps. Every sentence opens with the same
 * note ([PHRASE_SYNC]) so the receiver can get back in step if either
 * phone's audio skipped for a moment.
 */
object Chirp {
    const val SAMPLE_RATE = 44100
    const val BITS = 7
    const val N = 1 shl BITS              // 128 different notes
    const val L = 1536                    // samples per note (34.8 ms)
    const val GUARD = 96                  // samples of pitch glide between notes (2.2 ms)
    const val PERIOD = L + GUARD
    const val STEP = L / N                // 12 samples between neighbouring start points
    const val F_LOW = 1000.0
    const val BANDWIDTH = 2600.0          // warbles between 1.0 and 3.6 kHz
    /** Overtones (2nd, 3rd) mixed into every note, like R2-D2's slightly electronic tone. */
    const val H2 = 0.13                   // about -18 dB
    const val H3 = 0.05                   // about -26 dB

    // Sentences: note counts (0.25-0.75 s, R2-D2's are mostly 0.1-1.4 s) and the
    // gap after each (75-100 ms; R2-D2's are mostly 25-215 ms), cycling.
    private val PHRASE = intArrayOf(8, 16, 11, 20, 6, 13, 18, 9, 15, 12)
    private val PAUSE = intArrayOf(3300, 4000, 3400, 4400, 3300, 3800, 4200, 3500, 3900, 3600)
    private val PHRASE_END = IntArray(PHRASE.size).also { var c = 0; for (i in PHRASE.indices) { c += PHRASE[i]; it[i] = c } }
    private val CYCLE = PHRASE.sum()
    const val FADE = 80                   // samples of fade at each phrase edge (1.8 ms)

    // Framing
    const val PREAMBLE = 10
    const val SYNC_A = 37
    const val SYNC_B = 90
    const val MAGIC = 0x55
    const val PHRASE_SYNC = 0             // the note that opens every phrase
    const val FIRST_PAUSE = 4000          // gap between the header and the first sentence
    const val RESYNC_RANGE = 1600         // how far (samples) the receiver looks for a phrase start

    // Error correction: RS(127,99) over GF(128): fixes 14 wrong or 28 unsure notes per block.
    const val PARITY = 28
    const val DATA_PER_CW = ReedSolomon.ORDER - PARITY    // 99
    const val CW_LEN = ReedSolomon.ORDER                  // 127
    /**
     * Blocks are sent 4 at a time, note by note across the 4 (so a burst of noise is
     * spread thin over all 4), with the data placed so that it still arrives in
     * picture order: data note j of a group belongs to block j % size, slot j / size.
     */
    const val GROUP = 4
    const val HEADER_DATA = 9
    const val HEADER_PARITY = 16
    const val HEADER_LEN = HEADER_DATA + HEADER_PARITY    // 25

    /** Instantaneous pitch of note [k] at sample [n] (0..L). */
    fun freq(k: Int, n: Int): Double {
        val u = n.toDouble() / L + k.toDouble() / N
        val f = u - Math.floor(u)
        val tri = 1.0 - Math.abs(2.0 * f - 1.0)
        return F_LOW + BANDWIDTH * tri
    }

    /** One sample of a note's tone: the pitch plus faint overtones (phase in radians). */
    fun voice(phase: Double): Double =
        (sin(phase) + H2 * sin(2 * phase) + H3 * sin(3 * phase)) / (1 + H2 + H3)

    /** Pitch at the start (and, since the swoop is periodic, the end) of note [k]. */
    fun edgeFreq(k: Int): Double = freq(k, 0)

    /**
     * Sentence intonation, like R2-D2's questions and sighs: each sentence's notes
     * are shifted up or down together along a slow melodic shape (rise, fall, arch,
     * dip...). Both phones know the shapes, so the receiver follows them exactly.
     */
    private const val INTONATION = 230.0  // Hz at the shape's extremes
    private val SHAPES: Array<(Double) -> Double> = arrayOf(
        { t -> -1 + 2 * t },                          // rising, like a question
        { t -> Math.sin(Math.PI * t) * 2 - 1 },       // arch
        { t -> 1 - 2 * t },                           // falling, like a sigh
        { t -> 0.6 * Math.cos(3 * Math.PI * t) },     // wobble
        { t -> 1 - 2 * Math.sin(Math.PI * t) },       // dip
        { t -> -0.8 + 1.8 * t * t }                   // slow then sharp rise
    )

    /** Pitch shift (Hz) of data note [index]; [opener] = the sync note just before it. */
    fun intonation(index: Int, opener: Boolean = false): Double {
        val p = index % CYCLE
        var j = 0
        while (PHRASE_END[j] <= p) j++
        val start = if (j == 0) 0 else PHRASE_END[j - 1]
        val m = PHRASE[j]
        val t = if (opener) 0.0 else (p - start + 1).toDouble() / m
        return INTONATION * SHAPES[j % SHAPES.size](t)
    }

    /** Breath (in samples) after data note number [index], or 0 inside a phrase. */
    fun pauseAfter(index: Int): Int {
        val p = index % CYCLE + 1
        for (i in PHRASE_END.indices) if (PHRASE_END[i] == p) return PAUSE[i]
        return 0
    }

    /** Correlation templates (cos and sin) for every note, phase starting at 0. */
    class Templates {
        val cosT = FloatArray(N * L)
        val sinT = FloatArray(N * L)

        init {
            for (k in 0 until N) {
                var phase = 0.0
                for (n in 0 until L) {
                    cosT[k * L + n] = cos(phase).toFloat()
                    sinT[k * L + n] = sin(phase).toFloat()
                    phase += 2 * PI * freq(k, n) / SAMPLE_RATE
                }
            }
        }
    }

    /** Seconds of sound for the data part of a [byteLen]-byte picture (for "time left"). */
    fun dataSeconds(byteLen: Int): Double {
        val n = codewordCount(byteLen) * CW_LEN
        var samples = FIRST_PAUSE.toLong() + PERIOD       // first breath + first phrase note
        for (i in 0 until n) {
            val p = pauseAfter(i)
            samples += if (p > 0 && i < n - 1) (L + p + PERIOD).toLong() else PERIOD.toLong()
        }
        return samples.toDouble() / SAMPLE_RATE
    }

    fun groupSize(cwCount: Int, group: Int): Int = minOf(GROUP, cwCount - group * GROUP)

    fun dataSymbolCount(byteLen: Int): Int = (byteLen * 8 + BITS - 1) / BITS

    fun codewordCount(byteLen: Int): Int =
        (dataSymbolCount(byteLen) + DATA_PER_CW - 1) / DATA_PER_CW

    fun bytesToSymbols(bytes: ByteArray): IntArray {
        val out = IntArray(dataSymbolCount(bytes.size))
        var acc = 0
        var bits = 0
        var idx = 0
        for (b in bytes) {
            acc = (acc shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= BITS) {
                bits -= BITS
                out[idx++] = (acc shr bits) and (N - 1)
            }
            acc = acc and ((1 shl bits) - 1)
        }
        if (bits > 0) out[idx] = (acc shl (BITS - bits)) and (N - 1)
        return out
    }

    fun symbolsToBytes(symbols: IntArray, count: Int, byteLen: Int): ByteArray {
        val out = ByteArray(byteLen)
        var acc = 0
        var bits = 0
        var idx = 0
        for (i in 0 until count) {
            if (idx >= byteLen) break
            acc = (acc shl BITS) or (symbols[i] and (N - 1))
            bits += BITS
            if (bits >= 8) {
                bits -= 8
                out[idx++] = (acc shr bits).toByte()
                acc = acc and ((1 shl bits) - 1)
            }
        }
        return if (idx == byteLen) out else out.copyOf(idx)
    }
}
