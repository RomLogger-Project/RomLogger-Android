package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.config.display.DisplayPresetValidator
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.definitions.StandardParameterCatalog
import io.github.zawa356.romlogger.core.model.ProfileRevision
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
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * S2-D: Server-driven measurement plan / display preset receiving. All plans here are
 * SYNTHETIC fixtures in the DRAFT shape of RomRaiderServer #84 (not a production contract).
 */
class RemoteConfigTest {
    private val dbFile: File = File.createTempFile("remote-config", ".db").also { it.deleteOnExit() }
    private val drivers = mutableListOf<JdbcSqlDriver>()
    private var now = 1_800_000_000_000L
    private val clock = Clock { now }
    private val currentPlan = uuid()
    private val settings = AppSettings(serverBaseUrl = "https://example.invalid", deviceId = uuid(), vehicleId = uuid())
    private var scope: Pair<String?, String?> = settings.deviceId to settings.vehicleId
    private val server = FakeCommandServer(planRevisionId = currentPlan)
    private var paused = false
    private var loggingStopped = false

    @AfterTest fun close() { drivers.forEach { it.close() } }

    private fun uuid() = UUID.randomUUID().toString()

    // ------------------------------------------------------------ fake logger

    /** Fake logging session: records samples per segment and starts a new segment on switch. */
    private class FakeLogger(initial: ProfileRevision) : MeasurementProfileSwitcher {
        var active: ProfileRevision = initial
        var switches = 0
        var refuse = false
        val segments = mutableListOf(uuidStatic() to initial.profileRevisionId)
        val samples = mutableListOf<Pair<String, Int>>() // segmentId to sample no

        fun record(n: Int) { samples += segments.last().first to n }

        override fun activeRevision(): ProfileRevision = active
        override fun switchTo(profile: MeasurementProfile, revision: ProfileRevision): Boolean {
            if (refuse) return false
            switches++
            active = revision
            segments += uuidStatic() to revision.profileRevisionId
            return true
        }

        companion object { fun uuidStatic() = UUID.randomUUID().toString() }
    }

    private class FakeDisplay(var preset: DisplayPreset?) : DisplayPresetSink {
        var applied = 0
        override fun active(): DisplayPreset? = preset
        override fun apply(preset: DisplayPreset): Boolean { applied++; this.preset = preset; return true }
    }

    private val factory = ProfileRevisionFactory(UuidGenerator, clock)
    private val defFp = "romlogger-standard-parameters-v1"
    private val logger = FakeLogger(factory.create(BuiltInProfiles.byId("standard")!!, defFp))
    private val display = FakeDisplay(BuiltInDisplayPresets.byId("standard"))
    private val applier = RemoteConfigApplier(factory, { defFp }, logger, display)

    // ------------------------------------------------------------ fixtures

    private fun planJson(
        planId: String,
        params: String = """
            {"parameter_id":"ecu.engine_speed","name":"Engine Speed","unit":"rpm","sensor_kind":"ecu","rate_hz":8.0},
            {"parameter_id":"ecu.boost","unit":"kPa","sensor_kind":"ecu","rate_hz":8.0},
            {"parameter_id":"gnss.latitude","unit":"deg","sensor_kind":"gnss","rate_hz":1.0}""",
        schema: String = "romlogger.measurement_plan.v1",
        extra: String = "",
    ) = """{"schema":"$schema","plan_revision_id":"$planId","content_hash":"${"a".repeat(64)}",
           "purpose":"synthetic test","capability_snapshot_id":null,"parameters":[$params]$extra}"""

    private class Node(val journal: CommandJournal, val flags: RemoteFlags, val p: RemoteCommandProcessor)

    private val payloads = mutableMapOf<String, String>()

