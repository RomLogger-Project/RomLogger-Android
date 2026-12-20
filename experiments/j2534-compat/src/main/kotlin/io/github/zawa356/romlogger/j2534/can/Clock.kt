package io.github.zawa356.romlogger.j2534.can

/**
 * Monotonic microsecond clock. Injected everywhere timing matters so that ISO-TP timers
 * (N_Bs, N_Cr, STmin) can be tested deterministically with [FakeClock].
 */
fun interface MonotonicClock {
    fun nowMicros(): Long

    companion object {
        /** Wall-independent system clock (System.nanoTime based). */
        @JvmField
        val SYSTEM: MonotonicClock = MonotonicClock { System.nanoTime() / 1_000L }
    }
}

/** Manually advanced clock for tests. Thread-safe. */
class FakeClock(startMicros: Long = 0L) : MonotonicClock {
    @Volatile
    private var now: Long = startMicros

    override fun nowMicros(): Long = now

    @Synchronized
    fun advanceMicros(delta: Long) {
        require(delta >= 0) { "time only moves forward" }
        now += delta
    }

    fun advanceMillis(delta: Long) = advanceMicros(delta * 1_000L)
}
