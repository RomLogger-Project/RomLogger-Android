package io.github.zawa356.romlogger.core.acquisition

/** [atElapsedMs]/[sleptMs]: elapsedRealtime and total deep sleep when the user stopped; [boot]: the boot they belong to. */
data class StoredUserStop(val atElapsedMs: Long, val sleptMs: Long, val boot: Int?)

/**
 * The user stopped the recording: nothing starts it again by itself until a new drive, and a start asked
 * for before the stop is refused (recording start v1 §2.5). Stored, because the process may be ended while
 * nothing is recorded. All times are of the monotonic clock, which starts again with every boot.
 */
class UserStop(
    stored: StoredUserStop?,
    private val save: (StoredUserStop?) -> Unit,
    private val elapsed: () -> Long,
    private val slept: () -> Long,
    private val boot: () -> Int?,
) {
    /** The stop holds: no automatic start, no remote change. */
    @Volatile var active: Boolean = false
        private set

    /** When the user last stopped; 0 = before this boot; null = not since a recording was started again. */
    @Volatile var atElapsedMs: Long? = null
        private set

    /** Total deep sleep at the stop (this boot only). */
    @Volatile var sleptMs: Long? = null
        private set

    init {
        if (stored != null) {
            val now = boot()
            when {
                now == null || stored.boot == null -> { active = true; atElapsedMs = elapsed(); sleptMs = slept() }
                now == stored.boot -> { active = true; atElapsedMs = stored.atElapsedMs; sleptMs = stored.sleptMs }
                else -> atElapsedMs = 0
            }
        }
    }

    @Synchronized fun stop() {
        val s = StoredUserStop(elapsed(), slept(), boot())
        atElapsedMs = s.atElapsedMs
        sleptMs = s.sleptMs
        active = true
        save(s)
    }

    @Synchronized fun clear() {
        if (!active && atElapsedMs == null) return
        active = false
        atElapsedMs = null
        sleptMs = null
        save(null)
    }
}
