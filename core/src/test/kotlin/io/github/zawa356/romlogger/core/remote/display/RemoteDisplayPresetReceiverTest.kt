package io.github.zawa356.romlogger.core.remote.display

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.config.display.BuiltInDisplayPresets
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.core.config.display.DisplayPresetValidator
import io.github.zawa356.romlogger.core.config.display.PresetValidation
import io.github.zawa356.romlogger.core.config.display.RemotePresetPolicy
import io.github.zawa356.romlogger.core.remote.PollOutcome
import io.github.zawa356.romlogger.core.sync.AgentApi
import io.github.zawa356.romlogger.core.sync.ApiResult
import io.github.zawa356.romlogger.core.sync.WireBatchRequest
import io.github.zawa356.romlogger.core.sync.WireCapabilitySnapshotRequest
import io.github.zawa356.romlogger.core.sync.WireClaimRequest
import io.github.zawa356.romlogger.core.sync.WireDisplayClaimRequest
import io.github.zawa356.romlogger.core.sync.WireDisplayClaimResponse
import io.github.zawa356.romlogger.core.sync.WireDisplayOffer
import io.github.zawa356.romlogger.core.sync.WireDisplayReportRequest
import io.github.zawa356.romlogger.core.sync.WireErrorDetail
import io.github.zawa356.romlogger.core.sync.WireErrorResponse
import io.github.zawa356.romlogger.core.sync.WireJson
import io.github.zawa356.romlogger.core.sync.WireProfileRevisionRequest
import io.github.zawa356.romlogger.core.sync.WireReconcileRequest
import io.github.zawa356.romlogger.core.sync.WireReportRequest
import io.github.zawa356.romlogger.core.sync.WireStatusRequest
import io.github.zawa356.romlogger.core.sync.WireStatusResult
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

/** S12-D: display delivery v1 with the Server's own synthetic examples (src/test/resources/display_v1). */
class RemoteDisplayPresetReceiverTest {
    private fun json(name: String) =
        Json.parseToJsonElement(javaClass.getResource("/display_v1/$name.json")!!.readText())
    private fun offer(name: String): WireDisplayOffer =
        WireJson.response.decodeFromJsonElement(WireDisplayClaimResponse.serializer(), json(name)).display!!

    private val device = "00000000-0000-4000-8000-00000000d001"
    private val vehicle = "00000000-0000-4000-8000-00000000c001"
    private var scope: Pair<String?, String?> = device to vehicle
    private val dbFile = File.createTempFile("display", ".db").also { it.deleteOnExit() }
    private val drivers = mutableListOf<JdbcSqlDriver>()
    private var now = java.time.Instant.parse("2026-12-22T00:01:00Z").toEpochMilli()

    private var permitted = true
    private var stop: String? = null
    private var plan: String? = null
    private var selected = "standard"
    private var saveWorks = true
    private var dieAfterSave = false
    private var dieBeforeSave = false
    private var speed: Double? = 0.0
    private var state = LoggerState.LOGGING
    private val api = FakeApi()
    private var r = receiver()

    private class Death : Error()

    @AfterTest fun close() = drivers.forEach { it.close() }

    private fun receiver() = RemoteDisplayPresetReceiver(api, JdbcSqlDriver(dbFile.path).also { drivers += it }, { now }, UuidGenerator,
        DisplayReceiverHost({ scope }, { permitted }, { stop }, { plan },
            { speedSnapshot(now, ecuKmh = speed, state = state) }, { selected },
            {
                if (dieBeforeSave) throw Death()
                if (saveWorks) selected = it
                if (dieAfterSave) throw Death()
                saveWorks
            }))

