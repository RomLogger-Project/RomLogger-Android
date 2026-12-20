package io.github.zawa356.romlogger.j2534.obd

/**
 * Header/checksum codec for generic OBD-II on K-Line (synthetic research codec, Issue #50):
 * - ISO 9141-2: request `68 6A F1 <payload>`, response `48 6B <ecu> <payload>`.
 * - ISO 14230-4 (KWP2000 on K-Line): `<fmt> <target> <source> [len] <payload>`, where
 *   fmt bits 7..6 are the address mode (10 = physical, 11 = functional) and bits 5..0 the
 *   payload length (0 = a separate length byte follows). OBD requests use functional
 *   target 0x33 from tester 0xF1.
 * Each frame ends with a checksum = sum of all bytes mod 256.
 *
 * In J2534 (protocols ISO9141 / ISO14230) PASSTHRU_MSG data carries the header and the
 * payload; the adapter appends/strips the checksum unless ISO9141_NO_CHECKSUM is set, so
 * [request] returns bytes without checksum and [withChecksum] exists for raw frames.
 * Layouts re-typed from public descriptions (e.g. python-OBD's protocol classes and ELM327
 * documentation); not verified against the ISO texts. Not wired to any K-Line backend.
 */
object Obd2KLineFraming {
    enum class Format { ISO9141_2, ISO14230_4 }

    const val TESTER = 0xF1
    const val ISO9141_REQ_PRIO = 0x68
    const val ISO9141_REQ_TARGET = 0x6A
    const val ISO9141_RESP_PRIO = 0x48
    const val ISO9141_RESP_TARGET = 0x6B
    const val KWP_FUNCTIONAL_TARGET = 0x33

    /** OBD K-Line messages carry at most 7 payload bytes (SAE J1979 limit for these protocols). */
    const val MAX_OBD_PAYLOAD = 7

    class Frame(val format: Format, val target: Int, val source: Int, val functional: Boolean, val payload: ByteArray)

    /** Header + payload, no checksum (J2534 data for ISO9141 / ISO14230). */
    fun request(format: Format, payload: ByteArray): ByteArray {
        require(payload.size in 1..MAX_OBD_PAYLOAD) { "OBD K-Line payload must be 1..7 bytes" }
        val header = when (format) {
            Format.ISO9141_2 -> byteArrayOf(ISO9141_REQ_PRIO.toByte(), ISO9141_REQ_TARGET.toByte(), TESTER.toByte())
            Format.ISO14230_4 -> byteArrayOf((0xC0 or payload.size).toByte(), KWP_FUNCTIONAL_TARGET.toByte(), TESTER.toByte())
        }
        return header + payload
    }

    fun checksum(bytes: ByteArray): Int = bytes.fold(0) { acc, b -> (acc + (b.toInt() and 0xFF)) and 0xFF }

    fun withChecksum(bytes: ByteArray): ByteArray = bytes + checksum(bytes).toByte()

    /**
     * Parses one frame. With [hasChecksum] the last byte must be a valid checksum.
     * Returns null for anything that is not a well-formed frame of [format].
     */
    fun parse(format: Format, data: ByteArray, hasChecksum: Boolean): Frame? {
        val body = if (hasChecksum) {
            if (data.size < 2 || checksum(data.copyOf(data.size - 1)) != (data.last().toInt() and 0xFF)) return null
            data.copyOf(data.size - 1)
        } else {
            data
        }
        if (body.size < 4) return null
        val b0 = body[0].toInt() and 0xFF
        val target = body[1].toInt() and 0xFF
        val source = body[2].toInt() and 0xFF
        return when (format) {
            Format.ISO9141_2 -> when {
                b0 == ISO9141_REQ_PRIO && target == ISO9141_REQ_TARGET -> Frame(format, target, source, true, body.copyOfRange(3, body.size))
                b0 == ISO9141_RESP_PRIO && target == ISO9141_RESP_TARGET -> Frame(format, target, source, false, body.copyOfRange(3, body.size))
                else -> null
            }.takeIf { it == null || it.payload.size <= MAX_OBD_PAYLOAD }
            Format.ISO14230_4 -> {
                val mode = b0 ushr 6
                if (mode != 0x2 && mode != 0x3) return null // no-address formats are not used by OBD
                var len = b0 and 0x3F
                var start = 3
                if (len == 0) {
                    len = body[3].toInt() and 0xFF
                    start = 4
                }
                if (len == 0 || body.size != start + len) return null
                Frame(format, target, source, mode == 0x3, body.copyOfRange(start, body.size))
            }
        }
    }
}
