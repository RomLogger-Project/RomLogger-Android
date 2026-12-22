package io.github.zawa356.romlogger.service

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MeasurementServiceTest {
    /** S10: stop in the notification counts as a user stop; the app's own (USB grace) stop does not. */
    @Test fun notificationStopIsAUserStop() {
        val app = org.robolectric.RuntimeEnvironment.getApplication() as io.github.zawa356.romlogger.RomLoggerApplication
        val service = org.robolectric.Robolectric.buildService(MeasurementService::class.java).create().get()
        service.onStartCommand(MeasurementService.stopIntent(app), 0, 1)
        assertEquals(false, app.graph.loggingStoppedByUser)
        service.onStartCommand(MeasurementService.stopIntent(app).setAction(MeasurementService.ACTION_USER_STOP), 0, 2)
        assertEquals(true, app.graph.loggingStoppedByUser)
    }

    @Test fun foregroundTypeBitmaskPerApiAndPermission() {
        assertEquals(0, MeasurementService.foregroundTypes(28, true))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, MeasurementService.foregroundTypes(34, false))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            MeasurementService.foregroundTypes(35, true),
        )
    }
}
