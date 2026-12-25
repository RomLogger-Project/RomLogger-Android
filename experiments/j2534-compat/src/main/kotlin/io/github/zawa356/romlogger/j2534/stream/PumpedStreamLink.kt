package io.github.zawa356.romlogger.j2534.stream

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [ByteStreamLink] over a connected stream pair whose input has no read timeout
 * (BluetoothSocket). A daemon thread moves the input into a [ByteQueue], and
 * [closeTransport] must end its blocked read, as BluetoothSocket.close does.
 *
 * [write] has no timeout of its own; [close] from another thread ends it.
 */
class PumpedStreamLink(
    override val kind: String,
    private val input: InputStream,
    private val output: OutputStream,
    receiveCapacity: Int = 64 * 1024,
    private val closeTransport: () -> Unit,
) : ByteStreamLink {
    private val queue = ByteQueue(receiveCapacity)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var broken: String? = null

    init {
        Thread(::pump, "link-pump-$kind").apply { isDaemon = true }.start()
    }

    private fun pump() {
        val buf = ByteArray(1024)
        val reason = try {
            var end: String? = null
            while (end == null) {
                val n = input.read(buf)
                if (n < 0) end = "$kind connection closed by the adapter"
                else if (!queue.offer(buf, n)) end = "$kind receive buffer overflow"
            }
            end
        } catch (e: Exception) {
            // Class name only: transport messages may contain an address.
            "$kind connection lost (${e.javaClass.simpleName})"
        }
        broken = reason
        queue.fail(reason)
    }

    override fun write(bytes: ByteArray) {
        if (closed.get()) throw IOException("link is closed")
        broken?.let { throw IOException(it) }
        try {
            output.write(bytes)
            output.flush()
        } catch (e: IOException) {
            val reason = "$kind write failed (${e.javaClass.simpleName})"
            broken = reason
            queue.fail(reason)
            throw IOException(if (closed.get()) "link is closed" else reason)
        }
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int = queue.read(buffer, timeoutMs)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        queue.close()
        try { closeTransport() } catch (_: Exception) {}
    }
}
