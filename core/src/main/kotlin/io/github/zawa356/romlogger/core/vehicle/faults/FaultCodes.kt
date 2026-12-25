package io.github.zawa356.romlogger.core.vehicle.faults

import io.github.zawa356.romlogger.core.definitions.DefinedFaultCode
import io.github.zawa356.romlogger.core.definitions.LoggerDefinition
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinder
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmError
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmErrorKind
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import kotlinx.serialization.Serializable

/**
 * One complete reading. Codes are the names of the definition ("P0335 CRANKSHAFT ..."), sorted.
 * [unreadable]: how many defined codes could not be judged because this ECU does not have their address.
 *
 * Over OBD-II ([obd] is set) the codes have no names, [stored] are the confirmed ones and [current] stays empty:
 * the standard does not say which of them is present right now.
 */
@Serializable
data class FaultReadout(val current: List<String>, val stored: List<String>, val unreadable: Int = 0, val obd: ObdFaults? = null) {
    val all: Set<String> get() = clearable + obd?.permanent.orEmpty()

    /** Without the codes only the ECU itself removes. */
    val clearable: Set<String> get() = (current + stored + obd?.pending.orEmpty()).toSet()
}

/** What OBD-II says besides the confirmed codes. Null = the vehicle did not say, never "none". */
@Serializable
data class ObdFaults(
    /** Seen once, not confirmed yet. */
    val pending: List<String>? = null,
    /** Only the ECU removes them, after its own test has passed. */
    val permanent: List<String>? = null,
    /** The warning lamp is commanded on. */
    val lamp: Boolean? = null,
    /** A control unit did not tell all of its codes. */
    val incomplete: Boolean = false,
    val freezeFrame: FreezeFrame? = null,
)

/** The values the ECU kept from the moment [code] was set. */
@Serializable
data class FreezeFrame(val code: String, val values: List<FreezeValue>)

/** [name] is Japanese and translated when shown. */
@Serializable
data class FreezeValue(val name: String, val value: Double, val unit: String)

/** Reads the trouble codes of the engine ECU with the ordinary read request (0xA8). */
class FaultCodeReader private constructor(private val codes: List<DefinedFaultCode>) {
    private val addresses = codes.flatMap { listOf(it.currentAddress.toInt(), it.storedAddress.toInt()) }.distinct()

    /** Fails also when the ECU has none of the addresses: that says nothing about trouble codes. */
    fun read(reader: SsmReader): SsmOutcome<FaultReadout> = when (val r = reader.readBytes(addresses)) {
        is SsmOutcome.Failed -> r
        is SsmOutcome.Ok -> decode(addresses.zip(r.value.map { it.toInt() and 0xFF }).toMap()).let {
            if (it.unreadable < codes.size) SsmOutcome.Ok(it)
            else SsmOutcome.Failed(SsmError(SsmErrorKind.UNEXPECTED_RESPONSE, "this ECU has none of the trouble code addresses"))
        }
    }

    private fun decode(bytes: Map<Int, Int>): FaultReadout {
        // An address the ECU does not have answers FF: never eight codes at once.
        fun set(c: DefinedFaultCode, address: Long): Boolean? = bytes.getValue(address.toInt()).let { if (it == ABSENT) null else it shr c.bit and 1 == 1 }
        fun names(address: (DefinedFaultCode) -> Long) = codes.filter { set(it, address(it)) == true }.map { it.name }.distinct().sorted()
        val unreadable = codes.count { set(it, it.currentAddress) == null || set(it, it.storedAddress) == null }
        return FaultReadout(names { it.currentAddress }, names { it.storedAddress }, unreadable)
    }

    companion object {
        private const val ABSENT = 0xFF

        /** Null when [definition] has no trouble codes for the ECU. */
        fun of(definition: LoggerDefinition): FaultCodeReader? = definition.faultCodes
            .filter { it.protocolId == SsmDefinitionBinder.PROTOCOL_SSM && maxOf(it.currentAddress, it.storedAddress) <= SsmProtocol.MAX_ADDRESS }
            .takeIf { it.isNotEmpty() }?.let { FaultCodeReader(it) }
    }
}

/** Why nothing was read or sent. */
enum class FaultProblem {
    ECU_NO_ANSWER,
    /** The permission of the owner is off. */
    NOT_ALLOWED,
    /** The codes are not those the owner saw and confirmed. */
    CODES_CHANGED,
    /** Engine speed or vehicle speed could not be read just before. */
    MOTION_UNKNOWN,
    /** Engine running or vehicle moving. */
    NOT_AT_REST,
    /** The codes could not be saved first. */
    NOT_SAVED,
    /** Refused right before sending (e.g. adapter unplugged). */
    LINK_REFUSED,
    /** The ECU answered that it does not clear now; nothing was erased. */
    ECU_REFUSED,
    /** Some codes could not be read, so the owner cannot know what would be erased. */
    INCOMPLETE,
    /** Clearing is not implemented for this vehicle or adapter. */
    NOT_SUPPORTED,
}

sealed interface FaultReadResult {
    data class Read(val readout: FaultReadout) : FaultReadResult
    data class Failed(val problem: FaultProblem, val error: SsmError? = null) : FaultReadResult
}

sealed interface FaultClearResult {
    /** The ECU confirmed the request. Whether the codes are gone shows only after ignition off and on. */
    data object Accepted : FaultClearResult
    /** Sent without a confirmation. Never sent again automatically. */
    data object Unknown : FaultClearResult
    data class NotSent(val problem: FaultProblem) : FaultClearResult
}
