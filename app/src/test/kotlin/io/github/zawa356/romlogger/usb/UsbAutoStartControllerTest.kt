package io.github.zawa356.romlogger.usb

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class UsbAutoStartControllerTest {
    private val grace = UsbAutoStartController.DEFAULT_DETACH_GRACE_MS

    /** Deterministic elapsedRealtime + timer: time only moves through [advance]. */
    private class FakeTimer {
        var now = 1_000_000L
        var at: Long? = null
        var fire: (() -> Unit)? = null
        var cancels = 0
        val timer = object : StopTimer {
            override fun schedule(atElapsedMs: Long, onFire: () -> Unit) { at = atElapsedMs; fire = onFire }
            override fun cancel() { cancels++; at = null; fire = null }
        }
        fun advance(ms: Long) {
            now += ms
            val a = at ?: return
            if (now >= a) { val f = fire; at = null; fire = null; f?.invoke() }
        }
        /** Simulates a wake-up before the deadline (e.g. the in-process fallback). */
        fun fireEarly() { fire?.invoke() }
    }

    private class Harness(
        scope: TestScope,
        enabled: Boolean = true,
        failStart: Boolean = false,
        persisted: Boolean = false,
        initialUsb: UsbAttachState = UsbAttachState.NONE,
        initialLogger: LoggerState = LoggerState.NOT_STARTED,
        /** A user stop of an earlier process. */
        stopped: Boolean = false,
    ) {
        var starts = 0
        var stops = 0
        var enabledFlag = enabled
        var userStopped = stopped
        var slept = 0L
        val persistedValues = mutableListOf<Boolean>()
        val t = FakeTimer()
        val usb = MutableStateFlow(initialUsb)
        val logger = MutableStateFlow(initialLogger)
        // backgroundScope: the collectors never complete; runTest cancels them at the end.
        val c = UsbAutoStartController(
            scope.backgroundScope,
            enabled = { enabledFlag },
            userStopped = { userStopped },
            start = { if (failStart) throw IllegalStateException("bg") else starts++ },
            stop = { stops++ },
            timer = t.timer,
            clock = { t.now },
            persistedStartedByUsb = persisted,
            persist = { persistedValues += it },
            clearUserStop = { userStopped = false },
            sleptMs = { slept },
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
        assertEquals(listOf(true), h.persistedValues)
        h.logger.value = LoggerState.STARTING; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        assertEquals(UsbAutoStartStatus.RunningByUsb, h.c.status.value)

        h.usb.value = UsbAttachState.NONE; runCurrent()
        assertEquals(UsbAutoStartStatus.StopPending(h.t.now + grace), h.c.status.value)
        h.t.advance(grace - 1)
        assertEquals(0, h.stops)
        h.t.advance(1)
        assertEquals(1, h.stops)
        assertEquals(UsbAutoStartStatus.Idle, h.c.status.value)
        assertEquals(listOf(true, false), h.persistedValues)
    }

    /** The owner's rule (2026-12-29): plugged in = recorded; a stop does not outlive the app it was made in. */
    @Test fun aStopOfAnEarlierProcessEndsWhenTheAppIsOpenedAttachedOrUpdated() = runTest {
        val occasions = listOf<(Harness) -> Unit>(
            { it.c.onAppShown(it.usb.value) }, { it.c.onAttachIntent(it.usb.value) }, { it.c.onAppUpdated(it.usb.value) })
        for (occasion in occasions) {
            val h = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED, stopped = true)
            runCurrent()
            occasion(h)
            assertEquals(1, h.starts)
            assertFalse(h.userStopped)
        }
        for (h in listOf(Harness(this), Harness(this, enabled = false, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED))) {
            h.c.onAppUpdated(h.usb.value)
            assertEquals("no adapter, or switched off", 0, h.starts)
        }
    }

    @Test fun afterAStopOnlyOpeningTheAppAnewStartsAgain() = runTest {
        val h = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        h.c.onAppShown(h.usb.value, opened = true)
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.userStopped = true
        h.logger.value = LoggerState.STOPPED; runCurrent()
        h.c.onAppShown(h.usb.value)
        assertEquals("back from another screen", 1, h.starts)
        h.c.onAppShown(h.usb.value, opened = true)
        assertEquals(2, h.starts)
    }

    @Test fun aRefusedStartIsTriedAgainAtTheNextOccasion() = runTest {
        val h = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        h.c.onAppShown(h.usb.value)
        h.c.onStartRefused()
        assertEquals(UsbAutoStartStatus.Idle, h.c.status.value)
        h.c.onAppShown(h.usb.value)
        assertEquals(2, h.starts)
    }

    @Test fun aRunAskedForRemotelyEndsWithTheAdapter() = runTest {
        val h = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        runCurrent()
        h.c.onRemoteStart()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        assertEquals(listOf(true), h.persistedValues)
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.advance(grace)
        assertEquals(1, h.stops)
    }

    @Test fun earlyWakeUpDoesNotStopBeforeDeadline() = runTest {
        val h = Harness(this)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.now += grace / 2
        h.t.fireEarly()
        assertEquals(0, h.stops)
        assertTrue(h.t.at != null) // re-armed for the rest
        h.t.advance(grace)
        assertEquals(1, h.stops)
    }

    @Test fun reattachWithinGraceKeepsTheSameRunAndStaleCallbackIsIgnored() = runTest {
        val h = Harness(this)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.usb.value = UsbAttachState.NONE; runCurrent()
        val staleFire = h.t.fire!!
        h.t.advance(grace / 2)
        h.usb.value = UsbAttachState.PERMISSION_PENDING; runCurrent()
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.t.now += grace * 2
        staleFire() // a late alarm of the cancelled schedule
        assertEquals(1, h.starts) // no second start
        assertEquals(0, h.stops)
        assertEquals(UsbAutoStartStatus.RunningByUsb, h.c.status.value)
    }

    @Test fun adapterBackWithoutPermissionThenUnpluggedStillStopsTheRun() = runTest {
        val h = Harness(this)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.usb.value = UsbAttachState.PERMISSION_PENDING; runCurrent() // the new attach overtook the old detach
        h.usb.value = UsbAttachState.PERMISSION_DENIED; runCurrent()
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.advance(grace)
        assertEquals(1, h.stops)
    }

    @Test fun manualRunIsNeverStoppedOrRestartedByUsb() = runTest {
        val h = Harness(this)
        h.logger.value = LoggerState.LOGGING; runCurrent() // started by the user
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        assertEquals(0, h.starts)
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.advance(grace * 2)
        assertEquals(0, h.stops)
        assertNull(h.t.at)
        assertEquals(UsbAutoStartStatus.Idle, h.c.status.value)
    }

    /** X10, 2027-01-02: started with the button, unplugged for 10 minutes, plugged in again: the ECU stayed unread. */
    @Test fun aRunStartedByHandIsResumedByAReplugLikeAnyOther() = runTest {
        val h = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        runCurrent()
        h.c.onManualStart()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        assertEquals("persisted before the service reads it: the link may wait for the adapter", listOf(true), h.persistedValues)
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.advance(grace)
        assertEquals(1, h.stops)
        h.logger.value = LoggerState.STOPPED; runCurrent()
        h.t.advance(10 * grace)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        assertEquals(1, h.starts)
    }

    @Test fun aRunStartedByHandWithAutoStartOffIsLeftAlone() = runTest {
        val h = Harness(this, enabled = false, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        runCurrent()
        h.c.onManualStart()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.advance(grace * 2)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        assertEquals(0, h.stops)
        assertEquals(0, h.starts)
    }

    @Test fun manualStartClearsUsbOwnership() = runTest {
        val h = Harness(this, persisted = true)
        h.c.onManualStart()
        assertEquals(listOf(false), h.persistedValues)
        h.logger.value = LoggerState.LOGGING; runCurrent()
        assertNull(h.t.at) // no adapter, but the run is manual: not stopped
    }

    /** Cranking the engine looks like a short glitch of the adapter. */
    @Test fun aReconnectEndsAUserStop() = runTest {
        val h = Harness(this)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.userStopped = true
        h.logger.value = LoggerState.STOPPED; runCurrent() // user pressed stop
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.advance(1_000)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.c.onAttachIntent(h.usb.value); runCurrent()
        assertEquals(2, h.starts)
        assertEquals(0, h.stops)
    }

    /** S10: the process often outlives the drive; yesterday's stop must not disable today's auto-start. */
    @Test fun nextDriveStartsAgainAfterAUserStop() = runTest {
        val h = Harness(this)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.userStopped = true
        h.logger.value = LoggerState.STOPPED; runCurrent()
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.advance(grace)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.c.onAttachIntent(h.usb.value); runCurrent()
        assertEquals(2, h.starts)
        assertFalse("the new drive's run is not a stopped run for the remote gate", h.userStopped)
    }

    /** S10: head unit slept past the grace deadline: the next drive never joins the old run. */
    @Test fun overdueStopEndsTheOldRunAndStartsANewOne() = runTest {
        val h = Harness(this)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.now += 10 * 3_600_000L // asleep: neither timer fired
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.c.onAttachIntent(h.usb.value); runCurrent()
        assertEquals(1, h.stops)
        assertEquals(2, h.starts)
        h.logger.value = LoggerState.STOPPED; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        assertEquals(UsbAutoStartStatus.RunningByUsb, h.c.status.value)
        // The new run is still USB-owned: a detach ends it after the grace time.
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.advance(grace); runCurrent()
        assertEquals(2, h.stops)
    }

    /** S10: an attach while our own stop is still in progress is not lost. */
    @Test fun attachWhileTheGraceStopIsRunningStartsTheNextRun() = runTest {
        val h = Harness(this)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.advance(grace); runCurrent()
        assertEquals(1, h.stops)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent() // session still LOGGING
        assertEquals(2, h.starts)
        h.logger.value = LoggerState.STOPPED; runCurrent()
        assertEquals(true, h.persistedValues.last())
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

    @Test fun alreadyAttachedAdapterAtBindIsBaselineNotAnAttach() = runTest {
        val h = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        runCurrent()
        assertEquals(0, h.starts)
    }

    /** Nobody presses start in the car: the adapter stays plugged in and the app comes up with the head unit. */
    @Test fun showingTheAppWithThePluggedAdapterStartsOnce() = runTest {
        val h = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        runCurrent()
        h.c.onAppShown(h.usb.value)
        assertEquals(1, h.starts)
        assertEquals(listOf(true), h.persistedValues) // an automatic run: stands by for the ECU
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.c.onAppShown(h.usb.value)
        assertEquals(1, h.starts)
        h.logger.value = LoggerState.ERROR; runCurrent()
        h.c.onAppShown(h.usb.value) // ended by an error, not by the user
        assertEquals(2, h.starts)
    }

    @Test fun showingTheAppStartsNothingWhenOffUnpluggedNotPermittedOrAlreadyStarted() = runTest {
        for (usb in listOf(UsbAttachState.NONE, UsbAttachState.PERMISSION_PENDING, UsbAttachState.PERMISSION_DENIED)) {
            val h = Harness(this, initialUsb = usb)
            h.c.onAppShown(usb)
            assertEquals(0, h.starts)
        }
        val off = Harness(this, enabled = false, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        off.c.onAppShown(off.usb.value)
        assertEquals(0, off.starts)
        val attached = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        attached.c.onAttachIntent(attached.usb.value)
        attached.c.onAppShown(attached.usb.value)
        assertEquals(1, attached.starts)
        val manual = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED, initialLogger = LoggerState.LOGGING)
        manual.c.onAppShown(manual.usb.value)
        assertEquals(0, manual.starts)
    }

    /** Ignition off: the head unit sleeps, the adapter may keep its power. */
    @Test fun aLongSleepEndsAUserStopAndAShortOneDoesNot() = runTest {
        val h = Harness(this)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.c.onAppShown(h.usb.value)
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.userStopped = true
        h.logger.value = LoggerState.STOPPED; runCurrent()
        fun wake(ms: Long) {
            h.slept += ms; h.t.advance(ms)
            h.c.onAppShown(h.usb.value)
        }
        wake(grace / 2)
        assertEquals(1, h.starts)
        wake(grace)
        assertEquals(2, h.starts)
        assertFalse(h.userStopped)
    }

    // --- PR #21 review P1: cold start by the attach intent of an already permitted adapter ---

    @Test fun coldStartByAttachIntentOfPermittedAdapterStartsOnce() = runTest {
        // AppGraph's scan adopted the permitted adapter, so "granted" is the bind baseline;
        // MainActivity then passes the explicit attach intent.
        val h = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        runCurrent()
        assertEquals(0, h.starts)
        h.c.onAttachIntent(h.usb.value); runCurrent()
        assertEquals(1, h.starts)
        assertEquals(listOf(true), h.persistedValues)
        assertEquals(UsbAutoStartStatus.RunningByUsb, h.c.status.value)
        h.logger.value = LoggerState.STARTING; runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        // It is a USB-started run: a detach stops it after the grace time.
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.advance(grace)
        assertEquals(1, h.stops)
    }

    @Test fun duplicateAttachIntentsStartOnlyOnce() = runTest {
        val h = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        runCurrent()
        h.c.onAttachIntent(h.usb.value); runCurrent()
        h.c.onAttachIntent(h.usb.value); runCurrent() // e.g. onNewIntent before the session reports STARTING
        assertEquals(1, h.starts)
        h.logger.value = LoggerState.STARTING; runCurrent()
        h.c.onAttachIntent(h.usb.value); runCurrent()
        h.logger.value = LoggerState.LOGGING; runCurrent()
        h.c.onAttachIntent(h.usb.value); runCurrent()
        assertEquals(1, h.starts)
    }

    @Test fun warmAttachWithPermissionThenIntentStartsOnce() = runTest {
        // Process alive: the attach handler goes NONE -> granted (transition) and MainActivity
        // also passes the intent; only one start may result.
        val h = Harness(this)
        runCurrent()
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.c.onAttachIntent(h.usb.value); runCurrent()
        assertEquals(1, h.starts)
    }

    @Test fun unpermittedAttachIntentWaitsForGrantThenStartsOnce() = runTest {
        val h = Harness(this)
        runCurrent()
        h.usb.value = UsbAttachState.PERMISSION_PENDING; runCurrent()
        h.c.onAttachIntent(h.usb.value); runCurrent()
        assertEquals(0, h.starts)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        assertEquals(1, h.starts)
        h.c.onAttachIntent(h.usb.value); runCurrent() // duplicate intent after the grant
        assertEquals(1, h.starts)
    }

    @Test fun deniedAttachIntentNeverStarts() = runTest {
        val h = Harness(this)
        runCurrent()
        h.usb.value = UsbAttachState.PERMISSION_DENIED; runCurrent()
        h.c.onAttachIntent(h.usb.value); runCurrent()
        assertEquals(0, h.starts)
    }

    @Test fun attachIntentDoesNotTouchAManualRun() = runTest {
        // Manual run active: the attach intent neither restarts nor takes ownership of it.
        val m = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED, initialLogger = LoggerState.LOGGING)
        runCurrent()
        m.c.onAttachIntent(m.usb.value); runCurrent()
        assertEquals(0, m.starts)
        m.usb.value = UsbAttachState.NONE; runCurrent()
        m.t.advance(grace * 2)
        assertEquals(0, m.stops)
        // Disabled auto-start also ignores the intent.
        val d = Harness(this, enabled = false, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        runCurrent()
        d.c.onAttachIntent(d.usb.value); runCurrent()
        assertEquals(0, d.starts)
    }

    @Test fun unreportedStartDoesNotBlockLaterAttach() = runTest {
        val h = Harness(this, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        runCurrent()
        h.c.onAttachIntent(h.usb.value); runCurrent()
        assertEquals(1, h.starts)
        // The service never reported STARTING (e.g. it failed). After the detach grace the
        // controller has given up the run, and the next attach may try again.
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.advance(grace)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        assertEquals(2, h.starts)
    }

    @Test fun stickyRestartWithoutAdapterStopsAfterGrace() = runTest {
        // Process died during a USB-started run; the service restarts it with no adapter.
        val h = Harness(this, persisted = true)
        runCurrent()
        h.logger.value = LoggerState.STARTING; runCurrent()
        assertTrue(h.c.status.value is UsbAutoStartStatus.StopPending)
        h.t.advance(grace)
        assertEquals(1, h.stops)
        assertEquals(listOf(false), h.persistedValues)
    }

    @Test fun stickyRestartWithAdapterKeepsRunning() = runTest {
        val h = Harness(this, persisted = true, initialUsb = UsbAttachState.ATTACHED_UNSUPPORTED)
        h.logger.value = LoggerState.LOGGING; runCurrent()
        assertEquals(UsbAutoStartStatus.RunningByUsb, h.c.status.value)
        assertNull(h.t.at)
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.t.advance(grace)
        assertEquals(1, h.stops)
    }

    @Test fun refusedStartIsReportedAndClearedOnDetach() = runTest {
        val h = Harness(this, failStart = true)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        assertEquals(UsbAutoStartStatus.StartFailed("IllegalStateException"), h.c.status.value)
        assertFalse(h.persistedValues.contains(true))
        h.usb.value = UsbAttachState.NONE; runCurrent()
        assertEquals(UsbAutoStartStatus.Idle, h.c.status.value)
        h.t.advance(grace * 2)
        assertEquals(0, h.stops)
    }

    @Test fun detachBeforeSessionReportsStartingStillStops() = runTest {
        val h = Harness(this)
        h.usb.value = UsbAttachState.ATTACHED_UNSUPPORTED; runCurrent()
        h.usb.value = UsbAttachState.NONE; runCurrent()
        h.logger.value = LoggerState.STARTING; runCurrent() // must not re-arm a second stop
        h.t.advance(grace)
        assertEquals(1, h.stops)
    }

    @Test fun statusTexts() {
        assertNull(usbStatusText(UsbAttachState.NONE, UsbAutoStartStatus.Idle, 0))
        assertEquals("USB接続 / 自動開始",
            usbStatusText(UsbAttachState.ATTACHED_UNSUPPORTED, UsbAutoStartStatus.RunningByUsb, 0))
        assertEquals("切断: 60秒後に停止", usbStatusText(UsbAttachState.NONE, UsbAutoStartStatus.StopPending(60_000), 0))
        assertEquals("切断: 1秒後に停止", usbStatusText(UsbAttachState.NONE, UsbAutoStartStatus.StopPending(60_000), 59_500))
        assertEquals("USB許可待ち", usbStatusText(UsbAttachState.PERMISSION_PENDING, UsbAutoStartStatus.Idle, 0))
    }
}
