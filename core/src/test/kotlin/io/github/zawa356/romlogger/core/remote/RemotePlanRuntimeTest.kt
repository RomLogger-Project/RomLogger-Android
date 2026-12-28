package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.ManualTicker
import io.github.zawa356.romlogger.core.acquisition.MockEcuSource
import io.github.zawa356.romlogger.core.acquisition.MockGnssSource
import io.github.zawa356.romlogger.core.acquisition.SessionManager
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.RemoteItems
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.definitions.StandardParameterCatalog
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.WireCommandLease
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.util.rfc3339
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S5-A1: product wiring ([RemotePlanRuntime]) end to end with a real [SessionManager], synthetic
 * sources and the fake command Server: owner session gating, switching while recording, the
 * applied-measurement view and the default-off state.
 */
class RemotePlanRuntimeTest {
    private val dbFile = File.createTempFile("runtime", ".db").also { it.delete() }
    private val driver = JdbcSqlDriver(dbFile.path)
    private val clock = MutableClock(1_800_000_000_000L)
    private val spool = SqliteSpool(driver, clock)
    private val ticker = ManualTicker(clock.now)
    private val settings = AppSettings(serverBaseUrl = "https://example.invalid",
        deviceId = UUID.randomUUID().toString(), vehicleId = UUID.randomUUID().toString())
    private val session = SessionManager(spool, clock, UuidGenerator, { settings })
    private val factory = ProfileRevisionFactory(UuidGenerator, clock)
    private val journal = CommandJournal(driver, clock)
    private val server = FakeCommandServer()
    private val fp = "romlogger-standard-parameters-v1"
    private var measured = false
    private var userStopped = false
    private var rtRef: RemotePlanRuntime? = null

    @AfterTest fun close() { session.close(); driver.close(); dbFile.delete() }

    private fun uuid() = UUID.randomUUID().toString()

