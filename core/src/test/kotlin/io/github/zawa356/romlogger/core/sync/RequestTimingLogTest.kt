package io.github.zawa356.romlogger.core.sync

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RequestTimingLogTest {
    private val lines = CopyOnWriteArrayList<String>()
    private val client = OkHttpClient.Builder().retryOnConnectionFailure(false)
        .eventListenerFactory(RequestTimingLog { lines += it }).build()

    @Test fun eachRequestIsOneLineWithoutIdentifiers() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("secret-answer"))
            val url = server.url("/api/v1/devices/3f2b8c1e-0000-4000-8000-00000000000a/batches/3f2b8c1e-0000-4000-8000-00000000000b")
            client.newCall(Request.Builder().url(url).header("Authorization", "Bearer tok").post("12345".toRequestBody()).build())
                .execute().use { it.body!!.string() }
        }
        assertTrue(Regex("POST batches 200 connect bytes=5 sent=\\d+ms answered=\\d+ms end=\\d+ms").matches(lines.single()), lines.single())
    }

    @Test fun aCompressedBatchNamesItsOriginalSize() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("{}"))
            client.newCall(Request.Builder().url(server.url("/api/v1/telemetry/batches")).header("Content-Encoding", "gzip")
                .tag(UncompressedSize::class.java, UncompressedSize(4000)).post("12345".toRequestBody()).build()).execute().close()
        }
        assertTrue(Regex("POST batches 200 connect bytes=5 gzip raw=4000 sent=\\d+ms answered=\\d+ms end=\\d+ms").matches(lines.single()), lines.single())
    }

    @Test fun aFailureNamesOnlyItsType() {
        val server = MockWebServer().also { it.start() }
        val url = server.url("/x/status")
        server.shutdown()
        assertFailsWith<IOException> { client.newCall(Request.Builder().url(url).build()).execute() }
        assertTrue(Regex("GET status failed:[A-Za-z]+ connect bytes=0 end=\\d+ms").matches(lines.single()), lines.single())
        assertEquals(1, lines.size)
    }
}
