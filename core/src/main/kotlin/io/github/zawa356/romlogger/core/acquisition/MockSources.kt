package io.github.zawa356.romlogger.core.acquisition

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.MissingValue
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.model.StandardParameters as SP
import io.github.zawa356.romlogger.core.util.Clock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Random
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToLong
import kotlin.math.sin

/** Periodic scheduling abstraction so mock sources are testable without real time. */
fun interface Ticker {
    /** Calls [action] with the current time every [periodMs] until the returned handle is cancelled. */
    fun schedule(periodMs: Long, action: (nowMs: Long) -> Unit): TickHandle
}

fun interface TickHandle { fun cancel() }

/** Production ticker over a [ScheduledExecutorService] (fixed rate). */
class ExecutorTicker(private val executor: ScheduledExecutorService, private val clock: Clock) : Ticker {
    override fun schedule(periodMs: Long, action: (Long) -> Unit): TickHandle {
        val f: ScheduledFuture<*> = executor.scheduleAtFixedRate({
            try { action(clock.nowMs()) } catch (_: Throwable) { /* keep the schedule alive */ }
        }, 0L, max(1L, periodMs), TimeUnit.MILLISECONDS)
        return TickHandle { f.cancel(false) }
    }
}

/** Manual ticker for tests and previews: [advanceTo] fires all due ticks deterministically. */
class ManualTicker(startMs: Long = 0L) : Ticker {
    private class Task(val periodMs: Long, var nextMs: Long, val action: (Long) -> Unit) { @Volatile var cancelled = false }
    private val tasks = ArrayList<Task>()
    var nowMs: Long = startMs
        private set

    @Synchronized
    override fun schedule(periodMs: Long, action: (Long) -> Unit): TickHandle {
        val t = Task(max(1L, periodMs), nowMs, action)
        tasks += t
        return TickHandle { t.cancelled = true }
    }

    fun advanceTo(targetMs: Long) {
        while (true) {
            val due: Task = synchronized(this) {
                tasks.removeAll { it.cancelled }
                tasks.filter { it.nextMs <= targetMs }.minByOrNull { it.nextMs }
            } ?: break
            nowMs = due.nextMs
            due.nextMs += due.periodMs
            due.action(nowMs)
        }
        nowMs = targetMs
    }

    fun advanceBy(deltaMs: Long) = advanceTo(nowMs + deltaMs)
}

/**
 * Base for SYNTHETIC mock sources. Values are generated from the elapsed time since start
 * plus seeded noise, so a given seed and tick sequence produces identical output.
 *
 * Fault injection (tests/demo only): [faultMissing] reports those requested parameters as
 * missing (never substituted), [faultSilent] stops emitting while keeping the state,
 * [injectState] forces a [SourceState] (e.g. UNAVAILABLE/ERROR); ERROR/UNAVAILABLE also
 * stop emission until cleared with RUNNING.
 */
abstract class MockSourceBase(
    final override val channel: ChannelKind,
    private val ticker: Ticker,
    private val seed: Long,
) : AcquisitionSource {
    final override val provenance: Provenance = Provenance.SYNTHETIC
    private val _state = MutableStateFlow(SourceState(SourceStatus.IDLE))
    final override val state: StateFlow<SourceState> = _state.asStateFlow()

    @Volatile var faultMissing: Set<String> = emptySet()
    @Volatile var faultSilent: Boolean = false

    private var handle: TickHandle? = null
    private var sink: ObservationSink? = null
    private var request: AcquisitionRequest? = null
    private var startMs: Long? = null
    private var random = Random(seed)

    /** Parameter IDs this mock can generate. */
    abstract val supportedIds: Set<String>

    /** Generate values for elapsed seconds [t]. Only IDs in [supportedIds] are used. */
    protected abstract fun generate(t: Double, rnd: Random): Map<String, Double>

    @Synchronized
    override fun start(request: AcquisitionRequest, sink: ObservationSink) {
        stopLocked()
        this.request = request
        this.sink = sink
        this.startMs = null
        this.random = Random(seed)
        _state.value = SourceState(SourceStatus.RUNNING, "synthetic")
        val periodMs = if (request.targetHz > 0) (1000.0 / request.targetHz).roundToLong() else MOCK_FASTEST_PERIOD_MS
        handle = ticker.schedule(periodMs) { now -> tick(now) }
    }

    @Synchronized
    override fun stop() {
        stopLocked()
        _state.value = SourceState(SourceStatus.IDLE)
    }

    private fun stopLocked() {
        handle?.cancel()
        handle = null
        sink = null
    }

    fun injectState(status: SourceStatus, detail: String? = null) {
        _state.value = SourceState(status, detail)
    }

    /** Emit one observation for [nowMs] if running and not faulted. Public for direct test driving. */
    fun tick(nowMs: Long) {
        val (s, req, values) = synchronized(this) {
            val s = sink ?: return
            val req = request ?: return
            if (faultSilent || _state.value.status != SourceStatus.RUNNING) return
            val start = startMs ?: nowMs.also { startMs = it }
            Triple(s, req, generate((nowMs - start) / 1000.0, random))
        }
        val present = ArrayList<ParamValue>()
        val missing = ArrayList<MissingValue>()
        for (id in req.parameterIds) {
            val v = values[id]
            when {
                id in faultMissing -> missing += MissingValue(id, "fault_injected")
                v == null || id !in supportedIds -> missing += MissingValue(id, "not_supported_by_mock")
                !v.isFinite() -> missing += MissingValue(id, "non_finite")
                else -> present += ParamValue(id, v)
            }
        }
        s.onObservation(RawObservation(channel, provenance, nowMs, present, missing))
    }
}

