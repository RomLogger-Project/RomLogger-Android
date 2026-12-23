package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmRequests
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Continuous answers (0xA8 mode 0x01) and block reads (0xA0) against a synthetic ECU. Not verified on a vehicle. */
@OptIn(ExperimentalCoroutinesApi::class)
class SsmCycleReaderTest {
    private val clock = ManualClock()
    private val ecu = FakeVehicleTransport(clock, echo = true).also { e -> repeat(0x40) { e.putMemory(0x100 + it, it) } }
    private val reader = SsmReader(ecu, clock)
    private fun p(id: String, at: Int, bytes: Int = 1) = SsmParameterAddress.contiguous(id, at, bytes) { it.last().toDouble() }
    private val fast = listOf(p("a", 0x101), p("b", 0x110, 2))
    private val slow = listOf(p("S", 0x120), p("T", 0x122))
    private fun cycles(health: FastReadHealth? = FastReadHealth(), items: List<SsmParameterAddress> = fast + slow) =
        SsmCycleReader(reader, items, setOf("S", "T"), clock, health)
    private fun SsmPollResult.text() = values.joinToString(" ") { "${it.parameterId}=${it.value!!.toInt()}" } + missing.joinToString("") { " -${it.parameterId}" }
    private fun modes() = ecu.requests.map { (it[4].toInt() and 0xFF).toString(16) + ":" + it[5] }

    @Test fun fastItemsComeContinuouslyAndSlowOnesInBetween() {
        val c = cycles()
        assertEquals("a=1 b=17 S=32 T=34", c.next().text(), "everything first")
        val results = List(200) { c.next().text() }
        assertTrue(results.all { it == "a=1 b=17" || it == "S=32 T=34" }, results.toSet().toString())
        assertTrue(results.count { it.startsWith("S") } in 2..3, "about every 2 s in 6 s")
        // One request starts, one short read ends the answers, then the slow items: nothing else is sent.
        assertEquals(listOf("a8:0", "a8:1", "a8:0", "a8:0", "a8:1"), modes().take(5))
        assertNull(reader.stopContinuous())
        assertFalse(ecu.sendingContinuously)
    }

    @Test fun aStopTheEcuMissedIsRepeatedAndLateAnswersAreNotMistaken() {
        reader.startContinuous(fast); repeat(3) { reader.nextContinuous() }
        ecu.ignoredWhileContinuous = 1
        assertNull(reader.stopContinuous())
        assertFalse(ecu.sendingContinuously)
        assertEquals("S=32", reader.poll(reader.plan(listOf(p("S", 0x120)))).text())
    }

    @Test fun oneAddressIsStoppedWithARequestOfAnotherLength() {
        reader.startContinuous(listOf(p("a", 0x101)))
        reader.nextContinuous()
        assertNull(reader.stopContinuous())
        assertContentEquals(SsmRequests.readAddresses(listOf(0x101, 0x101)).toBytes(), ecu.requests.last())
    }

    @Test fun anEcuLeftAnsweringIsQuietAfterTheInit() {
        reader.startContinuous(fast)
        val again = SsmReader(ecu, clock) // the app was restarted
        ecu.read(ByteArray(0), 0)
        assertTrue(again.init() is io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome.Ok)
        assertFalse(ecu.sendingContinuously)
    }

    @Test fun withoutContinuousAnswersItGoesBackToSingleReads() {
        ecu.supportsContinuous = false
        val c = cycles()
        val r = List(20) { c.next() }
        assertEquals(3, r.count { it.errors.isNotEmpty() })
        assertFalse(c.continuous)
        assertTrue(r.takeLast(8).all { it.errors.isEmpty() })
        assertEquals("a8:0", modes().last())
    }

    @Test fun damagedAnswersAreReportedMissingAndEndContinuousReading() {
        ecu.continuousFilter = { n, b -> if (n % 5 == 4) b.copyOf(b.size - 2) else b }
        val c = cycles()
        val r = List(60) { c.next() }
        assertTrue(r.all { it.values.isNotEmpty() || it.missing.isNotEmpty() })
        assertEquals(3, r.count { it.errors.isNotEmpty() })
        assertFalse(ecu.sendingContinuously)
        assertFalse(c.continuous)
    }

    @Test fun blocksAreUsedOnlyWhereTheySaveTime() {
        fun split(vararg items: SsmParameterAddress) = SsmBlockReads.split(items.toList()).let { (b, s) ->
            b.map { r -> r.joinToString("") { it.parameterId } } to s.joinToString("") { it.parameterId } }
        assertEquals(listOf("f") to "", split(p("f", 0x100, 4)), "one float alone")
        assertEquals(emptyList<String>() to "fa", split(p("f", 0x100, 4), p("a", 0x120)), "a second request costs more")
        assertEquals(listOf("fg") to "a", split(p("g", 0x104, 4), p("a", 0x120), p("f", 0x100, 4)))
        assertEquals(emptyList<String>() to "a", split(p("a", 0x100)))
    }

    @Test fun blockReadsGiveTheSameValuesAndAreGivenUpWhenUnanswered() {
        val floats = listOf(p("f", 0x100, 4), p("a", 0x120), p("g", 0x104, 4))
        assertEquals("f=3 g=7 a=32", reader.poll(reader.plan(floats, blockReads = true)).text())
        assertTrue(modes().contains("a0:0"))
        ecu.supportsBlock = false; ecu.supportsContinuous = false
        val c = cycles(items = floats)
        val r = List(20) { c.next() }
        assertTrue(r.takeLast(5).all { it.errors.isEmpty() && it.values.size == 3 })
    }

    @Test fun theSourceStopsTheEcuBeforeItClosesTheLink() = runTest {
        val items = (fast + slow).associateBy { it.parameterId }
        val got = mutableListOf<RawObservation>()
        val src = SsmEcuSource({ ecu }, items, backgroundScope, clock, SsmEcuSourceConfig(slowParameters = setOf("S", "T"), fastReads = true))
        src.start(AcquisitionRequest(items.keys.toList(), AcquisitionRequest.FASTEST)) { got += it }
        runCurrent(); advanceTimeBy(300); runCurrent()
        assertTrue(ecu.sendingContinuously)
        assertEquals(SourceStatus.RUNNING to SsmEcuSource.CONTINUOUS, src.state.value.let { it.status to it.detail })
        src.stop(); runCurrent()
        assertFalse(ecu.sendingContinuously)
        assertTrue(ecu.closed)
        assertTrue(got.size > 200 && got.all { it.missing.isEmpty() }, "${got.size}")
    }

    @Test fun aSetRateNeverReadsContinuously() = runTest {
        val items = fast.associateBy { it.parameterId }
        val src = SsmEcuSource({ ecu }, items, backgroundScope, clock, SsmEcuSourceConfig(fastReads = true))
        src.start(AcquisitionRequest(items.keys.toList(), 5.0)) { }
        runCurrent(); advanceTimeBy(2_000); runCurrent()
        src.stop()
        assertTrue(modes().none { it == "a8:1" })
    }
}
