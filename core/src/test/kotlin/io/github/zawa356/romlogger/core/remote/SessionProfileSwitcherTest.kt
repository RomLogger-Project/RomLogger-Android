package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.ManualTicker
import io.github.zawa356.romlogger.core.acquisition.MockEcuSource
import io.github.zawa356.romlogger.core.acquisition.SessionManager
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.definitions.StandardParameterCatalog
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.SyncState
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** S4-A3: a translated plan switches a running (synthetic) session to a new segment without losing samples. */
class SessionProfileSwitcherTest {
    private val dbFile = File.createTempFile("switcher", ".db").also { it.delete() }
    private val driver = JdbcSqlDriver(dbFile.path)
    private val clock = MutableClock(1_800_000_000_000L)
    private val spool = SqliteSpool(driver, clock)
    private val ticker = ManualTicker(clock.now)
    private val settings = AppSettings(deviceId = UUID.randomUUID().toString(), vehicleId = UUID.randomUUID().toString())
    private val session = SessionManager(spool, clock, UuidGenerator, { settings })
    private val factory = ProfileRevisionFactory(UuidGenerator, clock)
    private val fp = "romlogger-standard-parameters-v1"

    @AfterTest fun close() { session.close(); driver.close(); dbFile.delete() }

    private fun bindings(p: MeasurementProfile, rev: ProfileRevision) = listOf(
        SourceBinding(MockEcuSource(ticker), AcquisitionRequest(rev.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }, p.ecuTargetHz)))

    private fun tick(ms: Long) { clock.advance(ms); ticker.advanceTo(clock.now); session.flush() }

    private val plan = MeasurementPlan("romlogger.measurement_plan.v1", UUID.randomUUID().toString(), "a".repeat(64), "synthetic",
        null, listOf(MeasurementPlanParameter("ecu.engine_speed", "Engine Speed", "rpm", "ecu", 5.0),
            MeasurementPlanParameter("ecu.boost", "Manifold Relative Pressure", "kPa", "ecu", 5.0)))

    @Test fun switchStartsNewSegmentKeepingEarlierSamples() {
        val switcher = SessionProfileSwitcher(session, spool, ::bindings)
        val applier = RemoteConfigApplier(factory, { fp }, switcher)
        val profile = assertIs<MeasurementPlanTranslator.Result.Ok>(MeasurementPlanTranslator(StandardParameterCatalog).translate(plan)).profile
        // not logging: refused, nothing created
        assertIs<RemoteApplyResult.Failed>(applier.applyMeasurement(profile))

        val std = BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!
        val first = factory.create(std, fp)
        session.start(first, bindings(std, first))
        tick(2_000)
        val run = session.snapshot.value.runId!!
        val before = spool.records(run, 10_000, -1).filter { it.kind == RecordKind.OBSERVATION }
        assertTrue(before.isNotEmpty())

        val r = assertIs<RemoteApplyResult.MeasurementSwitched>(applier.applyMeasurement(profile))
        tick(2_000)
        assertEquals(run, session.snapshot.value.runId, "same run")
        assertEquals(r.profileRevisionId, switcher.activeRevision()!!.profileRevisionId)
        val all = spool.records(run, 10_000, -1)
        val obs = all.filter { it.kind == RecordKind.OBSERVATION }
        val after = obs.filter { it.profileRevisionId == r.profileRevisionId }
        assertTrue(after.isNotEmpty() && after.all { o -> o.values.map { it.parameterId }.toSet() == setOf("ecu.engine_speed", "ecu.boost") })
        assertTrue(before.all { b -> obs.any { it.recordId == b.recordId && it.profileRevisionId == first.profileRevisionId } }, "old samples kept")
        assertTrue(all.all { spool.stateOf(it.recordId) == SyncState.PENDING }, "nothing dropped or acked locally")
        assertNotEquals(before.first().segmentId, after.first().segmentId)
        assertEquals(all.map { it.sequence }.sorted(), all.map { it.sequence }.sorted().distinct(), "sequence unique across segments")
        // identical plan again: unchanged, no new segment
        assertIs<RemoteApplyResult.MeasurementUnchanged>(applier.applyMeasurement(profile))
        session.stop()
        assertFalse(switcher.switchTo(profile, factory.create(std, fp)))
    }
}
