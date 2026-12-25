package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.obd.Obd2ReadOnlyPolicy

/** Where a request would go. [requestId] is the CAN id, or null on K-Line. */
data class Elm327Destination(val protocol: Elm327Protocol?, val functional: Boolean, val requestId: Int?)

/**
 * Decides which request payloads (service id first) may be sent. Injectable so that a
 * manufacturer read-only policy can be used; whatever it says, [Elm327Allowlist.READ_SERVICES]
 * stays the outer limit.
 */
fun interface Elm327RequestPolicy {
    /** Null when allowed, otherwise the reason for refusing. */
    fun check(payload: ByteArray, destination: Elm327Destination): String?

    companion object {
        /** Standard OBD-II services 01 and 09 ([Obd2ReadOnlyPolicy]). */
        @JvmField
        val STANDARD_OBD: Elm327RequestPolicy = Obd2ReadOnlyPolicy().let { p -> Elm327RequestPolicy { payload, _ -> p.checkPayload(payload) } }
    }
}

/**
 * The complete list of what may be written to the adapter. A line is either one of [AT] or
 * the hex form of a payload that passes [checkRequest]. Everything else is refused before a
 * byte is written.
 *
 * Deliberately absent, among others: `AT PP` (programmable parameters, persistent), `AT WM`
 * and `AT SW` other than 00 (periodic transmissions), `AT BRD`/`BRT` (baud rate), `AT LP`
 * (sleep), `AT MA`/`MR`/`MT` (monitoring), `AT SP` with a protocol number (stored in the
 * adapter's EEPROM; `AT TP` does the same without storing), `AT CAF0`, `AT FC`, `AT RTR`,
 * `AT BI`, `AT FI`/`SI`, `AT IIA`, `AT CEA`, `AT SD`, `AT @3`, all `ST…` commands.
 */
object Elm327Allowlist {
    private val AT = listOf(
        "ATZ", "ATI", // restart the adapter chip (not the ECU), identification
        "ATE[01]", "ATL0", "ATS0", "ATH1", // text format
        "ATM0", "ATAL", "ATCAF1", // do not store the protocol, long messages, automatic PCI
        "ATAT[012]", "ATST(?!00)[0-9A-F]{2}", // adapter-side waiting time
        "ATSW00", // stop the periodic K-Line keep-alive
        "ATSP0", "ATTP[3-9]", "ATDPN", // protocol
        "ATCP18", "ATSH7DF", "ATSH7E[0-7]", "ATSHDB33F1", "ATSHDA[0-9A-F]{2}F1", // request ids
        "ATCRA7E[89A-F]", "ATCRA18DAF1[0-9A-F]{2}", // response ids
    ).map { Regex(it) }

    /**
     * Services any policy may at most allow: SAE J1979 read services, KWP2000 0x1A/0x21 and
     * UDS 0x22. Not 0x02's neighbours 0x04 (clear) and 0x08 (control), and nothing that opens
     * sessions, unlocks, resets, writes, starts routines or transfers data.
     */
    @JvmField
    val READ_SERVICES: Set<Int> = setOf(0x01, 0x02, 0x03, 0x05, 0x06, 0x07, 0x09, 0x0A, 0x1A, 0x21, 0x22)

    /** Longest request that fits one CAN single frame; the adapter does not segment requests. */
    const val MAX_REQUEST = 7

    /** [line] without CR, upper case, no spaces. */
    fun checkAt(line: String): String? = if (AT.any { it.matches(line) }) null else "adapter command is not in the allowlist"

    fun checkRequest(payload: ByteArray, destination: Elm327Destination, policy: Elm327RequestPolicy): String? {
        if (payload.isEmpty()) return "empty request"
        if (payload.size > MAX_REQUEST) return "request longer than $MAX_REQUEST bytes"
        val sid = payload[0].toInt() and 0xFF
        if (sid !in READ_SERVICES) return "service 0x%02X is not a read service".format(sid)
        return policy.check(payload.copyOf(), destination)
    }

    fun isDiagnosticRequestId(id: Int, protocol: Elm327Protocol): Boolean = protocol.isCan &&
        (protocol.framing == Elm327Framing.CAN_29BIT).let { Obd2ReadOnlyPolicy.isFunctional(id, it) || Obd2ReadOnlyPolicy.isPhysical(id, it) }

    fun isDiagnosticResponseId(id: Int, framing: Elm327Framing): Boolean = when (framing) {
        Elm327Framing.CAN_11BIT -> id in 0x7E8..0x7EF
        Elm327Framing.CAN_29BIT -> id and 0xFF.inv() == 0x18DAF100
        else -> id in 0..0xFF
    }
}