/** SYNTHETIC ECU: plausible idle/rev cycle. Not derived from any real log. */
class MockEcuSource(ticker: Ticker, seed: Long = 1L) : MockSourceBase(ChannelKind.ECU, ticker, seed) {
    override val supportedIds: Set<String> = SP.ECU_ALL.map { it.parameterId }.toSet()

    override fun generate(t: Double, rnd: Random): Map<String, Double> {
        val load = 0.5 + 0.5 * sin(2 * PI * t / 20.0) // 0..1 over a 20 s cycle
        fun n(scale: Double) = rnd.nextGaussian() * scale
        val rpm = 800.0 + 4200.0 * load + n(15.0)
        return mapOf(
            SP.ENGINE_SPEED.parameterId to rpm,
            SP.BOOST.parameterId to -60.0 + 140.0 * load + n(1.0),
            SP.THROTTLE.parameterId to (100.0 * load + n(0.5)).coerceIn(0.0, 100.0),
            SP.COOLANT_TEMP.parameterId to (40.0 + t / 6.0).coerceAtMost(88.0) + n(0.1),
            SP.INTAKE_AIR_TEMP.parameterId to 25.0 + 10.0 * load + n(0.2),
            SP.VEHICLE_SPEED.parameterId to (120.0 * load + n(0.5)).coerceAtLeast(0.0),
            SP.IAM.parameterId to 1.0,
            SP.KNOCK_CORRECTION.parameterId to if (load > 0.9) -1.4 else 0.0,
            SP.IGNITION_TIMING.parameterId to 30.0 - 18.0 * load + n(0.3),
            SP.AFR.parameterId to 14.7 - 3.2 * load + n(0.05),
            SP.MAF.parameterId to 3.0 + 180.0 * load + n(0.5),
            SP.BATTERY_VOLTAGE.parameterId to 14.1 + n(0.02),
        )
    }
}

/**
 * SYNTHETIC GNSS: a ~220 m diameter loop centred on lat 0 / lon 0 ("Null Island", open sea
 * in the Gulf of Guinea). Chosen so no real place, home or route can ever appear in code,
 * tests, screenshots or CI logs, and so the values are obviously synthetic.
 */
class MockGnssSource(ticker: Ticker, seed: Long = 2L) : MockSourceBase(ChannelKind.GNSS, ticker, seed) {
    override val supportedIds: Set<String> = SP.GNSS_ALL.map { it.parameterId }.toSet()

    override fun generate(t: Double, rnd: Random): Map<String, Double> {
        val radiusDeg = 0.001 // ~111 m at the equator
        val periodS = 60.0
        val a = 2 * PI * t / periodS
        val speed = 2 * PI * radiusDeg * 111_320.0 / periodS // m/s along the loop
        // Counter-clockwise motion: velocity (east, north) = (-sin a, cos a) -> bearing = -a.
        val bearing = ((-Math.toDegrees(a)) % 360.0 + 360.0) % 360.0
        return mapOf(
            SP.GNSS_LAT.parameterId to radiusDeg * sin(a) + rnd.nextGaussian() * 1e-6,
            SP.GNSS_LON.parameterId to radiusDeg * cos(a) + rnd.nextGaussian() * 1e-6,
            SP.GNSS_ALT.parameterId to 0.0 + rnd.nextGaussian() * 0.5,
            SP.GNSS_SPEED.parameterId to speed,
            SP.GNSS_BEARING.parameterId to bearing,
            SP.GNSS_ACCURACY.parameterId to 5.0,
        )
    }
}

/** SYNTHETIC IMU: gravity on Z plus gentle lateral/longitudinal oscillation (device frame). */
class MockImuSource(ticker: Ticker, seed: Long = 3L) : MockSourceBase(ChannelKind.IMU, ticker, seed) {
    override val supportedIds: Set<String> = SP.IMU_ALL.map { it.parameterId }.toSet()

    override fun generate(t: Double, rnd: Random): Map<String, Double> {
        fun n() = rnd.nextGaussian() * 0.05
        return mapOf(
            SP.ACC_X.parameterId to 1.5 * sin(2 * PI * t / 7.0) + n(),
            SP.ACC_Y.parameterId to 2.0 * sin(2 * PI * t / 20.0) + n(),
            SP.ACC_Z.parameterId to 9.80665 + n(),
            SP.GYRO_X.parameterId to 0.01 * sin(2 * PI * t / 5.0) + n() * 0.1,
            SP.GYRO_Y.parameterId to 0.01 * cos(2 * PI * t / 5.0) + n() * 0.1,
            SP.GYRO_Z.parameterId to 0.2 * sin(2 * PI * t / 60.0) + n() * 0.1,
        )
    }
}

/** A mock without a set rate behaves like a K-Line read of about ten addresses. */
private const val MOCK_FASTEST_PERIOD_MS = 100L
