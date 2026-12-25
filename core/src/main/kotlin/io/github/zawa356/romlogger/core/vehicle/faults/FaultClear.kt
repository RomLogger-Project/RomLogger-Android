package io.github.zawa356.romlogger.core.vehicle.faults

import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Permission to send the clear request once. Only [FaultCodeSession] creates it, after every condition
 * was checked on the same link; the transport uses it up right before sending.
 */
class FaultClearPermit internal constructor() {
    private val used = AtomicBoolean(false)

    internal fun use() {
        if (!used.compareAndSet(false, true)) throw VehicleSafetyRefusedException("clear permit already used; not sent")
    }
}

/**
 * The only request of this app that changes something in the ECU: the ECU reset of SSM2 (write 0x40 to
 * 0x000060), which erases the trouble codes and the learned values. The bytes are fixed; there is no way to
 * build another write. Same frame as RomRaider's "ECU reset". NOT verified on a vehicle.
 */
internal object FaultClearRequest {
    fun bytes(): ByteArray = byteArrayOf(0x80.toByte(), 0x10, 0xF0.toByte(), 0x05, 0xB8.toByte(), 0x00, 0x00, 0x60, 0x40, 0xDD.toByte())

    /** The ECU answers a write with 0xF8 and the written byte. */
    const val RESPONSE = 0xF8
    private const val WRITTEN = 0x40

    /** Byte budget of the answer deadline: about 2 s, because erasing may take the ECU longer than reading. */
    const val ANSWER_WAIT_BYTES = 500

    fun isConfirmation(data: ByteArray): Boolean =
        data.size == 2 && (data[0].toInt() and 0xFF) == RESPONSE && data[1].toInt() == WRITTEN
}

enum class FaultClearAnswer {
    ACCEPTED,
    /** Sent, or perhaps sent, without a confirmation. */
    UNKNOWN,
    NOT_SENT,
}
