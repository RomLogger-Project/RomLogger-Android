package io.github.zawa356.romlogger.core.spool

import io.github.zawa356.romlogger.core.db.SqlDriver
import io.github.zawa356.romlogger.core.db.SqlRow
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.RunInfo
import io.github.zawa356.romlogger.core.model.SegmentInfo
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqliteSpoolTest {
    @get:Rule val tmp = TemporaryFolder()

    private var now = 1_000_000L
    private val clock = io.github.zawa356.romlogger.core.util.Clock { now }
    private val dev = "00000000-0000-4000-8000-0000000000d1"
    private val veh = "00000000-0000-4000-8000-0000000000e1"
    private val SCOPE = "https://a.example|$dev|$veh"
    private val rev = ProfileRevision("00000000-0000-4000-8000-000000000a01", "standard", 1, "synthetic-fp",
        listOf(StandardParameters.ENGINE_SPEED), 1L)
    private var idCounter = 0

    private fun id() = "00000000-0000-4000-8000-%012d".format(++idCounter)

    private fun newSpool(driver: JdbcSqlDriver = JdbcSqlDriver()) = SqliteSpool(driver, clock)

    private fun SqliteSpool.setupRun(runId: String = id(), device: String? = dev, vehicle: String? = veh, at: Long = 0): String {
        saveRun(RunInfo(runId, at, null, device, vehicle))
        saveProfileRevision(rev)
        saveSegment(SegmentInfo("seg-$runId", runId, rev.profileRevisionId, at))
        return runId
    }

    private fun obs(run: String, seq: Long, at: Long = seq, channel: ChannelKind = ChannelKind.ECU, revId: String? = rev.profileRevisionId) =
        StoredRecord(id(), run, "seg-$run", seq, RecordKind.OBSERVATION, channel, Provenance.SYNTHETIC, at, revId,
            listOf(ParamValue(StandardParameters.ENGINE_SPEED.parameterId, 1000.0 + seq)),
            eligibility = if (channel == ChannelKind.ECU) SyncEligibility.SENDABLE else SyncEligibility.LOCAL_ONLY)

    private fun event(run: String, seq: Long, at: Long = seq) =
        StoredRecord(id(), run, null, seq, RecordKind.EVENT, ChannelKind.AGENT, Provenance.SYNTHETIC, at, null,
            eventType = "logging_start", dataJson = """{"a":1}""", eligibility = SyncEligibility.SENDABLE)

    @Test fun recordsSurviveReopenOfFileDatabase() {
        val path = tmp.newFile("spool.db").absolutePath
        val records: List<StoredRecord>
        val run: String
        JdbcSqlDriver(path).use { d ->
            val s = newSpool(d)
            run = s.setupRun()
            records = listOf(event(run, 0), obs(run, 1), obs(run, 2, channel = ChannelKind.GNSS))
            s.append(records)
        }
        JdbcSqlDriver(path).use { d ->
            val s = newSpool(d)
            assertEquals(records, s.records(run))
            assertEquals(2L, s.maxSequence(run))
            assertEquals(rev, s.profileRevision(rev.profileRevisionId))
            assertEquals(RunInfo(run, 0, null, dev, veh), s.run(run))
            assertEquals(SyncState.LOCAL_ONLY, s.stateOf(records[2].recordId))
            assertEquals(2L, s.stats().pendingRecords)
            assertEquals(1L, s.count(SyncState.LOCAL_ONLY))
        }
    }

    /** Polled every few seconds: over days of sent records a scan of the table blocked the recording (X10, 2026-12-23). */
    @Test fun statsReadOnlyUnsentAndQuarantinedRecords() {
        val jdbc = JdbcSqlDriver()
        val asked = mutableListOf<Pair<String, List<Any?>>>()
        val s = SqliteSpool(object : SqlDriver by jdbc {
            override fun <T> query(sql: String, args: List<Any?>, mapper: (SqlRow) -> T): List<T> {
                asked += sql to args
                return jdbc.query(sql, args, mapper)
            }
        }, clock)
        val run = s.setupRun()
        val r = (0L..5L).map { obs(run, it, at = 10 + it) }
        s.append(r)
        s.markAcked(r.take(3).map { it.recordId }, 1)
        s.quarantine(listOf(r[3].recordId), "x", 1)
        asked.clear()
        val stats = s.stats()
        assertEquals(listOf(2L, 1L, 14L), listOf(stats.pendingRecords, stats.quarantinedRecords, stats.oldestPendingAtMs))
        assertTrue(stats.pendingBytes > 0)
        assertEquals(3L, s.count(SyncState.ACKED))
        for ((sql, args) in asked) {
            val plan = jdbc.query("EXPLAIN QUERY PLAN $sql", args) { it.string("detail") }
            assertTrue(plan.all { it.startsWith("SEARCH") && "state=?" in it }, "$sql: $plan")
        }
        assertEquals(setOf("PENDING", "QUARANTINED"), asked.dropLast(1).map { (sql, a) -> if ("'PENDING'" in sql) "PENDING" else a.single() }.toSet())
    }

    /** X10, 2027-01-02: every batch read all 200,000 unsent records several times and took about 15 s. */
    @Test fun sendingABatchDoesNotReadTheWholeBacklog() {
        val jdbc = JdbcSqlDriver()
        val asked = mutableListOf<Pair<String, List<Any?>>>()
        val s = SqliteSpool(object : SqlDriver by jdbc {
            override fun <T> query(sql: String, args: List<Any?>, mapper: (SqlRow) -> T): List<T> {
                asked += sql to args
                return jdbc.query(sql, args, mapper)
            }
            override fun update(sql: String, args: List<Any?>): Int {
                asked += sql to args
                return jdbc.update(sql, args)
            }
        }, clock)
        val run = s.setupRun()
        s.markProfileRegistered(rev.profileRevisionId, SCOPE, 1)
        s.append((0L..299L).map { obs(run, it) })
        s.stats() // counted once
        asked.clear()
        val batch = s.nextBatchCandidates(128, false, dev, veh, SCOPE).map { it.recordId }
        assertEquals(batch.toSet(), s.pendingSubset(batch))
        s.markAcked(batch.drop(1), 1)
        s.quarantine(batch.take(1), "x", 1)
        assertEquals(172L, s.stats().pendingRecords)
        assertEquals(mapOf((dev to veh) to 172L), s.pendingByAssignment())
        for ((sql, args) in asked.filter { "records" in it.first && "LIMIT" !in it.first }) {
            val plan = jdbc.query("EXPLAIN QUERY PLAN $sql", args) { it.string("detail") }
            assertTrue("QUARANTINED" in args || plan.any { "record_id=?" in it }, "$sql: $plan")
        }
    }

    @Test fun countsStayRightThroughEveryChange() {
        val jdbc = JdbcSqlDriver()
        val s = SqliteSpool(jdbc, clock)
        val runs = listOf(s.setupRun(), s.setupRun(vehicle = "v2"))
        fun check(step: String) = assertEquals(SqliteSpool(jdbc, clock).run { stats() to pendingByAssignment() }, s.stats() to s.pendingByAssignment(), step)
        check("empty")
        val r = (0L..9L).flatMap { n -> runs.map { obs(it, n) } }
        s.append(r); check("append")
        s.append(listOf(obs(runs[0], 20, channel = ChannelKind.GNSS))); check("local only")
        assertFailsWith<SpoolWriteException> { s.append(listOf(obs(runs[0], 30), obs(runs[0], 0))) }; check("failed append")
        s.markAcked(r.take(5).map { it.recordId }, 1); check("ack")
        s.markAcked(r.take(7).map { it.recordId }, 2); check("ack again")
        s.quarantine(r.drop(6).take(3).map { it.recordId }, "x", 3); check("quarantine")
        s.append(listOf(obs(runs[1], 40, channel = ChannelKind.GNSS).copy(eligibility = SyncEligibility.SENDABLE))); check("GNSS")
        s.setGnssUploadEnabled(false); check("GNSS withheld")
        s.markAcked(r.map { it.recordId }, 4); check("all sent")
        assertEquals(0L, s.stats().pendingRecords)
    }

    @Test fun unsentRecordsAreCountedPerVehicleWithoutReadingTheSentOnes() {
        val s = newSpool()
        val one = s.setupRun(); val other = s.setupRun(vehicle = "v2"); val none = s.setupRun(device = null, vehicle = null)
        val r = (0L..3L).map { obs(one, it) }
        s.append(r); s.markAcked(listOf(r[0].recordId), 1)
        s.append(listOf(obs(one, 4, channel = ChannelKind.GNSS)))
        s.append(listOf(obs(other, 0)))
        s.append(listOf(obs(none, 0)))
        assertEquals(mapOf((dev to veh) to 3L, (dev to "v2") to 1L), s.pendingByAssignment())
    }

    @Test fun runSequenceIsUniqueAndAppendIsAtomic() {
        val s = newSpool()
        val run = s.setupRun()
        s.append(listOf(obs(run, 0)))
        assertFailsWith<SpoolWriteException> { s.append(listOf(obs(run, 1), obs(run, 0))) }
        // the failed batch is rolled back entirely
        assertEquals(listOf(0L), s.records(run).map { it.sequence })
        assertEquals(-1L, s.maxSequence("missing-run"))
    }

    @Test fun markAckedOnlyTouchesGivenPendingIds() {
        val s = newSpool()
        val run = s.setupRun()
        val r = listOf(obs(run, 0), obs(run, 1), obs(run, 2), obs(run, 3, channel = ChannelKind.IMU))
        s.append(r)
        s.quarantine(listOf(r[2].recordId), "bad", 5)
        s.markAcked(listOf(r[0].recordId, r[2].recordId, r[3].recordId, "unknown"), 10)
        assertEquals(SyncState.ACKED, s.stateOf(r[0].recordId))
        assertEquals(SyncState.PENDING, s.stateOf(r[1].recordId))
        assertEquals(SyncState.QUARANTINED, s.stateOf(r[2].recordId))
        assertEquals(SyncState.LOCAL_ONLY, s.stateOf(r[3].recordId))
    }

    @Test fun quarantineKeepsRecordsWithReason() {
        val s = newSpool()
        val run = s.setupRun()
        val r = listOf(obs(run, 0), obs(run, 1))
        s.append(r)
        s.quarantine(listOf(r[0].recordId), "SCHEMA_INVALID", 7)
        assertEquals(SyncState.QUARANTINED, s.stateOf(r[0].recordId))
        assertEquals("SCHEMA_INVALID", s.quarantineReason(r[0].recordId))
        assertEquals(2, s.records(run).size)
        assertEquals(1L, s.stats().quarantinedRecords)
        s.markProfileRegistered(rev.profileRevisionId, SCOPE, 1)
        assertEquals(listOf(r[1].recordId), s.nextBatchCandidates(10, false, dev, veh, SCOPE).map { it.recordId })
    }

    @Test fun purgeDeletesOnlyAckedByAgeThenSize() {
        val s = newSpool()
        val run = s.setupRun()
        val r = (0L..5L).map { obs(run, it) } + obs(run, 6, channel = ChannelKind.GNSS)
        s.append(r)
        s.quarantine(listOf(r[5].recordId), "x", 1)
        s.markAcked(listOf(r[0].recordId), 100)           // old
        s.markAcked(listOf(r[1].recordId), 900_000)       // recent
        s.markAcked(listOf(r[2].recordId), 950_000)       // recent, newer
        now = 1_000_000
        assertEquals(1, s.purgeAcked(olderThanMs = 500_000, maxBytes = null))
        assertNull(s.stateOf(r[0].recordId))
        // size limit: keep at most one ACKED record's worth -> oldest ACKED (r1) goes first
        assertEquals(0, s.purgeAcked(olderThanMs = 10_000_000, maxBytes = 10_000)) // both fit
        assertEquals(1, s.purgeAcked(olderThanMs = 10_000_000, maxBytes = 250))
        assertNull(s.stateOf(r[1].recordId))
        assertEquals(SyncState.ACKED, s.stateOf(r[2].recordId))
        assertEquals(1, s.purgeAcked(olderThanMs = 10_000_000, maxBytes = 0))
        // PENDING, QUARANTINED and LOCAL_ONLY are never purged
        assertEquals(0, s.purgeAcked(olderThanMs = -10_000_000, maxBytes = 0))
        assertEquals(listOf(3L, 4L, 5L, 6L), s.records(run).map { it.sequence })
    }

    /**
     * The purge of a week of sent records held the spool for more than 10 s, so the recording that had just
     * started could not save and ended with "writer did not respond" (X10, 2026-12-27).
     */
    @Test fun recordingCanSaveBetweenTheStepsOfALargePurge() {
        val jdbc = JdbcSqlDriver()
        var largest = 0
        val deletes = HashMap<String, List<Any?>>()
        val driver = object : SqlDriver by jdbc {
            override fun update(sql: String, args: List<Any?>): Int = jdbc.update(sql, args).also {
                largest = maxOf(largest, it)
                if (sql.startsWith("DELETE")) deletes[sql] = args
            }
            override fun <T> query(sql: String, args: List<Any?>, mapper: (SqlRow) -> T): List<T> =
                jdbc.query(sql, args, mapper).also { largest = maxOf(largest, it.size) }
        }
        val saver = java.util.concurrent.Executors.newSingleThreadExecutor()
        lateinit var s: SqliteSpool
        lateinit var run: String
        var seq = 10_000L
        var saves = 0
        s = SqliteSpool(driver, clock) {
            saver.submit { s.append(listOf(obs(run, seq++))) }.get(5, java.util.concurrent.TimeUnit.SECONDS)
            saves++
        }
        run = s.setupRun()
        val r = (0L until 6_000L).map { obs(run, it) }
        s.append(r)
        r.chunked(500).forEachIndexed { i, sent -> s.markAcked(sent.map { it.recordId }, 1_000L + i) }
        largest = 0
        try {
            assertEquals(1_000, s.purgeAcked(olderThanMs = now - 1_002, maxBytes = null)) // acknowledged at 1000 and 1001
            val bytes = jdbc.query("SELECT SUM(approx_bytes) AS b FROM records WHERE state = 'ACKED'") { it.long("b") }.single()
            assertEquals(0, s.purgeAcked(olderThanMs = now, maxBytes = bytes))
            assertEquals(3_000, s.purgeAcked(olderThanMs = now, maxBytes = bytes * 2 / 5))
        } finally {
            saver.shutdownNow()
        }
        assertTrue(largest <= 500, "one step handled $largest records")
        for ((sql, args) in deletes) {
            val plan = jdbc.query("EXPLAIN QUERY PLAN $sql", args) { it.string("detail") }
            assertEquals("SEARCH records USING INTEGER PRIMARY KEY (rowid=?)", plan.first(), sql)
        }
        assertTrue(saves >= 20, "only $saves chances to save")
        assertEquals(r.drop(4_000).map { it.recordId }, s.records(run, limit = 2_000).map { it.recordId })
        assertEquals(saves.toLong(), s.stats().pendingRecords)
    }

    @Test fun assignmentFilterHoldsForeignAndUnassignedRuns() {
        val s = newSpool()
        val mine = s.setupRun()
        val other = s.setupRun(vehicle = "00000000-0000-4000-8000-0000000000e2")
        val unassigned = s.setupRun(device = null, vehicle = null)
        s.markProfileRegistered(rev.profileRevisionId, SCOPE, 1)
        s.append(listOf(obs(other, 0, at = 1)))
        s.append(listOf(obs(unassigned, 0, at = 2)))
        s.append(listOf(obs(mine, 0, at = 0)))
        assertEquals(listOf(mine), s.nextBatchCandidates(10, true, dev, veh, SCOPE).map { it.runId })
        assertEquals(listOf(mine), s.nextBatchCandidates(10, false, dev, veh, SCOPE).map { it.runId })
    }

    /** Review P1: registration candidates and state are bound to the send scope. */
    @Test fun profileRegistrationIsScopedToServerAndAssignment() {
        val s = newSpool()
        val vehB = "00000000-0000-4000-8000-0000000000e2"
        val scopeB = "https://a.example|$dev|$vehB"
        val scopeOtherServer = "https://b.example|$dev|$veh"
        val revB = ProfileRevision("00000000-0000-4000-8000-000000000a02", "standard", 1, "synthetic-fp",
            listOf(StandardParameters.ENGINE_SPEED), 2L)
        val revLocal = ProfileRevision("00000000-0000-4000-8000-000000000a03", "standard", 1, "synthetic-fp",
            listOf(StandardParameters.GNSS_LAT), 3L)
        val runA = s.setupRun()
        val runB = id().also { s.saveRun(RunInfo(it, 0, null, dev, vehB)); s.saveProfileRevision(revB) }
        val runU = id().also { s.saveRun(RunInfo(it, 0, null, null, null)) }
        val revU = ProfileRevision("00000000-0000-4000-8000-000000000a04", "standard", 1, "synthetic-fp",
            listOf(StandardParameters.ENGINE_SPEED), 4L).also { s.saveProfileRevision(it) }
        s.saveProfileRevision(revLocal)
        s.append(listOf(obs(runA, 0), obs(runB, 0, revId = revB.profileRevisionId),
            obs(runU, 0, revId = revU.profileRevisionId),
            obs(runA, 1, channel = ChannelKind.GNSS, revId = revLocal.profileRevisionId)))

        // A sees only its own revision: not B's, not the unassigned run's, not the LOCAL_ONLY one.
        assertEquals(listOf(rev), s.unregisteredProfileRevisionsWithPending(dev, veh, SCOPE))
        assertEquals(listOf(revB), s.unregisteredProfileRevisionsWithPending(dev, vehB, scopeB))

        // Registered for A at server a.example: not registered for B nor for another server.
        s.markProfileRegistered(rev.profileRevisionId, SCOPE, 1)
        assertTrue(s.isProfileRegistered(rev.profileRevisionId, SCOPE))
        assertTrue(!s.isProfileRegistered(rev.profileRevisionId, scopeOtherServer))
        assertEquals(listOf(rev), s.unregisteredProfileRevisionsWithPending(dev, veh, scopeOtherServer))
        assertEquals(emptyList(), s.nextBatchCandidates(10, true, dev, veh, scopeOtherServer).filter { it.kind == RecordKind.OBSERVATION })
        assertEquals(1, s.nextBatchCandidates(10, true, dev, veh, SCOPE).size)

        // A -> B -> A: B's registration does not disturb A's.
        s.markProfileRegistered(revB.profileRevisionId, scopeB, 2)
        assertEquals(listOf(runB), s.nextBatchCandidates(10, true, dev, vehB, scopeB).map { it.runId })
        assertEquals(listOf(runA), s.nextBatchCandidates(10, true, dev, veh, SCOPE).map { it.runId })
        assertEquals(emptyList(), s.unregisteredProfileRevisionsWithPending(dev, veh, SCOPE))
    }

    @Test fun v1DatabaseMigratesToScopedRegistrations() {
        val path = tmp.newFile("v1.db").absolutePath
        JdbcSqlDriver(path).use { d ->
            SqliteSpool.SCHEMA_V1.forEach { d.execute(it) }
            d.execute("PRAGMA user_version = 1")
        }
        JdbcSqlDriver(path).use { d ->
            val s = newSpool(d)
            val run = s.setupRun()
            s.append(listOf(obs(run, 0)))
            assertEquals(listOf(rev), s.unregisteredProfileRevisionsWithPending(dev, veh, SCOPE))
            assertEquals(2L, d.query("PRAGMA user_version") { it.long("user_version") }.single())
        }
    }

    @Test fun unregisteredProfileObservationsAreSkippedButEventsAreSendable() {
        val s = newSpool()
        val run = s.setupRun()
        val r = listOf(event(run, 0), obs(run, 1), obs(run, 2, channel = ChannelKind.GNSS))
        s.append(r)
        assertEquals(listOf(r[0].recordId), s.nextBatchCandidates(10, false, dev, veh, SCOPE).map { it.recordId })
        assertEquals(listOf(rev), s.unregisteredProfileRevisionsWithPending(dev, veh, SCOPE))
        assertTrue(!s.isProfileRegistered(rev.profileRevisionId, SCOPE))
        s.markProfileRegistered(rev.profileRevisionId, SCOPE, 1)
        assertTrue(s.isProfileRegistered(rev.profileRevisionId, SCOPE))
        assertEquals(emptyList(), s.unregisteredProfileRevisionsWithPending(dev, veh, SCOPE))
        // GNSS (LOCAL_ONLY) is never a candidate
        assertEquals(listOf(0L, 1L), s.nextBatchCandidates(10, false, dev, veh, SCOPE).map { it.sequence })
    }

    @Test fun newestAndOldestSelection() {
        val s = newSpool()
        val oldRun = s.setupRun(at = 0)
        val newRun = s.setupRun(at = 1000)
        s.markProfileRegistered(rev.profileRevisionId, SCOPE, 1)
        s.append((0L..9L).map { obs(oldRun, it, at = it) })
        s.append((0L..9L).map { obs(newRun, it, at = 1000 + it) })
        val oldest = s.nextBatchCandidates(3, false, dev, veh, SCOPE)
        assertEquals(listOf(oldRun), oldest.map { it.runId }.distinct())
        assertEquals(listOf(0L, 1L, 2L), oldest.map { it.sequence })
        val newest = s.nextBatchCandidates(3, true, dev, veh, SCOPE)
        assertEquals(listOf(newRun), newest.map { it.runId }.distinct())
        assertEquals(listOf(7L, 8L, 9L), newest.map { it.sequence })
        s.markAcked(newest.map { it.recordId }, 5)
        assertEquals(listOf(4L, 5L, 6L), s.nextBatchCandidates(3, true, dev, veh, SCOPE).map { it.sequence })
    }

    @Test fun profileRevisionIsImmutable() {
        val s = newSpool()
        s.saveProfileRevision(rev)
        s.saveProfileRevision(rev) // idempotent
        assertFailsWith<SpoolWriteException> { s.saveProfileRevision(rev.copy(fingerprint = "changed")) }
    }

    @Test fun endRunSetsEndOnce() {
        val s = newSpool()
        val run = s.setupRun()
        s.endRun(run, 50)
        s.endRun(run, 60)
        assertEquals(50L, s.run(run)?.endedAtMs)
    }
}
