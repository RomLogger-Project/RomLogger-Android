package io.github.zawa356.romlogger.j2534.obd

import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy

/**
 * Read-only transmit policy for generic OBD-II over CAN (Issue #50 research).
 *
 * Allows only: service 0x01 (current data, 1..6 PIDs) and 0x09 (vehicle information, one
 * InfoType); optionally 0x03 / 0x07 (read stored / pending DTCs) when [allowReadDtc].
 * Service 0x04 (clear DTCs / reset emission data) is always refused, as is every other
 * service (0x02 freeze frame, 0x08 on-board control, UDS 0x10/0x11/0x27/0x2E/0x31/0x34…).
 *
 * Destinations: OBD-II legislated ids only — 11-bit 0x7DF (functional) and 0x7E0–0x7E7
 * (physical), 29-bit 0x18DB33F1 (functional) and 0x18DAxxF1 (physical).
 * For protocol CAN (raw frames) only ISO-TP single frames carrying an allowed request and
 * flow-control frames (needed when a client does ISO-TP itself) are allowed.
 */
class Obd2ReadOnlyPolicy @JvmOverloads constructor(
    private val allowReadDtc: Boolean = false,
) : TransmitPolicy {

    override fun check(msg: PassThruMsg): String? {
        if (msg.protocolId != J2534Protocol.ISO15765 && msg.protocolId != J2534Protocol.CAN) {
            return "OBD-II read-only policy covers CAN/ISO15765 only (got ${J2534Protocol.name(msg.protocolId)})"
        }
        if (msg.txFlags and J2534TxFlags.ISO15765_ADDR_TYPE != 0) return "extended addressing is not an OBD-II legislated format"
        val d = msg.data
        if (d.size < 5) return "message too short for CAN id + request"
        val id = ((d[0].toInt() and 0xFF) shl 24) or ((d[1].toInt() and 0xFF) shl 16) or
            ((d[2].toInt() and 0xFF) shl 8) or (d[3].toInt() and 0xFF)
        val ext = msg.txFlags and J2534TxFlags.CAN_29BIT_ID != 0
        val physical = isPhysical(id, ext)
        if (!physical && !isFunctional(id, ext)) return "destination 0x%X is not an OBD-II request id".format(id)
        val body = d.copyOfRange(4, d.size)
        if (msg.protocolId == J2534Protocol.ISO15765) return checkPayload(body)
        // Raw CAN: interpret the ISO-TP PCI byte.
        val pci = body[0].toInt() and 0xFF
        return when (pci ushr 4) {
            0x0 -> {
                val len = pci and 0x0F
                if (len == 0 || len > 7 || len > body.size - 1) "malformed single frame" else checkPayload(body.copyOfRange(1, 1 + len))
            }
            0x3 -> if (physical && (pci and 0x0F) <= 2 && body.size >= 3) null else "flow control only to a physical OBD-II id"
            else -> "multi-frame requests are not needed for read-only OBD-II and are refused"
        }
    }

    /** Checks a request payload (service id first). Null when allowed. */
    fun checkPayload(p: ByteArray): String? {
        if (p.isEmpty()) return "empty request"
        val sid = p[0].toInt() and 0xFF
        return when (sid) {
            0x01 -> if (p.size in 2..7) null else "service 0x01 takes 1..6 PIDs"
            0x09 -> if (p.size == 2) null else "service 0x09 takes exactly one InfoType"
            0x03, 0x07 -> when {
                !allowReadDtc -> "service 0x%02X (read DTC) not enabled in this policy".format(sid)
                p.size != 1 -> "service 0x%02X takes no parameters".format(sid)
                else -> null
            }
            0x04 -> "service 0x04 (clear DTCs / reset emission data) is forbidden"
            else -> "service 0x%02X is not in the read-only OBD-II allowlist".format(sid)
        }
    }

    companion object {
        const val FUNCTIONAL_11 = 0x7DF
        const val FUNCTIONAL_29 = 0x18DB33F1

        fun isFunctional(id: Int, ext: Boolean) = if (ext) id == FUNCTIONAL_29 else id == FUNCTIONAL_11
        fun isPhysical(id: Int, ext: Boolean) = if (ext) (id and 0xFFFF00FF.toInt()) == 0x18DA00F1 else id in 0x7E0..0x7E7
    }
}
