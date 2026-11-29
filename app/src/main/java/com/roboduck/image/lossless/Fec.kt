package com.roboduck.image.lossless

/**
 * Forward error correction for Original mode: the classic K=7 convolutional
 * code (generators 133 and 171 octal, as in Wi-Fi), punctured to higher rates,
 * with a soft-decision Viterbi decoder. Soft values: positive means "1",
 * larger means more certain, 0 means unknown (also used for punctured bits).
 */
object Fec {
    private const val G0 = 0x5B // 133 octal
    private const val G1 = 0x79 // 171 octal
    private const val STATES = 64
    const val TAIL = 6

    /** Keep-patterns over the coded bit stream (A0 B0 A1 B1 ...), per code rate. */
    val RATE_1_2 = intArrayOf(1, 1)
    val RATE_3_4 = intArrayOf(1, 1, 1, 0, 0, 1)

    private fun parity(x: Int) = Integer.bitCount(x) and 1

    /** Coded length for [infoBits] information bits (tail included) under [keep]. */
    fun codedLength(infoBits: Int, keep: IntArray): Int {
        val raw = 2 * (infoBits + TAIL)
        val ones = keep.count { it == 1 }
        val full = raw / keep.size
        var n = full * ones
        for (i in 0 until raw % keep.size) if (keep[i] == 1) n++
        return n
    }

    /** Largest number of information bits whose coded length fits [capacity]. */
    fun infoCapacity(capacity: Int, keep: IntArray): Int {
        var lo = 0
        var hi = capacity
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (codedLength(mid, keep) <= capacity) lo = mid else hi = mid - 1
        }
        return lo
    }

    fun encode(bits: IntArray, keep: IntArray): IntArray {
        val out = IntArray(codedLength(bits.size, keep))
        var state = 0
        var raw = 0
        var o = 0
        val total = bits.size + TAIL
        for (i in 0 until total) {
            val b = if (i < bits.size) bits[i] else 0
            val reg = ((state shl 1) or b) and 0x7F
            val a = parity(reg and G0)
            val c = parity(reg and G1)
            if (keep[raw % keep.size] == 1) out[o++] = a
            raw++
            if (keep[raw % keep.size] == 1) out[o++] = c
            raw++
            state = reg and 0x3F
        }
        return out
    }

    /** Soft-decision Viterbi. [soft] holds the received (punctured) coded values. */
    fun decode(soft: FloatArray, infoBits: Int, keep: IntArray): IntArray {
        val steps = infoBits + TAIL
        // de-puncture
        val a = FloatArray(steps)
        val c = FloatArray(steps)
        var raw = 0
        var o = 0
        for (i in 0 until steps) {
            if (keep[raw % keep.size] == 1) a[i] = soft.getOrElse(o++) { 0f }
            raw++
            if (keep[raw % keep.size] == 1) c[i] = soft.getOrElse(o++) { 0f }
            raw++
        }
        var metric = FloatArray(STATES) { if (it == 0) 0f else -1e9f }
        var next = FloatArray(STATES)
        val decisions = Array(steps) { ByteArray(STATES) }
        for (i in 0 until steps) {
            java.util.Arrays.fill(next, -1e30f)
            for (s in 0 until STATES) {
                val m = metric[s]
                if (m < -1e8f) continue
                for (b in 0..1) {
                    val reg = ((s shl 1) or b) and 0x7F
                    val ns = reg and 0x3F
                    val ea = parity(reg and G0)
                    val ec = parity(reg and G1)
                    val bm = (if (ea == 1) a[i] else -a[i]) + (if (ec == 1) c[i] else -c[i])
                    val cand = m + bm
                    if (cand > next[ns]) {
                        next[ns] = cand
                        decisions[i][ns] = s.toByte()
                    }
                }
            }
            val t = metric; metric = next; next = t
        }
        // trace back from state 0 (the tail flushes the encoder to zero)
        val out = IntArray(infoBits)
        var s = 0
        for (i in steps - 1 downTo 0) {
            val prev = decisions[i][s].toInt() and 0xFF
            if (i < infoBits) out[i] = s and 1
            s = prev
        }
        return out
    }

    fun bytesToBits(b: ByteArray): IntArray =
        IntArray(b.size * 8) { (b[it / 8].toInt() shr (7 - it % 8)) and 1 }

    fun bitsToBytes(bits: IntArray, nBytes: Int): ByteArray =
        ByteArray(nBytes) { i -> var v = 0; for (k in 0 until 8) v = (v shl 1) or bits[i * 8 + k]; v.toByte() }
}
