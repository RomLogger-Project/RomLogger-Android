package io.github.zawa356.romlogger.core.vehicle.openport

import io.github.zawa356.romlogger.core.vehicle.AdapterSetting
import io.github.zawa356.romlogger.core.vehicle.adapter.SsmKLineLink
import io.github.zawa356.romlogger.core.vehicle.adapter.SsmRequestAllowlist
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearRequest

/*
 * OpenPort 2.0 host protocol, independent Kotlin implementation.
 *
 * Written from the public descriptions listed in docs/vehicle/s3-openport-transport.md §2
 * (facts only; no third-party code, disassembly fragments or vendor binaries are used or
 * included). Each fact used here is tagged there with how well it is verified.
 *
 * Shape: host -> adapter is an ASCII line "at<verb>[<channel>] <args...> <seq>\r\n",
 * optionally followed in the same write by binary payload. Adapter -> host interleaves
 * ASCII replies "ar<letter> ... [<seq>]\r\n" and binary records
 * 'a' 'r' <channel digit> <len> <status> <body...>.
 */

/**
 * The complete set of adapter commands this app can encode. There is no public way to
 * build any other line: no firmware/bootloader (`atx`), programming voltage (`atv`/`atp`),
 * K-line init (`atw`/`aty`) or periodic message (`atm`). `ats` exists only as the five fixed
 * K-line settings of [KLineSetting]; no other setting or value can be built.
 * Every channel argument is fixed to ISO 9141 K-line (channel 3) at [SsmKLineLink.BAUD].
 */
sealed class OpenPortCommand {
    /** Expected reply verb letter ('o' = aro, 'i' = ari, 'r' = arr). */
    internal abstract val replyVerb: Char
    internal abstract val numbered: Boolean

    /**
     * Tokens of the success reply before the optional trailing command number
     * (`aro [n]` = 0, `arr 16 <mV> [n]` = 2, `arf3 0 [n]` = 2). Unused when not [numbered].
     */
    internal open val replyArgs: Int = 0
    internal abstract fun line(seq: Int): String
    internal open fun payload(): ByteArray = EMPTY

    internal fun toBytes(seq: Int): ByteArray {
        val l = (line(seq) + "\r\n").toByteArray(Charsets.US_ASCII)
        val p = payload()
        return if (p.isEmpty()) l else l + p
    }

    /** `ati`: firmware identification. Unnumbered; answered with `ari <text>`. */
    data object Identify : OpenPortCommand() {
        override val replyVerb = 'i'
        override val numbered = false
        override fun line(seq: Int) = "ati"
    }

    /** `atr 16`: battery voltage on OBD pin 16 in millivolts (read only). */
    data object ReadBatteryVoltage : OpenPortCommand() {
        override val replyVerb = 'r'
        override val numbered = true
        override val replyArgs = 2
        override fun line(seq: Int) = "atr $PIN_VBATT $seq"
    }

    /** `ata`: close every channel and switch every output off. */
    data object CloseAll : OpenPortCommand() {
        override val replyVerb = 'o'
        override val numbered = true
        override fun line(seq: Int) = "ata $seq"
    }

    /** `ato3 512 4800 0`: ISO 9141, adapter appends no checksum. */
    data object OpenSsmKLine : OpenPortCommand() {
        override val replyVerb = 'o'
        override val numbered = true
        override fun line(seq: Int) = "ato$CHANNEL_ISO9141 $CONNECT_FLAGS ${SsmKLineLink.BAUD} 0 $seq"
    }

    /**
     * `ats3 <id> <value>`: one setting of the open K-line channel (J2534 SET_CONFIG). It is held by
     * the adapter for this channel only; nothing is written to the ECU or to flash. Sent without a
     * command number, the form RomRaider's driver uses and both known firmwares answer with `aro`.
     */
    class SetKLineSetting(val setting: KLineSetting) : OpenPortCommand() {
        override val replyVerb = 'o'
        override val numbered = false
        override fun line(seq: Int) = "ats$CHANNEL_ISO9141 ${setting.id} ${setting.value}"
    }

    /** `atf3 1 0 1` + mask 00 + pattern 00: a pass-all filter (none = nothing delivered). */
    data object PassAllFilter : OpenPortCommand() {
        override val replyVerb = 'f'
        override val numbered = true
        override val replyArgs = 2
        override fun line(seq: Int) = "atf$CHANNEL_ISO9141 $FILTER_PASS 0 1 $seq"
        override fun payload() = byteArrayOf(0x00, 0x00)
    }

