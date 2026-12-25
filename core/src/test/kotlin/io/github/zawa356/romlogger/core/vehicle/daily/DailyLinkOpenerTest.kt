package io.github.zawa356.romlogger.core.vehicle.daily

import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DailyLinkOpenerTest {
    private val clock = ManualClock()
    private val access = DailyVehicleAccess(DailySafetyAcknowledgement(InMemorySafetyAckStore(DailyVehicleLimits.SAFETY_ACK_VERSION)), clock) { "run" }
    private fun auth(trigger: RunStartTrigger = RunStartTrigger.MANUAL) =
        assertIs<DailyVehicleAccess.Result.Authorized>(access.authorizeRun(trigger, true)).authorization

    private class Fake : AutoCloseable { var closed = 0; override fun close() { closed++ } }

    @Test fun oneLinkAtATimeAndTheCheckIsExcluded() {
        val opener = DailyLinkOpener(auth(), handoverMs = 0)
        val a = opener.open { Fake() }
        assertNull(access.tryAcquireAdapter())
        assertFailsWith<VehicleSafetyRefusedException> { opener.open { Fake() } }
        a.close(); a.close()
        assertNotNull(access.tryAcquireAdapter()).invoke()
        assertNotNull(access.tryAcquireAdapter()).invoke() // released exactly once
    }

    @Test fun failedOpensUseTheBudgetOfAManualRunAndReleaseTheLink() {
        val opener = DailyLinkOpener(auth(), handoverMs = 0)
        repeat(1 + DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS) {
            assertEquals(DailyVehicleLimits.RECONNECT_BACKOFF_MS[(it - 1).coerceIn(0, 2)], opener.nextReconnectDelayMs())
            assertFailsWith<IOException> { opener.open<Fake> { throw IOException("x") } }
        }
        assertEquals(DailyVehicleLimits.RECONNECT_BACKOFF_MS.last(), opener.nextReconnectDelayMs())
        assertFailsWith<VehicleSafetyRefusedException> { opener.open { Fake() } }
        assertNotNull(access.tryAcquireAdapter()).invoke()
    }

    @Test fun revokedWhileOpeningClosesTheNewLink() {
        val opener = DailyLinkOpener(auth(), handoverMs = 0)
        val link = Fake()
        assertFailsWith<VehicleSafetyRefusedException> { opener.open { access.endRun(); link } }
        assertEquals(1, link.closed)
        assertFailsWith<VehicleSafetyRefusedException> { opener.open { Fake() } }
    }

    @Test fun aStopOpensNothingMoreButDoesNotRevokeYet() {
        val a = auth(RunStartTrigger.USB_ATTACH)
        val opener = DailyLinkOpener(a, handoverMs = 0)
        val link = Fake()
        assertFailsWith<VehicleSafetyRefusedException> { opener.open { a.beginStop(); link } }
        assertEquals(1, link.closed)
        assertTrue(a.isStopping && !a.isRevoked && !a.mayReconnect)
        assertFailsWith<VehicleSafetyRefusedException> { opener.open<Fake> { error("opened") } }
        assertTrue(a.acceptsFirmware("1") && a.acceptsFirmware("1") && !a.acceptsFirmware("2"))
    }

    @Test fun anAbsentAdapterCostsAnAutomaticRunNothing() {
        var present = true
        val a = auth(RunStartTrigger.USB_ATTACH)
        val opener = DailyLinkOpener(a, handoverMs = 0, adapterPresent = { present })
        opener.open { Fake() }.close()
        present = false
        repeat(20) { assertFailsWith<IOException> { opener.open { Fake() } } }
        assertEquals(DailyVehicleLimits.ADAPTER_ABSENT_POLL_MS, opener.nextReconnectDelayMs())
        assertEquals(0, a.totalReconnects)
        present = true
        opener.open { Fake() }.close()
        assertTrue(a.totalReconnects == 1)
    }
}
