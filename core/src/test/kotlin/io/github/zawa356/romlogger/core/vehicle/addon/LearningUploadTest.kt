package io.github.zawa356.romlogger.core.vehicle.addon

import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.ConnectionScopes
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.vehicle.product.InMemoryDefinitionFiles
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A loopback Server that answers as learning_values_v1 §5.1 says. */
class LearningUploadTest {
    private val example = Json.parseToJsonElement(javaClass.getResource("/learning_values_v1/reading.json")!!.readText()).jsonObject
    private val seen = mutableListOf<String>()
    private var lastBody = ""
    private val ok = MockResponse().setResponseCode(201).setBody("""{"status":"recorded","reading_id":"x"}""")
    private var answer = ok
    private val http = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seen += request.path!!.removePrefix("/api/agent/v1/learning-values/")
                lastBody = request.body.readUtf8()
                return answer
            }
        }
        start()
    }
    private fun text(key: String) = example[key].toString().trim('"')
    private val base = http.url("/").toString().trimEnd('/')
    private fun scope(device: String = text("device_id")) = ConnectionScope(base, "t", device, text("vehicle_id"), ConnectionScopes.originOf(base))
    private var live: ConnectionScope? = scope()
    private val history = LearningHistory(InMemoryDefinitionFiles())
    private val clock = MutableClock()
    private val upload = LearningUpload(history, { live }, OkHttpAgentApi.factory(), clock)

    @AfterTest fun close() = http.shutdown()

    private fun reading(id: String = "r1", registration: String? = scope().registrationKey) = LearningReading(id, 1_798_891_200_000L, text("addon_id"), true,
        LearningTrigger.MANUAL, null, "salted", LearningValues(text("ranges_revision"), WIRE.decodeFromJsonElement(example["info"]!!),
            WIRE.decodeFromJsonElement(example["af_learning"]!!), null, WIRE.decodeFromJsonElement(example["flkc"]!!), null), registration)
    private fun sent(id: String = "r1") = history.all().single { it.id == id }.sent
    private fun fail(status: Int, code: String = "X") {
        answer = MockResponse().setResponseCode(status).setBody("""{"error":{"code":"$code","message":"m","retryable":false}}""")
    }
    private fun later(): Boolean { clock.advance(LearningUpload.MAX_BACKOFF_MS + 1); return upload.runOnce() }

    @Test fun theBodyIsTheExampleOfTheContractAndHasNoIdentityOfTheEcu() {
        history.add(reading())
        assertFalse(upload.runOnce())
        val body = Json.parseToJsonElement(lastBody).jsonObject
        assertEquals(example.keys, body.keys)
        for (k in example.keys - "captured_at") assertEquals(plain(example[k]!!), plain(body[k]!!), k)
        assertFalse("salted" in lastBody)
        assertEquals(LearningSent.SENT, sent())
        later()
        assertEquals(listOf("r1"), seen)
    }

    @Test fun oldestFirstAndADuplicateCountsAsSent() {
        listOf("a", "b", "c", "d", "e", "f").forEach { history.add(reading(it)) }
        answer = MockResponse().setBody("""{"status":"duplicate"}""")
        assertTrue(upload.runOnce(), "one is left")
        assertFalse(upload.runOnce())
        assertEquals(listOf("a", "b", "c", "d", "e", "f"), seen)
    }

    @Test fun aServerThatCannotTakeItYetIsNotAskedAgainButTheReadingWaits() {
        for ((status, code) in listOf(404 to "NOT_FOUND", 422 to "UNKNOWN_ADDON", 401 to "UNAUTHORIZED")) {
            history.add(reading("$status"))
            fail(status, code)
            val fresh = LearningUpload(history, { live }, OkHttpAgentApi.factory(), clock)
            val before = seen.size
            assertFalse(fresh.runOnce())
            clock.advance(LearningUpload.MAX_BACKOFF_MS + 1); fresh.runOnce()
            assertEquals(before + 1, seen.size)
            assertNull(sent("$status"))
            answer = ok
            LearningUpload(history, { live }, OkHttpAgentApi.factory(), clock).runOnce()
            assertEquals(LearningSent.SENT, sent("$status"), "after a restart")
        }
    }

    @Test fun whatTheServerRefusesIsNotSentAgainAndDoesNotHoldUpTheNext() {
        for ((i, e) in listOf(422 to "VALIDATION_ERROR", 409 to "LEARNING_READING_CONFLICT", 403 to "DEVICE_SCOPE", 413 to "PAYLOAD_TOO_LARGE", 426 to "X").withIndex()) {
            history.add(reading("$i"))
            fail(e.first, e.second)
            assertFalse(later())
            assertEquals(LearningSent.REFUSED, sent("$i"))
        }
        assertEquals(5, seen.size)
    }

    @Test fun temporaryFailuresWaitAndRetryAfterIsKept() {
        history.add(reading())
        answer = MockResponse().setResponseCode(503)
        assertTrue(upload.runOnce() && upload.runOnce())
        assertEquals(1, seen.size)
        answer = MockResponse().setResponseCode(429).setHeader("Retry-After", "100")
        clock.advance(LearningUpload.FIRST_BACKOFF_MS + 1); assertTrue(upload.runOnce())
        answer = ok
        clock.advance(99_000); assertTrue(upload.runOnce())
        assertEquals(2, seen.size)
        clock.advance(1_001); assertFalse(upload.runOnce())
        assertEquals(LearningSent.SENT, sent())
    }

    @Test fun onlyUnderTheRegistrationItWasMadeWith() {
        history.add(reading("none", null)); history.add(reading("own"))
        live = scope("99999999-9a67-4cd4-9e4a-b01597da56b7"); upload.runOnce()
        live = null; upload.runOnce()
        assertTrue(seen.isEmpty())
        live = scope(); upload.runOnce()
        assertEquals(listOf("own"), seen)
    }

    @Test fun whatTheServerWouldRefuseForGoodIsNotSentAtAll() {
        val r = reading()
        history.add(r.copy(id = "run", runId = "278065da-9a67-4cd4-9e4a-b01597da56b7"))
        history.add(r.copy(id = "revision", values = r.values.copy(rangesRevision = null)))
        upload.runOnce()
        assertTrue(seen.isEmpty() && history.all().all { it.sent == LearningSent.REFUSED })
        val info = listOf(LearningInfo("E31", "I\u0085AM", "", Double.NaN), LearningInfo("E31", "again", "", 1.0))
        val sent = LearningUpload.body(r.copy(values = r.values.copy(info = info)), scope())!!.info.single()
        assertEquals(LearningInfo("E31", "I AM", "", null), sent)
    }

    @Test fun nothingIsWrittenForARemovedVehicle() {
        history.add(reading()); history.close()
        assertFalse(history.add(reading("late")) || history.mark("r1", LearningSent.SENT))
    }

    /** 1200 and 1200.0 are the same number. */
    private fun plain(e: JsonElement): Any? = when (e) {
        is JsonObject -> e.mapValues { plain(it.value) }
        is JsonArray -> e.map(::plain)
        is JsonPrimitive -> if (e.isString) e.content else e.doubleOrNull ?: e.content
    }

    private companion object { val WIRE = Json { explicitNulls = true } }
}
