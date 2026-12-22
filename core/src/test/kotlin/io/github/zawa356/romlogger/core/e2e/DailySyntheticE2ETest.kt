package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.AcquisitionSource
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.ObservationSink
import io.github.zawa356.romlogger.core.acquisition.SessionManager
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.definitions.StandardParameterCatalog
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.remote.CommandJournal
import io.github.zawa356.romlogger.core.remote.CommandState
import io.github.zawa356.romlogger.core.remote.DefaultLocalSafetyGate
import io.github.zawa356.romlogger.core.remote.FakeCommandServer
import io.github.zawa356.romlogger.core.remote.LocalRemoteState
import io.github.zawa356.romlogger.core.remote.MeasurementPlanTranslator
import io.github.zawa356.romlogger.core.remote.PollOutcome
import io.github.zawa356.romlogger.core.remote.RemoteActions
import io.github.zawa356.romlogger.core.remote.RemoteCommandProcessor
import io.github.zawa356.romlogger.core.remote.RemoteConfigFlags
import io.github.zawa356.romlogger.core.remote.RemoteContractFeatures
import io.github.zawa356.romlogger.core.remote.RemotePlanRuntime
import io.github.zawa356.romlogger.core.remote.RemoteTestSession
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.FakeAgentServer
import io.github.zawa356.romlogger.core.sync.MemTokenStore
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.sync.WireCommandLease
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.util.rfc3339
import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSourceConfig
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.daily.DailyRunAuthorization
import io.github.zawa356.romlogger.core.vehicle.daily.DailySafetyAcknowledgement
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleAccess
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleLimits
import io.github.zawa356.romlogger.core.vehicle.daily.DailyVehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.daily.InMemorySafetyAckStore
import io.github.zawa356.romlogger.core.vehicle.daily.RunStartTrigger
import io.github.zawa356.romlogger.core.vehicle.daily.SwitchTicket
import io.github.zawa356.romlogger.core.vehicle.openport.FakeOpenPortDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * S6-C synthetic E2E of the daily recording lifecycle, in real time, real components except the
 * adapter/ECU and the Servers: SYNTHETIC OpenPort ([FakeOpenPortDevice]) + SYNTHETIC multi-item
 * SSM ECU ([FakeVehicleTransport], invented memory) -> [DailyVehicleTransportFactory] ->
 * [SsmEcuSource] -> [SessionManager] -> [SqliteSpool] (file DB) -> [SyncEngine] -> wire-v1 fake
 * Server ACK; M3 remote switches through [RemotePlanRuntime] with the daily switch ticket
 * hand-over (mirrors app/src/product DailyVehicleFeature). Latencies are printed as
 * `S6C_LATENCY ...` lines and recorded in docs/progress/S6-C-wiring.md.
 */
class DailySyntheticE2ETest {
    private val dbFile = File.createTempFile("s6c-e2e", ".db").also { it.delete() }
    private val driver = JdbcSqlDriver(dbFile.path)
    private val clock = SystemClock
    private val spool = SqliteSpool(driver, clock)
    private val telemetry = FakeAgentServer()
    private val settings = AppSettings(serverBaseUrl = telemetry.baseUrl.trimEnd('/'),
        deviceId = telemetry.deviceId, vehicleId = telemetry.vehicleId)
    /** Review (a67efd1): delays / fails spool appends that carry an ECU value of the given revision. */
    @Volatile private var ecuAppendFault: Pair<String, (List<io.github.zawa356.romlogger.core.model.StoredRecord>) -> Unit>? = null
    private val faultySpool = object : io.github.zawa356.romlogger.core.spool.Spool by spool {
        override fun append(records: List<io.github.zawa356.romlogger.core.model.StoredRecord>) {
            ecuAppendFault?.let { (rev, fault) ->
                if (records.any { it.channel == ChannelKind.ECU && it.profileRevisionId == rev }) fault(records)
            }
            spool.append(records)
        }
    }
    private val session = SessionManager(faultySpool, clock, UuidGenerator, { settings })
    private val revisions = ProfileRevisionFactory(UuidGenerator, clock)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val access = DailyVehicleAccess(DailySafetyAcknowledgement(InMemorySafetyAckStore()), clock) { UUID.randomUUID().toString() }
    private val journal = CommandJournal(driver, clock)
    private val commands = FakeCommandServer()
    private var userStopped = false
    private val fp = "sha256-synthetic-daily-definition"