    private fun start(flags: RemoteConfigFlags = RemoteConfigFlags(applyMeasurementPlan = true)): Node {
        val d = JdbcSqlDriver(dbFile.absolutePath).also { drivers += it }
        val journal = CommandJournal(d, clock)
        val rf = RemoteFlags(journal)
        val handler = ApplyMeasurementPlanHandler(
            flags, journal, { payloads[it.commandId] }, MeasurementPlanTranslator(StandardParameterCatalog), applier, logger, { scope })
        val handlers = mapOf(
            RemoteActions.SUSPEND_AI_CHANGES to SuspendAiChangesHandler(rf),
            RemoteActions.APPLY_MEASUREMENT_PLAN to handler,
        )
        val gate = DefaultLocalSafetyGate({ paused }, { loggingStopped }, { rf.aiChangesSuspended })
        val p = RemoteCommandProcessor(server, journal, { settings }, clock, UuidGenerator, handlers, gate,
            { LocalRemoteState(currentRunId = runId, observedProfileRevisionId = logger.active.profileRevisionId) })
        return Node(journal, rf, p)
    }

    private val runId = uuid()

    private fun lease(
        planRev: String = uuid(),
        action: String = RemoteActions.APPLY_MEASUREMENT_PLAN,
        commandId: String = uuid(),
        expires: Long = now + 60_000,
        payload: String? = planJson(planRev),
    ): WireCommandLease {
        val l = WireCommandLease(commandId, action, uuid(), planRev, uuid(), rfc3339(now - 1_000), rfc3339(expires),
            null, rfc3339(now + 30_000))
        if (payload != null) payloads[commandId] = payload
        return l
    }

    private fun poll(n: Node, l: WireCommandLease): PollOutcome {
        server.queue.addLast(l)
        return n.p.pollOnce()
    }

    private fun processed(o: PollOutcome) = assertIs<PollOutcome.Processed>(o)

    // ------------------------------------------------------------ translator

    @Test fun translatorBuildsProfileFromPlan() {
        val plan = DraftMeasurementPlanJson.decode(planJson(uuid()))
        val r = assertIs<MeasurementPlanTranslator.Result.Ok>(MeasurementPlanTranslator(StandardParameterCatalog).translate(plan))
        assertEquals(listOf("ecu.engine_speed", "ecu.boost"), r.profile.ecuParameters)
        assertEquals(8.0, r.profile.ecuTargetHz)
        assertTrue(r.profile.gnssEnabled)
        assertEquals(false, r.profile.imuEnabled)
    }

    private fun rejectCode(json: String): String {
        val plan = DraftMeasurementPlanJson.decode(json)
        return assertIs<MeasurementPlanTranslator.Result.Rejected>(MeasurementPlanTranslator(StandardParameterCatalog).translate(plan)).code
    }

    @Test fun translatorRejectsInvalidPlans() {
        val id = uuid()
        assertEquals("unknown_parameter", rejectCode(planJson(id, """{"parameter_id":"ecu.nope","sensor_kind":"ecu"}""")))
        assertEquals("unit_mismatch", rejectCode(planJson(id, """{"parameter_id":"ecu.boost","unit":"psi","sensor_kind":"ecu"}""")))
        assertEquals("sensor_kind_mismatch", rejectCode(planJson(id, """{"parameter_id":"gnss.latitude","sensor_kind":"ecu"}""")))
        assertEquals("unsupported_sensor_kind", rejectCode(planJson(id, """{"parameter_id":"ecu.boost","sensor_kind":"can"}""")))
        assertEquals("mixed_rates", rejectCode(planJson(id, """
            {"parameter_id":"ecu.boost","sensor_kind":"ecu","rate_hz":5.0},
            {"parameter_id":"ecu.throttle","sensor_kind":"ecu","rate_hz":8.0}""")))
        assertEquals("duplicate_parameter", rejectCode(planJson(id, """
            {"parameter_id":"ecu.boost","sensor_kind":"ecu"},{"parameter_id":"ecu.boost","sensor_kind":"ecu"}""")))
        assertEquals("invalid_rate", rejectCode(planJson(id, """{"parameter_id":"ecu.boost","sensor_kind":"ecu","rate_hz":0}""")))
        assertEquals("profile_invalid:RATE_OUT_OF_RANGE",
            rejectCode(planJson(id, """{"parameter_id":"ecu.boost","sensor_kind":"ecu","rate_hz":500}""")))
        assertEquals("empty_plan", rejectCode(planJson(id, "")))
        assertEquals("unsupported_plan_schema", rejectCode(planJson(id, schema = "other.v9")))
        assertEquals("malformed_plan", rejectCode(planJson("not-a-uuid")))
    }

