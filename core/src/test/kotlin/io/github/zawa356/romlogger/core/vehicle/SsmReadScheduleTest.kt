package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.model.RawObservation
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SsmReadScheduleTest {
    private fun p(id: String) = SsmParameterAddress.contiguous(id, 0x100, 1) { 0.0 }
    private fun ids(l: List<SsmParameterAddress>) = l.joinToString("") { it.parameterId }

    @Test fun slowValuesTakeTurnsAndFastOnesAreInEveryCycle() {
        val s = SsmReadSchedule(listOf(p("a"), p("X"), p("b"), p("Y")), setOf("X", "Y", "Z"))
        assertEquals("aXbY", ids(s.first))
        assertEquals(listOf("aXb", "abY", "ab", "ab"), s.turns.map(::ids))
        assertEquals(listOf("XY"), SsmReadSchedule(listOf(p("X"), p("Y")), setOf("X", "Y")).turns.map(::ids), "only slow ones: no turns")
        assertEquals(listOf("ab"), SsmReadSchedule(listOf(p("a"), p("b")), setOf("X")).turns.map(::ids))
    }

    @Test fun pauseGrowsOnFailuresAndShrinksWhenStable() {
        val pause = AdaptivePause()
        repeat(100) { pause.onCycle(failed = false) }
        assertEquals(0, pause.ms)
        val grown = List(6) { pause.onCycle(failed = true); pause.ms }
        assertEquals(listOf(50L, 100L, 200L, 400L, 800L, 800L), grown)
        repeat(AdaptivePause.STABLE_CYCLES - 1) { pause.onCycle(failed = false) }
        assertEquals(800, pause.ms)
        pause.onCycle(failed = false)
        assertEquals(400, pause.ms)
        repeat(4 * AdaptivePause.STABLE_CYCLES) { pause.onCycle(failed = false) }
        assertEquals(0, pause.ms)
    }

    private val catalog = mapOf(TestParams.rpm.parameterId to TestParams.rpm, TestParams.coolant.parameterId to TestParams.coolant)

    /** Virtual time stands still while the fake ECU answers, so the number of cycles is bounded by the 1 ms suspension only. */
    @Test fun fastestReadsAgainAtOnceAndASetRateIsKept() = runTest {
        suspend fun cycles(hz: Double): List<RawObservation> {
            val clock = ManualClock()
            val got = mutableListOf<RawObservation>()
            val src = SsmEcuSource({ FakeVehicleTransport(clock, echo = true).also { TestParams.fill(it) } }, catalog, backgroundScope, clock,
                SsmEcuSourceConfig(slowParameters = setOf(TestParams.coolant.parameterId)))
            src.start(AcquisitionRequest(catalog.keys.toList(), hz)) { got += it }
            runCurrent(); advanceTimeBy(1_000); runCurrent()
            src.stop()
            return got
        }
        val fast = cycles(AcquisitionRequest.FASTEST)
        assertTrue(fast.size > 500, "${fast.size}")
        assertEquals(2, fast[0].values.size, "everything at first")
        assertEquals(listOf(2, 1, 1, 1, 2), fast.subList(1, 6).map { it.values.size })
        assertTrue(fast.all { it.missing.isEmpty() }, "a value that is not due is not a missing one")
        val fixed = cycles(5.0)
        assertTrue(fixed.size in 4..7, "${fixed.size}")
        assertTrue(fixed.all { it.values.size == 2 })
    }
}
