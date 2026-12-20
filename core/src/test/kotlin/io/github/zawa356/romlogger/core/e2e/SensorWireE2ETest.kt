package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.AcquisitionSource
import io.github.zawa356.romlogger.core.acquisition.ObservationSink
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
import io.github.zawa356.romlogger.core.model.SegmentInfo
import io.github.zawa356.romlogger.core.model.StandardParameters as SP
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.FakeAgentServer
import io.github.zawa356.romlogger.core.sync.MemTokenStore
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * S2-B: GNSS/IMU observations through SessionManager -> SqliteSpool (file DB) -> SyncEngine
 * -> FakeAgentServer emulating Server acbdbf6 §4.5. All values are synthetic (points near
 * 0°N 0°E, open sea); "MEASURED" sources here are hand-driven fakes that only exercise the
 * device_sensor classification. No real device, location or vehicle.
 */
class SensorWireE2ETest {
    private val dbFile = File.createTempFile("s2b-e2e", ".db").also { it.delete() }
    private val server = FakeAgentServer()
    private val clock = MutableClock()
    private val closeables = ArrayList<AutoCloseable>()

    @AfterTest fun cleanup() {
        closeables.asReversed().forEach { runCatching { it.close() } }
        server.close(); dbFile.delete()
    }

    private var settings = AppSettings(
        serverBaseUrl = server.baseUrl.trimEnd('/'), deviceId = server.deviceId, vehicleId = server.vehicleId,
    )

    private fun spool(): SqliteSpool {
        val d = JdbcSqlDriver(dbFile.path); closeables += d
        return SqliteSpool(d, clock)
    }

    private fun engine(spool: SqliteSpool) = SyncEngine(
        spool, OkHttpAgentApi({ settings.serverBaseUrl }, { server.token }),
        { settings }, MemTokenStore(server.token), clock, UuidGenerator)

    private fun drain(engine: SyncEngine) {
        repeat(300) {
            when (engine.runOnce()) {
                SyncCycleResult.NOTHING_TO_DO, SyncCycleResult.BLOCKED -> return
                SyncCycleResult.BACKING_OFF -> clock.advance(10 * 60_000)
                SyncCycleResult.PROGRESS -> {}
            }
        }
    }

    private class FakeSource(override val channel: ChannelKind, override val provenance: Provenance) : AcquisitionSource {
        val st = MutableStateFlow(SourceState(SourceStatus.IDLE))
        override val state: StateFlow<SourceState> = st
        @Volatile var sink: ObservationSink? = null
        override fun start(request: AcquisitionRequest, sink: ObservationSink) { this.sink = sink; st.value = SourceState(SourceStatus.RUNNING) }
        override fun stop() { sink = null; st.value = SourceState(SourceStatus.IDLE) }
        fun emit(at: Long, vararg v: Pair<String, Double>, missing: List<MissingValue> = emptyList()) {
            sink?.onObservation(RawObservation(channel, provenance, at, v.map { ParamValue(it.first, it.second) }, missing))
        }
    }

    private fun rev(params: List<ParameterDef>) = ProfileRevision(UUID.randomUUID().toString(), "driving", 3, "synthetic-fp", params, clock.now)

    private fun obsOnServer(): List<JsonObject> =
        server.records.values.map { it.second }.filter { it["kind"]?.jsonPrimitive?.content == "observation" }

