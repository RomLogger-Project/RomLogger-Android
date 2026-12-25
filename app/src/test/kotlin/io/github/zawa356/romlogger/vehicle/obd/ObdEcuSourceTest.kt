package io.github.zawa356.romlogger.vehicle.obd

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.diagnostics.DiagIssue
import io.github.zawa356.romlogger.core.diagnostics.ecuIssueOf
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.daily.DailyLink
import io.github.zawa356.romlogger.core.vehicle.daily.DailyLinkOpener
import io.github.zawa356.romlogger.core.vehicle.daily.DailySafetyAcknowledgement
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleAccess
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleLimits
import io.github.zawa356.romlogger.core.vehicle.daily.InMemorySafetyAckStore
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.j2534.product.ObdProduct
import io.github.zawa356.romlogger.j2534.product.ObdSession
import io.github.zawa356.romlogger.j2534.product.ObdValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class ObdEcuSourceTest {
    private val seen = CopyOnWriteArrayList<RawObservation>()

    /** The real budget and one-link rule under a scripted adapter. */
    private class Links(clock: Clock, trigger: RunStartTrigger = RunStartTrigger.MANUAL, val next: () -> ObdSession) : ObdLinks {
        val access = DailyVehicleAccess(DailySafetyAcknowledgement(InMemorySafetyAckStore(DailyVehicleLimits.SAFETY_ACK_VERSION)), clock) { "run" }
        private val auth = (access.authorizeRun(trigger, true) as DailyVehicleAccess.Result.Authorized).authorization
        private val opener = DailyLinkOpener(auth, handoverMs = 0)
        val guard = LinkGuard()
        var opens = 0
        var aborted = false
        override fun open(): ObdSession {
            opens++
            val held: DailyLink<ObdSession> = opener.open(next)
            return object : ObdSession by held.link { override fun close() = held.close() }
        }
        override fun reconnectDelayMs() = opener.nextReconnectDelayMs()
        override fun abort() { aborted = true; guard.abort() }
        fun linkFree() = access.tryAcquireAdapter()?.also { it() } != null
    }

    private fun TestScope.clock() = object : Clock { override fun nowMs() = currentTime }
    private fun TestScope.source(links: ObdLinks) = ObdEcuSource(links, FakeObdCatalog(), backgroundScope, Provenance.MEASURED, clock())
    private fun ObdEcuSource.go(vararg ids: String, hz: Double = 2.0) = start(AcquisitionRequest(ids.toList(), hz)) { seen += it }

    @Test fun valuesAndMissingAreRecordedAndNothingIsDropped() = runTest {
        val session = FakeObdSession { if (it == RPM) ObdValue(it, 800.0, null) else ObdValue(it, null, "ecu_no_response") }
        val links = Links(clock()) { session }
        val s = source(links)
        s.go(RPM, COOLANT, IAM, "ecu.other")
        advanceTimeBy(1_100)
        assertEquals(SourceStatus.RUNNING, s.state.value.status)
        assertEquals(3, seen.size) // 2 Hz: 0, 500, 1000 ms
        val o = seen.first()
        assertEquals(Provenance.MEASURED, o.provenance)
        assertEquals(mapOf(RPM to 800.0), o.values.associate { it.parameterId to it.value })
        assertEquals(mapOf(COOLANT to "ecu_no_response", IAM to SsmMissingReasons.NOT_DEFINED, "ecu.other" to SsmMissingReasons.NOT_DEFINED),
            o.missing.associate { it.parameterId to it.reason })
        s.stop(); runCurrent()
        assertEquals(SourceStatus.IDLE, s.state.value.status)
        assertEquals(1, session.closed)
        assertTrue(links.linkFree())
        assertFalse(links.aborted)
    }

    @Test fun asFastAsPossibleSlowItemsTakeTurnsAndAFixedRateReadsEverything() = runTest {
        val real = ObdProduct.catalog(null)
        val ids = arrayOf(RPM, COOLANT, "ecu.battery_voltage", IAM)
        fun source() = ObdEcuSource(Links(clock()) { FakeObdSession() }, real, backgroundScope, Provenance.MEASURED, clock())
        source().run { go(*ids, hz = AcquisitionRequest.FASTEST); advanceTimeBy(20); stop() }
        val fast = seen.map { o -> o.values.map { it.parameterId }.toSet() }
        assertEquals(setOf(RPM, COOLANT, "ecu.battery_voltage"), fast.first())
        assertTrue(fast.drop(1).all { RPM in it && it.size <= 2 })
        for (slow in listOf(COOLANT, "ecu.battery_voltage")) assertTrue(fast.drop(1).count { slow in it } in 2..6)
        // No turn is not a missing value; IAM is one every time.
        assertTrue(seen.all { o -> o.missing.map { it.parameterId } == listOf(IAM) })
        seen.clear()
        source().run { go(*ids); advanceTimeBy(5_000); stop() }
        assertTrue(seen.size >= 9 && seen.all { it.values.size == 3 && it.missing.size == 1 })
    }

    @Test fun turnsWithoutAValueDoNotReopenALinkThatStillGivesOne() = runTest {
        val slow = arrayOf(COOLANT, "ecu.intake_air_temp", "ecu.battery_voltage", "ecu.obd_barometric_pressure", "ecu.obd_ambient_temp",
            "ecu.obd_fuel_level", "ecu.obd_run_time", "ecu.obd_oil_temp")
        fun links(answers: String?) = Links(clock()) { FakeObdSession { if (it == answers) ObdValue(it, 1.0, null) else ObdValue(it, null, SsmMissingReasons.NO_RESPONSE) } }
        fun run(l: Links) = ObdEcuSource(l, ObdProduct.catalog(null), backgroundScope, Provenance.MEASURED, clock()).go(RPM, *slow, hz = AcquisitionRequest.FASTEST)
        val one = links("ecu.obd_oil_temp"); val none = links(null)
        run(one); run(none)
        advanceTimeBy(10_000)
        assertEquals(1, one.opens)
        assertTrue(none.opens >= 2)
    }

    @Test fun aRefusalEndsTheLinkAndStays() = runTest {
        val session = FakeObdSession()
        val s = source(Links(clock()) { session })
        s.go(RPM); advanceTimeBy(100)
        s.refuse("acknowledgement withdrawn"); runCurrent()
        assertEquals(1, session.closed)
        assertTrue(SsmEcuSource.isFinal(s.state.value))
        assertEquals(DiagIssue.ECU_LINK_REFUSED, ecuIssueOf(s.state.value.status, s.state.value.detail))
        s.stop()
        assertEquals(SourceStatus.IDLE, s.state.value.status)
    }

    @Test fun aLostLinkIsReopenedAfterTheBackOff() = runTest {
        val sessions = ArrayList<FakeObdSession>()
        val links = Links(clock()) { FakeObdSession().also { sessions += it } }
        val s = source(links)
        s.go(RPM)
        advanceTimeBy(100)
        sessions[0].alive = false
        advanceTimeBy(500)
        assertEquals(DiagIssue.ECU_NO_RESPONSE, ecuIssueOf(s.state.value.status, s.state.value.detail))
        assertFalse(SsmEcuSource.isFinal(s.state.value))
        assertEquals(1, sessions[0].closed)
        advanceTimeBy(DailyVehicleLimits.RECONNECT_BACKOFF_MS[0])
        assertEquals(2, sessions.size)
        assertEquals(SourceStatus.RUNNING, s.state.value.status)
    }

    @Test fun aSilentVehicleReopensButOneThatAnswersNotSupportedDoesNot() = runTest {
        val silent = Links(clock()) { FakeObdSession { ObdValue(it, null, SsmMissingReasons.NO_RESPONSE) } }
        source(silent).go(RPM)
        advanceTimeBy(5_000)
        assertTrue(silent.opens >= 2)
        val unsupported = Links(clock()) { FakeObdSession { ObdValue(it, null, "not_supported_by_ecu") } }
        source(unsupported).go(RPM)
        advanceTimeBy(20_000)
        assertEquals(1, unsupported.opens)
    }

    @Test fun aSpentBudgetIsFinalAndNamesTheLastProblem() = runTest {
        val links = Links(clock()) { throw IOException("cannot reach AA:BB:CC:DD:EE:FF") }
        val s = source(links)
        s.go(RPM)
        runCurrent()
        assertEquals(SourceStatus.UNAVAILABLE, s.state.value.status)
        assertEquals("vehicle interface not available: IOException", s.state.value.detail) // stored and uploaded: no address
        advanceTimeBy(60_000)
        assertEquals(DiagIssue.ECU_LINK_REFUSED, ecuIssueOf(s.state.value.status, s.state.value.detail))
        assertTrue(SsmEcuSource.isFinal(s.state.value))
        assertTrue(s.state.value.detail!!.contains("reconnect limit"))
        assertEquals(2 + DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS, links.opens)
        assertTrue(seen.isEmpty())
    }

    @Test fun aSafetyRefusalIsFinal() = runTest {
        val links = Links(clock()) { throw VehicleSafetyRefusedException("no at AA:BB:CC:DD:EE:FF") }
        val s = source(links)
        s.go(RPM)
        advanceTimeBy(60_000)
        assertEquals("vehicle link refused for safety: no at #", s.state.value.detail)
        assertEquals(1, links.opens)
    }

    @Test fun aRevokedAuthorizationIsNeverReopened() = runTest {
        val sessions = ArrayList<FakeObdSession>()
        val links = Links(clock()) { FakeObdSession().also { sessions += it } }
        val s = source(links)
        s.go(RPM)
        advanceTimeBy(100)
        links.access.endRun()
        sessions[0].alive = false
        advanceTimeBy(60_000)
        assertEquals(1, sessions.size)
        assertTrue(SsmEcuSource.isFinal(s.state.value))
    }

    @Test fun nothingReadableIsAnError() = runTest {
        val links = Links(clock()) { FakeObdSession() }
        val s = source(links)
        s.go(IAM)
        runCurrent()
        assertEquals(SourceStatus.ERROR, s.state.value.status)
        assertEquals(0, links.opens)
    }

    /** Real threads: the open (then the read) blocks until the link is closed from outside. */
    @Test fun stopEndsABlockingOpenAndABlockingRead() {
        for (inRead in listOf(false, true)) {
            seen.clear()
            val cut = CountDownLatch(1)
            val blocked = CountDownLatch(1)
            val real = object : Clock { override fun nowMs() = System.nanoTime() / 1_000_000 }
            lateinit var links: Links
            fun block(): Nothing { links.guard.track(AutoCloseable { cut.countDown() }); blocked.countDown(); cut.await(); throw IOException("closed") }
            val session = FakeObdSession { block() }
            links = Links(real) { if (inRead) session else block() }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val s = ObdEcuSource(links, FakeObdCatalog(), scope, Provenance.MEASURED, real, stopGraceMs = 50)
            s.go(RPM, hz = AcquisitionRequest.FASTEST)
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            s.stop()
            assertTrue("stop() returns at once", System.nanoTime() - t0 < 1_000_000_000L)
            assertTrue("in read: $inRead", cut.await(5, TimeUnit.SECONDS))
            assertNotNull(links.access.tryAcquireAdapter(5_000))
            assertEquals(SourceStatus.IDLE, s.state.value.status)
            assertEquals(1, links.opens)
            assertTrue(seen.isEmpty())
        }
    }
}