    private inner class FakeApi : AgentApi {
        var offer: WireDisplayOffer? = null
        /** false: a Server that has not seen the result yet keeps offering a settled request. */
        var closesOnResult = true
        var claims = 0
        var claimError: ApiResult<Nothing>? = null
        var reportError: (WireDisplayReportRequest) -> ApiResult<Nothing>? = { null }
        val attempts = mutableListOf<WireDisplayReportRequest>()
        val reports = mutableListOf<WireDisplayReportRequest>()
        override fun claimDisplay(req: WireDisplayClaimRequest): ApiResult<WireDisplayClaimResponse> {
            claims++
            return claimError ?: ApiResult.Ok(200, WireDisplayClaimResponse(if (offer == null) "none" else "offered", offer))
        }
        override fun reportDisplay(req: WireDisplayReportRequest): ApiResult<WireStatusResult> {
            attempts += req
            reportError(req)?.let { return it }
            reports += req
            if (closesOnResult && req.state != "held" && offer?.displayRequestId == req.displayRequestId) offer = null
            return ApiResult.Ok(200, WireStatusResult("recorded"))
        }
        // The display path must never use the measurement calls.
        override fun putCapabilitySnapshot(snapshotId: String, req: WireCapabilitySnapshotRequest) = error("not allowed")
        override fun putProfileRevision(req: WireProfileRevisionRequest) = error("not allowed")
        override fun postBatch(req: WireBatchRequest) = error("not allowed")
        override fun postStatus(req: WireStatusRequest) = error("not allowed")
        override fun claim(req: WireClaimRequest) = error("not allowed")
        override fun report(req: WireReportRequest) = error("not allowed")
        override fun reconcile(req: WireReconcileRequest) = error("not allowed")
    }

    private fun seconds(n: Int) = repeat(n) { now += 1000; r.tick() }
    private fun parked() { speed = 0.0; seconds(5) }
    private fun states() = api.reports.map { it.state to it.resultReason }
    private fun http(status: Int, code: String) = ApiResult.HttpError(status, WireErrorResponse(null, WireErrorDetail(code, "", false)), null)
    private fun custom(version: Int, name: String = "合成 $version", base: WireDisplayOffer = offer("offer_custom")) = base.copy(
        displayRequestId = UUID.randomUUID().toString(), contentHash = "h$version$name",
        preset = JsonObject(base.preset + mapOf("version" to kotlinx.serialization.json.JsonPrimitive(version),
            "name" to kotlinx.serialization.json.JsonPrimitive(name))))

    // ---------------------------------------------------------------- contract

    @Test fun builtInDefinitionsEqualTheServerCopy() {
        val server = (json("builtin_presets") as JsonArray).map { (DisplayPresetValidator.decode(it.toString()) as PresetValidation.Accepted).preset }
        assertEquals(BuiltInDisplayPresets.all, server)
    }

    @Test fun invalidPresetsOfTheContractAreRejectedAndKeepTheOldDisplay() {
        parked()
        for (c in json("invalid_presets").jsonArray.map { it.jsonObject }) {
            // d9ba450: this example has warnLow only (no warnHigh), so it is valid here; see warnLimits.
            if (c["case"]!!.jsonPrimitive.content == "warn_low_not_below_warn_high") continue
            api.reports.clear()
            api.offer = offer("offer_custom").copy(displayRequestId = UUID.randomUUID().toString(), preset = c["preset"]!!.jsonObject)
            r.pollOnce()
            assertEquals(listOf<Pair<String, String?>>("rejected" to c["device_reason"]!!.jsonPrimitive.content), states(), c["case"].toString())
            assertEquals("standard" to 1, api.reports[0].displayedPresetId to api.reports[0].displayedPresetVersion)
            assertEquals("standard", selected)
        }
    }

    @Test fun invalidOffersOfTheContract() {
        parked()
        for (c in json("invalid_offers").jsonArray.map { it.jsonObject }) {
            api.reports.clear()
            val merged = JsonObject(json("offer_custom").jsonObject["display"]!!.jsonObject + c["change"]!!.jsonObject +
                ("display_request_id" to kotlinx.serialization.json.JsonPrimitive(UUID.randomUUID().toString())))
            api.offer = WireJson.response.decodeFromJsonElement(WireDisplayOffer.serializer(), merged)
            r.pollOnce()
            val e = c["expected"]!!.jsonObject
            assertEquals(listOf<Pair<String, String?>>(e["state"]!!.jsonPrimitive.content to e["result_reason"]!!.jsonPrimitive.content), states())
            // Reported for this device, whatever target the offer named.
            assertEquals(device to vehicle, api.reports[0].deviceId to api.reports[0].vehicleId)
            assertEquals("standard", selected)
        }
    }

