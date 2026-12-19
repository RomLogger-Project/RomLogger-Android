package io.github.zawa356.romlogger.service

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MeasurementServiceTest {
    @Test fun foregroundTypeBitmaskPerApiAndPermission() {
        assertEquals(0, MeasurementService.foregroundTypes(28, true))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, MeasurementService.foregroundTypes(34, false))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            MeasurementService.foregroundTypes(35, true),
        )
    }
}
