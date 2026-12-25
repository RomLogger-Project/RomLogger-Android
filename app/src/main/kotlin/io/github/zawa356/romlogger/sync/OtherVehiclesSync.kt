package io.github.zawa356.romlogger.sync

import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncRunner
import io.github.zawa356.romlogger.core.util.Clock

/**
 * Sends what was recorded with the vehicles that are not in use now. Telemetry only: status, remote changes
 * and definitions concern the vehicle in use. Runs inside the cycle of the vehicle in use, never beside it.
 */
class OtherVehiclesSync(
    /** The vehicle in use and all vehicles. */
    private val vehicles: () -> Pair<String, List<String>>,
    private val clock: Clock,
    /** The sender of one vehicle, bound to that vehicle's registration. */
    private val newRunner: (String) -> SyncRunner,
) {
    private val runners = HashMap<String, SyncRunner>()
    /** Nothing is added for a vehicle that is not in use, so one that is done is asked rarely. */
    private val doneAtMs = HashMap<String, Long>()
    private var lastActive: String? = null

    /** At most one batch. */
    fun runOnce(): SyncCycleResult {
        val (active, all) = vehicles()
        if (active != lastActive) { lastActive = active; doneAtMs.clear() }
        runners.keys.retainAll(all.toSet())
        var waiting = false
        for (id in all) {
            if (id == active || doneAtMs[id]?.let { clock.nowMs() - it in 0 until RECHECK_MS } == true) continue
            when (runners.getOrPut(id) { newRunner(id) }.runOnce()) {
                SyncCycleResult.PROGRESS -> return SyncCycleResult.PROGRESS
                SyncCycleResult.BACKING_OFF -> waiting = true
                SyncCycleResult.NOTHING_TO_DO, SyncCycleResult.BLOCKED -> doneAtMs[id] = clock.nowMs()
            }
        }
        return if (waiting) SyncCycleResult.BACKING_OFF else SyncCycleResult.NOTHING_TO_DO
    }

    companion object {
        const val RECHECK_MS = 60_000L
    }
}
