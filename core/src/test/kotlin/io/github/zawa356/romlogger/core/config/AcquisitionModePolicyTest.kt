package io.github.zawa356.romlogger.core.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AcquisitionModePolicyTest {
    @Test fun deviceSensorModeFallsBackToMockWhenNotAllowed() {
        // Release builds: a persisted REAL_ECU_UNSUPPORTED never reaches real sensors.
        assertEquals(AcquisitionMode.MOCK, AcquisitionModePolicy.effective(AcquisitionMode.REAL_ECU_UNSUPPORTED, deviceSensorModeAllowed = false))
        assertEquals(AcquisitionMode.MOCK, AcquisitionModePolicy.effective(AcquisitionMode.MOCK, deviceSensorModeAllowed = false))
    }

    @Test fun allowedBuildsUseTheStoredMode() {
        assertEquals(AcquisitionMode.REAL_ECU_UNSUPPORTED, AcquisitionModePolicy.effective(AcquisitionMode.REAL_ECU_UNSUPPORTED, deviceSensorModeAllowed = true))
        assertEquals(AcquisitionMode.MOCK, AcquisitionModePolicy.effective(AcquisitionMode.MOCK, deviceSensorModeAllowed = true))
    }

    @Test fun onlyMockProducesSyntheticGnss() {
        assertTrue(AcquisitionModePolicy.syntheticGnss(AcquisitionMode.MOCK))
        assertFalse(AcquisitionModePolicy.syntheticGnss(AcquisitionMode.REAL_ECU_UNSUPPORTED))
    }
}
