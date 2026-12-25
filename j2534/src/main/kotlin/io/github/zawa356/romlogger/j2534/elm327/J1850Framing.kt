package io.github.zawa356.romlogger.j2534.elm327

/**
 * Generic OBD-II on SAE J1850 as an ELM327 shows it with headers on: three header bytes, up to
 * seven data bytes, CRC-8. The adapter builds requests itself (`61 6A F1` on PWM, `68 6A F1` on
 * VPW); answers carry `41 6B <ecu>` (PWM, Ford until about 2003) or `48 6B <ecu>` (VPW, GM and
 * Chrysler of the same time). In-frame response bytes are not shown by the adapter. Written from
 * public descriptions; never compared with a vehicle.
 */
internal object J1850Framing {
    private const val RESPONSE_TARGET = 0x6B
    private const val MAX_PAYLOAD = 7

    fun responsePriority(framing: Elm327Framing): Int = if (framing == Elm327Framing.J1850_PWM) 0x41 else 0x48

    /** Sender and payload of an intact answer frame, otherwise null. */
    fun answer(framing: Elm327Framing, raw: ByteArray): Pair<Int, ByteArray>? {
        if (raw.size !in 5..3 + MAX_PAYLOAD + 1) return null
        if (raw[0].toInt() and 0xFF != responsePriority(framing) || raw[1].toInt() and 0xFF != RESPONSE_TARGET) return null
        if (crc(raw, raw.size - 1) != raw.last()) return null
        return (raw[2].toInt() and 0xFF) to raw.copyOfRange(3, raw.size - 1)
    }

    fun answerFrame(framing: Elm327Framing, ecu: Int, payload: ByteArray): ByteArray {
        val body = byteArrayOf(responsePriority(framing).toByte(), RESPONSE_TARGET.toByte(), ecu.toByte()) + payload
        return body + crc(body, body.size)
    }

    /** CRC-8/SAE-J1850: polynomial 0x1D, start 0xFF, inverted. */
    fun crc(bytes: ByteArray, count: Int): Byte {
        var c = 0xFF
        for (i in 0 until count) {
            c = c xor (bytes[i].toInt() and 0xFF)
            repeat(8) { c = if (c and 0x80 != 0) (c shl 1) xor 0x1D and 0xFF else c shl 1 }
        }
        return (c xor 0xFF).toByte()
    }
}
