package com.roboduck.image.lossless

import com.roboduck.image.modem.ChirpEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Original mode's conversation between the two phones (one speaks at a time).
 *
 *  sender                               receiver
 *  hello + PROBE + OFFER   ------->
 *                          <-------     "bwee?" + ACCEPT (speed it can take)
 *  DATA x n + END          ------->
 *                          <-------     REPORT (what is missing, speed for next batch)
 *  missing + new DATA + END ------>
 *   ...
 *                          <-------     DONE (all parts there, SHA-256 matches)
 *  goodbye
 *
 * Every frame carries a CRC32; the whole file is checked with SHA-256. Both
 * sides are plain state machines driven by the app (or a simulation):
 * [next] gives the sound to play now, [played] says it finished, [onFrame]
 * hands in what the phone heard.
 */
object Msg {
    const val OFFER = 1
    const val END = 2
    const val REPORT = 3
    const val DONE = 4
    const val ACCEPT = 5
    const val DATA = 0xD0

    const val MAX_RANGES = 22

    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    class Offer(val fileId: Int, val size: Int, val packets: Int, val sha: ByteArray, val name: String, val mime: String)

    fun offer(o: Offer): ByteArray = ByteBuffer.allocate(Ofdm.CTRL_BYTES).apply {
        put(OFFER.toByte()); putInt(o.fileId); putInt(o.size); putInt(o.packets); put(o.sha)
        val n = o.name.toByteArray(Charsets.UTF_8).let { if (it.size > 60) it.copyOf(60) else it }
        val m = o.mime.toByteArray(Charsets.UTF_8).let { if (it.size > 40) it.copyOf(40) else it }
        put(n.size.toByte()); put(n); put(m.size.toByte()); put(m)
    }.array()

    fun readOffer(p: ByteArray): Offer? = runCatching {
        val b = ByteBuffer.wrap(p)
        if (b.get().toInt() != OFFER) return null
        val id = b.int; val size = b.int; val packets = b.int
        val sha = ByteArray(32).also { b.get(it) }
        val name = ByteArray(b.get().toInt() and 0xFF).also { b.get(it) }
        val mime = ByteArray(b.get().toInt() and 0xFF).also { b.get(it) }
        Offer(id, size, packets, sha, String(name, Charsets.UTF_8), String(mime, Charsets.UTF_8))
    }.getOrNull()

    fun accept(fileId: Int, level: Int, errDeg: Double): ByteArray = ByteBuffer.allocate(Ofdm.CTRL_BYTES).apply {
        put(ACCEPT.toByte()); putInt(fileId); put(level.toByte()); putShort((errDeg * 10).toInt().coerceIn(0, 30000).toShort())
    }.array()

    fun end(fileId: Int, round: Int, sentUpTo: Int, batch: Int): ByteArray = ByteBuffer.allocate(Ofdm.CTRL_BYTES).apply {
        put(END.toByte()); putInt(fileId); put(round.toByte()); putInt(sentUpTo); putShort(batch.toShort())
    }.array()

    /** [ranges] = (first missing part, count); [coveredUpTo] = parts below this are fully described. */
    class Report(val fileId: Int, val round: Int, val level: Int, val have: Int, val coveredUpTo: Int, val ranges: List<Pair<Int, Int>>)

    fun report(r: Report): ByteArray = ByteBuffer.allocate(Ofdm.CTRL_BYTES).apply {
        put(REPORT.toByte()); putInt(r.fileId); put(r.round.toByte()); put(r.level.toByte()); putInt(r.have); putInt(r.coveredUpTo)
        put(r.ranges.size.toByte())
        for ((s, n) in r.ranges) { putInt(s); putShort(n.coerceAtMost(0xFFFF).toShort()) }
    }.array()

    fun readReport(p: ByteArray): Report? = runCatching {
        val b = ByteBuffer.wrap(p)
        if (b.get().toInt() != REPORT) return null
        val id = b.int; val round = b.get().toInt() and 0xFF; val level = b.get().toInt(); val have = b.int; val covered = b.int
        val n = b.get().toInt()
        Report(id, round, level, have, covered, List(n) { b.int to (b.short.toInt() and 0xFFFF) })
    }.getOrNull()

