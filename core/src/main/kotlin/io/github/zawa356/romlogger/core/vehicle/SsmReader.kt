package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.MissingValue
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmError
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmErrorKind
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmExchanger
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmRequests
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmResponses
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmTimeouts

/**
 * Where one parameter lives in ECU memory. [addresses] are read in order and the
 * resulting bytes (big-endian as stored) are passed to [decode]; [decode] returns null
 * when the raw bytes cannot be converted (the value is then reported missing).
 */
class SsmParameterAddress(
    val parameterId: String,
    val addresses: List<Int>,
    val byteLength: Int,
    val decode: (ByteArray) -> Double?,
) {
    init {
        require(parameterId.isNotEmpty()) { "parameterId empty" }
        require(byteLength in 1..8) { "byteLength out of range" }
        require(addresses.size == byteLength) { "addresses.size must equal byteLength" }
        require(addresses.all { it in 0..SsmProtocol.MAX_ADDRESS }) { "address out of 24-bit range" }
    }

    override fun toString(): String = "SsmParameterAddress($parameterId, bytes=$byteLength)"

    companion object {
        /** [byteLength] consecutive addresses starting at [start]. */
        fun contiguous(parameterId: String, start: Int, byteLength: Int, decode: (ByteArray) -> Double?) =
            SsmParameterAddress(parameterId, List(byteLength) { start + it }, byteLength, decode)
    }
}

/** Missing-value reasons emitted by [SsmReader] / [SsmEcuSource]. */
object SsmMissingReasons {
    const val NO_RESPONSE = "ecu_no_response"
    const val BAD_RESPONSE = "ecu_bad_response"
    const val DECODE_FAILED = "decode_failed"
    const val NOT_DEFINED = "not_in_ecu_definition"
}

/** One polling cycle: values that were read and the parameters that were not. */
data class SsmPollResult(
    val capturedAtMs: Long,
    val values: List<ParamValue>,
    val missing: List<MissingValue>,
    val errors: List<SsmError>,
) {
    val allFailed: Boolean get() = values.isEmpty() && missing.isNotEmpty()

    /** Provenance is explicit: the reader cannot know whether its transport is real. */
    fun toRawObservation(provenance: Provenance): RawObservation =
        RawObservation(ChannelKind.ECU, provenance, capturedAtMs, values, missing)
}

/** Validated, request-split polling plan. Create via [SsmReader.plan]. */
class SsmPollPlan internal constructor(
    val parameters: List<SsmParameterAddress>,
    internal val chunks: List<List<SsmParameterAddress>>,
) {
    val requestCount: Int get() = chunks.size
}

/**
 * Read-only SSM2 reader: ECU init and polling of a fixed parameter list over a
 * [VehicleTransport]. Not thread-safe; use from one polling thread.
 *
 * Bandwidth guard: at most [maxParameters] parameters per plan (K-Line cycle time grows
 * with every address; too many caused complete data loss in the PC logger, default 20).
 */
class SsmReader(
    transport: VehicleTransport,
    private val clock: Clock,
    timeouts: SsmTimeouts = SsmTimeouts(),
    val maxParameters: Int = DEFAULT_MAX_PARAMETERS,
    private val maxAddressesPerRequest: Int = SsmProtocol.MAX_ADDRESSES_PER_REQUEST,
) {
    init {
        require(maxParameters in 1..MAX_PARAMETERS_HARD_LIMIT) { "maxParameters out of range" }
        require(maxAddressesPerRequest in 1..SsmProtocol.MAX_ADDRESSES_PER_REQUEST) { "maxAddressesPerRequest out of range" }
    }

    private val exchanger = SsmExchanger(transport, clock, timeouts)

    var lastInit: SsmInitResponse? = null
        private set

    fun init(): SsmOutcome<SsmInitResponse> {
        return when (val r = exchanger.exchange(SsmRequests.init())) {
            is SsmOutcome.Failed -> r
            is SsmOutcome.Ok -> SsmResponses.parseInit(r.value).also { if (it is SsmOutcome.Ok) lastInit = it.value }
        }
    }

    /** Validates the guard and splits into requests without splitting a parameter. */
    fun plan(parameters: List<SsmParameterAddress>): SsmPollPlan {
        require(parameters.isNotEmpty()) { "no parameters" }
        require(parameters.size <= maxParameters) { "too many parameters: ${parameters.size} > $maxParameters" }
        require(parameters.map { it.parameterId }.toSet().size == parameters.size) { "duplicate parameterId" }
        val chunks = mutableListOf<List<SsmParameterAddress>>()
        var current = mutableListOf<SsmParameterAddress>()
        var addrCount = 0
        for (p in parameters) {
            require(p.byteLength <= maxAddressesPerRequest) { "parameter wider than one request" }
            if (addrCount + p.byteLength > maxAddressesPerRequest) {
                chunks += current
                current = mutableListOf()
                addrCount = 0
            }
            current += p
            addrCount += p.byteLength
        }
        if (current.isNotEmpty()) chunks += current
        return SsmPollPlan(parameters.toList(), chunks)
    }

    fun poll(plan: SsmPollPlan): SsmPollResult {
        val capturedAt = clock.nowMs()
        val values = mutableListOf<ParamValue>()
        val missing = mutableListOf<MissingValue>()
        val errors = mutableListOf<SsmError>()
        for (chunk in plan.chunks) {
            val addresses = chunk.flatMap { it.addresses }
            val bytes: ByteArray? = when (val ex = exchanger.exchange(SsmRequests.readAddresses(addresses), 1 + addresses.size)) {
                is SsmOutcome.Failed -> { errors += ex.error; null }
                is SsmOutcome.Ok -> when (val parsed = SsmResponses.parseRead(ex.value, addresses.size)) {
                    is SsmOutcome.Failed -> { errors += parsed.error; null }
                    is SsmOutcome.Ok -> parsed.value
                }
            }
            if (bytes == null) {
                val reason = if (errors.last().kind == SsmErrorKind.TIMEOUT ||
                    errors.last().kind == SsmErrorKind.TRANSPORT
                ) SsmMissingReasons.NO_RESPONSE else SsmMissingReasons.BAD_RESPONSE
                chunk.forEach { missing += MissingValue(it.parameterId, reason) }
                continue
            }
            var pos = 0
            for (p in chunk) {
                val raw = bytes.copyOfRange(pos, pos + p.byteLength)
                pos += p.byteLength
                val v = try { p.decode(raw) } catch (e: RuntimeException) { null }
                if (v != null && v.isFinite()) values += ParamValue(p.parameterId, v)
                else missing += MissingValue(p.parameterId, SsmMissingReasons.DECODE_FAILED)
            }
        }
        return SsmPollResult(capturedAt, values, missing, errors)
    }

    companion object {
        const val DEFAULT_MAX_PARAMETERS = 20
        const val MAX_PARAMETERS_HARD_LIMIT = 64
    }
}