    @Test fun reportsHaveExactlyTheContractKeys() {
        parked()
        api.offer = offer("offer_custom")
        r.pollOnce()
        val sent = WireJson.keepNulls.encodeToJsonElement(WireDisplayReportRequest.serializer(), api.reports.single()).jsonObject
        val example = json("report_applied").jsonObject
        assertEquals(example.keys, sent.keys)
        for (k in listOf("display_request_id", "state", "displayed_preset_id", "device_id", "vehicle_id")) {
            assertEquals(example[k]!!.jsonPrimitive.contentOrNull, sent[k]!!.jsonPrimitive.contentOrNull, k)
        }
        assertEquals(1, sent["displayed_preset_version"]!!.jsonPrimitive.intOrNull)
        assertEquals(json("claim_request").jsonObject, WireJson.keepNulls.encodeToJsonElement(WireDisplayClaimRequest.serializer(),
            WireDisplayClaimRequest(deviceId = device, vehicleId = vehicle)).jsonObject)
    }

    // ---------------------------------------------------------------- when it is shown

    @Test fun parkedShowsAtOnceAndMovingWaits() {
        parked()
        api.offer = offer("offer_built_in")
        r.pollOnce()
        assertEquals("engine", selected)
        assertEquals(listOf<Pair<String, String?>>("applied" to null), states())

        speed = 50.0; seconds(1)
        api.offer = custom(1)
        r.pollOnce(); seconds(30); r.pollOnce()
        assertEquals("engine", r.displayed().presetId)
        assertEquals("vehicle_moving", r.status.value.heldReason)
        parked(); r.pollOnce()
        assertEquals("custom", r.displayed().presetId)
        assertEquals(listOf("applied", "held", "applied"), api.reports.map { it.state })
        assertNull(r.status.value.heldReason)
    }

    @Test fun unknownMotionIsHeldUntilTheOwnerChooses() {
        speed = null
        api.offer = offer("offer_custom")
        r.pollOnce(); seconds(60)
        assertEquals("standard", selected)
        assertEquals("過給圧の確認", r.status.value.heldName)
        assertTrue(r.applyHeldByUser())
        assertEquals("custom", r.displayed().presetId)
        r.pollOnce()
        assertEquals(listOf<Pair<String, String?>>("held" to "stop_state_unknown", "applied" to null), states())
    }

    @Test fun theOwnerCannotForceItWhileMoving() {
        speed = 30.0; seconds(1)
        api.offer = offer("offer_custom")
        r.pollOnce()
        assertFalse(r.applyHeldByUser())
        assertEquals("standard", selected)
        r.dismissHeldByUser(); parked(); r.pollOnce()
        assertEquals("standard", selected)
        assertEquals("rejected" to "rejected_by_user", states().last())
    }

    @Test fun aStoppedTickerIsNotAStandstill() {
        parked(); now += 10_000
        api.offer = offer("offer_custom")
        r.pollOnce()
        assertEquals(listOf<Pair<String, String?>>("held" to "stop_state_unknown"), states())
    }

    @Test fun stopAndGoDoesNotFloodReports() {
        api.offer = offer("offer_custom")
        repeat(20) { speed = if (it % 2 == 0) 20.0 else null; seconds(2); r.pollOnce() }
        assertTrue(api.reports.size <= 2, states().toString())
        assertTrue(api.reports.all { it.state == "held" })
    }

    // ---------------------------------------------------------------- re-checks while held

    private fun held(o: WireDisplayOffer = offer("offer_custom")) {
        speed = 40.0; seconds(1); api.offer = o; r.pollOnce()
        assertEquals("held", api.reports.last().state)
    }

