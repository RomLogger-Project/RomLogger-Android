package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.AcquisitionSource
import io.github.zawa356.romlogger.core.acquisition.ObservationSink
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.MissingValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortException
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmError
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmModule
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmTimeouts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Opens a fresh transport to the vehicle interface (USB permission etc. handled outside). */
fun interface VehicleTransportFactory {
    fun open(): VehicleTransport
}

data class SsmEcuSourceConfig(
    val timeouts: SsmTimeouts = SsmTimeouts(),
    val maxParameters: Int = SsmReader.DEFAULT_MAX_PARAMETERS,
    val initAttempts: Int = 3,
    /** Fully failed cycles in a row before the link is considered lost and reopened. */
    val maxConsecutiveFailedCycles: Int = 5,
    val reconnectDelayMs: Long = 2_000,
    val maxTargetHz: Double = 20.0,
    /**
     * S6: optional growing back-off. Empty (default) = always [reconnectDelayMs]. Otherwise the
     * n-th consecutive reconnect (1-based, reset once an ECU init succeeds again) waits
     * `reconnectDelaysMs[min(n, size) - 1]`. How many reconnects are allowed is decided by the
     * transport factory (it refuses with [VehicleSafetyRefusedException] when the budget is spent).
     */
    val reconnectDelaysMs: List<Long> = emptyList(),
    /** Read in turns when the request is [AcquisitionRequest.FASTEST] (see [SsmReadSchedule]). */
    val slowParameters: Set<String> = emptySet(),
    /** Continuous answers and block reads ([SsmCycleReader]); only without a fixed rate. */
    val fastReads: Boolean = false,
) {
    init {
        require(initAttempts >= 1 && maxConsecutiveFailedCycles >= 1 && reconnectDelayMs >= 0 && maxTargetHz > 0 &&
            reconnectDelaysMs.all { it >= 0 }) {
            "invalid SsmEcuSourceConfig"
        }
    }
}

/**
 * Real-ECU source over SSM2 (read-only: init + address read only).
 *
 * Provenance defaults to [Provenance.MEASURED]: wire a real-hardware transport with the
 * default; the synthetic mock adapter passes [Provenance.SYNTHETIC] explicitly. Requested parameters without an entry in
 * [catalog] and parameters that fail in a cycle are reported as missing, never zero.
 *
 * The polling loop performs blocking I/O inside [scope]; give it an IO dispatcher.
 */