    @Test fun measuredSensorsAreSentAsDeviceSensorWithMissingValuesOmitted() {
        val sp = spool()
        val session = SessionManager(sp, clock, UuidGenerator, { settings }).also { closeables += it }
        val ecu = FakeSource(ChannelKind.ECU, Provenance.SYNTHETIC)
        val gnss = FakeSource(ChannelKind.GNSS, Provenance.MEASURED)
        val imu = FakeSource(ChannelKind.IMU, Provenance.MEASURED)
        session.start(rev(SP.ECU_ALL + SP.GNSS_ALL + SP.IMU_ALL), listOf(
            SourceBinding(ecu, AcquisitionRequest(SP.ECU_ALL.map { it.parameterId }, 5.0)),
            SourceBinding(gnss, AcquisitionRequest(SP.GNSS_ALL.map { it.parameterId }, 1.0)),
            SourceBinding(imu, AcquisitionRequest(SP.IMU_ALL.map { it.parameterId }, 20.0)),
        ))
        val t = clock.now
        ecu.emit(t, SP.ENGINE_SPEED.parameterId to 2500.0)
        // Fix without altitude/speed/bearing: those are omitted, never 0.
        gnss.emit(t + 3, SP.GNSS_LAT.parameterId to 0.0012, SP.GNSS_LON.parameterId to -0.0034,
            SP.GNSS_ACCURACY.parameterId to 4.0,
            missing = listOf(MissingValue(SP.GNSS_ALT.parameterId, "not_provided_by_fix")))
        imu.emit(t + 1, SP.ACC_X.parameterId to 0.1, SP.ACC_Z.parameterId to 9.81) // no gyro on this device
        imu.emit(t + 51, SP.ACC_X.parameterId to 0.2, SP.ACC_Z.parameterId to 9.80)
        session.flush()
        session.stop()
        drain(engine(sp))

        val local = sp.records(session.snapshot.value.runId!!, limit = 10_000)
        local.forEach { assertEquals(SyncState.ACKED, sp.stateOf(it.recordId), "${it.kind} ${it.channel}") }

        val obs = obsOnServer()
        val bySource = obs.groupBy { it["source_kind"]!!.jsonPrimitive.content }
        assertEquals(setOf("synthetic", "device_sensor"), bySource.keys)
        val gnssWire = bySource.getValue("device_sensor").filter { o ->
            (o["values"] as JsonArray).any { (it as JsonObject)["parameter_id"] == JsonPrimitive("gnss.latitude") }
        }.single()
        val ids = (gnssWire["values"] as JsonArray).map { ((it as JsonObject)["parameter_id"] as JsonPrimitive).content }
        assertEquals(listOf("gnss.latitude", "gnss.longitude", "gnss.horizontal_accuracy"), ids)
        // ECU data never carries device_sensor; GNSS/IMU never carry ecu.
        val sensorProfiles = server.profiles.filterValues { "sensor_kind" in it }.keys
        obs.forEach { o ->
            val isSensor = (o["profile_revision_id"] as JsonPrimitive).content in sensorProfiles
            assertEquals(isSensor, o["source_kind"] == JsonPrimitive("device_sensor"))
        }
        // Run-wide sequence shared by all sensors, unique.
        val seqs = obs.map { (it["sequence"] as JsonPrimitive).content.toLong() }
        assertEquals(seqs.size, seqs.toSet().size)
        // values_missing for GNSS is reported as an event (not as a zero value).
        assertTrue(local.any { it.kind == RecordKind.EVENT && it.eventType == "values_missing" && it.dataJson!!.contains("gnss.altitude") })
    }

    @Test fun preS2LocalOnlyRecordsAreNeverReclassifiedOrSent() {
        val sp = spool()
        // A Sprint 1 run: one mixed revision, GNSS/IMU stored LOCAL_ONLY under the old local IDs.
        val legacyParams = listOf(SP.ENGINE_SPEED,
            ParameterDef("gnss.lat", "Latitude", "deg", ChannelKind.GNSS),
            ParameterDef("imu.acc_x", "Acceleration X", "m/s2", ChannelKind.IMU))
        val legacy = rev(legacyParams)
        val runId = UUID.randomUUID().toString(); val seg = UUID.randomUUID().toString()
        sp.saveRun(RunInfo(runId, clock.now, clock.now + 10, settings.deviceId, settings.vehicleId))
        sp.saveProfileRevision(legacy)
        sp.saveSegment(SegmentInfo(seg, runId, legacy.profileRevisionId, clock.now))
        fun rec(seq: Long, ch: ChannelKind, v: ParamValue, e: SyncEligibility) = StoredRecord(UUID.randomUUID().toString(), runId, seg,
            seq, RecordKind.OBSERVATION, ch, Provenance.MEASURED, clock.now + seq, legacy.profileRevisionId, listOf(v), eligibility = e)
        val ecuRec = rec(0, ChannelKind.ECU, ParamValue(SP.ENGINE_SPEED.parameterId, 900.0), SyncEligibility.SENDABLE)
        val gnssRec = rec(1, ChannelKind.GNSS, ParamValue("gnss.lat", 0.001), SyncEligibility.LOCAL_ONLY)
        val imuRec = rec(2, ChannelKind.IMU, ParamValue("imu.acc_x", 0.3), SyncEligibility.LOCAL_ONLY)
        sp.append(listOf(ecuRec, gnssRec, imuRec))

        drain(engine(sp))

        assertEquals(SyncState.ACKED, sp.stateOf(ecuRec.recordId))
        assertEquals(SyncState.LOCAL_ONLY, sp.stateOf(gnssRec.recordId))
        assertEquals(SyncState.LOCAL_ONLY, sp.stateOf(imuRec.recordId))
        assertEquals(setOf(ecuRec.recordId), server.records.keys)
        // The legacy revision registers only its ECU parameter, without sensor_kind (S1 byte-compatible).
        val p = server.profiles.getValue(legacy.profileRevisionId)
        assertTrue("sensor_kind" !in p)
        assertEquals(listOf("ecu.engine_speed"), (p["parameters"] as JsonArray).map { ((it as JsonObject)["parameter_id"] as JsonPrimitive).content })
    }