    /** `atc3`: close the K-line channel. */
    data object CloseSsmKLine : OpenPortCommand() {
        override val replyVerb = 'o'
        override val numbered = true
        override fun line(seq: Int) = "atc$CHANNEL_ISO9141 $seq"
    }

    /**
     * `att3 <len> 0 <budget_us>` + one read-only SSM request. The payload is re-validated
     * with [SsmRequestAllowlist]; construction fails for anything else.
     */
    class TransmitSsm(ssmFrame: ByteArray, val budgetUs: Int = DEFAULT_TX_BUDGET_US) : OpenPortCommand() {
        private val frame = ssmFrame.copyOf()

        init {
            SsmRequestAllowlist.check(frame)?.let { throw IllegalArgumentException(it) }
            require(budgetUs in 1..MAX_TX_BUDGET_US) { "transmit budget out of range" }
        }

        override val replyVerb = 'o'
        override val numbered = true
        override fun line(seq: Int) = "att$CHANNEL_ISO9141 ${frame.size} 0 $budgetUs $seq"
        override fun payload() = frame.copyOf()
        override fun toString() = "TransmitSsm(bytes=${frame.size})"
    }

    /** `att3` + the one fixed request that clears the trouble codes ([FaultClearRequest]); it has no parameters. */
    internal data object ClearFaultMemory : OpenPortCommand() {
        override val replyVerb = 'o'
        override val numbered = true
        override fun line(seq: Int) = "att$CHANNEL_ISO9141 ${FaultClearRequest.bytes().size} 0 $DEFAULT_TX_BUDGET_US $seq"
        override fun payload() = FaultClearRequest.bytes()
    }

    companion object {
        const val CHANNEL_ISO9141 = 3
        const val PIN_VBATT = 16

        /** J2534 ISO9141_NO_CHECKSUM (0x200): SSM frames already carry their checksum. */
        const val FLAG_ISO9141_NO_CHECKSUM = 0x200


        /** Same flags as RomRaider on this adapter and vehicle (USB capture, docs/vehicle/s3-openport-transport.md §2.3). */
        const val CONNECT_FLAGS = FLAG_ISO9141_NO_CHECKSUM
        const val FILTER_PASS = 1
        const val DEFAULT_TX_BUDGET_US = 1_000_000
        const val MAX_TX_BUDGET_US = 5_000_000
        private val EMPTY = ByteArray(0)
    }
}

/**
 * The only adapter settings this app sends: J2534 parameter ids, values and order as RomRaider sends
 * them for SSM on K-line (LOOPBACK is left out: the app does not use the echo).
 */
enum class KLineSetting(internal val id: Int, internal val value: Int, internal val factName: AdapterSetting.Name) {
    P1_MAX(7, 1, AdapterSetting.Name.P1_MAX),
    P3_MIN(10, 1, AdapterSetting.Name.P3_MIN),
    /**
     * Required: with the default gap between transmitted bytes the ECU of the owner's vehicle does not
     * answer a 16-byte address read (measured 2026-12-22, docs/vehicle/s3-openport-transport.md §2.4).
     */
    P4_MIN(12, 0, AdapterSetting.Name.P4_MIN),
    /** 0 = 8 bits. */
    DATA_BITS(32, 0, AdapterSetting.Name.DATA_BITS),
    /** 0 = none. */
    PARITY(22, 0, AdapterSetting.Name.PARITY),
}

/** Something decoded from the adapter's byte stream. */
sealed interface OpenPortEvent {
    /** ASCII reply `ar<verb><rest>`; [tokens] is [rest] split on spaces. */
    data class Reply(val verb: Char, val rest: String) : OpenPortEvent {
        val tokens: List<String> get() = rest.trim().split(' ').filter { it.isNotEmpty() }

        /** Last token as a decimal, if it is one (it is only the command number when the token count says so). */
        val trailingNumber: Int? get() = tokens.lastOrNull()?.toIntOrNull()
    }

    /** Binary record on [channel] (0..9) with [status] and the bytes after it. */
    class Frame(val channel: Int, val status: Int, val body: ByteArray) : OpenPortEvent {
        override fun toString() = "Frame(channel=$channel, status=0x%02X, bodyLength=${body.size})".format(status)
    }
}

/**
 * Incremental decoder for the adapter byte stream (64-byte bulk packets may split or
 * join records arbitrarily). Bytes that are neither an ASCII reply nor a binary record are
 * skipped until the next `ar`, and the number of skipped bytes is counted, never guessed.
 */