    @AfterTest fun cleanup() {
        session.close(); scope.cancel(); telemetry.close(); driver.close(); dbFile.delete()
    }

    // ---- synthetic vehicle (invented addresses / ROM, never from a vehicle or definition) --------

    private val ecuIds = StandardParameters.ECU_ALL.map { it.parameterId }
    private val addresses: Map<String, SsmParameterAddress> = ecuIds.mapIndexed { i, id ->
        id to SsmParameterAddress.contiguous(id, 0x000200 + i, 1) { b -> (b[0].toInt() and 0xFF).toDouble() }
    }.toMap()

    /** Every opened adapter, to check that two links are never open at once. */
    private val devices = java.util.Collections.synchronizedList(mutableListOf<FakeOpenPortDevice>())
    @Volatile private var overlap = false
    /** Configures the ECU of the next opened adapter (review P1-1 failure cases). */
    @Volatile private var nextEcu: ((FakeVehicleTransport) -> Unit)? = null
    /** Post-init rebind of the next link built for a remote switch (null = none, as before). */
    @Volatile private var nextSwitchRebind: ((io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse) -> Map<String, SsmParameterAddress>)? = null

    private fun openAdapter(): FakeOpenPortDevice {
        if (devices.any { !it.closed }) overlap = true
        val ecu = FakeVehicleTransport().also { e -> ecuIds.indices.forEach { e.putMemory(0x000200 + it, 10 + it) } }
        nextEcu?.let { setup -> nextEcu = null; setup(ecu) }
        return FakeOpenPortDevice(null, ecu).also { it.batteryMillivolts = 12_600; devices += it }
    }

    // ---- daily link bookkeeping (as DailyVehicleFeature) -----------------------------------

    private var auth: DailyRunAuthorization? = null
    @Volatile private var current: Link? = null
    private var pendingTicket: SwitchTicket? = null
    private val lock = Any()

    private inner class Link(val ssm: SsmEcuSource) : AcquisitionSource by ssm {
        @Volatile var stopped = false
        val readiness = io.github.zawa356.romlogger.core.vehicle.daily.EcuLinkReadiness()
        override fun start(request: AcquisitionRequest, sink: ObservationSink) {
            synchronized(lock) { current = this }
            // As DailyVehicleFeature: the session records first, then readiness sees the value.
            ssm.start(request) { o -> sink.onObservation(o); readiness.onObservation(o) }
        }
        override fun stop() {
            val healthy = ssm.state.value.status == SourceStatus.RUNNING
            stopped = true
            synchronized(lock) {
                val t = pendingTicket; pendingTicket = null
                if (t != null && healthy && current === this) t.confirmPreviousLinkHealthy()
            }
            ssm.stop()
        }
    }

    private fun ecuBindings(ids: List<String>, hz: Double, remoteSwitch: Boolean): List<SourceBinding> {
        val unknown = ids.filter { it !in addresses }
        if (unknown.isNotEmpty()) throw IllegalStateException("unknown $unknown")
        var ticket: SwitchTicket? = null
        val a = if (!remoteSwitch) {
            assertIs<DailyVehicleAccess.Result.Authorized>(access.authorizeRun(RunStartTrigger.MANUAL, false)).authorization.also { auth = it }
        } else {
            val link = current ?: throw IllegalStateException("no link")
            if (link.stopped || link.ssm.state.value.status != SourceStatus.RUNNING) throw IllegalStateException("not reading")
            val au = auth ?: throw IllegalStateException("no auth")
            ticket = au.grantSwitch() ?: throw IllegalStateException("revoked")
            au
        }
        val factory = DailyVehicleTransportFactory(a, clock, switchTicket = ticket) { openAdapter() }
        val rebind = if (remoteSwitch) nextSwitchRebind.also { nextSwitchRebind = null } else null
        val ssm = SsmEcuSource(factory, ids.associateWith { addresses.getValue(it) }, scope, clock,
            SsmEcuSourceConfig(reconnectDelaysMs = DailyVehicleLimits.RECONNECT_BACKOFF_MS), Provenance.SYNTHETIC,
            rebindAfterInit = rebind)
        if (ticket != null) synchronized(lock) { pendingTicket = ticket }
        return listOf(SourceBinding(Link(ssm), AcquisitionRequest(ids, hz)))
    }