    @Test fun expiryWhileHeldOfflineIsNeverShown() {
        held()
        api.claimError = ApiResult.NetworkError("offline"); api.reportError = { ApiResult.NetworkError("offline") }
        now = java.time.Instant.parse("2026-12-22T00:59:58Z").toEpochMilli()
        seconds(3); speed = 0.0; seconds(5)
        assertEquals("standard", selected)
        assertIs<PollOutcome.ReportsPending>(r.pollOnce())
        api.reportError = { null }; api.claimError = null; api.offer = null
        r.pollOnce()
        assertEquals("expired" to "expired_while_held", states().last())
        assertEquals(api.attempts.last().reportId, api.attempts[api.attempts.size - 2].reportId)
    }

    @Test fun offlineButStillValidIsShownWhenParked() {
        held()
        api.claimError = ApiResult.NetworkError("offline"); r.pollOnce()
        parked()
        assertEquals("custom", r.displayed().presetId)
    }

    @Test fun permissionOffOrLocalStopRejectsTheHeldRequestAndStillReportsIt() {
        held(); permitted = false; parked()
        val claims = api.claims
        assertEquals(PollOutcome.NotConfigured("display_claim_off"), r.pollOnce())
        assertEquals(claims, api.claims)
        assertEquals("rejected" to "remote_changes_not_permitted", states().last())
        permitted = true
        held(custom(5)); stop = "ai_changes_suspended"; parked(); r.pollOnce()
        assertEquals("rejected" to "local_safety_gate:ai_changes_suspended", states().last())
        assertEquals("standard", selected)
    }

    @Test fun withdrawnOrReplacedRequestIsDropped() {
        held(); api.offer = null; r.pollOnce(); parked()
        assertEquals("standard", selected)
        assertNull(r.status.value.heldName)
        assertEquals(1, api.reports.size) // nothing to report about it
        // The same request offered again (e.g. delivery was paused) starts over.
        api.offer = offer("offer_custom"); r.pollOnce()
        assertEquals("custom", r.displayed().presetId)

        val second = custom(2)
        held(second); val third = custom(3); api.offer = third; r.pollOnce(); parked()
        assertEquals("remote.${third.displayRequestId}", selected)
    }

    @Test fun heldButClosedOnTheServerIsDropped() {
        api.reportError = { if (it.state == "held") http(409, "DISPLAY_NOT_OPEN") else null }
        speed = 40.0; seconds(1); api.offer = offer("offer_custom"); r.pollOnce()
        assertNull(r.status.value.heldName)
        parked()
        assertEquals("standard", selected)
    }

    @Test fun changedContentUnderTheSameIdIsRefused() {
        held()
        api.offer = offer("offer_custom").copy(contentHash = "other"); r.pollOnce(); parked()
        assertEquals("rejected" to "display_preset_invalid", states().last())
        assertEquals("standard", selected)
    }

    // ---------------------------------------------------------------- linked to a measurement change

    @Test fun linkedDisplayFollowsOnlyTheAppliedPlan() {
        parked()
        plan = "00000000-0000-4000-8000-00000000a001"
        api.offer = offer("offer_after_measurement"); r.pollOnce()
        assertEquals("計測変更後の表示", r.displayed().name)

        // The plan is no longer in effect when the vehicle stops.
        held(custom(3, base = offer("offer_after_measurement"))); plan = null; parked(); r.pollOnce()
        assertEquals("rejected" to "linked_plan_not_applied", states().last())
        assertEquals("計測変更後の表示", r.displayed().name)
    }

    // ---------------------------------------------------------------- versions, duplicates

