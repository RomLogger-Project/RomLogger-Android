package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncEngineTest {
    private val f = SyncTestFixture()

    @After fun tearDown() = f.close()

    private fun allAcked(ids: List<String>) = ids.all { f.spool.stateOf(it) == SyncState.ACKED }

    // CT-01: profile registered first, batch committed, then ACKed.
    @Test fun ct01_registersProfileThenCommitsAndAcks() {
        val run = f.newRun()
        val recs = f.addEcu(run, 5)
        val e = f.engine()
        assertEquals(SyncCycleResult.PROGRESS, e.runOnce())
        assertTrue(allAcked(recs.map { it.recordId }))
        assertTrue(f.profile.profileRevisionId in f.spool.registered)
        val reg = f.server.profiles.getValue(f.profile.profileRevisionId)
        // Only ECU parameters are registered.
        assertEquals(listOf("ecu.engine_speed", "ecu.throttle"),
            (reg["parameters"] as JsonArray).map { ((it as JsonObject)["parameter_id"] as JsonPrimitive).content })
        assertEquals(5, f.server.records.size)
        assertEquals(SyncPhase.IDLE, e.status.value.phase)
        assertNotNull(e.status.value.lastAckAtMs)
        assertEquals(SyncCycleResult.NOTHING_TO_DO, e.runOnce())
    }

    // CT-02 + CT-05: commit then the response is lost -> resend with same record IDs -> duplicates, one copy.
    @Test fun ct02_ct05_lostAckResendIsDuplicate() {
        val run = f.newRun()
        val recs = f.addEcu(run, 3)
        val e = f.engine()
        f.server.batchFaults += FakeAgentServer.Fault.CommitThenDisconnect
        assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
        assertEquals(3, f.server.records.size)
        assertTrue(recs.all { f.spool.stateOf(it.recordId) == SyncState.PENDING })
        assertEquals(SyncPhase.BACKOFF, e.status.value.phase)
        // During backoff: no network.
        val before = f.server.requests.size
        assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
        assertEquals(before, f.server.requests.size)
        f.clock.advance(60_000)
        assertEquals(SyncCycleResult.PROGRESS, e.runOnce())
        assertTrue(allAcked(recs.map { it.recordId }))
        assertEquals(3, f.server.records.size)
        val batches = f.server.batchRequests()
        assertEquals(2, batches.size)
        // New batch_id for the resend; record IDs unchanged.
        assertTrue(batches[0]["batch_id"] != batches[1]["batch_id"])
        assertEquals(f.server.sentRecordIds().take(3), f.server.sentRecordIds().drop(3))
    }

    @Test fun aReachableServerEndsTheWaitAfterFailedConnectionsButNotOneItAskedFor() {
        f.addEcu(f.newRun(), 2)
        val e = f.engine()
        assertFalse(e.onServerReachableAgain(), "nothing is waiting")
        repeat(7) { // an outage of about two minutes: the next attempt would be minutes away
            f.server.batchFaults += FakeAgentServer.Fault.DisconnectBeforeCommit
            assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
            if (it < 6) f.clock.advance(5 * 60_000)
        }
        f.clock.advance(10_000)
        assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
        assertTrue(e.onServerReachableAgain())
        assertEquals(SyncCycleResult.PROGRESS, e.runOnce())

        f.addEcu(f.newRun(), 2)
        f.server.batchFaults += FakeAgentServer.Fault.Status(503, retryAfter = "120")
        assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
        assertFalse(e.onServerReachableAgain())
        assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
    }

    @Test fun ct05_disconnectBeforeCommitKeepsPending() {
        val run = f.newRun()
        val recs = f.addEcu(run, 2)
        val e = f.engine()
        f.server.batchFaults += FakeAgentServer.Fault.DisconnectBeforeCommit
        assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
        assertEquals(0, f.server.records.size)
        f.clock.advance(60_000)
        f.drain(e)
        assertTrue(allAcked(recs.map { it.recordId }))
    }

    // CT-03: server already holds a record_id with different content -> 409 RECORD_ID_CONFLICT
    // -> quarantine only that record (server original untouched), others progress.
    @Test fun ct03_recordIdConflictQuarantinesOnlyThatRecord() {
        val run = f.newRun()
        val recs = f.addEcu(run, 4)
        val serverCopy = JsonObject(mapOf("kind" to JsonPrimitive("observation"), "other" to JsonPrimitive(1)))
        f.server.records[recs[1].recordId] = run.runId to serverCopy
        val e = f.engine()
        f.drain(e)
        assertEquals(SyncState.QUARANTINED, f.spool.stateOf(recs[1].recordId))
        assertTrue(f.spool.quarantineReasons.getValue(recs[1].recordId).contains("RECORD_ID_CONFLICT"))
        assertTrue(allAcked(recs.filterIndexed { i, _ -> i != 1 }.map { it.recordId }))
        assertEquals(serverCopy, f.server.records.getValue(recs[1].recordId).second)
    }

    // CT-04: same run+sequence already used by another record_id -> 409 SEQUENCE_CONFLICT -> quarantine it.
    @Test fun ct04_sequenceConflictQuarantines() {
        val run = f.newRun()
        val recs = f.addEcu(run, 3)
        f.server.seedSequence(run.runId, recs[2].sequence, uuid())
        f.drain(f.engine())
        assertEquals(SyncState.QUARANTINED, f.spool.stateOf(recs[2].recordId))
        assertTrue(f.spool.quarantineReasons.getValue(recs[2].recordId).contains("SEQUENCE_CONFLICT"))
        assertTrue(allAcked(recs.take(2).map { it.recordId }))
    }

    // CT-06 / CT-07: one schema-invalid record -> 422 with loc -> quarantine it, others resent with a new batch_id.
    @Test fun ct06_ct07_invalidRecordIsolatedByLoc() {
        val run = f.newRun()
        val a = f.addEcu(run, 3)
        val bad = f.event(run, type = "x".repeat(121))
        f.spool.append(listOf(bad))
        val b = f.addEcu(run, 3)
        val e = f.engine()
        assertEquals(SyncCycleResult.PROGRESS, e.runOnce()) // 422 -> quarantine
        assertEquals(0, f.server.records.size) // atomic: nothing committed
        assertEquals(SyncState.QUARANTINED, f.spool.stateOf(bad.recordId))
        f.drain(e)
        assertTrue(allAcked((a + b).map { it.recordId }))
        assertEquals(SyncState.QUARANTINED, f.spool.stateOf(bad.recordId)) // kept, never deleted
        assertNotNull(f.spool.allRecords().find { it.recordId == bad.recordId })
        assertEquals(1L, e.status.value.quarantined)
    }

    @Test fun invalid422WithoutDetailsIsBisected() {
        val run = f.newRun()
        val recs = f.addEcu(run, 8)
        f.server.opaqueRejectIds += recs[5].recordId
        val e = f.engine()
        f.drain(e)
        assertEquals(SyncState.QUARANTINED, f.spool.stateOf(recs[5].recordId))
        assertTrue(allAcked(recs.filterIndexed { i, _ -> i != 5 }.map { it.recordId }))
        assertEquals(7, f.server.records.size)
        assertEquals(1, f.spool.count(SyncState.QUARANTINED))
    }

    @Test fun parameterMismatchQuarantinesNamedRecord() {
        val run = f.newRun()
        val ok = f.addEcu(run, 2)
        val bad = f.ecu(run).let { it.copy(values = it.values + io.github.zawa356.romlogger.core.model.ParamValue("ecu.unregistered", 1.0)) }
        f.spool.append(listOf(bad))
        f.drain(f.engine())
        assertEquals(SyncState.QUARANTINED, f.spool.stateOf(bad.recordId))
        assertTrue(allAcked(ok.map { it.recordId }))
    }

    // CT-08: unregistered profile -> 422 UNKNOWN_PROFILE_REVISION -> re-register -> resend succeeds, no quarantine.
    @Test fun ct08_unknownProfileReRegistersInsteadOfQuarantine() {
        val run = f.newRun()
        val first = f.addEcu(run, 2)
        val e = f.engine()
        e.runOnce()
        assertTrue(allAcked(first.map { it.recordId }))
        f.server.forgetProfilesOnce = true
        val more = f.addEcu(run, 3)
        e.runOnce() // 422 unknown profile
        assertTrue(more.all { f.spool.stateOf(it.recordId) == SyncState.PENDING })
        f.drain(e)
        assertTrue(allAcked(more.map { it.recordId }))
        assertEquals(0, f.spool.count(SyncState.QUARANTINED))
    }

    @Test fun ct08_profileRegistrationOutageKeepsDataUntilRegistered() {
        val run = f.newRun()
        val recs = f.addEcu(run, 3)
        val e = f.engine()
        f.server.faults += FakeAgentServer.Fault.Status(503, retryAfter = "7", errorCode = "STORAGE_UNAVAILABLE")
        assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
        assertEquals(f.clock.now + 7_000, e.status.value.nextAttemptAtMs)
        assertEquals(0, f.server.batchCount)
        f.clock.advance(7_000)
        f.drain(e)
        assertTrue(allAcked(recs.map { it.recordId }))
    }

    // CT-09: many old unACKed records + new ones: both progress.
    @Test fun ct09_oldAndNewBothProgress() {
        val old = f.newRun(startAt = f.clock.now - 3_600_000)
        val oldRecs = f.addEcu(old, 1000)
        val fresh = f.newRun(startAt = f.clock.now)
        val newRecs = f.addEcu(fresh, 50)
        val e = f.engine()
        e.runOnce(); e.runOnce()
        assertTrue(allAcked(newRecs.map { it.recordId }), "newest data sent early")
        assertTrue(oldRecs.take(128).all { f.spool.stateOf(it.recordId) == SyncState.ACKED }, "oldest backlog also progresses")
        // Even with new data constantly arriving, the old backlog keeps shrinking.
        repeat(10) { f.addEcu(fresh, 5); e.runOnce() }
        val oldAcked = oldRecs.count { f.spool.stateOf(it.recordId) == SyncState.ACKED }
        assertTrue(oldAcked >= 128 * 5, "old acked=$oldAcked")
        f.drain(e)
        assertEquals(0L, f.spool.stats().pendingRecords)
    }

    // CT-13: restart (new engine instance) after a lost ACK; same IDs resent, server stores one copy.
    @Test fun ct13_restartResendsSameIdsAsDuplicates() {
        val run = f.newRun()
        val recs = f.addEcu(run, 10)
        f.server.batchFaults += FakeAgentServer.Fault.CommitThenDisconnect
        assertEquals(SyncCycleResult.BACKING_OFF, f.engine().runOnce())
        val e2 = f.engine() // process restart: fresh in-memory state, same spool
        assertEquals(SyncCycleResult.PROGRESS, e2.runOnce())
        assertTrue(allAcked(recs.map { it.recordId }))
        assertEquals(10, f.server.records.size)
        val ids = f.server.sentRecordIds()
        assertEquals(ids.take(10), ids.drop(10))
    }

    @Test fun wrongAckIsRejected() {
        val run = f.newRun()
        val recs = f.addEcu(run, 3)
        val e = f.engine()
        for (fault in listOf(FakeAgentServer.Fault.WrongCounts, FakeAgentServer.Fault.WrongBatchId,
            FakeAgentServer.Fault.NotCommitted, FakeAgentServer.Fault.GarbageBody)) {
            f.server.batchFaults += fault
            assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce(), "fault $fault")
            assertTrue(recs.all { f.spool.stateOf(it.recordId) == SyncState.PENDING }, "fault $fault")
            f.clock.advance(10 * 60_000)
        }
        assertEquals(0, f.spool.markAckedCalls)
        assertEquals(SyncCycleResult.PROGRESS, e.runOnce())
        assertTrue(allAcked(recs.map { it.recordId }))
        // Distinct batch_ids for every attempt; server asserts no batch_id reuse with another body.
        assertEquals(5, f.server.batchBodies.size)
    }

    @Test fun unauthorizedStopsUntilTokenChanges() {
        val run = f.newRun()
        val recs = f.addEcu(run, 2)
        f.tokens.setToken("wrong-token")
        val e = f.engine()
        assertEquals(SyncCycleResult.BLOCKED, e.runOnce())
        assertEquals(SyncPhase.AUTH_FAILED, e.status.value.phase)
        val n = f.server.requests.size
        repeat(5) { f.clock.advance(3_600_000); assertEquals(SyncCycleResult.BLOCKED, e.runOnce()) }
        assertEquals(n, f.server.requests.size, "no network while auth failed")
        assertTrue(e.status.value.lastError!!.contains("401"))
        assertTrue(!e.status.value.toString().contains("wrong-token"))
        f.tokens.setToken(f.server.token)
        f.drain(e)
        assertTrue(allAcked(recs.map { it.recordId }))
    }

    @Test fun forbiddenScopeBlocksUntilSettingsChange() {
        val run = f.newRun()
        f.addEcu(run, 2)
        f.server.batchFaults += FakeAgentServer.Fault.Status(403, errorCode = "DEVICE_SCOPE")
        val e = f.engine()
        assertEquals(SyncCycleResult.BLOCKED, e.runOnce())
        assertEquals(SyncPhase.AUTH_FAILED, e.status.value.phase)
        val n = f.server.requests.size
        assertEquals(SyncCycleResult.BLOCKED, e.runOnce())
        assertEquals(n, f.server.requests.size)
        f.settings = f.settings.copy(serverBaseUrl = f.server.baseUrl.trimEnd('/'))
        assertEquals(SyncCycleResult.PROGRESS, e.runOnce())
    }

    @Test fun incompatible426StopsSending() {
        f.server.faults += FakeAgentServer.Fault.Status(426, errorCode = "UNSUPPORTED_PROTOCOL_VERSION")
        val run = f.newRun()
        f.addEcu(run, 1)
        val e = f.engine()
        assertEquals(SyncCycleResult.BLOCKED, e.runOnce())
        assertEquals(SyncPhase.INCOMPATIBLE, e.status.value.phase)
        val n = f.server.requests.size
        f.clock.advance(86_400_000)
        assertEquals(SyncCycleResult.BLOCKED, e.runOnce())
        assertEquals(n, f.server.requests.size)
        assertEquals(1L, f.spool.stats().pendingRecords)
    }

    @Test fun rateLimitHonorsRetryAfter() {
        val run = f.newRun()
        f.addEcu(run, 1)
        f.server.batchFaults += FakeAgentServer.Fault.Status(429, retryAfter = "120", errorCode = "RATE_LIMITED")
        val e = f.engine()
        val t0 = f.clock.now
        assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
        assertEquals(SyncPhase.BACKOFF, e.status.value.phase)
        assertEquals(t0 + 120_000, e.status.value.nextAttemptAtMs)
        f.clock.advance(119_000)
        assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
        f.clock.advance(1_000)
        assertEquals(SyncCycleResult.PROGRESS, e.runOnce())
    }

    @Test fun serverErrorsBackOffExponentiallyWithCap() {
        val run = f.newRun()
        f.addEcu(run, 1)
        val e = f.engine()
        val delays = ArrayList<Long>()
        repeat(10) {
            f.server.batchFaults += FakeAgentServer.Fault.Status(500, errorCode = "INTERNAL")
            assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
            val next = e.status.value.nextAttemptAtMs!!
            delays += next - f.clock.now
            f.clock.now = next
        }
        assertEquals(2_000L, delays[0])
        assertEquals(4_000L, delays[1])
        assertEquals(8_000L, delays[2])
        assertEquals(300_000L, delays.last())
        assertEquals(SyncCycleResult.PROGRESS, e.runOnce())
        assertNull(e.status.value.nextAttemptAtMs)
    }

    @Test fun jitterStaysWithinBounds() {
        val run = f.newRun()
        f.addEcu(run, 1)
        val e = f.engine(SyncConfig(jitterRatio = 0.5))
        f.server.batchFaults += FakeAgentServer.Fault.Status(502)
        e.runOnce()
        val d = e.status.value.nextAttemptAtMs!! - f.clock.now
        assertTrue(d in 1_000..2_000, "delay $d")
    }

    @Test fun payloadTooLargeShrinksBatch() {
        f.server.maxBatchBytes = 6 * 1024
        val run = f.newRun()
        val recs = f.addEcu(run, 100)
        val e = f.engine()
        f.drain(e)
        assertTrue(allAcked(recs.map { it.recordId }))
        val sizes = f.server.batchRequests().map { (it["records"] as JsonArray).size }
        assertTrue(sizes.first() == 100 && sizes.drop(1).all { it < 100 }, "sizes=$sizes")
        assertEquals(0, f.spool.count(SyncState.QUARANTINED))
    }

    @Test fun byteBudgetLimitsBatchSize() {
        val run = f.newRun()
        val recs = f.addEcu(run, 100)
        val e = f.engine(SyncConfig(maxBytes = 4 * 1024, jitterRatio = 0.0))
        f.drain(e)
        assertTrue(allAcked(recs.map { it.recordId }))
        f.server.requests.filter { it.first.endsWith("/batches") }.forEach { (_, body) ->
            assertTrue(body.toString().toByteArray().size <= 4 * 1024)
        }
        assertTrue(f.server.batchCount > 1)
    }

    @Test fun profileConflictSetsErrorAndKeepsData() {
        val run = f.newRun()
        val recs = f.addEcu(run, 2)
        // Server already has this profile ID with different content.
        f.server.profiles[f.profile.profileRevisionId] = JsonObject(mapOf("different" to JsonPrimitive(true)))
        val ev = f.event(run)
        f.spool.append(listOf(ev))
        val e = f.engine()
        e.runOnce()
        assertEquals(SyncPhase.ERROR, e.status.value.phase)
        val putCount = f.server.requests.count { it.first.contains("profile-revisions") }
        repeat(3) { e.runOnce() }
        assertEquals(putCount, f.server.requests.count { it.first.contains("profile-revisions") }, "no PUT loop")
        assertTrue(recs.all { f.spool.stateOf(it.recordId) == SyncState.PENDING })
        assertEquals(SyncState.ACKED, f.spool.stateOf(ev.recordId)) // events still progress
    }

    @Test fun runConflictIsIsolatedWithoutStallingOtherRuns() {
        // #36: a permanent 409 without record_id used to back off forever on the same run.
        val foreign = f.newRun()
        val bad = f.addEcu(foreign, 3)
        f.server.foreignRuns += foreign.runId
        val ok = f.newRun()
        val good = f.addEcu(ok, 3)
        val e = f.engine()
        var backoffs = 0
        repeat(20) { if (e.runOnce() == SyncCycleResult.BACKING_OFF) backoffs++ }
        assertEquals(0, backoffs, "no backoff for a permanent conflict")
        assertTrue(allAcked(good.map { it.recordId }))
        assertTrue(bad.all { f.spool.stateOf(it.recordId) == SyncState.QUARANTINED }, "isolated, not deleted")
        assertEquals(3, f.spool.records(foreign.runId, 100, -1).size)
        val foreignPosts = f.server.requests.count { it.first.contains("telemetry/batches") && (it.second?.get("run_id") as? kotlinx.serialization.json.JsonPrimitive)?.content == foreign.runId }
        assertEquals(1, foreignPosts, "no retry loop")
        assertEquals(SyncCycleResult.NOTHING_TO_DO, e.runOnce())
    }

    @Test fun rejectionAfterScopeChangeQuarantinesNothing() {
        // #59 P2 (S5): a 409/422 that arrives after the assignment changed says nothing about
        // the records under the new scope: no quarantine, no bisection, data kept PENDING.
        val run = f.newRun()
        val recs = f.addEcu(run, 3)
        f.server.foreignRuns += run.runId
        val switching = object : AgentApi by f.api {
            override fun postBatch(req: WireBatchRequest): ApiResult<WireBatchResponse> {
                val r = f.api.postBatch(req)
                f.settings = f.settings.copy(vehicleId = uuid()) // reassigned while the request was in flight
                return r
            }
        }
        val e = SyncEngine(f.spool, switching, { f.settings }, f.tokens, f.clock, UuidGenerator, f.config, kotlin.random.Random(7))
        e.runOnce()
        assertTrue(recs.all { f.spool.stateOf(it.recordId) == SyncState.PENDING }, "kept, not quarantined")
    }

    @Test fun segmentProfileConflictIsolatesOnlyTheConflictingRecords() {
        val run = f.newRun()
        val good = f.addEcu(run, 4)
        // A second segment the Server already binds to another profile.
        val seg2 = uuid()
        f.spool.saveSegment(io.github.zawa356.romlogger.core.model.SegmentInfo(seg2, run.runId, f.profile.profileRevisionId, f.clock.now))
        f.server.segments[seg2] = run.runId to uuid()
        val bad = List(2) { f.ecu(run).copy(segmentId = seg2) }.also { f.spool.append(it) }
        val e = f.engine()
        f.drain(e)
        assertTrue(allAcked(good.map { it.recordId }))
        assertTrue(bad.all { f.spool.stateOf(it.recordId) == SyncState.QUARANTINED })
        assertEquals(2, f.spool.count(SyncState.QUARANTINED))
    }

    @Test fun otherConflictErrorsAndBacksOff() {
        val run = f.newRun()
        f.addEcu(run, 1)
        // An unknown 409 code stays on the conservative side: keep data, back off.
        f.server.batchFaults += FakeAgentServer.Fault.Status(409, errorCode = "SOME_FUTURE_CONFLICT")
        val e = f.engine()
        assertEquals(SyncCycleResult.BACKING_OFF, e.runOnce())
        assertEquals(SyncPhase.ERROR, e.status.value.phase)
        assertNotNull(e.status.value.nextAttemptAtMs)
        assertEquals(1L, f.spool.stats().pendingRecords)
        assertEquals(0, f.spool.count(SyncState.QUARANTINED))
    }

    @Test fun localOnlyNeverSent() {
        val run = f.newRun()
        val g = List(5) { f.gnss(run) }
        f.spool.append(g)
        val ecu = f.addEcu(run, 2)
        val e = f.engine()
        f.drain(e)
        assertTrue(allAcked(ecu.map { it.recordId }))
        val sent = f.server.sentRecordIds().toSet()
        assertTrue(g.none { it.recordId in sent })
        assertTrue(g.all { f.spool.stateOf(it.recordId) == SyncState.LOCAL_ONLY })
    }

    @Test fun mislabeledGnssObservationIsNotSentEvenIfSpoolReturnsIt() {
        val run = f.newRun()
        val bogus = f.gnss(run).copy(eligibility = io.github.zawa356.romlogger.core.model.SyncEligibility.SENDABLE)
        f.spool.append(listOf(bogus))
        val ecu = f.addEcu(run, 1)
        f.drain(f.engine())
        assertTrue(bogus.recordId !in f.server.sentRecordIds())
        assertTrue(allAcked(ecu.map { it.recordId }))
    }

    @Test fun noCrossDeviceSends() {
        val mine = f.newRun()
        val myRecs = f.addEcu(mine, 2)
        val other = f.newRun(deviceId = uuid(), vehicleId = uuid())
        val otherRecs = f.addEcu(other, 2)
        val unassigned = f.newRun(deviceId = null, vehicleId = null)
        val unRecs = f.addEcu(unassigned, 2)
        val e = f.engine()
        f.drain(e)
        assertTrue(allAcked(myRecs.map { it.recordId }))
        val sent = f.server.sentRecordIds().toSet()
        assertTrue((otherRecs + unRecs).none { it.recordId in sent })
        f.server.batchRequests().forEach {
            assertEquals(f.server.deviceId, (it["device_id"] as JsonPrimitive).content)
            assertEquals(mine.runId, (it["run_id"] as JsonPrimitive).content)
        }
    }

    @Test fun notConfiguredMakesNoNetworkCalls() {
        val run = f.newRun()
        f.addEcu(run, 1)
        for (s in listOf(AppSettings(), f.settings.copy(serverBaseUrl = null), f.settings.copy(deviceId = null),
            f.settings.copy(vehicleId = "not-a-uuid"))) {
            f.settings = s
            val e = f.engine()
            assertEquals(SyncCycleResult.BLOCKED, e.runOnce())
            assertEquals(SyncPhase.NOT_CONFIGURED, e.status.value.phase)
        }
        f.settings = f.settings.copy(serverBaseUrl = f.server.baseUrl, deviceId = f.server.deviceId, vehicleId = f.server.vehicleId)
        f.tokens.setToken(null)
        assertEquals(SyncCycleResult.BLOCKED, f.engine().runOnce())
        assertEquals(0, f.server.requests.size)
    }

    @Test fun nonLoopbackHttpIsRejectedWithoutNetwork() {
        f.settings = f.settings.copy(serverBaseUrl = "http://example.invalid:8080")
        val run = f.newRun()
        f.addEcu(run, 1)
        val e = f.engine()
        assertEquals(SyncCycleResult.BLOCKED, e.runOnce())
        assertEquals(SyncPhase.NOT_CONFIGURED, e.status.value.phase)
        assertEquals(0, f.server.requests.size)
    }

    @Test fun eventsAndGapsAreSentWithAgentSourceAndNoSequence() {
        val run = f.newRun()
        val start = f.event(run, segment = null)
        val gap = f.event(run, type = "values_missing", data = null, kind = RecordKind.GAP)
        f.spool.append(listOf(start, gap))
        val obs = f.ecu(run, Provenance.MEASURED)
        f.spool.append(listOf(obs))
        f.drain(f.engine())
        val stored = f.server.records
        val s = stored.getValue(start.recordId).second
        assertEquals("agent", (s["source_kind"] as JsonPrimitive).content)
        assertTrue("sequence" !in s && "segment_id" !in s && "values" !in s)
        val g = stored.getValue(gap.recordId).second
        assertEquals("gap", (g["kind"] as JsonPrimitive).content)
        assertEquals(JsonObject(emptyMap()), g["data"])
        assertEquals("ecu", (stored.getValue(obs.recordId).second["source_kind"] as JsonPrimitive).content)
    }

    @Test fun invalidLocalEventDataIsQuarantinedLocally() {
        val run = f.newRun()
        val bad = f.event(run, data = "[1,2]")
        f.spool.append(listOf(bad))
        val ok = f.addEcu(run, 1)
        f.drain(f.engine())
        assertEquals(SyncState.QUARANTINED, f.spool.stateOf(bad.recordId))
        assertTrue(bad.recordId !in f.server.sentRecordIds())
        assertTrue(allAcked(ok.map { it.recordId }))
    }

    /** S13: a result may name a profile without any record to send (nothing was read after the switch). */
    @Test fun registersTheProfileOfAnUnsentResultWithoutObservations() {
        SyncTestFixture().use { fx ->
            fx.newRun() // stores the profile, no observation
            var asked: String? = null
            val e = SyncEngine(fx.spool, AgentApiFactory { fx.api },
                { ConnectionScopes.current(fx.settings, fx.tokens, requireTokenBinding = false) },
                fx.clock, UuidGenerator, fx.config, requireTokenBinding = false,
                requiredProfiles = { asked = it; listOf(fx.profile.profileRevisionId, uuid()) }) // the 2nd is unknown here
            fx.drain(e)
            assertTrue(fx.spool.isProfileRegistered(fx.profile.profileRevisionId, asked!!))
            assertEquals(SyncCycleResult.NOTHING_TO_DO, e.runOnce(), "registered once")
        }
    }
}
