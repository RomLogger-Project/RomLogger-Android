package io.github.zawa356.romlogger.j2534.openportcan

import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit
import io.github.zawa356.romlogger.core.vehicle.faults.ObdClearRequest
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.maker.ManufacturerReadOnlyPolicy
import io.github.zawa356.romlogger.j2534.obd.Obd2ReadOnlyPolicy

/**
 * The form of the command lines where the public sources disagree
 * (`docs/research/j2534-compat/openport-can.md` §3.2, D1–D3). Only the two forms that a public
 * implementation uses as a whole exist here, so an incoherent mix cannot be built: a command
 * number without a budget field, for example, would be read by the adapter as the budget.
 *
 * Both forms are **UNCONFIRMED for CAN / ISO15765** on our own adapters. Common to both:
 * - filter arguments are `<type> <txflags> <bytes per message>` (S2 and S3; our own K-line
 *   captures use the same form and get a filter id back; S4/S5 read them as mask and pattern
 *   lengths). Confidence: high.
 * - `ats` carries no command number: the form both of our adapters answered on K-line.
 */
enum class OpenPortCanDialect(
    /** D1: `<seq>` at the end of every command except `ati` and `ats`. */
    val numbersCommands: Boolean,
    /** D2: `att` has a time budget in µs after the TxFlags. */
    val transmitBudget: Boolean,
) {
    /**
     * Default. Form of S3 and S4; the product uses it on K-line with both of our adapters
     * (firmware 1.17 echoes the number, 1.15 does not; both answer). Confidence: high for the
     * number, medium to high for the budget (seen on K-line only).
     */
    NUMBERED(numbersCommands = true, transmitBudget = true),

    /**
     * Form of S2; also what RomRaider sent on K-line in our own USB capture. Late replies cannot
     * be told apart, so this is only a fallback if an adapter does not answer [NUMBERED].
     * Confidence: medium.
     */
    PLAIN(numbersCommands = false, transmitBudget = false),
}

/**
 * Exhaustive byte-level list of what may be written to the adapter in the CAN research path.
 * [check] looks at the **whole** write: a permitted line, one CR LF, then exactly the payload
 * that line announces. It is written against the byte form only and shares nothing with the
 * encoder of [OpenPortUsbCanWire], so an encoder mistake is refused instead of sent.
 *
 * Permitted: parser resync, `ati`, `atr 16`, `ata`, open/close of channel 5 (CAN) and 6
 * (ISO15765) at 500 or 250 kbit/s, PASS/BLOCK filters on CAN, FLOW_CONTROL filters on ISO15765,
 * filter removal by id, five ISO15765 settings (`ats`) and their read-back (`atg`), and `att`
 * under the conditions below. There is no line for periodic messages (`atm`), pin voltage
 * (`atv`), application services or bootloader (`atp`, `atx`), K-line init or adapter reset.
 *
 * A FLOW_CONTROL filter makes the adapter itself send flow-control frames, without passing a
 * transmit policy. It is therefore limited to one exact OBD-II response id and the matching
 * physical request id (0x7E8+n / 0x7E0+n, or 0x18DAF1xx / 0x18DAxxF1), or to an id pair of the
 * manufacturer definition the owner chose.
 *
 * `att` is refused outright unless [allowTransmit]. When allowed, the payload must pass
 * [policy] **and** a fixed floor that no policy can lift ([FORBIDDEN_SERVICES]; on raw CAN also
 * no multi-frame request). The one exception is service 0x04 with a permit ([allowClear]).
 */
