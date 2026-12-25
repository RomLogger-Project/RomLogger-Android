package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.vehicle.SsmReadSchedule

/**
 * Which items to ask for in which [ObdSession.read], by the rule of [SsmReadSchedule]: the first
 * call asks for everything, later ones for the fast items plus at most one slow one (temperatures,
 * voltage, barometric pressure, fuel level …), which returns after [SsmReadSchedule.SLOW_TURN]
 * calls or more. An item that has no turn does not appear in that observation at all.
 *
 * For recordings as fast as possible. With a fixed rate read everything each time, as SsmEcuSource
 * does. Start a new one with every session.
 */
class ObdReadSchedule(catalog: ObdCatalog, parameterIds: List<String>) {
    private val all = parameterIds.distinct()
    private val turns: List<List<String>> = run {
        val slowIds = (catalog as? DefinedObdCatalog)?.slow.orEmpty()
        val slow = all.filter { it in slowIds }
        // Items that cost no request do not count as fast ones.
        val readable = catalog.items.filter { it.readable }.map { it.parameterId }.toSet()
        if (slow.isEmpty() || slow.containsAll(all.filter { it in readable })) listOf(all)
        else List(maxOf(slow.size, SsmReadSchedule.SLOW_TURN)) { i -> all.filter { it !in slowIds || it == slow.getOrNull(i) } }
    }
    private var calls = 0L

    fun next(): List<String> {
        val n = calls++
        return if (n == 0L) all else turns[((n - 1) % turns.size).toInt()]
    }
}
