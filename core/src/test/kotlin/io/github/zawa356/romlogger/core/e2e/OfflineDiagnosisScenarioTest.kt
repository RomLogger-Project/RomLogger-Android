package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SessionManager
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.profile.InvalidProfileException
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.EventTypes
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.spool.Spool
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.FakeAgentServer
import io.github.zawa356.romlogger.core.sync.MemTokenStore
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncConfig
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSourceConfig
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.daily.DailySafetyAcknowledgement
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleAccess
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleLimits
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.daily.InMemorySafetyAckStore
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.core.vehicle.openport.FakeOpenPortDevice
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionCatalogStore
import io.github.zawa356.romlogger.core.vehicle.product.ImportResult
import io.github.zawa356.romlogger.core.vehicle.product.InMemoryDefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticSsmEcu
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmTimeouts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S8-C: the situations an owner has to tell apart at a parked test without ADB, on the daily
 * recording path with SYNTHETIC OpenPort / SSM ECU / definition and a loopback fake Server.
 * Asserts the facts below the diagnosis screens (session, source, spool), not their wording.
 *
 * The Android side (UsbManager, permission dialog) is not covered: a missing permission is
 * simulated as `AndroidUsbBulkIo.open` reports it ([IOException] "no USB permission").
 */
class OfflineDiagnosisScenarioTest {
    private val dbFile = File.createTempFile("s8-offline", ".db").also { it.delete() }
    private val telemetry = FakeAgentServer()
    private val settings = AppSettings(serverBaseUrl = telemetry.baseUrl.trimEnd('/'),
        deviceId = telemetry.deviceId, vehicleId = telemetry.vehicleId)
    private val processes = mutableListOf<AppProcess>()
    /** record_id -> number of PENDING -> ACKED transitions, over every process on the DB file. */
    private val ackCounts = HashMap<String, Int>()

    @AfterTest fun cleanup() {
        processes.forEach { it.kill() }
        telemetry.close()
        listOf("", "-wal", "-shm", "-journal").forEach { File(dbFile.path + it).delete() }
    }

    /** Everything that lives in one app process; a second instance on the same file = app restart. */
    private inner class AppProcess {
        private val driver = JdbcSqlDriver(dbFile.path)
        private val sqlite = SqliteSpool(driver, SystemClock)
        val spool: Spool = object : Spool by sqlite {
            override fun markAcked(recordIds: Collection<String>, ackedAtMs: Long) {
                val pending = sqlite.pendingSubset(recordIds)
                sqlite.markAcked(recordIds, ackedAtMs)
                pending.forEach { ackCounts.merge(it, 1, Int::plus) }
            }
        }
        val session = SessionManager(spool, SystemClock, UuidGenerator, { settings })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val access = DailyVehicleAccess(DailySafetyAcknowledgement(InMemorySafetyAckStore()), SystemClock) { UUID.randomUUID().toString() }
            .also { it.acknowledgement.set(true) }
        val engine = SyncEngine(spool, OkHttpAgentApi({ settings.serverBaseUrl }, { telemetry.token }), { settings },
            MemTokenStore(telemetry.token), SystemClock, UuidGenerator, SyncConfig(initialBackoffMs = 1, maxBackoffMs = 5, jitterRatio = 0.0))
        private var killed = false

        init { processes += this }

        fun kill() {
            if (killed) return
            killed = true
            session.close(); scope.cancel(); driver.close()
        }

        fun state(id: String): SyncState? = sqlite.stateOf(id)

        /** Complete rows except the columns that are allowed to change (sync state). */
        fun immutableRows(run: String): List<StoredRecord> = spool.records(run, 100_000, -1)

        fun drain() {
            repeat(500) {
                when (engine.runOnce()) {
                    SyncCycleResult.NOTHING_TO_DO, SyncCycleResult.BLOCKED -> return
                    SyncCycleResult.BACKING_OFF -> Thread.sleep(5)
                    SyncCycleResult.PROGRESS -> {}
                }
            }
            throw AssertionError("sync did not settle: ${engine.status.value}")
        }
    }

    // ---- synthetic vehicle and definition ----------------------------------------------------

    private val rpm = StandardParameters.ENGINE_SPEED.parameterId
    private val coolant = StandardParameters.COOLANT_TEMP.parameterId
    private val knock = StandardParameters.KNOCK_CORRECTION.parameterId

    private val devices = java.util.Collections.synchronizedList(mutableListOf<FakeOpenPortDevice>())

