package io.github.zawa356.romlogger.j2534.can

import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Status

/**
 * One classic CAN 2.0 data frame (no CAN FD, no remote frames).
 *
 * @property id 11-bit (0..0x7FF) or 29-bit (0..0x1FFFFFFF) identifier.
 * @property extended true for a 29-bit identifier.
 * @property data 0..8 payload bytes (the DLC is `data.size`).
 */
class CanFrame(val id: Int, val extended: Boolean, data: ByteArray) {
    val data: ByteArray = data.copyOf()

    init {
        require(data.size <= MAX_DLC) { "classic CAN carries at most 8 bytes (got ${data.size})" }
        if (extended) {
            require(id in 0..MAX_EXT_ID) { "29-bit id out of range: 0x%X".format(id) }
        } else {
            require(id in 0..MAX_STD_ID) { "11-bit id out of range: 0x%X".format(id) }
        }
    }

    val dlc: Int get() = data.size

    override fun equals(other: Any?): Boolean =
        other is CanFrame && other.id == id && other.extended == extended && other.data.contentEquals(data)

    override fun hashCode(): Int = (id * 31 + extended.hashCode()) * 31 + data.contentHashCode()

    override fun toString(): String =
        (if (extended) "%08X" else "%03X").format(id) + " [" + dlc + "] " + data.toHex()

    companion object {
        const val MAX_DLC = 8
        const val MAX_STD_ID = 0x7FF
        const val MAX_EXT_ID = 0x1FFFFFFF

        fun std(id: Int, vararg bytes: Int) = CanFrame(id, false, bytesOf(*bytes))
        fun ext(id: Int, vararg bytes: Int) = CanFrame(id, true, bytesOf(*bytes))
    }
}

/**
 * Conversions between J2534 message data and CAN identifiers.
 *
 * For protocol CAN and ISO15765 a PASSTHRU_MSG carries the identifier as the first four
 * bytes, big-endian, followed by the payload (≤ 8 bytes for raw CAN, ≤ 4095 for ISO15765).
 */
object J2534CanData {
    const val ID_BYTES = 4

    fun readId(data: ByteArray): Int {
        if (data.size < ID_BYTES) {
            throw J2534Exception(J2534Status.ERR_INVALID_MSG, "CAN message needs a 4-byte identifier (got ${data.size} bytes)")
        }
        return ((data[0].toInt() and 0xFF) shl 24) or ((data[1].toInt() and 0xFF) shl 16) or
            ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
    }

    fun payload(data: ByteArray): ByteArray = data.copyOfRange(ID_BYTES, data.size)

    fun build(id: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(ID_BYTES + payload.size)
        out[0] = (id ushr 24).toByte()
        out[1] = (id ushr 16).toByte()
        out[2] = (id ushr 8).toByte()
        out[3] = id.toByte()
        payload.copyInto(out, ID_BYTES)
        return out
    }

    /**
     * Validates an identifier against the 11/29-bit choice of a message.
     * Throws ERR_INVALID_MSG when the identifier does not fit.
     */
    fun checkId(id: Int, extended: Boolean) {
        val ok = if (extended) id in 0..CanFrame.MAX_EXT_ID else id in 0..CanFrame.MAX_STD_ID
        if (!ok) {
            throw J2534Exception(
                J2534Status.ERR_INVALID_MSG,
                "identifier 0x%X does not fit a %s frame".format(id, if (extended) "29-bit" else "11-bit"),
            )
        }
    }
}

internal fun bytesOf(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

internal fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
