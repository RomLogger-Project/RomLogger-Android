package io.github.zawa356.romlogger.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.zawa356.romlogger.core.config.AcquisitionMode
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.display.PressureUnit
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SharedPrefsSettingsRepositoryTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test fun defaultsWhenEmpty() {
        assertEquals(AppSettings(), SharedPrefsSettingsRepository(ctx, "t_defaults").settings.value)
        assertEquals("monitor", SharedPrefsSettingsRepository(ctx, "t_defaults", "monitor").settings.value.activeDisplayPresetId)
    }

    @Test fun roundTripSurvivesNewInstance() {
        val repo = SharedPrefsSettingsRepository(ctx, "t_round")
        repo.update {
            it.copy(
                serverBaseUrl = "https://example.invalid:8443",
                deviceId = "00000000-0000-4000-8000-000000000001",
                vehicleId = "00000000-0000-4000-8000-000000000002",
                vehicleDisplayName = "合成車両",
                ackedRetentionDays = 3,
                maxAckedBytes = 1234L,
                minFreeBytesWarning = 99L,
                activeMeasurementProfileId = "engine",
                activeDisplayPresetId = "driving",
                remoteProfile = io.github.zawa356.romlogger.core.config.profile.MeasurementProfile(profileId = "remote.a", version = 1,
                    name = "Remote plan a", ecuParameters = listOf("ecu.P3", "ecu.E44"), ecuTargetHz = 0.0,
                    gnssEnabled = true, gnssHz = 1.0, imuEnabled = true, imuHz = 20.0),
                selectedEcuParameters = listOf("ecu.E12", "ecu.boost", "ecu.P104"),
                selectedDisplayParameters = listOf("ecu.boost"),
                selectedDisplayStyles = mapOf("ecu.boost" to "ANALOG", "ecu.E12" to "BAR"),
                pressureUnit = PressureUnit.PSI,
                acquisitionMode = AcquisitionMode.REAL_ECU_UNSUPPORTED,
                gnssHz = 2.0,
                imuHz = 50.0,
            )
        }
        val expected = repo.settings.value
        assertEquals(50.0, expected.imuHz, 0.0)
        assertEquals(expected, SharedPrefsSettingsRepository(ctx, "t_round").settings.value)
        repo.update { it.copy(serverBaseUrl = null) }
        assertEquals(null, SharedPrefsSettingsRepository(ctx, "t_round").settings.value.serverBaseUrl)
    }

    @Test fun corruptValuesFallBackToDefaults() {
        ctx.getSharedPreferences("t_corrupt", Context.MODE_PRIVATE).edit()
            .putString("acked_retention_days", "x").putString("acquisition_mode", "NOPE")
            .putString("gnss_hz", "NaN").putString("remote_measurement_profile", "{").commit()
        val s = SharedPrefsSettingsRepository(ctx, "t_corrupt").settings.value
        assertEquals(AppSettings().ackedRetentionDays, s.ackedRetentionDays)
        assertEquals(AcquisitionMode.MOCK, s.acquisitionMode)
        assertEquals(1.0, s.gnssHz, 0.0)
        assertEquals(null, s.remoteProfile)
    }
}
