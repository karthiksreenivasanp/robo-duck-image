package com.roboduck.image.lossless

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Streaming OFDM receiver. Finds each frame's sync chirp with a matched
 * filter, reads the reference and signal symbols, then decodes the frame's
 * data with soft decisions and the Viterbi decoder, checking its CRC32.
 *
 * The two phones' sample clocks never match exactly. The receiver measures
 * the difference from how the tones' phases tilt from one symbol to the next,
 * and reads every symbol on a corrected, slightly stretched sample grid
 * (windowed-sinc interpolation), so long symbols stay clean even at 300 ppm.
 */
class OfdmReceiver(private val listener: Listener) {

    interface Listener {
        /** A frame of [kind] arrived; [payload] is null if it failed its CRC check. [quality] 0..1. */
        fun onFrame(kind: Int, payload: ByteArray?, quality: Float)
        /** A probe frame arrived: typical phase error of the tones, in degrees. */
        fun onProbe(phaseErrorDeg: Double) {}
    }

    private val mfSize = 8192
    private val mfValid = mfSize - Ofdm.PRE
    private val mfFft = Fft(mfSize)
    private val tplRe = DoubleArray(mfSize)
    private val tplIm = DoubleArray(mfSize)
    private val symFft = Fft(Ofdm.N)

    private var data = FloatArray(1 shl 19)
    private var base = 0
    private var len = 0
    private val end get() = base + len

    private var searchPos = 0
    private var framePos = -1.0
    private var frameKind = -1

    /** Receiver samples per sender sample, learned across frames. */
    var ratio = 1.0
        private set

    // per-frame timing state
    private var winPos = 0.0        // start of the window just read
    private var winStep = 0.0       // spacing used for it
    private var offset = 0.0        // how far that window sits from where it should

    var framesSeen = 0
        private set

    init {
        for (n in 0 until Ofdm.PRE) { tplRe[n] = Ofdm.chirpRe[n]; tplIm[n] = Ofdm.chirpIm[n] }
        mfFft.transform(tplRe, tplIm)
    }

    fun feed(samples: FloatArray, count: Int = samples.size) {
        if (len + count > data.size) data = data.copyOf(maxOf(data.size * 2, len + count))
        System.arraycopy(samples, 0, data, len, count)
        len += count
        process()
    }

    private fun sample(abs: Int): Float = if (abs - base in 0 until len) data[abs - base] else 0f

    private fun frameEnd(kind: Int) = framePos + Ofdm.frameSamples(kind) * ratio

    private fun process() {
        while (true) {
            if (framePos < 0) {
                if (end < searchPos + mfSize) return
                search()
            } else {
                val need = if (frameKind < 0) framePos + (Ofdm.PRE + Ofdm.GAP + 2 * Ofdm.SYM) * ratio + 64
                else frameEnd(frameKind) + 64
                if (end < need) return
                if (frameKind < 0) readSignal() else decodeFrame()
            }
            val keep = (if (framePos >= 0) minOf(searchPos.toDouble(), framePos) else searchPos.toDouble()).toInt() - 64
            val drop = minOf(keep - base, len)
            if (drop > len / 2 && drop > 0) {
                System.arraycopy(data, drop, data, 0, len - drop)
                base += drop
                len -= drop
            }
        }
    }

    /** Matched filter over one block; starts a frame at the first clear chirp peak (the direct sound, not an echo). */
    private fun search() {
        val re = DoubleArray(mfSize)
        val im = DoubleArray(mfSize)
        for (n in 0 until mfSize) re[n] = sample(searchPos + n).toDouble()
        mfFft.transform(re, im)
        for (k in 0 until mfSize) {
            val a = re[k]; val b = im[k]
            re[k] = a * tplRe[k] + b * tplIm[k]
            im[k] = b * tplRe[k] - a * tplIm[k]
        }
        mfFft.transform(re, im, inverse = true)
        val mag = DoubleArray(mfValid + 1) { re[it] * re[it] + im[it] * im[it] }
        val sorted = mag.copyOf().also { it.sort() }
        val floor = maxOf(sorted[sorted.size / 2], 1e-9)
        var first = -1
        for (m in mag.indices) if (mag[m] > THRESHOLD * floor) { first = m; break }
        if (first < 0) { searchPos += mfValid + 1; return }
        if (first + Ofdm.PRE / 2 > mfValid) { searchPos += maxOf(first - 8, 1); return }
        val stop = minOf(mfValid, first + Ofdm.PRE / 2)
        var best = first
        for (m in first..stop) if (mag[m] > mag[best]) best = m
        var pick = best
        for (m in first..best) {
            if (mag[m] >= 0.3 * mag[best] && (m == 0 || mag[m] >= mag[m - 1]) && (m == mfValid || mag[m] >= mag[m + 1])) { pick = m; break }
        }
        framePos = (searchPos + pick).toDouble()
        frameKind = -1
    }

