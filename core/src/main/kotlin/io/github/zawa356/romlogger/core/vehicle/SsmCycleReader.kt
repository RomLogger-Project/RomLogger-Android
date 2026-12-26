package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.model.MissingValue
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmModule
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol

/** Which consecutive addresses are worth a block read (0xA0) of their own. */
internal object SsmBlockReads {
    /**
     * Below are the numbers of the standard logger items (0x000008 ...), which the ECU only looks up for 0xA8. It answers
     * a block read there without an error, but with FF in every byte (owner's car, 2026-12-24). Items of one ROM version
     * have real memory addresses (0x02.... and 0xFF....), where a block read gave the right value.
     */
    private const val MEMORY_START = 0x10000

    /** Bytes on the wire of a request and its answer besides the addresses, plus the pause between two requests (8 ms). */
    private const val LIST_BYTES = 13 + 4
    private const val BLOCK_BYTES = 17 + 4

    private fun cost(blocks: List<List<SsmParameterAddress>>, single: List<SsmParameterAddress>): Int =
        blocks.sumOf { b -> BLOCK_BYTES + b.sumOf { it.byteLength } } +
            if (single.isEmpty()) 0 else LIST_BYTES + 4 * single.sumOf { it.byteLength }

    /** Blocks and the items that stay in an address list, whichever takes the least time. */
    fun split(items: List<SsmParameterAddress>): Pair<List<List<SsmParameterAddress>>, List<SsmParameterAddress>> {
        val runs = ArrayList<MutableList<SsmParameterAddress>>()
        for (p in items.filter { p -> p.addresses.first() >= MEMORY_START && p.addresses.zipWithNext().all { (a, b) -> b == a + 1 } }.sortedBy { it.addresses.first() }) {
            val run = runs.lastOrNull()
            if (run != null && run.last().addresses.last() + 1 == p.addresses.first() &&
                run.sumOf { it.byteLength } + p.byteLength <= SsmProtocol.MAX_BLOCK_LENGTH) run += p
            else runs += mutableListOf(p)
        }
        val candidates = ArrayList<List<List<SsmParameterAddress>>>()
        val bySize = runs.sortedByDescending { r -> r.sumOf { it.byteLength } }
        for (n in 0..bySize.size) candidates += bySize.take(n)
        return candidates.map { blocks -> blocks to items.filter { p -> blocks.none { p in it } } }.minBy { (b, s) -> cost(b, s) }
    }
}

/**
 * What the fast ways of reading did on this ECU; kept across reconnects of one source.
 *
 * Failures count against a fast way only once the ECU has answered something again. When it never did and the link was
 * given up (adapter unplugged, ignition off), they say nothing about the ECU: they count once if the fast way had not
 * worked on that link, so that an ECU which falls silent because of it is not asked forever, and else not at all.
 */
class FastReadHealth {
    private class Way {
        var failures = 0
        var undecided = 0
        var goodOnLink = 0
        val allowed get() = failures < MAX_FAILURES

        fun failed() { failures++; undecided++ }

        fun linkLost() {
            if (undecided > 0) failures += (if (goodOnLink >= WORKED) 0 else 1) - undecided
            undecided = 0
            goodOnLink = 0
        }
    }

    private val continuous = Way()
    private val blocks = Way()
    private var goodInARow = 0

    val continuousAllowed: Boolean get() = continuous.allowed
    val blocksAllowed: Boolean get() = blocks.allowed

    fun onContinuous(ok: Boolean) {
        if (!ok) { continuous.failed(); goodInARow = 0; return }
        continuous.goodOnLink++
        if (++goodInARow >= FORGET_AFTER && continuousAllowed) continuous.failures = 0
    }

    fun onBlocks(ok: Boolean) {
        if (!ok) { blocks.failed(); return }
        blocks.goodOnLink++
        blocks.failures = 0
    }

    /** The ECU answered: the failures before were not those of a dead link. */
    fun onAnswer() { continuous.undecided = 0; blocks.undecided = 0 }

    /** The link was given up; what comes next is a new one. */
    fun onLinkLost() { continuous.linkLost(); blocks.linkLost() }

    private companion object {
        const val MAX_FAILURES = 3
        const val FORGET_AFTER = 1_000
        /** Answers after which a fast way is known to work on a link: 5 to 10 s of continuous reading. */
        const val WORKED = 100
    }
}

/**
 * One reading cycle after another without a fixed rate. Plain: one request, one answer, slow items in
 * turns ([SsmReadSchedule]). With [health] (the fast ways are switched on): the ECU sends all items
 * continuously; there an address costs only 2 ms, less than stopping the ECU to read the slow ones
 * apart. Consecutive addresses are read as blocks where that is quicker. Either way is given up after
 * repeated failures.
 *
 * Items of the transmission control unit are read once per cycle with a request of their own, so there
 * are no continuous answers meanwhile. When it stops answering they are given up ([TCU_MAX_FAILURES])
 * and never count as a failure of the engine ECU.
 *
 * More than [SsmProtocol.ADDRESSES_PER_REQUEST] addresses never fit one request. Where it is enough, floats are read
 * without their lowest byte; otherwise everything is read singly, in several requests per cycle. An ECU that does not answer a long request is asked for fewer addresses at a time ([MIN_ADDRESSES] or more).
 */