    @Test fun translatorKeepsKLineParameterLimit() {
        // A catalog with 21 synthetic ECU parameters: the plan exceeds the 20-parameter guard.
        val ids = (1..21).map { "ecu.syn$it" }
        val catalog = object : io.github.zawa356.romlogger.core.definitions.ParameterCatalog {
            override fun find(parameterId: String) = if (parameterId in ids) io.github.zawa356.romlogger.core.model.ParameterDef(
                parameterId, parameterId, "x", io.github.zawa356.romlogger.core.model.ChannelKind.ECU) else null
        }
        val params = ids.joinToString(",") { """{"parameter_id":"$it","sensor_kind":"ecu"}""" }
        val plan = DraftMeasurementPlanJson.decode(planJson(uuid(), params))
        val r = assertIs<MeasurementPlanTranslator.Result.Rejected>(MeasurementPlanTranslator(catalog).translate(plan))
        assertEquals("profile_invalid:TOO_MANY_ECU_PARAMETERS", r.code)
    }

    @Test fun translatorValidatesAgainstUserDefinitionXml() {
        val xml = javaClass.getResource("/definitions/synthetic_logger_definition.xml")!!
        val def = LoggerDefinitionParser().parse(xml.openStream())
        val t = MeasurementPlanTranslator(def.catalog("SSM"))
        val ok = DraftMeasurementPlanJson.decode(planJson(uuid(), """{"parameter_id":"T1","unit":"rpm","sensor_kind":"ecu"}"""))
        assertIs<MeasurementPlanTranslator.Result.Ok>(t.translate(ok))
        // A parameter the loaded definition does not contain is not applicable.
        val missing = DraftMeasurementPlanJson.decode(planJson(uuid(), """{"parameter_id":"ecu.boost","sensor_kind":"ecu"}"""))
        assertEquals("unknown_parameter", assertIs<MeasurementPlanTranslator.Result.Rejected>(t.translate(missing)).code)
    }

    @Test fun draftDecoderRejectsUnknownKeysAndOversize() {
        assertFailsWith<IllegalArgumentException> { DraftMeasurementPlanJson.decode(planJson(uuid(), extra = ""","ecu_write":true""")) }
        assertFailsWith<IllegalArgumentException> { DraftMeasurementPlanJson.decode("x".repeat(70_000)) }
        assertFailsWith<IllegalArgumentException> { DraftMeasurementPlanJson.decode("{not json") }
    }

    // ------------------------------------------------------------ applier

    @Test fun measurementChangeCreatesNewRevisionAndSegmentWithoutLosingSamples() {
        val before = logger.active
        logger.record(1); logger.record(2)
        val profile = BuiltInProfiles.byId("engine")!!
        val r = assertIs<RemoteApplyResult.MeasurementSwitched>(applier.applyMeasurement(profile))
        logger.record(3)
        assertNotEquals(before.profileRevisionId, r.profileRevisionId)
        assertEquals(2, logger.segments.size)
        assertEquals(listOf(1, 2, 3), logger.samples.map { it.second })
        assertEquals(setOf(logger.segments[0].first, logger.segments[1].first), logger.samples.map { it.first }.toSet())
    }

    @Test fun identicalMeasurementKeepsRevision() {
        val r = assertIs<RemoteApplyResult.MeasurementUnchanged>(applier.applyMeasurement(BuiltInProfiles.byId("standard")!!))
        assertEquals(logger.active.profileRevisionId, r.profileRevisionId)
        assertEquals(0, logger.switches)
    }

    @Test fun displayOnlyChangeKeepsMeasurementProfile() {
        val before = logger.active
        val r = applier.applyDisplayPreset(BuiltInDisplayPresets.byId("engine")!!)
        assertIs<RemoteApplyResult.DisplayApplied>(r)
        assertEquals("engine", display.preset!!.presetId)
        assertEquals(before, logger.active)
        assertEquals(0, logger.switches)
        assertEquals(1, logger.segments.size)
    }

