package com.roboduck.image.lossless

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Original mode's fast modem: OFDM. 833 tones between 1.0 and 10 kHz are sent
 * at once; each tone carries 2 or 3 bits per 116 ms symbol as a change of phase
 * from the previous symbol (differential PSK, so no channel equalisation is
 * needed). Long symbols with a 23 ms guard keep room echoes from smearing one
 * symbol into the next. Every frame starts with a 46 ms chirp that the
 * receiver finds with a matched filter, then a reference symbol, then a
 * "signal" symbol saying what kind of frame it is.
 */
object Ofdm {
    const val FS = 44100
    const val N = 4096                  // FFT size: tones 10.8 Hz apart
    const val CP = 1024                 // cyclic prefix: absorbs echoes up to 23 ms
    const val SYM = N + CP              // 116 ms per symbol
    const val K_LO = 96                 // 1.03 kHz
    const val K_HI = 928                // 9.99 kHz
    const val NC = K_HI - K_LO + 1      // 833 tones
    const val PRE = 2048                // sync chirp length (46 ms)
    const val GAP = 256
    const val TAIL = 441                // 10 ms quiet after each frame
    private const val PRE_F0 = 900.0
    private const val PRE_F1 = 10500.0

    // Frame kinds (told apart by the signal symbol)
    const val KIND_CTRL = 0
    const val KIND_PROBE = 1
    const val KIND_DATA0 = 2            // + speed level
    const val KINDS = 5

    /** Speed levels: tones' phase steps (4 or 8) and code rate. */
    class Level(val m: Int, val keep: IntArray, val name: String) {
        val bitsPerTone = if (m == 8) 3 else 2
    }
    val LEVELS = arrayOf(
        Level(4, Fec.RATE_1_2, "steady"),   // ~6 kbps
        Level(4, Fec.RATE_3_4, "quick"),    // ~9 kbps
        Level(8, Fec.RATE_3_4, "fast")      // ~13 kbps
    )

    const val CTRL_BYTES = 150              // control frame payload (CRC added)
    const val DATA_BYTES = 2048             // file bytes per data frame
    const val DATA_HEADER = 11              // type, file id, index, length
    const val PROBE_SYMBOLS = 6

    /** Payload bytes (before CRC) and symbol count for each kind. */
    fun frameBytes(kind: Int) = if (kind >= KIND_DATA0) DATA_HEADER + DATA_BYTES else CTRL_BYTES
    fun levelOf(kind: Int) = if (kind >= KIND_DATA0) LEVELS[kind - KIND_DATA0] else LEVELS[0]
    fun dataSymbols(kind: Int): Int {
        if (kind == KIND_PROBE) return PROBE_SYMBOLS
        val lv = levelOf(kind)
        val coded = Fec.codedLength((frameBytes(kind) + 4) * 8, lv.keep)
        return (coded + NC * lv.bitsPerTone - 1) / (NC * lv.bitsPerTone)
    }
    fun frameSamples(kind: Int) = PRE + GAP + (2 + dataSymbols(kind)) * SYM + TAIL

    // ---- shared tables ----
    private val fft = Fft(N)
    val chirp: FloatArray = FloatArray(PRE).also { c ->
        var ph = 0.0
        for (n in 0 until PRE) {
            val t = n.toDouble() / PRE
            val f = PRE_F0 + (PRE_F1 - PRE_F0) * t
            val edge = minOf(1.0, minOf(t, 1 - t) / 0.08)
            c[n] = (sin(ph) * edge).toFloat()
            ph += 2 * PI * f / FS
        }
    }
    /** Analytic (complex) version of the chirp for the receiver's matched filter. */
    val chirpRe = DoubleArray(PRE)
    val chirpIm = DoubleArray(PRE)
    init {
        var ph = 0.0
        for (n in 0 until PRE) {
            val t = n.toDouble() / PRE
            val f = PRE_F0 + (PRE_F1 - PRE_F0) * t
            val edge = minOf(1.0, minOf(t, 1 - t) / 0.08)
            chirpRe[n] = cos(ph) * edge
            chirpIm[n] = sin(ph) * edge
            ph += 2 * PI * f / FS
        }
    }

    /** Known reference phases (one per tone) and each kind's signal pattern. */
    val refPhase = DoubleArray(NC).also { r -> val g = java.util.Random(7); for (i in 0 until NC) r[i] = PI / 4 + PI / 2 * g.nextInt(4) }
    val signalBits: Array<IntArray> = Array(KINDS) { k -> val g = java.util.Random(100L + k); IntArray(NC * 2) { g.nextInt(2) } }
    val probeBits: IntArray = java.util.Random(200).let { g -> IntArray(PROBE_SYMBOLS * NC * 2) { g.nextInt(2) } }

