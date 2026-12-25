package io.github.zawa356.romlogger.j2534.stream

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounds a blocking call that has no timeout of its own but can be ended from another thread
 * (BluetoothSocket.connect is ended by BluetoothSocket.close).
 */
object Deadline {
    private const val RUNNING = 0
    private const val FINISHED = 1
    private const val EXPIRED = 2

    /**
     * Runs [block] on the calling thread; after [timeoutMs] a helper thread calls [abort].
     * Exactly one side wins: when the deadline came first this throws [IOException] even if
     * [block] returned, because the aborted resource is no longer usable. When [block] came
     * first, [abort] is never called.
     */
    @Throws(IOException::class)
    fun <T> run(timeoutMs: Long, what: String, abort: () -> Unit, block: () -> T): T {
        val state = AtomicInteger(RUNNING)
        val done = CountDownLatch(1)
        val timer = Thread({
            val finished = try {
                done.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                false
            }
            if (!finished && state.compareAndSet(RUNNING, EXPIRED)) {
                try { abort() } catch (_: Exception) {}
            }
        }, "link-deadline")
        timer.isDaemon = true
        timer.start()
        val result = try {
            block()
        } catch (e: Exception) {
            if (!state.compareAndSet(RUNNING, FINISHED)) throw IOException("$what timed out after $timeoutMs ms")
            throw e
        } finally {
            done.countDown()
        }
        if (state.get() == EXPIRED || !state.compareAndSet(RUNNING, FINISHED)) {
            throw IOException("$what timed out after $timeoutMs ms")
        }
        return result
    }
}