    fun done(fileId: Int, ok: Boolean): ByteArray = ByteBuffer.allocate(Ofdm.CTRL_BYTES).apply {
        put(DONE.toByte()); putInt(fileId); put(if (ok) 1 else 0)
    }.array()

    fun data(fileId: Int, index: Int, file: ByteArray): ByteArray {
        val start = index * Ofdm.DATA_BYTES
        val len = minOf(Ofdm.DATA_BYTES, file.size - start)
        return ByteBuffer.allocate(Ofdm.DATA_HEADER + Ofdm.DATA_BYTES).apply {
            put(DATA.toByte()); putInt(fileId); putInt(index); putShort(len.toShort()); put(file, start, len)
        }.array()
    }

    fun type(p: ByteArray) = p[0].toInt() and 0xFF
    fun fileIdOf(p: ByteArray) = ByteBuffer.wrap(p, 1, 4).int

    /** Speed level for a measured phase error (degrees). */
    fun levelFor(errDeg: Double) = when {
        errDeg < 8.5 -> 2
        errDeg < 12.0 -> 1
        else -> 0
    }

    val GAP = FloatArray(Ofdm.FS / 20)      // 50 ms between frames
    fun join(vararg parts: FloatArray): FloatArray {
        val out = FloatArray(parts.sumOf { it.size })
        var o = 0
        for (p in parts) { p.copyInto(out, o); o += p.size }
        return out
    }
}

