package io.github.zawa356.romlogger.vehicle.obd

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.AcquisitionSource
import io.github.zawa356.romlogger.core.acquisition.ObservationSink
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.MissingValue
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.j2534.product.ObdCatalog
import io.github.zawa356.romlogger.j2534.product.ObdReadSchedule
import io.github.zawa356.romlogger.j2534.product.ObdSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** The links of one run: budget, one-link rule and the adapter are behind it. */
interface ObdLinks {
    /** Blocks. IOException = try again after [reconnectDelayMs]; VehicleSafetyRefusedException = final. */
    fun open(): ObdSession
    fun reconnectDelayMs(): Long
    /** Effective at once, on the caller's thread, so it must not block: nothing new is opened or asked, the open link may still be closed. */
    fun stopping() {}
    /** Ends a blocking open or read; nothing can be opened any more. Any thread. */
    fun abort()
}

/**
 * rc.7: ECU source over an [ObdSession] (OBD-II, optional manufacturer reads; read only). States and
 * their details have the meaning and the wording of [io.github.zawa356.romlogger.core.vehicle.SsmEcuSource],
 * so the diagnosis, the stored state events and the remote start classify both the same way.
 *
 * Requested items this path cannot read are recorded as missing in every observation, never dropped.
 * The state details are stored and sent to the Server: fixed texts and class names only.
 */
