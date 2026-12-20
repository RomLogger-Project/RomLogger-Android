package io.github.zawa356.romlogger.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.AcquisitionSource
import io.github.zawa356.romlogger.core.acquisition.ObservationSink
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * MEASURED IMU source: accelerometer (TYPE_ACCELEROMETER, m/s^2, includes gravity) and
 * gyroscope (TYPE_GYROSCOPE, rad/s), raw SensorManager units.
 *
 * Coordinate system: Android *device* coordinates (X to the right of the natural screen
 * orientation, Y up along the screen, Z out of the screen). No remapping to vehicle axes
 * is done; mounting orientation is unknown until the X10 installation is verified.
 *
 * One observation per sensor event type (acc xyz or gyro xyz), rate limited per sensor to
 * targetHz (default 20 Hz). Event timestamps (elapsedRealtimeNanos base) are converted to
 * wall clock with [Clock] and [elapsedRealtimeNanos]. A missing sensor makes only that
 * part UNAVAILABLE ([accelerometerStatus]/[gyroscopeStatus]); the other continues.
 */
class AndroidImuSource(
    context: Context,
    private val clock: Clock = SystemClock,
    private val elapsedRealtimeNanos: () -> Long = { android.os.SystemClock.elapsedRealtimeNanos() },
) : AcquisitionSource {
    private val appContext = context.applicationContext
    override val channel: ChannelKind = ChannelKind.IMU
    override val provenance: Provenance = Provenance.MEASURED

    private val _state = MutableStateFlow(SourceState(SourceStatus.IDLE))
    override val state: StateFlow<SourceState> = _state.asStateFlow()
    private val _acc = MutableStateFlow(SourceStatus.IDLE)
    private val _gyro = MutableStateFlow(SourceStatus.IDLE)
    val accelerometerStatus: StateFlow<SourceStatus> = _acc.asStateFlow()
    val gyroscopeStatus: StateFlow<SourceStatus> = _gyro.asStateFlow()

    private val lock = Any()
    private var listener: SensorEventListener? = null

    override fun start(request: AcquisitionRequest, sink: ObservationSink) {
        synchronized(lock) {
            stopLocked()
            try {
                startLocked(request, sink)
            } catch (e: RuntimeException) {
                Log.w(TAG, "IMU start failed: ${e.javaClass.simpleName}")
                _state.value = SourceState(SourceStatus.ERROR, e.javaClass.simpleName)
            }
        }
    }

    private fun startLocked(request: AcquisitionRequest, sink: ObservationSink) {
        val requested = requestedIds(request.parameterIds)
        val wantAcc = ACC_IDS.any { it in requested }
        val wantGyro = GYRO_IDS.any { it in requested }
        val sm = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val acc = if (wantAcc) sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) else null
        val gyro = if (wantGyro) sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) else null
        _acc.value = when { !wantAcc -> SourceStatus.IDLE; acc == null -> SourceStatus.UNAVAILABLE; else -> SourceStatus.CONNECTING }
        _gyro.value = when { !wantGyro -> SourceStatus.IDLE; gyro == null -> SourceStatus.UNAVAILABLE; else -> SourceStatus.CONNECTING }
        if (sm == null || (acc == null && gyro == null)) {
            _state.value = SourceState(SourceStatus.UNAVAILABLE, "no accelerometer/gyroscope")
            return
        }
        val limiter = RateLimiter(minIntervalNanos(request.targetHz))
        val l = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val type = event.sensor?.type ?: return
                val ids = when (type) {
                    Sensor.TYPE_ACCELEROMETER -> ACC_IDS
                    Sensor.TYPE_GYROSCOPE -> GYRO_IDS
                    else -> return
                }
                if (!limiter.accept(type, event.timestamp)) return
                val obs = toObservation(ids, event.values, requested,
                    toWallMs(event.timestamp, clock.nowMs(), elapsedRealtimeNanos())) ?: return
                try {
                    sink.onObservation(obs)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "sink rejected IMU observation: ${e.javaClass.simpleName}")
                }
                if (type == Sensor.TYPE_ACCELEROMETER) _acc.value = SourceStatus.RUNNING else _gyro.value = SourceStatus.RUNNING
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        val periodUs = samplingPeriodUs(request.targetHz)
        if (acc != null && !sm.registerListener(l, acc, periodUs)) _acc.value = SourceStatus.UNAVAILABLE
        if (gyro != null && !sm.registerListener(l, gyro, periodUs)) _gyro.value = SourceStatus.UNAVAILABLE
        listener = l
        val missingParts = listOfNotNull(
            "accelerometer".takeIf { wantAcc && _acc.value == SourceStatus.UNAVAILABLE },
            "gyroscope".takeIf { wantGyro && _gyro.value == SourceStatus.UNAVAILABLE },
        )
        _state.value = when {
            (wantAcc && _acc.value != SourceStatus.UNAVAILABLE) || (wantGyro && _gyro.value != SourceStatus.UNAVAILABLE) ->
                SourceState(SourceStatus.RUNNING, missingParts.takeIf { it.isNotEmpty() }?.joinToString(prefix = "unavailable: "))
            else -> SourceState(SourceStatus.UNAVAILABLE, "no accelerometer/gyroscope")
        }
    }

    override fun stop() {
        synchronized(lock) {
            stopLocked()
            _state.value = SourceState(SourceStatus.IDLE)
            _acc.value = SourceStatus.IDLE
            _gyro.value = SourceStatus.IDLE
        }
    }

    private fun stopLocked() {
        val l = listener ?: return
        listener = null
        try {
            (appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager)?.unregisterListener(l)
        } catch (e: RuntimeException) {
            Log.w(TAG, "unregisterListener failed: ${e.javaClass.simpleName}")
        }
    }

    /** Per sensor type, drops events closer than [minIntervalNanos] to the last accepted one. */
    internal class RateLimiter(private val minIntervalNanos: Long) {
        private val last = HashMap<Int, Long>()
        @Synchronized fun accept(type: Int, timestampNanos: Long): Boolean {
            val prev = last[type]
            if (prev != null && timestampNanos - prev < minIntervalNanos && timestampNanos >= prev) return false
            last[type] = timestampNanos
            return true
        }
    }

    companion object {
        private const val TAG = "AndroidImuSource"
        const val DEFAULT_HZ = 20.0
        internal val ACC_IDS = listOf(StandardParameters.ACC_X, StandardParameters.ACC_Y, StandardParameters.ACC_Z).map { it.parameterId }
        internal val GYRO_IDS = listOf(StandardParameters.GYRO_X, StandardParameters.GYRO_Y, StandardParameters.GYRO_Z).map { it.parameterId }

        private fun hz(targetHz: Double) = if (targetHz.isFinite() && targetHz > 0) targetHz else DEFAULT_HZ

        /** Requested delivery period; capped at 200 Hz so HIGH_SAMPLING_RATE_SENSORS is not required. */
        internal fun samplingPeriodUs(targetHz: Double): Int = (1_000_000.0 / hz(targetHz).coerceAtMost(200.0)).toInt()

        /** 5 % tolerance so jitter around the nominal period does not halve the rate. */
        internal fun minIntervalNanos(targetHz: Double): Long = (1e9 / hz(targetHz) * 0.95).toLong()

        internal fun requestedIds(ids: List<String>): Set<String> {
            val all = ACC_IDS + GYRO_IDS
            return if (ids.isEmpty()) all.toSet() else ids.filter { it in all }.toSet()
        }

        /** event.timestamp (elapsedRealtime base, ns) -> UTC epoch ms. */
        internal fun toWallMs(eventNanos: Long, nowWallMs: Long, nowElapsedNanos: Long): Long =
            nowWallMs - (nowElapsedNanos - eventNanos) / 1_000_000L

        /** Non-finite axis values are omitted (ParamValue rejects them), never replaced. */
        internal fun toObservation(ids: List<String>, values: FloatArray, requested: Set<String>, capturedAtMs: Long): RawObservation? {
            val out = ArrayList<ParamValue>(3)
            for (i in ids.indices) {
                if (ids[i] !in requested || i >= values.size) continue
                val v = values[i].toDouble()
                if (v.isFinite()) out += ParamValue(ids[i], v)
            }
            if (out.isEmpty()) return null
            return RawObservation(ChannelKind.IMU, Provenance.MEASURED, capturedAtMs, out)
        }
    }
}
