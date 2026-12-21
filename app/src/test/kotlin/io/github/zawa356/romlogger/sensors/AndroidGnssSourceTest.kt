package io.github.zawa356.romlogger.sensors

import android.Manifest
import android.app.Application
import android.location.Location
import android.location.LocationManager
import androidx.test.core.app.ApplicationProvider
import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AndroidGnssSourceTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test fun permissionDeniedDoesNotThrowOrEmit() {
        shadowOf(app).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val got = mutableListOf<RawObservation>()
        val src = AndroidGnssSource(app)
        src.start(AcquisitionRequest(emptyList(), 1.0)) { got += it }
        assertEquals(SourceStatus.PERMISSION_DENIED, src.state.value.status)
        assertEquals(ChannelKind.GNSS, src.channel)
        assertEquals(Provenance.MEASURED, src.provenance)
        src.stop()
        assertEquals(SourceStatus.IDLE, src.state.value.status)
        assertTrue(got.isEmpty())
    }

    @Test fun grantedStartsWaitingForFixOrUnavailable() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val src = AndroidGnssSource(app)
        src.start(AcquisitionRequest(emptyList(), 1.0)) {}
        val s = src.state.value.status
        assertTrue("state=$s", s == SourceStatus.CONNECTING || s == SourceStatus.UNAVAILABLE)
        src.stop()
    }

    @Test fun missingFieldsAreOmittedNotFilled() {
        val loc = Location(LocationManager.GPS_PROVIDER).apply {
            latitude = 10.0; longitude = 20.0; time = 1_700_000_000_123L
            accuracy = 4.5f // no altitude / speed / bearing
        }
        val obs = AndroidGnssSource.toObservation(loc, AndroidGnssSource.requestedIds(emptyList()), 1_700_000_000_123L)!!
        assertEquals(1_700_000_000_123L, obs.capturedAtMs)
        assertEquals(Provenance.MEASURED, obs.provenance)
        assertEquals(setOf("gnss.latitude", "gnss.longitude", "gnss.horizontal_accuracy"), obs.values.map { it.parameterId }.toSet())
        assertEquals(
            setOf("gnss.altitude", "gnss.speed", "gnss.bearing", "gnss.vertical_accuracy", "gnss.speed_accuracy",
                "gnss.bearing_accuracy"),
            obs.missing.map { it.parameterId }.toSet(),
        )
    }

    @Test fun api26AccuraciesAreEmittedWhenPresent() {
        val loc = Location(LocationManager.GPS_PROVIDER).apply {
            latitude = 0.001; longitude = 0.002; time = 7L // synthetic point (open sea)
            verticalAccuracyMeters = 3.0f; speedAccuracyMetersPerSecond = 0.5f; bearingAccuracyDegrees = 12.0f
        }
        val obs = AndroidGnssSource.toObservation(loc, AndroidGnssSource.requestedIds(emptyList()), 7L)!!
        val byId = obs.values.associate { it.parameterId to it.value }
        assertEquals(3.0, byId.getValue("gnss.vertical_accuracy"), 1e-6)
        assertEquals(0.5, byId.getValue("gnss.speed_accuracy"), 1e-6)
        assertEquals(12.0, byId.getValue("gnss.bearing_accuracy"), 1e-6)
    }

    @Test fun requestFiltersParameters() {
        val loc = Location(LocationManager.GPS_PROVIDER).apply { latitude = 1.0; longitude = 2.0; speed = 3f; time = 5L }
        val obs = AndroidGnssSource.toObservation(loc, AndroidGnssSource.requestedIds(listOf("gnss.speed", "ecu.boost")), 5L)!!
        assertEquals(listOf("gnss.speed"), obs.values.map { it.parameterId })
        assertEquals(3.0, obs.values.single().value, 0.0)
        assertEquals(1000L, AndroidGnssSource.periodMs(1.0))
        assertEquals(1000L, AndroidGnssSource.periodMs(Double.NaN))
    }

    /**
     * Issue #23: GNSS captured_at uses the device clock (elapsedRealtime -> wall, the IMU rule),
     * not the GNSS fix time. Deterministic: the device clock is set 90 s ahead of the GNSS time.
     */
    @Test fun capturedAtUsesDeviceClockLikeImuEvenWhenGnssTimeDiffers() {
        val nowElapsed = 5_000_000_000L
        val deviceNowMs = 1_700_000_090_000L // device clock 90 s ahead of the fix's GNSS time
        val fixElapsed = nowElapsed - 300_000_000L // fix 300 ms ago on the monotonic clock
        val gnssAt = AndroidGnssSource.capturedAtMs(fixElapsed, deviceNowMs, nowElapsed)
        // An IMU event at the same elapsedRealtime maps to the same instant.
        assertEquals(AndroidImuSource.toWallMs(fixElapsed, deviceNowMs, nowElapsed), gnssAt)
        assertEquals(deviceNowMs - 300, gnssAt)
        val loc = Location(LocationManager.GPS_PROVIDER).apply {
            latitude = 0.001; longitude = 0.002; time = 1_700_000_000_000L; elapsedRealtimeNanos = fixElapsed
        }
        val obs = AndroidGnssSource.toObservation(loc, AndroidGnssSource.requestedIds(emptyList()), gnssAt)!!
        assertEquals(deviceNowMs - 300, obs.capturedAtMs)
        assertTrue("GNSS time must not be used", obs.capturedAtMs != loc.time)
    }

    @Test fun capturedAtFallsBackToDeviceDeliveryTimeWithoutElapsedStamp() {
        assertEquals(42_000L, AndroidGnssSource.capturedAtMs(0L, 42_000L, 9_000_000_000L))
        // A stamp after "now" (clock source mismatch) is not trusted: delivery time.
        assertEquals(42_000L, AndroidGnssSource.capturedAtMs(9_500_000_000L, 42_000L, 9_000_000_000L))
    }

    /** A wall-clock jump moves GNSS and IMU together (same base); their spacing is unchanged. */
    @Test fun wallClockJumpShiftsGnssAndImuTogether() {
        val fix = 1_000_000_000L; val imuEvent = 1_020_000_000L; val nowElapsed = 1_100_000_000L
        for (wall in listOf(10_000L, 10_000L + 3_600_000L)) { // before / after a +1 h jump
            val g = AndroidGnssSource.capturedAtMs(fix, wall, nowElapsed)
            val i = AndroidImuSource.toWallMs(imuEvent, wall, nowElapsed)
            assertEquals(20L, i - g)
        }
    }
}