class SsmEcuSource(
    private val transportFactory: VehicleTransportFactory,
    private val catalog: Map<String, SsmParameterAddress>,
    private val scope: CoroutineScope,
    private val clock: Clock = SystemClock,
    private val config: SsmEcuSourceConfig = SsmEcuSourceConfig(),
    /**
     * MEASURED for a transport to real hardware. SYNTHETIC only for the in-process mock
     * adapter (see adapter/VehicleAdapterRegistry), never for a USB transport.
     */
    override val provenance: Provenance = Provenance.MEASURED,
    /**
     * S6: ECU-specific items are known only after the ECU init (ROM ID selects their addresses,
     * capability bits their support). When set, the addresses to poll are recomputed from this
     * function's result after every successful init, for the requested IDs only; [catalog] is
     * then just the pre-init view. Null (default) = [catalog] as is (unchanged behaviour).
     */
    private val rebindAfterInit: ((SsmInitResponse) -> Map<String, SsmParameterAddress>)? = null,
    /** S10: wait before the next reconnect, decided by the owner of the reconnect budget; null = [config]. */
    private val reconnectDelay: (() -> Long)? = null,
    /**
     * Runs once, on the first link that answered, before its first cycle (trouble codes, learned values); the
     * function it gets tells whether the run goes on. A failure changes nothing for the measurement.
     */
    private val beforeFirstCycle: ((SsmReader, () -> Boolean) -> Unit)? = null,
) : AcquisitionSource {
    override val channel: ChannelKind = ChannelKind.ECU

    private val _state = MutableStateFlow(SourceState(SourceStatus.IDLE))
    override val state: StateFlow<SourceState> = _state.asStateFlow()

    /** How the last open link failed (kept after [stop] and across reconnects), for diagnosis. */
    @Volatile var lastFailure: EcuLinkFailure? = null
        private set

    private val fastReadHealth = if (config.fastReads) FastReadHealth() else null

    private var job: Job? = null

    @Synchronized
    override fun start(request: AcquisitionRequest, sink: ObservationSink) {
        if (job?.isActive == true) return
        val requested = request.parameterIds.distinct()
        val defined = requested.mapNotNull { catalog[it] }
        val undefined = requested.filter { it !in catalog }
        if (defined.isEmpty() && rebindAfterInit == null) {
            _state.value = SourceState(SourceStatus.ERROR, "none of the requested parameters has an SSM address definition")
            return
        }
        if (defined.size > config.maxParameters) {
            _state.value = SourceState(SourceStatus.ERROR,
                "too many ECU parameters: ${defined.size} > ${config.maxParameters} (K-Line bandwidth guard)")
            return
        }
        // Null = as fast as the ECU answers.
        val periodMs = if (request.targetHz == AcquisitionRequest.FASTEST) null else {
            val hz = request.targetHz.takeIf { it.isFinite() && it > 0 }?.coerceAtMost(config.maxTargetHz) ?: 1.0
            (1000.0 / hz).toLong().coerceAtLeast(1)
        }
        _state.value = SourceState(SourceStatus.CONNECTING)
        job = scope.launch { runLoop(requested, defined, undefined, periodMs, sink) }
    }

    @Synchronized
    override fun stop() {
        job?.cancel()
        job = null
        _state.value = SourceState(SourceStatus.IDLE)
    }

    private suspend fun CoroutineScope.runLoop(
        requested: List<String>,
        initialDefined: List<SsmParameterAddress>,
        initialUndefined: List<String>,
        periodMs: Long?,
        sink: ObservationSink,
    ) {
        var defined = initialDefined
        var first = beforeFirstCycle
        fun notRead(ids: List<String>, init: SsmInitResponse?) = ids.map {
            MissingValue(it, if (init?.transmission == null && catalog[it]?.module == SsmModule.TRANSMISSION) SsmMissingReasons.TCU_NO_RESPONSE else SsmMissingReasons.NOT_DEFINED)
        }
        var undefinedMissing = initialUndefined.map { MissingValue(it, SsmMissingReasons.NOT_DEFINED) }
        /** Consecutive reconnects since the link last read (for [SsmEcuSourceConfig.reconnectDelaysMs]). */
        var reconnects = 0
        /** The latest failure that was not a refusal: a spent reconnect budget must not hide it. */
        var lastProblem: String? = null
        suspend fun backoff() {
            reconnects++
            val d = config.reconnectDelaysMs
            if (reconnectDelay != null) delay(reconnectDelay.invoke())
            else delay(if (d.isEmpty()) config.reconnectDelayMs else d[minOf(reconnects, d.size) - 1])
        }
        while (isActive) {
            _state.value = SourceState(SourceStatus.CONNECTING)
            val transport = try {
                transportFactory.open()
            } catch (e: CancellationException) {
                throw e
            } catch (e: VehicleSafetyRefusedException) {
                // Closed live gate / vehicle voltage / unknown safety state: stop, never retry.
                _state.value = SourceState(SourceStatus.ERROR,
                    "vehicle link refused for safety: ${e.message}" + (lastProblem?.let { "; last: $it" } ?: ""))
                return
            } catch (e: Exception) {
                // An OpenPortException names the adapter command only (no ECU data); others may hold device paths.
                val why = e.javaClass.simpleName + if (e is OpenPortException) " (${e.message})" else ""
                lastProblem = "vehicle interface not available: $why"
                _state.value = SourceState(SourceStatus.UNAVAILABLE, lastProblem)
                backoff()
                continue
            }
            if (!isActive) {
                // S6 review P1-2: stopped while the (blocking) open was in progress: close at once.
                try { transport.close() } catch (_: Exception) {}
                return
            }
            var finalStop = false
            val reader = SsmReader(transport, clock, config.timeouts, config.maxParameters)
            try {
                fun problem(phase: EcuLinkFailure.Phase, what: String, error: SsmError?): String {
                    val facts = transport.linkFacts()
                    lastFailure = EcuLinkFailure(phase, error?.kind, error?.partialBytes, facts, error?.fault)
                    val why = error?.let { "${it.kind}: ${it.detail}" } ?: "unknown"
                    return "$what ($why${facts?.let { "; ${it.summary()}" } ?: ""})".also { lastProblem = it }
                }
                var initError: SsmError? = null
                var initResponse: SsmInitResponse? = null
                for (attempt in 1..config.initAttempts) {
                    when (val r = reader.init()) {
                        is SsmOutcome.Ok -> { initError = null; initResponse = r.value; break }
                        is SsmOutcome.Failed -> initError = r.error
                    }
                }
                if (initError != null) {
                    _state.value = SourceState(SourceStatus.ERROR, problem(EcuLinkFailure.Phase.INIT, INIT_FAILED, initError))
                    continue
                }
                if (initResponse != null && requested.any { catalog[it]?.module == SsmModule.TRANSMISSION }) {
                    // One more try: the first request may fall into the tail of the ECU's answer. No answer = no such unit here.
                    val tcu = (1..TCU_INIT_ATTEMPTS).firstNotNullOfOrNull { (reader.initTransmission() as? SsmOutcome.Ok)?.value }
                    initResponse = initResponse.withTransmission(tcu)
                    if (rebindAfterInit == null) {
                        defined = initialDefined.filter { tcu != null || it.module == SsmModule.ENGINE }
                        undefinedMissing = notRead(requested - defined.map { it.parameterId }.toSet(), initResponse)
                    }
                }
                val rebind = rebindAfterInit
                if (rebind != null && initResponse != null) {
                    val map = try {
                        rebind(initResponse)
                    } catch (e: VehicleSafetyRefusedException) {
                        // S6: the post-init binding is over a limit (e.g. K-Line capacity with the
                        // ECU-specific items included): stop with the reason, never poll a clamped plan.
                        _state.value = SourceState(SourceStatus.ERROR, "ECU plan refused after init: ${e.message}")
                        finalStop = true
                        return
                    }
                    defined = requested.mapNotNull { map[it] }
                    undefinedMissing = notRead(requested.filter { it !in map }, initResponse)
                    if (defined.isEmpty() || defined.size > config.maxParameters) {
                        _state.value = SourceState(SourceStatus.ERROR,
                            if (defined.isEmpty()) "none of the requested parameters is readable for this ECU"
                            else "too many ECU parameters: ${defined.size} > ${config.maxParameters} (K-Line bandwidth guard)")
                        finalStop = true
                        return
                    }
                }
                first?.let { action ->
                    first = null
                    try { action(reader) { isActive } } catch (e: CancellationException) { throw e } catch (_: Exception) {}
                }
                val cycles = if (periodMs == null) SsmCycleReader(reader, defined, config.slowParameters, fastReadHealth)
                    else SsmCycleReader(reader, defined, emptySet())
                val pause = AdaptivePause()
                _state.value = SourceState(SourceStatus.RUNNING)
                reconnects = 0
                var failedCycles = 0
                while (isActive) {
                    val t0 = clock.nowMs()
                    val result = cycles.next()
                    if (fastReadHealth != null && periodMs == null) {
                        val how = if (cycles.continuous) { if (cycles.shortened > 0) CONTINUOUS_SHORTENED else CONTINUOUS } else cycles.singleReadsBecause
                            ?: if (fastReadHealth.continuousAllowed) _state.value.detail else CONTINUOUS_GIVEN_UP
                        if (_state.value.status == SourceStatus.RUNNING && _state.value.detail != how) _state.value = SourceState(SourceStatus.RUNNING, how)
                    }
                    val obs = result.toRawObservation(provenance)
                    sink.onObservation(if (undefinedMissing.isEmpty()) obs else obs.copy(missing = obs.missing + undefinedMissing))
                    if (result.allFailed) {
                        failedCycles++
                        if (failedCycles >= config.maxConsecutiveFailedCycles) {
                            _state.value = SourceState(SourceStatus.ERROR,
                                problem(EcuLinkFailure.Phase.POLL, STOPPED_RESPONDING, result.errors.lastOrNull()) + "; reconnecting")
                            break
                        }
                    } else {
                        failedCycles = 0
                    }
                    if (periodMs == null) {
                        pause.onCycle(failed = result.errors.isNotEmpty())
                        // Continuous answers keep coming: waiting would only let them pile up.
                        delay(if (reader.continuousRead) 1 else pause.ms.coerceAtLeast(1)) // always a suspension point, so stop() is seen
                    } else {
                        val elapsed = clock.nowMs() - t0
                        delay((periodMs - elapsed).coerceIn(1, periodMs))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastProblem = "$POLLING_FAILED: ${e.javaClass.simpleName}"
                _state.value = SourceState(SourceStatus.ERROR, lastProblem)
            } finally {
                fastReadHealth?.onLinkLost()
                // The ECU must be quiet before the link goes away (also on stop and before a switch).
                try { reader.stopContinuous() } catch (_: Exception) {}
                // Close (adapter cleanup + USB) before backing off, never hold a failed link open.
                try { transport.close() } catch (_: Exception) {}
                if (isActive && !finalStop) backoff()
            }
        }
    }

    companion object {
        /** Detail of a RUNNING state while the ECU answers continuously / after that was given up. */
        const val CONTINUOUS = "continuous"
        /** Continuous, with floats read without their lowest byte ([SsmParameterAddress.withoutLowByte]). */
        const val CONTINUOUS_SHORTENED = "continuous_shortened"
        const val CONTINUOUS_GIVEN_UP = "continuous_given_up"
        /** The fast ways are on, but these items do not fit one continuous request; followed by the number of their addresses. */
        const val SINGLE_READS = "single_reads "
        /** Items of the transmission are read with requests of their own. */
        const val SINGLE_READS_TCU = "single_reads_tcu"
        private const val TCU_INIT_ATTEMPTS = 2
        private const val INIT_FAILED = "ECU init failed"
        private const val STOPPED_RESPONDING = "ECU stopped responding"
        private const val POLLING_FAILED = "ECU polling failed"

        /** S10: true for an ERROR this source does not leave by itself (refusals); false while it will reconnect. */
        fun isFinal(state: SourceState): Boolean = state.status == SourceStatus.ERROR &&
            listOf(INIT_FAILED, STOPPED_RESPONDING, POLLING_FAILED).none { state.detail.orEmpty().startsWith(it) }
    }
}
