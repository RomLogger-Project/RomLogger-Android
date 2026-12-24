package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.WireCommandLease
import io.github.zawa356.romlogger.core.sync.WireReportRequest
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.util.rfc3339
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** S13: results of remote changes survive outages, restarts, permission OFF and re-enrollment. */
class RemoteResultDeliveryTest {
    private val dbFile: File = File.createTempFile("results", ".db").also { it.deleteOnExit() }
    private val drivers = mutableListOf<JdbcSqlDriver>()
    private val clock = MutableClock()
    private val profile = uuid()
    private var settings = AppSettings(serverBaseUrl = "https://a.invalid", deviceId = uuid(), vehicleId = uuid())
    private var server = FakeCommandServer()
    private var allowed = true
    private var ecuRead = true
    private var applied = 0
    private var reportStatus: Int? = null
    /** What the device itself knows about registrations (the spool). */
    private val knownUnregistered = mutableSetOf<String>()
    /** Runs right after the change was applied (network loss, OFF, ... while the results are still unsent). */
    private var afterApply: () -> Unit = {}
    private val sent = mutableListOf<WireReportRequest>()

    @AfterTest fun close() = drivers.forEach { it.close() }

    private fun uuid() = UUID.randomUUID().toString()

    private inner class Node {
        val journal = CommandJournal(JdbcSqlDriver(dbFile.absolutePath).also { drivers += it }, clock)
        val flags = RemoteFlags(journal)
        val p = RemoteCommandProcessor(object : AgentApi by server {
            override fun claim(req: io.github.zawa356.romlogger.core.sync.WireClaimRequest) = server.claim(req)
            override fun reconcile(req: io.github.zawa356.romlogger.core.sync.WireReconcileRequest) = server.reconcile(req)
            override fun report(req: WireReportRequest) = reportStatus?.let { ApiResult.HttpError(it, null, null) }
                ?: server.report(req).also { sent += req }
        }, journal, { settings }, clock, UuidGenerator, mapOf(
            RemoteActions.SUSPEND_AI_CHANGES to SuspendAiChangesHandler(flags),
            RemoteActions.APPLY_MEASUREMENT_PLAN to MockApplyMeasurementPlanHandler(true, { true }, { applied++; afterApply(); true }, { true })),
            DefaultLocalSafetyGate({ false }, { false }, { flags.aiChangesSuspended }),
            { LocalRemoteState(observedProfileRevisionId = profile) }, enabled = { allowed },
            profileRegistered = { _, id -> id !in knownUnregistered }, mayClaim = { ecuRead })
    }

    private fun lease(action: String = RemoteActions.APPLY_MEASUREMENT_PLAN) = WireCommandLease(uuid(), action, uuid(),
        server.planRevisionId!!, uuid(), rfc3339(clock.now - 1_000), rfc3339(clock.now + 60_000), null, rfc3339(clock.now + 30_000))

