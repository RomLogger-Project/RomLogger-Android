package io.github.zawa356.romlogger.core.vehicle.daily

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.RunSequencer
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSourceConfig
import io.github.zawa356.romlogger.core.vehicle.TestParams
import io.github.zawa356.romlogger.core.vehicle.openport.FakeOpenPortDevice
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S6 review P1-2 / P1-3 (synthetic, real threads): start/stop ordering of a daily run through
 * [RunSequencer] as MeasurementService/DailyVehicleFeature wire it, and one device exclusion for
 * the adapter check and the run link. SYNTHETIC OpenPort + SSM ECU only.
 */
class DailyRunRaceTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val access = DailyVehicleAccess(DailySafetyAcknowledgement(InMemorySafetyAckStore()), SystemClock) { java.util.UUID.randomUUID().toString() }
    private val seq = RunSequencer(maintenanceWaitMs = 3_000)
    private val catalog = mapOf(TestParams.rpm.parameterId to TestParams.rpm)
    private val request = AcquisitionRequest(listOf(TestParams.rpm.parameterId), 5.0)

    /** Counts real (fake) USB opens and how many are open at the same time. */
    private val usbOpens = AtomicInteger()
    private val openNow = AtomicInteger()
    private val maxOpen = AtomicInteger()
    private val devices = java.util.Collections.synchronizedList(mutableListOf<FakeOpenPortDevice>())
    @Volatile private var openGate: CountDownLatch? = null

    @AfterTest fun cleanup() { scope.cancel() }

    private fun openUsb(): UsbBulkIo {
        usbOpens.incrementAndGet()
        val n = openNow.incrementAndGet()
        maxOpen.accumulateAndGet(n) { a, b -> maxOf(a, b) }
        openGate?.await(5, TimeUnit.SECONDS) // a slow first open (stop arrives meanwhile)
        val dev = FakeOpenPortDevice(null, FakeVehicleTransport().also { TestParams.fill(it) }).also { it.batteryMillivolts = 12_600; devices += it }
        return object : UsbBulkIo by dev {
            private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            override fun close() { if (closed.compareAndSet(false, true)) openNow.decrementAndGet(); dev.close() }
        }
    }

    /** What the service + feature do for one run (one generation). */
    private inner class Run {
        @Volatile var auth: DailyRunAuthorization? = null
        @Volatile var ssm: SsmEcuSource? = null
        @Volatile var sessionStarted = false
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())

        fun callbacks(definitionLoad: CountDownLatch? = null, afterAuthorize: CountDownLatch? = null) = object : RunSequencer.Callbacks {
            override fun start(attempt: RunSequencer.Attempt) {
                definitionLoad?.await(5, TimeUnit.SECONDS)           // slow definition load / validation
                attempt.ensureActive()
                val a = assertIs<DailyVehicleAccess.Result.Authorized>(access.authorizeRun(RunStartTrigger.MANUAL, false)).authorization
                auth = a                                              // sourcesFor -> ecuBindings
                afterAuthorize?.await(5, TimeUnit.SECONDS)
                attempt.ensureActive()
                val src = SsmEcuSource(DailyVehicleTransportFactory(a, SystemClock) { openUsb() }, catalog, scope, SystemClock,
                    SsmEcuSourceConfig(reconnectDelaysMs = DailyVehicleLimits.RECONNECT_BACKOFF_MS), Provenance.SYNTHETIC)
                ssm = src
                src.start(request) { }                               // session.start
                sessionStarted = true
                events += "started"
            }
            override fun cancelled(attempt: RunSequencer.Attempt) { auth?.let { access.endRun(it.runToken) }; events += "cancelled" }
            override fun failed(attempt: RunSequencer.Attempt, error: Throwable) { events += "failed:${error.javaClass.simpleName}" }
        }

        /** Stop: session.stop() + onRunEnded(generation) (revokes only this run's authorization). */
        fun end(started: Boolean) {
            if (started) ssm?.stop()
            auth?.let { access.endRun(it.runToken) }
            events += "ended:$started"
        }
    }

    private fun waitUntil(ms: Long = 10_000, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(10) }
        throw AssertionError("timeout: $what")
    }

    init { access.acknowledgement.set(true) }

    @Test fun stopDuringASlowDefinitionLoadPreventsTheStartFromOpeningTheEcu() {
        val load = CountDownLatch(1)
        val r = Run()
        assertIs<RunSequencer.StartDecision.Accepted>(seq.requestStart(r.callbacks(definitionLoad = load)) { })
        assertTrue(seq.requestStop { _, started -> r.end(started) })
        load.countDown()
        assertTrue(seq.awaitIdle())
        Thread.sleep(300)
        assertEquals(listOf("cancelled", "ended:false"), r.events.toList())
        assertNull(r.auth, "no authorization was created")
        assertEquals(0, usbOpens.get(), "the ECU is never opened after the stop")
        assertEquals(RunSequencer.Phase.IDLE, seq.currentPhase)
    }

    @Test fun stopAfterTheAuthorizationWasCreatedRevokesItAndOpensNothing() {
        val gate = CountDownLatch(1)
        val r = Run()
        seq.requestStart(r.callbacks(afterAuthorize = gate)) { }
        waitUntil(what = "authorized") { r.auth != null }
        seq.requestStop { _, started -> r.end(started) }
        gate.countDown()
        assertTrue(seq.awaitIdle())
        Thread.sleep(300)
        assertTrue(r.auth!!.isRevoked, "the start's authorization is revoked")
        assertNull(access.current)
        assertFalse(r.sessionStarted)
        assertEquals(0, usbOpens.get())
    }

    @Test fun stopWhileTheFirstOpenIsInProgressClosesIt() {
        openGate = CountDownLatch(1)
        val r = Run()
        seq.requestStart(r.callbacks()) { }
        waitUntil(what = "first open in progress") { usbOpens.get() == 1 }
        seq.requestStop { _, started -> r.end(started) }
        assertTrue(seq.awaitIdle())
        assertTrue(r.auth!!.isRevoked)
        openGate!!.countDown()                     // the blocking USB open returns after the stop
        waitUntil(what = "adapter closed") { openNow.get() == 0 }
        Thread.sleep(500)
        assertEquals(1, usbOpens.get(), "no further open after the stop")
        assertTrue(r.ssm!!.state.value.status != SourceStatus.RUNNING)
        assertEquals(0, openNow.get())
    }

    @Test fun lateEndOfThePreviousRunNeverRevokesTheNextRun() {
        val r1 = Run()
        seq.requestStart(r1.callbacks()) { }
        waitUntil(what = "run 1 reading") { r1.ssm?.state?.value?.status == SourceStatus.RUNNING }
        val stopping = CountDownLatch(1)
        seq.requestStop { _, started -> stopping.await(5, TimeUnit.SECONDS); r1.end(started) }
        // A start while the stop is still in progress is refused (never overlaps the stop).
        assertIs<RunSequencer.StartDecision.Busy>(seq.requestStart(Run().callbacks()) { })
        stopping.countDown()
        assertTrue(seq.awaitIdle())
        waitUntil(what = "run 1 closed") { openNow.get() == 0 }
        val r2 = Run()
        assertIs<RunSequencer.StartDecision.Accepted>(seq.requestStart(r2.callbacks()) { })
        waitUntil(what = "run 2 reading") { r2.ssm?.state?.value?.status == SourceStatus.RUNNING }
        access.endRun(r1.auth!!.runToken)          // late onRunEnded of run 1
        assertFalse(r2.auth!!.isRevoked, "run 2 keeps its authorization")
        assertEquals(r2.auth, access.current)
        Thread.sleep(300)
        assertEquals(SourceStatus.RUNNING, r2.ssm!!.state.value.status)
        seq.requestStop { _, started -> r2.end(started) }
        assertTrue(seq.awaitIdle())
        assertTrue(r2.auth!!.isRevoked)
    }

    // ---- P1-3: adapter check and recording share one device exclusion ---------------------

    /** The feature's checkAdapter: maintenance slot + the one-link semaphore + identify. */
    private fun adapterCheck(holdMs: Long = 0): Boolean {
        if (!seq.tryBeginMaintenance()) return false
        try {
            val release = access.tryAcquireAdapter() ?: return false
            try {
                val s = OpenPortSession(openUsb(), SystemClock)
                try { assertNotNull(s.identify()); if (holdMs > 0) Thread.sleep(holdMs) } finally { s.close() }
            } finally { release() }
            return true
        } finally { seq.endMaintenance() }
    }

    @Test fun adapterCheckIsRefusedWhileARunIsStartingOrRecording() {
        val gate = CountDownLatch(1)
        val r = Run()
        seq.requestStart(r.callbacks(definitionLoad = gate)) { }
        assertFalse(adapterCheck(), "refused while starting")
        gate.countDown()
        waitUntil(what = "reading") { r.ssm?.state?.value?.status == SourceStatus.RUNNING }
        assertFalse(adapterCheck(), "refused while recording")
        assertNull(access.tryAcquireAdapter(), "the run link holds the adapter")
        seq.requestStop { _, started -> r.end(started) }
        assertTrue(seq.awaitIdle())
        waitUntil(what = "closed") { openNow.get() == 0 }
        assertTrue(adapterCheck(), "allowed again after the run")
        assertEquals(1, maxOpen.get())
    }

    @Test fun aStartDuringAnAdapterCheckWaitsAndTwoUsbOpensNeverOverlap() {
        repeat(5) { i ->
            val checking = CountDownLatch(1)
            val checker = Thread {
                assertTrue(seq.tryBeginMaintenance())
                try {
                    val release = access.tryAcquireAdapter()!!
                    checking.countDown()
                    try {
                        val s = OpenPortSession(openUsb(), SystemClock)
                        try { s.identify(); Thread.sleep(200L + i * 50) } finally { s.close() }
                    } finally { release() }
                } finally { seq.endMaintenance() }
            }
            checker.start()
            checking.await()
            val r = Run()
            assertIs<RunSequencer.StartDecision.Accepted>(seq.requestStart(r.callbacks()) { r.events += "maintenance_timeout" })
            waitUntil(what = "reading $i") { r.ssm?.state?.value?.status == SourceStatus.RUNNING }
            checker.join()
            seq.requestStop { _, started -> r.end(started) }
            assertTrue(seq.awaitIdle())
            waitUntil(what = "closed $i") { openNow.get() == 0 }
        }
        assertEquals(1, maxOpen.get(), "the check and the run link never had the USB device open at the same time")
    }

    @Test fun aStartIsRefusedWhenTheMaintenanceDoesNotEnd() {
        val short = RunSequencer(maintenanceWaitMs = 200)
        assertTrue(short.tryBeginMaintenance())
        val r = Run()
        val timedOut = CountDownLatch(1)
        short.requestStart(r.callbacks()) { timedOut.countDown() }
        assertTrue(timedOut.await(5, TimeUnit.SECONDS))
        assertTrue(short.awaitIdle())
        assertEquals(RunSequencer.Phase.IDLE, short.currentPhase)
        assertTrue(r.events.isEmpty(), "nothing started")
        assertEquals(0, usbOpens.get())
        short.endMaintenance()
    }

    @Test fun aChangeOfTheVehicleToleratesNoOtherMaintenanceAndNoRun() {
        val s = RunSequencer(maintenanceWaitMs = 200)
        assertTrue(s.tryBeginMaintenance())
        assertFalse(s.tryBeginExclusiveMaintenance(), "an import or adapter check is running")
        s.endMaintenance()
        assertTrue(s.tryBeginExclusiveMaintenance())
        assertFalse(s.tryBeginMaintenance()); assertFalse(s.tryBeginExclusiveMaintenance())
        val r = Run(); val waited = CountDownLatch(1)
        s.requestStart(r.callbacks()) { waited.countDown() }
        assertTrue(waited.await(5, TimeUnit.SECONDS)); assertTrue(s.awaitIdle())
        assertTrue(r.events.isEmpty())
        s.endMaintenance()
        assertTrue(s.tryBeginMaintenance()); s.endMaintenance()
    }

    // ---- S8-C (#66 item 1): attempts to break the exclusion --------------------------------

    /** A stop while the start waits for an adapter check ends the start at once and never reports a refusal. */
    @Test fun stopWhileTheStartWaitsForAnAdapterCheckEndsItAtOnce() {
        assertTrue(seq.tryBeginMaintenance())
        val r = Run()
        val refused = AtomicInteger()
        seq.requestStart(r.callbacks()) { refused.incrementAndGet() }
        val t0 = System.nanoTime()
        assertTrue(seq.requestStop { _, started -> r.end(started) })
        assertTrue(seq.awaitIdle())
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 1_500, "the stop does not wait for the check ($ms ms, bound 3000)")
        assertEquals(0, refused.get(), "stopped by the user, not refused")
        assertEquals(listOf("cancelled", "ended:false"), r.events.toList())
        assertEquals(RunSequencer.Phase.IDLE, seq.currentPhase)
        assertEquals(0, usbOpens.get())
        seq.endMaintenance()
        assertTrue(adapterCheck(), "the check's own exclusion is still consistent")
    }

    /** The adapter is unplugged during the check: both exclusions are released and a later run opens normally. */
    @Test fun detachDuringAnAdapterCheckReleasesTheExclusion() {
        assertTrue(seq.tryBeginMaintenance())
        val release = assertNotNull(access.tryAcquireAdapter())
        try {
            val s = OpenPortSession(openUsb(), SystemClock)
            devices.last().unplug()
            access.endRun() // onUsbDetached
            try { assertFailsWith<Exception> { s.identify() } } finally { s.close() }
        } finally { release(); seq.endMaintenance() }
        assertEquals(0, openNow.get())
        val r = Run()
        assertIs<RunSequencer.StartDecision.Accepted>(seq.requestStart(r.callbacks()) { })
        waitUntil(what = "reading") { r.ssm?.state?.value?.status == SourceStatus.RUNNING }
        seq.requestStop { _, started -> r.end(started) }
        assertTrue(seq.awaitIdle())
        waitUntil(what = "closed") { openNow.get() == 0 }
        assertEquals(1, maxOpen.get())
    }
}