    @Test fun olderCustomVersionIsRefusedAndTheSameOneMayReturn() {
        parked()
        val two = custom(2); api.offer = two; r.pollOnce()
        api.offer = custom(1); r.pollOnce()
        assertEquals("rejected" to "display_preset_version_not_newer", states().last())
        api.offer = custom(2, "別の内容"); r.pollOnce()
        assertEquals("rejected" to "display_preset_version_not_newer", states().last())
        api.offer = custom(2); r.pollOnce()
        assertEquals("applied" to "already_active", states().last())
        selected = "driving"
        val again = custom(2); api.offer = again; r.pollOnce()
        assertEquals("applied" to null, states().last())
        assertEquals("remote.${again.displayRequestId}", selected)
    }

    @Test fun alreadyShownIsReportedAppliedEvenWhileMoving() {
        speed = 60.0; seconds(1); selected = "engine"
        api.offer = offer("offer_built_in"); r.pollOnce()
        assertEquals(listOf<Pair<String, String?>>("applied" to "already_active"), states())
    }

    @Test fun repeatedOfferIsNeverAppliedTwice() {
        api.closesOnResult = false
        parked(); api.offer = offer("offer_custom"); r.pollOnce()
        selected = "driving" // the user chose another one afterwards
        repeat(20) { r.pollOnce(); seconds(1) }
        assertEquals("driving", selected)
        assertEquals(1, api.reports.map { it.reportId }.toSet().size)
        assertTrue(api.reports.size <= 6)
    }

    // ---------------------------------------------------------------- persistence

    @Test fun shownPresetSurvivesARestartAndIsBoundToTheVehicle() {
        parked(); api.offer = offer("offer_custom"); r.pollOnce()
        val before: DisplayPreset = r.displayed()
        r = receiver()
        assertEquals(before, r.displayed())
        scope = device to UUID.randomUUID().toString()
        assertEquals("standard", r.displayed().presetId)
        assertEquals("standard", receiver().displayed().presetId)
        r.tick()
        assertNull(r.status.value.customPreset)
    }

    @Test fun failedSaveKeepsTheOldDisplay() {
        parked(); saveWorks = false; api.offer = offer("offer_custom"); r.pollOnce()
        assertEquals("failed" to "display_save_failed", states().single())
        assertEquals("standard", api.reports.single().displayedPresetId)
        assertEquals("standard", r.displayed().presetId)
    }

    @Test fun processDeathAroundTheSwitchIsSettledFromTheStoredSelection() {
        parked(); api.offer = offer("offer_custom")
        dieBeforeSave = true
        runCatching { r.pollOnce() }.let { assertIs<Death>(it.exceptionOrNull()) }
        dieBeforeSave = false; api.claimError = ApiResult.NetworkError("offline")
        r = receiver(); assertEquals("standard", selected)
        parked(); assertEquals("custom", r.displayed().presetId) // still valid: shown after all

        api.claimError = null; api.offer = custom(2); dieAfterSave = true
        assertIs<Death>(runCatching { r.pollOnce() }.exceptionOrNull())
        dieAfterSave = false
        r = receiver(); r.pollOnce()
        assertEquals(2, r.displayed().version)
        val applied = api.reports.filter { it.state == "applied" }
        assertEquals(2, applied.size)
        assertNotEquals(applied[0].displayRequestId, applied[1].displayRequestId)
    }

    @Test fun heldRequestSurvivesARestartAndIsCheckedAgain() {
        held(); r = receiver(); parked()
        assertEquals("custom", r.displayed().presetId)
        held(custom(2)); now += 3_600_000; r = receiver(); parked()
        assertEquals(1, r.displayed().version)
    }

    @Test fun lostReportResponseIsResentIdenticallyAfterARestart() {
        parked(); api.reportError = { ApiResult.NetworkError("lost") }
        api.offer = offer("offer_custom")
        assertIs<PollOutcome.ReportsPending>(r.pollOnce())
        r = receiver(); permitted = false; state = LoggerState.STOPPED; api.reportError = { null }
        r.pollOnce()
        assertEquals(1, api.attempts.toSet().size)
        assertEquals("applied", api.reports.single().state)
        r.pollOnce()
        assertEquals(1, api.reports.size)
    }