    private fun openAdapter(catalog: ProductCatalog, setup: (FakeVehicleTransport) -> Unit = {}): UsbBulkIo {
        val ecu = FakeVehicleTransport()
        ecu.capabilities = SyntheticSsmEcu.DEFAULT_CAPABILITIES
        catalog.bind(listOf(rpm, coolant), null).addresses.values.forEach { a -> a.addresses.forEach { ecu.putMemory(it, 0x20) } }
        setup(ecu)
        return FakeOpenPortDevice(null, ecu).also { it.batteryMillivolts = 12_600; devices += it }
    }

    private fun importDefinition(bytes: ByteArray): ProductCatalog = assertIs<ImportResult.Imported>(
        DefinitionCatalogStore(InMemoryDefinitionFiles(), SystemClock).import("synthetic", bytes, synthetic = true)).catalog

    private val catalog by lazy { importDefinition(SyntheticProductDefinition.bytes()) }

    private fun revision(cat: ProductCatalog, ids: List<String>, hz: Double): ProfileRevision =
        ProfileRevisionFactory(UuidGenerator, SystemClock, cat.vocabulary()).create(
            MeasurementProfile(profileId = "vehicle_test", version = 1, name = "Synthetic", ecuParameters = ids,
                ecuTargetHz = hz, gnssEnabled = false, gnssHz = 1.0, imuEnabled = false, imuHz = 20.0),
            cat.summary.fingerprint)

    private class Started(val run: String, val source: SsmEcuSource, val factory: DailyVehicleTransportFactory)

    /** One run as DailyVehicleFeature wires it (short time-outs/back-off so that failures end quickly). */
    private fun start(p: AppProcess, ids: List<String> = listOf(rpm, coolant), hz: Double = 10.0,
                      openUsb: () -> UsbBulkIo = { openAdapter(catalog) }): Started {
        val rev = revision(catalog, ids, hz)
        val auth = assertIs<DailyVehicleAccess.Result.Authorized>(p.access.authorizeRun(RunStartTrigger.MANUAL, false)).authorization
        val factory = DailyVehicleTransportFactory(auth, SystemClock, openUsb = openUsb)
        val source = SsmEcuSource(factory, catalog.bind(ids, null).addresses, p.scope, SystemClock,
            SsmEcuSourceConfig(timeouts = SsmTimeouts(responseMs = 60, readSliceMs = 10, drainMs = 1), initAttempts = 1,
                reconnectDelaysMs = listOf(20L)),
            Provenance.SYNTHETIC, rebindAfterInit = { init -> catalog.bind(ids, init).addresses })
        p.session.start(rev, listOf(SourceBinding(source, AcquisitionRequest(ids, hz))))
        return Started(p.session.snapshot.value.runId!!, source, factory)
    }

    private fun stop(p: AppProcess) { p.session.stop(); p.access.endRun() }

