package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.maker.ManufacturerEcu
import io.github.zawa356.romlogger.j2534.maker.ManufacturerReadOnlyPolicy
import io.github.zawa356.romlogger.j2534.obd.Obd2ReadOnlyPolicy

/**
 * One CAN request id with the one response id expected for it. Can only be made for diagnostic
 * ids ([obd], [manufacturer]); [Elm327Allowlist] permits addressing commands for exactly the
 * pair being selected and nothing else.
 */
class Elm327Address private constructor(val requestId: Int, val responseId: Int, val extended: Boolean, val target: Int? = null) {

    val functional: Boolean get() = Obd2ReadOnlyPolicy.isFunctional(requestId, extended)

    /**
     * True for the ISO 15765-4 pairs (and the functional ids), for which the adapter's own
     * flow control and default receive filter are meant. For any other pair both must be set.
     */
    val standard: Boolean get() = target == null && (functional || Obd2ReadOnlyPolicy.isPhysical(requestId, extended) && responseId == standardResponse(requestId, extended))

    /** The addressing commands of this pair, in the order they are sent. */
    internal val headerCommands: List<String> =
        if (extended) listOf("ATCP18", "ATSH%06X".format(requestId and 0xFFFFFF)) else listOf("ATSH%03X".format(requestId))
    internal val filterCommand: String = (if (extended) "ATCRA%08X" else "ATCRA%03X").format(responseId)
    internal val flowControlId: String = (if (extended) "ATFCSH%08X" else "ATFCSH%03X").format(requestId)

    /** The adapter puts the unit address in front of every frame and expects the tester address in front of answers. */
    internal val extensionCommand: String = if (target == null) "ATCEA" else "ATCEA%02X".format(target)

    /** The flow control frame carries the unit address too. */
    internal val flowControlData: String = if (target == null) Elm327Allowlist.FLOW_CONTROL_DATA else "ATFCSD%02X300000".format(target)

    override fun equals(other: Any?) = other is Elm327Address && other.requestId == requestId && other.responseId == responseId && other.extended == extended && other.target == target
    override fun hashCode() = (requestId * 31 + responseId) * 31 + (target ?: 0)
    override fun toString() = "%X%s->%X".format(requestId, target?.let { "/%02X".format(it) }.orEmpty(), responseId)

    companion object {
        private fun standardResponse(request: Int, extended: Boolean) = if (extended) 0x18DAF100 or ((request ushr 8) and 0xFF) else request + 8

        /** Generic OBD-II request (functional or physical) to the ECU answering on [responseId]; null for other ids. */
        @JvmStatic
        fun obd(responseId: Int, functional: Boolean, extended: Boolean): Elm327Address? {
            if (!Elm327Allowlist.isDiagnosticResponseId(responseId, if (extended) Elm327Framing.CAN_29BIT else Elm327Framing.CAN_11BIT)) return null
            val request = when {
                functional -> if (extended) Obd2ReadOnlyPolicy.FUNCTIONAL_29 else Obd2ReadOnlyPolicy.FUNCTIONAL_11
                extended -> 0x18DA00F1 or ((responseId and 0xFF) shl 8)
                else -> responseId - 8
            }
            return Elm327Address(request, responseId, extended)
        }

        /** Physical pair of a manufacturer definition; null when [ManufacturerReadOnlyPolicy.addressRefusal] objects. */
        @JvmStatic
        @JvmOverloads
        fun manufacturer(requestId: Int, responseId: Int, target: Int? = null): Elm327Address? =
            if (ManufacturerReadOnlyPolicy.addressRefusal(requestId, responseId, target) != null) null
            else Elm327Address(requestId, responseId, requestId > 0x7FF, target)

        @JvmStatic
        fun of(ecu: ManufacturerEcu): Elm327Address? = manufacturer(ecu.requestId, ecu.responseId, ecu.target)
    }
}
