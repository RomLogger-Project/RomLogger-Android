package io.github.zawa356.romlogger.core.config.validation

import io.github.zawa356.romlogger.core.config.AcquisitionMode
import io.github.zawa356.romlogger.core.config.AppSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsValidatorTest {
    private val v = SettingsValidator()

    @Test fun defaultsAreValid() {
        assertTrue(v.validate(AppSettings()).isValid)
    }

    @Test fun serverUrlRules() {
        for (ok in listOf("https://example.invalid", "https://example.invalid:8443", "https://example.invalid/agent/",
                "http://localhost:8080", "http://127.0.0.1:9000", "http://[::1]:8000", "HTTPS://Example.invalid")) {
            assertNull(v.serverUrlProblem(ok), ok)
        }
        for (bad in listOf("", "http://example.invalid", "http://10.0.2.2:8000", "ftp://example.invalid",
                "https://user:pw@example.invalid", "https://example.invalid/?token=x", "https://example.invalid/#f",
                "https://", "example.invalid", "https://exa mple.invalid", "https://example.invalid/../x",
                "javascript:alert(1)", "https://example.invalid:99999", "http://127.0.0.1.example.invalid",
                "https://example.invalid/\nx", "file:///etc/passwd")) {
            assertNotNull(v.serverUrlProblem(bad), bad)
        }
    }

    @Test fun reportsAllProblems() {
        val s = AppSettings(
            serverBaseUrl = "http://example.invalid",
            deviceId = "not-a-uuid",
            vehicleId = "6F9619FF-8B86-D011-B42D-00C04FC964FF",
            ackedRetentionDays = 0,
            maxAckedBytes = 1,
            minFreeBytesWarning = -1,
            gnssHz = 0.0,
            imuHz = Double.NaN,
            activeMeasurementProfileId = "../etc",
            activeDisplayPresetId = "",
            acquisitionMode = AcquisitionMode.REAL_ECU_UNSUPPORTED,
        )
        val fields = v.validate(s).issues.map { it.field }.toSet()
        assertEquals(setOf("serverBaseUrl", "deviceId", "vehicleId", "ackedRetentionDays", "maxAckedBytes",
            "minFreeBytesWarning", "gnssHz", "imuHz", "activeMeasurementProfileId", "activeDisplayPresetId",
            "acquisitionMode"), fields)
    }

    @Test fun boundaries() {
        val ok = AppSettings(deviceId = "123e4567-e89b-42d3-a456-426614174000", vehicleId = null,
            ackedRetentionDays = 365, gnssHz = 10.0, imuHz = 1.0)
        assertTrue(v.validate(ok).isValid, v.validate(ok).issues.toString())
        assertTrue(!v.validate(ok.copy(ackedRetentionDays = 366)).isValid)
        assertTrue(v.validate(ok.copy(ackedRetentionDays = 1)).isValid)
        assertTrue(!v.validate(ok.copy(imuHz = 100.5)).isValid)
    }

    @Test fun deviceSensorModeIsRejectedUnlessExplicitlyAllowed() {
        val real = AppSettings(acquisitionMode = AcquisitionMode.REAL_ECU_UNSUPPORTED)
        assertEquals(listOf(SettingsValidator.UNSUPPORTED_MODE), v.validate(real).issues.map { it.code })
        val debug = SettingsValidator(allowDeviceSensorMode = true)
        assertTrue(debug.validate(real).isValid, debug.validate(real).issues.toString())
        assertTrue(debug.validate(AppSettings()).isValid)
    }
}