    @Test fun reportsNeverGoToAnotherAssignment() {
        parked(); api.reportError = { ApiResult.NetworkError("lost") }
        api.offer = offer("offer_custom"); r.pollOnce()
        api.attempts.clear(); api.reportError = { null }; api.offer = null
        scope = UUID.randomUUID().toString() to vehicle
        r.pollOnce()
        assertEquals(0, api.attempts.size)
        scope = device to vehicle; r.pollOnce()
        assertEquals("applied", api.reports.single().state)
    }

    // ---------------------------------------------------------------- Server answers

    @Test fun permanentRefusalsAreNotRepeatedAndTemporaryOnesAre() {
        parked(); api.offer = offer("offer_custom"); api.reportError = { http(503, "X") }
        assertEquals(PollOutcome.ReportsPending(true, null), r.pollOnce())
        api.reportError = { http(409, "DISPLAY_STATE_CONFLICT") }; api.offer = null
        assertEquals(PollOutcome.NoCommand, r.pollOnce())
        api.attempts.clear(); r.pollOnce()
        assertEquals(0, api.attempts.size)
    }

    @Test fun oldServerPausesOnlyTheDisplayClaim() {
        api.claimError = ApiResult.HttpError(404, null, null)
        repeat(5) { assertEquals(PollOutcome.NotConfigured("display_delivery_not_supported"), r.pollOnce()) }
        assertEquals(1, api.claims)
        api.claimError = null; now += RemoteDisplayPresetReceiver.UNSUPPORTED_RETRY_MS
        assertEquals(PollOutcome.NoCommand, r.pollOnce())
    }

    @Test fun nothingIsAskedWithoutPermissionOrRecording() {
        permitted = false; r.pollOnce()
        permitted = true; state = LoggerState.STOPPED; r.pollOnce()
        assertEquals(0, api.claims)
    }

    @Test fun deviceClockBehindWaitsInsteadOfRefusing() {
        val right = now; now -= 86_400_000; parked()
        api.offer = offer("offer_custom"); r.pollOnce()
        assertEquals(0, api.reports.size)
        now = right; parked(); r.pollOnce()
        assertEquals("applied", api.reports.single().state)
    }

    @Test fun warnLimits() {
        val base = (DisplayPresetValidator.decode(offer("offer_custom").preset.toString()) as PresetValidation.Accepted).preset
        fun check(low: Double?, high: Double?) =
            DisplayPresetValidator.validate(base.copy(widgets = listOf(base.widgets[0].copy(warnLow = low, warnHigh = high))))
        assertIs<PresetValidation.Accepted>(check(130.0, null))
        assertIs<PresetValidation.Rejected>(check(130.0, 120.0))
    }

    @Test fun textUnitAndLabelRules() {
        val base = (DisplayPresetValidator.decode(offer("offer_custom").preset.toString()) as PresetValidation.Accepted).preset
        assertEquals(emptyList(), RemotePresetPolicy.problems(base))
        val w = base.widgets[0]
        val imu = w.copy(parameterId = "imu.accel_x", unit = "m/s²", label = "加速度X")
        assertEquals(emptyList(), RemotePresetPolicy.problems(base.copy(widgets = listOf(imu))))
        for (bad in listOf(w.copy(unit = "psi"), w.copy(scale = 2.0), w.copy(label = "http://x"), w.copy(label = "<b>"),
            w.copy(label = "a\nb"), w.copy(label = "x".repeat(25)), w.copy(max = 1e7), w.copy(staleAfterMs = 100),
            base.widgets[2].copy(scale = 1.0), imu.copy(label = "横G"), imu.copy(label = "前後"),
            w.copy(parameterId = "ecu.p999", scale = 3.6), w.copy(parameterId = "a b"))) {
            assertEquals(1, RemotePresetPolicy.problems(base.copy(widgets = listOf(bad))).size, bad.toString())
        }
        assertEquals(emptyList(), RemotePresetPolicy.problems(base.copy(widgets = listOf(w.copy(parameterId = "ecu.p999")))))
    }
}
