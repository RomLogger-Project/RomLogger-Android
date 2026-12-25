package io.github.zawa356.romlogger.j2534.ssmcan

import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.elm327.Elm327Destination
import io.github.zawa356.romlogger.j2534.elm327.Elm327RequestPolicy
import io.github.zawa356.romlogger.j2534.elm327.Elm327Framing

/**
 * The two reads of Subaru's SSM over CAN (ISO-TP, 500 kbit/s, 11-bit ids), and the rule that nothing
 * else passes: `AA` (who are you; the CAN form of SSM's 0xBF) and `A8 00` with 1..[MAX_ADDRESSES]
 * complete 24-bit addresses, answered once. Only to the engine (7E0) or transmission (7E1) unit,
 * never broadcast. The block read 0xA0, continuous answers and every write have no form here.
 *
 * The message layout is a fact taken from public open source loggers (docs/research/j2534-compat/ssm-can.md);
 * no code was copied. Never compared with a vehicle.
 */
object SsmCanReads {
    const val INIT: Int = 0xAA
    const val READ: Int = SsmProtocol.CMD_READ_ADDRESSES
    const val MAX_ADDRESSES = SsmProtocol.ADDRESSES_PER_REQUEST

    /** Request id to response id of the units that may be asked. */
    val UNITS: Map<Int, Int> = mapOf(0x7E0 to 0x7E8, 0x7E1 to 0x7E9)

    /** Null when [payload] is one of the reads and [requestId] one of the units; otherwise the reason for refusing. */
    fun refusal(requestId: Int?, payload: ByteArray): String? {
        if (requestId !in UNITS) return "SSM over CAN goes to 0x7E0 or 0x7E1 only"
        return when (payload.firstOrNull()?.toInt()?.and(0xFF)) {
            INIT -> if (payload.size == 1) null else "identification request with extra data"
            READ ->
                if (payload.size >= 5 && payload[1].toInt() == SsmProtocol.READ_MODE_SINGLE && (payload.size - 2) % 3 == 0 && (payload.size - 2) / 3 <= MAX_ADDRESSES) null
                else "malformed, oversized or continuous address read"
            else -> "not an SSM read"
        }
    }

    fun refusal(destination: Elm327Destination, payload: ByteArray): String? =
        if (destination.functional || destination.target != null || destination.protocol?.framing != Elm327Framing.CAN_11BIT) "SSM over CAN needs an 11-bit CAN bus and a single unit"
        else refusal(destination.requestId, payload)

    fun init(): ByteArray = byteArrayOf(INIT.toByte())

    fun read(addresses: List<Int>): ByteArray {
        require(addresses.size in 1..MAX_ADDRESSES && addresses.all { it in 0..SsmProtocol.MAX_ADDRESS }) { "addresses out of range" }
        return byteArrayOf(READ.toByte(), SsmProtocol.READ_MODE_SINGLE.toByte()) +
            addresses.flatMap { listOf((it ushr 16).toByte(), (it ushr 8).toByte(), it.toByte()) }
    }
}

/** For the ELM327: generic OBD-II (the opening request) and [SsmCanReads]. */
internal val SSM_CAN_ELM_POLICY = Elm327RequestPolicy { payload, d ->
    if (Elm327RequestPolicy.STANDARD_OBD.check(payload, d) == null) null else SsmCanReads.refusal(d, payload)
}

/** For a J2534 channel: [SsmCanReads] only. */
class SsmCanReadOnlyPolicy : TransmitPolicy {
    override fun check(msg: PassThruMsg): String? = when {
        msg.protocolId != J2534Protocol.ISO15765 -> "SSM over CAN is defined for ISO15765 only"
        // Padding is the only flag: no 29-bit id, no extended addressing.
        msg.txFlags and io.github.zawa356.romlogger.j2534.api.J2534TxFlags.ISO15765_FRAME_PAD.inv() != 0 -> "unexpected transmit flags"
        msg.data.size <= J2534CanData.ID_BYTES -> "message too short for CAN id + request"
        else -> SsmCanReads.refusal(J2534CanData.readId(msg.data), J2534CanData.payload(msg.data))
    }
}
