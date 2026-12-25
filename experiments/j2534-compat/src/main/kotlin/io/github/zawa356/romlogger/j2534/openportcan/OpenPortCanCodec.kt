package io.github.zawa356.romlogger.j2534.openportcan

import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanRecord.Kind

/*
 * Byte codec of the OpenPort 2.0 CAN / ISO15765 path. Independent Kotlin implementation from the
 * facts listed in docs/research/j2534-compat/openport-can.md §3 (no third-party code). The
 * product decoder is not reused because it knows the K-line channel only.
 *
 * Adapter → host: ASCII `ar<letter>[<channel>] <tokens>\r\n` interleaved with binary records
 * 'a' 'r' <channel digit> <len> <status> <4-byte µs time> <4-byte CAN id> <data>.
 */

/** Something decoded from the adapter's byte stream. */
internal sealed interface OpenPortCanEvent {
    class Reply(val verb: Char, val tokens: List<String>) : OpenPortCanEvent

    /** CAN / ISO15765 record; [data] is the 4-byte id and what follows. */
    class Record(val channel: Int, val status: Int, val timestampUs: Long, val data: ByteArray) : OpenPortCanEvent

    /** Record of a channel this wire never opens (left over from other software). */
    data object Foreign : OpenPortCanEvent
}

/**
 * Incremental decoder; USB packets may split or join records anywhere. Bytes that are neither a
 * reply nor a plausible record are skipped up to the next `ar` and counted. A record header
 * whose bytes are still missing is waited for, never guessed around: ECU data may contain text
 * that looks like a reply. If noise imitates a header, a reply can be swallowed; the command then
 * times out and the link stops, which is the safe outcome.
 */
internal class OpenPortCanStreamDecoder {
    private var buf = ByteArray(1024)
    private var len = 0

    var noiseBytes = 0L
        private set

    fun feed(bytes: ByteArray, length: Int) {
        if (len + length > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + length))
        System.arraycopy(bytes, 0, buf, len, length)
        len += length
    }

    /** Next complete event, or null when more bytes are needed. */
    fun next(): OpenPortCanEvent? {
        while (true) {
            var start = 0
            while (start < len && !(buf[start] == A && (start + 1 == len || buf[start + 1] == R))) start++
            skip(start)
            if (len < 3) return null
            val kind = buf[2].toInt() and 0xFF
            if (kind in '3'.code..'9'.code) {
                val channel = kind - '0'.code
                if (len < 4) return null
                val size = buf[3].toInt() and 0xFF
                if (size !in recordSizes(channel)) { skip(2); continue }
                if (len < 4 + size) return null
                val ev = if (channel == J2534Protocol.CAN || channel == J2534Protocol.ISO15765) {
                    val ts = (5..8).fold(0L) { acc, i -> (acc shl 8) or (buf[i].toLong() and 0xFF) }
                    OpenPortCanEvent.Record(channel, buf[4].toInt() and 0xFF, ts, buf.copyOfRange(9, 4 + size))
                } else {
                    OpenPortCanEvent.Foreign
                }
                consume(4 + size)
                return ev
            }
            if (kind !in 'a'.code..'z'.code) { skip(2); continue }
            var end = 3
            while (end < len && buf[end] in 0x20..0x7E) end++
            if (end - 3 > MAX_REPLY) { skip(2); continue }
            if (end == len || (buf[end] == CR && end + 1 == len)) return null
            if (buf[end] != CR || buf[end + 1] != LF) { skip(2); continue }
            val tokens = String(buf, 3, end - 3, Charsets.US_ASCII).split(' ').filter { it.isNotEmpty() }
            consume(end + 2)
            return OpenPortCanEvent.Reply(kind.toChar(), tokens)
        }
    }

    /** Values of the length byte a record of [channel] can have (status, time, id, data). */
    private fun recordSizes(channel: Int): IntRange = when (channel) {
        J2534Protocol.CAN -> MIN_RECORD..MIN_RECORD + 8
        J2534Protocol.ISO15765 -> MIN_RECORD..255
        else -> 1..255
    }

    private fun skip(n: Int) { noiseBytes += n; consume(n) }

    private fun consume(n: Int) {
        if (n == 0) return
        System.arraycopy(buf, n, buf, 0, len - n)
        len -= n
    }

    private companion object {
        const val A = 'a'.code.toByte()
        const val R = 'r'.code.toByte()
        const val CR = '\r'.code.toByte()
        const val LF = '\n'.code.toByte()
        const val MIN_RECORD = 9
        const val MAX_REPLY = 256
    }
}

