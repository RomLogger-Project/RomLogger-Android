package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.TokenStore
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.EventTypes
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.RunInfo
import io.github.zawa356.romlogger.core.model.SegmentInfo
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import java.util.UUID
import kotlin.random.Random

class MutableClock(var now: Long = 1_800_000_000_000L) : Clock {
    override fun nowMs(): Long = now
    fun advance(ms: Long) { now += ms }
}

class MemTokenStore(private var token: String?) : TokenStore {
    override fun getToken(): String? = token
    override fun setToken(token: String?) { this.token = token }
}

fun uuid(): String = UUID.randomUUID().toString()

/** Synthetic-only test data. Never real logs, locations or vehicle identifiers. */
class SyncTestFixture(
    val server: FakeAgentServer = FakeAgentServer(),
    val spool: FakeSpool = FakeSpool(),
    val config: SyncConfig = SyncConfig(jitterRatio = 0.0),
) : AutoCloseable {
    val clock = MutableClock()
    val tokens = MemTokenStore(server.token)
    var settings = AppSettings(serverBaseUrl = server.baseUrl, deviceId = server.deviceId, vehicleId = server.vehicleId)
    val api = OkHttpAgentApi({ settings.serverBaseUrl }, { tokens.getToken() })

    val profile = ProfileRevision(
        profileRevisionId = uuid(), profileId = "standard", profileVersion = 1, fingerprint = "fixture-def-1",
        parameters = listOf(StandardParameters.ENGINE_SPEED, StandardParameters.THROTTLE, StandardParameters.GNSS_LAT,
            StandardParameters.ACC_X),
        createdAtMs = clock.now,
    )

    fun engine(cfg: SyncConfig = config): SyncEngine =
        SyncEngine(spool, api, { settings }, tokens, clock, UuidGenerator, cfg, Random(7))

    data class RunHandle(val runId: String, val segmentId: String, var seq: Long = 0, var t: Long)

    fun newRun(deviceId: String? = server.deviceId, vehicleId: String? = server.vehicleId, startAt: Long = clock.now): RunHandle {
        val run = RunHandle(uuid(), uuid(), t = startAt)
        spool.saveRun(RunInfo(run.runId, startAt, null, deviceId, vehicleId))
        spool.saveProfileRevision(profile)
        spool.saveSegment(SegmentInfo(run.segmentId, run.runId, profile.profileRevisionId, startAt))
        return run
    }

    fun ecu(run: RunHandle, provenance: Provenance = Provenance.SYNTHETIC, rpm: Double = 2000.0): StoredRecord =
        StoredRecord(uuid(), run.runId, run.segmentId, run.seq++, RecordKind.OBSERVATION, ChannelKind.ECU, provenance,
            run.t++, profile.profileRevisionId,
            listOf(ParamValue(StandardParameters.ENGINE_SPEED.parameterId, rpm), ParamValue(StandardParameters.THROTTLE.parameterId, 12.5)),
            eligibility = SyncEligibility.SENDABLE)

    /** A pre-S2 GNSS record: mixed profile, LOCAL_ONLY. Must never be sent or reclassified. */
    fun gnss(run: RunHandle): StoredRecord =
        StoredRecord(uuid(), run.runId, run.segmentId, run.seq++, RecordKind.OBSERVATION, ChannelKind.GNSS, Provenance.SYNTHETIC,
            run.t++, profile.profileRevisionId, listOf(ParamValue(StandardParameters.GNSS_LAT.parameterId, 0.5)),
            eligibility = SyncEligibility.LOCAL_ONLY)

    fun event(run: RunHandle, type: String = EventTypes.LOGGING_START, data: String? = """{"reason":"test"}""",
              segment: String? = run.segmentId, kind: RecordKind = RecordKind.EVENT): StoredRecord =
        StoredRecord(uuid(), run.runId, segment, run.seq++, kind, ChannelKind.AGENT, Provenance.SYNTHETIC, run.t++, null,
            eventType = type, dataJson = data, eligibility = SyncEligibility.SENDABLE)

    fun addEcu(run: RunHandle, n: Int): List<StoredRecord> = List(n) { ecu(run) }.also { spool.append(it) }

    /** Runs cycles until nothing is left or [max] cycles, advancing the clock past backoff. */
    fun drain(engine: SyncEngine, max: Int = 200): Int {
        var cycles = 0
        while (cycles < max) {
            cycles++
            val r = engine.runOnce()
            if (r == SyncCycleResult.NOTHING_TO_DO || r == SyncCycleResult.BLOCKED) break
            if (r == SyncCycleResult.BACKING_OFF) clock.advance(10 * 60_000)
        }
        return cycles
    }

    override fun close() = server.close()
}