    @Test fun displayDuplicateOrOlderVersionRejected() {
        val std = BuiltInDisplayPresets.byId("standard")!!
        assertEquals(RemoteApplyResult.Rejected("display_preset_already_active"), applier.applyDisplayPreset(std))
        val changedSameVersion = std.copy(name = "Standard X")
        assertEquals(RemoteApplyResult.Rejected("display_preset_version_not_newer"), applier.applyDisplayPreset(changedSameVersion))
        assertIs<RemoteApplyResult.DisplayApplied>(applier.applyDisplayPreset(std.copy(name = "Standard X", version = 2)))
    }

    @Test fun displayReceiverFlagsAndLocalGate() {
        val json = DisplayPresetValidator.encode(BuiltInDisplayPresets.byId("driving")!!)
        val off = RemoteDisplayPresetReceiver(RemoteConfigFlags.PRODUCTION, applier, { false }, { false })
        assertEquals(RemoteApplyResult.Rejected("display_preset_remote_disabled"), off.receive(json))
        assertEquals(0, display.applied)

        var p = true
        var s = false
        val on = RemoteDisplayPresetReceiver(RemoteConfigFlags(applyDisplayPreset = true), applier, { p }, { s })
        assertEquals("local_safety_gate:remote_changes_paused_by_user", (on.receive(json) as RemoteApplyResult.Rejected).code)
        p = false; s = true
        assertEquals("local_safety_gate:ai_changes_suspended", (on.receive(json) as RemoteApplyResult.Rejected).code)
        s = false
        assertEquals("display_preset_invalid", (on.receive("""{"schemaVersion":1}""") as RemoteApplyResult.Rejected).code)
        assertIs<RemoteApplyResult.DisplayApplied>(on.receive(json))
        assertEquals(0, logger.switches)
    }

    // ------------------------------------------------------------ through the command processor

