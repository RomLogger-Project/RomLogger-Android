package io.github.zawa356.romlogger.core.sync

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * One line per finished request, to tell a slow uplink (`sent`) from a slow Server or downlink
 * (`answered`) and from time spent on the device (the gap to the next line). Never the host, an ID,
 * a token or a body: the endpoint is the last lower-case word of the path.
 *
 * Example: `POST batches 200 bytes=6321 gzip raw=63210 sent=812ms answered=1105ms end=1108ms`
 * (`gzip raw=` only for a compressed body: its size before compression).
 */
class RequestTimingLog(
    private val nanoTime: () -> Long = System::nanoTime,
    private val log: (String) -> Unit,
) : EventListener.Factory {
    override fun create(call: Call): EventListener = Listener(call)

    private inner class Listener(call: Call) : EventListener() {
        private val start = nanoTime()
        private val name = call.request().method + " " + (call.request().url.pathSegments.lastOrNull(WORD::matches) ?: "other")
        private val raw = call.request().tag(UncompressedSize::class.java)?.bytes
        private var connected = false
        private var bytes = 0L
        private var sentMs: Long? = null
        private var answeredMs: Long? = null
        private var code: Int? = null

        private fun ms() = (nanoTime() - start) / 1_000_000

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) { connected = true }
        override fun requestHeadersEnd(call: Call, request: Request) { sentMs = ms() }
        override fun requestBodyEnd(call: Call, byteCount: Long) { bytes = byteCount; sentMs = ms() }
        override fun responseHeadersEnd(call: Call, response: Response) { code = response.code; answeredMs = ms() }
        override fun callEnd(call: Call) = write("${code ?: "-"}")
        override fun callFailed(call: Call, ioe: IOException) = write("failed:${ioe.javaClass.simpleName}")

        private fun write(result: String) = log(
            listOfNotNull(name, result, "connect".takeIf { connected }, "bytes=$bytes", raw?.let { "gzip raw=$it" },
                sentMs?.let { "sent=${it}ms" }, answeredMs?.let { "answered=${it}ms" }, "end=${ms()}ms").joinToString(" "),
        )
    }

    private companion object {
        val WORD = Regex("[a-z][a-z_-]*")
    }
}

/** Request tag: the size of a compressed body before compression. */
internal class UncompressedSize(val bytes: Int)
