package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.MissingValue
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearAnswer
import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmError
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmErrorKind
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmExchanger
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmFrame
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmModule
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
    /** The control unit that has these addresses. */
    val module: SsmModule,
    /** Index of the lowest mantissa byte of a four-byte float; null for everything that is not one. */
    val lowByte: Int? = null,
) {
    constructor(parameterId: String, addresses: List<Int>, byteLength: Int, decode: (ByteArray) -> Double?) :
        this(parameterId, addresses, byteLength, decode, SsmModule.ENGINE)

    init {
        require(parameterId.isNotEmpty()) { "parameterId empty" }
        require(byteLength in 1..8) { "byteLength out of range" }
        require(addresses.size == byteLength) { "addresses.size must equal byteLength" }
        require(addresses.all { it in 0..SsmProtocol.MAX_ADDRESS }) { "address out of 24-bit range" }
        require(lowByte == null || byteLength == 4 && lowByte in 0..3) { "lowByte of something that is no float" }
    }

    /**
     * A float read without its lowest byte, which counts as 0: at most 0.0031 % off, one address less.
     * Null for other items, where every byte matters.
     */
    fun withoutLowByte(): SsmParameterAddress? = lowByte?.let { low ->
        SsmParameterAddress(parameterId, addresses.filterIndexed { i, _ -> i != low }, 3, { b ->
            decode(ByteArray(4) { i -> if (i == low) 0 else b[if (i < low) i else i - 1] })
        }, module)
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
    /** The transmission control unit does not answer (a car without one, or it stopped); the engine ECU is read on. */
    const val TCU_NO_RESPONSE = "tcu_no_response"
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

/** Items of one request; [block]: their addresses are consecutive and read with one 0xA0 request. */
internal class SsmChunk(val items: List<SsmParameterAddress>, val block: Boolean = false) {
    val module: SsmModule get() = items.first().module
    val addresses: Int get() = items.sumOf { it.byteLength }
}

/** Validated, request-split polling plan. Create via [SsmReader.plan]. */
class SsmPollPlan internal constructor(
    val parameters: List<SsmParameterAddress>,
    internal val chunks: List<SsmChunk>,
) {
    val requestCount: Int get() = chunks.size
}

/**
 * Read-only SSM2 reader: ECU init and polling of a fixed parameter list over a
 * [VehicleTransport]. Not thread-safe; use from one polling thread.
 *
 * At most [maxParameters] parameters per plan. K-Line cycle time grows with every address, and the
 * response deadline with it, so many items are slow but not lost; the first limit of 20 came from the PC logger.
 */
class SsmReader(
    transport: VehicleTransport,
    private val clock: Clock,
    timeouts: SsmTimeouts = SsmTimeouts(),
    val maxParameters: Int = DEFAULT_MAX_PARAMETERS,
    private val maxAddressesPerRequest: Int = SsmProtocol.ADDRESSES_PER_REQUEST,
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

    /** Asks the transmission control unit who it is. Most cars have none that answers here: a failure is no fault of the link. */
    fun initTransmission(): SsmOutcome<SsmInitResponse> =
        when (val r = exchanger.exchange(SsmRequests.init(SsmModule.TRANSMISSION))) {
            is SsmOutcome.Failed -> r
            is SsmOutcome.Ok -> SsmResponses.parseInit(r.value)
        }

    /**
     * Validates the guard and splits into requests without splitting a parameter. With [blockReads],
     * consecutive addresses are read as a block where that takes less time ([SsmBlockReads]). Items of
     * the transmission control unit get requests of their own, after those of the engine ECU.
     */
    fun plan(parameters: List<SsmParameterAddress>, blockReads: Boolean = false, addressesPerRequest: Int = maxAddressesPerRequest): SsmPollPlan {
        require(parameters.isNotEmpty()) { "no parameters" }
        require(parameters.size <= maxParameters) { "too many parameters: ${parameters.size} > $maxParameters" }
        require(parameters.map { it.parameterId }.toSet().size == parameters.size) { "duplicate parameterId" }
        val (engine, transmission) = parameters.partition { it.module == SsmModule.ENGINE }
        val (blocks, single) = if (blockReads) SsmBlockReads.split(engine) else emptyList<List<SsmParameterAddress>>() to engine
        val chunks = blocks.mapTo(mutableListOf()) { SsmChunk(it, block = true) }
        var current = mutableListOf<SsmParameterAddress>()
        var addrCount = 0
        for (p in single + transmission) {
            require(p.byteLength <= addressesPerRequest) { "parameter wider than one request" }
            if (current.isNotEmpty() && (addrCount + p.byteLength > addressesPerRequest || p.module != current[0].module)) {
                chunks += SsmChunk(current)
                current = mutableListOf()
                addrCount = 0
            }
            current += p
            addrCount += p.byteLength
        }
        if (current.isNotEmpty()) chunks += SsmChunk(current)
        return SsmPollPlan(parameters.toList(), chunks)
    }

    fun poll(plan: SsmPollPlan): SsmPollResult {
        val capturedAt = clock.nowMs()
        val values = mutableListOf<ParamValue>()
        val missing = mutableListOf<MissingValue>()
        val errors = mutableListOf<SsmError>()
        stopContinuous()?.let { e -> return result(capturedAt, plan.parameters, SsmOutcome.Failed(e)) }
        for (chunk in plan.chunks) {
            val addresses = chunk.items.flatMap { it.addresses }
            val request = if (chunk.block) SsmRequests.readBlock(addresses.first(), addresses.size) else SsmRequests.readAddresses(addresses, module = chunk.module)
            val code = if (chunk.block) SsmProtocol.RESP_READ_BLOCK else SsmProtocol.RESP_READ_ADDRESSES
            val r = result(capturedAt, chunk.items, bytesOf(exchanger.exchange(request, 1 + addresses.size), addresses.size, code))
            values += r.values
            missing += r.missing
            errors += r.errors
        }
        return SsmPollResult(capturedAt, values, missing, errors)
    }

    /** The bytes at [addresses], read in requests as large as those of the measurement. All or nothing: the first failure ends it. */
    fun readBytes(addresses: List<Int>): SsmOutcome<ByteArray> {
        stopContinuous()?.let { return SsmOutcome.Failed(it) }
        var bytes = ByteArray(0)
        for (part in addresses.chunked(maxAddressesPerRequest)) {
            when (val r = bytesOf(exchanger.exchange(SsmRequests.readAddresses(part), 1 + part.size), part.size)) {
                is SsmOutcome.Failed -> return r
                is SsmOutcome.Ok -> bytes += r.value
            }
        }
        return SsmOutcome.Ok(bytes)
    }

    /** See [SsmExchanger.clearFaultMemory]. */
    internal fun clearFaultMemory(permit: FaultClearPermit): FaultClearAnswer {
        stopContinuous()?.let { return FaultClearAnswer.NOT_SENT }
        return exchanger.clearFaultMemory(permit)
    }

    private var continuous: List<SsmParameterAddress> = emptyList()

    /** The ECU was asked for continuous answers and has not been stopped. */
    val continuousRead: Boolean get() = exchanger.continuousLength != null

    /** Asks the ECU to send [parameters] (one request) again and again, and returns the first answer. */
    fun startContinuous(parameters: List<SsmParameterAddress>): SsmPollResult {
        stopContinuous()?.let { return result(clock.nowMs(), parameters, SsmOutcome.Failed(it)) }
        val addresses = parameters.flatMap { it.addresses }
        continuous = parameters
        val r = exchanger.exchange(SsmRequests.readAddresses(addresses, continuous = true), 1 + addresses.size)
        return result(clock.nowMs(), parameters, bytesOf(r, addresses.size))
    }

    /** The next continuous answer. */
    fun nextContinuous(): SsmPollResult {
        val r = exchanger.next()
        return result(clock.nowMs(), continuous, bytesOf(r, continuous.sumOf { it.byteLength }))
    }

    /** Ends continuous answers with a short single read. Null when the ECU is quiet, otherwise why it may still be sending. */
    fun stopContinuous(): SsmError? =
        if (!continuousRead) null else exchanger.stopContinuous(SsmRequests.readAddresses(continuous.first().addresses.take(1)))

    private fun bytesOf(r: SsmOutcome<SsmFrame>, count: Int, code: Int = SsmProtocol.RESP_READ_ADDRESSES): SsmOutcome<ByteArray> = when (r) {
        is SsmOutcome.Failed -> r
        is SsmOutcome.Ok -> SsmResponses.parseRead(r.value, count, code)
    }

    private fun result(capturedAtMs: Long, items: List<SsmParameterAddress>, read: SsmOutcome<ByteArray>): SsmPollResult {
        val bytes = when (read) {
            is SsmOutcome.Failed -> {
                val reason = if (read.error.kind == SsmErrorKind.TIMEOUT || read.error.kind == SsmErrorKind.TRANSPORT)
                    SsmMissingReasons.NO_RESPONSE else SsmMissingReasons.BAD_RESPONSE
                return SsmPollResult(capturedAtMs, emptyList(), items.map { MissingValue(it.parameterId, reason) }, listOf(read.error))
            }
            is SsmOutcome.Ok -> read.value
        }
        val values = mutableListOf<ParamValue>()
        val missing = mutableListOf<MissingValue>()
        var pos = 0
        for (p in items) {
            val raw = bytes.copyOfRange(pos, pos + p.byteLength)
            pos += p.byteLength
            val v = try { p.decode(raw) } catch (e: RuntimeException) { null }
            if (v != null && v.isFinite()) values += ParamValue(p.parameterId, v)
            else missing += MissingValue(p.parameterId, SsmMissingReasons.DECODE_FAILED)
        }
        return SsmPollResult(capturedAtMs, values, missing, emptyList())
    }

    companion object {
        const val DEFAULT_MAX_PARAMETERS = 64
        const val MAX_PARAMETERS_HARD_LIMIT = 64
    }
}
