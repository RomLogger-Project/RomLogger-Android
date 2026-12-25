package io.github.zawa356.romlogger.j2534.stream

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

internal const val WAIT_S = 5L

internal fun ascii(s: String): ByteArray = s.toByteArray(Charsets.US_ASCII)

/** Reads until [n] bytes arrived (each read waits at most a few seconds). */
internal fun ByteStreamLink.readExactly(n: Int, chunk: Int = 7): String {
    val out = StringBuilder()
    val buf = ByteArray(chunk)
    while (out.length < n) {
        val r = read(buf, 3_000)
        assertTrue(r > 0, "no data after ${out.length} of $n bytes")
        out.append(String(buf, 0, r, Charsets.US_ASCII))
    }
    return out.toString()
}

/** Starts [action] on a thread and returns once that thread is blocked (or already finished). */
internal fun <T> inBackground(action: () -> T): CompletableFuture<T> {
    val f = CompletableFuture<T>()
    val t = Thread {
        try { f.complete(action()) } catch (e: Throwable) { f.completeExceptionally(e) }
    }
    t.isDaemon = true
    t.start()
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
    val blocked = setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING, Thread.State.BLOCKED)
    // A socket read stays RUNNABLE, so give up after a short grace period.
    val grace = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100)
    while (System.nanoTime() < minOf(end, grace) && !f.isDone && t.state !in blocked) Thread.sleep(1)
    return f
}

internal fun assertIoFailure(f: CompletableFuture<*>): IOException {
    val e = assertFailsWith<ExecutionException> { f.get(WAIT_S, TimeUnit.SECONDS) }
    assertTrue(e.cause is IOException, "expected IOException, got ${e.cause}")
    return e.cause as IOException
}
