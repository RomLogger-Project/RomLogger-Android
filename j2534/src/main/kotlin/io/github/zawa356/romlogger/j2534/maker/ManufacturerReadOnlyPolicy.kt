package io.github.zawa356.romlogger.j2534.maker

import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.vehicle.ReviewedAllowlist
import io.github.zawa356.romlogger.j2534.vehicle.VehicleDefinitions

/**
 * Read-only transmit policy for manufacturer specific live data of one selected vehicle.
 *
 * Off by default: with [ReviewedAllowlist.NONE] everything is refused. With an opt-in
 * ([ManufacturerDefinition.optIn]) exactly these requests pass, and only to the control unit
 * whose definition names the identifier:
 * - 0x22 ReadDataByIdentifier with 1..n known identifiers, n = the ECU's stated limit
 *   (at most [MAX_IDENTIFIERS], so that a request always is one single frame);
 * - 0x21 ReadDataByLocalIdentifier with exactly one known identifier.
 *
 * Everything else is refused, among it every service that writes, controls, resets, unlocks
 * or changes the session (0x10, 0x11, 0x14, 0x27, 0x28, 0x2E, 0x2F, 0x30, 0x31, 0x34–0x37,
 * 0x3B, 0x3D, 0x3E, 0x85), 0x23 memory read (an address can hit anything), 0x2A/0x2C
 * (periodic / dynamically defined data) and 0x19 (fault memory is not live data; the generic
 * modes 03/07 of `Obd2ReadOnlyPolicy` exist for that). The rule is an allowlist: a service
 * not named above is refused as well. Identifiers of [ForbiddenIdentifiers] are refused
 * even when a definition lists them.
 *
 * Destinations: physical diagnostic ids only, 11-bit 0x700–0x7FF without 0x7DF and
 * 0x7E8–0x7EF, or 29-bit 0x18DAxxF1. Broadcasting is impossible. Protocol ISO15765 only:
 * raw CAN frames and K-Line are refused. BMW's extended addressing (6F1 plus a unit address)
 * passes [checkPayload] only, for the ELM327 path; [check] refuses it.
 */
