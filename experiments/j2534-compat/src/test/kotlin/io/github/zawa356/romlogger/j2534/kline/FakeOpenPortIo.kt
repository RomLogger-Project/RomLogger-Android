package io.github.zawa356.romlogger.j2534.kline

import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import java.util.ArrayDeque

/**
 * SYNTHETIC OpenPort-like USB pipe, written from the public protocol description (same
 * approach as the product's core test fake, re-implemented here because test sources of
 * :core are not visible): parses host lines, answers `ari/arr/aro/arf/are`, forwards
 * channel-3 transmits to a [VirtualSsmEcu] and returns its answer as K-line data records.
 * Every host line is recorded in [lines].
 */
class FakeOpenPortIo(
    private val clock: VirtualClock,
    private val ecu: VirtualSsmEcu = VirtualSsmEcu(),
) : UsbBulkIo {
    var firmware = "main code version : 1.17.4877"
    var batteryMillivolts: Int? = 130
    /** Firmware 1.15 style: replies carry no command number. */
    var omitSeq = false
    var errorFor: Pair<String, Int>? = null
    /** `ats3 <id> <value>` (always sent unnumbered by the product): id → J2534 error code to refuse with. */
    val refuseSetting = mutableMapOf<Int, Int>()
    /** Setting ids the adapter does not answer at all. */
    val silentSetting = mutableSetOf<Int>()
    /** Accepted K-line settings by J2534 parameter id; cleared when the channel closes. */
    val settings = mutableMapOf<Int, Int>()
    var disconnectAfterWrites: Int? = null
    /** Split each ECU answer into records of this many bytes. */
    var recordChunk = 512
    var closed = 0
        private set
    /**
     * Record layout of the vehicle capture (X270 USBPcap 2026-12-22, fw 1.17.4877, LOOPBACK on):
     * A0 tx start (4-byte time) · 20 echo, bodies of at most 32 bytes, the `aro` of the `att`
     * arriving between two echo records of a long request · 60 tx end · 80 rx start ·
     * 00 ECU data, at most 32 bytes per record · 40 rx end. Only the layout is taken from the
     * capture; the bytes are synthetic.
     */
    var vehicleCaptureLayout = false
    /** Continuous K-line traffic: when set, every bulkIn with nothing queued delivers this as a data record. */
    var chatter: ByteArray? = null

    val lines = mutableListOf<String>()
    private val out = ArrayDeque<Byte>()
    private var writes = 0
    private var gone = false
    private val open = mutableSetOf<Int>()
    private var filter = false

    fun unplug() { gone = true }

    /** Queues [bytes] as a received K-line data record on channel 3 (a stray/late ECU frame). */
    fun injectKLine(bytes: ByteArray) = record(3, bytes)

    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int {
        if (gone) return -1
        writes++
        var i = 0
        while (i < bytes.size) {
            if (bytes[i] == '\r'.code.toByte() || bytes[i] == '\n'.code.toByte()) { i++; continue }
            var end = i
            while (end < bytes.size - 1 && !(bytes[end] == '\r'.code.toByte() && bytes[end + 1] == '\n'.code.toByte())) end++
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
        if (out.isEmpty()) {
            val c = chatter
            if (c == null) { clock.advance(timeoutMs.toLong()); return 0 }
            clock.advance(5)
            record(3, c)
        }
        var n = 0
        while (n < buffer.size && n < 64 && out.isNotEmpty()) buffer[n++] = out.poll()
        return n
    }

    override fun close() { closed++ }

    private fun handle(line: String, bytes: ByteArray, at: Int): Int {
        val t = line.split(' ')
        val head = t.first()
        val seq = if (head.startsWith("ats") && t.size == 3) null else t.last().toIntOrNull()
        val payload = when {
            head.startsWith("att") -> t[1].toInt()
            head.startsWith("atf") -> 2 * t[3].toInt()
            else -> 0
        }
        errorFor?.let { (prefix, code) ->
            if (line.startsWith(prefix)) { errorFor = null; reply("are $code $seq"); return payload }
        }
        when {
            head == "ati" -> reply("ari $firmware", numbered = false)
            head == "atr" -> batteryMillivolts?.let { reply("arr 16 $it $seq") } ?: reply("are 19 $seq")
            head == "ata" -> { open.clear(); settings.clear(); filter = false; reply("aro $seq") }
            head.startsWith("ato") -> if (open.add(head.substring(3).toInt())) reply("aro $seq") else reply("are 20 $seq")
            head.startsWith("atf") -> { filter = true; reply("arf${head.substring(3)} 0 $seq") }
            head.startsWith("ats") -> {
                val id = t[1].toInt()
                when {
                    id in silentSetting -> Unit
                    id in refuseSetting -> reply("are ${refuseSetting[id]}", numbered = false)
                    else -> { settings[id] = t[2].toInt(); reply("aro", numbered = false) }
                }
            }
            head.startsWith("atc") -> { settings.clear(); open.remove(head.substring(3).toInt()); reply("aro $seq") }
            head.startsWith("att") -> {
                val ch = head.substring(3).toInt()
                if (ch !in open) { reply("are 2 $seq"); return payload }
                val frame = bytes.copyOfRange(at, at + payload)
                val capture = vehicleCaptureLayout && filter
                if (capture) {
                    record(ch, TIME, 0xA0)
                    val echo = frame.toList().chunked(32)
                    echo.forEachIndexed { i, part ->
                        record(ch, part.toByteArray(), 0x20)
                        if (i == 0) reply("aro $seq") // before the rest of the echo
                    }
                    record(ch, TIME, 0x60)
                } else {
                    reply("aro $seq")
                }
                when (val r = ecu.answer(frame)) {
                    is VirtualSsmEcu.Reply.Bytes -> if (filter) {
                        val all = r.chunks.fold(ByteArray(0)) { a, b -> a + b }
                        if (capture) {
                            record(ch, TIME, 0x80)
                            all.toList().chunked(32).forEach { record(ch, it.toByteArray()) }
                            record(ch, TIME, 0x40)
                        } else {
                            all.toList().chunked(recordChunk).forEach { record(ch, it.toByteArray()) }
                        }
                    }
                    VirtualSsmEcu.Reply.Disconnect -> gone = true
                    VirtualSsmEcu.Reply.Silent -> Unit
                }
            }
        }
        return payload
    }

    private fun record(ch: Int, body: ByteArray, status: Int = 0x00) {
        emit(byteArrayOf('a'.code.toByte(), 'r'.code.toByte(), ('0'.code + ch).toByte(), (1 + body.size).toByte(), status.toByte()) + body)
    }

    private fun reply(raw: String, numbered: Boolean = true) {
        val text = if (omitSeq && numbered) raw.substringBeforeLast(' ') else raw
        emit("$text\r\n".toByteArray(Charsets.US_ASCII))
    }

    private fun emit(b: ByteArray) { b.forEach { out.add(it) } }

    private companion object {
        /** Synthetic 4-byte adapter time stamp of the A0/60/80/40 records. */
        val TIME = byteArrayOf(0x00, 0x01, 0x02, 0x03)
    }
}
