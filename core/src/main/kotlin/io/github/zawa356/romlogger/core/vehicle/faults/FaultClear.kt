package io.github.zawa356.romlogger.core.vehicle.faults

import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Permission for one clear. Only [clearFaults] creates it, after every condition was checked on the same
 * link; the transport uses it up right before sending.
 */
class FaultClearPermit internal constructor() {
    private val used = AtomicBoolean(false)

    fun use() {
        if (!used.compareAndSet(false, true)) throw VehicleSafetyRefusedException("clear permit already used; not sent")
    }
}

/**
 * With [ObdClearRequest] the only request of this app that changes something in the ECU: the ECU reset of SSM2 (write 0x40 to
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

/** The same over OBD-II: service 0x04 of SAE J1979, which has no parameters. NOT verified on a vehicle. */
object ObdClearRequest {
    const val SERVICE = 0x04
    const val RESPONSE = 0x44
    fun bytes(): ByteArray = byteArrayOf(SERVICE.toByte())
}

enum class FaultClearAnswer {
    ACCEPTED,
    /** The ECU answered that it does not; nothing was erased. */
    REFUSED,
    /** Sent, or perhaps sent, without a confirmation. */
    UNKNOWN,
    NOT_SENT,
}

/** An open link outside a recording on which codes can be read and cleared. */
interface FaultLink {
    fun read(): FaultReadResult

    /** Null when engine speed and vehicle speed, read now, are both exactly 0. */
    fun motionProblem(): FaultProblem?

    /** Sends the clear request; only [clearFaults] can call it, because nothing else can make a permit. */
    fun clear(permit: FaultClearPermit): FaultClearAnswer
}

/**
 * Clears the codes once if, in this order: [allowed]; the codes read now are complete and the [confirmed] ones;
 * [save] stored them; engine speed and vehicle speed read right before are both exactly 0; still [allowed].
 * Anything that cannot be determined refuses.
 */
fun FaultLink.clearFaults(confirmed: Set<String>, allowed: () -> Boolean, save: (FaultReadout) -> Boolean): FaultClearResult {
    if (!allowed()) return FaultClearResult.NotSent(FaultProblem.NOT_ALLOWED)
    val readout = when (val r = read()) {
        is FaultReadResult.Failed -> return FaultClearResult.NotSent(r.problem)
        is FaultReadResult.Read -> r.readout
    }
    if (confirmed.isEmpty() || readout.clearable != confirmed) return FaultClearResult.NotSent(FaultProblem.CODES_CHANGED)
    if (readout.obd?.incomplete == true) return FaultClearResult.NotSent(FaultProblem.INCOMPLETE)
    if (!save(readout)) return FaultClearResult.NotSent(FaultProblem.NOT_SAVED)
    motionProblem()?.let { return FaultClearResult.NotSent(it) }
    if (!allowed()) return FaultClearResult.NotSent(FaultProblem.NOT_ALLOWED)
    return when (clear(FaultClearPermit())) {
        FaultClearAnswer.ACCEPTED -> FaultClearResult.Accepted
        FaultClearAnswer.UNKNOWN -> FaultClearResult.Unknown
        FaultClearAnswer.REFUSED -> FaultClearResult.NotSent(FaultProblem.ECU_REFUSED)
        FaultClearAnswer.NOT_SENT -> FaultClearResult.NotSent(FaultProblem.LINK_REFUSED)
    }
}
