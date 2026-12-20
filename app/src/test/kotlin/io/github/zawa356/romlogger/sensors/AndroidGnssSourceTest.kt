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
        val obs = AndroidGnssSource.toObservation(loc, AndroidGnssSource.requestedIds(emptyList()))!!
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
        val obs = AndroidGnssSource.toObservation(loc, AndroidGnssSource.requestedIds(emptyList()))!!
        val byId = obs.values.associate { it.parameterId to it.value }
        assertEquals(3.0, byId.getValue("gnss.vertical_accuracy"), 1e-6)
        assertEquals(0.5, byId.getValue("gnss.speed_accuracy"), 1e-6)
        assertEquals(12.0, byId.getValue("gnss.bearing_accuracy"), 1e-6)
    }

    @Test fun requestFiltersParameters() {
        val loc = Location(LocationManager.GPS_PROVIDER).apply { latitude = 1.0; longitude = 2.0; speed = 3f; time = 5L }
        val obs = AndroidGnssSource.toObservation(loc, AndroidGnssSource.requestedIds(listOf("gnss.speed", "ecu.boost")))!!
        assertEquals(listOf("gnss.speed"), obs.values.map { it.parameterId })
        assertEquals(3.0, obs.values.single().value, 0.0)
        assertEquals(1000L, AndroidGnssSource.periodMs(1.0))
        assertEquals(1000L, AndroidGnssSource.periodMs(Double.NaN))
    }
}
