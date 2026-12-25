package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.obd.Obd2ReadOnlyPolicy
import io.github.zawa356.romlogger.j2534.obd.ObdFaultReads
import io.github.zawa356.romlogger.j2534.obd.ObdOnUds
import io.github.zawa356.romlogger.j2534.ssmcan.SsmCanReads

/** Where a request would go. [requestId] is the CAN id, or null on K-Line and J1850; [target] the unit address of extended addressing. */
data class Elm327Destination(val protocol: Elm327Protocol?, val functional: Boolean, val requestId: Int?, val target: Int? = null)

/**
 * Decides which request payloads (service id first) may be sent. Injectable so that a
 * manufacturer read-only policy can be used ([Elm327Policies]); whatever it says, [Elm327Allowlist.READ_SERVICES]
 * stays the outer limit.
 */
fun interface Elm327RequestPolicy {
    /** Null when allowed, otherwise the reason for refusing. */
    fun check(payload: ByteArray, destination: Elm327Destination): String?

    companion object {
        /** Standard OBD-II services 01 and 09 ([Obd2ReadOnlyPolicy]). */
        @JvmField
        val STANDARD_OBD: Elm327RequestPolicy = Obd2ReadOnlyPolicy().let { p -> Elm327RequestPolicy { payload, _ -> p.checkPayload(payload) } }

        /** [STANDARD_OBD] and the same values over UDS ([ObdOnUds]), the latter on CAN only. */
        @JvmField
        val OBD: Elm327RequestPolicy = Elm327RequestPolicy { payload, d ->
            if (d.protocol?.isCan != true || payload.firstOrNull() != ObdOnUds.SERVICE) STANDARD_OBD.check(payload, d)
            else if (d.target != null || d.requestId?.let { Obd2ReadOnlyPolicy.isFunctional(it, it > 0x7FF) || Obd2ReadOnlyPolicy.isPhysical(it, it > 0x7FF) } == false) "not an OBD request id"
            else ObdOnUds.refusal(payload)
        }
    }
}

/**
 * The complete list of what may be written to the adapter. A line is either one of [AT], one
 * of the addressing commands of the [Elm327Address] being selected ([pairCommands]), or the hex form of a payload that passes [checkRequest]. Everything else is refused before a
 * byte is written.
 *
 * Deliberately absent, among others: `AT PP` (programmable parameters, persistent), `AT WM`
 * and `AT SW` other than 00 (periodic transmissions), `AT BRD`/`BRT` (baud rate), `AT LP`
 * (sleep), `AT MA`/`MR`/`MT` (monitoring; `AT MP` for known messages in a listening session only), `AT SP` with a protocol number (stored in the
 * adapter's EEPROM; `AT TP` does the same without storing), `AT CAF0`, `AT CFC0`, `AT RTR`,
 * `AT BI`, `AT FI`/`SI`, `AT IIA`, `AT CEA`, `AT SD`, `AT @3`, all `ST…` commands.
 */
object Elm327Allowlist {
    private val AT = listOf(
        "ATZ", "ATI", // restart the adapter chip (not the ECU), identification
        "ATE[01]", "ATL[01]", "ATS0", "ATH1", // text format
        "ATM0", "ATAL", "ATCAF1", // do not store the protocol, long messages, automatic PCI
        "ATAT[012]", "ATST(?!00)[0-9A-F]{2}", // adapter-side waiting time
        "ATSW00", // stop the periodic K-Line keep-alive
        "ATSP0", "ATTP[1-9]", "ATDPN", // protocol
    ).map { Regex(it) }

    /** A session that only listens: J1939, no acknowledging, raw identifiers, one message of a known kind. No request is ever sent. */
    private val LISTEN = setOf("ATTPA", "ATCSM1", "ATJHF0") + J1939Parameters.PGNS.map(::monitorCommand)

    /** Waits for one message of parameter group [pgn]. */
    fun monitorCommand(pgn: Int): String = "ATMP%04X1".format(pgn)

    /**
     * Services any policy may at most allow: SAE J1979 read services, KWP2000 0x1A/0x21 and
     * UDS 0x22. Not 0x02's neighbours 0x04 (clear) and 0x08 (control), and nothing that opens
     * sessions, unlocks, resets, writes, starts routines or transfers data.
     */
    @JvmField
    val READ_SERVICES: Set<Int> = setOf(0x01, 0x02, 0x03, 0x05, 0x06, 0x07, 0x09, 0x0A, 0x1A, 0x21, 0x22)

    /** Longest request that fits one CAN single frame; the adapter does not segment requests. */
    const val MAX_REQUEST = 7

    /** Flow control "continue, no block limit, no pause": the only data this layer ever defines. */
    const val FLOW_CONTROL_DATA = "ATFCSD300000"

    /**
     * Addressing for [pair] only: request id, receive filter and, for a non-standard pair, the
     * id, data and mode of the flow control frame the adapter itself sends after a first frame.
     */
    fun pairCommands(pair: Elm327Address): Set<String> =
        (pair.headerCommands + pair.filterCommand + "ATFCSM0" + pair.extensionCommand).toSet() +
            if (pair.standard) emptySet() else setOf(pair.flowControlId, pair.flowControlData, "ATFCSM1")

    /** [line] without CR, upper case, no spaces; [pair] is the pair being selected, if any. */
    fun checkAt(line: String, pair: Elm327Address? = null, listening: Boolean = false): String? =
        if (AT.any { it.matches(line) } || listening && line in LISTEN || pair != null && line in pairCommands(pair)) null else "adapter command is not in the allowlist"

    fun checkRequest(payload: ByteArray, destination: Elm327Destination, policy: Elm327RequestPolicy): String? {
        if (payload.isEmpty()) return "empty request"
        val room = if (destination.target == null) MAX_REQUEST else MAX_REQUEST - 1
        if (payload.size > room) return "request longer than $room bytes"
        if (destination.protocol == Elm327Protocol.J1939) return "nothing is sent on J1939"
        val sid = payload[0].toInt() and 0xFF
        // Subaru's own service numbers count as reads only in their exact form and at their own address.
        // So does the one form of 0x19 that reads trouble codes over UDS.
        if (sid !in READ_SERVICES && SsmCanReads.refusal(destination, payload) != null && !ObdFaultReads.isUds(payload)) return "service 0x%02X is not a read service".format(sid)
        return policy.check(payload.copyOf(), destination)
    }

    fun isDiagnosticResponseId(id: Int, framing: Elm327Framing): Boolean = when (framing) {
        Elm327Framing.CAN_11BIT -> id in 0x7E8..0x7EF
        Elm327Framing.CAN_29BIT -> id and 0xFF.inv() == 0x18DAF100
        Elm327Framing.J1939 -> false
        else -> id in 0..0xFF
    }
}
