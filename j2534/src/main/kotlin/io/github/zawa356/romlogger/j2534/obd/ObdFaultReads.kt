package io.github.zawa356.romlogger.j2534.obd

import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.elm327.Elm327RequestPolicy

/**
 * The reads of trouble codes, and the rule that nothing else passes. Used next to the policy of the values,
 * which stays as it is ([Obd2ReadOnlyPolicy]). Service 0x04 (clear) has no form here.
 *
 * SAE J1979: 03 confirmed, 07 pending, 0A permanent codes, 02 one value of freeze frame 0, 01 01 the number of
 * codes and the lamp, 01 0C / 01 0D engine and vehicle speed. J1979-2 ([ObdOnUds]): 19 42 33 with the status
 * "confirmed" or "pending". Written from public descriptions; never compared with a vehicle.
 */
object ObdFaultReads {
    const val STORED = 0x03
    const val PENDING = 0x07
    const val PERMANENT = 0x0A
    const val STATUS_PID = 0x01
    const val RPM_PID = 0x0C
    const val SPEED_PID = 0x0D
    const val UDS_PENDING = 0x04
    const val UDS_CONFIRMED = 0x08

    fun codes(service: Int) = byteArrayOf(service.toByte())
    fun now(pid: Int) = byteArrayOf(0x01, pid.toByte())
    fun frozen(pid: Int) = byteArrayOf(0x02, pid.toByte(), 0)
    fun uds(status: Int) = byteArrayOf(0x19, 0x42, 0x33, status.toByte(), 0x1E)

    /** Null when [p] is one of the reads, otherwise the reason for refusing. */
    fun refusal(p: ByteArray): String? {
        fun at(i: Int) = p[i].toInt() and 0xFF
        val ok = when (if (p.isEmpty()) -1 else at(0)) {
            STORED, PENDING, PERMANENT -> p.size == 1
            0x01 -> p.size == 2 && at(1) in setOf(STATUS_PID, RPM_PID, SPEED_PID)
            0x02 -> p.size == 3 && at(2) == 0
            else -> isUds(p)
        }
        return if (ok) null else "not a read of trouble codes"
    }

    fun isUds(p: ByteArray): Boolean = p.contentEquals(uds(UDS_PENDING)) || p.contentEquals(uds(UDS_CONFIRMED))

    /** To the standard OBD-II addresses only; the UDS form on CAN only. */
    val ELM_POLICY = Elm327RequestPolicy { payload, d ->
        val id = d.requestId
        when {
            d.target != null || id != null && !Obd2ReadOnlyPolicy.isFunctional(id, id > 0x7FF) && !Obd2ReadOnlyPolicy.isPhysical(id, id > 0x7FF) -> "not an OBD request id"
            d.protocol?.isCan != true && isUds(payload) -> "OBD on UDS needs CAN"
            else -> refusal(payload)
        }
    }

    // ---- answers ---------------------------------------------------------------------------

    /**
     * The codes in all answers of one unit to [service]; null when one of them has another shape. On CAN there is one
     * with a count, on K-line and J1850 as many as needed with three codes each, filled up with zeros.
     */
    fun decodeCodes(service: Int, answers: List<ByteArray>, can: Boolean): List<String>? {
        if (answers.isEmpty() || answers.any { it.isEmpty() || it[0].toInt() and 0xFF != service + 0x40 }) return null
        val pairs = if (can) {
            val a = answers.singleOrNull() ?: return null
            if (a.size < 2) return null
            val n = a[1].toInt() and 0xFF
            // Some units fill up with zeros behind the announced codes.
            if (a.size < 2 + 2 * n || a.drop(2 + 2 * n).any { it != 0.toByte() }) return null
            a.copyOfRange(2, 2 + 2 * n)
        } else {
            if (answers.any { it.size % 2 != 1 }) return null
            answers.flatMap { it.drop(1) }.toByteArray()
        }
        return (pairs.indices step 2).map { pairs[it].toInt() and 0xFF to (pairs[it + 1].toInt() and 0xFF) }
            .filter { it != 0 to 0 }.map { (hi, lo) -> Obd2Pids.formatDtc(hi, lo) }
    }

    /** `59 42 33 <status> <severity> <format>` and five bytes per code: severity, code (3), status. */
    fun decodeUds(answer: ByteArray): List<String>? {
        if (answer.size < 6 || (answer.size - 6) % 5 != 0 || !answer.copyOf(3).contentEquals(byteArrayOf(0x59, 0x42, 0x33))) return null
        return (6 until answer.size step 5).map { at ->
            fun b(i: Int) = answer[at + i].toInt() and 0xFF
            Obd2Pids.formatDtc(b(1), b(2)) + "-%02X".format(b(3))
        }
    }
}

/** [ObdFaultReads] to one ECU on 11-bit ISO15765, nothing else. */
class ObdFaultReadPolicy : TransmitPolicy {
    override fun check(msg: PassThruMsg): String? = when {
        msg.protocolId != J2534Protocol.ISO15765 || msg.txFlags and J2534TxFlags.ISO15765_FRAME_PAD.inv() != 0 -> "trouble codes are read over 11-bit ISO15765 only"
        msg.data.size <= J2534CanData.ID_BYTES -> "message too short for CAN id + request"
        !Obd2ReadOnlyPolicy.isPhysical(J2534CanData.readId(msg.data), false) -> "not the request id of one OBD-II unit"
        else -> ObdFaultReads.refusal(J2534CanData.payload(msg.data))
    }
}
