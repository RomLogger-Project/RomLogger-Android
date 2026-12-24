package io.github.zawa356.romlogger.core.vehicle.openport

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.SessionManager
import io.github.zawa356.romlogger.core.acquisition.SourceBinding
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.config.profile.ProfileRevisionFactory
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.LiveEcuGate
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSourceConfig
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.TestParams
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * S4-A1 end to end: SYNTHETIC OpenPort + SSM ECU -> gated OpenPortEcuTransportFactory ->
 * SsmEcuSource -> SessionManager -> SqliteSpool. Values arrive in the spool labelled
 * synthetic; ECU silence becomes `values_missing` events, never zero values.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveEcuSessionE2ETest {
    @Test fun syntheticOpenPortReachesTheSpoolAndSilenceIsMissingNotZero() = runTest {
        val clock = ManualClock(1_800_000_000_000L)
        val devices = mutableListOf<FakeOpenPortDevice>()
        val factory = OpenPortEcuTransportFactory(LiveEcuGate.openForSyntheticTest(), clock) {
            FakeOpenPortDevice(clock, FakeVehicleTransport().also { TestParams.fill(it) }).also { devices += it }
        }
        val catalog = mapOf(TestParams.rpm.parameterId to TestParams.rpm, TestParams.coolant.parameterId to TestParams.coolant)
        val ecu = SsmEcuSource(factory, catalog, backgroundScope, clock,
            SsmEcuSourceConfig(maxConsecutiveFailedCycles = 3, reconnectDelayMs = 500), Provenance.SYNTHETIC)

        val driver = JdbcSqlDriver()
        val spool = SqliteSpool(driver, clock)
        val settings = AppSettings(serverBaseUrl = "http://127.0.0.1:9", deviceId = "dev-synthetic", vehicleId = "veh-synthetic")
        val session = SessionManager(spool, clock, UuidGenerator, { settings })
        val rev = ProfileRevisionFactory(UuidGenerator, clock).create(BuiltInProfiles.byId(BuiltInProfiles.STANDARD)!!, "synthetic-def")
        val ecuIds = rev.parameters.filter { it.channel == ChannelKind.ECU }.map { it.parameterId }
        try {
            session.start(rev, listOf(SourceBinding(ecu, AcquisitionRequest(ecuIds, 10.0))))
            runCurrent(); advanceTimeBy(1_000); runCurrent()
            devices.single().ecu!!.silentWhen = { true }
            advanceTimeBy(1_000); runCurrent()
            session.stop()
            runCurrent()
            session.flush()

            val runId = session.snapshot.value.runId!!
            val records = spool.records(runId, limit = 100_000)
            val ecuObs = records.filter { it.kind == RecordKind.OBSERVATION && it.channel == ChannelKind.ECU }
            assertTrue(ecuObs.size >= 5, "ECU observations persisted: ${ecuObs.size}")
            assertTrue(ecuObs.all { it.provenance == Provenance.SYNTHETIC }, "fake transport is never labelled measured")
            val withValues = ecuObs.filter { it.values.isNotEmpty() }
            assertTrue(withValues.isNotEmpty())
            val first = withValues.first().values.associate { it.parameterId to it.value }
            assertEquals(mapOf("ecu.engine_speed" to 2000.0, "ecu.coolant_temp" to 82.0), first)
            assertTrue(ecuObs.none { r -> r.values.any { it.value == 0.0 } }, "no zero fill")
            val missingEvents = records.filter { it.eventType == "values_missing" }.mapNotNull { it.dataJson }
            assertTrue(missingEvents.any { SsmMissingReasons.NO_RESPONSE in it }, "silence recorded as missing")
            assertTrue(missingEvents.any { SsmMissingReasons.NOT_DEFINED in it }, "parameters without SSM address are missing")
            assertTrue(devices.all { it.closed }, "every session closed after stop/reconnect")
        } finally {
            session.close()
            driver.close()
        }
    }
}