class SsmCycleReader(
    private val reader: SsmReader,
    private val requested: List<SsmParameterAddress>,
    private val slowIds: Set<String>,
    private val health: FastReadHealth? = null,
) {
    private var parameters = requested
    private val hasEngineItems = requested.any { it.module == SsmModule.ENGINE }
    private var addressesPerRequest = SsmProtocol.ADDRESSES_PER_REQUEST
    private var longRequestFailures = 0
    private var tcuFailures = 0
    private var givenUp: List<MissingValue> = emptyList()
    /** Floats read without their lowest byte so that all items fit one continuous request ([SsmParameterAddress.withoutLowByte]). */
    val shortened: Int get() = if (continuous) onRequest.count { it.byteLength == 3 && it !in parameters } else 0
    private var onRequest: List<SsmParameterAddress> = emptyList()

    /** The items as one continuous request, with no more floats shortened than needed; null = they do not fit. */
    private fun oneContinuousRequest(): List<SsmParameterAddress>? {
        if (parameters.any { it.module != SsmModule.ENGINE }) return null
        var over = parameters.sumOf { it.byteLength } - addressesPerRequest
        if (over <= 0) return parameters
        if (over > parameters.count { it.lowByte != null }) return null
        return parameters.map { p -> if (over > 0) p.withoutLowByte()?.also { over-- } ?: p else p }
    }
    private var plannedBlocks: Boolean? = null
    private var all: SsmPollPlan? = null
    private var plans: List<SsmPollPlan> = emptyList()
    private var cycle = 0L

    /** Why these items cannot be one continuous request: null = they can. */
    val singleReadsBecause: String? get() = when {
        parameters.any { it.module == SsmModule.TRANSMISSION } -> SsmEcuSource.SINGLE_READS_TCU
        oneContinuousRequest() == null -> SsmEcuSource.SINGLE_READS + parameters.sumOf { it.byteLength }
        else -> null
    }

    /** The latest cycle was a continuous answer. */
    var continuous = false
        private set

    fun next(): SsmPollResult {
        val before = givenUp
        val r = read()
        if (!r.allFailed) health?.onAnswer()
        return if (before.isEmpty()) r else r.copy(missing = r.missing + before)
    }

    private fun read(): SsmPollResult {
        val request = if (health?.continuousAllowed == true) oneContinuousRequest() else null
        continuous = request != null
        if (request != null) {
            val r = if (reader.continuousRead) reader.nextContinuous() else { onRequest = request; reader.startContinuous(request) }
            health!!.onContinuous(r.errors.isEmpty())
            if (r.errors.isNotEmpty()) reader.stopContinuous()
            return r
        }
        val blocks = health?.blocksAllowed == true
        if (blocks != plannedBlocks) {
            plannedBlocks = blocks
            // Everything once, so that no gauge waits for its turn, then the turns.
            all = reader.plan(parameters, blocks, addressesPerRequest)
            plans = SsmReadSchedule(parameters, slowIds).turns.map { reader.plan(it, blocks, addressesPerRequest) }
        }
        val plan = if (cycle == 0L) all!! else plans[((cycle - 1) % plans.size).toInt()]
        cycle++
        val r = reader.poll(plan)
        val missing = r.missing.associate { it.parameterId to it.reason }
        fun SsmChunk.unanswered() = items.all { missing[it.parameterId] == SsmMissingReasons.NO_RESPONSE }
        fun SsmChunk.failed() = unanswered() || items.all { missing[it.parameterId] == SsmMissingReasons.BAD_RESPONSE }
        val (tcu, engine) = plan.chunks.partition { it.module == SsmModule.TRANSMISSION }
        if (engine.any { it.block }) health?.onBlocks(engine.none { it.failed() })
        splitLongRequests(plan.chunks.filter { it.addresses > MIN_ADDRESSES }, SsmChunk::unanswered)
        if (tcu.isEmpty() || !hasEngineItems) return r
        if (tcu.any { !it.failed() }) tcuFailures = 0
        else if (++tcuFailures >= TCU_MAX_FAILURES) {
            givenUp = requested.filter { it.module == SsmModule.TRANSMISSION }.map { MissingValue(it.parameterId, SsmMissingReasons.TCU_NO_RESPONSE) }
            parameters = requested.filter { it.module == SsmModule.ENGINE }
            plannedBlocks = null
        }
        // Whether reading works is decided by the engine ECU alone.
        return if (engine.none { it.failed() }) r.copy(errors = emptyList()) else r
    }

    /** Shorter requests are answered or not needed, long ones failed twice in a row: halve them. */
    private fun splitLongRequests(long: List<SsmChunk>, failed: SsmChunk.() -> Boolean) {
        if (long.isEmpty()) return
        if (long.any { !it.failed() }) { longRequestFailures = 0; return }
        if (++longRequestFailures < LONG_MAX_FAILURES) return
        longRequestFailures = 0
        addressesPerRequest = maxOf(MIN_ADDRESSES, minOf(addressesPerRequest, long.maxOf { it.addresses }) / 2)
        plannedBlocks = null
    }

    private companion object {
        const val TCU_MAX_FAILURES = 3
        const val LONG_MAX_FAILURES = 2
        /** Up to here one request was answered on the owner's car (31 items, 2026-12-22). */
        const val MIN_ADDRESSES = 32
    }
}
