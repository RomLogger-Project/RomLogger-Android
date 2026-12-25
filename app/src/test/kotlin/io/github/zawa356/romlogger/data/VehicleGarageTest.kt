package io.github.zawa356.romlogger.data

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.StorageWriteException
import io.github.zawa356.romlogger.core.config.display.PressureUnit
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.RunInfo
import io.github.zawa356.romlogger.core.model.SegmentInfo
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import io.github.zawa356.romlogger.core.spool.SqliteSpool
import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.ScopedCredentials
import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncEngine
import io.github.zawa356.romlogger.core.sync.WireBatchRequest
import io.github.zawa356.romlogger.core.sync.WireBatchResponse
import io.github.zawa356.romlogger.core.sync.WireCapabilitySnapshotRequest
import io.github.zawa356.romlogger.core.sync.WireClaimRequest
import io.github.zawa356.romlogger.core.sync.WireProfileRevisionRequest
import io.github.zawa356.romlogger.core.sync.WireProfileRevisionResponse
import io.github.zawa356.romlogger.core.sync.WireReconcileRequest
import io.github.zawa356.romlogger.core.sync.WireReportRequest
import io.github.zawa356.romlogger.core.sync.WireStatusRequest
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.util.UuidGenerator
import io.github.zawa356.romlogger.sync.OtherVehiclesSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** AndroidKeyStore does not exist here; keeps the plain text out of the file, nothing more. */
private object ReversingCipher : SecretCipher {
    override fun encrypt(plaintext: ByteArray) = SealedSecret(ByteArray(12), plaintext.reversedArray())
    override fun decrypt(sealed: SealedSecret) = sealed.ciphertext.reversedArray()
}

