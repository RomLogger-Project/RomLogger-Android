package io.github.zawa356.romlogger.j2534.obd

import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.can.J2534CanData

/**
 * OBD on UDS (SAE J1979-2, also ISO 27145-2): new cars that no longer answer mode 01 give the same
 * values under the data identifiers 0xF400 + PID of service 0x22, the bitmaps of supported PIDs
 * included. So one request is translated to the other and the decoders stay as they are.
 * Written from public descriptions; never compared with a vehicle.
 */
object ObdOnUds {
    const val SERVICE: Byte = 0x22
    private const val PAGE: Byte = 0xF4.toByte()

    /** Null when [payload] reads exactly one mode 01 value, otherwise the reason for refusing. */
    fun refusal(payload: ByteArray): String? =
        if (payload.size == 3 && payload[0] == SERVICE && payload[1] == PAGE) null else "service 0x22 is allowed for one identifier 0xF400..0xF4FF only"

    /** `01 xx` as `22 F4 xx`; null for anything else. */
    fun request(mode01: ByteArray): ByteArray? =
        if (mode01.size == 2 && mode01[0] == 0x01.toByte()) byteArrayOf(SERVICE, PAGE, mode01[1]) else null

    /** `62 F4 xx …` as `41 xx …`, a refusal of 0x22 as one of 0x01; anything else unchanged. */
    fun answer(uds: ByteArray): ByteArray = when {
        uds.size >= 3 && uds[0] == 0x62.toByte() && uds[1] == PAGE -> byteArrayOf(0x41) + uds.copyOfRange(2, uds.size)
        uds.size == 3 && uds[0] == 0x7F.toByte() && uds[1] == SERVICE -> byteArrayOf(0x7F, 0x01, uds[2])
        else -> uds
    }
}

/** [ObdOnUds] requests to the OBD-II request ids over ISO15765, nothing else. */
class ObdOnUdsPolicy : TransmitPolicy {
    override fun check(msg: PassThruMsg): String? {
        if (msg.protocolId != J2534Protocol.ISO15765 || msg.txFlags and J2534TxFlags.ISO15765_ADDR_TYPE != 0) return "OBD on UDS is defined for ISO15765 only"
        if (msg.data.size <= J2534CanData.ID_BYTES) return "message too short for CAN id + request"
        val ext = msg.txFlags and J2534TxFlags.CAN_29BIT_ID != 0
        val id = J2534CanData.readId(msg.data)
        if (!Obd2ReadOnlyPolicy.isPhysical(id, ext) && !Obd2ReadOnlyPolicy.isFunctional(id, ext)) return "destination 0x%X is not an OBD-II request id".format(id)
        return ObdOnUds.refusal(J2534CanData.payload(msg.data))
    }
}

/** Mode 01 for the caller, service 0x22 on the bus. */
class ObdOnUdsTransport(private val inner: Obd2Transport) : Obd2Transport {
    override fun send(request: ByteArray, functional: Boolean) = inner.send(
        ObdOnUds.request(request) ?: throw Obd2TransportException(io.github.zawa356.romlogger.j2534.api.J2534Status.ERR_INVALID_MSG, "only one mode 01 value per request"), functional,
    )

    override fun receive(timeoutMs: Int): ByteArray? = inner.receive(timeoutMs)?.let(ObdOnUds::answer)
}
