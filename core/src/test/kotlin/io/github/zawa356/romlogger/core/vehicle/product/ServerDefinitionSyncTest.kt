package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.ConnectionScopes
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.testutil.JdbcSqlDriver
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.GzipSink
import okio.buffer
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Self-made definitions and a loopback Server that follows logger_definition_delivery_v1. */
class ServerDefinitionSyncTest {
    private fun xml(version: String) = """<?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE logger [<!ELEMENT logger ANY>]>
        <logger version="$version"><protocols><protocol id="SSM"><parameters>
        <parameter id="A1" name="Engine Speed"><address length="2">0x000010</address><conversions><conversion units="rpm" expr="x/4" storagetype="uint16"/></conversions></parameter>
        </parameters></protocol></protocols></logger>""".toByteArray()
    private val v1 = xml("v1")
    private val v2 = xml("v2")
    private val local = xml("local")
    private fun sha(b: ByteArray) = LoggerDefinitionParser.sha256Hex(b)

    private var registered: ByteArray? = v1
    private var announcedSha: String? = null
    private var checkFault: MockResponse? = null
    private var contentFault: (() -> MockResponse)? = null
    private var onContent: () -> Unit = {}
    private val paths = ArrayList<String>()
    private val auth = HashSet<String?>()
    private val http = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.removePrefix("/api/agent/v1/logger-definition/")
                paths += path
                auth += request.getHeader("Authorization")
                val bytes = registered
                if (request.method == "POST" && path == "check") {
                    checkFault?.let { return it }
                    assertEquals(setOf("protocol_version", "device_id", "vehicle_id"), Json.parseToJsonElement(request.body.readUtf8()).jsonObject.keys)
                    return MockResponse().setBody(if (bytes == null) """{"status":"none","definition":null}""" else
                        """{"status":"available","definition":{"sha256":"${announcedSha ?: sha(bytes)}","size_bytes":${bytes.size},"file_label":"own.xml","registered_at":"2026-01-01T00:00:00Z"}}""")
                }
                onContent()
                contentFault?.let { return it() }
                if (bytes == null || path != "${sha(bytes)}/content") return MockResponse().setResponseCode(404)
                    .setBody("""{"request_id":"r","error":{"code":"DEFINITION_NOT_FOUND","message":"m","retryable":false,"details":{}}}""")
                assertTrue(request.getHeader("Accept-Encoding").orEmpty().contains("gzip"))
                val gz = Buffer().also { b -> GzipSink(b).buffer().use { it.write(bytes) } }
                return MockResponse().setHeader("Content-Type", "application/xml").setHeader("Content-Encoding", "gzip").setBody(gz)
            }
        }
        start()
    }

    private val clock = MutableClock()
    private val file = File.createTempFile("def", ".db").also { it.delete() }
    private val db = JdbcSqlDriver(file.path)
    private var files: DefinitionFiles = InMemoryDefinitionFiles()
    private var store = DefinitionCatalogStore(files, clock)
    private var running = false
    private var scope: ConnectionScope? = scope("device-1")

    private fun scope(device: String): ConnectionScope {
        val base = http.url("/").toString().trimEnd('/')
        return ConnectionScope(base, "token-1", device, "vehicle-1", ConnectionScopes.originOf(base))
    }

    private fun sync(appVersion: String = "1") = ServerDefinitionSync(db, { scope }, OkHttpAgentApi.factory(), object : ServerDefinitionHost {
        override fun idle() = !running
        override fun activeFingerprint() = store.active()?.summary?.fingerprint
        override fun import(fileLabel: String, bytes: ByteArray, wanted: () -> Boolean) = if (running || !wanted()) null else store.import(fileLabel, bytes)
    }, appVersion, clock)

    private val active get() = store.active()?.summary?.fingerprint
    private val downloads get() = paths.count { it != "check" }
    private fun ServerDefinitionSync.state() = status.value.state

    @AfterTest fun close() { http.shutdown(); db.close(); file.delete() }

    @Test fun takesTheRegisteredDefinitionUnchangedAndOnlyOnce() {
        val s = sync()
        assertFalse(s.runOnce())
        assertEquals(ServerDefinitionState.UP_TO_DATE, s.state())
        assertContentEquals(v1, files.read(DefinitionCatalogStore.xmlName(sha(v1))))
        assertEquals("own.xml", store.active()!!.summary.fileLabel)
        assertEquals(setOf<String?>("Bearer token-1"), auth)
        repeat(5) { s.runOnce() }
        assertEquals(listOf("check", "${sha(v1)}/content"), paths, "no traffic before the next check is due")
        clock.advance(ServerDefinitionSync.INTERVAL_MS + 1); s.runOnce()
        sync().runOnce()
        assertEquals(1, downloads, "neither a later check nor a restart downloads it again")
    }

    @Test fun aNewServerVersionReplacesTheOldOne() {
        val s = sync(); s.runOnce()
        registered = v2
        clock.advance(ServerDefinitionSync.INTERVAL_MS + 1); s.runOnce()
        assertEquals(sha(v2), active)
        registered = null
        clock.advance(ServerDefinitionSync.INTERVAL_MS + 1); s.runOnce()
        assertEquals(ServerDefinitionState.NOT_REGISTERED, s.state())
        assertEquals(sha(v2), active, "removing it on the Server does not take it from the device")
    }

    @Test fun aDefinitionPickedOnTheDeviceStaysUntilTheServerVersionChangesOrTheOwnerAsks() {
        val s = sync(); s.runOnce()
        store.import("local.xml", local)
        clock.advance(ServerDefinitionSync.INTERVAL_MS + 1); s.runOnce()
        assertEquals(ServerDefinitionState.LOCAL_CHOICE_KEPT, s.state())
        assertEquals(sha(local), active)
        s.runOnce(force = true)
        assertEquals(sha(v1), active)
        store.import("local.xml", local)
        registered = v2
        clock.advance(ServerDefinitionSync.INTERVAL_MS + 1); s.runOnce()
        assertEquals(sha(v2), active)
    }

    @Test fun aLocalChangeIsShownWithoutACheck() {
        val s = sync()
        s.localDefinitionChanged()
        assertEquals(ServerDefinitionState.UNCHECKED, s.state(), "nothing known about the Server yet")
        s.runOnce()
        val before = paths.size
        store.import("local.xml", local); s.localDefinitionChanged()
        assertEquals(ServerDefinitionState.LOCAL_CHOICE_KEPT, s.state())
        store.import("same as on the Server.xml", v1); s.localDefinitionChanged()
        assertEquals(ServerDefinitionState.UP_TO_DATE, s.state())
        assertEquals(before, paths.size, "no traffic")
    }

    @Test fun pickedDuringTheDownloadWins() {
        val s = sync()
        onContent = { store.import("local.xml", local) }
        s.runOnce()
        assertEquals(sha(local), active)
        onContent = {}
        clock.advance(ServerDefinitionSync.INTERVAL_MS + 1); s.runOnce()
        assertEquals(sha(local), active)
        assertEquals(ServerDefinitionState.LOCAL_CHOICE_KEPT, s.state())
    }

    @Test fun aLostDefinitionIsTakenAgain() {
        val s = sync(); s.runOnce()
        store.clear()
        clock.advance(ServerDefinitionSync.INTERVAL_MS + 1); s.runOnce()
        assertEquals(sha(v1), active)
    }

    @Test fun nothingHappensDuringARunAndARunEndsATransfer() {
        val s = sync()
        running = true
        assertFalse(s.runOnce()); assertFalse(s.runOnce(force = true))
        assertTrue(paths.isEmpty())
        running = false
        onContent = { running = true }
        assertFalse(s.runOnce())
        assertNull(active)
        running = false; onContent = {}
        s.runOnce()
        assertEquals(sha(v1), active, "due at once after the run")
    }

    @Test fun damagedTransfersKeepTheOldDefinitionAndAreRepeatedWithAGrowingDelay() {
        store.import("local.xml", local)
        val faults = listOf(
            { MockResponse().setBody(Buffer().write(v1, 0, v1.size - 1)) },
            { MockResponse().setBody(Buffer().write(ByteArray(v1.size))) },
            { MockResponse().setBody(Buffer().write(v1 + v1)) },
            { MockResponse().setBody(Buffer().write(v1)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) },
            { MockResponse().setResponseCode(503) },
        )
        val s = sync()
        var delay = ServerDefinitionSync.FIRST_BACKOFF_MS
        for ((i, f) in faults.withIndex()) {
            contentFault = f
            assertTrue(s.runOnce(), "fault $i")
            assertEquals(ServerDefinitionState.RETRYING, s.state())
            assertEquals(sha(local), active)
            val n = paths.size
            clock.advance(delay - 1); assertTrue(s.runOnce()); assertEquals(n, paths.size)
            clock.advance(1); delay *= 2
        }
        contentFault = null
        assertFalse(s.runOnce())
        assertEquals(sha(v1), active)
    }

    @Test fun replacedBetweenCheckAndDownload() {
        announcedSha = sha(v1); registered = v2
        val s = sync()
        assertTrue(s.runOnce())
        assertNull(active)
        announcedSha = null
        clock.advance(ServerDefinitionSync.FIRST_BACKOFF_MS); s.runOnce()
        assertEquals(sha(v2), active)
    }

    @Test fun anUnusableDefinitionIsRefusedOncePerAppVersion() {
        store.import("local.xml", local)
        registered = "<logger/>".toByteArray()
        val s = sync()
        assertFalse(s.runOnce())
        assertEquals(ServerDefinitionState.REFUSED, s.state())
        val reason = s.status.value.detail
        assertTrue(!reason.isNullOrEmpty())
        assertEquals(sha(local), active)
        val restarted = sync(); restarted.runOnce()
        assertEquals(ServerDefinitionStatus(ServerDefinitionState.REFUSED, reason), restarted.status.value)
        assertEquals(1, downloads)
        sync(appVersion = "2").runOnce()
        assertEquals(2, downloads, "a newer app may understand it")
    }

    @Test fun fullStorageIsNotARefusal() {
        val inner = files
        var full = true
        files = object : DefinitionFiles by inner {
            override fun writeAtomically(name: String, bytes: ByteArray) { if (full) throw java.io.IOException("full"); inner.writeAtomically(name, bytes) }
        }
        store = DefinitionCatalogStore(files, clock)
        val s = sync()
        assertTrue(s.runOnce())
        full = false
        clock.advance(ServerDefinitionSync.FIRST_BACKOFF_MS); s.runOnce()
        assertEquals(sha(v1), active)
    }

    @Test fun permanentAnswersStopTheChecksUntilTheConnectionChangesOrTheOwnerAsks() {
        for ((code, state) in listOf(404 to ServerDefinitionState.UNSUPPORTED_BY_SERVER, 401 to ServerDefinitionState.NOT_AUTHORIZED,
            403 to ServerDefinitionState.NOT_AUTHORIZED, 426 to ServerDefinitionState.UNSUPPORTED_BY_SERVER)) {
            paths.clear()
            checkFault = MockResponse().setResponseCode(code)
            val s = sync()
            assertFalse(s.runOnce())
            assertEquals(state, s.state(), "$code")
            clock.advance(86_400_000); s.runOnce()
            assertEquals(1, paths.size, "$code")
            s.runOnce(force = true)
            assertEquals(2, paths.size, "$code")
        }
        checkFault = MockResponse().setResponseCode(401)
        val s = sync(); s.runOnce()
        checkFault = null
        scope = scope("device-2"); s.runOnce()
        assertEquals(sha(v1), active)
    }

    @Test fun retryAfterIsRespectedAndAClockSetBackDoesNotStopTheChecks() {
        checkFault = MockResponse().setResponseCode(429).setHeader("Retry-After", "600")
        val s = sync(); s.runOnce()
        checkFault = null
        clock.advance(599_000); s.runOnce()
        assertEquals(1, paths.size)
        clock.advance(-86_400_000); s.runOnce()
        assertEquals(sha(v1), active)
    }

    @Test fun nonsenseOffersAreNotFollowed() {
        for (bad in listOf("../../x", "A".repeat(64), "")) {
            announcedSha = bad
            assertTrue(sync().runOnce(), bad)
        }
        checkFault = MockResponse().setBody("""{"status":"available","definition":{"sha256":"${sha(v1)}","size_bytes":999999999,"file_label":"x"}}""")
        assertTrue(sync().runOnce())
        assertEquals(0, downloads)
    }

    @Test fun aVehicleChangedRightBeforeTheImportDoesNotGetTheDefinitionOfTheOther() {
        var asked = 0
        val s = ServerDefinitionSync(db, { scope }, OkHttpAgentApi.factory(), object : ServerDefinitionHost {
            override fun idle() = true
            // Asked once more after the download: the change comes right after that.
            override fun activeFingerprint(): String? { asked++; return null }
            override fun import(fileLabel: String, bytes: ByteArray, wanted: () -> Boolean): ImportResult? {
                scope = scope("device-2")
                return if (wanted()) store.import(fileLabel, bytes) else null
            }
        }, "1", clock)
        s.runOnce()
        assertTrue(asked >= 2)
        assertNull(active)
        s.registrationChanged()
        assertEquals(ServerDefinitionState.UNCHECKED, s.state())
    }

    @Test fun withoutPairingNothingIsSentAndUnpairingDuringTheDownloadDiscardsIt() {
        val paired = scope
        scope = null
        val s = sync(); s.runOnce(force = true)
        assertEquals(ServerDefinitionState.NOT_PAIRED, s.state())
        assertTrue(paths.isEmpty())
        scope = paired
        onContent = { scope = scope("device-2") }
        s.runOnce()
        assertNull(active)
    }
}