class ManufacturerReadOnlyPolicy @JvmOverloads constructor(
    private val definition: ManufacturerDefinition,
    optIn: ReviewedAllowlist = ReviewedAllowlist.NONE,
) : TransmitPolicy {

    private val defects = VehicleDefinitions.validate(definition.vehicleDefinition)

    /** Records with at least one opted-in parameter. Synthetic sets need the opt-in as well. */
    private val allowed: Set<RecordRef> =
        if (defects.isNotEmpty()) emptySet()
        else definition.parameters
            .filter { it.id in optIn.parameterIds && VehicleDefinitions.sendRefusal(definition.vehicleDefinition, it.definition, optIn) == null }
            .map { it.record }
            .filter { ForbiddenIdentifiers.refusal(it.service, it.identifier) == null && addressRefusal(it.ecu.requestId, it.ecu.responseId, it.ecu.target) == null }
            .toSet()

    override fun check(msg: PassThruMsg): String? {
        if (msg.protocolId != J2534Protocol.ISO15765) return "manufacturer reads are defined for ISO15765 only (got ${J2534Protocol.name(msg.protocolId)})"
        if (msg.txFlags and J2534TxFlags.ISO15765_ADDR_TYPE != 0) return "extended addressing is not supported"
        if (msg.data.size <= J2534CanData.ID_BYTES) return "message too short for CAN id + request"
        val extended = msg.txFlags and J2534TxFlags.CAN_29BIT_ID != 0
        val id = J2534CanData.readId(msg.data)
        val ecu = definition.ecus.firstOrNull { it.requestId == id && it.extended == extended && it.target == null }
            ?: return "destination 0x%X is not a control unit of definition '%s'".format(id, definition.id)
        return checkPayload(ecu, J2534CanData.payload(msg.data))
    }

    /** Checks a request payload (service id first) for [ecu]. Null when allowed. */
    fun checkPayload(ecu: ManufacturerEcu, payload: ByteArray): String? {
        if (payload.isEmpty()) return "empty request"
        val sid = payload[0].toInt() and 0xFF
        val service = ReadService.entries.firstOrNull { it.sid == sid }
            ?: return "service 0x%02X is not in the manufacturer read allowlist".format(sid)
        if (allowed.isEmpty()) return "manufacturer reads are off (no opt-in for definition '${definition.id}')"
        val idBytes = payload.size - 1
        val count = idBytes / service.identifierBytes
        val limit = if (service == ReadService.DATA_ID) ecu.maxIdentifiers.coerceAtMost(if (ecu.target == null) MAX_IDENTIFIERS else MAX_IDENTIFIERS_EXTENDED) else 1
        if (idBytes == 0 || idBytes % service.identifierBytes != 0 || count > limit) {
            return "service 0x%02X takes 1..%d complete identifier(s) for this control unit".format(sid, limit)
        }
        val ids = (0 until count).map { i ->
            (0 until service.identifierBytes).fold(0) { acc, b -> (acc shl 8) or (payload[1 + i * service.identifierBytes + b].toInt() and 0xFF) }
        }
        if (ids.distinct().size != ids.size) return "the same identifier twice in one request"
        for (id in ids) {
            ForbiddenIdentifiers.refusal(service, id)?.let { return it }
            if (RecordRef(ecu, service, id) !in allowed) return "identifier 0x%X (service 0x%02X) is not opted in for control unit '%s'".format(id, sid, ecu.name)
        }
        return null
    }

    companion object {
        /** 1 + 3 * 2 = 7 bytes: the most that fits an ISO-TP single frame. */
        const val MAX_IDENTIFIERS = 3

        /** The unit address takes one of the seven bytes. */
        const val MAX_IDENTIFIERS_EXTENDED = 2

        /** BMW: request id of the tester, answers on [BMW_RESPONSE_BASE] + unit address. */
        const val BMW_REQUEST = 0x6F1
        const val BMW_RESPONSE_BASE = 0x600

        /** 0xDF addresses all units at once, 0xF1 is the tester itself. */
        private val BMW_UNITS = 0x01..0xDE

        /** Why the id pair is not a physical diagnostic address, or null. */
        @JvmOverloads
        fun addressRefusal(request: Int, response: Int, target: Int? = null): String? {
            if (target != null) {
                return when {
                    request != BMW_REQUEST -> "extended addressing is defined for request id 0x6F1 only"
                    target !in BMW_UNITS -> "unit address 0x%X is not a single control unit".format(target)
                    response != BMW_RESPONSE_BASE + target -> "response id 0x%X does not fit unit address 0x%02X".format(response, target)
                    else -> null
                }
            }
            if (request in 0..0x7FF) {
                return when {
                    request < 0x700 -> "request id 0x%X is outside the diagnostic range 0x700..0x7FF".format(request)
                    request == 0x7DF -> "request id 0x7DF is the broadcast id"
                    request in 0x7E8..0x7EF -> "request id 0x%X is an OBD response id".format(request)
                    response !in 0x700..0x7FF || response == 0x7DF || response == request -> "response id 0x%X does not fit request id 0x%X".format(response, request)
                    else -> null
                }
            }
            val target = (request ushr 8) and 0xFF
            return when {
                (request and 0xFFFF00FF.toInt()) != 0x18DA00F1 -> "request id 0x%X is not of the form 18DAxxF1".format(request)
                target == 0x33 || target == 0xF1 || target == 0xFF -> "target 0x%02X is not a single control unit".format(target)
                response != (0x18DAF100 or target) -> "response id 0x%X does not fit request id 0x%X".format(response, request)
                else -> null
            }
        }
    }
}

/**
 * Union of read-only policies for a channel that carries several kinds of requests (e.g.
 * generic OBD-II next to manufacturer reads): a message passes when one policy allows it.
 * The union is only as narrow as its widest member, so never add a permissive policy.
 */
class ReadOnlyPolicyUnion(private val policies: List<TransmitPolicy>) : TransmitPolicy {
    init {
        require(policies.isNotEmpty()) { "a union needs at least one policy" }
    }

    override fun check(msg: PassThruMsg): String? {
        val refusals = policies.map { it.check(msg) ?: return null }
        return refusals.distinct().joinToString("; ")
    }
}