class OpenPortCanCommandGuard @JvmOverloads constructor(
    private val dialect: OpenPortCanDialect = OpenPortCanDialect.NUMBERED,
    val allowTransmit: Boolean = false,
    private val policy: TransmitPolicy = Obd2ReadOnlyPolicy(),
    /** Vehicle connected: ISO15765 at 500 kbit/s with 11-bit ids only, no raw CAN channel. */
    vehicle: Boolean = false,
    /** (request id, response id) of a chosen manufacturer definition that may get a flow control filter besides the OBD-II pairs. */
    private val makerPairs: Set<Pair<Int, Int>> = emptySet(),
) {
    init {
        makerPairs.forEach { (tx, rx) -> require(ManufacturerReadOnlyPolicy.addressRefusal(tx, rx) == null) { "not a diagnostic id pair" } }
    }

    sealed interface Verdict {
        /** [verb] names the command without its arguments, e.g. "ato6". */
        data class Allowed(val verb: String) : Verdict
        data class Refused(val reason: String) : Verdict
    }

    private val seq = if (dialect.numbersCommands) " ([1-9]\\d{2,4})" else "()"
    private val ch = if (vehicle) "6" else "[56]"
    private val connect = if (vehicle) "ato6 0 500000 0" else "ato[56] (?:0|256) (?:500000|250000) 0"
    private val flags = if (vehicle) "0|64" else "0|64|256|320"
    private val plain = Regex("^(?:atr 16|ata|$connect|atc$ch|atk$ch (?:0|[1-9]\\d{0,8})|atg6 (?:$SETTING_IDS))$seq$")
    private val setting = Regex("^ats6 ($SETTING_IDS) (0|[1-9]\\d{0,4})$")
    private val canFilter = Regex("^atf${if (vehicle) "(?!)" else "5"} [${J2534Filter.PASS_FILTER}${J2534Filter.BLOCK_FILTER}] (?:0|256) 4$seq$")
    private val flowFilter = Regex("^atf6 ${J2534Filter.FLOW_CONTROL_FILTER} ($flags) 4$seq$")
    private val transmit = Regex("^att($ch) ([1-9]\\d{0,3}) ($flags)" + (if (dialect.transmitBudget) " ([1-9]\\d{0,6})" else "()") + "$seq$")

    fun check(write: ByteArray): Verdict {
        if (write.contentEquals(RESYNC)) return Verdict.Allowed("resync")
        val cr = write.indexOf(CR)
        if (cr <= 0 || cr > MAX_LINE || cr + 1 >= write.size || write[cr + 1] != LF) return refused("not one command line")
        for (i in 0 until cr) if (write[i] < 0x20 || write[i] > 0x7E) return refused("not one command line")
        val line = String(write, 0, cr, Charsets.US_ASCII)
        val payload = write.copyOfRange(cr + 2, write.size)
        val verb = line.substringBefore(' ')
        fun allowedIf(ok: Boolean, seqText: String, why: String): Verdict = when {
            !ok -> refused(why)
            seqText.isNotEmpty() && seqText.toInt() !in FIRST_SEQ..LAST_SEQ -> refused("command number out of range")
            else -> Verdict.Allowed(verb)
        }
        if (line == "ati") return allowedIf(payload.isEmpty(), "", "bytes after ati")
        plain.matchEntire(line)?.let { return allowedIf(payload.isEmpty(), it.groupValues[1], "bytes after $verb") }
        setting.matchEntire(line)?.let {
            val ok = isSettingValue(it.groupValues[1].toInt(), it.groupValues[2].toInt())
            return allowedIf(ok && payload.isEmpty(), "", "setting value or trailing bytes")
        }
        canFilter.matchEntire(line)?.let { return allowedIf(payload.size == 2 * ID_BYTES, it.groupValues[1], "filter payload length") }
        flowFilter.matchEntire(line)?.let {
            val ext = it.groupValues[1].toInt() and J2534TxFlags.CAN_29BIT_ID != 0
            return allowedIf(isObdFlowControl(payload, ext), it.groupValues[2], "flow control filter is not an exact OBD-II id pair")
        }
        transmit.matchEntire(line)?.let { m ->
            val budget = m.groupValues[4]
            if (budget.isNotEmpty() && budget.toInt() > MAX_BUDGET_US) return refused("transmit budget out of range")
            if (m.groupValues[2].toInt() != payload.size) return refused("announced length differs from the payload")
            transmitRefusal(m.groupValues[1].toInt(), m.groupValues[3].toInt(), payload)?.let { return refused(it) }
            return allowedIf(true, m.groupValues[5], "")
        }
        return refused("$verb is not in the permitted form")
    }

    private fun transmitRefusal(channel: Int, txFlags: Int, data: ByteArray): String? {
        if (!allowTransmit) return "transmit is disabled on this wire"
        if (data.size <= ID_BYTES || data.size > MAX_ISO_DATA) return "message length"
        if (channel == J2534Protocol.ISO15765 && txFlags == J2534TxFlags.ISO15765_FRAME_PAD && clearTarget(data) in clearTo) return null
        if (channel == J2534Protocol.CAN) {
            if (txFlags and J2534TxFlags.ISO15765_FRAME_PAD != 0) return "padding flag on raw CAN"
            if (data.size > ID_BYTES + 8) return "message length"
            val pci = data[ID_BYTES].toInt() and 0xFF
            when (pci ushr 4) {
                0 -> if (pci == 0 || pci > 7 || data.size < ID_BYTES + 1 + pci) return "malformed single frame" else forbidden(data[ID_BYTES + 1])?.let { return it }
                3 -> Unit
                else -> return "multi-frame request"
            }
        } else {
            forbidden(data[ID_BYTES])?.let { return it }
        }
        // Fail closed: a policy that cannot judge the message refuses it.
        return try {
            policy.check(PassThruMsg(channel, 0, txFlags, 0, data.copyOf()))
        } catch (e: RuntimeException) {
            "policy could not check the message (${e.javaClass.simpleName})"
        }
    }

    private fun forbidden(service: Byte): String? =
        (service.toInt() and 0xFF).takeIf { it in FORBIDDEN_SERVICES }?.let { "service 0x%02X can change the vehicle".format(it) }

    private fun isObdFlowControl(p: ByteArray, ext: Boolean): Boolean {
        if (p.size != 3 * ID_BYTES) return false
        val pattern = id(p, 4)
        val fc = id(p, 8)
        val allIdBits = if (ext) 0x1FFFFFFF else 0x7FF
        if (id(p, 0) and allIdBits != allIdBits) return false
        if (fc to pattern in makerPairs && (fc > 0x7FF) == ext) return true
        if (!Obd2ReadOnlyPolicy.isPhysical(fc, ext)) return false
        return pattern == if (ext) 0x18DAF100 or ((fc ushr 8) and 0xFF) else fc + 8
    }

    /** Request ids that may get service 0x04 once each; filled only by [OpenPortUsbCanWire.clearFaults]. */
    private val clearTo = HashSet<Int>()

    internal fun allowClear(permit: FaultClearPermit, requestIds: List<Int>) {
        require(requestIds.all { Obd2ReadOnlyPolicy.isPhysical(it, false) }) { "not the request id of one OBD-II unit" }
        permit.use()
        clearTo += requestIds
    }

    internal fun endClear() = clearTo.clear()

    /** [write] is about to go out. */
    internal fun onSending(write: ByteArray) {
        if (clearTo.isNotEmpty() && write.size > ID_BYTES + 1) clearTo -= clearTarget(write.copyOfRange(write.size - ID_BYTES - 1, write.size))
    }

    private fun clearTarget(data: ByteArray): Int =
        if (data.size == ID_BYTES + 1 && data[ID_BYTES].toInt() == ObdClearRequest.SERVICE) id(data, 0) else -1

    private fun id(b: ByteArray, at: Int): Int = (0 until ID_BYTES).fold(0) { acc, i -> (acc shl 8) or (b[at + i].toInt() and 0xFF) }

    private fun refused(reason: String) = Verdict.Refused(reason)

    companion object {
        /** Same range as the product link: a one-byte value never looks like a command number. */
        const val FIRST_SEQ = 256
        const val LAST_SEQ = 0xFFFF
        const val MAX_BUDGET_US = 5_000_000
        private const val ID_BYTES = 4
        private const val MAX_ISO_DATA = ID_BYTES + 4095
        private const val MAX_LINE = 48
        private const val CR = '\r'.code.toByte()
        private const val LF = '\n'.code.toByte()
        private val RESYNC = byteArrayOf(CR, LF, CR, LF)

        /** ISO15765 settings that may be written and read back (all others are refused). */
        @JvmField
        val SETTINGS: Set<Int> = setOf(
            J2534Config.ISO15765_BS, J2534Config.ISO15765_STMIN, J2534Config.BS_TX, J2534Config.STMIN_TX, J2534Config.ISO15765_WFT_MAX,
        )
        private val SETTING_IDS = SETTINGS.joinToString("|")

        /** One byte; BS_TX / STMIN_TX also take J2534's 0xFFFF ("use what the ECU asks for"). */
        fun isSettingValue(parameter: Int, value: Int): Boolean =
            value in 0..0xFF || (value == 0xFFFF && (parameter == J2534Config.BS_TX || parameter == J2534Config.STMIN_TX))

        /**
         * Services that clear, reset, unlock, write or control (OBD-II, UDS / KWP2000 and the SSM
         * writes 0xB0 / 0xB8). Refused whatever policy is supplied; everything not listed here
         * still needs the policy's consent.
         */
        @JvmField
        val FORBIDDEN_SERVICES: Set<Int> = setOf(
            0x04, 0x08, 0x10, 0x11, 0x14, 0x27, 0x28, 0x2E, 0x2F, 0x30, 0x31, 0x34, 0x35, 0x36, 0x37, 0x38, 0x3B, 0x3D, 0x85, 0x87, 0xB0, 0xB8,
        )
    }
}

/**
 * [UsbBulkIo] that forwards a write only when [guard] permits all of it; anything else writes
 * zero bytes and returns -1. [OpenPortUsbCanWire] always puts it in front of the pipe it opened.
 */
class OpenPortCanGuardIo(private val inner: UsbBulkIo, private val guard: OpenPortCanCommandGuard) : UsbBulkIo {
    private val sent = LinkedHashMap<String, Int>()

    /** Writes forwarded, counted by command verb in order of first use. */
    val sentCounts: Map<String, Int> get() = LinkedHashMap(sent)

    /** Number of writes refused (nothing written). */
    var refusedWrites = 0
        private set

    override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int = when (val v = guard.check(bytes)) {
        is OpenPortCanCommandGuard.Verdict.Refused -> { refusedWrites++; -1 }
        is OpenPortCanCommandGuard.Verdict.Allowed -> { sent.merge(v.verb, 1, Int::plus); guard.onSending(bytes); inner.bulkOut(bytes, timeoutMs) }
    }

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int = inner.bulkIn(buffer, timeoutMs)

    override fun close() = inner.close()
}
