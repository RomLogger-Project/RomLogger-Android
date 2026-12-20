package io.github.zawa356.romlogger.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.test.core.app.ApplicationProvider
import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
class AndroidImuSourceTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test fun noSensorsIsUnavailableWithoutThrowing() {
        val src = AndroidImuSource(ctx)
        src.start(AcquisitionRequest(emptyList(), 20.0)) {}
        assertEquals(SourceStatus.UNAVAILABLE, src.state.value.status)
        assertEquals(SourceStatus.UNAVAILABLE, src.accelerometerStatus.value)
        assertEquals(SourceStatus.UNAVAILABLE, src.gyroscopeStatus.value)
        assertEquals(ChannelKind.IMU, src.channel)
        assertEquals(Provenance.MEASURED, src.provenance)
        src.stop()
    }

    @Test fun missingGyroOnlyAffectsGyroPart() {
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        shadowOf(sm).addSensor(ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER))
        val src = AndroidImuSource(ctx)
        src.start(AcquisitionRequest(emptyList(), 20.0)) {}
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertTrue(src.state.value.detail!!.contains("gyroscope"))
        assertEquals(SourceStatus.UNAVAILABLE, src.gyroscopeStatus.value)
        assertEquals(SourceStatus.CONNECTING, src.accelerometerStatus.value)
        src.stop()
        assertEquals(SourceStatus.IDLE, src.state.value.status)
    }

    @Test fun rateLimiterKeepsTargetRatePerSensor() {
        val lim = AndroidImuSource.RateLimiter(AndroidImuSource.minIntervalNanos(20.0))
        assertTrue(lim.accept(1, 0L))
        assertFalse(lim.accept(1, 10_000_000L))   // 10 ms later: dropped
        assertTrue(lim.accept(4, 10_000_000L))    // other sensor independent
        assertTrue(lim.accept(1, 49_000_000L))    // within 5 % tolerance of 50 ms
        assertEquals(50_000, AndroidImuSource.samplingPeriodUs(20.0))
        assertEquals(5_000, AndroidImuSource.samplingPeriodUs(1000.0)) // capped at 200 Hz
    }

    @Test fun timestampConversionAndNonFiniteOmitted() {
        // Event 250 ms before "now" on the elapsed clock.
        assertEquals(9_750L, AndroidImuSource.toWallMs(1_750_000_000L, 10_000L, 2_000_000_000L))
        val req = AndroidImuSource.requestedIds(emptyList())
        val obs = AndroidImuSource.toObservation(AndroidImuSource.ACC_IDS, floatArrayOf(1f, Float.NaN, 9.8f), req, 42L)!!
        assertEquals(listOf("imu.accel_x", "imu.accel_z"), obs.values.map { it.parameterId })
        assertEquals(42L, obs.capturedAtMs)
        assertNull(AndroidImuSource.toObservation(AndroidImuSource.GYRO_IDS, floatArrayOf(1f, 2f, 3f), setOf("imu.accel_x"), 0L))
    }
}
