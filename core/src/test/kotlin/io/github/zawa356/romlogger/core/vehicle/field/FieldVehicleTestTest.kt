package io.github.zawa356.romlogger.core.vehicle.field

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.LiveEcuGate
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSourceConfig
import io.github.zawa356.romlogger.core.vehicle.TestParams
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.openport.FakeOpenPortDevice
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S4-B field vehicle path with a SYNTHETIC OpenPort ([FakeOpenPortDevice]) and SYNTHETIC
 * SSM ECU. No real USB device, adapter or ECU is involved.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FieldVehicleTestTest {
    private val clock = ManualClock()
    private var ids = 0
    private val arming = FieldTestArming(clock) { "s${++ids}" }
    private val catalog = mapOf(TestParams.rpm.parameterId to TestParams.rpm, TestParams.coolant.parameterId to TestParams.coolant)
    private val request = AcquisitionRequest(listOf(TestParams.rpm.parameterId), FieldVehicleLimits.TARGET_HZ)
    private val fw = "main code version : 1.17.4877"

    private fun ok(
        params: List<String> = listOf(TestParams.rpm.parameterId),
        firmware: String? = fw,
    ) = FieldConfirmation(true, true, true, firmware, params, "sha256:def")

    private fun vehicle(mv: Int? = 12_600): FakeOpenPortDevice =
        FakeOpenPortDevice(clock, FakeVehicleTransport().also { TestParams.fill(it) }).also { it.batteryMillivolts = mv }

    private fun auth(): FieldVehicleAuthorization = assertIs<FieldTestArming.ArmResult.Armed>(arming.arm(ok())).authorization

    private class Probe(val next: () -> FakeOpenPortDevice) {
        val devices = mutableListOf<FakeOpenPortDevice>()
        var usbOpens = 0
        fun open(): FakeOpenPortDevice { usbOpens++; return next().also { devices += it } }
    }

    private fun TestScope.source(a: FieldVehicleAuthorization, probe: Probe) =
        SsmEcuSource(FieldVehicleTransportFactory(a, clock) { probe.open() }, catalog, backgroundScope, clock,
            SsmEcuSourceConfig(maxConsecutiveFailedCycles = 3, reconnectDelayMs = 500), Provenance.SYNTHETIC)

    // ---- arming --------------------------------------------------------------------------

    @Test fun startsDisarmedAndEveryConfirmationIsRequired() {
        assertEquals(FieldTestArming.State.DISARMED, arming.state)
        val bad = listOf(
            ok().copy(stationaryParked = false), ok().copy(ownerPresent = false), ok().copy(noOtherDiagnosticTool = false),
            ok(firmware = null), ok(firmware = "something else 2.0"), ok(params = emptyList()),
            ok(params = listOf("a", "b", "c")), ok().copy(definitionFingerprint = null),
        )
        for (c in bad) assertIs<FieldTestArming.ArmResult.Refused>(arming.arm(c), "$c")
        assertEquals(FieldTestArming.State.DISARMED, arming.state)
        assertNull(arming.current)
    }

    @Test fun acceptsBothKnownOwnerFirmwares() {
        assertTrue(FieldVehicleLimits.isAcceptedFirmware("main code version : 1.15.4340"))
        assertTrue(FieldVehicleLimits.isAcceptedFirmware("main code version : 1.17.4877"))
        assertFalse(FieldVehicleLimits.isAcceptedFirmware("main code version : 2.0.1"))
        assertFalse(FieldVehicleLimits.isAcceptedFirmware(""))
    }

    @Test fun oneSessionAtATimeAndDisarmRevokes() {
        val a = auth()
        assertEquals(FieldTestArming.State.ACTIVE, arming.state)
        assertIs<FieldTestArming.ArmResult.Refused>(arming.arm(ok()), "duplicate session")
        arming.disarm()
        assertTrue(a.isRevoked)
        assertEquals(FieldTestArming.State.DISARMED, arming.state)
        assertNotNull(a.claimOpen(clock.nowMs()))
        assertIs<FieldTestArming.ArmResult.Armed>(arming.arm(ok()))
    }

    @Test fun authorizationIsSingleUseAndExpires() {
        val a = auth()
        assertNull(a.claimOpen(clock.nowMs()))
        assertNotNull(a.claimOpen(clock.nowMs()), "second open refused")
        arming.disarm()
        val b = auth()
        clock.now += FieldVehicleLimits.ARM_TTL_MS + 1
        assertNotNull(b.claimOpen(clock.nowMs()), "expired")
    }

    // ---- open path -----------------------------------------------------------------------

    @Test fun readsTheVehicleOnceThroughTheAllowlistAndStopsCleanly() = runTest {
        val probe = Probe { vehicle() }
        val src = source(auth(), probe)
        val got = mutableListOf<RawObservation>()
        src.start(request) { got += it }
        runCurrent(); advanceTimeBy(3_000); runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertTrue(got.isNotEmpty() && got.all { it.values.isNotEmpty() })
        val d = probe.devices.single()
        assertTrue(d.lines.any { it.startsWith("ato") }, "${d.lines}")
        src.stop(); runCurrent()
        assertTrue(d.closed)
        assertEquals(1, probe.usbOpens)
    }

    @Test fun voltageOutsideTheVehicleWindowOrUnreadableIsRefusedBeforeTheChannelOpens() {
        for (mv in listOf<Int?>(130, 10_999, 15_501, null)) {
            arming.disarm()
            val d = vehicle(mv)
            val f = FieldVehicleTransportFactory(auth(), clock) { d }
            assertFailsWith<VehicleSafetyRefusedException> { f.open() }
            assertTrue(d.lines.none { it.startsWith("ato") || it.startsWith("att") }, "mv=$mv ${d.lines}")
            assertTrue(d.closed)
        }
    }

    @Test fun firmwareDifferentFromTheConfirmedAdapterIsRefused() {
        val d = vehicle().also { it.firmware = "main code version : 1.15.4340" }
        val f = FieldVehicleTransportFactory(auth(), clock) { d }
        assertFailsWith<VehicleSafetyRefusedException> { f.open() }
        assertTrue(d.lines.none { it.startsWith("ato") })
    }

    @Test fun lostLinkIsNotReconnectedAutomatically() = runTest {
        val probe = Probe { vehicle() }
        val src = source(auth(), probe)
        src.start(request) { }
        runCurrent(); advanceTimeBy(2_000); runCurrent()
        probe.devices.single().unplug()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertTrue(src.state.value.detail!!.contains("safety"), src.state.value.detail)
        assertEquals(1, probe.usbOpens, "no second USB open after the link was lost")
    }

    @Test fun silentEcuStopsAfterInitFailureWithoutReconnect() = runTest {
        val probe = Probe { FakeOpenPortDevice(clock, null).also { it.batteryMillivolts = 12_400 } }
        val src = source(auth(), probe)
        src.start(request) { }
        runCurrent(); advanceTimeBy(120_000); runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertEquals(1, probe.usbOpens)
    }

    @Test fun usbOpenFailureIsFinal() = runTest {
        var opens = 0
        val src = SsmEcuSource(FieldVehicleTransportFactory(auth(), clock) { opens++; throw IOException("no USB permission") },
            catalog, backgroundScope, clock, SsmEcuSourceConfig(reconnectDelayMs = 500), Provenance.SYNTHETIC)
        src.start(request) { }
        runCurrent(); advanceTimeBy(60_000); runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertEquals(1, opens)
    }

    @Test fun revokedBeforeOpenNeverTouchesUsb() {
        val a = auth()
        arming.disarm()
        var opens = 0
        val f = FieldVehicleTransportFactory(a, clock) { opens++; vehicle() }
        assertFailsWith<VehicleSafetyRefusedException> { f.open() }
        assertEquals(0, opens)
    }

    @Test fun nonReadOnlyFramesAreRefusedOnTheVehicleTransport() {
        val d = vehicle()
        val t = FieldVehicleTransportFactory(auth(), clock) { d }.open()
        val before = d.lines.count { it.startsWith("att") }
        // 0xB8 = SSM write-address; anything except 0xBF/0xA8 must be refused before the wire.
        val write = byteArrayOf(0x80.toByte(), 0x10, 0xF0.toByte(), 0x05, 0xB8.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00)
        assertFailsWith<IOException> { t.write(write, 100) }
        assertEquals(before, d.lines.count { it.startsWith("att") })
        t.close()
        assertTrue(SsmProtocol.MAX_ADDRESS > 0)
    }

    @Test fun revokedAuthorizationBlocksFurtherWritesOnAnOpenTransport() {
        val a = auth()
        val d = vehicle()
        val t = FieldVehicleTransportFactory(a, clock) { d }.open()
        arming.disarm()
        val before = d.lines.count { it.startsWith("att") }
        val init = byteArrayOf(0x80.toByte(), 0x10, 0xF0.toByte(), 0x01, 0xBF.toByte(), 0x40)
        assertFailsWith<IOException> { t.write(init, 100) }
        assertEquals(before, d.lines.count { it.startsWith("att") })
        t.close()
    }

    @Test fun remoteSwitchReopensOnceWithTicketButNeverForAFailureReconnect() {
        val a = auth()
        var opens = 0
        val first = FieldVehicleTransportFactory(a, clock) { opens++; vehicle() }
        first.open().close()
        assertFailsWith<VehicleSafetyRefusedException> { first.open() } // reconnect of the old source
        val ticket = assertNotNull(a.grantReopen())
        ticket.confirmPreviousLinkHealthy()
        val second = FieldVehicleTransportFactory(a, clock, reopenTicket = ticket) { opens++; vehicle() }
        second.open().close()
        assertFailsWith<VehicleSafetyRefusedException> { second.open() } // ticket is single use
        assertEquals(2, opens)
        arming.disarm()
        assertNull(a.grantReopen(), "no reopen after revoke")
        val stale = FieldVehicleTransportFactory(a, clock, reopenTicket = ticket) { opens++; vehicle() }
        assertFailsWith<VehicleSafetyRefusedException> { stale.open() }
        assertEquals(2, opens)
    }

    @Test fun reopenStillChecksVoltage() {
        val a = auth()
        FieldVehicleTransportFactory(a, clock) { vehicle() }.open().close()
        val d = vehicle(130)
        val ticket = assertNotNull(a.grantReopen()).also { it.confirmPreviousLinkHealthy() }
        assertFailsWith<VehicleSafetyRefusedException> { FieldVehicleTransportFactory(a, clock, reopenTicket = ticket) { d }.open() }
        assertTrue(d.lines.none { it.startsWith("ato") })
    }

    @Test fun reopenIsRefusedWhenThePreviousLinkWasNotConfirmedHealthy() {
        val a = auth()
        FieldVehicleTransportFactory(a, clock) { vehicle() }.open().close()
        var opens = 0
        // The switch found the old link already failed: the ticket is never activated.
        val ticket = assertNotNull(a.grantReopen())
        assertFailsWith<VehicleSafetyRefusedException> { FieldVehicleTransportFactory(a, clock, reopenTicket = ticket) { opens++; vehicle() }.open() }
        assertEquals(0, opens, "refused before USB is touched")
    }

    @Test fun restartAfterStopWaitsForThePreviousSessionsClose() {
        val a1 = auth()
        val old = FieldVehicleTransportFactory(a1, clock) { vehicle() }.open()
        arming.disarm() // stop pressed; the old source's close has not run yet
        val a2 = auth()
        var opens = 0
        val f2 = FieldVehicleTransportFactory(a2, clock, handoverMs = 50) { opens++; vehicle() }
        assertFailsWith<VehicleSafetyRefusedException> { f2.open() }
        assertEquals("link_handover", f2.lastFailedStep)
        assertEquals(0, opens)
        old.close()
        arming.disarm()
        FieldVehicleTransportFactory(auth(), clock, handoverMs = 50) { opens++; vehicle() }.open().close()
        assertEquals(1, opens)
    }

    @Test fun newLinkWaitsForThePreviousLinkToClose() {
        val a = auth()
        var opens = 0
        val old = FieldVehicleTransportFactory(a, clock) { opens++; vehicle() }.open()
        // Old transport still open (its async close has not run yet): the new source must not open the adapter.
        val t1 = assertNotNull(a.grantReopen()).also { it.confirmPreviousLinkHealthy() }
        val f1 = FieldVehicleTransportFactory(a, clock, reopenTicket = t1, handoverMs = 50) { opens++; vehicle() }
        assertFailsWith<VehicleSafetyRefusedException> { f1.open() }
        assertEquals("link_handover", f1.lastFailedStep)
        assertEquals(1, opens)
        // Once the old link is closed the hand-over succeeds (here with a fresh ticket of the same session).
        old.close()
        val t2 = assertNotNull(a.grantReopen()).also { it.confirmPreviousLinkHealthy() }
        FieldVehicleTransportFactory(a, clock, reopenTicket = t2, handoverMs = 50) { opens++; vehicle() }.open().close()
        assertEquals(2, opens)
        // A failed open (USB error) releases the link too.
        val t3 = assertNotNull(a.grantReopen()).also { it.confirmPreviousLinkHealthy() }
        assertFailsWith<VehicleSafetyRefusedException> { FieldVehicleTransportFactory(a, clock, reopenTicket = t3, handoverMs = 50) { throw IOException("gone") }.open() }
        val t4 = assertNotNull(a.grantReopen()).also { it.confirmPreviousLinkHealthy() }
        FieldVehicleTransportFactory(a, clock, reopenTicket = t4, handoverMs = 50) { vehicle() }.open().close()
    }

    @Test fun adapterOnlyPathKeepsTheS3Pin16Rule() {
        val s = OpenPortSession(vehicle(12_600), clock)
        assertFailsWith<IOException> { s.openSsmTransport() }
        assertEquals("open:vbatt_too_high", s.failedStep)
        s.close()
        assertFalse(LiveEcuGate.BUILD_ENABLED)
    }

    @Test fun onlyTheFieldBuildReferencesThisPackage() {
        val root = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
            .first { java.io.File(it, "settings.gradle.kts").exists() }
        val forbidden = listOf("app/src/main", "app/src/debug", "app/src/release", "app/src/standard").map { java.io.File(root, it) }
        val offenders = forbidden.filter { it.exists() }.flatMap { tree ->
            tree.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }
                .filter { f -> Regex("FieldTestArming|FieldVehicleAuthorization|FieldVehicleTransportFactory|openSsmTransportForVehicle|core\\.vehicle\\.field").containsMatchIn(f.readText()) }
                .map { it.path }.toList()
        }
        assertTrue(offenders.isEmpty(), offenders.joinToString("\n"))
        // Nothing persistent/remote feeds arming.
        val src = java.io.File(root, "core/src/main/kotlin/io/github/zawa356/romlogger/core/vehicle/field/FieldVehicleTest.kt").readText()
        assertFalse(Regex("SharedPreferences|getIntent|System\\.getenv|System\\.getProperty|RemoteConfig").containsMatchIn(src))
    }
}
