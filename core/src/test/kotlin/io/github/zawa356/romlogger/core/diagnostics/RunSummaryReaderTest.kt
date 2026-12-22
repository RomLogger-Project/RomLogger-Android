package io.github.zawa356.romlogger.core.diagnostics

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.AcquisitionSource
import io.github.zawa356.romlogger.core.acquisition.ObservationSink
import io.github.zawa356.romlogger.core.acquisition.SessionConfig
import io.github.zawa356.romlogger.core.acquisition.SessionManager
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.acquisition.SourceState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.MissingValue
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.ParameterDef
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.RunInfo
import io.github.zawa356.romlogger.core.model.StandardParameters as SP
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.spool.Spool
import io.github.zawa356.romlogger.core.spool.SpoolWriteException
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RunSummaryReaderTest {
    @get:Rule val tmp = TemporaryFolder()

    private val t0 = 1_700_000_000_000L
    private val now = AtomicLong(t0)
    private val clock = Clock { now.get() }
    private val closeables = ArrayList<AutoCloseable>()
    private val allParams = SP.ECU_ALL + SP.GNSS_ALL + SP.IMU_ALL

    @After fun tearDown() { closeables.asReversed().forEach { runCatching { it.close() } } }

    private class FakeSource(
        override val channel: ChannelKind, override val provenance: Provenance = Provenance.SYNTHETIC,
        private val onStart: SourceStatus = SourceStatus.RUNNING,
    ) : AcquisitionSource {
        override val state = MutableStateFlow(SourceState(SourceStatus.IDLE))
        @Volatile private var sink: ObservationSink? = null
        override fun start(request: AcquisitionRequest, sink: ObservationSink) { this.sink = sink; state.value = SourceState(onStart) }
        override fun stop() { sink = null; state.value = SourceState(SourceStatus.IDLE) }
        fun emit(at: Long, n: Int = 1, missing: List<MissingValue> = emptyList()) = repeat(n) {
            sink?.onObservation(RawObservation(channel, provenance, at + it, listOf(ParamValue("p", 1.0)), missing))
        }
    }

    /** One database with its spool, session and reader. */
    private inner class Db(path: String = ":memory:", config: SessionConfig = SessionConfig(), wrap: (Spool) -> Spool = { it }) {
        val driver = JdbcSqlDriver(path).also { closeables += it }
        val spool = SqliteSpool(driver, clock)
        val session = SessionManager(wrap(spool), clock, UuidGenerator, { AppSettings() }, config = config).also { closeables += it }
        val reader = RunSummaryReader(driver)
        fun last(active: String? = null) = assertIs<LastRun.Found>(reader.lastFinished(active)).summary
        fun runId() = assertNotNull(session.snapshot.value.runId)
        fun rows(runId: String) = spool.records(runId, 100_000)
        fun ack(rows: List<StoredRecord>) = spool.markAcked(rows.map { it.recordId }, now.get())
        fun purge() { now.addAndGet(1_000); spool.purgeAcked(0, null) }
    }

    private fun rev(params: List<ParameterDef>) = ProfileRevision(UuidGenerator.newId(), "standard", 1, "fp", params, 1L)
    private fun bind(vararg s: FakeSource) = s.map { SourceBinding(it, AcquisitionRequest(listOf("p"), 10.0)) }

    private fun waitFor(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!cond()) { check(System.currentTimeMillis() < end) { "condition not met in time" }; Thread.sleep(5) }
    }

    /** Waits until the source_state rows of [ch] end with [status] (state changes are collected asynchronously). */
    private fun Db.awaitState(ch: ChannelKind, status: SourceStatus) = waitFor {
        session.flush()
        rows(runId()).lastOrNull { it.eventType == "source_state" && it.dataJson!!.contains("\"${ch.name}\"") }
            ?.dataJson?.contains("\"${status.name}\"") == true
    }

    /** ECU 5, GNSS 3, IMU 0 observations in 10 s, stopped normally. */
    private fun Db.normalRun(): String {
        val ecu = FakeSource(ChannelKind.ECU); val gnss = FakeSource(ChannelKind.GNSS, Provenance.MEASURED); val imu = FakeSource(ChannelKind.IMU)
        session.start(rev(allParams), bind(ecu, gnss, imu))
        listOf(ChannelKind.ECU, ChannelKind.GNSS, ChannelKind.IMU).forEach { awaitState(it, SourceStatus.RUNNING) }
        ecu.emit(now.get(), 5); gnss.emit(now.get(), 3)
        val run = runId()
        now.addAndGet(10_000)
        session.stop()
        return run
    }

    @Test fun nothingRecordedAndUnreadableDatabase() {
        val db = Db()
        assertEquals(LastRun.None, db.reader.lastFinished(null))
        assertFalse(db.reader.hasObservation("x"))
        db.driver.close()
        assertEquals(LastRun.Unavailable, db.reader.lastFinished(null))
        assertFalse(db.reader.hasObservation("x"))
    }

    @Test fun normalRunIsComplete() {
        val db = Db()
        val run = db.normalRun()
        val s = db.last()
        assertEquals(run, s.runId)
        assertEquals(RunEnd.STOPPED, s.end)
        assertEquals(10_000L, s.durationMs)
        assertEquals(listOf(ChannelKind.ECU, ChannelKind.GNSS, ChannelKind.IMU), s.channels.map { it.channel })
        assertEquals(listOf<Long?>(5, 3, 0), s.channels.map { it.observations })
        assertEquals(listOf<Provenance?>(Provenance.SYNTHETIC, Provenance.MEASURED, Provenance.SYNTHETIC), s.channels.map { it.provenance })
        assertTrue(s.channels.all { it.disconnected == Tri.NO })
        assertEquals(listOf(Tri.NO, Tri.NO, Tri.YES), s.channels.map { it.neverRan })
        assertEquals(Tri.YES, s.valuesMissing) // the IMU never delivered
        assertEquals(Tri.NO, s.dropped); assertEquals(0L, s.droppedCount)
        assertEquals(RunSyncCounts(db.rows(run).size.toLong(), 0, 0, 0), s.sync)
        assertFalse(s.partlyPurged)
        assertTrue(db.reader.hasObservation(run))
    }

    @Test fun nothingIsMissingWhenEverySourceDelivered() {
        val db = Db()
        val ecu = FakeSource(ChannelKind.ECU)
        db.session.start(rev(SP.ECU_ALL), bind(ecu))
        ecu.emit(now.get())
        db.session.stop()
        assertEquals(Tri.NO, db.last().valuesMissing)
    }

    @Test fun devicePendingCountsEveryRun() {
        val db = Db()
        assertEquals(0L, db.reader.devicePending())
        db.normalRun(); db.normalRun()
        assertEquals(db.spool.stats().pendingRecords, db.reader.devicePending())
        db.driver.close()
        assertEquals(null, db.reader.devicePending())
    }

    @Test fun missingValuesAreReported() {
        val db = Db()
        val ecu = FakeSource(ChannelKind.ECU)
        db.session.start(rev(SP.ECU_ALL), bind(ecu))
        ecu.emit(now.get(), missing = listOf(MissingValue("q", "timeout")))
        db.session.stop()
        assertEquals(Tri.YES, db.last().valuesMissing)
        assertEquals(listOf(ChannelKind.ECU), db.last().channels.map { it.channel })
    }

    @Test fun purgeInTheMiddleMakesCountsUnknownButKeepsAckedTotal() {
        val db = Db()
        val run = db.normalRun()
        val rows = db.rows(run)
        db.ack(rows.filter { it.channel == ChannelKind.ECU }.take(3))
        db.purge()
        db.ack(rows.filter { it.channel == ChannelKind.ECU })
        val s = db.last()
        assertTrue(s.partlyPurged)
        assertEquals(RunEnd.STOPPED, s.end)
        assertEquals(10_000L, s.durationMs)
        assertEquals(listOf(ChannelKind.ECU, ChannelKind.GNSS, ChannelKind.IMU), s.channels.map { it.channel })
        assertTrue(s.channels.all { it.observations == null && it.disconnected == Tri.UNKNOWN })
        assertEquals(RunSyncCounts(rows.size - 5L, 5, 0, 0), s.sync) // 3 deleted + 2 still here
        assertEquals(Tri.UNKNOWN, s.valuesMissing)
        assertEquals(Tri.NO, s.dropped) // logging_stop carries the total
    }

    @Test fun purgedHeadKeepsChannelsFromRevisions() {
        val db = Db()
        val run = db.normalRun()
        db.ack(db.rows(run).filter { it.kind == RecordKind.EVENT && it.eventType != "logging_stop" })
        db.purge()
        val s = db.last()
        assertTrue(s.partlyPurged)
        assertEquals(listOf(ChannelKind.ECU, ChannelKind.GNSS, ChannelKind.IMU), s.channels.map { it.channel })
        assertEquals(listOf<Provenance?>(Provenance.SYNTHETIC, Provenance.MEASURED, null), s.channels.map { it.provenance })
        assertEquals(listOf(Tri.NO, Tri.NO, Tri.UNKNOWN), s.channels.map { it.neverRan })
    }

    @Test fun purgedTailLeavesTotalsAndEndUnknown() {
        val db = Db()
        val run = db.normalRun()
        db.ack(db.rows(run).takeLast(1))
        db.purge()
        val s = db.last()
        assertTrue(s.partlyPurged)
        assertEquals(RunEnd.UNKNOWN, s.end)
        assertEquals(10_000L, s.durationMs)
        assertNull(s.sync.acked)
        assertEquals(db.rows(run).size.toLong(), s.sync.pending)
        assertTrue(s.channels.all { it.observations == null })
        assertEquals(Tri.UNKNOWN, s.dropped); assertNull(s.droppedCount)
    }

    @Test fun fullyPurgedRunIsUnknownNotZero() {
        val db = Db()
        db.ack(db.rows(db.normalRun()))
        db.purge()
        val s = db.last()
        assertTrue(s.partlyPurged)
        assertEquals(RunSyncCounts(0, null, 0, 0), s.sync)
        assertEquals(3, s.channels.size)
        assertTrue(s.channels.all { it.observations == null && it.disconnected == Tri.UNKNOWN && it.neverRan == Tri.UNKNOWN })
        assertEquals(Tri.UNKNOWN, s.valuesMissing)
        assertEquals(10_000L, s.durationMs)
        assertTrue(RunSummaryText.lines(LastRun.Found(s), null).none { it.second.contains("0件") && !it.first.contains("同期") })
    }

    @Test fun interruptedRunSurvivesRestart() {
        val path = tmp.newFile("a.db").path
        val a = Db(path)
        val ecu = FakeSource(ChannelKind.ECU)
        a.session.start(rev(SP.ECU_ALL), bind(ecu))
        ecu.emit(t0 + 4_000, 4)
        a.session.flush()
        val run = a.runId()
        a.driver.close() // the process dies: no logging_stop, no end
        val s = Db(path).last()
        assertEquals(run, s.runId)
        assertEquals(RunEnd.INTERRUPTED, s.end)
        assertNotNull(s.durationMs)
        assertEquals(4L, s.channels.single().observations)
        assertEquals(Tri.UNKNOWN, s.channels.single().disconnected) // the last moments were never stored
        assertEquals(Tri.UNKNOWN, s.valuesMissing)
        assertFalse(s.partlyPurged)
    }

    @Test fun interruptedDurationEndsAtLastRecord() {
        val db = Db()
        db.spool.saveRun(RunInfo("r1", t0, null, null, null))
        assertNull(db.last().durationMs)
        insert(db, "r1", 0, t0 + 1_000); insert(db, "r1", 1, t0 + 7_000)
        assertEquals(7_000L, db.last().durationMs)
        assertEquals(2L, db.last().channels.single().observations)
        insert(db, "r1", 3, t0 + 8_000) // sequence 2 was purged; later ones may be gone too
        assertNull(db.last().durationMs)
        assertNull(db.last().sync.acked)
        assertTrue(db.last().partlyPurged)
    }

    @Test fun normalStopSurvivesReopen() {
        val path = tmp.newFile("b.db").path
        val a = Db(path)
        a.normalRun()
        val before = a.last()
        a.driver.close()
        assertEquals(before, Db(path).last())
    }

    /** Fails the next append on demand; [failEvent] also loses the write_failure event (disk full). */
    private class FailingSpool(private val real: Spool, private val failEvent: Boolean) : Spool by real {
        @Volatile var armed = false
        override fun append(records: List<StoredRecord>) {
            if (armed && (failEvent || records.none { it.eventType == "write_failure" })) throw SpoolWriteException("SECRET /data/x")
            real.append(records)
        }
    }

    @Test fun writeFailureLossIsNotMistakenForPurge() {
        lateinit var failing: FailingSpool
        val db = Db(config = SessionConfig(batchMaxDelayMs = 20)) { FailingSpool(it, false).also { f -> failing = f } }
        val ecu = FakeSource(ChannelKind.ECU)
        db.session.start(rev(SP.ECU_ALL), bind(ecu))
        db.awaitState(ChannelKind.ECU, SourceStatus.RUNNING)
        ecu.emit(now.get(), 2); db.session.flush()
        failing.armed = true
        ecu.emit(now.get(), 3)
        waitFor { db.session.snapshot.value.writeFailure != null }
        db.session.stop()
        val s = db.last()
        assertEquals(RunEnd.WRITE_FAILURE, s.end)
        assertFalse(s.partlyPurged)
        assertEquals(2L, s.channels.single().observations)
        assertEquals(0L, s.sync.acked)
        assertEquals(Tri.UNKNOWN, s.channels.single().disconnected)
        assertEquals(Tri.UNKNOWN, s.valuesMissing)
        assertEquals(Tri.UNKNOWN, s.dropped)
        // Lost and purged records stay separate.
        db.ack(db.rows(s.runId).take(1)); db.purge()
        val p = db.last()
        assertTrue(p.partlyPurged)
        assertEquals(1L, p.sync.acked)
        assertNull(p.channels.single().observations)
    }

    @Test fun writeFailureThatCouldNotBeRecordedIsNotCalledNormal() {
        lateinit var failing: FailingSpool
        val db = Db { FailingSpool(it, true).also { f -> failing = f } }
        val ecu = FakeSource(ChannelKind.ECU)
        db.session.start(rev(SP.ECU_ALL), bind(ecu))
        failing.armed = true
        ecu.emit(now.get())
        waitFor { db.session.snapshot.value.writeFailure != null }
        db.session.stop()
        val s = db.last()
        assertEquals(RunEnd.UNKNOWN, s.end)
        assertNull(s.sync.acked)
        assertNull(s.channels.single().observations)
    }

    @Test fun lostAckThenResendCountsOnce() {
        val db = Db()
        val run = db.normalRun()
        val rows = db.rows(run)
        val before = db.last() // ACK lost: everything still pending
        assertEquals(rows.size.toLong(), before.sync.pending)
        db.ack(rows.take(4)); db.ack(rows.take(6)) // resend overlaps
        val s = db.last()
        assertEquals(RunSyncCounts(rows.size - 6L, 6, 0, 0), s.sync)
        assertEquals(before.channels, s.channels)
    }

    @Test fun localOnlyGnssAndQuarantine() {
        val db = Db()
        db.spool.setGnssUploadEnabled(false)
        val run = db.normalRun()
        val ecu = db.rows(run).first { it.channel == ChannelKind.ECU }
        db.spool.quarantine(listOf(ecu.recordId), "SECRET", now.get())
        assertEquals(SyncState.QUARANTINED, db.spool.stateOf(ecu.recordId))
        val s = db.last()
        assertEquals(3L, s.sync.localOnly); assertEquals(1L, s.sync.quarantined)
        assertEquals(3L, s.channels.first { it.channel == ChannelKind.GNSS }.observations)
        assertTrue(RunSummaryText.lines(LastRun.Found(s), 1).toMap().getValue("この記録の同期").contains("端末内のみ 3件（GNSS送信OFF"))
    }

    @Test fun runCountsDifferFromDeviceTotalAndActiveRunIsExcluded() {
        val db = Db()
        val first = db.normalRun()
        val second = db.normalRun()
        val s = db.last()
        assertEquals(second, s.runId)
        val device = db.spool.stats().pendingRecords
        assertEquals(db.rows(second).size.toLong(), s.sync.pending)
        assertEquals(device, s.sync.pending + db.rows(first).size)
        val lines = RunSummaryText.lines(LastRun.Found(s), device).toMap()
        assertTrue(lines.getValue("この記録の同期").contains("未送信 ${s.sync.pending}件"))
        assertEquals("${device}件", lines.getValue("端末全体の未送信（全記録の合計）"))

        db.session.start(rev(SP.ECU_ALL), bind(FakeSource(ChannelKind.ECU)))
        val active = db.runId()
        assertEquals(second, db.last(active).runId)
        assertEquals(active, db.last(null).runId)
        assertFalse(db.reader.hasObservation(active))
    }

    @Test fun clockGoingBackwards() {
        val db = Db()
        db.normalRun()
        now.set(t0 - 86_400_000) // the next run starts "earlier" but is still the latest
        val ecu = FakeSource(ChannelKind.ECU)
        db.session.start(rev(SP.ECU_ALL), bind(ecu))
        ecu.emit(now.get())
        val run = db.runId()
        now.addAndGet(-5_000)
        db.session.stop()
        val s = db.last()
        assertEquals(run, s.runId)
        assertEquals(RunEnd.STOPPED, s.end)
        assertNull(s.durationMs)
        assertEquals(1L, s.channels.single().observations)
    }

    @Test fun disconnectionIsFoundAndSurvivesPurge() {
        val db = Db()
        val ecu = FakeSource(ChannelKind.ECU); val imu = FakeSource(ChannelKind.IMU)
        db.session.start(rev(SP.ECU_ALL + SP.IMU_ALL), bind(ecu, imu))
        db.awaitState(ChannelKind.ECU, SourceStatus.RUNNING); db.awaitState(ChannelKind.IMU, SourceStatus.RUNNING)
        ecu.emit(now.get()); imu.emit(now.get())
        ecu.state.value = SourceState(SourceStatus.ERROR, "SECRET")
        db.awaitState(ChannelKind.ECU, SourceStatus.ERROR)
        db.session.stop()
        assertEquals(listOf(Tri.YES, Tri.NO), db.last().channels.map { it.disconnected })
        db.ack(db.rows(db.last().runId).filter { it.kind == RecordKind.OBSERVATION }); db.purge()
        assertEquals(listOf(Tri.YES, Tri.UNKNOWN), db.last().channels.map { it.disconnected })
        assertEquals("あり（ECU）、IMUは不明", RunSummaryText.lines(LastRun.Found(db.last()), null).toMap()["切断"])
    }

    @Test fun reconnectInOneSegmentIsADisconnectButProfileSwitchIsNot() {
        val db = Db()
        val a = FakeSource(ChannelKind.ECU)
        db.session.start(rev(SP.ECU_ALL), bind(a))
        db.awaitState(ChannelKind.ECU, SourceStatus.RUNNING)
        val b = FakeSource(ChannelKind.ECU, onStart = SourceStatus.CONNECTING)
        db.session.switchProfile(rev(SP.ECU_ALL.take(2)), bind(b))
        db.awaitState(ChannelKind.ECU, SourceStatus.CONNECTING)
        b.state.value = SourceState(SourceStatus.RUNNING)
        db.awaitState(ChannelKind.ECU, SourceStatus.RUNNING)
        assertEquals(1, db.last().channels.size)
        db.session.flush()
        db.session.stop()
        assertEquals(Tri.NO, db.last().channels.single().disconnected)

        val c = FakeSource(ChannelKind.ECU)
        db.session.start(rev(SP.ECU_ALL), bind(c))
        db.awaitState(ChannelKind.ECU, SourceStatus.RUNNING)
        c.state.value = SourceState(SourceStatus.CONNECTING)
        db.awaitState(ChannelKind.ECU, SourceStatus.CONNECTING)
        db.session.stop()
        assertEquals(Tri.YES, db.last().channels.single().disconnected)
    }

    @Test fun sourceThatFailedFromTheStartNeverRan() {
        val db = Db()
        db.session.start(rev(SP.GNSS_ALL), bind(FakeSource(ChannelKind.GNSS, onStart = SourceStatus.PERMISSION_DENIED)))
        db.awaitState(ChannelKind.GNSS, SourceStatus.PERMISSION_DENIED)
        db.session.stop()
        val c = db.last().channels.single()
        assertEquals(0L, c.observations)
        assertEquals(Tri.YES, c.neverRan)
        assertEquals(Tri.NO, c.disconnected)
    }

    @Test fun ecuProgressAndClassifiedErrorsOfTheRun() {
        val db = Db()
        fun run(vararg states: SourceState, values: Int = 0): RunSummary {
            val ecu = FakeSource(ChannelKind.ECU, onStart = SourceStatus.CONNECTING)
            db.session.start(rev(allParams), bind(ecu))
            db.awaitState(ChannelKind.ECU, SourceStatus.CONNECTING)
            for (s in states) { ecu.state.value = s; db.awaitState(ChannelKind.ECU, s.status) }
            if (values > 0) ecu.emit(now.get(), values)
            now.addAndGet(1_000)
            db.session.stop()
            return db.last()
        }
        val silent = run(SourceState(SourceStatus.ERROR, "ECU init failed (TIMEOUT: x)"), SourceState(SourceStatus.CONNECTING),
            SourceState(SourceStatus.ERROR, "vehicle link refused for safety: reconnect limit reached (3 in a row)"))
        assertEquals(EcuReach.NOT_CONNECTED, silent.ecuReach)
        assertEquals(Tri.YES, silent.valuesMissing) // nothing was ever read, although polling never reported a gap
        assertEquals(listOf(DiagIssue.ECU_INIT_FAILED, DiagIssue.ECU_LINK_REFUSED), silent.ecuIssues)
        assertEquals(listOf(DiagIssue.ADAPTER_OPEN_FAILED), run(SourceState(SourceStatus.UNAVAILABLE, "x")).ecuIssues)
        assertEquals(EcuReach.CONNECTED_NO_VALUE, run(SourceState(SourceStatus.RUNNING)).ecuReach)
        // The ECU answered, but the plan was refused: never shown as "no answer".
        for (d in listOf("ECU plan refused after init: x", "none of the requested parameters is readable for this ECU")) {
            val refused = run(SourceState(SourceStatus.ERROR, d))
            assertEquals(EcuReach.CONNECTED_NO_VALUE, refused.ecuReach)
            assertEquals(listOf(DiagIssue.ECU_PLAN_REFUSED), refused.ecuIssues)
        }
        assertEquals(null, run(SourceState(SourceStatus.ERROR, "too many ECU parameters: 30 > 20")).ecuReach)
        val ok = run(SourceState(SourceStatus.RUNNING), values = 2)
        assertEquals(EcuReach.VALUES_STORED, ok.ecuReach)
        assertEquals(emptyList(), ok.ecuIssues) // nothing carried over from the earlier runs
    }

    @Test fun queueDropsAreCounted() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val db = Db(config = SessionConfig(queueCapacity = 2, batchMaxRecords = 1)) { real ->
            object : Spool by real {
                override fun append(records: List<StoredRecord>) {
                    if (records.any { it.kind == RecordKind.OBSERVATION }) { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
                    real.append(records)
                }
            }
        }
        val ecu = FakeSource(ChannelKind.ECU)
        db.session.start(rev(SP.ECU_ALL), bind(ecu))
        ecu.emit(now.get())
        entered.await(5, TimeUnit.SECONDS)
        ecu.emit(now.get(), 12)
        val expected = db.session.snapshot.value.dropCount
        release.countDown()
        db.session.stop()
        assertTrue(expected > 0)
        val s = db.last()
        assertEquals(Tri.YES, s.dropped); assertEquals(expected, s.droppedCount)
    }

    @Test fun tooManyStateEventsAreUnknown() {
        val db = Db()
        db.spool.saveRun(RunInfo("r1", t0, null, null, null))
        sql(db, "source_state", "{\"channel\":\"ECU\",\"status\":\"CONNECTING\"}", 0, 2_100)
        sql(db, "logging_stop", "{\"drop_count\":0}", 2_101, 2_101)
        db.spool.endRun("r1", t0 + 5)
        val s = db.last()
        assertEquals(RunEnd.STOPPED, s.end)
        assertFalse(s.partlyPurged)
        assertEquals(Tri.UNKNOWN, s.channels.single().disconnected)
        assertEquals(Tri.YES, s.valuesMissing)
    }

    @Test fun largeRunIsAggregatedQuickly() {
        val db = Db(tmp.newFile("big.db").path)
        db.spool.saveRun(RunInfo("r1", t0, null, null, null))
        sql(db, "logging_start", "{\"sources\":[{\"channel\":\"ECU\",\"provenance\":\"SYNTHETIC\"}]}", 0, 0)
        db.driver.execute(
            "WITH RECURSIVE c(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM c WHERE i < 200000) INSERT INTO records(record_id, run_id, " +
                "segment_id, sequence, kind, channel, provenance, captured_at_ms, values_json, eligibility, state, approx_bytes) " +
                "SELECT 'id-'||i,'r1','s',i,'OBSERVATION','ECU','SYNTHETIC',$t0+i,?,'SENDABLE',CASE WHEN i%2=0 THEN 'ACKED' ELSE 'PENDING' END,400 FROM c",
            listOf("[" + List(12) { "{\"p\":\"param_$it\",\"v\":123.456}" }.joinToString(",") + "]"),
        )
        sql(db, "logging_stop", "{\"drop_count\":0}", 200_001, 200_001)
        db.spool.endRun("r1", t0 + 300_000)
        val start = System.nanoTime()
        val s = db.last()
        println("RunSummaryReader 200k rows: ${(System.nanoTime() - start) / 1_000_000} ms")
        assertEquals(200_000L, s.channels.single().observations)
        assertEquals(RunSyncCounts(100_002, 100_000, 0, 0), s.sync)
        assertEquals(300_000L, s.durationMs)
    }

    private fun insert(db: Db, run: String, seq: Long, at: Long) = db.driver.execute(
        "INSERT INTO records(record_id, run_id, sequence, kind, channel, provenance, captured_at_ms, eligibility, state, approx_bytes) " +
            "VALUES (?,?,?,'OBSERVATION','ECU','SYNTHETIC',?,'SENDABLE','PENDING',1)",
        listOf(UuidGenerator.newId(), run, seq, at),
    )

    private fun sql(db: Db, type: String, data: String, from: Long, to: Long) = db.driver.transaction {
        for (i in from..to) db.driver.execute(
            "INSERT INTO records(record_id, run_id, sequence, kind, channel, provenance, captured_at_ms, event_type, data_json, " +
                "eligibility, state, approx_bytes) VALUES (?,'r1',?,'EVENT','AGENT','SYNTHETIC',?,?,?,'SENDABLE','PENDING',1)",
            listOf("e-$i", i, t0 + i, type, data),
        )
    }
}
