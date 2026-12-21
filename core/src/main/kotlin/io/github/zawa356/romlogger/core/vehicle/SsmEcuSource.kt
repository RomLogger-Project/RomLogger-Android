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
) {
    init {
        require(initAttempts >= 1 && maxConsecutiveFailedCycles >= 1 && reconnectDelayMs >= 0 && maxTargetHz > 0) {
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
) : AcquisitionSource {
    override val channel: ChannelKind = ChannelKind.ECU

    private val _state = MutableStateFlow(SourceState(SourceStatus.IDLE))
    override val state: StateFlow<SourceState> = _state.asStateFlow()

    private var job: Job? = null

    @Synchronized
    override fun start(request: AcquisitionRequest, sink: ObservationSink) {
        if (job?.isActive == true) return
        val defined = request.parameterIds.distinct().mapNotNull { catalog[it] }
        val undefined = request.parameterIds.distinct().filter { it !in catalog }
        if (defined.isEmpty()) {
            _state.value = SourceState(SourceStatus.ERROR, "none of the requested parameters has an SSM address definition")
            return
        }
        if (defined.size > config.maxParameters) {
            _state.value = SourceState(SourceStatus.ERROR,
                "too many ECU parameters: ${defined.size} > ${config.maxParameters} (K-Line bandwidth guard)")
            return
        }
        val hz = request.targetHz.takeIf { it.isFinite() && it > 0 }?.coerceAtMost(config.maxTargetHz) ?: 1.0
        val periodMs = (1000.0 / hz).toLong().coerceAtLeast(1)
        _state.value = SourceState(SourceStatus.CONNECTING)
        job = scope.launch { runLoop(defined, undefined, periodMs, sink) }
    }

    @Synchronized
    override fun stop() {
        job?.cancel()
        job = null
        _state.value = SourceState(SourceStatus.IDLE)
    }

    private suspend fun CoroutineScope.runLoop(
        defined: List<SsmParameterAddress>,
        undefined: List<String>,
        periodMs: Long,
        sink: ObservationSink,
    ) {
        val undefinedMissing = undefined.map { MissingValue(it, SsmMissingReasons.NOT_DEFINED) }
        while (isActive) {
            _state.value = SourceState(SourceStatus.CONNECTING)
            val transport = try {
                transportFactory.open()
            } catch (e: CancellationException) {
                throw e
            } catch (e: VehicleSafetyRefusedException) {
                // Closed live gate / vehicle voltage / unknown safety state: stop, never retry.
                _state.value = SourceState(SourceStatus.ERROR, "vehicle link refused for safety: ${e.message}")
                return
            } catch (e: Exception) {
                _state.value = SourceState(SourceStatus.UNAVAILABLE, "vehicle interface not available: ${e.javaClass.simpleName}")
                delay(config.reconnectDelayMs)
                continue
            }
            try {
                val reader = SsmReader(transport, clock, config.timeouts, config.maxParameters)
                val plan = reader.plan(defined)
                var initError: String? = null
                for (attempt in 1..config.initAttempts) {
                    when (val r = reader.init()) {
                        is SsmOutcome.Ok -> { initError = null; break }
                        is SsmOutcome.Failed -> initError = "${r.error.kind}: ${r.error.detail}"
                    }
                }
                if (initError != null) {
                    _state.value = SourceState(SourceStatus.ERROR, "ECU init failed ($initError)")
                    continue
                }
                _state.value = SourceState(SourceStatus.RUNNING)
                var failedCycles = 0
                while (isActive) {
                    val t0 = clock.nowMs()
                    val result = reader.poll(plan)
                    val obs = result.toRawObservation(provenance)
                    sink.onObservation(if (undefinedMissing.isEmpty()) obs else obs.copy(missing = obs.missing + undefinedMissing))
                    if (result.allFailed) {
                        failedCycles++
                        if (failedCycles >= config.maxConsecutiveFailedCycles) {
                            val last = result.errors.lastOrNull()
                            _state.value = SourceState(SourceStatus.ERROR,
                                "ECU stopped responding (${last?.kind ?: "unknown"}); reconnecting")
                            break
                        }
                    } else {
                        failedCycles = 0
                    }
                    val elapsed = clock.nowMs() - t0
                    delay((periodMs - elapsed).coerceIn(1, periodMs))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = SourceState(SourceStatus.ERROR, "ECU polling failed: ${e.javaClass.simpleName}")
            } finally {
                // Close (adapter cleanup + USB) before backing off, never hold a failed link open.
                try { transport.close() } catch (_: Exception) {}
                if (isActive) delay(config.reconnectDelayMs)
            }
        }
    }
}