    @Test fun productionFlagsRejectPlanAsUnsupported() {
        val n = start(RemoteConfigFlags.PRODUCTION)
        val l = lease()
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.REJECTED, "unsupported_action"), poll(n, l))
        assertEquals(0, logger.switches)
    }

    @Test fun enabledPlanIsAppliedAndVerified() {
        val n = start()
        val before = logger.active.profileRevisionId
        val l = lease()
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.VERIFIED, null), poll(n, l))
        assertEquals(listOf("received", "applying", "applied_unverified", "verified"), server.statesFor(l.commandId))
        assertNotEquals(before, logger.active.profileRevisionId)
        assertEquals(1, logger.switches)
        // the verified report names the newly active revision
        assertEquals(logger.active.profileRevisionId, server.reports.last().observedProfileRevisionId)
    }

    @Test fun redeliveredCommandAndRepeatedPlanAreNotAppliedTwice() {
        server.redeliverAlways = true
        val l = lease()
        assertEquals(CommandState.VERIFIED, processed(poll(start(), l)).state)
        // restart; same command_id redelivered
        val n2 = start()
        assertEquals(PollOutcome.Duplicate(l.commandId, CommandState.VERIFIED), n2.p.pollOnce())
        server.redeliverAlways = false
        server.queue.clear()
        // a different command for the same plan revision
        val again = lease(planRev = l.planRevisionId)
        assertEquals(PollOutcome.Processed(again.commandId, CommandState.REJECTED, "plan_already_applied"), poll(n2, again))
        assertEquals(1, logger.switches)
    }

    @Test fun expiredPlanIsNotApplied() {
        val n = start()
        val l = lease(expires = now - 1)
        assertEquals(CommandState.EXPIRED, processed(poll(n, l)).state)
        assertEquals(0, logger.switches)
    }

    @Test fun suspendAiChangesBlocksPlans() {
        val n = start()
        val s = lease(action = RemoteActions.SUSPEND_AI_CHANGES, planRev = currentPlan, payload = null)
        assertEquals(CommandState.VERIFIED, processed(poll(n, s)).state)
        val l = lease()
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.REJECTED, "local_safety_gate:ai_changes_suspended"), poll(n, l))
        assertEquals(0, logger.switches)
    }

    @Test fun userStopAndPauseBlockPlans() {
        val n = start()
        loggingStopped = true
        val a = lease()
        assertEquals("local_safety_gate:logging_stopped_by_user", processed(poll(n, a)).reason)
        loggingStopped = false; paused = true
        val b = lease()
        assertEquals("local_safety_gate:remote_changes_paused_by_user", processed(poll(n, b)).reason)
        assertEquals(0, logger.switches)
    }

    @Test fun malformedOrMismatchedPayloadsRejected() {
        val n = start()
        val cases = listOf(
            lease(payload = null) to "plan_payload_missing",
            lease(payload = "{broken") to "plan_malformed",
            lease(payload = planJson(uuid())) to "plan_revision_mismatch",
            lease(planRev = currentPlan) to "plan_already_current",
        )
        for ((l, reason) in cases) {
            assertEquals(PollOutcome.Processed(l.commandId, CommandState.REJECTED, reason), poll(n, l), reason)
        }
        val unknown = lease().let { l ->
            payloads[l.commandId] = planJson(l.planRevisionId, """{"parameter_id":"ecu.reset_ecu","sensor_kind":"ecu"}"""); l
        }
        assertEquals("plan_rejected:unknown_parameter", processed(poll(n, unknown)).reason)
        assertEquals(0, logger.switches)
    }

    @Test fun assignmentChangeBetweenAcceptAndApplyFails() {
        // The scope lambda reports another vehicle once the command has been accepted.
        var calls = 0
        val d = JdbcSqlDriver(dbFile.absolutePath).also { drivers += it }
        val journal = CommandJournal(d, clock)
        val handler = ApplyMeasurementPlanHandler(RemoteConfigFlags(applyMeasurementPlan = true), journal,
            { payloads[it.commandId] }, MeasurementPlanTranslator(StandardParameterCatalog), applier, logger,
            { calls++; if (calls == 1) scope else (scope.first to uuid()) })
        val p = RemoteCommandProcessor(server, journal, { settings }, clock, UuidGenerator,
            mapOf(RemoteActions.APPLY_MEASUREMENT_PLAN to handler),
            DefaultLocalSafetyGate({ false }, { false }), { LocalRemoteState(runId, logger.active.profileRevisionId) })
        val l = lease()
        server.queue.addLast(l)
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.FAILED, "scope_changed"), p.pollOnce())
        assertEquals(0, logger.switches)
    }

    @Test fun refusedSwitchFailsAndKeepsPreviousRevision() {
        val n = start()
        logger.refuse = true
        val before = logger.active
        val l = lease()
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.FAILED, "profile_switch_refused"), poll(n, l))
        assertEquals(before, logger.active)
    }

    @Test fun planRejectedWithoutAdoptedCurrentPlan() {
        server.planRevisionId = null
        val n = start()
        val l = lease()
        assertEquals(PollOutcome.Processed(l.commandId, CommandState.REJECTED, "no_current_plan"), poll(n, l))
        assertEquals(0, logger.switches)
    }

    @Test fun acceptedEntryFromEarlierLeaseIsNeverApplied() {
        val d = JdbcSqlDriver(dbFile.absolutePath).also { drivers += it }
        val journal = CommandJournal(d, clock)
        journal.currentPlanRevisionId = currentPlan
        val h = ApplyMeasurementPlanHandler(RemoteConfigFlags(applyMeasurementPlan = true), journal,
            { payloads[it.commandId] }, MeasurementPlanTranslator(StandardParameterCatalog), applier, logger, { scope })
        val first = lease()
        assertEquals(null, h.precheck(first))
        // first's pre-apply recheck failed (apply never called); the next lease arrives
        val second = lease(payload = null)
        assertEquals("plan_payload_missing", h.precheck(second))
        assertEquals(HandlerResult.Failed("not_accepted"), h.apply(first))
        assertEquals(0, logger.switches)
    }
}