/**
 * Turns the records of one channel into [OpenPortCanRecord]s. For ISO15765 it joins the pieces
 * of a segmented message (start notice with the id only, data records that repeat the id, the
 * last one marked complete) and hands over the whole message as one [Kind.MESSAGE_END]. This is
 * done here rather than by the caller because only the status bytes and adapter times show
 * whether pieces belong together. When they may not, the message is dropped: a missing value is
 * acceptable, a value made of two messages is not.
 *
 * Not detectable: a whole data record lost inside the adapter (no total length is reported).
 */
internal class OpenPortCanAssembler(private val protocolId: Int) {
    private class Partial(var lastUs: Long) {
        var data = ByteArray(0)
    }

    private val partials = HashMap<Int, Partial>()

    /** Ids whose message was given up after data had arrived: its tail may still come. */
    private val abandoned = HashSet<Int>()

    var incompleteMessages = 0
        private set

    /** Records without a defined use here, by status byte (loopback echo, unknown bits, …). */
    val droppedByStatus = LinkedHashMap<Int, Int>()

    fun accept(r: OpenPortCanEvent.Record): OpenPortCanRecord? {
        val ext = r.status and STATUS_29BIT != 0
        fun out(kind: Kind, data: ByteArray) = OpenPortCanRecord(protocolId, kind, ext, r.timestampUs, data)
        val base = r.status and STATUS_29BIT.inv()
        if (protocolId == J2534Protocol.CAN) return if (base == DATA) out(Kind.RAW_FRAME, r.data) else drop(r)

        val id = r.data.take(ID_BYTES).fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
        val payload = r.data.copyOfRange(ID_BYTES, r.data.size)
        val head = r.data.copyOf(ID_BYTES)
        partials[id]?.let { if ((r.timestampUs - it.lastUs and 0xFFFF_FFFFL) > MAX_GAP_US) giveUp(id, tailMayCome = false) }
        return when (base) {
            TX_DONE -> out(Kind.TX_DONE, head)
            START -> {
                if (partials.containsKey(id)) incompleteMessages++
                abandoned -= id
                partials[id] = Partial(r.timestampUs)
                out(Kind.MESSAGE_START, head)
            }
            DATA -> {
                val p = partials[id] ?: return drop(r)
                if (p.data.size + payload.size > MAX_MESSAGE) { giveUp(id); return drop(r) }
                p.data += payload
                p.lastUs = r.timestampUs
                null
            }
            END -> {
                val p = partials.remove(id)
                val tail = abandoned.remove(id)
                val whole = (p?.data ?: ByteArray(0)) + payload
                when {
                    payload.isEmpty() || whole.size > MAX_MESSAGE -> { incompleteMessages++; drop(r) }
                    p != null && whole.size > SINGLE_FRAME_MAX -> out(Kind.MESSAGE_END, head + whole)
                    // Not longer than a single frame: it is one, and a started message never finished.
                    p != null -> { incompleteMessages++; out(Kind.MESSAGE_END, r.data) }
                    tail || payload.size > SINGLE_FRAME_MAX -> drop(r) // end of a message whose beginning is missing
                    else -> out(Kind.MESSAGE_END, r.data)
                }
            }
            else -> {
                // Unknown status: if it carried a piece of a message, that message now has a hole.
                if (base and LOOPBACK == 0 && partials.containsKey(id)) giveUp(id)
                drop(r)
            }
        }
    }

    /** A new request goes out: what is still incomplete belongs to an earlier one. */
    fun abandonPartials() { for (id in partials.keys.toList()) giveUp(id) }

    private fun giveUp(id: Int, tailMayCome: Boolean = true) {
        val p = partials.remove(id) ?: return
        incompleteMessages++
        if (tailMayCome && p.data.isNotEmpty()) abandoned += id
    }

    private fun drop(r: OpenPortCanEvent.Record): OpenPortCanRecord? {
        droppedByStatus.merge(r.status, 1, Int::plus)
        return null
    }

    companion object {
        const val DATA = 0x00
        const val STATUS_29BIT = 0x02
        const val TX_DONE = 0x10
        const val LOOPBACK = 0x20
        const val END = 0x40
        const val START = 0x80
        private const val ID_BYTES = 4
        private const val SINGLE_FRAME_MAX = 7
        private const val MAX_MESSAGE = 4095

        /** Twice N_Cr: pieces further apart in adapter time are not one message. */
        private const val MAX_GAP_US = 2_000_000L
    }
}
