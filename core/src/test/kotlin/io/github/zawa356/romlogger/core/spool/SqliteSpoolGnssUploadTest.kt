package io.github.zawa356.romlogger.core.spool

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.RunInfo
import io.github.zawa356.romlogger.core.model.SegmentInfo
import io.github.zawa356.romlogger.core.model.StandardParameters as SP
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * S3-D(1) GNSS upload ON/OFF at the spool (docs/design/s3-d-gnss-upload-toggle.md D-1).
 * OFF turns every not-yet-sent GNSS observation into LOCAL_ONLY (also those appended later);
 * ON never turns them back. Synthetic values only (0°N 0°E, open sea).
 */
class SqliteSpoolGnssUploadTest {
    @get:Rule val tmp = TemporaryFolder()

    private val clock = io.github.zawa356.romlogger.core.util.Clock { 1_000_000L }
    private val dev = "00000000-0000-4000-8000-0000000000d1"
    private val veh = "00000000-0000-4000-8000-0000000000e1"
    private val scope = "https://a.example|$dev|$veh"
    private val ecuRev = ProfileRevision("00000000-0000-4000-8000-000000000a01", "standard", 1, "synthetic-fp",
        listOf(SP.ENGINE_SPEED), 1L)
    private val gnssRev = ProfileRevision("00000000-0000-4000-8000-000000000a02", "standard", 1, "synthetic-fp",
        listOf(SP.GNSS_LAT, SP.GNSS_LON), 1L)
    private val imuRev = ProfileRevision("00000000-0000-4000-8000-000000000a03", "standard", 1, "synthetic-fp",
        listOf(SP.ACC_X), 1L)
    private val run = "00000000-0000-4000-8000-0000000000f1"
    private var idCounter = 0
    private var seq = 0L

    private fun id() = "00000000-0000-4000-8000-%012d".format(++idCounter)

    private fun newSpool(driver: JdbcSqlDriver = JdbcSqlDriver()) = SqliteSpool(driver, clock).also { it.setup() }

    private fun SqliteSpool.setup() {
        saveRun(RunInfo(run, 0, null, dev, veh))
        listOf(ecuRev, gnssRev, imuRev).forEach {
            saveProfileRevision(it)
            saveSegment(SegmentInfo("seg-${it.profileRevisionId}", run, it.profileRevisionId, 0))
            markProfileRegistered(it.profileRevisionId, scope, 0)
        }
    }

    private fun rec(channel: ChannelKind, rev: ProfileRevision, values: List<ParamValue>,
                    eligibility: SyncEligibility = SyncEligibility.SENDABLE): StoredRecord {
        val s = seq++
        return StoredRecord(id(), run, "seg-${rev.profileRevisionId}", s, RecordKind.OBSERVATION, channel,
            Provenance.SYNTHETIC, s, rev.profileRevisionId, values, eligibility = eligibility)
    }

    private fun gnss() = rec(ChannelKind.GNSS, gnssRev,
        listOf(ParamValue(SP.GNSS_LAT.parameterId, 0.001), ParamValue(SP.GNSS_LON.parameterId, 0.001)))
    private fun ecu() = rec(ChannelKind.ECU, ecuRev, listOf(ParamValue(SP.ENGINE_SPEED.parameterId, 2000.0)))
    private fun imu() = rec(ChannelKind.IMU, imuRev, listOf(ParamValue(SP.ACC_X.parameterId, 0.1)))

    /** A GNSS-related event without coordinates (segment_start etc.): still sent while OFF (user decision 2026-12-20). */
    private fun gnssEvent(): StoredRecord {
        val s = seq++
        return StoredRecord(id(), run, "seg-${gnssRev.profileRevisionId}", s, RecordKind.EVENT, ChannelKind.GNSS,
            Provenance.SYNTHETIC, s, null, eventType = "segment_start", dataJson = """{"channel":"GNSS"}""",
            eligibility = SyncEligibility.SENDABLE)
    }

    private fun SqliteSpool.candidateIds() =
        nextBatchCandidates(1000, false, dev, veh, scope).map { it.recordId }.toSet()

    @Test fun uploadIsEnabledByDefault() {
        val s = newSpool()
        assertTrue(s.isGnssUploadEnabled())
        val g = gnss()
        s.append(listOf(g))
        assertEquals(SyncState.PENDING, s.stateOf(g.recordId))
    }