    private fun bindings(p: MeasurementProfile, rev: ProfileRevision): List<SourceBinding> {
        val out = ArrayList<SourceBinding>()
        val ecu = rev.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }
        val gnss = rev.parameters.filter { it.channel == ChannelKind.GNSS }.map { it.parameterId }
        if (ecu.isNotEmpty()) out += SourceBinding(MockEcuSource(ticker), AcquisitionRequest(ecu, p.ecuTargetHz))
        if (gnss.isNotEmpty()) out += SourceBinding(MockGnssSource(ticker), AcquisitionRequest(gnss, p.gnssHz))
        return out
    }

    private fun runtime(flags: RemoteConfigFlags = RemoteConfigFlags.PRODUCTION, buildAllowed: Boolean = true,
                        features: RemoteContractFeatures = RemoteContractFeatures.LEGACY, permission: () -> Boolean = { false },
                        readiness: ((MeasurementProfile) -> String?)? = null, onVerified: (MeasurementProfile) -> Unit = {}, onApply: () -> Unit = {}, beforeVerify: (() -> Unit)? = null): Pair<RemotePlanRuntime, RemoteCommandProcessor> {
        val ts = RemoteTestSession(buildAllowed, { clock.now }, { session.snapshot.value.runId.takeIf { session.snapshot.value.loggerState == io.github.zawa356.romlogger.core.acquisition.LoggerState.LOGGING } })
        val rt = RemotePlanRuntime(flags, ts, journal, session, spool, MeasurementPlanTranslator(StandardParameterCatalog),
            factory, { fp }, { pr, r -> onApply(); bindings(pr, r) }, { settings.deviceId to settings.vehicleId }, { measured }, features,
            switchReadiness = readiness, ownerPermission = permission, onVerified = onVerified)
        val p = RemoteCommandProcessor(server, journal, { settings }, clock, UuidGenerator,
            mapOf(RemoteActions.SUSPEND_AI_CHANGES to SuspendAiChangesHandler(RemoteFlags(journal)),
                RemoteActions.APPLY_MEASUREMENT_PLAN to (if (beforeVerify == null) rt.handler else object : CommandHandler by rt.handler {
                    override fun verify(lease: WireCommandLease): HandlerResult { beforeVerify(); return rt.handler.verify(lease) }
                })),
            DefaultLocalSafetyGate({ false }, { userStopped }),
            { session.snapshot.value.let { LocalRemoteState(it.runId, it.profileRevisionId, rtRef?.observedRevisionIds() ?: emptyList()) } },
            enabled = { rt.remoteTrafficAllowed() }, features = features)
        rtRef = rt
        return rt to p
    }

    private fun tick(ms: Long) { clock.advance(ms); ticker.advanceTo(clock.now); session.flush() }

    private fun startLogging(): ProfileRevision {
        val std = BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!
        val rev = factory.create(std, fp)
        session.start(rev, bindings(std, rev))
        tick(1_000)
        return rev
    }

    private fun lease(planRev: String = uuid(), params: String = ECU_GNSS): WireCommandLease {
        val plan = """{"schema":"romlogger.measurement_plan.v1","plan_revision_id":"$planRev","content_hash":"${"b".repeat(64)}",
            "purpose":"synthetic","capability_snapshot_id":null,"parameters":[$params]}"""
        return WireCommandLease(uuid(), RemoteActions.APPLY_MEASUREMENT_PLAN, uuid(), planRev, uuid(),
            rfc3339(clock.now - 1_000), rfc3339(clock.now + 60_000), null, rfc3339(clock.now + 30_000),
            Json.parseToJsonElement(plan) as JsonObject)
    }

    @Test fun productDefaultSendsNothingAndAppliesNothing() {
        val (rt, p) = runtime()
        startLogging()
        server.queue += lease()
        assertIs<PollOutcome.NotConfigured>(p.pollOnce())
        assertEquals(0, server.calls)
        assertFalse(rt.summary().remoteApplyEnabled)
    }

    @Test fun ownerSessionRequiresBuildAllowanceAndRecording() {
        val (rt, _) = runtime(buildAllowed = false)
        startLogging()
        assertIs<RemoteTestSession.EnableResult.Refused>(rt.testSession.enableByOwner())
        val (rt2, _) = runtime()
        session.stop()
        assertEquals("not_logging", assertIs<RemoteTestSession.EnableResult.Refused>(rt2.testSession.enableByOwner()).reason)
    }

    @Test fun ownerSessionSwitchesWhileRecordingAndViewFollowsAppliedRevision() {
        val (rt, p) = runtime()
        val first = startLogging()
        val run = session.snapshot.value.runId!!
        assertIs<RemoteTestSession.EnableResult.Enabled>(rt.testSession.enableByOwner())
        val l = lease()
        server.queue += l
        clock.advance(1) // the switch happens after the last sample (no tick: no new samples yet)
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(CommandState.VERIFIED, out.state, out.reason)
        val snap = session.snapshot.value
        assertEquals(run, snap.runId)
        assertNotEquals(first.profileRevisionId, snap.profileRevisionId)
        assertTrue(ChannelKind.GNSS in snap.sensorProfileRevisionIds, "derived GNSS revision exposed")
        assertEquals(listOf(snap.profileRevisionId!!, snap.sensorProfileRevisionIds.getValue(ChannelKind.GNSS)), rt.observedRevisionIds())

        // Immediately after the switch: values from before the new segment are not shown as current.
        val active = rt.switcher.activeRevision()!!
        val before = AppliedMeasurementView.build(session.snapshot.value, active, clock.now)
        // ECU exactly as planned; GNSS is enabled as a group (MeasurementPlanTranslator).
        assertEquals(setOf("ecu.engine_speed", "ecu.boost"), before.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }.toSet())
        assertTrue(before.any { it.parameterId == "gnss.latitude" })
        assertTrue(before.none { it.status == AppliedValueStatus.MEASURED }, "synthetic never shown as measured")
        assertTrue(before.filter { it.parameterId == "ecu.engine_speed" }.all { it.status == AppliedValueStatus.PREVIOUS_SEGMENT && it.value == null }, "B $before")

        tick(2_000)
        val after = AppliedMeasurementView.build(session.snapshot.value, active, clock.now)
        assertTrue(after.filter { it.channel == ChannelKind.ECU }.all { it.status == AppliedValueStatus.SYNTHETIC && it.value != null }, "A $after")
        // Saved records under the new revision carry exactly the applied ECU parameters.
        val obs = spool.records(run, 10_000, -1).filter { it.kind == RecordKind.OBSERVATION && it.profileRevisionId == active.profileRevisionId }
        assertTrue(obs.isNotEmpty() && obs.all { o -> o.values.map { it.parameterId }.toSet() == setOf("ecu.engine_speed", "ecu.boost") })
        session.stop()
        val s = rt.summary()
        assertEquals(l.planRevisionId, s.appliedPlanRevisionId)
        assertFalse(s.appliedPlanActive, "stopped: applied plan no longer recording")
        assertEquals(CommandState.VERIFIED, s.lastCommand!!.state)
        assertFalse(rt.testSession.isActive(), "session ends with the run")
        assertFalse(rt.remoteTrafficAllowed())
    }

    @Test fun sessionExpiresAndEndsOnNewRun() {
        val (rt, _) = runtime()
        startLogging()
        rt.testSession.enableByOwner(10_000)
        assertTrue(rt.testSession.isActive())
        clock.advance(10_000)
        assertFalse(rt.testSession.isActive())
        rt.testSession.enableByOwner()
        session.stop(); startLogging()
        assertFalse(rt.testSession.isActive(), "a new run needs a new owner action")
    }

    @Test fun measuredSourcesNeedOwnerSessionEvenWithTestFlag() {
        val (_, p) = runtime(RemoteConfigFlags(applyMeasurementPlan = true))
        measured = true
        val first = startLogging()
        server.queue += lease()
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(CommandState.REJECTED, out.state)
        assertEquals("measured_sources_need_owner_session", out.reason)
        assertEquals(first.profileRevisionId, session.snapshot.value.profileRevisionId)
    }

    @Test fun notRecordingIsRejectedNotFailed() {
        val (_, p) = runtime(RemoteConfigFlags(applyMeasurementPlan = true))
        server.queue += lease()
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(CommandState.REJECTED, out.state)
        assertEquals("not_logging", out.reason)
    }

    @Test fun userStopWinsOverActiveSession() {
        val (rt, p) = runtime()
        val first = startLogging()
        rt.testSession.enableByOwner()
        userStopped = true
        server.queue += lease()
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals("local_safety_gate:logging_stopped_by_user", out.reason)
        assertEquals(first.profileRevisionId, session.snapshot.value.profileRevisionId)
        assertNull(rt.summary().appliedPlanRevisionId)
    }

    // ------------------------------------------------------------ S10 addendum: stored owner permission

    private fun appliedState(p: RemoteCommandProcessor): Pair<CommandState, String?> =
        assertIs<PollOutcome.Processed>(p.pollOnce()).let { it.state to it.reason }

    @Test fun storedPermissionHoldsAcrossRunsWithoutATimeLimit() {
        var allowed = true
        measured = true
        val (rt, p) = runtime(buildAllowed = false, features = RemoteContractFeatures.M3, permission = { allowed })
        assertFalse(rt.remoteTrafficAllowed(), "not recording: nothing is asked for")
        assertIs<PollOutcome.NotConfigured>(p.pollOnce())
        startLogging()
        val run = session.snapshot.value.runId
        repeat(3) { i -> // consecutive changes in one run
            val l = lease(params = if (i % 2 == 0) ECU_GNSS else ONE_ECU)
            server.queue += l
            assertEquals(CommandState.VERIFIED to null, appliedState(p))
            assertEquals(l.planRevisionId, rt.handler.currentAppliedPlan())
            tick(1_000)
        }
        assertEquals(run, session.snapshot.value.runId)
        clock.advance(3 * 3_600_000L)
        assertTrue(rt.permissionActive(), "no 60 min limit")
        session.stop()
        assertFalse(rt.remoteTrafficAllowed())
        val device = startLogging()
        assertEquals(device.profileRevisionId, session.snapshot.value.profileRevisionId, "a new run starts on the device profile")
        assertNull(rt.handler.currentAppliedPlan())
        server.queue += lease()
        assertEquals(CommandState.VERIFIED to null, appliedState(p))
        allowed = false
        val rev = session.snapshot.value.profileRevisionId
        val calls = server.calls
        server.queue += lease()
        assertIs<PollOutcome.NotConfigured>(p.pollOnce())
        assertEquals(calls, server.calls, "OFF: no request at all")
        assertEquals(rev, session.snapshot.value.profileRevisionId, "OFF does not disturb the running measurement")
    }

    @Test fun storedPermissionTurnedOffBeforeApplyStopsTheChange() {
        var allowed = true
        val (rt, p) = runtime(buildAllowed = false, permission = { allowed })
        val first = startLogging()
        p.reconcile()
        val l = lease()
        assertNull(rt.handler.precheck(l))
        allowed = false
        assertEquals(HandlerResult.Failed("remote_apply_disabled_before_apply"), rt.handler.apply(l))
        assertEquals(first.profileRevisionId, session.snapshot.value.profileRevisionId)
    }

    @Test fun storedPermissionDoesNotOverrideUserStopReceiptOrPlanChecks() {
        val (_, p) = runtime(buildAllowed = false, permission = { true })
        val first = startLogging()
        userStopped = true
        server.queue += lease()
        assertEquals("local_safety_gate:logging_stopped_by_user", appliedState(p).second)
        userStopped = false // the next drive's run
        server.queue += lease(params = """{"parameter_id":"ecu.no_such_item","unit":"rpm","sensor_kind":"ecu","rate_hz":1.0}""")
        assertTrue(appliedState(p).second!!.startsWith("plan_rejected:"))
        server.refuseReceipt = 409
        server.queue += lease()
        assertEquals(CommandState.REJECTED to "receipt_refused_by_server", appliedState(p))
        assertEquals(first.profileRevisionId, session.snapshot.value.profileRevisionId)
        server.refuseReceipt = null
        server.queue += lease()
        assertEquals(CommandState.VERIFIED to null, appliedState(p), "a refusal does not block the next change")
    }

    /** Power cut while waiting for the receipt: certainly not applied, so later changes are not blocked. */
    @Test fun interruptionBeforeApplyIsRejectedAndDoesNotBlockTheNextChange() {
        val l = lease()
        journal.insert(l.commandId, l.action, l.planRevisionId, "{}", CommandState.RECEIVED, null, null, rfc3339(clock.now), UuidGenerator::newId)
        val (_, p) = runtime(buildAllowed = false, permission = { true }) // new process
        startLogging()
        server.queue += lease()
        assertEquals(CommandState.VERIFIED to null, appliedState(p))
        assertEquals(CommandState.REJECTED, journal.get(l.commandId)!!.state)
        assertTrue(server.reconciles.last().localExecutionRecords.isEmpty())
        assertTrue(server.statesFor(l.commandId).none { it in setOf("unknown", "applying", "verified") })
    }

    @Test fun sourceRefusalKeepsTheRunningProfile() {
        val (rt, p) = runtime(buildAllowed = false, permission = { true }, onApply = { error("ECU not reading") })
        val first = startLogging()
        server.queue += lease()
        assertEquals(CommandState.FAILED to "profile_switch_refused", appliedState(p))
        assertEquals(first.profileRevisionId, session.snapshot.value.profileRevisionId)
        assertNull(rt.handler.currentAppliedPlan())
    }

    // ------------------------------------------------------------ S5 contract candidates (#144-#146)

    @Test fun legacyWireOmitsCandidateFields() {
        val (rt, p) = runtime()
        startLogging(); rt.testSession.enableByOwner()
        server.queue += lease()
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
        assertTrue(server.claims.all { it.appliedPlanRevisionId == null })
        assertTrue(server.reports.all { it.observedProfileRevisionIds == null })
        val json = io.github.zawa356.romlogger.core.sync.WireJson.keepNulls
        val c = json.encodeToString(io.github.zawa356.romlogger.core.sync.WireClaimRequest.serializer(), server.claims.last())
        val r = json.encodeToString(io.github.zawa356.romlogger.core.sync.WireReportRequest.serializer(), server.reports.last())
        assertFalse("applied_plan_revision_id" in c, c)
        assertFalse("observed_profile_revision_ids" in r, r)
        assertTrue("\"current_plan_revision_id\":null" in c || "current_plan_revision_id" in c, "existing keys kept")
    }

    @Test fun candidateReportsAllObservedRevisionsAndSeparatesAppliedPlan() {
        val (rt, p) = runtime(features = RemoteContractFeatures.M3)
        server.planRevisionId = uuid()      // approved scope adopted from reconcile
        server.useAppliedPlanField = true
        startLogging(); rt.testSession.enableByOwner()
        val l = lease()
        server.queue += l
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
        val verified = server.reports.last { it.state == "verified" }
        val snap = session.snapshot.value
        assertEquals(listOf(snap.profileRevisionId!!, snap.sensorProfileRevisionIds.getValue(ChannelKind.GNSS)), verified.observedProfileRevisionIds)
        assertEquals(snap.profileRevisionId, verified.observedProfileRevisionId, "single field kept for old Servers")
        // Next claim: approved scope unchanged, applied plan in its own field -> not redelivered.
        p.pollOnce()
        val last = server.claims.last()
        assertEquals(server.planRevisionId, last.currentPlanRevisionId)
        assertEquals(l.planRevisionId, last.appliedPlanRevisionId)
        assertEquals(1, server.statesFor(l.commandId).count { it == "verified" })
    }

    @Test fun serverResolvedUnknownIsClosedLocallyAndNeverReexecuted() {
        // Inert fixture hook (not in the confirmed #144 contract; M3 keeps it off).
        val (rt, p) = runtime(features = RemoteContractFeatures(appliedPlanRevisionInClaim = true, multiObservedRevisions = true, serverResolvedUnknown = true))
        startLogging(); rt.testSession.enableByOwner()
        // Simulate an apply interrupted by a restart: journal entry left in APPLYING.
        val l = lease()
        journal.insert(l.commandId, l.action, l.planRevisionId, "{}", CommandState.RECEIVED, null, null, rfc3339(clock.now), UuidGenerator::newId)
        journal.transition(l.commandId, CommandState.APPLYING, null, null, rfc3339(clock.now), UuidGenerator::newId)
        val before = session.snapshot.value.profileRevisionId
        p.reconcile()
        assertEquals(CommandState.UNKNOWN, journal.get(l.commandId)!!.state)
        assertTrue(server.reconciles.last().localExecutionRecords.isNotEmpty())
        server.resolved += io.github.zawa356.romlogger.core.sync.WireResolvedCommand(l.commandId, "failed", "admin_checked_device")
        p.reconcile()
        assertTrue(journal.get(l.commandId)!!.locallyClosed)
        assertEquals(CommandState.UNKNOWN, journal.get(l.commandId)!!.state, "never turned into success")
        // A new approved command can now be claimed and applied; the old one never re-runs.
        server.queue += lease()
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
        assertTrue(server.reconciles.last().localExecutionRecords.isEmpty())
        assertNotEquals(before, session.snapshot.value.profileRevisionId)
        assertTrue(server.statesFor(l.commandId).none { it == "verified" })
    }

    @Test fun noNewLeaseWhileEarlierReportsAreUndelivered() {
        val (rt, p) = runtime()
        startLogging(); rt.testSession.enableByOwner()
        server.unregisteredProfiles += "*" // applied reports wait for profile registration
        server.queue += lease()
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
        val second = lease()
        server.queue += second
        val claims = server.claims.size
        assertEquals(PollOutcome.ReportsPending(failed = false, retryAfterSec = null), p.pollOnce())
        assertEquals(claims, server.claims.size, "no claim while the earlier report is pending")
        server.unregisteredProfiles.clear()
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(second.commandId, out.commandId)
        assertEquals(CommandState.VERIFIED, out.state, out.reason)
    }

    @Test fun reportDeliveryErrorIsSurfacedForBackoff() {
        val (rt, p) = runtime()
        startLogging(); rt.testSession.enableByOwner()
        server.failReports = true
        server.queue += lease()
        assertEquals("receipt_not_confirmed", assertIs<PollOutcome.Processed>(p.pollOnce()).reason)
        val o = assertIs<PollOutcome.ReportsPending>(p.pollOnce())
        assertTrue(o.failed)
        val sched = RemotePollScheduler()
        sched.onPolled(0, o)
        assertFalse(sched.due(1_999, true)); assertEquals(1, sched.consecutiveFailures)
    }

    @Test fun notAlignedReconcileTakesNoLease() {
        val (rt, p) = runtime()
        startLogging(); rt.testSession.enableByOwner()
        server.reconcileStatus = "action_required"
        val l = lease()
        server.queue += l
        assertEquals(PollOutcome.NotAligned("action_required"), p.pollOnce())
        assertTrue(server.claims.isEmpty(), "no claim, so the approved command is not used up")
        server.reconcileStatus = null
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
    }

    @Test fun samePlanCanBeAppliedAgainInANewRunButNotTwiceInOneRun() {
        val (rt, p) = runtime()
        startLogging(); rt.testSession.enableByOwner()
        val l = lease()
        server.queue += l
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
        val again = lease(planRev = l.planRevisionId)
        server.queue += again
        assertEquals("plan_already_current", assertIs<PollOutcome.Processed>(p.pollOnce()).reason)
        // New run: device profile again; the old plan is not reported as in effect.
        session.stop(); startLogging(); rt.testSession.enableByOwner()
        assertNull(rt.summary().takeIf { it.appliedPlanActive })
        val third = lease(planRev = l.planRevisionId)
        server.queue += third
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(third.commandId, out.commandId)
        assertEquals(CommandState.VERIFIED, out.state, out.reason)
        assertTrue(server.claims.dropLast(1).last().currentPlanRevisionId == null, "claim in the new run did not report the old plan")
    }

    // ------------------------------------------------------------ wire v1.3 (Server PR #147)

    @Test fun m3ClaimSendsExplicitNullBeforeAnyApplyAndLegacyOmitsTheKey() {
        val base = io.github.zawa356.romlogger.core.sync.WireClaimRequest(deviceId = uuid(), vehicleId = uuid(),
            currentPlanRevisionId = uuid(), clientStateRevision = "1")
        val enc = io.github.zawa356.romlogger.core.sync.OkHttpAgentApi.Companion::encodeClaim
        assertFalse("applied_plan_revision_id" in enc(base), "legacy: key absent")
        assertTrue("\"applied_plan_revision_id\":null" in enc(base.copy(includeAppliedPlan = true)), enc(base.copy(includeAppliedPlan = true)))
        val id = uuid()
        assertTrue("\"applied_plan_revision_id\":\"$id\"" in enc(base.copy(includeAppliedPlan = true, appliedPlanRevisionId = id)))

        val (rt, p) = runtime(features = RemoteContractFeatures.M3)
        startLogging(); rt.testSession.enableByOwner()
        p.pollOnce()
        val c = server.claims.last()
        assertTrue(c.includeAppliedPlan && c.appliedPlanRevisionId == null, "M3: explicit null before any apply")
    }

    @Test fun m3ApprovedScopeFollowsNewPlanWithoutLocalChange() {
        val (rt, p) = runtime(features = RemoteContractFeatures.M3)
        startLogging(); rt.testSession.enableByOwner()
        val a = uuid(); server.planRevisionId = a
        p.pollOnce()
        assertEquals(a, server.claims.last().currentPlanRevisionId)
        val b = uuid(); server.planRevisionId = b // plan B approved on the Server, device unchanged
        p.pollOnce()
        assertEquals(b, server.claims.last().currentPlanRevisionId, "reconcile re-sent before claim adopts B")
        // A suspend for B's task is now matched against B and applied.
        val suspend = WireCommandLease(uuid(), RemoteActions.SUSPEND_AI_CHANGES, uuid(), b, uuid(),
            rfc3339(clock.now - 1_000), rfc3339(clock.now + 60_000), null, rfc3339(clock.now + 30_000))
        server.queue += suspend
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
    }

    @Test fun sensorOnlyPlanRejectedOnLegacyAndReportedWithRegisteredRevisionsOnM3() {
        val gnssOnly = """{"parameter_id":"gnss.latitude","unit":"deg","sensor_kind":"gnss","rate_hz":1.0}"""
        run {
            val (rt, p) = runtime()
            startLogging(); rt.testSession.enableByOwner()
            server.queue += lease(params = gnssOnly)
            assertEquals("plan_rejected:sensor_only_plan_unsupported", assertIs<PollOutcome.Processed>(p.pollOnce()).reason)
            session.stop()
        }
        val (rt, p) = runtime(features = RemoteContractFeatures.M3)
        startLogging(); rt.testSession.enableByOwner()
        server.queue += lease(params = gnssOnly)
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
        val snap = session.snapshot.value
        val gnssRev = snap.sensorProfileRevisionIds.getValue(ChannelKind.GNSS)
        val verified = server.reports.last { it.state == "verified" }
        assertEquals(listOf(gnssRev), verified.observedProfileRevisionIds, "unregistered primary (no ECU) not reported")
        assertEquals(gnssRev, verified.observedProfileRevisionId, "single key is a member of the list")
    }

    @Test fun instructionAcceptedInOneRunIsNeverAppliedToAnother() {
        val (rt, p) = runtime(features = RemoteContractFeatures.M3)
        startLogging(); rt.testSession.enableByOwner()
        p.reconcile() // aligned
        val l = lease()
        val before = session.snapshot.value.runId
        assertNull(rt.handler.precheck(l)) // accepted in this run
        session.stop(); startLogging(); rt.testSession.enableByOwner() // stop + new run before apply
        assertNotEquals(before, session.snapshot.value.runId)
        assertEquals(HandlerResult.Failed("run_changed"), rt.handler.apply(l))
        assertNull(rt.summary().appliedPlanRevisionId)
    }

    // ------------------------------------------------------------ S8-C (#66): approved / applied / recorded

    private fun chipTexts(rt: RemotePlanRuntime) = MeasurementStatusText.chips(rt.summary(), emptyList(), null).map { it.text }

    /** Stop + new run while the bindings of an approved switch are being built: the new run is never touched. */
    @Test fun switchPreparedInOneRunNeverChangesTheNextRun() {
        var second: ProfileRevision? = null
        val (rt, p) = runtime(onApply = { if (second == null) { session.stop(); second = startLogging() } })
        startLogging(); rt.testSession.enableByOwner()
        val run1 = session.snapshot.value.runId!!
        server.queue += lease()
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertNotEquals(run1, session.snapshot.value.runId)
        assertEquals(second!!.profileRevisionId, session.snapshot.value.profileRevisionId, "run 2 keeps its own configuration")
        assertEquals(CommandState.FAILED, out.state, out.reason)
        assertNull(rt.handler.currentAppliedPlan())
        assertTrue(chipTexts(rt).none { "旧設定を維持" in it }, "the run the plan was approved for has ended: ${chipTexts(rt)}")
    }

    /** The readiness check passed, then the run stopped before the result was stored: not a plan in effect. */
    @Test fun stopRightAfterTheReadinessCheckIsNotVerified() {
        val (rt, p) = runtime(readiness = { session.stop(); null })
        startLogging(); rt.testSession.enableByOwner()
        val l = lease()
        server.queue += l
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(CommandState.FAILED, out.state, out.reason)
        assertNull(journal.appliedPlanRevisionId)
        assertFalse(rt.summary().appliedPlanActive)
        assertEquals("計測: 端末設定", chipTexts(rt).first())
    }

    /** Without a readiness check (fieldTest) the run check in verify is the only guard after the switch. */
    @Test fun stopBetweenSwitchAndVerificationIsNotVerifiedWithoutAReadinessCheck() {
        val (rt, p) = runtime(beforeVerify = { session.stop() })
        startLogging(); rt.testSession.enableByOwner()
        server.queue += lease()
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(CommandState.FAILED, out.state, out.reason)
        assertNull(journal.appliedPlanRevisionId)
    }

    /** A local stop in the middle of the switch: the device must not claim that the old settings keep recording. */
    @Test fun stopDuringTheSwitchDoesNotClaimThatTheOldSettingsAreKept() {
        val (rt, p) = runtime(onApply = { session.stop() })
        startLogging(); rt.testSession.enableByOwner()
        server.queue += lease()
        assertEquals(CommandState.FAILED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
        assertTrue(chipTexts(rt).none { "旧設定を維持" in it }, chipTexts(rt).toString())
    }

    /** Refused by the bindings while recording goes on: nothing changed, and the chip may say so. */
    @Test fun refusedSwitchWhileRecordingKeepsTheOldSettings() {
        val (rt, p) = runtime(onApply = { throw IllegalStateException("not readable") })
        val first = startLogging(); rt.testSession.enableByOwner()
        server.queue += lease()
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals("profile_switch_refused", out.reason)
        assertEquals(first.profileRevisionId, session.snapshot.value.profileRevisionId)
        assertTrue(chipTexts(rt).any { "旧設定を維持" in it })
    }

    /** Switched but not verified: the remote configuration is in effect, so it is not "端末設定". */
    @Test fun unverifiedSwitchIsShownAsUnverifiedUntilTheRunEnds() {
        var during: List<String> = emptyList()
        var rtRef2: RemotePlanRuntime? = null
        val (rt, p) = runtime(readiness = { during = chipTexts(rtRef2!!); "ecu_not_ready:ecu_init_failed" })
        rtRef2 = rt
        val first = startLogging(); rt.testSession.enableByOwner()
        val l = lease()
        server.queue += l
        assertEquals(CommandState.FAILED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
        assertNotEquals(first.profileRevisionId, session.snapshot.value.profileRevisionId, "the switch itself happened")
        val label = "計測: 遠隔計画 ${l.planRevisionId.take(8)}（未確認）"
        assertEquals(label, during.first(), "while the new link is being checked")
        assertEquals(label, chipTexts(rt).first(), "after the check failed")
        assertNull(rt.handler.currentAppliedPlan(), "never reported to the Server as applied")
        session.stop(); startLogging()
        assertEquals("計測: 端末設定", chipTexts(rt).first(), "a new run starts on the device settings")
    }

    /** The engine was turned off: the display stayed, the items were back to the preset (X10, 2026-12-28). */
    @Test fun theNextRunGoesOnWithTheItemsOfTheLastVerifiedPlan() {
        var s = AppSettings(activeMeasurementProfileId = "engine", selectedEcuParameters = listOf("ecu.boost"))
        var broken = false
        val (rt, p) = runtime(readiness = { if (broken) "ecu_not_ready:ecu_init_failed" else null }, onVerified = { s = RemoteItems.remember(s, it) })
        val known = { id: String -> StandardParameterCatalog.find(id) != null }
        startLogging(); rt.testSession.enableByOwner()
        val good = lease()
        server.queue += good
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
        val measured = spool.profileRevision(session.snapshot.value.profileRevisionId!!)!!.parameters
        session.stop()

        val kept = RemoteItems.profile(s, known)!!
        assertEquals(listOf("ecu.boost"), s.selectedEcuParameters, "the owner's own items stay")
        val rev = factory.create(kept, fp)
        assertEquals(measured, rev.parameters)
        session.start(rev, bindings(kept, rev)); tick(1_000)
        assertEquals(listOf("計測: 遠隔計画 ${good.planRevisionId.take(8)}"), chipTexts(rt).take(1))
        assertTrue(chipTexts(rt).none { "使用していません" in it }, chipTexts(rt).toString())

        broken = true
        rt.testSession.enableByOwner()
        server.queue += lease()
        assertEquals(CommandState.FAILED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
        assertEquals(kept, RemoteItems.profile(s, known), "a plan that did not work is not kept")

        assertNull(RemoteItems.profile(s, { it != kept.ecuParameters.first() }), "not in this definition")
        assertNull(RemoteItems.profile(s.copy(activeMeasurementProfileId = "engine"), known), "the owner chose another one")
    }

    /** VERIFIED in an earlier run is history, not the configuration in effect. */
    @Test fun planVerifiedInAnEarlierRunIsNotShownAsAppliedNow() {
        val (rt, p) = runtime()
        startLogging(); rt.testSession.enableByOwner()
        server.queue += lease()
        assertEquals(CommandState.VERIFIED, assertIs<PollOutcome.Processed>(p.pollOnce()).state)
        session.stop(); startLogging()
        val chips = chipTexts(rt)
        assertEquals("計測: 端末設定", chips[0])
        assertTrue(chips[1].endsWith("適用済み・現在は使用していません"), chips.toString())
    }

    @Test fun resolvedListIsIgnoredWithLegacyFeatures() {
        val (_, p) = runtime(RemoteConfigFlags(applyMeasurementPlan = true))
        val l = lease()
        journal.insert(l.commandId, l.action, l.planRevisionId, "{}", CommandState.RECEIVED, null, null, rfc3339(clock.now), UuidGenerator::newId)
        server.resolved += io.github.zawa356.romlogger.core.sync.WireResolvedCommand(l.commandId, "failed", null)
        p.reconcile(); p.reconcile()
        assertFalse(journal.get(l.commandId)!!.locallyClosed)
    }

    companion object {
        private const val ONE_ECU = """{"parameter_id":"ecu.engine_speed","unit":"rpm","sensor_kind":"ecu","rate_hz":2.0}"""
        private const val ECU_GNSS = """
            {"parameter_id":"ecu.engine_speed","name":"Engine Speed","unit":"rpm","sensor_kind":"ecu","rate_hz":5.0},
            {"parameter_id":"ecu.boost","unit":"kPa","sensor_kind":"ecu","rate_hz":5.0},
            {"parameter_id":"gnss.latitude","unit":"deg","sensor_kind":"gnss","rate_hz":1.0}"""
    }
}

class MeasurementStatusTextTest {
    private fun p(status: AppliedValueStatus) = AppliedParameter("ecu.x", "X", "u", ChannelKind.ECU, status, null, null)

    @Test fun localProfileWithMissingValues() {
        val chips = MeasurementStatusText.chips(null, listOf(p(AppliedValueStatus.SYNTHETIC), p(AppliedValueStatus.MISSING), p(AppliedValueStatus.STALE)), null)
        assertEquals(listOf("計測: 端末設定", "未取得 1/3項目", "古い値 1項目"), chips.map { it.text })
    }

    @Test fun failedRequestKeepsLocalLabelAndIsHighlighted() {
        val plan = UUID.randomUUID().toString()
        val s = RemotePlanSummary(true, null, false, LastRemoteCommand(UUID.randomUUID().toString(),
            RemoteActions.APPLY_MEASUREMENT_PLAN, plan, CommandState.FAILED, "profile_switch_refused", 0))
        val chips = MeasurementStatusText.chips(s, emptyList(), 30 * 60_000L)
        assertEquals("計測: 端末設定", chips[0].text)
        assertTrue(chips[1].caution && chips[1].text.startsWith("遠隔要求 ${plan.take(8)}: 失敗"))
        assertEquals("遠隔試験中 残り30分", chips[2].text)
        assertEquals("遠隔変更 許可中", MeasurementStatusText.chips(null, emptyList(), null, remotePermissionActive = true).last().text)
        assertTrue(MeasurementStatusText.chips(null, emptyList(), null, remotePermissionActive = true, aiChangesSuspended = true).last()
            .let { it.caution && it.text.startsWith("遠隔変更 停止中") })
    }

    @Test fun verifiedActivePlanShowsOnlyPlanLabel() {
        val plan = UUID.randomUUID().toString()
        val s = RemotePlanSummary(true, plan, true, LastRemoteCommand(UUID.randomUUID().toString(),
            RemoteActions.APPLY_MEASUREMENT_PLAN, plan, CommandState.VERIFIED, null, 0))
        assertEquals(listOf("計測: 遠隔計画 ${plan.take(8)}"), MeasurementStatusText.chips(s, emptyList(), null).map { it.text })
    }
}
