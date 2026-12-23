package io.github.zawa356.romlogger.core.vehicle.openport

import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import java.util.ArrayDeque

/**
 * SYNTHETIC OpenPort-like adapter for tests, written from the public protocol
 * description (not from any implementation): parses host lines, answers with
 * `aro/ari/arr/arf/are`, and forwards channel-3 transmits to a synthetic SSM ECU
 * ([FakeVehicleTransport]) whose answer comes back as K-line data records.
 *
 * Everything the host sends is recorded in [lines] so tests can assert that no
 * unexpected command was ever emitted.
 */
class FakeOpenPortDevice(
    private val clock: ManualClock? = null,
    val ecu: FakeVehicleTransport? = FakeVehicleTransport(),
) : UsbBulkIo {
    var firmware = "main code version : 1.17.4877"
    var batteryMillivolts: Int? = 130
    /** Bulk IN packet size (64 for the real data interface per public notes). */
    var packetSize = 64
    /** Reply verbs to swallow once (e.g. 'o' to lose one aro). */
    val dropNextReplyFor = ArrayDeque<String>()
    /**
     * Reply verbs to hold back once: the reply is sent only at the next host write, before
     * that command's own reply (a late answer arriving after the next send).
     */
    val lateNextReplyFor = ArrayDeque<String>()
    private val heldReplies = ArrayDeque<String>()
    /** Reply `are <code>` instead of success for the next command starting with this prefix. */
    var errorFor: Pair<String, Int>? = null
    /** Emit an ECU echo (loopback records) as the public notes show for LOOPBACK on. */
    var loopback = false
    /** Send the ECU answer before the `aro` of the transmit. */
    var dataBeforeAro = false
    /** With [loopback]: split the echo into two records and send the `aro` between them. */
    var aroInsideEcho = false
    /** Split each ECU answer into records of this many bytes. */
    var dataRecordChunk = 512
    /** Wrap ECU answers in START/END timestamp records. */
    var startEndMarkers = false
    /** Bytes put in front of the next reply. */
    var garbageBeforeNextReply: ByteArray? = null
    /** Disconnect after this many host writes (null = never). */
    var disconnectAfterWrites: Int? = null
    /** Accept only this many bytes of the next host write (short write). */
    var shortWriteNext: Int? = null
    /** Replace the `arr` reply text (without seq handling) for shape tests. */
    var arrReply: ((seq: Int?) -> String)? = null
    /**
     * Simulate an adapter that does not echo command numbers in its replies, like the
     * adapter on firmware 1.15.4340 seen in the Lab (`arr 16 283`, `aro`).
     */
    var omitSeq = false
    /** Success reply to `ats` (null = like an unknown command: no reply at all). */
    var atsReply: ((seq: Int?) -> String)? = { if (it == null) "aro" else "aro $it" }
    /** False: `ats` is answered but has no effect. */
    var appliesSettings = true
    /** Accepted `ats` values by J2534 parameter id; cleared when the channel closes. */
    val timing = mutableMapOf<Int, Int>()
    /**
     * The ECU ignores a request whose transmission takes longer than this (null = any is answered). On the
     * vehicle a 16-byte read was answered after 34 and 64 ms of sending, never after 110 ms (X270, 2026-12-22).
     */
    var ecuGivesUpAfterMs: Double? = null

    private fun transmitMs(bytes: Int) = bytes * (10_000.0 / 4_800 + (timing[12]?.let { it * 0.5 } ?: 5.0))

    /** When the next continuous answer of the ECU arrives, and the time between two of them. */
    private var nextAnswerAt = 0L
    var answerEveryMs = 50L

    /** bulkOut calls made after [unplug]. */
    var writesAfterUnplug = 0
        private set
    var closed = false
        private set

    val lines = mutableListOf<String>()
    private val out = ArrayDeque<Byte>()
    private var writes = 0
    private var gone = false
    private val openChannels = mutableSetOf<Int>()
    private var filterInstalled = false

    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
        if (gone) { writesAfterUnplug++; return -1 }
        shortWriteNext?.let { n -> shortWriteNext = null; writes++; return n }
        writes++
        while (heldReplies.isNotEmpty()) emit("${heldReplies.poll()}\r\n".toByteArray(Charsets.US_ASCII))
        var i = 0
        while (i < bytes.size) {
            // Skip bare CR/LF (resync newlines).
            if (bytes[i] == '\r'.code.toByte() || bytes[i] == '\n'.code.toByte()) { i++; continue }
            val end = indexOfCrLf(bytes, i)
            check(end >= 0) { "command without CRLF" }
            val line = String(bytes, i, end - i, Charsets.US_ASCII)
            lines += line
            i = end + 2
            i += handle(line, bytes, i)
        }
        disconnectAfterWrites?.let { if (writes >= it) gone = true }
        return bytes.size
    }

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int {
        if (gone) return -1
        if (out.isEmpty() && clock != null && ecu?.sendingContinuously == true && nextAnswerAt <= clock.now + timeoutMs) {
            clock.now = maxOf(clock.now, nextAnswerAt)
            nextAnswerAt += answerEveryMs
            ecu.continuousEveryMs = 0
            val buf = ByteArray(1024)
            buf.copyOf(ecu.read(buf, 0)).toList().chunked(dataRecordChunk).forEach { record(3, 0x00, it.toByteArray()) }
        }
        if (out.isEmpty()) {
            clock?.let { it.now += timeoutMs }
            return 0
        }
        var n = 0
        while (n < buffer.size && n < packetSize && out.isNotEmpty()) buffer[n++] = out.poll()
        return n
    }

    override fun close() { closed = true }

    fun unplug() { gone = true }

    /** Puts [text] in the receive queue now, as if a reply arrived late (no command sent). */
    fun inject(text: String) = emit(text.toByteArray(Charsets.US_ASCII))

    /** Handles one line; returns how many payload bytes after it were consumed. */
    private fun handle(line: String, bytes: ByteArray, payloadAt: Int): Int {
        val tokens = line.split(' ')
        val head = tokens.first()
        val seq = if (head.startsWith("ats") && tokens.size == 3) null else tokens.last().toIntOrNull()
        errorFor?.let { (prefix, code) ->
            if (line.startsWith(prefix)) { errorFor = null; reply("are $code ${seq ?: ""}".trim(), numbered = seq != null); return payloadLen(head, tokens) }
        }
        when {
            head == "ati" -> reply("ari $firmware")
            head == "atr" -> {
                val mv = batteryMillivolts
                val custom = arrReply
                when {
                    custom != null -> reply(custom(seq))
                    tokens.getOrNull(1) == "16" && mv != null -> reply("arr 16 $mv $seq")
                    else -> reply("are 19 $seq")
                }
            }
            head == "ata" -> { openChannels.clear(); filterInstalled = false; reply("aro $seq") }
            head.startsWith("ato") -> {
                val ch = head.substring(3).toInt()
                if (!openChannels.add(ch)) reply("are 20 $seq") else reply("aro $seq")
            }
            head.startsWith("atf") -> {
                val n = tokens[3].toInt()
                filterInstalled = true
                reply("arf${head.substring(3)} 0 $seq")
                return 2 * n
            }
            head.startsWith("ats") -> {
                val r = atsReply ?: return 0
                if (appliesSettings) timing[tokens[1].toInt()] = tokens[2].toInt()
                reply(r(seq), numbered = false)
            }
            head.startsWith("atc") -> { timing.clear(); openChannels.remove(head.substring(3).toInt()); reply("aro $seq") }
            head.startsWith("att") -> {
                val len = tokens[1].toInt()
                val payload = bytes.copyOfRange(payloadAt, payloadAt + len)
                transmit(head.substring(3).toInt(), payload, seq)
                return len
            }
            else -> Unit // unknown command: no reply, like the adapter
        }
        return 0
    }

    private fun payloadLen(head: String, tokens: List<String>): Int = when {
        head.startsWith("att") -> tokens[1].toInt()
        head.startsWith("atf") -> 2 * tokens[3].toInt()
        else -> 0
    }

    private fun transmit(ch: Int, payload: ByteArray, seq: Int?) {
        if (ch !in openChannels) { reply("are 2 $seq"); return }
        val tooSlow = ecuGivesUpAfterMs?.let { transmitMs(payload.size) > it } == true
        val answer = ecu?.takeUnless { tooSlow }?.let { e ->
            e.write(payload, 100)
            val buf = ByteArray(1024)
            val n = e.read(buf, 1)
            nextAnswerAt = (clock?.now ?: 0) + answerEveryMs
            if (n > 0) buf.copyOf(n) else null
        }
        val aroInEcho = loopback && aroInsideEcho
        if (!dataBeforeAro && !aroInEcho) reply("aro $seq")
        if (loopback) {
            record(ch, 0xA0, ts())
            if (aroInEcho) {
                val half = payload.size / 2
                record(ch, 0x20, payload.copyOf(half))
                reply("aro $seq")
                record(ch, 0x20, payload.copyOfRange(half, payload.size))
            } else {
                record(ch, 0x20, payload)
            }
            record(ch, 0x60, ts())
        }
        if (answer != null && filterInstalled) {
            if (startEndMarkers) record(ch, 0x80, ts())
            answer.toList().chunked(dataRecordChunk).forEach { record(ch, 0x00, it.toByteArray()) }
            if (startEndMarkers) record(ch, 0x40, ts())
        }
        if (dataBeforeAro && !aroInEcho) reply("aro $seq")
    }

    private fun ts() = byteArrayOf(0x22, 0x33, 0x44, 0x55)

    private fun record(ch: Int, status: Int, body: ByteArray) {
        emit(byteArrayOf('a'.code.toByte(), 'r'.code.toByte(), ('0'.code + ch).toByte(), (1 + body.size).toByte(), status.toByte()) + body)
    }

    private fun reply(raw: String, numbered: Boolean = true) {
        val text = if (omitSeq && numbered && !raw.startsWith("ari")) raw.substringBeforeLast(' ') else raw
        val verb = text.substring(2, 3)
        if (dropNextReplyFor.peek() == verb) { dropNextReplyFor.poll(); return }
        if (lateNextReplyFor.peek() == verb) { lateNextReplyFor.poll(); heldReplies.add(text); return }
        garbageBeforeNextReply?.let { emit(it); garbageBeforeNextReply = null }
        emit("$text\r\n".toByteArray(Charsets.US_ASCII))
    }

    private fun emit(b: ByteArray) { b.forEach { out.add(it) } }

    private fun indexOfCrLf(b: ByteArray, from: Int): Int {
        for (i in from until b.size - 1) if (b[i] == '\r'.code.toByte() && b[i + 1] == '\n'.code.toByte()) return i
        return -1
    }
}