    /** Gray-coded phase step for [bits] (2 or 3 bits). */
    private val GRAY4 = intArrayOf(0, 1, 3, 2)          // index -> Gray value
    private val GRAY8 = intArrayOf(0, 1, 3, 2, 6, 7, 5, 4)
    fun stepAngle(m: Int, value: Int): Double {
        val gray = if (m == 8) GRAY8 else GRAY4
        val idx = gray.indexOf(value)
        return if (m == 8) PI / 8 + idx * PI / 4 else PI / 4 + idx * PI / 2
    }
    /** Points of the step constellation: angle and the bits it stands for. */
    fun points(m: Int): Array<Pair<Double, Int>> = Array(m) { idx ->
        val gray = if (m == 8) GRAY8 else GRAY4
        (if (m == 8) PI / 8 + idx * PI / 4 else PI / 4 + idx * PI / 2) to gray[idx]
    }

    /** Fixed bit shuffle per kind, so neighbouring coded bits land on distant tones and symbols. */
    private val perms = HashMap<Int, IntArray>()
    fun permutation(kind: Int): IntArray = perms.getOrPut(kind) {
        val size = dataSymbols(kind) * NC * levelOf(kind).bitsPerTone
        val p = IntArray(size) { it }
        val g = java.util.Random(31L + kind)
        for (i in size - 1 downTo 1) { val j = g.nextInt(i + 1); val t = p[i]; p[i] = p[j]; p[j] = t }
        p
    }

    /** Gentle tilt so the high tones are softer (less hiss). */
    private val toneGain = DoubleArray(NC) { i -> val f = (K_LO + i) * FS.toDouble() / N; 1.0 / sqrt(1 + (f / 8000.0) * (f / 8000.0)) }

    // ---- transmitter ----

    /** One frame of sound for [kind] carrying [payload] (padded to the frame size; CRC32 added). */
    fun frame(kind: Int, payload: ByteArray): FloatArray {
        val nSym = dataSymbols(kind)
        val out = FloatArray(frameSamples(kind))
        for (n in 0 until PRE) out[n] = 0.42f * chirp[n]
        val phase = refPhase.copyOf()
        var pos = PRE + GAP
        writeSymbol(out, pos, phase); pos += SYM
        // signal symbol
        stepAll(phase, 4) { c -> signalBits[kind][2 * c] * 2 + signalBits[kind][2 * c + 1] }
        writeSymbol(out, pos, phase); pos += SYM
        val lv = levelOf(kind)
        val bpt = lv.bitsPerTone
        val cells: IntArray = if (kind == KIND_PROBE) probeBits else {
            val bytes = ByteArray(frameBytes(kind))
            payload.copyInto(bytes, 0, 0, minOf(payload.size, bytes.size))
            val crc = java.util.zip.CRC32().apply { update(bytes) }.value
            val withCrc = bytes + byteArrayOf((crc shr 24).toByte(), (crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte())
            val coded = Fec.encode(Fec.bytesToBits(withCrc), lv.keep)
            val perm = permutation(kind)
            val cells = IntArray(perm.size)
            for (i in coded.indices) cells[perm[i]] = coded[i]
            cells
        }
        val m = if (kind == KIND_PROBE) 4 else lv.m
        val b = if (kind == KIND_PROBE) 2 else bpt
        for (s in 0 until nSym) {
            stepAll(phase, m) { c -> var v = 0; for (j in 0 until b) v = (v shl 1) or cells[(s * NC + c) * b + j]; v }
            writeSymbol(out, pos, phase); pos += SYM
        }
        // level and soft limit (OFDM has high peaks)
        var e = 0.0
        for (i in PRE + GAP until pos) e += out[i] * out[i]
        val rms = sqrt(e / (pos - PRE - GAP))
        val g = 0.16 / maxOf(rms, 1e-9)
        for (i in PRE + GAP until pos) out[i] = (0.6 * tanh(out[i] * g / 0.6)).toFloat()
        return out
    }

    private inline fun stepAll(phase: DoubleArray, m: Int, value: (Int) -> Int) {
        for (c in 0 until NC) phase[c] += stepAngle(m, value(c))
    }

    private fun writeSymbol(out: FloatArray, at: Int, phase: DoubleArray) {
        val re = DoubleArray(N)
        val im = DoubleArray(N)
        for (c in 0 until NC) {
            val k = K_LO + c
            re[k] = toneGain[c] * cos(phase[c]); im[k] = toneGain[c] * sin(phase[c])
            re[N - k] = re[k]; im[N - k] = -im[k]
        }
        fft.transform(re, im, inverse = true)
        for (n in 0 until N) out[at + CP + n] = re[n].toFloat()
        for (n in 0 until CP) out[at + n] = re[N - CP + n].toFloat()
    }

    fun angle(re: Double, im: Double) = atan2(im, re)
}