    @Test fun gnssAppendedWhileUploadOffIsLocalOnly() {
        val s = newSpool()
        s.setGnssUploadEnabled(false)
        val g = gnss(); val e = ecu(); val i = imu(); val ev = gnssEvent()
        s.append(listOf(g, e, i, ev))
        assertEquals(SyncState.LOCAL_ONLY, s.stateOf(g.recordId))
        assertEquals(SyncState.PENDING, s.stateOf(e.recordId))
        assertEquals(SyncState.PENDING, s.stateOf(i.recordId))
        assertEquals(SyncState.PENDING, s.stateOf(ev.recordId), "GNSS events without values are still sent")
        assertEquals(setOf(e.recordId, i.recordId, ev.recordId), s.candidateIds())
        // Recorded locally, unchanged (eligibility is kept; only the sync state differs).
        val stored = s.records(run).single { it.recordId == g.recordId }
        assertEquals(g, stored)
    }

    @Test fun disablingGnssUploadWithholdsPendingGnssOnly() {
        val s = newSpool()
        val acked = gnss(); val quarantined = gnss(); val pending = List(3) { gnss() }
        val e = ecu(); val i = imu(); val ev = gnssEvent()
        s.append(listOf(acked, quarantined) + pending + listOf(e, i, ev))
        s.markAcked(listOf(acked.recordId), 5)
        s.quarantine(listOf(quarantined.recordId), "test", 5)

        assertEquals(3, s.setGnssUploadEnabled(false))
        assertFalse(s.isGnssUploadEnabled())
        pending.forEach { assertEquals(SyncState.LOCAL_ONLY, s.stateOf(it.recordId)) }
        assertEquals(SyncState.ACKED, s.stateOf(acked.recordId), "ACKED data is not touched")
        assertEquals(SyncState.QUARANTINED, s.stateOf(quarantined.recordId))
        assertEquals(SyncState.PENDING, s.stateOf(e.recordId))
        assertEquals(SyncState.PENDING, s.stateOf(i.recordId))
        assertEquals(SyncState.PENDING, s.stateOf(ev.recordId))
        assertEquals(8, s.records(run).size, "nothing is deleted")
        assertEquals(0, s.setGnssUploadEnabled(false), "idempotent")
    }

    @Test fun reenablingGnssUploadDoesNotReviveWithheld() {
        val s = newSpool()
        val before = gnss()
        s.append(listOf(before))
        s.setGnssUploadEnabled(false)
        val during = gnss()
        s.append(listOf(during))
        assertEquals(0, s.setGnssUploadEnabled(true))
        val after = gnss()
        s.append(listOf(after))
        assertEquals(SyncState.LOCAL_ONLY, s.stateOf(before.recordId))
        assertEquals(SyncState.LOCAL_ONLY, s.stateOf(during.recordId))
        assertEquals(SyncState.PENDING, s.stateOf(after.recordId))
        assertEquals(setOf(after.recordId), s.candidateIds())
    }

    @Test fun failedOffWithholdIsRetriedBeforeOnSoQueuedGnssStaysLocal() {
        val failWithhold = AtomicBoolean(false)
        val jdbc = JdbcSqlDriver()
        val driver = object : io.github.zawa356.romlogger.core.db.SqlDriver by jdbc {
            override fun update(sql: String, args: List<Any?>): Int {
                if (failWithhold.get() && sql.contains("SET state = 'LOCAL_ONLY'")) error("injected")
                return jdbc.update(sql, args)
            }
        }
        val s = newSpool(jdbc).let { SqliteSpool(driver, clock) }
        val queued = gnss()
        s.append(listOf(queued))
        failWithhold.set(true)
        kotlin.test.assertFails { s.setGnssUploadEnabled(false) }
        assertFalse(s.isGnssUploadEnabled())
        val during = gnss()
        s.append(listOf(during))
        assertEquals(SyncState.LOCAL_ONLY, s.stateOf(during.recordId))
        kotlin.test.assertFails { s.setGnssUploadEnabled(true) } // withhold still failing -> stays OFF
        assertFalse(s.isGnssUploadEnabled())
        failWithhold.set(false)
        assertEquals(1, s.setGnssUploadEnabled(true))
        assertTrue(s.isGnssUploadEnabled())
        assertEquals(SyncState.LOCAL_ONLY, s.stateOf(queued.recordId))
        assertEquals(SyncState.LOCAL_ONLY, s.stateOf(during.recordId))
    }