class OpenPortStreamDecoder(private val maxBuffer: Int = 8192) {
    private var buf = ByteArray(1024)
    private var len = 0

    var discardedBytes: Long = 0
        private set

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset) {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size)
        if (len + length > maxBuffer) {
            // A stuck stream: drop what we have rather than grow without bound.
            discardedBytes += len
            len = 0
        }
        if (len + length > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + length))
        System.arraycopy(bytes, offset, buf, len, length)
        len += length
    }

    /** Next complete event, or null when more bytes are needed. */
    fun next(): OpenPortEvent? {
        while (true) {
            val start = indexOfAr()
            if (start < 0) {
                // Keep a trailing 'a' that may be the start of the next "ar".
                val keep = if (len > 0 && buf[len - 1] == 'a'.code.toByte()) 1 else 0
                drop(len - keep)
                return null
            }
            if (start > 0) drop(start)
            if (len < 3) return null
            val kind = buf[2].toInt() and 0xFF
            when {
                kind in '0'.code..'9'.code -> {
                    // Only the K-line channel is ever opened; any other digit is noise.
                    if (kind - '0'.code != OpenPortCommand.CHANNEL_ISO9141) { drop(2); continue }
                    if (len < 4) return null
                    val recLen = buf[3].toInt() and 0xFF
                    if (recLen < 1) { drop(2); continue }
                    if (len < 4 + recLen) {
                        // Noise that looks like a record header must not swallow a real reply.
                        if (containsAsciiReply(4)) { drop(2); continue }
                        return null
                    }
                    val status = buf[4].toInt() and 0xFF
                    val body = buf.copyOfRange(5, 4 + recLen)
                    val ev = OpenPortEvent.Frame(kind - '0'.code, status, body)
                    consume(4 + recLen)
                    return ev
                }
                kind in 'a'.code..'z'.code -> {
                    val crlf = indexOfCrLf(3)
                    if (crlf < 0) {
                        if (len > MAX_REPLY_LINE) { drop(2); continue }
                        return null
                    }
                    val rest = String(buf, 3, crlf - 3, Charsets.US_ASCII)
                    if (rest.any { it.code !in 0x20..0x7E }) { drop(2); continue }
                    consume(crlf + 2)
                    return OpenPortEvent.Reply(kind.toChar(), rest)
                }
                else -> { drop(2); continue }
            }
        }
    }

    fun clear() { discardedBytes += len; len = 0 }

    /** True when a complete `ar<letter>...\r\n` reply starts at or after [from]. */
    private fun containsAsciiReply(from: Int): Boolean {
        var i = from
        while (i < len - 2) {
            if (buf[i] == 'a'.code.toByte() && buf[i + 1] == 'r'.code.toByte() &&
                (buf[i + 2].toInt() and 0xFF) in 'a'.code..'z'.code
            ) {
                val crlf = indexOfCrLf(i + 3)
                if (crlf >= 0 && crlf - i <= MAX_REPLY_LINE) return true
            }
            i++
        }
        return false
    }

    private fun indexOfAr(): Int {
        for (i in 0 until len - 1) if (buf[i] == 'a'.code.toByte() && buf[i + 1] == 'r'.code.toByte()) return i
        return -1
    }

    private fun indexOfCrLf(from: Int): Int {
        for (i in from until len - 1) if (buf[i] == '\r'.code.toByte() && buf[i + 1] == '\n'.code.toByte()) return i
        return -1
    }

    private fun drop(n: Int) { discardedBytes += n; consume(n) }

    private fun consume(n: Int) {
        System.arraycopy(buf, n, buf, 0, len - n)
        len -= n
    }

    companion object {
        const val MAX_REPLY_LINE = 256
    }
}

/**
 * Status byte of a K-line record. Until the receive layout is confirmed on hardware
 * (public notes mark it [P]), only records with status exactly 0x00 are treated as ECU
 * data. Loopback echoes, transmit indications, START/END markers and any unknown bit are
 * dropped (and counted by the caller), never passed into the SSM byte stream.
 */
object OpenPortKLineRecords {
    const val STATUS_DATA = 0x00

    /** Received ECU bytes carried by [frame], or null when it carries none. */
    fun dataOf(frame: OpenPortEvent.Frame): ByteArray? {
        if (frame.channel != OpenPortCommand.CHANNEL_ISO9141) return null
        if (frame.status != STATUS_DATA) return null
        return frame.body.takeIf { it.isNotEmpty() }
    }
}
