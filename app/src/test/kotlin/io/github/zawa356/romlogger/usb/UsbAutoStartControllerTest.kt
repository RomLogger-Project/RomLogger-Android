package io.github.zawa356.romlogger.usb

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class UsbAutoStartControllerTest {
    private val grace = UsbAutoStartController.DEFAULT_DETACH_GRACE_MS

    private class Harness(scope: TestScope, enabled: Boolean = true, failStart: Boolean = false) {
        var starts = 0
        var stops = 0
        var enabledFlag = enabled
        val usb = MutableStateFlow(UsbAttachState.NONE)
        val logger = MutableStateFlow(LoggerState.NOT_STARTED)
        // backgroundScope: the collectors never complete; runTest cancels them at the end.
        val c = UsbAutoStartController(
            scope.backgroundScope,
            enabled = { enabledFlag },
            start = { if (failStart) throw IllegalStateException("bg") else starts++ },
            stop = { stops++ },
            clock = { scope.testScheduler.currentTime },
        )
        init { c.bind(usb, logger) }
    }

    @Test fun grantStartsOnceAndDetachStopsAfterGrace() = runTest {
        val h = Harness(this)
        runCurrent()
        h.usb.value = UsbAttachState.PERMISSION_PENDING; runCurrent()
        assertEquals(0, h.starts)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        assertEquals(1, h.starts)
        h.logger.value = LoggerState.STARTING; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        assertEquals(UsbAutoStartStatus.RunningByUsb, h.c.status.value)

        h.usb.value = UsbAttachState.NONE; runCurrent()
        assertTrue(h.c.status.value is UsbAutoStartStatus.StopPending)
        advanceTimeBy(grace - 1); runCurrent()
        assertEquals(0, h.stops)
        advanceTimeBy(2); runCurrent()
        assertEquals(1, h.stops)
        assertEquals(UsbAutoStartStatus.Idle, h.c.status.value)
    }

    @Test fun reattachWithinGraceKeepsTheSameRun() = runTest {
        val h = Harness(this)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.usb.value = UsbAttachState.NONE; runCurrent()
        advanceTimeBy(grace / 2); runCurrent()
        h.usb.value = UsbAttachState.PERMISSION_PENDING; runCurrent()
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        advanceTimeBy(grace * 2); runCurrent()
        assertEquals(1, h.starts) // no second start
        assertEquals(0, h.stops)
        assertEquals(UsbAutoStartStatus.RunningByUsb, h.c.status.value)
    }

    @Test fun manualRunIsNeverStoppedOrRestartedByUsb() = runTest {
        val h = Harness(this)
        h.logger.value = LoggerState.LOGGING; runCurrent() // started by the user
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        assertEquals(0, h.starts)
        h.usb.value = UsbAttachState.NONE; runCurrent()
        advanceTimeBy(grace * 2); runCurrent()
        assertEquals(0, h.stops)
        assertEquals(UsbAutoStartStatus.Idle, h.c.status.value)
    }

    @Test fun userStopIsNotUndoneWhileAttached() = runTest {
        val h = Harness(this)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.logger.value = LoggerState.STOPPED; runCurrent() // user pressed stop
        advanceTimeBy(grace * 2); runCurrent()
        assertEquals(1, h.starts)
        // A later detach must not issue a stop for a run that no longer exists.
        h.usb.value = UsbAttachState.NONE; runCurrent()
        advanceTimeBy(grace * 2); runCurrent()
        assertEquals(0, h.stops)
        // A fresh attach is a new intent to log.
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        assertEquals(2, h.starts)
    }

    @Test fun disabledOrDeniedNeverStarts() = runTest {
        val h = Harness(this, enabled = false)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        assertEquals(0, h.starts)
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.enabledFlag = true
        h.usb.value = UsbAttachState.PERMISSION_DENIED; runCurrent()
        assertEquals(0, h.starts)
    }

    @Test fun refusedStartIsReportedAndClearedOnDetach() = runTest {
        val h = Harness(this, failStart = true)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        assertEquals(UsbAutoStartStatus.StartFailed("IllegalStateException"), h.c.status.value)
        h.usb.value = UsbAttachState.NONE; runCurrent()
        assertEquals(UsbAutoStartStatus.Idle, h.c.status.value)
        advanceTimeBy(grace * 2); runCurrent()
        assertEquals(0, h.stops)
    }

    @Test fun detachBeforeSessionReportsStartingStillStops() = runTest {
        val h = Harness(this)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.usb.value = UsbAttachState.NONE; runCurrent()
        advanceTimeBy(grace + 1); runCurrent()
        assertEquals(1, h.stops)
    }

    @Test fun statusTexts() {
        assertNull(usbStatusText(UsbAttachState.NONE, UsbAutoStartStatus.Idle, 0))
        assertEquals("USB接続（通信未対応） / 自動開始",
            usbStatusText(UsbAttachState.ATTACHED_UNSUPPORTED, UsbAutoStartStatus.RunningByUsb, 0))
        assertEquals("切断: 60秒後に停止", usbStatusText(UsbAttachState.NONE, UsbAutoStartStatus.StopPending(60_000), 0))
        assertEquals("切断: 1秒後に停止", usbStatusText(UsbAttachState.NONE, UsbAutoStartStatus.StopPending(60_000), 59_500))
        assertEquals("USB許可待ち", usbStatusText(UsbAttachState.PERMISSION_PENDING, UsbAutoStartStatus.Idle, 0))
    }
}