    @Test fun withheldGnssProfileRevisionIsNotOfferedForRegistration() {
        val s = SqliteSpool(JdbcSqlDriver(), clock)
        s.saveRun(RunInfo(run, 0, null, dev, veh))
        s.saveProfileRevision(gnssRev)
        s.saveSegment(SegmentInfo("seg-${gnssRev.profileRevisionId}", run, gnssRev.profileRevisionId, 0))
        s.append(listOf(gnss()))
        assertEquals(listOf(gnssRev.profileRevisionId),
            s.unregisteredProfileRevisionsWithPending(dev, veh, scope).map { it.profileRevisionId })
        s.setGnssUploadEnabled(false)
        assertTrue(s.unregisteredProfileRevisionsWithPending(dev, veh, scope).isEmpty())
    }

    @Test fun purgeAckedNeverDeletesWithheldGnss() {
        val s = newSpool()
        val g = gnss()
        s.append(listOf(g))
        s.setGnssUploadEnabled(false)
        s.purgeAcked(0, 0)
        assertEquals(SyncState.LOCAL_ONLY, s.stateOf(g.recordId))
    }

    @Test fun startupWithUploadOffWithholdsLeftovers() {
        val path = tmp.newFile("spool.db").absolutePath
        val g = gnss(); val e = ecu()
        JdbcSqlDriver(path).use { d -> newSpool(d).append(listOf(g, e)) }
        JdbcSqlDriver(path).use { d ->
            val s = SqliteSpool(d, clock)
            assertEquals(1, s.setGnssUploadEnabled(false))
            assertEquals(SyncState.LOCAL_ONLY, s.stateOf(g.recordId))
            assertEquals(SyncState.PENDING, s.stateOf(e.recordId))
        }
    }

    @Test fun pendingSubsetReflectsCurrentState() {
        val s = newSpool()
        val a = ecu(); val b = ecu(); val c = ecu(); val g = gnss(); val local = gnss().copy(eligibility = SyncEligibility.LOCAL_ONLY)
        s.append(listOf(a, b, c, g, local))
        s.markAcked(listOf(a.recordId), 1)
        s.quarantine(listOf(b.recordId), "x", 1)
        s.setGnssUploadEnabled(false)
        assertEquals(setOf(c.recordId),
            s.pendingSubset(listOf(a, b, c, g, local).map { it.recordId } + "00000000-0000-4000-8000-999999999999"))
        assertTrue(s.pendingSubset(emptyList()).isEmpty())
        // Larger than one IN chunk.
        val many = List(SqliteSpool.IN_CHUNK + 10) { ecu() }
        s.append(many)
        assertEquals(many.map { it.recordId }.toSet(), s.pendingSubset(many.map { it.recordId }))
    }

    @Test fun concurrentAppendAndDisableLeavesNoPendingGnss() {
        val path = tmp.newFile("race.db").absolutePath
        JdbcSqlDriver(path).use { d ->
            val s = newSpool(d)
            val stop = AtomicBoolean(false)
            val started = CountDownLatch(1)
            val imuAppended = AtomicLong(0)
            val writer = thread {
                var n = 0
                while (!stop.get()) {
                    s.append(listOf(gnss(), imu()))
                    imuAppended.incrementAndGet()
                    if (++n == 20) started.countDown()
                }
            }
            started.await()
            s.setGnssUploadEnabled(false)
            val imuAtOff = imuAppended.get()
            Thread.sleep(50)
            stop.set(true); writer.join()
            val recs = s.records(run, limit = 1_000_000)
            val gnssPending = recs.filter { it.channel == ChannelKind.GNSS && s.stateOf(it.recordId) == SyncState.PENDING }
            assertTrue(gnssPending.isEmpty(), "no GNSS observation stays PENDING after OFF")
            val imuPending = recs.count { it.channel == ChannelKind.IMU && s.stateOf(it.recordId) == SyncState.PENDING }
            assertTrue(imuPending > imuAtOff, "IMU keeps being recorded as sendable ($imuPending > $imuAtOff)")
        }
    }
}