    private fun startRun(ids: List<String> = ecuIds, hz: Double = 5.0) {
        access.acknowledgement.set(true)
        val profile = MeasurementProfile(profileId = "vehicle_all", version = 1, name = "Synthetic all", ecuParameters = ids,
            ecuTargetHz = hz, gnssEnabled = false, gnssHz = 1.0, imuEnabled = false, imuHz = 20.0)
        val rev = revisions.create(profile, fp)
        session.start(rev, ecuBindings(rev.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }, hz, false))
    }

    private fun waitUntil(timeoutMs: Long = 10_000, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(10) }
        throw AssertionError("timeout: $what")
    }

    private fun ecuObs(revId: String? = null) = session.snapshot.value.runId?.let { run ->
        session.flush()
        spool.records(run, 100_000, -1).filter { it.kind == RecordKind.OBSERVATION && it.channel == ChannelKind.ECU &&
            (revId == null || it.profileRevisionId == revId) }
    }.orEmpty()

    private fun engine() = SyncEngine(spool, OkHttpAgentApi({ settings.serverBaseUrl }, { telemetry.token }),
        { settings }, MemTokenStore(telemetry.token), clock, UuidGenerator)

    private fun drain(e: SyncEngine = engine()) {
        repeat(300) {
            when (e.runOnce()) {
                SyncCycleResult.NOTHING_TO_DO, SyncCycleResult.BLOCKED, SyncCycleResult.BACKING_OFF -> return
                SyncCycleResult.PROGRESS -> {}
            }
        }
    }

    // ---- remote --------------------------------------------------------------------------

    private var onApply: () -> Unit = {}

    /**
     * Review P1-1 readiness as AppGraph/DailyVehicleFeature wire it (daily only): wait for the new
     * link's first ECU value; on failure stop the new ECU link (explicit safe state).
     */
    private fun readiness(profile: MeasurementProfile): String? {
        if (profile.ecuParameters.isEmpty()) return null
        val link = current ?: return io.github.zawa356.romlogger.core.vehicle.daily.EcuReadinessReasons.NO_LINK
        val run = session.snapshot.value.runId
        val rev = session.snapshot.value.profileRevisionId
        val r = link.readiness.await(link.ssm.state, io.github.zawa356.romlogger.core.vehicle.daily.EcuReadinessReasons.SWITCH_READY_TIMEOUT_MS,
            { userStopped || session.snapshot.value.loggerState != LoggerState.LOGGING || session.snapshot.value.runId != run || link.stopped },
            persisted = { run != null && rev != null && session.ecuValuePersisted(run, rev) })
        if (r != null) { link.stopped = true; link.ssm.stop() }
        return r
    }

    private fun remote(sensorOnlyAllowed: Boolean = RemoteContractFeatures.M3.multiObservedRevisions,
                       withReadiness: Boolean = false): Pair<RemotePlanRuntime, RemoteCommandProcessor> {
        var rtRef: RemotePlanRuntime? = null
        val ts = RemoteTestSession(true, clock::nowMs, { session.snapshot.value.let { if (it.loggerState == LoggerState.LOGGING) it.runId else null } })
        val rt = RemotePlanRuntime(RemoteConfigFlags.PRODUCTION, ts, journal, session, spool,
            MeasurementPlanTranslator(StandardParameterCatalog), revisions, { fp },
            { p, r -> onApply(); ecuBindings(r.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }, p.ecuTargetHz, true) },
            { settings.deviceId to settings.vehicleId }, { true }, RemoteContractFeatures.M3,
            sensorOnlyPlansAllowed = sensorOnlyAllowed, switchReadiness = if (withReadiness) ::readiness else null)
        rtRef = rt
        val p = RemoteCommandProcessor(commands, journal, { settings }, clock, UuidGenerator,
            mapOf(RemoteActions.APPLY_MEASUREMENT_PLAN to rt.handler),
            DefaultLocalSafetyGate({ false }, { userStopped }),
            { session.snapshot.value.let { LocalRemoteState(it.runId, it.profileRevisionId, rtRef.observedRevisionIds()) } },
            enabled = { rt.remoteTrafficAllowed() }, features = RemoteContractFeatures.M3)
        return rt to p
    }

    private fun ecuParam(id: String, hz: Double) =
        """{"parameter_id":"$id","unit":"${StandardParameters.byId(id)!!.unit}","sensor_kind":"ecu","rate_hz":$hz}"""

    private fun lease(params: List<String>, expiresInMs: Long = 60_000, issuedAgoMs: Long = 1_000): WireCommandLease {
        val planRev = UUID.randomUUID().toString()
        val plan = """{"schema":"romlogger.measurement_plan.v1","plan_revision_id":"$planRev","content_hash":"${"c".repeat(64)}",
            "purpose":"synthetic","capability_snapshot_id":null,"parameters":[${params.joinToString(",")}]}"""
        val now = clock.nowMs()
        return WireCommandLease(UUID.randomUUID().toString(), RemoteActions.APPLY_MEASUREMENT_PLAN, UUID.randomUUID().toString(), planRev,
            UUID.randomUUID().toString(), rfc3339(now - issuedAgoMs), rfc3339(now + expiresInMs), null, rfc3339(now + 30_000),
            Json.parseToJsonElement(plan) as JsonObject)
    }

    /** Approval delivered (lease claimed) -> first ECU record of the new segment in the spool. */
    private fun applyAndMeasure(p: RemoteCommandProcessor, l: WireCommandLease, label: String): Long {
        commands.queue += l
        val t0 = System.nanoTime()
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(CommandState.VERIFIED, out.state, out.reason)
        val rev = session.snapshot.value.profileRevisionId!!
        waitUntil(what = "first record of $label") { ecuObs(rev).any { it.values.isNotEmpty() } }
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("S6C_LATENCY $label approval->first_new_segment_record_ms=$ms")
        return ms
    }

    // ---- tests ---------------------------------------------------------------------------

    @Test fun multiItemSyntheticReadIsRecordedLocallyThenAckedAfterAnOutage() {
        startRun()
        val run = session.snapshot.value.runId!!
        waitUntil(what = "12-item records") { ecuObs().size >= 10 }
        val obs = ecuObs()
        assertTrue(obs.all { it.provenance == Provenance.SYNTHETIC }, "synthetic stays synthetic")
        assertTrue(obs.takeLast(5).all { o -> o.values.map { it.parameterId }.toSet() == ecuIds.toSet() }, "all 12 items per cycle")
        assertEquals(12.0, obs.last().values.single { it.parameterId == ecuIds[2] }.value, "decoded from the synthetic memory, never zero-filled")

        // Network down: everything stays local and unacknowledged.
        telemetry.faults.addAll(List(10) { FakeAgentServer.Fault.DisconnectBeforeCommit })
        engine().let { e -> repeat(3) { e.runOnce() } }
        assertEquals(0, spool.stats().ackedRecords)
        telemetry.faults.clear()

        Thread.sleep(500)
        session.stop()
        access.endRun()
        drain()
        val all = spool.records(run, 100_000, -1)
        for (r in all) assertEquals(SyncState.ACKED, spool.stateOf(r.recordId), "${r.kind} ${r.channel}")
        assertEquals(all.map { it.recordId }.toSet(), telemetry.records.keys)
        val sent = telemetry.records.values.map { it.second }.filter { it["kind"] == JsonPrimitive("observation") }
        assertTrue(sent.isNotEmpty() && sent.all { it["source_kind"] == JsonPrimitive("synthetic") })
        waitUntil(what = "adapter closed") { devices.all { it.closed } }
        assertTrue(!overlap)
    }

    @Test fun remoteSwitchPatternsKeepOneLinkAndTheOldProfileOnFailure() {
        val (rt, p) = remote()
        startRun()
        waitUntil(what = "first link reading") { current?.ssm?.state?.value?.status == SourceStatus.RUNNING && ecuObs().isNotEmpty() }
        assertIs<RemoteTestSession.EnableResult.Enabled>(rt.testSession.enableByOwner())
        val run = session.snapshot.value.runId!!
        val first = session.snapshot.value.profileRevisionId!!

        // 1. Consecutive applies (same run, new segment each, old records kept).
        val four = ecuIds.take(4)
        val lat1 = applyAndMeasure(p, lease(four.map { ecuParam(it, 2.0) }), "switch1_12to4_items")
        val second = session.snapshot.value.profileRevisionId!!
        assertNotEquals(first, second)
        waitUntil(what = "new link reading") { current?.ssm?.state?.value?.status == SourceStatus.RUNNING }
        val lat2 = applyAndMeasure(p, lease(ecuIds.drop(4).take(8).map { ecuParam(it, 5.0) }), "switch2_4to8_items")
        val third = session.snapshot.value.profileRevisionId!!
        assertEquals(run, session.snapshot.value.runId)
        assertTrue(ecuObs(first).isNotEmpty() && ecuObs(second).isNotEmpty(), "earlier segments kept")
        assertTrue(ecuObs(second).filter { it.values.isNotEmpty() }.all { o -> o.values.map { it.parameterId }.toSet() == four.toSet() })
        assertTrue(lat1 <= 10_000 && lat2 <= 10_000, "approval -> new segment within 10 s ($lat1, $lat2 ms)")

        // 2. Unknown parameter: rejected before anything changes.
        waitUntil(what = "link reading") { current?.ssm?.state?.value?.status == SourceStatus.RUNNING }
        val opensBefore = devices.size
        commands.queue += lease(listOf("""{"parameter_id":"ecu.not_a_parameter","sensor_kind":"ecu","rate_hz":2.0}"""))
        val unk = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(CommandState.REJECTED, unk.state, unk.reason)
        assertEquals(third, session.snapshot.value.profileRevisionId)

        // 3. Expired plan: never applied.
        commands.queue += lease(listOf(ecuParam(ecuIds[0], 2.0)), expiresInMs = -1, issuedAgoMs = 60_000)
        val exp = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertTrue(exp.state == CommandState.EXPIRED || exp.state == CommandState.REJECTED, "${exp.state} ${exp.reason}")
        assertEquals(third, session.snapshot.value.profileRevisionId)
        assertEquals(opensBefore, devices.size, "no adapter open for refused plans")

        // 4. Link not reading (ECU silent) -> the switch is refused, the old profile keeps recording.
        val lnk = current!!
        devices.last().let { it.ecu!!.silentWhen = { true } }
        waitUntil(timeoutMs = 20_000, what = "link not reading") { lnk.ssm.state.value.status != SourceStatus.RUNNING }
        commands.queue += lease(listOf(ecuParam(ecuIds[0], 2.0)))
        val bad = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertTrue(bad.state != CommandState.VERIFIED, "${bad.state} ${bad.reason}")
        assertEquals(third, session.snapshot.value.profileRevisionId)
        devices.last().ecu!!.silentWhen = null

        // 5. Local stop wins: a stop during the switch leaves no link and nothing applied.
        onApply = { userStopped = true; session.stop(); access.endRun() }
        commands.queue += lease(listOf(ecuParam(ecuIds[0], 2.0)))
        val st = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertTrue(st.state != CommandState.VERIFIED, "${st.state} ${st.reason}")
        assertEquals(LoggerState.STOPPED, session.snapshot.value.loggerState)
        waitUntil(what = "all links closed") { devices.all { it.closed } }
        assertTrue(!overlap, "never two adapter links at once")

        drain()
        assertTrue(spool.records(run, 100_000, -1).all { spool.stateOf(it.recordId) == SyncState.ACKED }, "every record ACKed once the run ended")
    }

    /**
     * The daily SYNTHETIC_SSM product path as DailyVehicleFeature wires it: bundled synthetic
     * definition -> DefinitionCatalogStore -> product preset (incl. the ECU-specific knock item,
     * bound after the ECU init) -> KLineCapacity check -> SyntheticSsmEcu (K-line time model,
     * allowlist) -> SsmEcuSource(SYNTHETIC) -> SessionManager -> spool -> ACK.
     */
    @Test fun productCatalogPresetOverTheSyntheticSsmEcuIsRecordedAndAcked() {
        val store = io.github.zawa356.romlogger.core.vehicle.product.DefinitionCatalogStore(
            io.github.zawa356.romlogger.core.vehicle.product.InMemoryDefinitionFiles(), clock)
        val imported = store.import("synthetic", io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition.bytes(), synthetic = true)
        val cat = assertIs<io.github.zawa356.romlogger.core.vehicle.product.ImportResult.Imported>(imported).catalog
        assertTrue(cat.summary.synthetic)
        val preset = io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles.byId(
            io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles.VEHICLE_ENGINE_STATE)!!
        val factory = ProfileRevisionFactory(UuidGenerator, clock, cat.vocabulary())
        val rev = factory.create(preset, cat.summary.fingerprint)
        val ids = rev.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }
        val pre = cat.bind(ids, null)
        assertTrue(StandardParameters.KNOCK_CORRECTION.parameterId !in pre.addresses, "ECU-specific: bound only after init")
        assertEquals(null, io.github.zawa356.romlogger.core.vehicle.product.KLineCapacity.refusal(pre, ids, preset.ecuTargetHz))
        val inner = io.github.zawa356.romlogger.core.vehicle.product.SyntheticSsmEcu.transportFactory(clock,
            io.github.zawa356.romlogger.core.vehicle.product.KLineTiming()) { ms -> if (ms > 0) Thread.sleep(ms) }
        val src = SsmEcuSource({ io.github.zawa356.romlogger.core.vehicle.adapter.AllowlistedSsmTransport(inner.open()) },
            pre.addresses, scope, clock, SsmEcuSourceConfig(reconnectDelaysMs = DailyVehicleLimits.RECONNECT_BACKOFF_MS),
            Provenance.SYNTHETIC, rebindAfterInit = { init -> cat.bind(ids, init).addresses })
        val t0 = System.nanoTime()
        session.start(rev, listOf(SourceBinding(src, AcquisitionRequest(ids, preset.ecuTargetHz))))
        val run = session.snapshot.value.runId!!
        waitUntil(what = "first product record") { ecuObs().any { it.values.isNotEmpty() } }
        println("S6C_LATENCY product_start_to_first_record_ms=${(System.nanoTime() - t0) / 1_000_000} items=${ids.size} hz=${preset.ecuTargetHz}")
        Thread.sleep(3_000)
        val obs = ecuObs().filter { it.values.isNotEmpty() }
        val periodMs = (obs.last().capturedAtMs - obs.first().capturedAtMs).toDouble() / (obs.size - 1).coerceAtLeast(1)
        println("S6C_LATENCY product_effective_hz=${"%.2f".format(1000.0 / periodMs)} cycles=${obs.size}")
        assertTrue(obs.size >= 3)
        assertTrue(obs.all { it.provenance == Provenance.SYNTHETIC })
        val last = obs.last().values.associate { it.parameterId to it.value }
        assertEquals(ids.toSet(), last.keys, "every preset item incl. the ECU-specific one (bound after init)")
        assertEquals(1.0, last[StandardParameters.IAM.parameterId], "synthetic IAM 1.0")
        session.stop()
        drain()
        assertTrue(spool.records(run, 100_000, -1).all { spool.stateOf(it.recordId) == SyncState.ACKED })
    }

    // ---- review P1-1 / P1-4: verified only after the new link delivered an ECU value ---------

    private val readCmd = io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol.CMD_READ_ADDRESSES
    private val R = io.github.zawa356.romlogger.core.vehicle.daily.EcuReadinessReasons

    private fun readyRemoteRun(sensorOnlyAllowed: Boolean = false): Pair<RemotePlanRuntime, RemoteCommandProcessor> {
        val (rt, p) = remote(sensorOnlyAllowed = sensorOnlyAllowed, withReadiness = true)
        startRun()
        waitUntil(what = "old link reading") { current?.ssm?.state?.value?.status == SourceStatus.RUNNING && ecuObs().isNotEmpty() }
        assertIs<RemoteTestSession.EnableResult.Enabled>(rt.testSession.enableByOwner())
        return rt to p
    }

    /** Old link healthy -> the new link fails: failed (never verified), plan not persisted, new ECU stopped. */
    private fun assertSwitchFailsSafely(rt: RemotePlanRuntime, p: RemoteCommandProcessor, allowed: Set<String>, label: String) {
        val firstRev = session.snapshot.value.profileRevisionId!!
        val oldLink = current!!
        val l = lease(ecuIds.take(4).map { ecuParam(it, 2.0) })
        commands.queue += l
        val t0 = System.nanoTime()
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        val ms = (System.nanoTime() - t0) / 1_000_000
        println("S6REVIEW_READINESS $label state=${out.state} reason=${out.reason} ms=$ms")
        assertEquals(CommandState.FAILED, out.state, out.reason)
        assertTrue(allowed.any { out.reason == "verification_failed:$it" }, "$label: ${out.reason}")
        assertTrue(ms <= 10_000, "$label: answered within the 10 s target ($ms ms)")
        assertEquals(null, rt.handler.currentAppliedPlan(), "$label: applied plan not persisted")
        assertNotEquals(l.planRevisionId, journal.appliedPlanRevisionId)
        val newLink = current!!
        assertTrue(newLink !== oldLink && newLink.stopped, "$label: the new ECU link is stopped (explicit safe state)")
        waitUntil(what = "$label: every adapter closed") { devices.all { it.closed } }
        assertTrue(!overlap, "never two adapter links at once")
        assertEquals(LoggerState.LOGGING, session.snapshot.value.loggerState, "$label: the run keeps recording (other channels)")
        assertTrue(ecuObs(firstRev).isNotEmpty(), "$label: earlier records kept")
        val run = session.snapshot.value.runId!!
        session.stop(); access.endRun()
        drain()
        assertTrue(spool.records(run, 100_000, -1).all { spool.stateOf(it.recordId) == SyncState.ACKED }, "$label: unacked data kept, then ACKed")
    }

    @Test fun switchIsVerifiedOnlyAfterTheNewLinkDeliveredAnEcuValue() {
        val (rt, p) = readyRemoteRun()
        val l = lease(ecuIds.take(4).map { ecuParam(it, 2.0) })
        commands.queue += l
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(CommandState.VERIFIED, out.state, out.reason)
        val rev = session.snapshot.value.profileRevisionId!!
        assertTrue(current!!.readiness.valueSeen)
        assertTrue(persistedEcuValues(rev).isNotEmpty(), "a new-revision ECU value is in the spool when verified is reported (no flush)")
        assertEquals(l.planRevisionId, rt.handler.currentAppliedPlan())
        session.stop(); access.endRun()
    }

    /** Spool contents as they are now: no [SessionManager.flush] (review a67efd1). */
    private fun persistedEcuValues(revId: String) = spool.records(session.snapshot.value.runId!!, 100_000, -1).filter {
        it.kind == RecordKind.OBSERVATION && it.channel == ChannelKind.ECU && it.profileRevisionId == revId && it.values.any { v -> v.value != null }
    }

    /** Review (a67efd1): a slow spool write delays VERIFIED until the new-revision value is stored. */
    @Test fun verifiedWaitsForTheWriterToStoreTheFirstNewValue() {
        val (rt, p) = readyRemoteRun()
        val oldRev = session.snapshot.value.profileRevisionId!!
        // The first spool append carrying an ECU record of the new revision is delayed by 1.5 s.
        val slow = object : (List<io.github.zawa356.romlogger.core.model.StoredRecord>) -> Unit {
            @Volatile var delayed = 0
            override fun invoke(r: List<io.github.zawa356.romlogger.core.model.StoredRecord>) { if (delayed++ == 0) Thread.sleep(1_500) }
        }
        val watcher = Thread {
            while (session.snapshot.value.profileRevisionId == oldRev) Thread.sleep(1)
            ecuAppendFault = session.snapshot.value.profileRevisionId!! to slow
        }.apply { isDaemon = true; start() }
        val l = lease(ecuIds.take(4).map { ecuParam(it, 2.0) })
        commands.queue += l
        val t0 = System.nanoTime()
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        val ms = (System.nanoTime() - t0) / 1_000_000
        watcher.join(1_000)
        println("S6REVIEW_PERSIST slow_writer state=${out.state} reason=${out.reason} ms=$ms delayed=${slow.delayed}")
        assertEquals(CommandState.VERIFIED, out.state, out.reason)
        assertTrue(slow.delayed >= 1, "the first new-revision write was delayed")
        assertTrue(ms >= 1_000, "verified only after the delayed write ($ms ms)")
        assertTrue(ms <= 10_000, "within the 10 s target ($ms ms)")
        assertTrue(persistedEcuValues(session.snapshot.value.profileRevisionId!!).isNotEmpty(), "stored when verified (no flush)")
        assertEquals(l.planRevisionId, rt.handler.currentAppliedPlan())
        ecuAppendFault = null
        session.stop(); access.endRun()
    }

    /** Review (a67efd1): the first new-revision value is read but its spool write fails -> never VERIFIED. */
    @Test fun failedSpoolWriteOfTheFirstNewValueIsNeverVerified() {
        val (rt, p) = readyRemoteRun()
        val oldRev = session.snapshot.value.profileRevisionId!!
        val watcher = Thread {
            while (session.snapshot.value.profileRevisionId == oldRev) Thread.sleep(1)
            ecuAppendFault = session.snapshot.value.profileRevisionId!! to { _ ->
                throw io.github.zawa356.romlogger.core.spool.SpoolWriteException("synthetic append failure", null)
            }
        }.apply { isDaemon = true; start() }
        val l = lease(ecuIds.take(4).map { ecuParam(it, 2.0) })
        commands.queue += l
        val t0 = System.nanoTime()
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        val ms = (System.nanoTime() - t0) / 1_000_000
        watcher.join(1_000)
        println("S6REVIEW_PERSIST append_failure state=${out.state} reason=${out.reason} ms=$ms")
        assertEquals(CommandState.FAILED, out.state, out.reason)
        assertTrue(ms <= 10_000, "answered within the 10 s target ($ms ms)")
        assertEquals(null, rt.handler.currentAppliedPlan(), "plan never persisted as applied")
        assertNotEquals(l.planRevisionId, journal.appliedPlanRevisionId)
        ecuAppendFault = null
    }

    @Test fun newLinkInitFailureIsReportedFailed() {
        val (rt, p) = readyRemoteRun()
        nextEcu = { it.silentWhen = { true } }
        assertSwitchFailsSafely(rt, p, setOf(R.INIT_FAILED), "init_failure")
    }

    @Test fun capacityExceededAfterTheInitIsReportedFailed() {
        val (rt, p) = readyRemoteRun()
        nextSwitchRebind = { throw io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException("K-Line capacity exceeded (synthetic)") }
        assertSwitchFailsSafely(rt, p, setOf(R.PLAN_REFUSED), "capacity_after_init")
    }

    @Test fun newLinkWithoutAnyResponseIsReportedFailed() {
        val (rt, p) = readyRemoteRun()
        nextEcu = { e -> e.silentWhen = { f -> f.size > 4 && (f[4].toInt() and 0xFF) == readCmd } }
        assertSwitchFailsSafely(rt, p, setOf(R.NO_RESPONSE, R.NO_VALUE), "no_response")
    }

    /** Review (ae73b7f): the same plan re-sent after a failed link is not verified from the revision ID alone. */
    @Test fun samePlanResentAfterAFailedLinkIsNotVerified() {
        val (rt, p) = readyRemoteRun()
        nextEcu = { it.silentWhen = { true } }
        val l = lease(ecuIds.take(4).map { ecuParam(it, 2.0) })
        commands.queue += l
        val first = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(CommandState.FAILED, first.state, first.reason)
        val again = l.copy(commandId = UUID.randomUUID().toString(), taskId = UUID.randomUUID().toString())
        commands.queue += again
        val second = p.pollOnce()
        if (second is PollOutcome.Processed) {
            assertNotEquals(CommandState.VERIFIED, second.state, "re-sent plan with a stopped ECU link: ${second.reason}")
        }
        assertEquals(null, rt.handler.currentAppliedPlan(), "plan never persisted as applied")
        session.stop(); access.endRun()
    }

    @Test fun localStopDuringTheReadinessWaitWins() {
        val (rt, p) = readyRemoteRun()
        nextEcu = { e -> e.silentWhen = { f -> f.size > 4 && (f[4].toInt() and 0xFF) == readCmd } }
        val stopper = Thread {
            Thread.sleep(400)
            userStopped = true; session.stop(); access.endRun()
        }
        commands.queue += lease(ecuIds.take(4).map { ecuParam(it, 2.0) })
        val t0 = System.nanoTime()
        stopper.start()
        val out = assertIs<PollOutcome.Processed>(p.pollOnce())
        val ms = (System.nanoTime() - t0) / 1_000_000
        stopper.join()
        assertEquals(CommandState.FAILED, out.state, out.reason)
        assertTrue(out.reason == "verification_failed:${R.STOPPED}" || out.reason == "verification_failed:profile_not_active", out.reason)
        assertTrue(ms < 4_000, "the stop aborts the wait ($ms ms)")
        assertEquals(null, rt.handler.currentAppliedPlan())
        assertEquals(LoggerState.STOPPED, session.snapshot.value.loggerState)
        waitUntil(what = "all links closed") { devices.all { it.closed } }
    }

    @Test fun sensorOnlyPlanIsRefusedOnDailyAndAnEcuPlanStillWorksAfterwards() {
        val (rt, p) = readyRemoteRun(sensorOnlyAllowed = false)
        val before = session.snapshot.value.profileRevisionId!!
        val opens = devices.size
        commands.queue += lease(listOf("""{"parameter_id":"gnss.latitude","unit":"deg","sensor_kind":"gnss","rate_hz":1.0}"""))
        val so = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(CommandState.REJECTED, so.state, so.reason)
        assertEquals("plan_rejected:sensor_only_plan_unsupported", so.reason)
        assertEquals(before, session.snapshot.value.profileRevisionId, "refused before applying")
        assertEquals(opens, devices.size)
        assertEquals(SourceStatus.RUNNING, current!!.ssm.state.value.status, "the ECU link keeps reading")
        val l = lease(ecuIds.take(4).map { ecuParam(it, 2.0) })
        commands.queue += l
        val ok = assertIs<PollOutcome.Processed>(p.pollOnce())
        assertEquals(CommandState.VERIFIED, ok.state, ok.reason)
        assertEquals(l.planRevisionId, rt.handler.currentAppliedPlan())
        session.stop(); access.endRun()
    }
}