    private fun waitUntil(what: String, timeoutMs: Long = 10_000, detail: () -> String = { "" }, cond: () -> Boolean) {
        val begin = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - begin) / 1_000_000
        var polls = 0; var slowestMs = 0L
        while (elapsedMs() < timeoutMs) {
            val before = elapsedMs()
            if (cond()) return
            polls++; slowestMs = maxOf(slowestMs, elapsedMs() - before)
            Thread.sleep(5)
        }
        throw AssertionError("timeout: $what after ${elapsedMs()} ms, $polls polls, slowest $slowestMs ms ${detail()}")
    }

    private fun AppProcess.ecuRecords(run: String) = spool.records(run, 100_000, -1)
        .filter { it.kind == RecordKind.OBSERVATION && it.channel == ChannelKind.ECU }

    private fun AppProcess.events(run: String, type: String) = spool.records(run, 100_000, -1).filter { it.eventType == type }

    private fun assertNoEcuDataButARun(p: AppProcess, run: String) {
        assertEquals(LoggerState.LOGGING, p.session.snapshot.value.loggerState, "the run itself keeps recording")
        assertTrue(p.session.snapshot.value.latest.isEmpty(), "no value is invented")
        stop(p)
        assertEquals(LoggerState.STOPPED, p.session.snapshot.value.loggerState)
        assertTrue(p.ecuRecords(run).isEmpty(), "no ECU record, in particular no zero")
        assertEquals(1, p.events(run, EventTypes.LOGGING_START).size)
        assertEquals(1, p.events(run, EventTypes.LOGGING_STOP).size)
        assertTrue(p.events(run, EventTypes.SOURCE_STATE).any { "\"status\":\"ERROR\"" in it.dataJson!! }, "the failure itself is recorded")
        assertNotNull(p.spool.run(run)!!.endedAtMs)
    }

    // ---- scenarios -----------------------------------------------------------------------------

    @Test fun usbOpenWithoutPermissionEndsInABoundedErrorWithoutTouchingTheVehicle() {
        val p = AppProcess()
        var attempts = 0
        val r = start(p) { attempts++; throw IOException("no USB permission") }
        waitUntil("reconnect budget spent") { r.source.state.value.status == SourceStatus.ERROR }
        assertEquals(1 + DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS, attempts, "first open plus the bounded retries")
        assertTrue(devices.isEmpty())
        assertTrue(r.source.state.value.detail!!.startsWith("vehicle link refused"), r.source.state.value.detail)
        waitUntil("state in the snapshot") { p.session.snapshot.value.sources[ChannelKind.ECU]?.status == SourceStatus.ERROR }
        assertNoEcuDataButARun(p, r.run)
        assertEquals(1 + DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS, attempts, "no open after the stop")
    }

    @Test fun definitionWithoutARequestedItemIsRefusedBeforeARunExists() {
        val p = AppProcess()
        val small = importDefinition(("""<logger version="t1"><protocols><protocol id="SSM"><parameters>""" +
            """<parameter id="A1" name="Engine Speed"><address length="2">0x000010</address><conversions>""" +
            """<conversion units="rpm" expr="x/4" storagetype="uint16"/></conversions></parameter>""" +
            """</parameters></protocol></protocols></logger>""").toByteArray())
        assertNotNull(small.vocabulary().find(rpm))
        assertNull(small.vocabulary().find(coolant), "the missing item can be named to the owner")
        assertFailsWith<InvalidProfileException> { revision(small, listOf(rpm, coolant), 2.0) }
        assertEquals(LoggerState.NOT_STARTED, p.session.snapshot.value.loggerState)
        assertNull(p.session.snapshot.value.runId)
        assertEquals(0, p.spool.stats().pendingRecords)
        assertTrue(devices.isEmpty(), "the adapter was never opened")
    }

    /** The definition has the item, but not for this ECU (known only after the init): missing, never zero. */
    @Test fun itemNotDefinedForTheConnectedEcuIsRecordedAsMissing() {
        val p = AppProcess()
        val r = start(p, ids = listOf(rpm, knock)) // the fake ECU's ROM ID is not the synthetic definition's
        waitUntil("records") { p.ecuRecords(r.run).size >= 3 }
        stop(p)
        assertTrue(p.ecuRecords(r.run).all { o -> o.values.map { it.parameterId } == listOf(rpm) })
        val missing = p.events(r.run, EventTypes.VALUES_MISSING)
        assertTrue(missing.isNotEmpty() && missing.all { "\"$knock\":\"${SsmMissingReasons.NOT_DEFINED}\"" in it.dataJson!! })
    }

    @Test fun silentEcuIsAnErrorWithoutAnyRecordedValue() {
        val p = AppProcess()
        val r = start(p) { openAdapter(catalog) { it.silentWhen = { true } } }
        waitUntil("init failure recorded") {
            p.events(r.run, EventTypes.SOURCE_STATE).any { "ECU init failed" in it.dataJson!! }
        }
        assertEquals(null, r.factory.lastFailedStep, "USB, firmware, voltage and K-line open all succeeded")
        assertNoEcuDataButARun(p, r.run)
        waitUntil("adapters closed") { devices.all { it.closed } }
    }

    @Test fun normalRunIsRecordedStoppedAndAckedCompletely() {
        val p = AppProcess()
        val r = start(p)
        waitUntil("records") { p.ecuRecords(r.run).size >= 5 }
        assertEquals(SourceStatus.RUNNING, r.source.state.value.status)
        val rev = p.session.snapshot.value.profileRevisionId!!
        assertTrue(p.session.ecuValuePersisted(r.run, rev))
        stop(p)
        val all = p.spool.records(r.run, 100_000, -1)
        assertEquals(all.indices.map { it.toLong() }, all.map { it.sequence }, "one gapless sequence")
        assertTrue(p.ecuRecords(r.run).all { o -> o.provenance == Provenance.SYNTHETIC && o.values.map { it.parameterId }.toSet() == setOf(rpm, coolant) })
        assertEquals(0, p.session.snapshot.value.dropCount)
        assertEquals(all.size.toLong(), p.spool.stats().pendingRecords, "nothing is ACKed before the Server answered")
        p.drain()
        assertTrue(all.all { p.state(it.recordId) == SyncState.ACKED })
        assertEquals(all.map { it.recordId }.toSet(), telemetry.records.keys)
        assertTrue(ackCounts.values.all { it == 1 })
        waitUntil("adapters closed") { devices.all { it.closed } }
    }

    /**
     * Network lost while recording -> stop -> app restart on the same DB file -> a further run ->
     * resend, with one ACK lost after the Server had committed.
     */
    @Test fun outageStopRestartResendKeepsEveryRecordAndCountsItOnce() {
        // Process 1: a part is ACKed while online, then the network goes away and the run is stopped.
        val p1 = AppProcess()
        val r1 = start(p1, hz = 20.0)
        waitUntil("first records") { p1.ecuRecords(r1.run).size >= 3 }
        p1.drainOnce()
        val ackedOnline = p1.spool.records(r1.run, 100_000, -1).filter { p1.state(it.recordId) == SyncState.ACKED }.map { it.recordId }.toSet()
        assertTrue(ackedOnline.isNotEmpty())
        val before = p1.ecuRecords(r1.run).size
        telemetry.faults.addAll(List(3) { FakeAgentServer.Fault.DisconnectBeforeCommit })
        waitUntil("records during the outage") { p1.ecuRecords(r1.run).size >= before + 5 }
        waitUntil("every fault used", detail = { "faults=${telemetry.faults.size} requests=${telemetry.requests.size} sync=${p1.engine.status.value}" }) {
            p1.engine.runOnce(); Thread.sleep(5); telemetry.faults.isEmpty()
        }
        stop(p1)
        val run1 = p1.immutableRows(r1.run)
        val pending1 = run1.map { it.recordId }.filter { p1.state(it) == SyncState.PENDING }.toSet()
        assertEquals(run1.size, ackedOnline.size + pending1.size, "every record is either ACKed or still pending")
        assertTrue(pending1.size >= 5)
        val info1 = p1.spool.run(r1.run)
        p1.kill()

        // Process 2: nothing was lost or changed by the restart; a new run gets its own identity.
        val p2 = AppProcess()
        assertEquals(LoggerState.NOT_STARTED, p2.session.snapshot.value.loggerState, "the old run is not resumed")
        assertEquals(run1, p2.immutableRows(r1.run))
        assertEquals(pending1.size.toLong(), p2.spool.stats().pendingRecords)
        assertEquals(ackedOnline.size.toLong(), p2.spool.count(SyncState.ACKED))
        val r2 = start(p2)
        assertNotEquals(r1.run, r2.run)
        waitUntil("records of run 2") { p2.ecuRecords(r2.run).size >= 3 }
        stop(p2)
        assertEquals(run1, p2.immutableRows(r1.run), "recording run 2 does not alter run 1")
        val run2 = p2.immutableRows(r2.run)

        // The Server commits a batch but its answer is lost: still pending here, stored once there.
        telemetry.batchFaults.add(FakeAgentServer.Fault.CommitThenDisconnect)
        val committedBefore = telemetry.records.size
        waitUntil("batch with a lost ACK") { p2.engine.runOnce(); telemetry.batchFaults.isEmpty() }
        val unacknowledged = telemetry.records.keys.filter { p2.state(it) == SyncState.PENDING }.toSet()
        assertTrue(telemetry.records.size > committedBefore && unacknowledged.isNotEmpty(), "committed, but not ACKed locally")
        p2.drain()

        val everything = (run1 + run2).map { it.recordId }
        assertEquals(everything.toSet(), telemetry.records.keys, "the Server has every record once")
        assertTrue(unacknowledged.all { id -> telemetry.sentRecordIds().count { it == id } >= 2 }, "really resent")
        assertTrue(everything.all { p2.state(it) == SyncState.ACKED })
        assertEquals(everything.associateWith { 1 }, ackCounts.toMap(), "each record is ACKed exactly once")
        assertEquals(everything.size.toLong(), p2.spool.count(SyncState.ACKED))
        assertEquals(0L, p2.spool.stats().pendingRecords)
        assertEquals(0L, p2.spool.stats().quarantinedRecords)
        assertEquals(run1, p2.immutableRows(r1.run), "resending does not alter the stored originals")
        assertEquals(info1, p2.spool.run(r1.run))
        assertEquals(setOf(r1.run, r2.run), telemetry.records.values.map { it.first }.toSet())
    }

    /** One successful batch while the run is still recording. */
    private fun AppProcess.drainOnce() = waitUntil("one ACKed batch") { engine.runOnce(); spool.count(SyncState.ACKED) > 0 }
}
