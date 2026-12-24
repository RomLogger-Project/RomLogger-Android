package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.sync.WireCommandLease
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.util.rfc3339
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RemoteCommandProcessorTest {
    private val dbFile: File = File.createTempFile("remote", ".db").also { it.deleteOnExit() }
    private val drivers = mutableListOf<JdbcSqlDriver>()
    private var now = 1_800_000_000_000L
    private val clock = Clock { now }
    private val plan = uuid()
    private val profile = uuid()
    private val settings = AppSettings(serverBaseUrl = "https://example.invalid", deviceId = uuid(), vehicleId = uuid())
    private val server = FakeCommandServer(planRevisionId = plan)
    private var paused = false
    private var loggingStopped = false
    private var applyCount = 0

    @AfterTest fun close() { drivers.forEach { it.close() } }

    private fun uuid() = UUID.randomUUID().toString()

    private class Node(val journal: CommandJournal, val flags: RemoteFlags, val p: RemoteCommandProcessor)

    /** A fresh "process": new driver connection on the same DB file. */
    private fun start(
        mockPlanEnabled: Boolean = false,
        planValid: Boolean = true,
        suspendHandler: ((RemoteFlags) -> CommandHandler)? = null,
        remoteEnabled: Boolean = true,
    ): Node {
        val d = JdbcSqlDriver(dbFile.absolutePath).also { drivers += it }
        val journal = CommandJournal(d, clock)
        val flags = RemoteFlags(journal)
        val counting = object : CommandHandler {
            val inner = SuspendAiChangesHandler(flags)
            override fun apply(lease: WireCommandLease): HandlerResult { applyCount++; return inner.apply(lease) }
            override fun verify(lease: WireCommandLease) = inner.verify(lease)
        }
        val handlers = mapOf(
            RemoteActions.SUSPEND_AI_CHANGES to (suspendHandler?.invoke(flags) ?: counting),
            RemoteActions.APPLY_MEASUREMENT_PLAN to MockApplyMeasurementPlanHandler(
                mockPlanEnabled, { planValid }, { applyCount++; true }, { true }),
        )
        val gate = DefaultLocalSafetyGate({ paused }, { loggingStopped }, { flags.aiChangesSuspended })
        val p = RemoteCommandProcessor(server, journal, { settings }, clock, UuidGenerator, handlers, gate,
            { LocalRemoteState(currentRunId = uuid0, observedProfileRevisionId = profile) },
            enabled = { remoteEnabled })
        return Node(journal, flags, p)
    }

    private val uuid0 = uuid()

    private fun lease(
        action: String = RemoteActions.SUSPEND_AI_CHANGES,
        commandId: String = uuid(),
        planRev: String = plan,
        issued: Long = now - 1_000,
        expires: Long = now + 60_000,
        expectedProfile: String? = null,
        taskId: String = uuid(),
    ) = WireCommandLease(commandId, action, taskId, planRev, uuid(), rfc3339(issued), rfc3339(expires),
        expectedProfile, rfc3339(now + 30_000))

    private fun pollWith(n: Node, l: WireCommandLease): PollOutcome {
        server.queue.addLast(l)
        return n.p.pollOnce()
    }

    @Test fun happyPathSuspendIsVerified() {
        val n = start()
        val l = lease()
        val out = pollWith(n, l)
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.VERIFIED, null), out)
        assertEquals(listOf("received", "applying", "applied_unverified", "verified"), server.statesFor(l.commandId))
        assertTrue(n.flags.aiChangesSuspended)
        assertEquals(1, applyCount)
        // claim carried the adopted plan revision and the reconciled client revision
        assertEquals(plan, server.claims.last().currentPlanRevisionId)
        assertEquals(server.reconciles.last().clientStateRevision, server.claims.last().clientStateRevision)
        assertEquals(uuid0, server.reconciles.last().currentRunId)
        assertEquals(profile, server.reconciles.last().observedProfileRevisionId)
    }

    @Test fun ct12OldPlanRevisionRejected() {
        val n = start()
        n.p.reconcile()
        val l = lease(planRev = uuid())
        val out = pollWith(n, l)
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.REJECTED, "stale_plan_revision"), out)
        assertEquals(listOf("rejected"), server.statesFor(l.commandId))
        assertEquals(0, applyCount)
    }

    @Test fun ct12ExpiredLeaseReportedExpired() {
        val n = start()
        val l = lease(issued = now - 120_000, expires = now - 1)
        val out = pollWith(n, l)
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.EXPIRED, "expired"), out)
        assertEquals(listOf("expired"), server.statesFor(l.commandId))
        assertEquals(0, applyCount)
    }

    @Test fun ct12ConflictingExpectedProfileRejected() {
        val n = start()
        val l = lease(expectedProfile = uuid())
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.REJECTED, "profile_revision_conflict"), pollWith(n, l))
        val ok = lease(expectedProfile = profile)
        assertEquals(CommandState.VERIFIED, (pollWith(n, ok) as PollOutcome.Processed).state)
    }

    @Test fun ct12DuplicateRedeliveredAfterRestartExecutedOnce() {
        server.redeliverAlways = true
        val l = lease()
        val first = start()
        assertEquals(CommandState.VERIFIED, (pollWith(first, l) as PollOutcome.Processed).state)
        val reportsBefore = server.reports.size
        // restart: new process, Server redelivers the same command_id
        val second = start()
        val out = second.p.pollOnce()
        assertEquals(PollOutcome.Duplicate(l.commandId, CommandState.VERIFIED), out)
        assertEquals(1, applyCount)
        // the last report was re-sent with the same report_id (idempotent), no new state
        assertEquals(reportsBefore, server.reports.size)
        assertEquals(1, server.reports.count { it.state == "verified" })
    }

    @Test fun unknownActionRejected() {
        val n = start()
        val l = lease(action = "reset_ecu")
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.REJECTED, "unsupported_action"), pollWith(n, l))
        assertEquals(listOf("rejected"), server.statesFor(l.commandId))
    }

    @Test fun mockPlanActionDisabledByDefault() {
        val n = start(mockPlanEnabled = false)
        val l = lease(action = RemoteActions.APPLY_MEASUREMENT_PLAN)
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.REJECTED, "unsupported_action"), pollWith(n, l))
        assertEquals(0, applyCount)
    }

    @Test fun mockPlanActionWhenEnabledValidatesPlan() {
        val bad = start(mockPlanEnabled = true, planValid = false)
        val l1 = lease(action = RemoteActions.APPLY_MEASUREMENT_PLAN)
        assertEquals(PollOutcome.Processed(l1.commandId, CommandState.REJECTED, "plan_validation_failed"), pollWith(bad, l1))
        assertEquals(0, applyCount)
        val good = start(mockPlanEnabled = true, planValid = true)
        val l2 = lease(action = RemoteActions.APPLY_MEASUREMENT_PLAN)
        assertEquals(CommandState.VERIFIED, (pollWith(good, l2) as PollOutcome.Processed).state)
        assertEquals(1, applyCount)
    }

    @Test fun malformedIdsRejected() {
        val n = start()
        val l = lease(taskId = "not-a-uuid")
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.REJECTED, "malformed_id"), pollWith(n, l))
        // malformed command_id: journaled locally, never reported (it would go into the URL path)
        val bad = lease(commandId = "../x")
        assertEquals(PollOutcome.Processed("../x", CommandState.REJECTED, "malformed_command_id"), pollWith(n, bad))
        assertTrue(server.reports.none { it.commandId == "../x" })
        assertEquals(0, applyCount)
    }

    @Test fun malformedTimestampAndFutureIssueRejected() {
        val n = start()
        val l = lease().copy(expiresAt = "tomorrow")
        assertEquals("malformed_timestamp", (pollWith(n, l) as PollOutcome.Processed).reason)
        val f = lease(issued = now + 10 * 60_000, expires = now + 20 * 60_000)
        assertEquals("issued_in_future", (pollWith(n, f) as PollOutcome.Processed).reason)
        // Server isoformat() with microseconds and +00:00 offset parses
        val iso = lease().copy(issuedAt = rfc3339(now - 1000).replace("Z", "123+00:00"))
        assertEquals(CommandState.VERIFIED, (pollWith(n, iso) as PollOutcome.Processed).state)
    }

    @Test fun restartWithApplyingEntryReportsUnknownAndReconcileListsIt() {
        val l = lease()
        // crash simulation: handler throws an Error (not Exception) after APPLYING was persisted
        val crashing = start(suspendHandler = { _ ->
            object : CommandHandler {
                override fun apply(lease: WireCommandLease): HandlerResult = throw Crash()
                override fun verify(lease: WireCommandLease) = HandlerResult.Ok
            }
        })
        server.queue.addLast(l)
        runCatching { crashing.p.pollOnce() }.also { assertIs<Crash>(it.exceptionOrNull()) }
        assertEquals(CommandState.APPLYING, crashing.journal.get(l.commandId)!!.state)

        server.redeliverAlways = true
        val after = start()
        val rec = after.p.reconcile()
        assertIs<ReconcileOutcome.Ok>(rec)
        assertEquals("action_required", rec.status)
        assertEquals(CommandState.UNKNOWN, after.journal.get(l.commandId)!!.state)
        assertEquals("unknown", server.statesFor(l.commandId).last())
        val records = server.reconciles.last().localExecutionRecords
        assertEquals(1, records.size)
        assertEquals(l.commandId, records[0]["command_id"]!!.toString().trim('"'))
        assertEquals(l.commandId, server.reconciles.last().lastCommandId)
        // Server does not deliver while local records exist; even if a lease came back it is not re-run.
        assertEquals(PollOutcome.NoCommand, after.p.pollOnce())
        assertEquals(0, applyCount)
        // user acknowledges -> records cleared on next reconcile; still never re-executed
        assertTrue(after.p.acknowledgeUnknownByUser(l.commandId))
        val out = after.p.pollOnce()
        assertTrue(server.reconciles.last().localExecutionRecords.isEmpty())
        assertEquals(PollOutcome.Duplicate(l.commandId, CommandState.UNKNOWN), out)
        assertEquals(0, applyCount)
    }

    /**
     * S8-C (#66): after a process restart the owner session is gone, so remote traffic is off. The
     * interrupted command must still stop looking like work in progress on the device, without sending.
     */
    @Test fun restartWithRemoteTrafficOffMarksTheInterruptedCommandUnknownAndSendsOnlyThatResult() {
        val crashing = start(suspendHandler = { _ ->
            object : CommandHandler {
                override fun apply(lease: WireCommandLease): HandlerResult = throw Crash()
                override fun verify(lease: WireCommandLease) = HandlerResult.Ok
            }
        })
        val l = lease()
        server.queue.addLast(l)
        runCatching { crashing.p.pollOnce() }.also { assertIs<Crash>(it.exceptionOrNull()) }
        val before = server.claims.size to server.reconciles.size
        val after = start(remoteEnabled = false)
        assertIs<PollOutcome.NotConfigured>(after.p.pollOnce())
        assertEquals(CommandState.UNKNOWN, after.journal.get(l.commandId)!!.state)
        // S13: the result of the earlier command is still delivered, nothing new is asked for.
        assertEquals(before, server.claims.size to server.reconciles.size)
        assertEquals(0, applyCount)
        assertEquals("unknown", server.statesFor(l.commandId).last())
    }

    private class Crash : Error()

    @Test fun reportRetryReusesReportId() {
        val n = start()
        server.failReports = true
        val l = lease()
        assertEquals(CommandState.VERIFIED, (pollWith(n, l) as PollOutcome.Processed).state)
        assertTrue(server.reports.isEmpty())
        val pending = n.journal.pendingReports()
        assertEquals(listOf("received", "applying", "applied_unverified", "verified"), pending.map { it.state.wire })
        server.failReports = false
        // retried on the next cycle, in order, with the stored report_ids and identical content
        val restarted = start()
        restarted.p.pollOnce()
        assertEquals(pending.map { it.reportId }, server.reports.map { it.reportId })
        assertEquals(pending.map { it.reportedAt }, server.reports.map { it.reportedAt })
        assertTrue(restarted.journal.pendingReports().isEmpty())
        assertEquals(1, applyCount)
    }

    @Test fun localGateBlocks() {
        val n = start()
        paused = true
        val l = lease()
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.REJECTED,
            "local_safety_gate:remote_changes_paused_by_user"), pollWith(n, l))
        paused = false
        loggingStopped = true
        val p = start(mockPlanEnabled = true)
        val l2 = lease(action = RemoteActions.APPLY_MEASUREMENT_PLAN)
        assertEquals("local_safety_gate:logging_stopped_by_user", (pollWith(p, l2) as PollOutcome.Processed).reason)
        assertEquals(0, applyCount)
    }

    @Test fun suspendBlocksLaterMeasurementChangesUntilUserResumes() {
        val n = start(mockPlanEnabled = true)
        pollWith(n, lease())
        assertTrue(n.flags.aiChangesSuspended)
        val l = lease(action = RemoteActions.APPLY_MEASUREMENT_PLAN)
        assertEquals("local_safety_gate:ai_changes_suspended", (pollWith(n, l) as PollOutcome.Processed).reason)
        n.flags.resumeAiChangesByUser()
        assertFalse(n.flags.aiChangesSuspended)
    }

    @Test fun clientStateRevisionMonotonicAcrossRestart() {
        val a = start()
        a.p.reconcile()
        val r1 = a.journal.clientStateRevision
        a.p.reconcile() // unchanged state -> same revision, identical body re-sent
        assertEquals(r1, a.journal.clientStateRevision)
        assertEquals(server.reconciles[0], server.reconciles[1])
        pollWith(a, lease()) // state changes (last_command_id)
        val b = start()
        now += 5_000
        b.p.reconcile()
        val r2 = b.journal.clientStateRevision
        assertTrue(r2 > r1)
        val revs = server.reconciles.map { it.clientStateRevision.toLong() }
        assertEquals(revs.sorted(), revs)
    }

    @Test fun notConfiguredDoesNothingRemote() {
        val d = JdbcSqlDriver().also { drivers += it }
        val j = CommandJournal(d, clock)
        val p = RemoteCommandProcessor(server, j, { AppSettings() }, clock, UuidGenerator, emptyMap(),
            DefaultLocalSafetyGate({ false }, { false }))
        assertIs<PollOutcome.NotConfigured>(p.pollOnce())
        assertTrue(server.claims.isEmpty() && server.reconciles.isEmpty())
    }

    @Test fun reconcileFailureBlocksClaim() {
        val n = start()
        server.failReconcile = true
        server.queue.addLast(lease())
        assertIs<PollOutcome.ReconcileFailed>(n.p.pollOnce())
        assertTrue(server.claims.isEmpty())
    }
}
