package io.github.zawa356.romlogger.sync

import io.github.zawa356.romlogger.core.sync.SyncCycleResult
import io.github.zawa356.romlogger.core.sync.SyncPhase
import io.github.zawa356.romlogger.core.sync.SyncRunner
import io.github.zawa356.romlogger.core.sync.SyncStatus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private class FakeRunner(private val results: ArrayDeque<SyncCycleResult>, private val gate: CountDownLatch? = null) : SyncRunner {
    override val status: StateFlow<SyncStatus> = MutableStateFlow(SyncStatus(SyncPhase.IDLE))
    val active = AtomicInteger(0)
    val maxActive = AtomicInteger(0)
    val calls = AtomicInteger(0)
    val entered = CountDownLatch(1)
    override fun runOnce(): SyncCycleResult {
        val now = active.incrementAndGet()
        maxActive.accumulateAndGet(now) { a, b -> maxOf(a, b) }
        calls.incrementAndGet()
        entered.countDown()
        gate?.await(5, TimeUnit.SECONDS)
        Thread.sleep(5)
        active.decrementAndGet()
        return synchronized(results) { results.removeFirstOrNull() ?: SyncCycleResult.NOTHING_TO_DO }
    }
}

class SyncCoordinatorTest {
    private val pool = Executors.newFixedThreadPool(4).asCoroutineDispatcher()

    @Test fun skipsWhileAnotherCycleIsInFlight() = runBlocking {
        val gate = CountDownLatch(1)
        val runner = FakeRunner(ArrayDeque(listOf(SyncCycleResult.PROGRESS)), gate)
        val c = SyncCoordinator(pool)
        val first = async(pool) { c.runCycleIfIdle { runner } }
        runner.entered.await(5, TimeUnit.SECONDS)
        assertNull(c.runCycleIfIdle { runner })
        gate.countDown()
        assertEquals(SyncCycleResult.PROGRESS, first.await())
        assertEquals(1, runner.calls.get())
    }

    @Test fun concurrentCallersNeverOverlap() = runBlocking {
        val runner = FakeRunner(ArrayDeque(List(20) { SyncCycleResult.PROGRESS }))
        val c = SyncCoordinator(pool)
        (1..8).map { i -> async(pool) { if (i % 2 == 0) c.runCycle { runner } else c.runCycleIfIdle { runner } } }.awaitAll()
        assertEquals(1, runner.maxActive.get())
    }

    @Test fun drainStopsOnTerminalResult() = runBlocking {
        val runner = FakeRunner(ArrayDeque(listOf(SyncCycleResult.PROGRESS, SyncCycleResult.PROGRESS, SyncCycleResult.BACKING_OFF)))
        assertEquals(SyncCycleResult.BACKING_OFF, SyncCoordinator(pool).drain(60_000) { runner })
        assertEquals(3, runner.calls.get())
    }

    @Test fun drainRespectsBudget() = runBlocking {
        var now = 0L
        val runner = object : SyncRunner {
            override val status: StateFlow<SyncStatus> = MutableStateFlow(SyncStatus(SyncPhase.IDLE))
            var calls = 0
            override fun runOnce(): SyncCycleResult { calls++; now += 400; return SyncCycleResult.PROGRESS }
        }
        assertEquals(SyncCycleResult.PROGRESS, SyncCoordinator(pool, clock = { now }).drain(1_000) { runner })
        assertEquals(3, runner.calls)
    }
}
