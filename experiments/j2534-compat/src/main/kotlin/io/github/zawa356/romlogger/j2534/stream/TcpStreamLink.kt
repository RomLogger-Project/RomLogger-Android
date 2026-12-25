package io.github.zawa356.romlogger.j2534.stream

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TCP client for Wi-Fi adapters. They commonly act as an access point with a fixed address
 * (192.168.0.10:35000 is widely quoted), but nothing is assumed here: the caller names both.
 *
 * Name resolution is not covered by the connect timeout, so pass a literal address. [write]
 * has no timeout; it can only block when the peer stops reading, and [close] ends it.
 */
class TcpStreamLink private constructor(private val socket: Socket) : ByteStreamLink {
    override val kind: String = "tcp"

    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private val closed = AtomicBoolean(false)

    @Volatile
    private var broken: String? = null

    override fun write(bytes: ByteArray) {
        checkUsable()
        try {
            output.write(bytes)
        } catch (e: IOException) {
            throw lost(e)
        }
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        require(buffer.isNotEmpty()) { "empty buffer" }
        checkUsable()
        val n = try {
            // soTimeout 0 means "forever", so a poll waits 1 ms.
            socket.soTimeout = maxOf(1, timeoutMs)
            input.read(buffer)
        } catch (_: SocketTimeoutException) {
            checkUsable()
            return 0
        } catch (e: IOException) {
            throw lost(e)
        }
        if (n < 0) {
            broken = "tcp connection closed by the adapter"
            checkUsable()
        }
        return n
    }

    private fun checkUsable() {
        if (closed.get()) throw IOException("link is closed")
        broken?.let { throw IOException(it) }
    }

    private fun lost(e: IOException): IOException {
        if (closed.get()) return IOException("link is closed")
        val reason = "tcp connection lost (${e.javaClass.simpleName})"
        broken = reason
        return IOException(reason)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try { socket.close() } catch (_: IOException) {}
    }

    companion object {
        @JvmStatic
        @Throws(IOException::class)
        fun connect(host: String, port: Int, connectTimeoutMs: Int = 5_000): TcpStreamLink {
            require(connectTimeoutMs > 0) { "connectTimeoutMs must be positive" }
            val s = Socket()
            try {
                s.tcpNoDelay = true // short commands, one reply each
                s.connect(InetSocketAddress(host, port), connectTimeoutMs)
                return TcpStreamLink(s)
            } catch (e: IOException) {
                try { s.close() } catch (_: IOException) {}
                throw IOException("tcp connect failed (${e.javaClass.simpleName})")
            }
        }
    }
}
