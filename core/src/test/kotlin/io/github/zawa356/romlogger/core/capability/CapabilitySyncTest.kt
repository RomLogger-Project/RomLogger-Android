package io.github.zawa356.romlogger.core.capability

import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.FakeAgentServer
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import io.github.zawa356.romlogger.core.util.UuidGenerator
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CapabilitySyncTest {
    private val server = FakeAgentServer()
    private val clock = MutableClock()
    private val file = File.createTempFile("cap", ".db").also { it.delete() }
    private var db = JdbcSqlDriver(file.path)
    private var scope: ConnectionScope? = scopeOf(server)
    private var view: CapabilityView? = view()

    private fun scopeOf(s: FakeAgentServer, token: String = s.token): ConnectionScope {
        val base = s.baseUrl.trimEnd('/')
        return ConnectionScope(base, token, s.deviceId, s.vehicleId, io.github.zawa356.romlogger.core.sync.ConnectionScopes.originOf(base))
    }

    private fun view(fp: String = "fp-1", ecu: String? = null, availability: CapabilityAvailability = CapabilityAvailability.DEFINED) =
        CapabilityView(fp, ecu, listOf(CapabilityParameter("ecu.engine_speed", "Engine Speed", "rpm", availability, "test")))

    private fun sync(version: String = "0.1.0-test") =
        CapabilitySync(db, { scope }, OkHttpAgentApi.factory(), { view }, version, clock, UuidGenerator)

    private fun sent(s: FakeAgentServer = server): List<JsonObject> = s.capabilities.values.toList()
    private fun JsonObject.str(k: String) = this[k]!!.jsonPrimitive.content

    @AfterTest fun close() { server.close(); db.close(); file.delete() }

    @Test fun sendsOnceAndNotAgainWhileUnchangedEvenAfterARestart() {
        val s = sync()
        assertEquals(CapabilitySyncResult.SENT, s.runOnce())
        repeat(3) { clock.advance(60_000); assertEquals(CapabilitySyncResult.UP_TO_DATE, s.runOnce()) }
        db.close(); db = JdbcSqlDriver(file.path)
        assertEquals(CapabilitySyncResult.UP_TO_DATE, sync().runOnce())
        assertEquals(1, server.capabilityRequests)
        val body = sent().single()
        assertEquals(listOf("fp-1", "0.1.0-test"), listOf(body.str("definition_fingerprint"), body.str("logger_version")))
        assertEquals("defined", body["parameters"]!!.jsonArray.single().jsonObject.str("availability"))
        assertTrue("ecu_identity" !in body)
    }

    @Test fun orderOfDefinitionAndRegistrationDoesNotMatter() {
        val s = sync()
        val registered = scope
        scope = null // definition first
        assertEquals(CapabilitySyncResult.NOTHING, s.runOnce())
        scope = registered
        assertEquals(CapabilitySyncResult.SENT, s.runOnce())

        FakeAgentServer().use { other ->
            scope = scopeOf(other); view = null // registration first
            assertEquals(CapabilitySyncResult.NOTHING, s.runOnce())
            view = view()
            assertEquals(CapabilitySyncResult.SENT, s.runOnce())
        }
    }

    @Test fun definitionEcuAndAvailabilityChangesAreSentAsNewSnapshots() {
        val s = sync()
        for (v in listOf(view(), view(ecu = "a"), view(ecu = "a", availability = CapabilityAvailability.VERIFIED_READABLE), view(ecu = "b"), view("fp-2"), view())) {
            view = v
            assertEquals(CapabilitySyncResult.SENT, s.runOnce(), "$v")
        }
        assertEquals(6, sent().size)
        val times = sent().map { java.time.Instant.parse(it.str("observed_at")) }
        assertEquals(times.sorted().distinct(), times, "the newest content is the newest snapshot, also within one millisecond")
    }

    @Test fun aClockSetBackDoesNotHideTheNewestSnapshot() {
        val s = sync(); s.runOnce()
        clock.advance(-86_400_000); view = view("fp-2")
        assertEquals(CapabilitySyncResult.SENT, s.runOnce())
        val times = sent().map { java.time.Instant.parse(it.str("observed_at")) }
        assertTrue(times[1] > times[0])
    }

    @Test fun aDefinitionOnlyViewDoesNotHideWhatTheSameDefinitionShowedOnTheEcu() {
        view = view(ecu = "a", availability = CapabilityAvailability.UNSUPPORTED)
        sync().runOnce()
        view = view() // process restarted, ECU not connected yet
        assertEquals(CapabilitySyncResult.UP_TO_DATE, sync().runOnce())
        view = view("fp-2")
        assertEquals(CapabilitySyncResult.SENT, sync().runOnce())
    }

    /** After the update to rc.11 the Server offered 12 items only, until the ECU was connected again (2026-12-29). */
    @Test fun anAppUpdateKeepsWhatTheEcuShowedUntilItIsConnectedAgain() {
        view = view(ecu = "a", availability = CapabilityAvailability.VERIFIED_READABLE)
        sync("0.1.0-old").runOnce()
        view = view()
        assertEquals(CapabilitySyncResult.UP_TO_DATE, sync("0.1.0-new").runOnce())
        view = view(ecu = "a")
        assertEquals(CapabilitySyncResult.SENT, sync("0.1.0-new").runOnce())
        assertEquals("0.1.0-new", sent().last().str("logger_version"))
    }

    @Test fun offlineIsRetriedWithTheSameSnapshotAcrossARestart() {
        server.faults += FakeAgentServer.Fault.CommitThenDisconnect // stored, but the answer is lost
        val s = sync()
        assertEquals(CapabilitySyncResult.RETRY_LATER, s.runOnce())
        assertEquals(CapabilitySyncResult.RETRY_LATER, s.runOnce())
        assertEquals(1, server.capabilityRequests, "waits before the next attempt")
        db.close(); db = JdbcSqlDriver(file.path); clock.advance(3_000)
        assertEquals(CapabilitySyncResult.SENT, sync().runOnce())
        assertEquals(2, server.capabilityRequests)
        assertEquals(1, sent().size, "same snapshot_id and content")
    }

    @Test fun backoffGrowsAndHonoursRetryAfter() {
        val s = sync()
        server.faults += FakeAgentServer.Fault.Status(503, retryAfter = "30")
        s.runOnce(); clock.advance(29_000)
        assertEquals(CapabilitySyncResult.RETRY_LATER, s.runOnce()); assertEquals(1, server.capabilityRequests)
        repeat(12) { server.faults += FakeAgentServer.Fault.DisconnectBeforeCommit }
        clock.advance(1_000)
        repeat(200) { s.runOnce(); clock.advance(2_000) } // 400 s offline
        assertTrue(server.capabilityRequests in 5..12, "requests=${server.capabilityRequests}")
        server.faults.clear(); clock.advance(300_000)
        assertEquals(CapabilitySyncResult.SENT, s.runOnce())
    }

    @Test fun aPendingSnapshotOfTheOldRegistrationIsNeverSentToTheNewOne() {
        val s = sync()
        server.faults += FakeAgentServer.Fault.DisconnectBeforeCommit
        s.runOnce()
        FakeAgentServer().use { other ->
            scope = scopeOf(other)
            assertEquals(CapabilitySyncResult.SENT, s.runOnce(), "the old target's backoff does not delay the new one")
            val body = sent(other).single()
            assertEquals(listOf(other.deviceId, other.vehicleId), listOf(body.str("device_id"), body.str("vehicle_id")))
            assertTrue(other.authHeaders.all { it == "Bearer ${other.token}" })
        }
        assertEquals(0, sent().size)
        assertEquals(1, server.capabilityRequests)
    }

    @Test fun anUnboundTokenSendsNothing() {
        val s = scope!!
        scope = ConnectionScope(s.baseUrl, s.token, s.deviceId, s.vehicleId, "https://elsewhere.example")
        assertEquals(CapabilitySyncResult.NOTHING, sync().runOnce())
        assertEquals(0, server.capabilityRequests)
    }

    @Test fun refusedCredentialsWaitForNewOnes() {
        val good = scope
        scope = scopeOf(server, token = "revoked-token")
        val s = sync()
        assertEquals(CapabilitySyncResult.BLOCKED, s.runOnce())
        clock.advance(3_600_000)
        assertEquals(CapabilitySyncResult.BLOCKED, s.runOnce())
        assertEquals(1, server.capabilityRequests)
        scope = good
        assertEquals(CapabilitySyncResult.SENT, s.runOnce())
    }

    @Test fun aContentRefusalIsNotRepeatedUntilTheContentChanges() {
        val s = sync()
        server.faults += FakeAgentServer.Fault.Status(422)
        assertEquals(CapabilitySyncResult.BLOCKED, s.runOnce())
        clock.advance(3_600_000)
        assertEquals(CapabilitySyncResult.BLOCKED, s.runOnce())
        assertEquals(1, server.capabilityRequests)
        view = view("fp-2")
        assertEquals(CapabilitySyncResult.SENT, s.runOnce())
    }

    @Test fun aNewAppVersionIsReported() {
        sync().runOnce()
        assertEquals(CapabilitySyncResult.SENT, sync("0.1.1").runOnce())
        assertNotEquals(sent()[0].str("logger_version"), sent()[1].str("logger_version"))
    }
}
