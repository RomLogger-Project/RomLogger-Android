package io.github.zawa356.romlogger.core.vehicle

/**
 * What to request in which cycle when the K-Line is read as fast as it allows. Every address costs
 * about 8.3 ms per cycle, so values that change slowly take turns: each cycle carries the fast
 * parameters plus at most one slow one, and a slow one comes back after [SLOW_TURN] cycles or more.
 * The very first cycle reads everything, so that no gauge waits for its turn.
 */
class SsmReadSchedule(parameters: List<SsmParameterAddress>, slowIds: Set<String>) {
    /** All parameters, in the requested order. */
    val first: List<SsmParameterAddress> = parameters

    /** Repeated after [first]. One entry when there is nothing to take turns with. */
    val turns: List<List<SsmParameterAddress>> = run {
        val slow = parameters.filter { it.parameterId in slowIds }
        if (slow.isEmpty() || slow.size == parameters.size) listOf(parameters)
        else List(maxOf(slow.size, SLOW_TURN)) { i ->
            val now = slow.getOrNull(i)
            parameters.filter { it.parameterId !in slowIds || it === now }
        }
    }

    companion object {
        const val SLOW_TURN = 4
    }
}

/**
 * Pause between cycles when reading as fast as possible: none while the ECU answers, growing while
 * answers are missing, and shrinking again step by step once reading is stable.
 */
class AdaptivePause {
    var ms: Long = 0
        private set
    private var good = 0

    fun onCycle(failed: Boolean) {
        if (failed) {
            good = 0
            ms = (ms * 2).coerceIn(MIN_MS, MAX_MS)
        } else if (ms > 0 && ++good >= STABLE_CYCLES) {
            good = 0
            ms = if (ms <= MIN_MS) 0 else ms / 2
        }
    }

    companion object {
        const val MIN_MS = 50L
        const val MAX_MS = 800L
        const val STABLE_CYCLES = 20
    }
}
