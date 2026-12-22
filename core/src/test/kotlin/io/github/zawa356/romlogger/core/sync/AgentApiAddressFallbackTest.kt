package io.github.zawa356.romlogger.core.sync

import okhttp3.Dns
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * S8: a host with a reachable and an unreachable address (as `localhost` = 127.0.0.1 + ::1 on the CI
 * runner, or IPv4 + broken IPv6 in the field). Dropped connections must not leave the client stuck on
 * the unreachable address, and no request may be transmitted twice by the HTTP client itself.
 */
class AgentApiAddressFallbackTest {
    private val server = MockWebServer()
    private val served = AtomicInteger()
    @Volatile private var drop = false

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                served.incrementAndGet()
                return if (drop) MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) else MockResponse().setResponseCode(500)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @AfterTest fun close() = server.shutdown()

    @Test fun recoversAfterDroppedConnectionsAndNeverRepeatsARequest() {
        val dual = object : Dns {
            override fun lookup(hostname: String) = listOf("127.0.0.1", "127.0.0.9").map { InetAddress.getByName(it) }
        }
        val api = OkHttpAgentApi({ "http://localhost:${server.port}" }, { "synthetic-token" },
            OkHttpAgentApi.defaultClient().newBuilder().dns(dual).build())
        fun send() = api.postBatch(WireBatchRequest(batchId = "b", deviceId = "d", vehicleId = "v", runId = "r", records = emptyList()))

        assertTrue(send() is ApiResult.HttpError)
        drop = true
        repeat(3) { assertTrue(send() is ApiResult.NetworkError) }
        assertEquals(4, served.get(), "each call reached the Server exactly once")
        drop = false
        assertTrue(send() is ApiResult.HttpError)
        assertEquals(5, served.get())
    }
}
