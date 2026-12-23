package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol

/** Which consecutive addresses are worth a block read (0xA0) of their own. */
internal object SsmBlockReads {
    /** Bytes on the wire of a request and its answer besides the addresses, plus the pause between two requests (8 ms). */
    private const val LIST_BYTES = 13 + 4
    private const val BLOCK_BYTES = 17 + 4

    private fun cost(blocks: List<List<SsmParameterAddress>>, single: List<SsmParameterAddress>): Int =
        blocks.sumOf { b -> BLOCK_BYTES + b.sumOf { it.byteLength } } +
            if (single.isEmpty()) 0 else LIST_BYTES + 4 * single.sumOf { it.byteLength }

    /** Blocks and the items that stay in an address list, whichever takes the least time. */
    fun split(items: List<SsmParameterAddress>): Pair<List<List<SsmParameterAddress>>, List<SsmParameterAddress>> {
        val runs = ArrayList<MutableList<SsmParameterAddress>>()
        for (p in items.filter { p -> p.addresses.zipWithNext().all { (a, b) -> b == a + 1 } }.sortedBy { it.addresses.first() }) {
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

/** What the fast ways of reading did on this ECU; kept across reconnects of one source. */
class FastReadHealth {
    private var continuousFailures = 0
    private var goodInARow = 0
    private var blockFailures = 0

    val continuousAllowed: Boolean get() = continuousFailures < MAX_FAILURES
    val blocksAllowed: Boolean get() = blockFailures < MAX_FAILURES

    fun onContinuous(ok: Boolean) {
        if (!ok) { continuousFailures++; goodInARow = 0 }
        else if (++goodInARow >= FORGET_AFTER && continuousAllowed) continuousFailures = 0
    }

    fun onBlocks(ok: Boolean) { blockFailures = if (ok) 0 else blockFailures + 1 }

    private companion object {
        const val MAX_FAILURES = 3
        const val FORGET_AFTER = 1_000
    }
}

/**
 * One reading cycle after another without a fixed rate. Plain: one request, one answer, slow items in
 * turns ([SsmReadSchedule]). With [health] (the fast ways are switched on): the ECU sends all items
 * continuously; there an address costs only 2 ms, less than stopping the ECU to read the slow ones
 * apart. Consecutive addresses are read as blocks where that is quicker. Either way is given up after
 * repeated failures.
 */
class SsmCycleReader(
    private val reader: SsmReader,
    private val parameters: List<SsmParameterAddress>,
    slowIds: Set<String>,
    private val health: FastReadHealth? = null,
) {
    /** Everything once, so that no gauge waits for its turn, then the turns. */
    private val turns = SsmReadSchedule(parameters, slowIds).turns
    private val fitsOneRequest = parameters.sumOf { it.byteLength } <= SsmProtocol.MAX_ADDRESSES_PER_REQUEST
    private var plannedBlocks: Boolean? = null
    private var all: SsmPollPlan? = null
    private var plans: List<SsmPollPlan> = emptyList()
    private var cycle = 0L

    /** The latest cycle was a continuous answer. */
    var continuous = false
        private set

    fun next(): SsmPollResult {
        continuous = health != null && fitsOneRequest && health.continuousAllowed
        if (continuous) {
            val r = if (reader.continuousRead) reader.nextContinuous() else reader.startContinuous(parameters)
            health!!.onContinuous(r.errors.isEmpty())
            if (r.errors.isNotEmpty()) reader.stopContinuous()
            return r
        }
        val blocks = health?.blocksAllowed == true
        if (blocks != plannedBlocks) {
            plannedBlocks = blocks
            all = reader.plan(parameters, blocks)
            plans = turns.map { reader.plan(it, blocks) }
        }
        val plan = if (cycle == 0L) all!! else plans[((cycle - 1) % plans.size).toInt()]
        cycle++
        val r = reader.poll(plan)
        if (plan.chunks.any { it.block }) health?.onBlocks(r.errors.isEmpty())
        return r
    }
}