class ObdEcuSource(
    private val links: ObdLinks,
    private val catalog: ObdCatalog,
    private val scope: CoroutineScope,
    override val provenance: Provenance,
    private val clock: Clock = SystemClock,
    /** How long a stop waits for the running request before it cuts the link. */
    private val stopGraceMs: Long = 1_000,
    private val maxTargetHz: Double = 20.0,
    /** Cycles in a row without any answer before the link is reopened. */
    private val maxFailedCycles: Int = 5,
    private val onOpened: (ObdSession) -> Unit = {},
    private val onOpenFailed: (Exception) -> Unit = {},
) : AcquisitionSource {
    override val channel: ChannelKind = ChannelKind.ECU
    private val _state = MutableStateFlow(SourceState(SourceStatus.IDLE))
    override val state: StateFlow<SourceState> = _state.asStateFlow()
    private var job: Job? = null
    @Volatile private var live: ObdSession? = null

    /** The end of the link after [stop]; the authorization is revoked only after it, else the adapter cannot be told to leave the bus. */
    @Volatile var closing: Job? = null
        private set

    @Synchronized
    override fun start(request: AcquisitionRequest, sink: ObservationSink) {
        if (job?.isActive == true) return
        val requested = request.parameterIds.distinct()
        val readable = requested.filter { it in readableIds() }
        if (readable.isEmpty()) {
            _state.value = SourceState(SourceStatus.ERROR, "none of the requested parameters can be read over OBD")
            return
        }
        val unreadable = (requested - readable.toSet()).map { MissingValue(it, SsmMissingReasons.NOT_DEFINED) }
        val periodMs = if (request.targetHz == AcquisitionRequest.FASTEST) null else {
            val hz = request.targetHz.takeIf { it.isFinite() && it > 0 }?.coerceAtMost(maxTargetHz) ?: 1.0
            (1000.0 / hz).toLong().coerceAtLeast(1)
        }
        _state.value = SourceState(SourceStatus.CONNECTING)
        job = scope.launch { runLoop(readable, unreadable, periodMs, sink) }
    }

    /** Returns at once. The link is closed beside the running request; if that takes longer than [stopGraceMs] it is cut. */
    override fun stop() = end(SourceState(SourceStatus.IDLE))

    /** The owner took the permission back: the link ends as in [stop], the run keeps a final refusal. */
    fun refuse(reason: String) = end(SourceState(SourceStatus.ERROR, "vehicle link refused for safety: $reason"))

    @Synchronized
    private fun end(last: SourceState) {
        val ending = job
        if (ending != null) links.stopping()
        ending?.cancel()
        job = null
        _state.value = last
        if (ending == null || ending.isCompleted) return
        val open = live
        closing = scope.launch {
            val close = launch { runCatching { open?.close() } }
            withTimeoutOrNull(stopGraceMs) { close.join(); ending.join() } ?: links.abort()
        }
    }

    private fun readableIds(): Set<String> = catalog.items.filter { it.readable }.map { it.parameterId }.toSet()

    /** Not after a stop: the state then belongs to nobody or to the next start. */
    @Synchronized
    private fun report(of: Job, status: SourceStatus, detail: String? = null) {
        if (job === of && of.isActive) _state.value = SourceState(status, detail)
    }

    private suspend fun CoroutineScope.runLoop(readable: List<String>, unreadable: List<MissingValue>, periodMs: Long?, sink: ObservationSink) {
        val me = coroutineContext.job
        /** The latest failure that was not a refusal: a spent reconnect budget must not hide it. */
        var lastProblem: String? = null
        while (isActive) {
            report(me, SourceStatus.CONNECTING)
            val session = try {
                CloseOnce(links.open()).also { live = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isActive) return
                onOpenFailed(e)
                if (e is VehicleSafetyRefusedException) {
                    report(me, SourceStatus.ERROR, refused(e, lastProblem))
                    return
                }
                lastProblem = "vehicle interface not available: ${e.javaClass.simpleName}"
                report(me, SourceStatus.UNAVAILABLE, lastProblem)
                delay(links.reconnectDelayMs())
                continue
            }
            try {
                if (!isActive) return
                onOpened(session)
                // Unsupported PIDs, manufacturer items of another bus: nothing would ever be asked.
                val here = session.readable(readable)
                if (here.isEmpty()) {
                    report(me, SourceStatus.ERROR, NOTHING_READABLE)
                    return
                }
                val asked = readable.filter { it in here }
                val absent = unreadable + (readable - here).map { MissingValue(it, SsmMissingReasons.NOT_DEFINED) }
                report(me, SourceStatus.RUNNING)
                // As fast as possible: slow items take turns. An item without a turn is absent from that observation, not missing.
                val schedule = if (periodMs == null) ObdReadSchedule(catalog, asked) else null
                var failed = 0
                while (isActive) {
                    val t0 = clock.nowMs()
                    // Before the link is given up everything is asked: a turn holds only some of the items.
                    val ids = if (schedule == null || failed == maxFailedCycles - 1) asked else schedule.next()
                    val cycle = readCycle(session, ids, absent) { if (isActive) sink.onObservation(it) }
                    if (!isActive) return
                    failed = if (cycle == Cycle.SILENT) failed + 1 else 0
                    if (!session.alive || failed >= maxFailedCycles) {
                        lastProblem = "ECU stopped responding" + if (session.alive) "" else " (link ended)"
                        report(me, SourceStatus.ERROR, "$lastProblem; reconnecting")
                        break
                    }
                    // Every item may turn out to be refused for good only by asking for it.
                    if (cycle != Cycle.VALUES && session.readable(asked).isEmpty()) {
                        report(me, SourceStatus.ERROR, NOTHING_READABLE)
                        return
                    }
                    // A cycle without a value may have sent nothing: never spin.
                    val period = periodMs ?: if (cycle == Cycle.VALUES) 1 else MIN_EMPTY_CYCLE_MS
                    delay((period - (clock.nowMs() - t0)).coerceIn(1, period))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: VehicleSafetyRefusedException) {
                report(me, SourceStatus.ERROR, refused(e, lastProblem))
                return
            } catch (e: Exception) {
                lastProblem = "ECU polling failed: ${e.javaClass.simpleName}"
                report(me, SourceStatus.ERROR, lastProblem)
            } finally {
                // Before backing off: a failed link is never held open.
                runCatching { session.close() }
                if (live === session) live = null
            }
            delay(links.reconnectDelayMs())
        }
    }

    private class CloseOnce(private val inner: ObdSession) : ObdSession by inner {
        private val closed = AtomicBoolean(false)
        override fun close() { if (closed.compareAndSet(false, true)) inner.close() }
    }

    /** SILENT: not one request was answered. A vehicle that answers "not supported" is not silent. */
    private enum class Cycle { VALUES, NO_VALUE, SILENT }

    /**
     * One observation per part, stamped in the middle of the time its requests took. What is missing in the
     * whole cycle, [absent] included, follows in one without values: only one such event a second is stored.
     */
    private fun readCycle(session: ObdSession, ids: List<String>, absent: List<MissingValue>, emit: (RawObservation) -> Unit): Cycle {
        var from = clock.nowMs()
        var parts = 0
        val missing = ArrayList<MissingValue>()
        fun observed(atMs: Long, values: List<ParamValue>, missing: List<MissingValue>) =
            emit(RawObservation(ChannelKind.ECU, provenance, atMs, values, missing, continuesCycle = parts++ > 0))
        session.read(ids) { part ->
            val values = ArrayList<ParamValue>()
            for (r in part) {
                val v = r.value
                when {
                    v != null && v.isFinite() -> values += ParamValue(r.parameterId, v)
                    v != null -> missing += MissingValue(r.parameterId, SsmMissingReasons.DECODE_FAILED)
                    else -> missing += MissingValue(r.parameterId, r.missingReason ?: SsmMissingReasons.NO_RESPONSE)
                }
            }
            val now = clock.nowMs()
            if (values.isNotEmpty()) observed(from + (now - from) / 2, values, emptyList())
            from = now
        }
        val result = if (parts > 0) Cycle.VALUES else if (missing.any { it.reason in SILENT }) Cycle.SILENT else Cycle.NO_VALUE
        if (missing.isNotEmpty() || absent.isNotEmpty()) observed(clock.nowMs(), emptyList(), missing + absent)
        return result
    }

    private fun refused(e: VehicleSafetyRefusedException, lastProblem: String?) =
        "vehicle link refused for safety: ${safeText(e.message)}" + (lastProblem?.let { "; last: $it" } ?: "")

    companion object {
        /** Wording of SsmEcuSource; final. */
        const val NOTHING_READABLE = "none of the requested parameters is readable for this ECU"
        private const val MIN_EMPTY_CYCLE_MS = 100L
        private val SILENT = setOf(SsmMissingReasons.NO_RESPONSE, SsmMissingReasons.BAD_RESPONSE)

        /** Masks anything shaped like a Bluetooth address and cuts long texts. */
        fun safeText(s: String?): String =
            s.orEmpty().replace(Regex("[0-9A-Fa-f]{2}([:-][0-9A-Fa-f]{2}){3,}"), "#").take(120)
    }
}