    /** One change applied while the network is lost right after it started. */
    private fun appliedThenOffline(n: Node): WireCommandLease {
        if (server.planRevisionId == null) server.planRevisionId = uuid()
        val l = lease()
        server.queue += l
        afterApply = { server.failReports = true }
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(n.p.pollOnce()).state)
        assertTrue(n.p.hasPendingResults())
        return l
    }

    private val all = listOf("received", "applying", "applied_unverified", "verified")

    @Test fun permissionOffStillDeliversEarlierResultsButTakesNothingNew() {
        val n = Node()
        val l = appliedThenOffline(n)
        allowed = false
        assertTrue(assertIs<PollOutcome.ReportsPending>(n.p.pollOnce()).failed, "backs off")
        server.failReports = false
        server.queue += lease()
        val before = server.claims.size to server.reconciles.size
        assertEquals(PollOutcome.NotConfigured(RemoteCommandProcessor.DISABLED_REASON), n.p.pollOnce())
        assertEquals(all, server.statesFor(l.commandId))
        assertFalse(n.p.hasPendingResults())
        assertEquals(before, server.claims.size to server.reconciles.size, "no new command is asked for")
        val calls = server.calls
        n.p.pollOnce(); n.p.reconcile()
        assertEquals(calls, server.calls, "nothing left: silent")
        assertEquals(1, applied)
    }

    @Test fun longOutageAndRestartKeepTheResultAndTheRegistrationWait() {
        val l = appliedThenOffline(Node())
        repeat(40) { clock.advance(60_000); Node().p.pollOnce() } // 40 min, restarted each time
        server.failReports = false
        server.unregisteredProfiles += profile
        val n = Node()
        n.p.pollOnce()
        assertTrue(n.p.hasPendingResults(), "the outage used up no registration wait")
        assertEquals(listOf(profile), n.p.profilesAwaitedByResults(n.journal.get(l.commandId)!!.scope!!))
        server.unregisteredProfiles.clear()
        n.p.pollOnce()
        assertEquals(all, server.statesFor(l.commandId))
        assertEquals(1, applied, "never executed again")
    }

    /** Right after the start of a recording the ECU is not read yet: a change taken then would be refused and lost. */
    @Test fun aChangeStaysAtTheServerUntilTheEcuIsRead() {
        server.planRevisionId = uuid()
        val l = lease()
        server.queue += l
        ecuRead = false
        val n = Node()
        repeat(3) { assertEquals(PollOutcome.NoCommand, n.p.pollOnce()) }
        assertEquals(0, server.claims.size)
        assertTrue(server.reconciles.isNotEmpty(), "the Server still learns the state")
        ecuRead = true
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(n.p.pollOnce()).state)
        assertEquals(1, applied)
    }

    /** The profile is registered between two polls: the result is not sent before that only to be refused. */
    @Test fun aResultOfThisPollWaitsForTheRegistrationOfItsProfile() {
        server.planRevisionId = uuid()
        val l = lease()
        server.queue += l
        server.unregisteredProfiles += profile
        knownUnregistered += profile
        val n = Node()
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(n.p.pollOnce()).state)
        assertEquals(listOf("received", "applying"), server.statesFor(l.commandId), "what needs no profile is sent at once")
        assertEquals(0, server.rejectedReports)
        assertEquals(listOf(profile), n.p.profilesAwaitedByResults(n.journal.get(l.commandId)!!.scope!!))
        server.unregisteredProfiles.clear(); knownUnregistered.clear()
        n.p.pollOnce()
        assertEquals(all, server.statesFor(l.commandId))
        assertEquals(0, server.rejectedReports)
    }

    @Test fun unregistrableProfileIsGivenUpAfterABoundedWait() {
        val n = Node()
        appliedThenOffline(n)
        server.failReports = false
        server.unregisteredProfiles += "*"
        knownUnregistered += profile
        var backedOff = 0
        var polls = 0
        while (n.p.hasPendingResults() && polls < 200) { polls++; if ((n.p.pollOnce() as? PollOutcome.ReportsPending)?.failed == true) backedOff++ }
        assertTrue(polls in 20..45, "$polls")
        assertTrue(backedOff > 10)
    }

    @Test fun permanentRefusalIsNotRepeatedAndLoginProblemsAre() {
        for (status in listOf(400, 404, 409, 410, 413)) {
            val n = Node()
            appliedThenOffline(n)
            reportStatus = status
            n.p.pollOnce()
            assertFalse(n.p.hasPendingResults(), "$status")
            reportStatus = null; server.failReports = false
        }
        for (status in listOf(401, 403, 429, 503)) {
            val n = Node()
            appliedThenOffline(n)
            reportStatus = status
            assertTrue(assertIs<PollOutcome.ReportsPending>(n.p.pollOnce()).failed, "$status")
            reportStatus = null; server.failReports = false
            n.p.pollOnce()
            assertFalse(n.p.hasPendingResults())
        }
    }

    @Test fun reEnrollmentHoldsOldResultsForTheirOwnServerAndStartsClean() {
        val l = appliedThenOffline(Node())
        val old = settings
        val oldServer = server
        settings = AppSettings(serverBaseUrl = "https://b.invalid", deviceId = uuid(), vehicleId = uuid())
        server = FakeCommandServer(planRevisionId = uuid())
        sent.clear()
        val n = Node()
        val l2 = lease()
        server.queue += l2
        afterApply = {}
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(n.p.pollOnce()).state, "the new assignment is not blocked")
        assertTrue(sent.none { it.commandId == l.commandId }, "nothing of the old assignment goes to the new Server")
        assertNull(server.reconciles.first().lastCommandId)
        assertTrue(server.reconciles.all { it.localExecutionRecords.isEmpty() })
        // Back at the old assignment: exactly its own results.
        settings = old; server = oldServer; server.failReports = false; sent.clear()
        Node().p.pollOnce()
        assertEquals(all, server.statesFor(l.commandId))
        assertTrue(sent.isNotEmpty() && sent.all { it.commandId == l.commandId && it.deviceId == old.deviceId })
    }

    @Test fun rowsFromBeforeTheUpdateBelongToTheCurrentAssignment() {
        val d = JdbcSqlDriver(dbFile.absolutePath).also { drivers += it }
        val id = uuid()
        CommandJournal(d, clock).insert(id, RemoteActions.APPLY_MEASUREMENT_PLAN, uuid(), "{}", CommandState.REJECTED, "x", null,
            rfc3339(clock.now), UuidGenerator::newId)
        d.execute("ALTER TABLE remote_commands DROP COLUMN scope")
        d.execute("ALTER TABLE remote_reports DROP COLUMN profile_waits")
        Node().p.pollOnce()
        assertEquals(listOf("rejected"), server.statesFor(id))
    }

    @Test fun suspensionEndsOnlyByTheOwnersActionAndARedeliveryDoesNotRepeatIt() {
        server.planRevisionId = uuid()
        val s = lease(RemoteActions.SUSPEND_AI_CHANGES)
        server.queue += s
        Node().p.pollOnce()
        allowed = false; allowed = true
        val n = Node() // restart
        assertTrue(n.flags.aiChangesSuspended)
        server.queue += lease()
        assertEquals("local_safety_gate:ai_changes_suspended", assertIs<PollOutcome.Processed>(n.p.pollOnce()).reason)
        n.flags.resumeAiChangesByUser()
        server.redeliverAlways = true
        server.queue.addFirst(s)
        assertIs<PollOutcome.Duplicate>(n.p.pollOnce())
        assertFalse(Node().flags.aiChangesSuspended, "the old instruction is not executed again")
        assertEquals(0, applied, "a change refused meanwhile is not applied later")
        server.redeliverAlways = false
        server.queue.clear()
        server.queue += lease()
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(n.p.pollOnce()).state)
    }

    @Test fun interruptedChangeIsReportedUnknownWhileOffAndNeverRunAgain() {
        server.planRevisionId = uuid()
        val l = lease()
        val first = Node()
        first.p.reconcile()
        first.journal.insert(l.commandId, l.action, l.planRevisionId, "{}", CommandState.RECEIVED, null, null, rfc3339(clock.now),
            UuidGenerator::newId, scope = "https://a.invalid|${settings.deviceId}|${settings.vehicleId}")
        first.journal.transition(l.commandId, CommandState.APPLYING, null, null, rfc3339(clock.now), UuidGenerator::newId)
        allowed = false
        Node().p.pollOnce()
        assertEquals(listOf("received", "applying", "unknown"), server.statesFor(l.commandId))
        allowed = true
        server.redeliverAlways = true
        server.queue += l
        Node().p.pollOnce()
        assertEquals(0, applied)
    }
}