class SenderSession(
    private val file: ByteArray,
    name: String,
    mime: String,
    fileId: Int = java.util.Random().nextInt()
) {
    enum class Phase { OFFERING, SENDING, WAITING, FINISHED, FAILED }

    val packets = maxOf(1, (file.size + Ofdm.DATA_BYTES - 1) / Ofdm.DATA_BYTES)
    val offer = Msg.Offer(fileId, file.size, packets, Msg.sha256(file), name, mime)

    var phase = Phase.OFFERING
        private set
    var level = 0
        private set
    /** Parts the receiver has confirmed. */
    var confirmed = 0
        private set
    /** Parts sent at least once. */
    var sentUpTo = 0
        private set
    var resent = 0
        private set
    var failure: String? = null
        private set

    private val acked = BooleanArray(packets)
    private val batch = ArrayDeque<Int>()
    private var batchSize = 0
    private var round = 0
    private var attempts = 0
    private var deadline = Long.MAX_VALUE
    private var endPending = false
    private var goodbyePending = false
    /** After hearing the other phone, give its speaker and our microphone a moment before talking. */
    private var quietUntil = 0L

    fun next(now: Long): FloatArray? {
        if (now < quietUntil) return null
        when (phase) {
            Phase.OFFERING -> if (now >= deadline || attempts == 0 && deadline == Long.MAX_VALUE) {
                if (attempts >= OFFER_TRIES) return fail("No answer. Is the other phone listening in Original mode?")
                attempts++
                deadline = Long.MAX_VALUE
                val probe = Ofdm.frame(Ofdm.KIND_PROBE, ByteArray(0))
                val off = Ofdm.frame(Ofdm.KIND_CTRL, Msg.offer(offer))
                return if (attempts == 1) Msg.join(ChirpEncoder.hello(), probe, Msg.GAP, off, Msg.GAP)
                else Msg.join(probe, Msg.GAP, off, Msg.GAP)
            }
            Phase.SENDING -> {
                if (batch.isNotEmpty()) {
                    val i = batch.removeFirst()
                    if (i >= sentUpTo) sentUpTo = i + 1 else resent++
                    return Msg.join(Ofdm.frame(Ofdm.KIND_DATA0 + level, Msg.data(offer.fileId, i, file)), Msg.GAP)
                }
                return askForReport()
            }
            Phase.WAITING -> if (now >= deadline) {
                if (attempts >= REPORT_TRIES) return fail("Lost contact with the other phone.")
                return askForReport()
            }
            Phase.FINISHED -> if (goodbyePending) { goodbyePending = false; return ChirpEncoder.goodbye() }
            Phase.FAILED -> {}
        }
        return null
    }

    private fun askForReport(): FloatArray {
        attempts++
        phase = Phase.WAITING
        endPending = true
        deadline = Long.MAX_VALUE
        return Msg.join(Ofdm.frame(Ofdm.KIND_CTRL, Msg.end(offer.fileId, round, sentUpTo, batchSize)), Msg.GAP)
    }

    fun played(now: Long) {
        if (phase == Phase.OFFERING || phase == Phase.WAITING) deadline = now + REPLY_WAIT_MS
    }

    fun onFrame(kind: Int, payload: ByteArray?, quality: Float, now: Long) {
        if (kind != Ofdm.KIND_CTRL || payload == null) return
        if (Msg.fileIdOf(payload) != offer.fileId) return
        quietUntil = now + TURN_MS
        when (Msg.type(payload)) {
            Msg.ACCEPT -> if (phase == Phase.OFFERING) {
                level = payload[5].toInt().coerceIn(0, Ofdm.LEVELS.size - 1)
                startBatch(FIRST_BATCH)
            }
            Msg.REPORT -> if (phase == Phase.WAITING) {
                val r = Msg.readReport(payload) ?: return
                val missing = HashSet<Int>()
                for ((s, n) in r.ranges) for (i in s until minOf(packets, s + n)) missing.add(i)
                for (i in 0 until minOf(r.coveredUpTo, packets)) if (i !in missing) acked[i] = true
                confirmed = acked.count { it }
                level = r.level.coerceIn(0, Ofdm.LEVELS.size - 1)
                round++
                // resend what is missing first, then carry on with new parts
                batch.clear()
                for (i in missing.sorted()) if (batch.size < BATCH) batch.addLast(i)
                startBatch(BATCH)
            }
            Msg.DONE -> if (phase != Phase.FINISHED && phase != Phase.FAILED) {
                if (payload[5].toInt() == 1) {
                    acked.fill(true); confirmed = packets
                    phase = Phase.FINISHED; goodbyePending = true
                } else fail("The file arrived but did not pass its SHA-256 check.")
            }
        }
    }

    private fun startBatch(size: Int) {
        var i = sentUpTo
        while (batch.size < size && i < packets) { batch.addLast(i); i++ }
        batchSize = batch.size
        attempts = 0
        phase = Phase.SENDING
    }

    private fun fail(why: String): FloatArray? {
        phase = Phase.FAILED
        failure = why
        return null
    }

    companion object {
        const val OFFER_TRIES = 3
        const val REPORT_TRIES = 4
        const val REPLY_WAIT_MS = 4000L
        const val TURN_MS = 400L
        const val FIRST_BATCH = 12
        const val BATCH = 40
    }
}

class ReceiverSession {
    enum class Phase { LISTENING, RECEIVING, COMPLETE }

    var phase = Phase.LISTENING
        private set
    var offer: Msg.Offer? = null
        private set
    var file: ByteArray = ByteArray(0)
        private set
    var have = 0
        private set
    var level = 0
        private set
    /** Set once every part is in and the SHA-256 matches. */
    var verified = false
        private set
    var lastHeard = 0L
        private set

    private var got = BooleanArray(0)
    private var probeErr = 30.0
    private var reply: FloatArray? = null
    private var replyAt = 0L
    // this batch's frames
    private var heard = 0
    private var good = 0
    private var errSum = 0.0
    private var lastRound = -1

    /** Bytes from the start of the file that are already in (for a live preview). */
    val contiguous: Int get() {
        var i = 0
        while (i < got.size && got[i]) i++
        return minOf(file.size, i * Ofdm.DATA_BYTES)
    }

    fun next(now: Long): FloatArray? {
        val r = reply ?: return null
        if (now < replyAt) return null
        reply = null
        return r
    }

    fun played(now: Long) {}

    fun onProbe(errDeg: Double) { probeErr = errDeg }