    // ---- symbol access ----

    private val winRe = DoubleArray(Ofdm.N)
    private val winIm = DoubleArray(Ofdm.N)

    /** FFT of the window starting at [start] (receiver samples), read on the corrected grid. */
    private fun tonesAt(start: Double, outRe: DoubleArray, outIm: DoubleArray) {
        for (n in 0 until Ofdm.N) { winRe[n] = interp(start + n * ratio); winIm[n] = 0.0 }
        symFft.transform(winRe, winIm)
        for (c in 0 until Ofdm.NC) { outRe[c] = winRe[Ofdm.K_LO + c]; outIm[c] = winIm[Ofdm.K_LO + c] }
    }

    private fun interp(x: Double): Double {
        var i0 = floor(x).toInt()
        var p = ((x - i0) * PHASES + 0.5).toInt()
        if (p == PHASES) { p = 0; i0++ }
        val row = SINC[p]
        var acc = 0.0
        val first = i0 - TAPS / 2 + 1
        for (t in 0 until TAPS) acc += row[t] * sample(first + t)
        return acc
    }

    private val prevRe = DoubleArray(Ofdm.NC)
    private val prevIm = DoubleArray(Ofdm.NC)
    private val curRe = DoubleArray(Ofdm.NC)
    private val curIm = DoubleArray(Ofdm.NC)
    private val yRe = DoubleArray(Ofdm.NC)
    private val yIm = DoubleArray(Ofdm.NC)
    private val eRe = DoubleArray(Ofdm.NC)
    private val eIm = DoubleArray(Ofdm.NC)
    private var symbolsRead = 0

    private fun startFrame() {
        winStep = Ofdm.SYM * ratio
        winPos = framePos + (Ofdm.PRE + Ofdm.GAP + WIN_OFF) * ratio
        offset = 0.0
        symbolsRead = 0
        tonesAt(winPos, prevRe, prevIm)
    }

    /** Reads the next symbol and forms each tone's phase step from the previous one. */
    private fun next() {
        // nominal spacing, minus most of the misplacement measured so far
        winStep = Ofdm.SYM * ratio - 0.8 * offset
        winPos += winStep
        tonesAt(winPos, curRe, curIm)
        for (c in 0 until Ofdm.NC) {
            yRe[c] = curRe[c] * prevRe[c] + curIm[c] * prevIm[c]
            yIm[c] = curIm[c] * prevRe[c] - curRe[c] * prevIm[c]
        }
        System.arraycopy(curRe, 0, prevRe, 0, Ofdm.NC)
        System.arraycopy(curIm, 0, prevIm, 0, Ofdm.NC)
        symbolsRead++
    }

    /** Phase error of every tone against [e] after removing a timing [slip]; fills eRe/eIm. */
    private fun errors(pts: Array<Pair<Double, Int>>, expected: ((Int) -> Double)?, slip: Double) {
        for (c in 0 until Ofdm.NC) {
            val th = 2 * PI * (Ofdm.K_LO + c) * slip / Ofdm.N
            val cr = cos(th); val sn = sin(th)
            val ur = yRe[c] * cr + yIm[c] * sn
            val ui = yIm[c] * cr - yRe[c] * sn
            val e = expected?.invoke(c) ?: nearest(pts, ur, ui)
            val ce = cos(e); val se = sin(e)
            eRe[c] = ur * ce + ui * se
            eIm[c] = ui * ce - ur * se
        }
    }

    /** Weighted straight-line fit of the phase errors across tones: returns the extra slip (samples) and turn. */
    private fun fitLine(): Pair<Double, Double> {
        var sw = 0.0; var sk = 0.0; var skk = 0.0; var sp = 0.0; var skp = 0.0
        for (c in 0 until Ofdm.NC) {
            val r = atan2(eIm[c], eRe[c])
            val w = hypot(eRe[c], eIm[c])
            val k = (Ofdm.K_LO + c).toDouble()
            sw += w; sk += w * k; skk += w * k * k; sp += w * r; skp += w * k * r
        }
        val det = sw * skk - sk * sk
        if (abs(det) < 1e-12) return 0.0 to 0.0
        val slope = (sw * skp - sk * sp) / det
        val icpt = (sp - slope * sk) / sw
        return slope * Ofdm.N / (2 * PI) to icpt
    }