/** Invented registrations only. */
@RunWith(RobolectricTestRunner::class)
class VehicleGarageTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val url = "https://logger.example.test"
    private var now = 1_800_000_000_000L

    private fun garage() = VehicleGarage(app, "monitor", ReversingCipher)
    private fun id(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    private fun VehicleGarage.enroll(n: Int) =
        ScopedCredentials(settings, tokens).applyEnrollment(url, id(n), id(100 + n), "合成車両$n", "synthetic-token-$n")

    @Test fun anUpdateTakesTheExistingRegistrationOver() {
        // Written by the version before, which knew one vehicle.
        val s = SharedPrefsSettingsRepository(app); val t = KeystoreTokenStore(app, ReversingCipher)
        ScopedCredentials(s, t).applyEnrollment(url, id(1), id(101), "合成車両1", "synthetic-token-1")
        s.update { it.copy(activeMeasurementProfileId = "engine") }
        val g = garage()
        assertEquals(Garage(listOf(GarageVehicle("1", null)), "1"), g.garage.value)
        assertEquals("engine", g.settings.settings.value.activeMeasurementProfileId)
        val scope = ScopedCredentials(g.settings, g.tokens).current()!!
        assertEquals(listOf(id(1), id(101), "synthetic-token-1"), listOf(scope.deviceId, scope.vehicleId, scope.token))
        assertEquals("definitions", g.directory("definitions").name)
    }

    @Test fun eachVehicleKeepsItsOwnRegistrationAndItemsAcrossARestart() {
        val g = garage()
        g.enroll(1)
        g.settings.update { it.copy(selectedEcuParameters = listOf("ecu.a"), pressureUnit = PressureUnit.BAR, ackedRetentionDays = 3) }
        val second = g.add("  二台目 ")
        assertEquals("not used until activated", "1", g.garage.value.active)
        g.activate(second)
        g.settings.settings.value.let {
            assertEquals(url, it.serverBaseUrl) // only a suggestion for the registration
            assertNull(it.deviceId); assertNull(it.vehicleDisplayName)
            assertEquals(emptyList<String>(), it.selectedEcuParameters)
            assertEquals("of the device, not of the vehicle", PressureUnit.BAR to 3, it.pressureUnit to it.ackedRetentionDays)
        }
        assertNull(g.tokens.getBoundToken()); assertNull(g.scopeOf(second))
        g.enroll(2)
        g.prefs("daily_vehicle").edit().putString("obd_bt_address", "x").commit()

        val r = garage()
        assertEquals(Garage(listOf(GarageVehicle("1", null), GarageVehicle(second, "二台目")), second), r.garage.value)
        assertEquals("synthetic-token-2", r.tokens.getToken())
        assertEquals(id(1) to "synthetic-token-1", r.scopeOf("1")!!.let { it.deviceId to it.token })
        assertFalse(r.prefs("daily_vehicle", "1").contains("obd_bt_address"))
        assertNotEquals(r.directory("definitions"), r.directory("definitions", "1"))
        r.activate("1")
        assertEquals(listOf("ecu.a"), r.settings.settings.value.selectedEcuParameters)
        assertEquals("合成車両1", r.settings.settings.value.vehicleDisplayName)
    }

    @Test fun settingsReadBeforeAChangeAreNotSavedToTheOtherVehicle() {
        val g = garage(); g.enroll(1)
        val creds = ScopedCredentials(g.settings, g.tokens)
        val stale = g.settings.settings.value.copy(activeDisplayPresetId = "engine")
        creds.exclusively { g.activate(g.add("B")) }
        g.enroll(2)
        assertThrows(StorageWriteException::class.java) { creds.saveSettings(stale) }
        assertThrows(StorageWriteException::class.java) { g.settings.update { AppSettings() } }
        assertEquals(id(2) to "synthetic-token-2", creds.current()!!.let { it.deviceId to it.token })
        assertNotEquals("engine", g.settingsOf("1").activeDisplayPresetId)
    }

    @Test fun removingDeletesTheTokenAndNeverTheOneInUse() {
        val g = garage(); g.enroll(1)
        val b = g.add("B"); g.activate(b); g.enroll(2)
        g.remove(b)
        assertEquals(2, g.garage.value.vehicles.size)
        g.activate("1"); g.remove(b)
        assertNull(g.scopeOf(b))
        assertEquals(emptyMap<String, Any>(), app.getSharedPreferences("romlogger_secret_v$b", Context.MODE_PRIVATE).all)
        assertEquals(emptyMap<String, Any>(), app.getSharedPreferences("romlogger_settings_v$b", Context.MODE_PRIVATE).all)
        assertNotEquals("an ID never names another vehicle later", b, g.add("C"))
        assertEquals(listOf("1"), garage().garage.value.vehicles.map { it.id }.take(1))
    }

    // ---- sending --------------------------------------------------------------------------

    private inner class Server : (ConnectionScope) -> AgentApi {
        /** token, device, vehicle, records of every batch */
        val batches = ArrayList<List<Any>>()
        var offline = false
        override fun invoke(sc: ConnectionScope) = object : AgentApi {
            override fun putProfileRevision(req: WireProfileRevisionRequest): ApiResult<WireProfileRevisionResponse> =
                ApiResult.Ok(201, WireProfileRevisionResponse(status = "registered", profileRevisionId = req.profileRevisionId))
            override fun postBatch(req: WireBatchRequest): ApiResult<WireBatchResponse> {
                if (offline) return ApiResult.NetworkError("offline")
                batches += listOf(sc.token, req.deviceId, req.vehicleId, req.records.size)
                return ApiResult.Ok(200, WireBatchResponse(status = "committed", batchId = req.batchId, recordCount = req.records.size,
                    insertedCount = req.records.size, duplicateCount = 0))
            }
            override fun postStatus(req: WireStatusRequest) = error("telemetry only")
            override fun claim(req: WireClaimRequest) = error("telemetry only")
            override fun report(req: WireReportRequest) = error("telemetry only")
            override fun reconcile(req: WireReconcileRequest) = error("telemetry only")
            override fun putCapabilitySnapshot(snapshotId: String, req: WireCapabilitySnapshotRequest) = error("telemetry only")
        }
    }

    private val clock = Clock { now }
    private val spool = SqliteSpool(AndroidSqlDriver(SQLiteDatabase.create(null)), clock)

    private fun record(n: Int, count: Int) {
        val run = UuidGenerator.newId(); val seg = UuidGenerator.newId()
        val rev = ProfileRevision(UuidGenerator.newId(), "standard", 1, "synthetic-fp", listOf(StandardParameters.ENGINE_SPEED), now)
        spool.saveRun(RunInfo(run, now, null, id(n), id(100 + n)))
        spool.saveProfileRevision(rev)
        spool.saveSegment(SegmentInfo(seg, run, rev.profileRevisionId, now))
        spool.append((0L until count).map { i ->
            StoredRecord(UuidGenerator.newId(), run, seg, i, RecordKind.OBSERVATION, ChannelKind.ECU, Provenance.SYNTHETIC, now + i, rev.profileRevisionId,
                listOf(ParamValue(StandardParameters.ENGINE_SPEED.parameterId, 800.0)), eligibility = SyncEligibility.SENDABLE)
        })
    }

    @Test fun unsentRecordsOfTheOtherVehiclesAreSentWithTheirOwnRegistration() {
        val g = garage(); g.enroll(1)
        record(1, 3)
        g.activate(g.add("B")); g.enroll(2)
        record(2, 2)
        g.activate(g.add("C")) // in use, not registered yet
        val server = Server()
        val others = OtherVehiclesSync({ g.garage.value.let { it.active to it.vehicles.map { v -> v.id } } }, clock) { id ->
            SyncEngine(spool, { server(it) }, { g.scopeOf(id) }, clock, UuidGenerator)
        }
        server.offline = true
        assertEquals(SyncCycleResult.BACKING_OFF, others.runOnce())
        server.offline = false; now += 3_600_000
        while (others.runOnce() == SyncCycleResult.PROGRESS) Unit
        assertEquals(setOf(listOf("synthetic-token-1", id(1), id(101), 3), listOf("synthetic-token-2", id(2), id(102), 2)), server.batches.toSet())
        assertEquals(emptyMap<Pair<String, String>, Long>(), spool.pendingByAssignment())

        // The records of the vehicle in use are not this one's business.
        g.activate("1"); record(1, 1)
        assertEquals(SyncCycleResult.NOTHING_TO_DO, others.runOnce())
        assertEquals(2, server.batches.size)
        // Changed again: the new ones are found at once, not after the pause.
        g.activate("2")
        assertEquals(SyncCycleResult.PROGRESS, others.runOnce())
        assertEquals(listOf("synthetic-token-1", id(1), id(101), 1), server.batches.last())
    }

    @Test fun nothingIsSentForARemovedVehicleAndItsRecordsStay() {
        val g = garage(); g.enroll(1); record(1, 2)
        g.activate(g.add("B")); g.remove("1")
        val server = Server()
        val engine = SyncEngine(spool, { server(it) }, { g.scopeOf("1") }, clock, UuidGenerator)
        assertEquals(SyncCycleResult.BLOCKED, engine.runOnce())
        assertEquals(0, server.batches.size)
        assertEquals(2L, spool.stats().pendingRecords)
    }
}