    @Test fun preSensorServerKeepsGnssImuPendingWhileEcuFlows() {
        server.sensorsSupported = false // behaves like Server b9f97cd
        val sp = spool()
        val session = SessionManager(sp, clock, UuidGenerator, { settings }).also { closeables += it }
        val ecu = FakeSource(ChannelKind.ECU, Provenance.SYNTHETIC)
        val gnss = FakeSource(ChannelKind.GNSS, Provenance.SYNTHETIC)
        session.start(rev(listOf(SP.ENGINE_SPEED) + SP.GNSS_ALL), listOf(
            SourceBinding(ecu, AcquisitionRequest(listOf(SP.ENGINE_SPEED.parameterId), 5.0)),
            SourceBinding(gnss, AcquisitionRequest(SP.GNSS_ALL.map { it.parameterId }, 1.0)),
        ))
        ecu.emit(clock.now, SP.ENGINE_SPEED.parameterId to 1500.0)
        gnss.emit(clock.now, SP.GNSS_LAT.parameterId to 0.0, SP.GNSS_LON.parameterId to 0.0)
        session.flush(); session.stop()
        val e = engine(sp)
        drain(e)

        val records = server.records.keys
        val local = sp.records(session.snapshot.value.runId!!, limit = 10_000)
        assertTrue(local.any { it.channel == ChannelKind.GNSS })
        for (r in local) {
            val st = sp.stateOf(r.recordId)
            if (r.channel == ChannelKind.GNSS) {
                assertEquals(SyncState.PENDING, st, "kept for a later Server, never dropped")
                assertTrue(r.recordId !in records)
            } else {
                assertEquals(SyncState.ACKED, st)
            }
        }
        assertEquals(SyncPhase.ERROR, e.status.value.phase, "refusal is visible, not silent")
    }

    @Test fun sensorDataIsNeverSentToAnotherVehicleAssignment() {
        val sp = spool()
        val session = SessionManager(sp, clock, UuidGenerator, { settings }).also { closeables += it }
        val gnss = FakeSource(ChannelKind.GNSS, Provenance.MEASURED)
        session.start(rev(SP.GNSS_ALL), listOf(SourceBinding(gnss, AcquisitionRequest(SP.GNSS_ALL.map { it.parameterId }, 1.0))))
        gnss.emit(clock.now, SP.GNSS_LAT.parameterId to 0.001, SP.GNSS_LON.parameterId to 0.001)
        session.flush(); session.stop()
        // Settings now point at another vehicle (same server, same token): the run stays with its own assignment.
        settings = settings.copy(vehicleId = UUID.randomUUID().toString())
        drain(engine(sp))
        assertTrue(server.batchRequests().isEmpty(), "no batch for a run assigned to another vehicle")
        assertTrue(server.profiles.isEmpty())
        assertTrue(sp.stats().pendingRecords > 0)
    }
}