    /**
     * Coarse slip search for a known pattern: the slip (within [range] samples)
     * whose phase tilt lines up all tones best. Works even when the tilt is
     * large enough to wrap, where a straight-line fit would fail.
     */
    private fun searchSlip(expected: (Int) -> Double, range: Double): Double {
        for (c in 0 until Ofdm.NC) {
            val e = expected(c)
            val ce = cos(e); val se = sin(e)
            eRe[c] = yRe[c] * ce + yIm[c] * se
            eIm[c] = yIm[c] * ce - yRe[c] * se
        }
        var best = 0.0; var bestPow = -1.0
        var d = -range
        while (d <= range + 1e-9) {
            val w = -2 * PI * d / Ofdm.N
            val sr = cos(w); val si = sin(w)
            var rr = cos(w * Ofdm.K_LO); var ri = sin(w * Ofdm.K_LO)
            var ar = 0.0; var ai = 0.0
            for (c in 0 until Ofdm.NC) {
                ar += eRe[c] * rr - eIm[c] * ri
                ai += eRe[c] * ri + eIm[c] * rr
                val t = rr * sr - ri * si; ri = rr * si + ri * sr; rr = t
            }
            val pw = ar * ar + ai * ai
            if (pw > bestPow) { bestPow = pw; best = d }
            d += 0.25
        }
        return best
    }

    /**
     * Given the step each tone should show, measures the timing slip (phase tilt
     * across tones) and the common turn, removes both from the steps, learns the
     * clock ratio, and returns the RMS phase error left (radians).
     * [expected] null = use the nearest point of an [m]-point constellation.
     */
    private fun track(m: Int, expected: ((Int) -> Double)?): Double {
        val pts = Ofdm.points(m)
        // known pattern: search; data: start from the slip we put in on purpose when placing the window
        var slip = if (expected != null) searchSlip(expected, SLIP_RANGE) else winStep - Ofdm.SYM * ratio
        repeat(2) { errors(pts, expected, slip); slip += fitLine().first }
        errors(pts, expected, slip)
        val turn = fitLine().second
        var err2 = 0.0; var sw = 0.0
        val ct = cos(turn); val st = sin(turn)
        for (c in 0 until Ofdm.NC) {
            val th = 2 * PI * (Ofdm.K_LO + c) * slip / Ofdm.N + turn
            val cr = cos(th); val sn = sin(th)
            val ur = yRe[c] * cr + yIm[c] * sn
            val ui = yIm[c] * cr - yRe[c] * sn
            yRe[c] = ur; yIm[c] = ui
            val r = atan2(eIm[c] * ct - eRe[c] * st, eRe[c] * ct + eIm[c] * st)
            val w = hypot(ur, ui)
            err2 += w * r * r; sw += w
        }
        val mean = maxOf(sw / Ofdm.NC, 1e-12)
        for (c in 0 until Ofdm.NC) { yRe[c] /= mean; yIm[c] /= mean }
        // this window sat `slip` samples later than the last one should have allowed
        offset += slip
        log?.invoke("  sym %d slip %.3f offset %.2f ratio %.6f".format(symbolsRead, slip, offset, ratio))
        if (tracking) {
            val measured = (winStep - slip) / Ofdm.SYM
            val gain = if (symbolsRead <= 1) 0.8 else 0.2
            ratio += gain * (measured - ratio)
            ratio = ratio.coerceIn(1 - MAX_SKEW, 1 + MAX_SKEW)
        }
        return sqrt(err2 / maxOf(sw, 1e-12))
    }

    private fun nearest(pts: Array<Pair<Double, Int>>, re: Double, im: Double): Double {
        var best = 0.0; var bestScore = -1e300
        for ((ang, _) in pts) {
            val sc = re * cos(ang) + im * sin(ang)
            if (sc > bestScore) { bestScore = sc; best = ang }
        }
        return best
    }

    private fun readSignal() {
        startFrame()
        next()
        // which kind? compare the steps with each kind's pattern, allowing for a timing slip
        val saveRe = yRe.copyOf(); val saveIm = yIm.copyOf()
        val saveRatio = ratio; val saveOffset = offset
        var bestKind = -1
        var bestScore = 0.0
        val wasTracking = tracking
        for (k in 0 until Ofdm.KINDS) {
            System.arraycopy(saveRe, 0, yRe, 0, Ofdm.NC); System.arraycopy(saveIm, 0, yIm, 0, Ofdm.NC)
            ratio = saveRatio; offset = saveOffset
            val pat = Ofdm.signalBits[k]
            tracking = false
            val err = track(4) { c -> Ofdm.stepAngle(4, pat[2 * c] * 2 + pat[2 * c + 1]) }
            tracking = wasTracking
            val score = cos(err)
            if (score > bestScore) { bestScore = score; bestKind = k }
        }
        ratio = saveRatio; offset = saveOffset
        System.arraycopy(saveRe, 0, yRe, 0, Ofdm.NC); System.arraycopy(saveIm, 0, yIm, 0, Ofdm.NC)
        log?.invoke("frame at %.0f kind %d score %.2f ratio %.6f".format(framePos, bestKind, bestScore, ratio))
        if (bestKind < 0 || bestScore < 0.55) {
            searchPos = framePos.toInt() + Ofdm.PRE / 2
            framePos = -1.0
            return
        }
        val pat = Ofdm.signalBits[bestKind]
        track(4) { c -> Ofdm.stepAngle(4, pat[2 * c] * 2 + pat[2 * c + 1]) }
        frameKind = bestKind
    }

