package io.github.zawa356.romlogger.core.acquisition

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.EventTypes
import io.github.zawa356.romlogger.core.model.MissingValue
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.StandardParameters as SP
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import io.github.zawa356.romlogger.core.spool.Spool
import io.github.zawa356.romlogger.core.spool.SpoolWriteException
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionManagerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val now = AtomicLong(1_700_000_000_000L)
    private val clock = Clock { now.get() }
    private val dev = "00000000-0000-4000-8000-0000000000d1"
    private val veh = "00000000-0000-4000-8000-0000000000e1"
    private val settings = AppSettings(deviceId = dev, vehicleId = veh)
    private val closeables = ArrayList<AutoCloseable>()

    @After fun tearDown() { closeables.asReversed().forEach { it.close() } }

    private fun rev(id: String = UuidGenerator.newId(), params: List<io.github.zawa356.romlogger.core.model.ParameterDef> = SP.ECU_ALL) =
        ProfileRevision(id, "standard", 1, "synthetic-fp", params, 1L)

    private fun session(spool: Spool, config: SessionConfig = SessionConfig(), s: AppSettings = settings) =
        SessionManager(spool, clock, UuidGenerator, { s }, config = config).also { closeables += it }

    private fun spool(path: String = ":memory:"): SqliteSpool {
        val d = JdbcSqlDriver(path); closeables += d
        return SqliteSpool(d, clock)
    }

    /** Hand-driven source for precise tests. */
    private class FakeSource(override val channel: ChannelKind, override val provenance: Provenance = Provenance.SYNTHETIC) : AcquisitionSource {
        val st = MutableStateFlow(SourceState(SourceStatus.IDLE))
        override val state: StateFlow<SourceState> = st
        @Volatile var sink: ObservationSink? = null
        override fun start(request: AcquisitionRequest, sink: ObservationSink) { this.sink = sink; st.value = SourceState(SourceStatus.RUNNING) }
        override fun stop() { sink = null; st.value = SourceState(SourceStatus.IDLE) }
        fun emit(at: Long, vararg values: Pair<String, Double>, missing: List<MissingValue> = emptyList()) {
            sink?.onObservation(RawObservation(channel, provenance, at, values.map { ParamValue(it.first, it.second) }, missing))
        }
    }

    private fun bind(src: AcquisitionSource, ids: List<String>, hz: Double = 10.0) = SourceBinding(src, AcquisitionRequest(ids, hz))

    private fun allRecords(spool: Spool, runId: String) = spool.records(runId, limit = 100_000)

    private fun waitFor(timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "condition not met in time" }
            Thread.sleep(10)
        }
    }

    @Test fun peaksCoverEverySampleOfTheRunAndCanBeCleared() {
        val s = session(spool())
        val ecu = FakeSource(ChannelKind.ECU)
        fun peak() = s.snapshot.value.peaks["ecu.boost"]
        s.start(rev(params = SP.ECU_ALL), listOf(bind(ecu, listOf("ecu.boost"))))
        for (v in listOf(10.0, 95.0, -60.0, 20.0)) ecu.emit(now.get(), "ecu.boost" to v)
        assertEquals(ValuePeak(-60.0, 95.0), peak())
        s.clearPeaks()
        assertEquals(null, peak())
        ecu.emit(now.get(), "ecu.boost" to 5.0)
        assertEquals(ValuePeak(5.0, 5.0), peak())
        s.stop()
        assertEquals(ValuePeak(5.0, 5.0), peak(), "still readable after the drive")
        s.start(rev(params = SP.ECU_ALL), listOf(bind(FakeSource(ChannelKind.ECU), listOf("ecu.boost"))))
        assertEquals(null, peak())
        s.stop()
    }

    @Test fun sequenceIsUniqueAcrossChannelsAndKinds() {
        val sp = spool()
        val s = session(sp)
        val ticker = ManualTicker(now.get())
        val ecu = MockEcuSource(ticker); val gnss = MockGnssSource(ticker); val imu = MockImuSource(ticker)
        val r = rev(params = SP.ECU_ALL + SP.GNSS_ALL + SP.IMU_ALL)
        s.start(r, listOf(
            bind(ecu, SP.ECU_ALL.map { it.parameterId }, 10.0),
            bind(gnss, SP.GNSS_ALL.map { it.parameterId }, 1.0),
            bind(imu, SP.IMU_ALL.map { it.parameterId }, 20.0),
        ))
        ticker.advanceBy(2_000)
        s.stop()
        val runId = s.snapshot.value.runId!!
        val recs = allRecords(sp, runId)
        assertEquals((0L until recs.size).toList(), recs.map { it.sequence })
        val kinds = recs.groupBy { it.kind }
        assertTrue(kinds.containsKey(RecordKind.EVENT))
        val obsByChannel = kinds.getValue(RecordKind.OBSERVATION).groupBy { it.channel }
        assertEquals(21, obsByChannel.getValue(ChannelKind.ECU).size)
        assertEquals(3, obsByChannel.getValue(ChannelKind.GNSS).size)
        assertEquals(41, obsByChannel.getValue(ChannelKind.IMU).size)
        // eligibility and provenance
        assertTrue(obsByChannel.getValue(ChannelKind.ECU).all { it.eligibility == SyncEligibility.SENDABLE })
        // S2-B: GNSS/IMU are SENDABLE in their own single-sensor revision and segment.
        assertTrue((obsByChannel.getValue(ChannelKind.GNSS) + obsByChannel.getValue(ChannelKind.IMU)).all { it.eligibility == SyncEligibility.SENDABLE })
        assertTrue(recs.all { it.provenance == Provenance.SYNTHETIC })
        assertTrue(kinds.getValue(RecordKind.EVENT).all { it.channel == ChannelKind.AGENT && it.eligibility == SyncEligibility.SENDABLE && it.profileRevisionId == null })
        assertTrue(obsByChannel.getValue(ChannelKind.ECU).all { it.profileRevisionId == r.profileRevisionId && it.segmentId == obsByChannel.getValue(ChannelKind.ECU).first().segmentId })
        assertTrue(kinds.getValue(RecordKind.EVENT).all { it.segmentId == null || it.segmentId == obsByChannel.getValue(ChannelKind.ECU).first().segmentId })
        for ((ch, all) in listOf(ChannelKind.GNSS to SP.GNSS_ALL, ChannelKind.IMU to SP.IMU_ALL)) {
            val list = obsByChannel.getValue(ch)
            val revId = list.map { it.profileRevisionId }.toSet().single()!!
            val segId = list.map { it.segmentId }.toSet().single()!!
            assertNotEquals(r.profileRevisionId, revId)
            val child = sp.profileRevision(revId)!!
            assertEquals(all, child.parameters, "$ch revision holds only its own parameters")
            assertEquals(r.profileId, child.profileId); assertEquals(r.fingerprint, child.fingerprint)
            assertTrue(recs.any { it.eventType == EventTypes.SEGMENT_START && it.dataJson!!.contains(segId) && it.dataJson!!.contains("\"channel\":\"$ch\"") })
        }
        val types = recs.mapNotNull { it.eventType }
        assertEquals(EventTypes.LOGGING_START, types.first())
        assertEquals(EventTypes.LOGGING_STOP, types.last())
        assertTrue(EventTypes.SEGMENT_START in types && EventTypes.SOURCE_STATE in types)
        // run saved with the provisioned assignment and ended
        val run = sp.run(runId)!!
        assertEquals(dev, run.deviceId); assertEquals(veh, run.vehicleId); assertNotNull(run.endedAtMs)
        assertEquals(LoggerState.STOPPED, s.snapshot.value.loggerState)
    }

    @Test fun sensorWithoutItsRevisionParametersStaysLocalOnly() {
        val sp = spool()
        val s = session(sp)
        val gnss = FakeSource(ChannelKind.GNSS)
        s.start(rev(params = SP.ECU_ALL), listOf(bind(gnss, SP.GNSS_ALL.map { it.parameterId }, 1.0)))
        gnss.emit(now.get(), SP.GNSS_LAT.parameterId to 0.0, SP.GNSS_LON.parameterId to 0.0)
        s.stop()
        val obs = allRecords(sp, s.snapshot.value.runId!!).filter { it.kind == RecordKind.OBSERVATION }
        assertEquals(1, obs.size)
        assertEquals(SyncEligibility.LOCAL_ONLY, obs.single().eligibility)
    }

    @Test fun switchCreatesNewSensorRevisionsAndSegments() {
        val sp = spool()
        val s = session(sp)
        val imu = FakeSource(ChannelKind.IMU)
        s.start(rev(params = SP.IMU_ALL), listOf(bind(imu, SP.IMU_ALL.map { it.parameterId })))
        imu.emit(now.get(), SP.ACC_Z.parameterId to 9.8)
        s.switchProfile(rev(params = SP.IMU_ALL), listOf(bind(imu, SP.IMU_ALL.map { it.parameterId })))
        imu.emit(now.get() + 50, SP.ACC_Z.parameterId to 9.7)
        s.stop()
        val obs = allRecords(sp, s.snapshot.value.runId!!).filter { it.kind == RecordKind.OBSERVATION }
        assertEquals(2, obs.size)
        assertNotEquals(obs[0].segmentId, obs[1].segmentId)
        assertNotEquals(obs[0].profileRevisionId, obs[1].profileRevisionId)
        assertTrue(obs.all { it.eligibility == SyncEligibility.SENDABLE })
    }

    @Test fun profileSwitchCreatesNewSegmentAndKeepsOldData() {
        val sp = spool()
        val s = session(sp)
        val ecu = FakeSource(ChannelKind.ECU)
        val r1 = rev(); val r2 = rev(params = listOf(SP.ENGINE_SPEED))
        s.start(r1, listOf(bind(ecu, listOf(SP.ENGINE_SPEED.parameterId, SP.BOOST.parameterId))))
        ecu.emit(now.get(), SP.ENGINE_SPEED.parameterId to 900.0, SP.BOOST.parameterId to -50.0)
        val seg1 = s.snapshot.value.segmentId
        s.switchProfile(r2, listOf(bind(ecu, listOf(SP.ENGINE_SPEED.parameterId))))
        val seg2 = s.snapshot.value.segmentId
        assertNotEquals(seg1, seg2)
        assertEquals(r2.profileRevisionId, s.snapshot.value.profileRevisionId)
        ecu.emit(now.get() + 100, SP.ENGINE_SPEED.parameterId to 950.0)
        s.stop()
        val obs = allRecords(sp, s.snapshot.value.runId!!).filter { it.kind == RecordKind.OBSERVATION }
        assertEquals(2, obs.size)
        assertEquals(seg1, obs[0].segmentId); assertEquals(r1.profileRevisionId, obs[0].profileRevisionId)
        assertEquals(2, obs[0].values.size)
        assertEquals(seg2, obs[1].segmentId); assertEquals(r2.profileRevisionId, obs[1].profileRevisionId)
        assertEquals(r1, sp.profileRevision(r1.profileRevisionId))
        assertEquals(r2, sp.profileRevision(r2.profileRevisionId))
        val segStarts = allRecords(sp, s.snapshot.value.runId!!).filter { it.eventType == EventTypes.SEGMENT_START }
        assertEquals(listOf(seg1, seg2), segStarts.map { it.segmentId })
    }

    @Test fun restartAfterReopenCreatesNewRunWithFreshSequence() {
        val path = tmp.newFile("spool.db").absolutePath
        val ecu = FakeSource(ChannelKind.ECU)
        val r = rev()
        val run1: String
        JdbcSqlDriver(path).use { d ->
            val sp = SqliteSpool(d, clock)
            // Simulated crash: no stop()/close(); the (daemon) writer is simply abandoned.
            val s = SessionManager(sp, clock, UuidGenerator, { settings })
            s.start(r, listOf(bind(ecu, listOf(SP.ENGINE_SPEED.parameterId))))
            ecu.emit(now.get(), SP.ENGINE_SPEED.parameterId to 1000.0)
            s.flush()
            run1 = s.snapshot.value.runId!!
            ecu.stop()
        }
        JdbcSqlDriver(path).use { d ->
            val sp = SqliteSpool(d, clock)
            assertTrue(sp.records(run1).any { it.kind == RecordKind.OBSERVATION })
            assertNull(sp.run(run1)!!.endedAtMs)
            SessionManager(sp, clock, UuidGenerator, { settings }).use { s ->
                s.start(r, listOf(bind(ecu, listOf(SP.ENGINE_SPEED.parameterId))))
                ecu.emit(now.get(), SP.ENGINE_SPEED.parameterId to 1100.0)
                s.stop()
                val run2 = s.snapshot.value.runId!!
                assertNotEquals(run1, run2)
                assertEquals(0L, sp.records(run2).first().sequence)
                assertEquals(1, sp.records(run2).count { it.kind == RecordKind.OBSERVATION })
            }
        }
    }

    @Test fun stopThenStartMakesNewRun() {
        val sp = spool()
        val s = session(sp)
        val ecu = FakeSource(ChannelKind.ECU)
        s.start(rev(), listOf(bind(ecu, listOf(SP.ENGINE_SPEED.parameterId))))
        val run1 = s.snapshot.value.runId
        s.stop()
        ecu.emit(now.get(), SP.ENGINE_SPEED.parameterId to 1.0) // after stop: ignored
        s.start(rev(), listOf(bind(ecu, listOf(SP.ENGINE_SPEED.parameterId))))
        val run2 = s.snapshot.value.runId
        s.stop()
        assertNotEquals(run1, run2)
        assertEquals(0, allRecords(sp, run1!!).count { it.kind == RecordKind.OBSERVATION })
        assertEquals(0L, allRecords(sp, run2!!).first().sequence)
    }

    /** Spool whose append can be blocked or made to fail. */
    private class ControlledSpool(val inner: Spool) : Spool by inner {
        @Volatile var gate: CountDownLatch? = null
        val failObservations = AtomicBoolean(false)
        override fun append(records: List<StoredRecord>) {
            gate?.await(10, TimeUnit.SECONDS)
            if (failObservations.get() && records.any { it.kind == RecordKind.OBSERVATION }) {
                throw SpoolWriteException("disk full (simulated)")
            }
            inner.append(records)
        }
    }

    @Test fun queueOverflowCountsDropsAndWritesGap() {
        val sp = ControlledSpool(spool())
        val s = session(sp, SessionConfig(queueCapacity = 8, batchMaxRecords = 4))
        val ecu = FakeSource(ChannelKind.ECU)
        s.start(rev(), listOf(bind(ecu, listOf(SP.ENGINE_SPEED.parameterId))))
        s.flush()
        val latch = CountDownLatch(1)
        sp.gate = latch
        ecu.emit(now.get(), SP.ENGINE_SPEED.parameterId to 1.0)
        Thread.sleep(300) // writer is now blocked inside append()
        repeat(40) { ecu.emit(now.get() + 1 + it, SP.ENGINE_SPEED.parameterId to it.toDouble()) }
        val drops = s.snapshot.value.dropCount
        assertTrue(drops >= 40 - 8 - 1, "drops=$drops")
        sp.gate = null
        latch.countDown()
        s.stop()
        val recs = allRecords(sp, s.snapshot.value.runId!!)
        val gaps = recs.filter { it.kind == RecordKind.GAP }
        assertEquals(1, gaps.size)
        assertEquals(EventTypes.QUEUE_DROP, gaps[0].eventType)
        assertTrue(gaps[0].dataJson!!.contains("\"dropped_observations\":$drops"), gaps[0].dataJson)
        assertEquals(41 - drops, recs.count { it.kind == RecordKind.OBSERVATION }.toLong())
        assertEquals((0L until recs.size).toList(), recs.map { it.sequence })
    }

    @Test fun writeFailureMovesToErrorStopsSourcesAndRecordsEvent() {
        val sp = ControlledSpool(spool())
        val s = session(sp)
        val ecu = FakeSource(ChannelKind.ECU)
        s.start(rev(), listOf(bind(ecu, listOf(SP.ENGINE_SPEED.parameterId))))
        sp.failObservations.set(true)
        ecu.emit(now.get(), SP.ENGINE_SPEED.parameterId to 1.0)
        waitFor { s.snapshot.value.loggerState == LoggerState.ERROR }
        val snap = s.snapshot.value
        assertNotNull(snap.writeFailure)
        assertTrue(snap.writeFailure!!.contains("disk full"))
        assertEquals(SourceStatus.IDLE, ecu.state.value.status)
        assertNull(ecu.sink)
        val recs = allRecords(sp, snap.runId!!)
        assertEquals(1, recs.count { it.eventType == EventTypes.WRITE_FAILURE })
        assertEquals(0, recs.count { it.kind == RecordKind.OBSERVATION })
        s.stop()
        assertEquals(LoggerState.ERROR, s.snapshot.value.loggerState)
        assertNotNull(sp.run(snap.runId!!)!!.endedAtMs)
    }

    @Test fun missingValuesAreNotZeroFilledAndProduceEvent() {
        val sp = spool()
        val s = session(sp)
        val ecu = FakeSource(ChannelKind.ECU)
        val ids = listOf(SP.ENGINE_SPEED.parameterId, SP.BOOST.parameterId)
        s.start(rev(), listOf(bind(ecu, ids)))
        ecu.emit(now.get(), SP.ENGINE_SPEED.parameterId to 1000.0, missing = listOf(MissingValue(SP.BOOST.parameterId, "timeout")))
        ecu.emit(now.get() + 10, missing = ids.map { MissingValue(it, "timeout") }) // nothing at all
        s.stop()
        val recs = allRecords(sp, s.snapshot.value.runId!!)
        val obs = recs.filter { it.kind == RecordKind.OBSERVATION }
        assertEquals(1, obs.size)
        assertEquals(listOf(SP.ENGINE_SPEED.parameterId), obs[0].values.map { it.parameterId })
        val missingEvents = recs.filter { it.eventType == EventTypes.VALUES_MISSING }
        assertEquals(1, missingEvents.size) // second one rate-limited
        assertTrue(missingEvents[0].dataJson!!.contains("\"ecu.boost\":\"timeout\""))
        assertNull(s.snapshot.value.latest[SP.BOOST.parameterId])
    }

    @Test fun partsOfOneCycleCountOnceInTheRate() {
        val s = session(spool())
        val ecu = FakeSource(ChannelKind.ECU)
        s.start(rev(), listOf(bind(ecu, SP.ECU_ALL.map { it.parameterId })))
        for (i in 1..20) {
            now.addAndGet(500)
            for (part in 0..3) ecu.sink!!.onObservation(RawObservation(ChannelKind.ECU, Provenance.SYNTHETIC, now.get(),
                listOf(ParamValue(SP.ECU_ALL[part].parameterId, 1.0)), continuesCycle = part > 0))
        }
        assertTrue(s.snapshot.value.recentHz!! in 1.8..2.2, "hz=${s.snapshot.value.recentHz}")
        assertEquals(4, s.snapshot.value.latest.size)
        s.stop()
    }

    @Test fun snapshotTracksLatestSourcesAndRate() {
        val sp = spool()
        val s = session(sp)
        val ticker = ManualTicker(now.get())
        val ecu = MockEcuSource(ticker)
        s.start(rev(), listOf(bind(ecu, SP.ECU_ALL.map { it.parameterId }, 10.0)))
        for (i in 1..30) { now.addAndGet(100); ticker.advanceTo(now.get()) }
        val snap = s.snapshot.value
        assertEquals(LoggerState.LOGGING, snap.loggerState)
        assertEquals(SourceStatus.RUNNING, snap.sources[ChannelKind.ECU]?.status)
        val rpm = snap.latest.getValue(SP.ENGINE_SPEED.parameterId)
        assertEquals(Provenance.SYNTHETIC, rpm.provenance)
        assertEquals(ChannelKind.ECU, rpm.channel)
        assertEquals(now.get(), snap.lastObservedAtMs)
        assertTrue(snap.recentHz!! in 9.0..11.0, "hz=${snap.recentHz}")
        ecu.injectState(SourceStatus.ERROR, "injected")
        waitFor { s.snapshot.value.sources[ChannelKind.ECU]?.status == SourceStatus.ERROR }
        s.stop()
        val states = allRecords(sp, snap.runId!!).filter { it.eventType == EventTypes.SOURCE_STATE }
        assertTrue(states.any { it.dataJson!!.contains("\"ERROR\"") }, states.toString())
    }

    @Test fun unprovisionedSettingsStoreNullAssignment() {
        val sp = spool()
        val s = session(sp, s = AppSettings())
        s.start(rev(), listOf(bind(FakeSource(ChannelKind.ECU), listOf(SP.ENGINE_SPEED.parameterId))))
        s.stop()
        val run = sp.run(s.snapshot.value.runId!!)!!
        assertNull(run.deviceId); assertNull(run.vehicleId)
    }
}
