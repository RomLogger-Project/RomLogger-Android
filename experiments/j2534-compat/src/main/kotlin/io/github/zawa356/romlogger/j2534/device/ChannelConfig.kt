package io.github.zawa356.romlogger.j2534.device

import io.github.zawa356.romlogger.j2534.api.J2534Config as C
import io.github.zawa356.romlogger.j2534.api.J2534Protocol as P
import io.github.zawa356.romlogger.j2534.api.J2534Status

/**
 * Per-channel GET_CONFIG / SET_CONFIG table.
 *
 * Only the parameters that the J2534-1 04.04 generation lists for a protocol exist in its
 * table; a parameter that is not in the table is answered with ERR_NOT_SUPPORTED for both
 * GET and SET (it is never silently accepted). Defaults are the values commonly published
 * for 04.04 drivers; K-line timing values are in the API's units (P1/P3/P4 in 0.5 ms,
 * W/T in ms) and are stored as given. Whether a value is actually applied is decided by
 * the backend ([io.github.zawa356.romlogger.j2534.api.BackendChannel.applyConfig]); a
 * backend that cannot apply a parameter must refuse it, and the table then keeps the old
 * value.
 */
internal class ChannelConfig(protocolId: Int, baudRate: Int) {
    private val values: MutableMap<Int, Int> = defaults(protocolId, baudRate).toMutableMap()

    fun has(parameter: Int): Boolean = parameter in values

    fun get(parameter: Int): Int? = values[parameter]

    operator fun set(parameter: Int, value: Int) {
        require(parameter in values)
        values[parameter] = value
    }

    val loopback: Boolean get() = values[C.LOOPBACK] == 1

    /** Generic range check before the backend sees the value; STATUS_NOERROR when plausible. */
    fun validate(parameter: Int, value: Int): Int = when (parameter) {
        C.LOOPBACK -> if (value == 0 || value == 1) J2534Status.STATUS_NOERROR else J2534Status.ERR_INVALID_IOCTL_VALUE
        C.PARITY -> if (value in C.NO_PARITY..C.EVEN_PARITY) J2534Status.STATUS_NOERROR else J2534Status.ERR_INVALID_IOCTL_VALUE
        C.DATA_BITS -> if (value == C.DATA_BITS_8 || value == C.DATA_BITS_7) J2534Status.STATUS_NOERROR else J2534Status.ERR_INVALID_IOCTL_VALUE
        C.DATA_RATE -> if (value > 0) J2534Status.STATUS_NOERROR else J2534Status.ERR_INVALID_IOCTL_VALUE
        else -> if (value in 0..0xFFFF) J2534Status.STATUS_NOERROR else J2534Status.ERR_INVALID_IOCTL_VALUE
    }

    companion object {
        private fun kLine(baud: Int) = mapOf(
            C.DATA_RATE to baud, C.LOOPBACK to 0,
            C.P1_MIN to 0, C.P1_MAX to 40, C.P2_MIN to 50, C.P2_MAX to 100,
            C.P3_MIN to 110, C.P3_MAX to 0xFFFF, C.P4_MIN to 10, C.P4_MAX to 40,
            C.W0 to 300, C.W1 to 300, C.W2 to 20, C.W3 to 20, C.W4 to 50, C.W5 to 300,
            C.TIDLE to 300, C.TINIL to 25, C.TWUP to 50,
            C.PARITY to C.NO_PARITY, C.DATA_BITS to C.DATA_BITS_8, C.FIVE_BAUD_MOD to 0,
        )

        private fun can(baud: Int) = mapOf(
            C.DATA_RATE to baud, C.LOOPBACK to 0, C.BIT_SAMPLE_POINT to 80, C.SYNC_JUMP_WIDTH to 15,
        )

        fun defaults(protocolId: Int, baud: Int): Map<Int, Int> = when (protocolId) {
            P.ISO9141, P.ISO14230 -> kLine(baud)
            P.CAN -> can(baud)
            P.ISO15765 -> can(baud) + mapOf(
                C.ISO15765_BS to 0, C.ISO15765_STMIN to 0, C.BS_TX to 0xFFFF, C.STMIN_TX to 0xFFFF,
                C.ISO15765_WFT_MAX to 0,
            )
            else -> mapOf(C.DATA_RATE to baud, C.LOOPBACK to 0)
        }
    }
}
