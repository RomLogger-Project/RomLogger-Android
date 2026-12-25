package io.github.zawa356.romlogger.j2534.stream

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Bounded bridge from a callback or pump thread (BLE notifications, a socket reader) to the
 * blocking [ByteStreamLink.read] of one consumer.
 *
 * Bytes that do not fit are never dropped silently: an overflow is a permanent [fail], so the
 * reader gets the contiguous bytes received before it and then an [IOException]. The same
 * order applies to a lost connection. After [close] reads throw at once.
 */
class ByteQueue(capacity: Int) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val ring = ByteArray(capacity.also { require(it > 0) { "capacity must be positive" } })
    private var head = 0
    private var count = 0
    private var failure: String? = null
    private var closed = false

    /** Appends all of [bytes]. False when nothing was stored: closed, already failed, or overflow (which fails the queue). */
    fun offer(bytes: ByteArray, length: Int = bytes.size): Boolean = lock.withLock {
        require(length in 0..bytes.size) { "length" }
        if (closed || failure != null) return false
        if (length > ring.size - count) {
            failure = "receive buffer overflow (${ring.size} bytes): the reader is too slow"
            changed.signalAll()
            return false
        }
        val tail = (head + count) % ring.size
        val first = minOf(length, ring.size - tail)
        bytes.copyInto(ring, tail, 0, first)
        bytes.copyInto(ring, 0, first, length)
        count += length
        if (length > 0) changed.signalAll()
        true
    }

    /** Ends the stream with [reason] once the buffered bytes are read. Only the first reason counts. */
    fun fail(reason: String) = lock.withLock {
        if (failure == null) failure = reason
        changed.signalAll()
    }

    /** Discards everything; a blocked and every later [read] throws. */
    fun close() = lock.withLock {
        closed = true
        count = 0
        changed.signalAll()
    }

    /** Same result contract as [ByteStreamLink.read]; [timeoutMs] <= 0 only looks. */
    @Throws(IOException::class)
    fun read(buffer: ByteArray, timeoutMs: Int): Int {
        require(buffer.isNotEmpty()) { "empty buffer" }
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        lock.withLock {
            while (true) {
                if (closed) throw IOException("link is closed")
                if (count > 0) return take(buffer)
                failure?.let { throw IOException(it) }
                if (left <= 0) return 0
                left = try {
                    changed.awaitNanos(left)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("read interrupted")
                }
            }
        }
    }

    private fun take(buffer: ByteArray): Int {
        val n = minOf(count, buffer.size)
        val first = minOf(n, ring.size - head)
        ring.copyInto(buffer, 0, head, head + first)
        ring.copyInto(buffer, first, 0, n - first)
        head = (head + n) % ring.size
        count -= n
        return n
    }
}
