package io.github.zawa356.romlogger.core.vehicle.addon

import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.ConnectionScopes
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.vehicle.product.InMemoryDefinitionFiles
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A loopback Server that follows learning_values_v1 §4.3. */
class LearningRangesSyncTest {
    private val sha = "a".repeat(64)
    private fun body(addon: String = "subaru_legacy_bl_bp", revision: String = sha, rpm: String = "1200,1800") =
        """{"status":"available","ranges":{"revision":"$revision","registered_at":"2027-01-02T12:00:00Z","flkc_address_confirmed":false,"rom_id":"01234567ab","af_airflow":[5.6,10.0,40.0],"load":[1.0],"rpm":[$rpm],"addon_id":"$addon"}}"""
    private val none = """{"status":"none","ranges":null}"""
    private var answer = MockResponse().setBody(body())
    private val http = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                assertEquals("/api/agent/v1/learning-ranges/check", request.path)
                assertEquals(setOf("protocol_version", "device_id", "vehicle_id"), Json.parseToJsonElement(request.body.readUtf8()).jsonObject.keys)
                return answer
            }
        }
        start()
    }
    private val base = http.url("/").toString().trimEnd('/')
    private var scope: ConnectionScope? = ConnectionScope(base, "t", "d", "v", ConnectionScopes.originOf(base))
    private val store = LearningRangesStore(InMemoryDefinitionFiles())
    private val clock = MutableClock()
    private var wanted = true
    private var otherVehicle = false
    private var state = LearningRangesState.UNCHECKED
    private val sync = LearningRangesSync({ scope }, OkHttpAgentApi.factory(), object : LearningRangesHost {
        override fun wanted() = wanted
        override fun current() = store.load()
        override fun replace(scope: ConnectionScope, ranges: LearningRanges?) = !otherVehicle && store.save(ranges)
        override fun onState(state: LearningRangesState) { this@LearningRangesSyncTest.state = state }
    }, clock)

    @AfterTest fun close() = http.shutdown()

    private fun later() { clock.advance(LearningRangesSync.MAX_BACKOFF_MS + 1); sync.runOnce() }

    @Test fun takesReplacesConfirmsAndDeletes() {
        assertFalse(sync.runOnce())
        assertEquals("01234567AB", store.load()!!.romId)
        assertEquals(LearningRangesState.AVAILABLE, state)
        sync.runOnce()
        assertEquals(1, http.requestCount)
        answer = MockResponse().setBody(body().replace("confirmed\":false", "confirmed\":true")); later()
        assertTrue(store.load()!!.addressConfirmed, "the same version, but confirmed by now")
        answer = MockResponse().setBody(none); later()
        assertEquals(null, store.load())
        assertEquals(LearningRangesState.NOT_REGISTERED, state)
    }

    @Test fun whatCannotBeUsedKeepsWhatIsThere() {
        sync.runOnce()
        for (b in listOf(body(rpm = "1800,1200"), body(revision = "x"))) {
            answer = MockResponse().setBody(b); later()
            assertEquals(LearningRangesState.REFUSED, state)
            assertEquals(sha, store.load()!!.revision)
        }
    }

    @Test fun anAddonThisAppDoesNotKnowCountsAsNone() {
        for (b in listOf(body("some_other_car"), body().replace("addon_id", "x"))) {
            answer = MockResponse().setBody(body()); later()
            answer = MockResponse().setBody(b); later()
            assertEquals(null, store.load())
            assertEquals(LearningRangesState.NOT_REGISTERED, state)
        }
    }

    @Test fun aServerWithoutTheFunctionIsNotAskedAgainAndNothingIsDeleted() {
        sync.runOnce()
        answer = MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}"""); later()
        val asked = http.requestCount
        later(); later()
        assertEquals(asked, http.requestCount)
        assertEquals(LearningRangesState.UNSUPPORTED_BY_SERVER, state)
        assertEquals(sha, store.load()!!.revision)
    }

    @Test fun failuresAreRepeatedLater() {
        answer = MockResponse().setResponseCode(503)
        assertTrue(sync.runOnce() && sync.runOnce())
        assertEquals(1, http.requestCount)
        answer = MockResponse().setBody(body())
        clock.advance(LearningRangesSync.FIRST_BACKOFF_MS + 1)
        assertFalse(sync.runOnce())
        assertEquals(LearningRangesState.AVAILABLE, state)
    }

    @Test fun nothingIsAskedOrStoredForAVehicleItIsNotFor() {
        wanted = false; sync.runOnce()
        assertEquals(0, http.requestCount)
        wanted = true; otherVehicle = true; sync.runOnce()
        assertEquals(null, store.load())
        scope = null; sync.runOnce()
        assertEquals(LearningRangesState.NOT_PAIRED, state)
    }
}
