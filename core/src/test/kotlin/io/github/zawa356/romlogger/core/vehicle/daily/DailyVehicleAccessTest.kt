package io.github.zawa356.romlogger.core.vehicle.daily

import io.github.zawa356.romlogger.core.vehicle.ssm.SsmRequests
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSourceConfig
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.TestParams
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.openport.FakeOpenPortDevice
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import io.github.zawa356.romlogger.core.diagnostics.DiagIssue
import io.github.zawa356.romlogger.core.diagnostics.adapterIssueOfOpenFailure
import io.github.zawa356.romlogger.core.diagnostics.ecuIssueOf
import io.github.zawa356.romlogger.core.vehicle.EcuLinkFailure
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmErrorKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S6 daily vehicle access with a SYNTHETIC OpenPort ([FakeOpenPortDevice]) and SYNTHETIC SSM ECU.
 * No real USB device, adapter or ECU is involved.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DailyVehicleAccessTest {
    private val clock = ManualClock()
    private var ids = 0
    private val store = InMemorySafetyAckStore()
    private val access = DailyVehicleAccess(DailySafetyAcknowledgement(store), clock) { "r${++ids}" }
    private val catalog = mapOf(TestParams.rpm.parameterId to TestParams.rpm, TestParams.coolant.parameterId to TestParams.coolant)
    private val request = AcquisitionRequest(listOf(TestParams.rpm.parameterId), 2.0)

    private fun vehicle(mv: Int? = 12_600): FakeOpenPortDevice =
        FakeOpenPortDevice(clock, FakeVehicleTransport().also { TestParams.fill(it) }).also { it.batteryMillivolts = mv }

    private fun auth(trigger: RunStartTrigger = RunStartTrigger.MANUAL, auto: Boolean = false): DailyRunAuthorization {
        access.acknowledgement.set(true)
        return assertIs<DailyVehicleAccess.Result.Authorized>(access.authorizeRun(trigger, auto)).authorization
    }

    private class Probe(val next: () -> FakeOpenPortDevice) {
        val devices = mutableListOf<FakeOpenPortDevice>()
        var usbOpens = 0
        fun open(): FakeOpenPortDevice { usbOpens++; return next().also { devices += it } }
    }

    private fun TestScope.source(f: DailyVehicleTransportFactory, map: Map<String, SsmParameterAddress> = catalog) =
        SsmEcuSource(f, map, backgroundScope, clock,
            SsmEcuSourceConfig(maxConsecutiveFailedCycles = 3, reconnectDelaysMs = DailyVehicleLimits.RECONNECT_BACKOFF_MS),
            Provenance.SYNTHETIC)

    // ---- acknowledgement / authorization ------------------------------------------------

    @Test fun acknowledgementIsPersistedAndVersioned() {
        val ack = DailySafetyAcknowledgement(store)
        assertFalse(ack.isAcknowledged)
        assertTrue(ack.set(true))
        assertEquals(DailyVehicleLimits.SAFETY_ACK_VERSION, store.readAcknowledgedVersion())
        assertTrue(DailySafetyAcknowledgement(store).isAcknowledged, "survives a new instance (restart)")
        assertFalse(DailySafetyAcknowledgement(store, currentVersion = DailyVehicleLimits.SAFETY_ACK_VERSION + 1).isAcknowledged,
            "an older acknowledgement does not count for new conditions")
        ack.set(false)
        assertFalse(ack.isAcknowledged)
    }

    @Test fun failedAcknowledgementWriteIsNotInEffect() {
        val broken = object : SafetyAckStore {
            override fun readAcknowledgedVersion(): Int? = null
            override fun writeAcknowledgedVersion(version: Int?): Boolean = false
        }
        val ack = DailySafetyAcknowledgement(broken)
        assertFalse(ack.set(true))
        assertFalse(ack.isAcknowledged)
    }

    @Test fun runNeedsAcknowledgementAndAutomaticStartsNeedTheAutoStartSwitch() {
        assertIs<DailyVehicleAccess.Result.Refused>(access.authorizeRun(RunStartTrigger.MANUAL, true))
        assertIs<DailyVehicleAccess.Result.Refused>(access.authorizeRun(RunStartTrigger.REMOTE_REQUEST, true))
        access.acknowledgement.set(true)
        assertIs<DailyVehicleAccess.Result.Authorized>(access.authorizeRun(RunStartTrigger.MANUAL, false))
        assertTrue(assertIs<DailyVehicleAccess.Result.Authorized>(access.authorizeRun(RunStartTrigger.REMOTE_REQUEST, false)).authorization.automatic)
        assertIs<DailyVehicleAccess.Result.Refused>(access.authorizeRun(RunStartTrigger.USB_ATTACH, false))
        assertIs<DailyVehicleAccess.Result.Refused>(access.authorizeRun(RunStartTrigger.PROCESS_RESTART, false))
        assertIs<DailyVehicleAccess.Result.Authorized>(access.authorizeRun(RunStartTrigger.USB_ATTACH, true))
        assertIs<DailyVehicleAccess.Result.Authorized>(access.authorizeRun(RunStartTrigger.PROCESS_RESTART, true))
    }

    @Test fun newRunAndEndRunRevokeThePreviousAuthorization() {
        val a = auth()
        val b = auth()
        assertTrue(a.isRevoked)
        assertFalse(b.isRevoked)
        access.endRun()
        assertTrue(b.isRevoked)
        assertNull(access.current)
        var opens = 0
        assertFailsWith<VehicleSafetyRefusedException> { DailyVehicleTransportFactory(b, clock) { opens++; vehicle() }.open() }
        assertEquals(0, opens, "revoked: USB never touched")
    }

    // ---- open path -----------------------------------------------------------------------

    @Test fun readsTheVehicleThroughTheAllowlistAndClosesCleanly() = runTest {
        val probe = Probe { vehicle() }
        val src = source(DailyVehicleTransportFactory(auth(), clock) { probe.open() })
        val got = mutableListOf<RawObservation>()
        src.start(request) { got += it }
        runCurrent(); advanceTimeBy(3_000); runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertTrue(got.isNotEmpty() && got.all { it.values.isNotEmpty() })
        src.stop(); runCurrent()
        assertTrue(probe.devices.single().closed)
        assertEquals(1, probe.usbOpens)
    }

    @Test fun voltageOutsideTheVehicleWindowIsFinalAndNeverOpensTheChannel() {
        for (mv in listOf<Int?>(130, 10_999, 15_501, null)) {
            val d = vehicle(mv)
            val f = DailyVehicleTransportFactory(auth(), clock) { d }
            assertFailsWith<VehicleSafetyRefusedException> { f.open() }
            assertTrue(d.lines.none { it.startsWith("ato") || it.startsWith("att") }, "mv=$mv ${d.lines}")
            assertTrue(d.closed)
        }
    }

    @Test fun unacceptedFirmwareOrADifferentAdapterIsRefused() {
        val d = vehicle().also { it.firmware = "main code version : 2.0.1" }
        assertFailsWith<VehicleSafetyRefusedException> { DailyVehicleTransportFactory(auth(), clock) { d }.open() }
        assertTrue(d.lines.none { it.startsWith("ato") })

        val a = auth()
        val f = DailyVehicleTransportFactory(a, clock) { vehicle() }
        f.open().close()
        val other = vehicle().also { it.firmware = "main code version : 1.15.4340" }
        val f2 = DailyVehicleTransportFactory(a, clock) { other }
        f.open().close() // reconnect with the same adapter is fine
        assertFailsWith<VehicleSafetyRefusedException> {
            DailyVehicleTransportFactory(a, clock, switchTicket = a.grantSwitch()!!.also { it.confirmPreviousLinkHealthy() }) { other }.open()
        }
        assertTrue(other.lines.none { it.startsWith("ato") })
        assertNotNull(f2)
    }

    @Test fun lostLinkReconnectsAtMostThreeTimesWithBackoffThenStopsInError() = runTest {
        val probe = Probe { vehicle().also { it.disconnectAfterWrites = 12 } }
        val a = auth()
        val src = source(DailyVehicleTransportFactory(a, clock) { probe.open() })
        src.start(request) { }
        runCurrent(); advanceTimeBy(1_000); runCurrent()
        assertEquals(1, probe.usbOpens)
        // Each link dies after a few writes; reconnects wait 2 s, 5 s, 10 s.
        advanceTimeBy(1_900); runCurrent()
        val afterFirstBackoffWindow = probe.usbOpens
        advanceTimeBy(120_000); runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertTrue(src.state.value.detail!!.contains("reconnect limit"), src.state.value.detail)
        assertEquals(1 + DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS, probe.usbOpens, "first open + 3 reconnects")
        assertEquals(DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS, a.consecutiveReconnects)
        assertTrue(afterFirstBackoffWindow <= 2)
        advanceTimeBy(600_000); runCurrent()
        assertEquals(1 + DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS, probe.usbOpens, "no infinite reconnect")
    }

    @Test fun transientUsbOpenFailureIsRetriedWithinTheBudget() = runTest {
        var opens = 0
        val src = source(DailyVehicleTransportFactory(auth(), clock) { opens++; throw IOException("no USB permission") })
        src.start(request) { }
        runCurrent(); advanceTimeBy(120_000); runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertEquals(1 + DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS, opens)
    }

    @Test fun silentEcuStopsAfterTheReconnectBudget() = runTest {
        val probe = Probe { FakeOpenPortDevice(clock, null).also { it.batteryMillivolts = 12_400 } }
        val src = source(DailyVehicleTransportFactory(auth(), clock) { probe.open() })
        src.start(request) { }
        runCurrent(); advanceTimeBy(600_000); runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertEquals(1 + DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS, probe.usbOpens)
    }

    @Test fun failedKLineSettingsAreNamedAndNeverRetriedForEver() = runTest {
        // Refused: final at once. Unanswered: within the reconnect budget.
        for ((silent, opens) in listOf(false to 1, true to 1 + DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS)) {
            val probe = Probe { vehicle().also { d -> if (silent) d.atsReply = null else d.errorFor = "ats3 12" to 15 } }
            val f = DailyVehicleTransportFactory(auth(), clock) { probe.open() }
            val src = source(f)
            src.start(request) { }
            runCurrent()
            assertEquals(DiagIssue.ADAPTER_SETTING_FAILED, adapterIssueOfOpenFailure(!silent, f.lastFailedStep, f.lastFirmware))
            advanceTimeBy(600_000); runCurrent()
            assertEquals(SourceStatus.ERROR, src.state.value.status)
            assertEquals(opens, probe.usbOpens)
            assertTrue((if (silent) "P1_MAX" else "P4_MIN") in src.state.value.detail!!, src.state.value.detail)
            assertTrue(probe.devices.all { it.closed && it.ecu!!.requests.isEmpty() })
            src.stop()
        }
    }

    @Test fun spentReconnectBudgetStillShowsWhyTheEcuWasLost() = runTest {
        // Init answered, every address read ignored: what rc.1 showed on the vehicle.
        val probe = Probe { vehicle().also { d -> d.ecu!!.silentWhen = { it[4] == 0xA8.toByte() } } }
        val src = source(DailyVehicleTransportFactory(auth(), clock) { probe.open() })
        src.start(request) { }
        runCurrent(); advanceTimeBy(600_000); runCurrent()
        val detail = src.state.value.detail!!
        assertEquals(DiagIssue.ECU_LINK_REFUSED, ecuIssueOf(src.state.value.status, detail))
        assertTrue("reconnect limit" in detail && "last: ECU stopped responding (TIMEOUT: " in detail && "P4_MIN=ok" in detail, detail)
        src.stop()
        val f = assertNotNull(src.lastFailure, "kept after the stop")
        assertEquals(EcuLinkFailure.Phase.POLL, f.phase)
        assertEquals(SsmErrorKind.TIMEOUT, f.kind)
        assertEquals(0, f.partialBytes)
    }

    // ---- S10: automatic runs wait for the ECU ------------------------------------------------

    private fun autoSource(scope: TestScope, f: DailyVehicleTransportFactory) =
        SsmEcuSource(f, catalog, scope.backgroundScope, clock,
            SsmEcuSourceConfig(maxConsecutiveFailedCycles = 3), Provenance.SYNTHETIC, reconnectDelay = f::nextReconnectDelayMs)

    @Test fun automaticRunReadsTheEcuWhenTheEngineStartsMinutesAfterTheAttach() = runTest {
        var ignition = false
        val probe = Probe { if (ignition) vehicle() else FakeOpenPortDevice(clock, null).also { it.batteryMillivolts = 12_200 } }
        val a = auth(RunStartTrigger.USB_ATTACH, auto = true)
        val src = autoSource(this, DailyVehicleTransportFactory(a, clock) { probe.open() })
        val got = mutableListOf<RawObservation>()
        src.start(request) { got += it }
        runCurrent(); advanceTimeBy(5 * 60_000); runCurrent()
        assertTrue(got.isEmpty())
        assertTrue(a.standingBy && a.mayReconnect)
        assertFalse(SsmEcuSource.isFinal(src.state.value), src.state.value.detail)
        ignition = true
        advanceTimeBy(DailyVehicleLimits.STANDBY_RETRY_MS + 1_000); runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertTrue(got.isNotEmpty())
        src.stop(); runCurrent()
        assertTrue(probe.devices.all { it.closed })
    }

    @Test fun standbyOfAnAutomaticRunIsBoundedAndSlow() = runTest {
        val probe = Probe { FakeOpenPortDevice(clock, null).also { it.batteryMillivolts = 12_200 } }
        val a = auth(RunStartTrigger.USB_ATTACH, auto = true)
        val src = autoSource(this, DailyVehicleTransportFactory(a, clock) { probe.open() })
        src.start(request) { }
        runCurrent(); advanceTimeBy(10 * 60_000); runCurrent()
        assertTrue(probe.usbOpens in 10..1 + DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS + 20, "${probe.usbOpens}")
        advanceTimeBy(5L * 3_600_000); runCurrent()
        assertEquals(1 + DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS + DailyVehicleLimits.MAX_STANDBY_RETRIES, probe.usbOpens)
        assertTrue(SsmEcuSource.isFinal(src.state.value), src.state.value.detail)
        assertFalse(a.mayReconnect)
    }

    @Test fun lowVoltageWhileCrankingIsRetriedOnlyInAnAutomaticRunAndNeverOpensTheChannel() = runTest {
        var mv = 9_000
        val probe = Probe { vehicle(mv) }
        val a = auth(RunStartTrigger.USB_ATTACH, auto = true)
        val src = autoSource(this, DailyVehicleTransportFactory(a, clock) { probe.open() })
        src.start(request) { }
        runCurrent()
        assertEquals(1, probe.usbOpens)
        assertTrue(probe.devices.single().lines.none { it.startsWith("ato") || it.startsWith("att") })
        mv = 13_800
        advanceTimeBy(5_000); runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        src.stop(); runCurrent()
        // Too high or unreadable stays final, also in an automatic run.
        for (bad in listOf<Int?>(15_501, null)) assertFailsWith<VehicleSafetyRefusedException> {
            DailyVehicleTransportFactory(auth(RunStartTrigger.USB_ATTACH, auto = true), clock) { vehicle(bad) }.open()
        }
    }

    @Test fun reattachedAdapterResumesTheAutomaticRunWithoutSpendingTheBudgetWhileAbsent() = runTest {
        var present = true
        val probe = Probe { vehicle() }
        val a = auth(RunStartTrigger.USB_ATTACH, auto = true)
        val src = autoSource(this, DailyVehicleTransportFactory(a, clock, adapterPresent = { present }) { probe.open() })
        src.start(request) { }
        runCurrent(); advanceTimeBy(2_000); runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        present = false
        probe.devices.single().disconnectAfterWrites = 0
        advanceTimeBy(40_000); runCurrent()
        assertEquals(1, probe.usbOpens, "nothing opened while the adapter is away")
        assertTrue(a.totalReconnects <= 1)
        present = true
        advanceTimeBy(5_000); runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        access.endRun() // stop: never again, whatever is attached
        src.stop(); runCurrent()
        val opens = probe.usbOpens
        advanceTimeBy(600_000); runCurrent()
        assertEquals(opens, probe.usbOpens)
    }

    /** Order seen on the vehicle (X270, 2026-12-22): key off, no answer; cranking, the adapter is gone 0.3 s and back as a new device. */
    @Test fun keyOffThenUsbGlitchWhileCrankingResumesTheSameAutomaticRun() = runTest {
        var usable = true // attached and permitted
        val probe = Probe { vehicle() }
        val a = auth(RunStartTrigger.USB_ATTACH, auto = true)
        val f = DailyVehicleTransportFactory(a, clock, adapterPresent = { usable }) { probe.open() }
        val src = autoSource(this, f)
        val got = mutableListOf<RawObservation>()
        src.start(request) { got += it }
        runCurrent(); advanceTimeBy(2_000); runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)

        val old = probe.devices.single()
        old.ecuGivesUpAfterMs = 0.0 // sending works, the ECU is off
        advanceTimeBy(5_000); runCurrent()
        assertTrue(old.closed, "init is tried again on a fresh link")
        assertTrue(probe.usbOpens > 1)
        assertFalse(SsmEcuSource.isFinal(src.state.value), src.state.value.detail)

        usable = false // gone, then back but the USB permission is still being asked for
        probe.devices.last().disconnectAfterWrites = 0
        advanceTimeBy(5_000); runCurrent()
        val opens = probe.usbOpens
        val used = a.totalReconnects
        advanceTimeBy(30_000); runCurrent()
        assertEquals(opens, probe.usbOpens)
        assertEquals(used, a.totalReconnects)
        assertTrue(probe.devices.all { it.closed && it.writesAfterUnplug == 0 }, "the old connection is closed and not written to")

        usable = true
        val before = got.count { it.values.isNotEmpty() }
        advanceTimeBy(DailyVehicleLimits.STANDBY_RETRY_MS); runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertTrue(got.count { it.values.isNotEmpty() } > before)
        src.stop(); runCurrent()
        assertTrue(probe.devices.all { it.closed })
    }

    @Test fun spentPerRunCapLeavesOnlyTheSlowPaceInAnAutomaticRun() {
        val a = auth(RunStartTrigger.USB_ATTACH, auto = true)
        val f = DailyVehicleTransportFactory(a, clock) { vehicle() }
        f.open().close()
        repeat(DailyVehicleLimits.MAX_RECONNECTS_PER_RUN) {
            assertTrue(f.nextReconnectDelayMs() <= 10_000)
            val t = f.open()
            clock.now += DailyVehicleLimits.STABLE_LINK_MS
            t.close()
        }
        assertEquals(DailyVehicleLimits.STANDBY_RETRY_MS, f.nextReconnectDelayMs())
        f.open().close()
        assertEquals(DailyVehicleLimits.MAX_RECONNECTS_PER_RUN, a.totalReconnects)
    }

    @Test fun stableLinkResetsTheConsecutiveCountButThePerRunCapHolds() {
        val a = auth()
        val f = DailyVehicleTransportFactory(a, clock) { vehicle() }
        f.open().close()
        var reconnects = 0
        while (true) {
            val t = try { f.open() } catch (e: VehicleSafetyRefusedException) { break }
            reconnects++
            clock.now += DailyVehicleLimits.STABLE_LINK_MS // every link reads for a minute
            t.close()
            assertTrue(reconnects <= 100)
        }
        assertEquals(DailyVehicleLimits.MAX_RECONNECTS_PER_RUN, reconnects)
        assertEquals(DailyVehicleLimits.MAX_RECONNECTS_PER_RUN, a.totalReconnects)
    }

    @Test fun remoteSwitchOpensOnceWithAnActiveTicketAndTheOldLinkIsNeverReopened() {
        val a = auth()
        var opens = 0
        val first = DailyVehicleTransportFactory(a, clock) { opens++; vehicle() }
        first.open().close()
        val inactive = assertNotNull(a.grantSwitch())
        assertFailsWith<VehicleSafetyRefusedException> { DailyVehicleTransportFactory(a, clock, switchTicket = inactive) { opens++; vehicle() }.open() }
        assertEquals(1, opens, "previous link not confirmed healthy: refused before USB")
        val ticket = assertNotNull(a.grantSwitch()).also { it.confirmPreviousLinkHealthy() }
        val second = DailyVehicleTransportFactory(a, clock, switchTicket = ticket) { opens++; vehicle() }
        second.open().close()
        assertEquals(2, opens)
        assertFailsWith<VehicleSafetyRefusedException> { first.open() } // old factory replaced
        assertFailsWith<VehicleSafetyRefusedException> { DailyVehicleTransportFactory(a, clock, switchTicket = ticket) { opens++; vehicle() }.open() }
        second.open().close() // the new link may use the reconnect budget
        assertEquals(3, opens)
        access.endRun()
        assertNull(a.grantSwitch())
    }

    @Test fun neverTwoLinksOnTheAdapter() {
        val a = auth()
        val old = DailyVehicleTransportFactory(a, clock) { vehicle() }.open()
        val ticket = assertNotNull(a.grantSwitch()).also { it.confirmPreviousLinkHealthy() }
        var opens = 0
        val f2 = DailyVehicleTransportFactory(a, clock, switchTicket = ticket, handoverMs = 50) { opens++; vehicle() }
        assertFailsWith<VehicleSafetyRefusedException> { f2.open() }
        assertEquals("link_handover", f2.lastFailedStep)
        assertEquals(0, opens)
        old.close()
        // A new run after stop also waits for the previous run's close (shared semaphore).
        val held = DailyVehicleTransportFactory(auth(), clock) { vehicle() }.open()
        assertFailsWith<VehicleSafetyRefusedException> { DailyVehicleTransportFactory(auth(), clock, handoverMs = 50) { opens++; vehicle() }.open() }
        held.close()
        DailyVehicleTransportFactory(auth(), clock, handoverMs = 50) { opens++; vehicle() }.open().close()
        assertEquals(1, opens)
    }

    @Test fun revokedAuthorizationBlocksWritesOnAnOpenTransportAndNonReadFramesAreRefused() {
        val a = auth()
        val d = vehicle()
        val t = DailyVehicleTransportFactory(a, clock) { d }.open()
        val before = d.lines.count { it.startsWith("att") }
        val write = byteArrayOf(0x80.toByte(), 0x10, 0xF0.toByte(), 0x05, 0xB8.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00)
        assertFailsWith<IOException> { t.write(write, 100) }
        access.endRun()
        val init = byteArrayOf(0x80.toByte(), 0x10, 0xF0.toByte(), 0x01, 0xBF.toByte(), 0x40)
        assertFailsWith<IOException> { t.write(init, 100) }
        assertEquals(before, d.lines.count { it.startsWith("att") })
        t.close()
    }

    @Test fun afterARevocationOnlyTheReadsThatEndContinuousAnswersAreSent() {
        val a = auth()
        val d = vehicle()
        val t = DailyVehicleTransportFactory(a, clock) { d }.open()
        val reader = SsmReader(t, clock)
        reader.startContinuous(listOf(TestParams.rpm))
        reader.nextContinuous()
        access.endRun()
        assertFailsWith<IOException> { t.write(SsmRequests.init().toBytes(), 100) }
        assertFailsWith<IOException> { t.write(SsmRequests.readAddresses(listOf(8), continuous = true).toBytes(), 100) }
        assertEquals(null, reader.stopContinuous())
        assertEquals(false, d.ecu!!.sendingContinuously)
        repeat(2) { t.write(SsmRequests.readAddresses(listOf(8)).toBytes(), 100) }
        assertFailsWith<IOException> { t.write(SsmRequests.readAddresses(listOf(8)).toBytes(), 100) }
        t.close()
    }

    // ---- SsmEcuSource post-init binding --------------------------------------------------

    @Test fun ecuSpecificItemsAreBoundAfterInit() = runTest {
        val probe = Probe { vehicle() }
        var initSeen = 0
        val src = SsmEcuSource(DailyVehicleTransportFactory(auth(), clock) { probe.open() }, emptyMap(), backgroundScope, clock,
            SsmEcuSourceConfig(), Provenance.SYNTHETIC, rebindAfterInit = { init ->
                initSeen++
                assertTrue(init.romIdHex().isNotEmpty())
                mapOf(TestParams.coolant.parameterId to TestParams.coolant)
            })
        val got = mutableListOf<RawObservation>()
        src.start(AcquisitionRequest(listOf(TestParams.coolant.parameterId, TestParams.rpm.parameterId), 2.0)) { got += it }
        runCurrent(); advanceTimeBy(2_000); runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertEquals(1, initSeen)
        val o = got.last()
        assertEquals(82.0, o.values.single { it.parameterId == TestParams.coolant.parameterId }.value)
        assertTrue(o.missing.any { it.parameterId == TestParams.rpm.parameterId }, "unbound after init = missing, never zero")
        src.stop(); runCurrent()
    }

    @Test fun nothingReadableAfterInitStopsWithoutReconnect() = runTest {
        val probe = Probe { vehicle() }
        val src = SsmEcuSource(DailyVehicleTransportFactory(auth(), clock) { probe.open() }, emptyMap(), backgroundScope, clock,
            SsmEcuSourceConfig(), Provenance.SYNTHETIC, rebindAfterInit = { emptyMap() })
        src.start(request) { }
        runCurrent(); advanceTimeBy(60_000); runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertEquals(1, probe.usbOpens)
        assertTrue(probe.devices.single().closed)
    }

    /** Review P1-1: a post-init refusal (e.g. K-Line capacity with ECU-specific items) stops once, no reconnect loop. */
    @Test fun postInitRefusalStopsWithReasonWithoutReconnect() = runTest {
        val probe = Probe { vehicle() }
        val src = SsmEcuSource(DailyVehicleTransportFactory(auth(), clock) { probe.open() }, emptyMap(), backgroundScope, clock,
            SsmEcuSourceConfig(), Provenance.SYNTHETIC, rebindAfterInit = {
                throw io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException("over K-Line capacity")
            })
        src.start(request) { }
        runCurrent(); advanceTimeBy(60_000); runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertTrue(src.state.value.detail!!.contains("over K-Line capacity"))
        assertEquals(1, probe.usbOpens)
        assertTrue(probe.devices.single().closed)
    }
}
