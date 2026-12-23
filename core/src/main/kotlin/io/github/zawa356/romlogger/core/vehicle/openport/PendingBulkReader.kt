package io.github.zawa356.romlogger.core.vehicle.openport

import io.github.zawa356.romlogger.core.util.Clock

/** One bulk IN request at a time that stays with the USB driver until it completes (Android: UsbRequest). */
interface PendingBulkPipe : AutoCloseable {
    /** Hands the request to the driver; false when that failed. */
    fun queue(): Boolean

    /** The bytes of the completed request (empty: it completed without data), or null while it is still pending. */
    fun await(timeoutMs: Int): ByteArray?
}

/**
 * [UsbBulkIo.bulkIn] over a request that outlives the caller's timeout. A synchronous `bulkTransfer`
 * withdraws its request at every timeout, and the kernel discards whatever that request had already
 * received, so a reply arriving around the end of a read slice could vanish. Here a timeout only
 * stops the waiting; the data is returned by the next read.
 */
class PendingBulkReader(
    private val pipe: PendingBulkPipe,
    private val clock: Clock,
    private val stillAttached: () -> Boolean,
) {
    private var pending = false
    private var failures = 0

    /** Bytes read, 0 on timeout, -1 when the device is gone. [buffer] must hold one request. */
    fun read(buffer: ByteArray, timeoutMs: Int): Int {
        val t0 = clock.nowMs()
        if (!pending) pending = pipe.queue()
        val data = if (pending) pipe.await(timeoutMs) else null
        if (data != null) pending = false
        if (data != null && data.isNotEmpty()) {
            failures = 0
            data.copyInto(buffer)
            return data.size
        }
        if (!stillAttached()) return -1
        // Not queued, completed empty, or a wait that ended well before its time: an endpoint error if it repeats.
        val failed = !pending || clock.nowMs() - t0 < timeoutMs / 2
        failures = if (failed) failures + 1 else 0
        return if (failures >= MAX_FAILURES) -1 else 0
    }

    private companion object {
        const val MAX_FAILURES = 3
    }
}
