package io.github.zawa356.romlogger.core.vehicle.daily

import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** An open link that holds the one-link permit of its [DailyVehicleAccess] until it is closed. */
class DailyLink<T : AutoCloseable> internal constructor(val link: T, private val release: () -> Unit) : AutoCloseable {
    override fun close() {
        try { link.close() } finally { release() }
    }
}

/**
 * rc.7: opens the vehicle links that are not OpenPort/SSM (OBD-II over ELM327 or CAN) under the same
 * rules as [DailyVehicleTransportFactory]: only with the run's authorization, the first open once, then
 * reconnects from the run's budget, and never beside another adapter link. One instance per run.
 *
 * [VehicleSafetyRefusedException] = final (revoked, budget spent, hand-over timeout, refused by the
 * link itself); every other failure is an [IOException] and may be tried again.
 */
class DailyLinkOpener(
    private val authorization: DailyRunAuthorization,
    private val handoverMs: Long = DailyVehicleLimits.LINK_HANDOVER_MS,
    /** False = the adapter is unplugged: an automatic run waits without spending its budget. */
    private val adapterPresent: () -> Boolean = { true },
) {
    private val generation = authorization.newGeneration()
    private val opened = AtomicBoolean(false)

    /** Wait before the next [open]. */
    fun nextReconnectDelayMs(): Long = when {
        !authorization.automatic -> authorization.nextReconnectDelayMs().coerceAtMost(DailyVehicleLimits.RECONNECT_BACKOFF_MS.last())
        adapterPresent() -> authorization.nextReconnectDelayMs()
        else -> DailyVehicleLimits.ADAPTER_ABSENT_POLL_MS
    }

    fun <T : AutoCloseable> open(openLink: () -> T): DailyLink<T> {
        if (opened.get() && authorization.automatic && !authorization.isStopping && !adapterPresent()) throw IOException("adapter not attached")
        val refusal = if (opened.compareAndSet(false, true)) authorization.claimInitial(generation) else authorization.claimReconnect(generation)
        refusal?.let { throw VehicleSafetyRefusedException(it) }
        val gotLink = try {
            authorization.link.tryAcquire(handoverMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (!gotLink) throw VehicleSafetyRefusedException("previous adapter link did not close in time")
        val released = AtomicBoolean(false)
        val release = {
            if (released.compareAndSet(false, true)) {
                authorization.linkClosed()
                authorization.link.release()
            }
        }
        // The wait may have taken long: a stop during it opens nothing.
        if (authorization.isStopping) { release(); throw VehicleSafetyRefusedException("vehicle authorization revoked") }
        val link = try { openLink() } catch (e: Throwable) { release(); throw e }
        if (authorization.isStopping) {
            try { link.close() } finally { release() }
            throw VehicleSafetyRefusedException("vehicle authorization revoked")
        }
        authorization.linkOpened()
        return DailyLink(link, release)
    }
}