    fun onFrame(kind: Int, payload: ByteArray?, quality: Float, now: Long) {
        if (kind >= Ofdm.KIND_DATA0) {
            heard++
            if (payload != null) { good++; errSum += 30.0 * (1 - quality) }
        }
        if (payload == null) return
        lastHeard = now
        val o = offer
        when (Msg.type(payload)) {
            Msg.OFFER -> if (kind == Ofdm.KIND_CTRL) {
                val off = Msg.readOffer(payload) ?: return
                if (o == null || off.fileId != o.fileId) {
                    if (off.size < 0 || off.size > MAX_SIZE) return
                    offer = off
                    file = ByteArray(off.size)
                    got = BooleanArray(off.packets)
                    have = 0; verified = false
                    level = Msg.levelFor(probeErr)
                    phase = Phase.RECEIVING
                }
                answer(now, Msg.join(ChirpEncoder.query(), Ofdm.frame(Ofdm.KIND_CTRL, Msg.accept(off.fileId, level, probeErr)), Msg.GAP))
                heard = 0; good = 0; errSum = 0.0
            }
            Msg.DATA -> if (o != null && kind >= Ofdm.KIND_DATA0 && Msg.fileIdOf(payload) == o.fileId) {
                val b = ByteBuffer.wrap(payload, 5, 6)
                val index = b.int
                val len = b.short.toInt() and 0xFFFF
                if (index in got.indices && !got[index]) {
                    val start = index * Ofdm.DATA_BYTES
                    if (start + len <= file.size) {
                        System.arraycopy(payload, Ofdm.DATA_HEADER, file, start, len)
                        got[index] = true
                        have++
                        if (have == got.size) {
                            verified = Msg.sha256(file).contentEquals(o.sha)
                            phase = Phase.COMPLETE
                        }
                    }
                }
            }
            Msg.END -> if (o != null && kind == Ofdm.KIND_CTRL && Msg.fileIdOf(payload) == o.fileId) {
                val b = ByteBuffer.wrap(payload, 5, 7)
                val round = b.get().toInt() and 0xFF
                val sentUpTo = b.int
                val batch = b.short.toInt()
                if (phase == Phase.COMPLETE) {
                    answer(now, Msg.join(Ofdm.frame(Ofdm.KIND_CTRL, Msg.done(o.fileId, verified)), Msg.GAP))
                    return
                }
                // a repeated END (our report got lost) must not count as a batch that went badly
                if (round != lastRound) { adjustLevel(batch); lastRound = round }
                val ranges = ArrayList<Pair<Int, Int>>()
                var covered = minOf(sentUpTo, got.size)
                var i = 0
                while (i < minOf(sentUpTo, got.size)) {
                    if (!got[i]) {
                        var n = 0
                        while (i + n < got.size && i + n < sentUpTo && !got[i + n]) n++
                        if (ranges.size == Msg.MAX_RANGES) { covered = i; break }
                        ranges.add(i to n)
                        i += n
                    } else i++
                }
                answer(now, Msg.join(Ofdm.frame(Ofdm.KIND_CTRL, Msg.report(Msg.Report(o.fileId, round, level, have, covered, ranges))), Msg.GAP))
            }
        }
    }

    /** Speed for the next batch, from how this one went. */
    private fun adjustLevel(sent: Int) {
        if (sent > 0) {
            val lost = 1.0 - good.toDouble() / sent
            val err = if (good > 0) errSum / good else 30.0
            if (lost > 0.25 && level > 0) level--
            else if (lost == 0.0 && good >= 4) {
                if (level == 0 && err < 9.0) level = 1
                else if (level == 1 && err < 6.5) level = 2
            }
        }
        heard = 0; good = 0; errSum = 0.0
    }

    private fun answer(now: Long, audio: FloatArray) {
        reply = audio
        replyAt = now + REPLY_DELAY_MS
    }

    companion object {
        const val REPLY_DELAY_MS = 300L
        const val MAX_SIZE = 16 * 1024 * 1024
    }
}
