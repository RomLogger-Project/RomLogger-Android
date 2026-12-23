package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.model.SyncState
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** #62: gzip batches against Servers that support, do not know, or refuse them. */
class GzipUploadTest {
    private val f = SyncTestFixture()
    private val server = f.server
    private val run = f.newRun()

    @After fun tearDown() = f.close()

    private fun supportGzip() { server.gzipSupported = true; server.gzipAnnounced = true }
    private fun compressed() = server.batchWire.map { it.first }

    private fun assertAllStored(count: Int) {
        assertEquals(count, server.records.size)
        assertEquals(count, f.spool.allRecords().count { f.spool.stateOf(it.recordId) == SyncState.ACKED })
    }

    @Test fun compressesOnceTheServerAnnouncedIt() {
        supportGzip()
        f.addEcu(run, 300)
        f.drain(f.engine())
        assertEquals(listOf(false, true, true), compressed())
        assertAllStored(300)
        val (plain, gzip) = server.batchWire[0].second to server.batchWire[1].second // 128 records each
        assertTrue(gzip * 4 < plain, "gzip=$gzip plain=$plain")
    }

    @Test fun anOlderServerOnlyGetsPlainJson() {
        f.addEcu(run, 300)
        f.drain(f.engine())
        assertEquals(listOf(false, false, false), compressed())
        assertAllStored(300)
    }

    @Test fun aServerRolledBackGetsPlainJsonAndLosesNothing() {
        for (status in listOf(400, 413, 415, 422)) SyncTestFixture().use { f ->
            f.server.gzipSupported = true; f.server.gzipAnnounced = true
            val run = f.newRun()
            f.addEcu(run, 500)
            val engine = f.engine()
            engine.runOnce()
            f.server.gzipAnnounced = false
            if (status == 400) f.server.gzipSupported = false // the old Server's own answer, without error.code
            else f.server.batchFaults += FakeAgentServer.Fault.Status(status)
            f.drain(engine)
            // Same batch once more in plain; not split, nothing quarantined.
            assertEquals(listOf(false, true, false, false, false), f.server.batchWire.map { it.first }, "$status")
            assertEquals(500, f.server.records.size, "$status")
            assertEquals(500, f.spool.allRecords().count { f.spool.stateOf(it.recordId) == SyncState.ACKED }, "$status")
        }
    }

    @Test fun aServerThatCannotReadTheBodyIsNeverSentGzipAgain() {
        for (fault in listOf(FakeAgentServer.Fault.Status(400, errorCode = "INVALID_CONTENT_ENCODING"),
            FakeAgentServer.Fault.Status(415, errorCode = "UNSUPPORTED_CONTENT_ENCODING"))) SyncTestFixture().use { f ->
            f.server.gzipSupported = true; f.server.gzipAnnounced = true
            val run = f.newRun()
            f.addEcu(run, 500)
            val engine = f.engine()
            engine.runOnce()
            f.server.batchFaults += fault
            f.drain(engine)
            assertEquals(listOf(false, true, false, false, false), f.server.batchWire.map { it.first })
            assertEquals(500, f.server.records.size)
        }
    }

    @Test fun otherErrorsKeepGzip() {
        supportGzip()
        f.addEcu(run, 500)
        val engine = f.engine()
        engine.runOnce()
        server.batchFaults += FakeAgentServer.Fault.Status(503)
        f.drain(engine)
        assertEquals(listOf(false, true, true, true, true), compressed())
        assertAllStored(500)
    }

    @Test fun aRelayErrorWithoutTheAnnouncementKeepsGzip() {
        supportGzip()
        f.addEcu(run, 384)
        val engine = f.engine()
        engine.runOnce()
        server.gzipAnnounced = false
        server.batchFaults += FakeAgentServer.Fault.Status(502)
        engine.runOnce()
        server.gzipAnnounced = true
        f.drain(engine)
        assertEquals(listOf(false, true, true, true), compressed())
        assertAllStored(384)
    }

    @Test fun aClientErrorWithoutTheAnnouncementEndsGzipWithoutAnExtraRequest() {
        supportGzip()
        f.addEcu(run, 384)
        val engine = f.engine()
        engine.runOnce()
        server.gzipAnnounced = false
        server.batchFaults += FakeAgentServer.Fault.Status(429)
        assertEquals(SyncCycleResult.BACKING_OFF, engine.runOnce())
        assertEquals(listOf(false, true), compressed()) // not resent at once
        f.drain(engine)
        assertEquals(listOf(false, true, false, false), compressed())
        assertAllStored(384)
    }

    @Test fun anAnnouncementCountsOnAClientErrorButNotOnAServerError() {
        for ((status, second) in listOf(429 to true, 503 to false)) SyncTestFixture().use { f ->
            f.server.gzipSupported = true; f.server.gzipAnnounced = true
            f.addEcu(f.newRun(), 256)
            f.server.batchFaults += FakeAgentServer.Fault.Status(status)
            f.drain(f.engine())
            assertEquals(listOf(false, second, true), f.server.batchWire.map { it.first }, "$status")
            assertEquals(256, f.server.records.size)
        }
    }

    @Test fun invalidRecordsAreStillIsolated() {
        supportGzip()
        val sent = f.addEcu(run, 256)
        server.opaqueRejectIds += sent[200].recordId
        f.drain(f.engine())
        assertEquals(255, server.records.size)
        assertEquals(SyncState.QUARANTINED, f.spool.stateOf(sent[200].recordId))
    }

    @Test fun aLostAnswerKeepsGzipAndDuplicatesNothing() {
        supportGzip()
        f.addEcu(run, 300)
        val engine = f.engine()
        engine.runOnce()
        server.batchFaults += FakeAgentServer.Fault.CommitThenDisconnect
        f.drain(engine)
        assertTrue(compressed().drop(1).all { it }, "${compressed()}")
        assertAllStored(300)
    }

    @Test fun theServerCanSwitchItOff() {
        supportGzip()
        f.addEcu(run, 128)
        val engine = f.engine()
        f.drain(engine)
        server.gzipAnnounced = false
        f.addEcu(run, 300)
        f.drain(engine)
        assertEquals(listOf(false, true, false, false), compressed())
        assertAllStored(428)
    }

    @Test fun tooLargeAfterDecompressionStillSplits() {
        supportGzip()
        f.addEcu(run, 300)
        val engine = f.engine()
        engine.runOnce()
        server.maxBatchBytes = 20_000
        f.drain(engine)
        assertAllStored(300)
    }

    @Test fun tinyBatchesAndOtherRequestsStayPlain() {
        supportGzip()
        val engine = f.engine()
        repeat(3) { f.addEcu(run, 1); f.drain(engine) }
        assertEquals(listOf(false, false, false), compressed())
        assertAllStored(3)
    }

    @Test fun announcementFormats() {
        fun ok(vararg v: String) = OkHttpAgentApi.announcesGzip(v.toList())
        assertTrue(ok("gzip"))
        assertTrue(ok("identity", "br, GZIP;q=0.5"))
        assertFalse(ok())
        assertFalse(ok("identity"))
        assertFalse(ok("gzip;q=0"))
        assertFalse(ok("gzip; q=0.0"))
    }
}
