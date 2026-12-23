package io.github.zawa356.romlogger.core.vehicle.daily

import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.TestParams
import io.github.zawa356.romlogger.core.vehicle.openport.FakeOpenPortDevice
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** rc.3 on the car: after unplug and replug the ECU was read, but the settings still asked for an adapter check. SYNTHETIC adapter. */
class IdentifiedAdapterTest {
    private val clock = ManualClock()
    private val access = DailyVehicleAccess(DailySafetyAcknowledgement(InMemorySafetyAckStore(1)), clock) { "r" }

    private fun device(mv: Int?) = FakeOpenPortDevice(clock, FakeVehicleTransport().also { TestParams.fill(it) }).also { it.batteryMillivolts = mv }
    private fun authorize(trigger: RunStartTrigger) =
        assertIs<DailyVehicleAccess.Result.Authorized>(access.authorizeRun(trigger, true)).authorization

    @Test fun unplugReplugRecoverStopAndManualRestart() {
        val blocker = { attached: String?, known: IdentifiedAdapter? -> adapterStartBlocker(attached, permitted = true, known) }
        var plugged: String? = "usb/4"
        val auto = DailyVehicleTransportFactory(authorize(RunStartTrigger.USB_ATTACH), clock, adapterPresent = { plugged != null }) { device(14_300) }
        val first = auto.open()
        var known = assertNotNull(auto.identified("usb/4"))
        assertNull(blocker(plugged, known))

        plugged = null
        first.close()
        assertEquals("OpenPort が接続されていません", blocker(plugged, known))
        assertFailsWith<IOException> { auto.open() }
        assertNull(auto.identified("usb/4"), "an open that never reached the adapter proves nothing about it")

        plugged = "usb/5"
        val second = auto.open()
        known = assertNotNull(auto.identified("usb/5"))
        assertTrue(known.ok)
        assertTrue(known.line.endsWith("14.3 V"), known.line)

        second.close()
        access.endRun() // the owner stops the recording
        assertNull(blocker(plugged, known))
        val manual = DailyVehicleTransportFactory(authorize(RunStartTrigger.MANUAL), clock) { device(14_300) }
        manual.open().close()
        assertNotNull(manual.identified("usb/5"))
    }

    @Test fun everyStartIdentifiesTheAdapterSoAMissingCheckBlocksNothing() {
        assertNull(adapterStartBlocker("usb/5", permitted = true, known = null))
        assertEquals("OpenPort の USB 使用許可がありません", adapterStartBlocker("usb/5", permitted = false, known = null))
        val other = IdentifiedAdapter("usb/4", "unknown firmware", 14_000)
        assertNull(adapterStartBlocker("usb/5", permitted = true, known = other), "the result of another attachment does not count")
    }

    @Test fun whatWasReadIsShownAlsoWhenTheOpenIsRefused() {
        val f = DailyVehicleTransportFactory(authorize(RunStartTrigger.USB_ATTACH), clock) { device(10_400) }
        assertFailsWith<IOException> { f.open() }
        val known = assertNotNull(f.identified("usb/5"))
        assertFalse(known.ok)
        assertTrue(known.line.contains("10.4 V（車両電圧"), known.line)
        assertEquals("車両電圧が範囲外です（11.0〜15.5 V）", adapterStartBlocker("usb/5", permitted = true, known))
        val unreadable = IdentifiedAdapter("usb/5", "x", null)
        assertTrue(unreadable.line.contains("電圧読取不可（対応外のファームウェア）"), unreadable.line)
    }
}
