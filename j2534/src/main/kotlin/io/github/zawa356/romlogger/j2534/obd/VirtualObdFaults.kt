package io.github.zawa356.romlogger.j2534.obd

/** Trouble codes of a pretend ECU as two-byte numbers, and its answers in the CAN form. All synthetic. */
class VirtualObdFaults @JvmOverloads constructor(
    @Volatile var stored: List<Int> = emptyList(),
    @Volatile var pending: List<Int> = emptyList(),
    /** Null = an ECU before permanent codes: service 0A is not supported. */
    @Volatile var permanent: List<Int>? = null,
    /** Mode 02 data by PID; kept for the first stored code. */
    @Volatile var freezeFrame: Map<Int, ByteArray> = emptyMap(),
) {
    /** How often service 04 arrived. */
    @Volatile var clears = 0
        private set

    /** `7F 04 xx` instead of clearing. */
    @Volatile var clearRefusal: Int? = null

    /** Clears without saying so. */
    @Volatile var silentClear = false

    /** Null = no answer. Only for what [handles] names. */
    fun answer(request: ByteArray): ByteArray? = when (request[0].toInt() and 0xFF) {
        0x01 -> byteArrayOf(0x41, 1, ((if (stored.isEmpty()) 0 else 0x80) + stored.size).toByte(), 0, 0, 0)
        0x02 -> frozen(request)
        0x03 -> list(0x43, stored)
        0x07 -> list(0x47, pending)
        0x0A -> permanent?.let { list(0x4A, it) } ?: byteArrayOf(0x7F, 0x0A, 0x11)
        0x04 -> {
            clears++
            clearRefusal?.let { byteArrayOf(0x7F, 0x04, it.toByte()) } ?: run {
                stored = emptyList(); pending = emptyList(); freezeFrame = emptyMap()
                byteArrayOf(0x44).takeIf { !silentClear }
            }
        }
        else -> null
    }

    /** `19 42 33 <status> 1E`; the failure type of every code is 1C. */
    fun answerUds(request: ByteArray): ByteArray {
        val status = request[3].toInt()
        return byteArrayOf(0x59, 0x42, 0x33, 0x0C, 0x1E, 0x04) + (if (status == ObdFaultReads.UDS_CONFIRMED) stored else pending)
            .flatMap { listOf(2, (it ushr 8).toByte(), it.toByte(), 0x1C, status.toByte()) }
    }

    fun handles(request: ByteArray): Boolean = request[0].toInt() in setOf(0x02, 0x03, 0x04, 0x07, 0x0A) || request.contentEquals(byteArrayOf(1, 1))

    private fun frozen(r: ByteArray): ByteArray? {
        if (r.size != 3 || r[2].toInt() != 0) return null
        val pid = r[1].toInt() and 0xFF
        val data = when (pid) {
            0 -> Obd2Pids.encodeBitmap(0, freezeFrame.keys + 2)
            2 -> (stored.firstOrNull() ?: 0).let { byteArrayOf((it ushr 8).toByte(), it.toByte()) }
            else -> freezeFrame[pid] ?: return null
        }
        return byteArrayOf(0x42, pid.toByte(), 0) + data
    }

    private fun list(service: Int, codes: List<Int>) =
        byteArrayOf(service.toByte(), codes.size.toByte()) + codes.flatMap { listOf((it ushr 8).toByte(), it.toByte()) }
}
