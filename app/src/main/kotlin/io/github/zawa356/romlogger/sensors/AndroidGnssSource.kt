package io.github.zawa356.romlogger.sensors

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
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
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * MEASURED GNSS source backed by [LocationManager.GPS_PROVIDER].
 *
 * - Values are taken from the [Location] only when present (hasAltitude/hasSpeed/...);
 *   absent ones are listed in [RawObservation.missing] and never filled.
 * - capturedAt = the device clock at the fix (Issue #23): [Location.getElapsedRealtimeNanos]
 *   converted with the same elapsedRealtime -> wall clock rule as the IMU
 *   ([AndroidImuSource.toWallMs]), so GNSS, IMU and ECU share one time base ("端末上の取得時刻",
 *   wire v1). [Location.getTime] (GNSS/UTC fix time) is not used for captured_at; correcting the
 *   device clock against it is out of scope (wire v1) and a clock-quality event is not agreed yet.
 * - Never throws into the caller: missing permission -> PERMISSION_DENIED, missing or
 *   disabled provider -> UNAVAILABLE. ECU logging is never blocked by this source.
 */
class AndroidGnssSource(
    context: Context,
    private val clock: Clock = SystemClock,
    private val elapsedRealtimeNanos: () -> Long = { android.os.SystemClock.elapsedRealtimeNanos() },
) : AcquisitionSource {
    private val appContext = context.applicationContext
    override val channel: ChannelKind = ChannelKind.GNSS
    override val provenance: Provenance = Provenance.MEASURED

    private val _state = MutableStateFlow(SourceState(SourceStatus.IDLE))
    override val state: StateFlow<SourceState> = _state.asStateFlow()

    private val lock = Any()
    private var listener: LocationListener? = null

    override fun start(request: AcquisitionRequest, sink: ObservationSink) {
        synchronized(lock) {
            stopLocked()
            try {
                startLocked(request, sink)
            } catch (e: SecurityException) {
                _state.value = SourceState(SourceStatus.PERMISSION_DENIED, "location permission revoked")
            } catch (e: RuntimeException) {
                Log.w(TAG, "GNSS start failed: ${e.javaClass.simpleName}")
                _state.value = SourceState(SourceStatus.ERROR, e.javaClass.simpleName)
            }
        }
    }

    @SuppressLint("MissingPermission") // checked by hasLocationPermission() right before use
    private fun startLocked(request: AcquisitionRequest, sink: ObservationSink) {
        if (!hasLocationPermission(appContext)) {
            _state.value = SourceState(SourceStatus.PERMISSION_DENIED, "ACCESS_FINE_LOCATION not granted")
            return
        }
        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null || !lm.allProviders.contains(LocationManager.GPS_PROVIDER)) {
            _state.value = SourceState(SourceStatus.UNAVAILABLE, "no GPS provider")
            return
        }
        val requested = requestedIds(request.parameterIds)
        val l = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val at = capturedAtMs(location.elapsedRealtimeNanos, clock.nowMs(), elapsedRealtimeNanos())
                val obs = toObservation(location, requested, at) ?: return
                try {
                    sink.onObservation(obs)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "sink rejected GNSS observation: ${e.javaClass.simpleName}")
                }
                if (_state.value.status != SourceStatus.RUNNING) _state.value = SourceState(SourceStatus.RUNNING)
            }
            // API 26-29 declare these abstract: must be implemented to avoid AbstractMethodError.
            @Deprecated("Deprecated in API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) {
                _state.value = SourceState(SourceStatus.CONNECTING, "waiting for fix")
            }
            override fun onProviderDisabled(provider: String) {
                _state.value = SourceState(SourceStatus.UNAVAILABLE, "GPS provider disabled")
            }
        }
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, periodMs(request.targetHz), 0f, l, Looper.getMainLooper())
        listener = l
        _state.value = if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            SourceState(SourceStatus.CONNECTING, "waiting for fix")
        } else {
            SourceState(SourceStatus.UNAVAILABLE, "GPS provider disabled")
        }
    }

    override fun stop() {
        synchronized(lock) {
            stopLocked()
            _state.value = SourceState(SourceStatus.IDLE)
        }
    }

    private fun stopLocked() {
        val l = listener ?: return
        listener = null
        try {
            (appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.removeUpdates(l)
        } catch (e: RuntimeException) {
            Log.w(TAG, "removeUpdates failed: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "AndroidGnssSource"
        const val DEFAULT_HZ = 1.0

        fun hasLocationPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

        internal fun periodMs(targetHz: Double): Long {
            val hz = if (targetHz.isFinite() && targetHz > 0) targetHz else DEFAULT_HZ
            return (1000.0 / hz).toLong().coerceAtLeast(100L)
        }

        /** Empty request = all GNSS parameters; unknown / non-GNSS IDs are ignored. */
        internal fun requestedIds(ids: List<String>): Set<String> {
            val all = StandardParameters.GNSS_ALL.map { it.parameterId }
            return if (ids.isEmpty()) all.toSet() else ids.filter { it in all }.toSet()
        }

        /**
         * Maps one fix to an observation. Only fields the Location actually carries are
         * emitted; the rest of the requested IDs are reported as missing.
         * Returns null when nothing requested is present and nothing is missing.
         */
        /**
         * Issue #23: device wall clock at the fix, on the IMU's time base. A fix without an
         * elapsedRealtime stamp (0) or one stamped in the future is taken at delivery time
         * (still the device clock; never the GNSS clock).
         */
        internal fun capturedAtMs(fixElapsedNanos: Long, nowWallMs: Long, nowElapsedNanos: Long): Long =
            if (fixElapsedNanos <= 0L || fixElapsedNanos > nowElapsedNanos) nowWallMs
            else AndroidImuSource.toWallMs(fixElapsedNanos, nowWallMs, nowElapsedNanos)

        internal fun toObservation(location: Location, requested: Set<String>, capturedAtMs: Long): RawObservation? {
            val values = ArrayList<ParamValue>(9)
            val missing = ArrayList<MissingValue>(4)
            fun put(id: String, present: Boolean, v: () -> Double) {
                if (id !in requested) return
                val value = if (present) v() else Double.NaN
                if (present && value.isFinite()) values += ParamValue(id, value)
                else missing += MissingValue(id, "not_provided_by_fix")
            }
            put(StandardParameters.GNSS_LAT.parameterId, true) { location.latitude }
            put(StandardParameters.GNSS_LON.parameterId, true) { location.longitude }
            put(StandardParameters.GNSS_ALT.parameterId, location.hasAltitude()) { location.altitude }
            put(StandardParameters.GNSS_SPEED.parameterId, location.hasSpeed()) { location.speed.toDouble() }
            put(StandardParameters.GNSS_BEARING.parameterId, location.hasBearing()) { location.bearing.toDouble() }
            put(StandardParameters.GNSS_ACCURACY.parameterId, location.hasAccuracy()) { location.accuracy.toDouble() }
            // API 26+ (minSdk 26): accuracies the fix may or may not carry; absent ones are missing.
            put(StandardParameters.GNSS_VERTICAL_ACCURACY.parameterId, location.hasVerticalAccuracy()) {
                location.verticalAccuracyMeters.toDouble()
            }
            put(StandardParameters.GNSS_SPEED_ACCURACY.parameterId, location.hasSpeedAccuracy()) {
                location.speedAccuracyMetersPerSecond.toDouble()
            }
            put(StandardParameters.GNSS_BEARING_ACCURACY.parameterId, location.hasBearingAccuracy()) {
                location.bearingAccuracyDegrees.toDouble()
            }
            if (values.isEmpty() && missing.isEmpty()) return null
            return RawObservation(ChannelKind.GNSS, Provenance.MEASURED, capturedAtMs, values, missing)
        }
    }
}