    private fun decodeFrame() {
        val kind = frameKind
        val nSym = Ofdm.dataSymbols(kind)
        framesSeen++
        if (kind == Ofdm.KIND_PROBE) {
            var errSum = 0.0
            for (s in 0 until nSym) {
                next()
                errSum += track(4) { c ->
                    val i = (s * Ofdm.NC + c) * 2
                    Ofdm.stepAngle(4, Ofdm.probeBits[i] * 2 + Ofdm.probeBits[i + 1])
                }
            }
            listener.onProbe(Math.toDegrees(errSum / nSym))
            listener.onFrame(kind, null, 1f)
        } else {
            val lv = Ofdm.levelOf(kind)
            val bpt = lv.bitsPerTone
            val cells = FloatArray(nSym * Ofdm.NC * bpt)
            var errSum = 0.0
            for (s in 0 until nSym) {
                next()
                errSum += track(lv.m, null)
                val soft = demap(lv.m)
                for (i in soft.indices) cells[s * Ofdm.NC * bpt + i] = soft[i].toFloat()
            }
            val bytes = Ofdm.frameBytes(kind) + 4
            val codedLen = Fec.codedLength(bytes * 8, lv.keep)
            val perm = Ofdm.permutation(kind)
            val soft = FloatArray(codedLen) { cells[perm[it]] }
            val bits = Fec.decode(soft, bytes * 8, lv.keep)
            val all = Fec.bitsToBytes(bits, bytes)
            val body = all.copyOf(bytes - 4)
            val crc = java.util.zip.CRC32().apply { update(body) }.value
            val got = ((all[bytes - 4].toLong() and 0xFF) shl 24) or ((all[bytes - 3].toLong() and 0xFF) shl 16) or
                ((all[bytes - 2].toLong() and 0xFF) shl 8) or (all[bytes - 1].toLong() and 0xFF)
            val quality = (1.0 - Math.toDegrees(errSum / nSym) / 30.0).coerceIn(0.0, 1.0).toFloat()
            listener.onFrame(kind, if (crc == got) body else null, quality)
        }
        searchPos = (frameEnd(kind) - Ofdm.TAIL * ratio).toInt()
        framePos = -1.0
        frameKind = -1
    }

    /** Soft bits (max-log) for every tone of the current step: positive means 1. */
    private fun demap(m: Int): DoubleArray {
        val pts = Ofdm.points(m)
        val bpt = if (m == 8) 3 else 2
        val out = DoubleArray(Ofdm.NC * bpt)
        val score = DoubleArray(m)
        for (c in 0 until Ofdm.NC) {
            for (i in 0 until m) { val a = pts[i].first; score[i] = yRe[c] * cos(a) + yIm[c] * sin(a) }
            for (j in 0 until bpt) {
                val mask = 1 shl (bpt - 1 - j)
                var one = -1e300; var zero = -1e300
                for (i in 0 until m) {
                    if (pts[i].second and mask != 0) { if (score[i] > one) one = score[i] }
                    else if (score[i] > zero) zero = score[i]
                }
                out[c * bpt + j] = one - zero
            }
        }
        return out
    }

    companion object {
        private const val THRESHOLD = 30.0
        private const val SLIP_RANGE = 8.0
        private const val MAX_SKEW = 0.0008
        /** Window starts this many samples into the guard: echoes up to (CP - 96) don't spill in. */
        private const val WIN_OFF = Ofdm.CP - 96
        private const val TAPS = 16
        private const val PHASES = 512
        private val SINC: Array<DoubleArray> = Array(PHASES) { p ->
            val frac = p.toDouble() / PHASES
            DoubleArray(TAPS) { t ->
                val x = (t - TAPS / 2 + 1) - frac
                val sinc = if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)
                val u = x / (TAPS / 2.0)
                val w = if (abs(u) >= 1) 0.0 else besselI0(8.0 * sqrt(1 - u * u)) / besselI0(8.0)
                sinc * w
            }
        }
        private fun besselI0(x: Double): Double {
            var sum = 1.0; var term = 1.0; var k = 1
            while (term > 1e-12 * sum) { term *= (x / (2 * k)) * (x / (2 * k)); sum += term; k++ }
            return sum
        }
        /** For tests: turn clock tracking off. */
        @JvmStatic var tracking = true
        /** For tests: diagnostics. */
        @JvmStatic var log: ((String) -> Unit)? = null
    }
}
