package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.util.Clock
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
 * turns ([SsmReadSchedule]). With [health] (the fast ways are switched on): the ECU sends the fast items
 * continuously, interrupted every [SLOW_EVERY_MS] for one read of the slow ones, and consecutive
 * addresses are read as blocks where that is quicker. Either way is given up after repeated failures.
 */
class SsmCycleReader(
    private val reader: SsmReader,
    private val parameters: List<SsmParameterAddress>,
    slowIds: Set<String>,
    private val clock: Clock,
    private val health: FastReadHealth? = null,
) {
    private val turns = SsmReadSchedule(parameters, slowIds).turns
    private val slow = parameters.filter { it.parameterId in slowIds }.takeIf { it.size < parameters.size }.orEmpty()
    private val fast = parameters - slow.toSet()
    private val fitsOneRequest = fast.sumOf { it.byteLength } <= SsmProtocol.MAX_ADDRESSES_PER_REQUEST
    private var plannedBlocks: Boolean? = null
    private var all: SsmPollPlan? = null
    private var turnPlans: List<SsmPollPlan> = emptyList()
    private var slowPlan: SsmPollPlan? = null
    private var turn = 0
    private var slowReadAtMs: Long? = null

    /** The latest cycle was a continuous answer. */
    var continuous = false
        private set

    fun next(): SsmPollResult {
        val blocks = health?.blocksAllowed == true
        if (blocks != plannedBlocks) {
            plannedBlocks = blocks
            all = reader.plan(parameters, blocks)
            turnPlans = turns.map { reader.plan(it, blocks) }
            slowPlan = slow.takeIf { it.isNotEmpty() }?.let { reader.plan(it, blocks) }
        }
        if (slowReadAtMs == null) {
            slowReadAtMs = clock.nowMs()
            return poll(all!!)
        }
        if (health == null || !fitsOneRequest || !health.continuousAllowed) {
            continuous = false
            return poll(turnPlans[turn++ % turnPlans.size])
        }
        continuous = true
        slowPlan?.let { if (clock.nowMs() - slowReadAtMs!! >= SLOW_EVERY_MS) { slowReadAtMs = clock.nowMs(); return poll(it) } }
        val r = if (reader.continuousRead) reader.nextContinuous() else reader.startContinuous(fast)
        health.onContinuous(r.errors.isEmpty())
        if (r.errors.isNotEmpty()) reader.stopContinuous()
        return r
    }

    private fun poll(plan: SsmPollPlan): SsmPollResult {
        val r = reader.poll(plan)
        if (plan.chunks.any { it.block }) health?.onBlocks(r.errors.isEmpty())
        return r
    }

    companion object {
        const val SLOW_EVERY_MS = 2_000L
    }
}
