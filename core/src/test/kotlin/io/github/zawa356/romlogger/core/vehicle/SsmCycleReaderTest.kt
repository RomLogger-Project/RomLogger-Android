package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmModule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Continuous answers (0xA8 mode 0x01) and block reads (0xA0) against a synthetic ECU. The app was not tried on a vehicle. */
@OptIn(ExperimentalCoroutinesApi::class)
class SsmCycleReaderTest {
    private val clock = ManualClock()
    private val ecu = FakeVehicleTransport(clock, echo = true).also { e -> repeat(0x40) { e.putMemory(0x100 + it, it); e.putMemory(RAM + it, it) } }
    private val reader = SsmReader(ecu, clock)
    private fun p(id: String, at: Int, bytes: Int = 1) = SsmParameterAddress.contiguous(id, at, bytes) { it.last().toDouble() }
    private val fast = listOf(p("a", 0x101), p("b", 0x110, 2))
    private val slow = listOf(p("S", 0x120), p("T", 0x122))
    private fun cycles(health: FastReadHealth? = FastReadHealth(), items: List<SsmParameterAddress> = fast + slow) =
        SsmCycleReader(reader, items, setOf("S", "T"), health)
    private fun SsmPollResult.text() = values.joinToString(" ") { "${it.parameterId}=${it.value!!.toInt()}" } + missing.joinToString("") { " -${it.parameterId}" }
    private fun modes() = ecu.requests.map { (it[4].toInt() and 0xFF).toString(16) + ":" + it[5] }

    @Test fun everythingComesContinuouslyAfterOneRequest() {
        val c = cycles()
        val results = List(200) { c.next().text() }
        assertEquals(setOf("a=1 b=17 S=32 T=34"), results.toSet())
        assertEquals(listOf("a8:1"), modes())
        assertNull(reader.stopContinuous())
        assertFalse(ecu.sendingContinuously)
        assertEquals("S=32", reader.poll(reader.plan(listOf(p("S", 0x120)))).text(), "single reads work again")
    }

    /** The ECU does not answer the request that interrupts it, and its last answer is cut off. */
    @Test fun theUnansweredStopIsNoFailureAndCostsOnlyTheQuietTime() {
        reader.startContinuous(fast); repeat(3) { reader.nextContinuous() }
        val t0 = clock.now
        assertNull(reader.stopContinuous())
        assertTrue(clock.now - t0 in 700..800, "${clock.now - t0} ms")
        assertEquals(2, ecu.requests.size)
    }

    /** Seen on the car: 16 to 20 bytes of the broken-off answer came about 500 ms after the stop. */
    @Test fun aCutAnswerArrivingLateIsNeitherAFailureNorPartOfTheNextAnswer() {
        ecu.cutAnswerAfterMs = 500
        reader.startContinuous(fast + slow); repeat(3) { reader.nextContinuous() }
        val t0 = clock.now
        assertNull(reader.stopContinuous())
        assertTrue(clock.now - t0 in 700..900, "${clock.now - t0} ms")
        ecu.putMemory(0x101, 9)
        val c = cycles()
        assertEquals(setOf("a=9 b=17 S=32 T=34"), List(50) { c.next() }.map { it.text() }.toSet(), "continuous again")
        assertNull(reader.stopContinuous())
        assertEquals("a=9", reader.poll(reader.plan(listOf(p("a", 0x101)))).text())
    }

    private fun gear(id: String, at: Int) = SsmParameterAddress(id, listOf(at), 1, { it[0].toDouble() }, SsmModule.TRANSMISSION)

    @Test fun theTransmissionIsReadWithRequestsOfItsOwn() {
        ecu.tcu = FakeVehicleTransport().also { it.putMemory(0x101, 77) }
        val c = cycles(items = fast + gear("G", 0x101))
        assertEquals(setOf("a=1 b=17 G=77"), List(20) { c.next().text() }.toSet(), "the same address in both units")
        assertFalse(c.continuous)
        assertEquals(setOf(0x10, 0x18), ecu.requests.map { it[1].toInt() }.toSet())
    }

    @Test fun aSilentTransmissionNeverDisturbsTheEngineItems() {
        ecu.tcu = FakeVehicleTransport()
        val c = cycles(items = fast + gear("G", 0x101))
        c.next(); ecu.tcu = null
        val rest = List(30) { c.next() }
        assertTrue(rest.all { it.values.map { v -> v.value } == listOf(1.0, 17.0) && it.errors.isEmpty() && it.missing.single().parameterId == "G" })
        assertEquals(SsmMissingReasons.TCU_NO_RESPONSE, rest.last().missing.single().reason)
        assertTrue(c.continuous, "back to continuous answers")
        assertEquals(4, ecu.requests.count { it[1].toInt() == 0x18 }, "one answered, three not")
    }

    @Test fun anEcuThatIgnoresLongRequestsIsAskedForLess() {
        repeat(0x40) { ecu.putMemory(0x1000 + it * 2, it) }
        ecu.silentWhen = { (it.size - 7) / 3 > 35 }
        val c = SsmCycleReader(reader, List(64) { p("i$it", 0x1000 + it * 2) }, emptySet(), null)
        val results = List(6) { c.next() }
        assertEquals(listOf(24, 24, 64, 64, 64, 64), results.map { it.values.size })
        assertEquals(63.0, results.last().values.last().value)
    }

    /** The owner's car: 43 addresses in one request are answered, 44 never, and nothing reports an error. */
    private fun ignoresFrom44() { ecu.silentWhen = { it[4].toInt() and 0xFF == 0xA8 && (it.size - 7) / 3 >= 44 } }

    @Test fun fortyAddressesComeContinuously() {
        ignoresFrom44()
        val c = cycles(items = List(40) { p("p$it", 0x100 + it) })
        repeat(5) { assertEquals(emptyList(), c.next().missing) }
        assertTrue(c.continuous)
        assertEquals(1, ecu.requests.size)
    }

    private fun float(id: String, at: Int, little: Boolean = false) = SsmParameterAddress(id, List(4) { at + it }, 4,
        { b -> Float.fromBits((if (little) b.reversedArray() else b).fold(0) { a, x -> (a shl 8) or (x.toInt() and 0xFF) }).toDouble() },
        SsmModule.ENGINE, lowByte = if (little) 0 else 3)

    private fun putFloat(at: Int, v: Float, little: Boolean = false) = repeat(4) { i ->
        ecu.putMemory(at + i, (v.toRawBits() ushr (8 * if (little) i else 3 - i)) and 0xFF)
    }

    /** Test drive 2026-12-23: 13 floats and 2 bytes (54 addresses) fell from 10 to 2.7 cycles per second. */
    @Test fun floatsLoseTheirLowestByteWhereThatKeepsTheAnswersContinuous() {
        ignoresFrom44()
        val v = List(12) { 0.8125f + 13.37f * it }
        val items = List(12) { i -> putFloat(0x400 + 8 * i, v[i], little = i % 2 == 1); float("f$i", 0x400 + 8 * i, little = i % 2 == 1) } + p("a", 0x101)
        val c = cycles(items = items) // 49 addresses, 37 without the low bytes
        repeat(5) {
            val r = c.next()
            assertEquals(items.map { it.parameterId }, r.values.map { it.parameterId })
            r.values.take(12).forEachIndexed { i, x -> assertEquals(v[i].toDouble(), x.value!!, v[i] * 3.1e-5) }
        }
        assertTrue(c.continuous)
        assertEquals(1, ecu.requests.size)
        assertEquals(9, c.shortened, "only as many as needed")
    }

    @Test fun floatsAreReadWholeWhereShorteningDoesNotHelpOrIsNotNeeded() {
        repeat(20) { putFloat(0x400 + 8 * it, 0.1f) }
        for (n in listOf(10, 14)) {
            val c = cycles(items = List(n) { float("f$it", 0x400 + 8 * it) })
            assertEquals(setOf<Double?>(0.1f.toDouble()), c.next().values.map { it.value }.toSet(), "$n")
            assertEquals(n == 10, c.continuous)
            assertEquals(0, c.shortened)
            reader.stopContinuous()
        }
    }

    @Test fun moreThanFortyAreSplitFromTheStartAndNothingIsEverMissing() {
        ignoresFrom44()
        // Every other address: no block reads.
        repeat(64) { ecu.putMemory(0x200 + 2 * it, it) }
        for (n in listOf(41, 44, 64)) {
            ecu.requests.clear()
            val c = cycles(items = List(n) { p("p$it", 0x200 + 2 * it) })
            repeat(6) { i ->
                val r = c.next()
                assertEquals(emptyList(), r.missing, "$n items, cycle $i")
                assertEquals(n, r.values.size)
            }
            assertFalse(c.continuous)
            assertTrue(ecu.requests.all { (it.size - 7) / 3 <= 40 })
            assertEquals(12, ecu.requests.size, "two requests per cycle")
        }
    }

    @Test fun aStopTheEcuMissedIsRepeated() {
        reader.startContinuous(fast); repeat(3) { reader.nextContinuous() }
        ecu.ignoredWhileContinuous = 1
        assertNull(reader.stopContinuous())
        assertFalse(ecu.sendingContinuously)
        ecu.ignoredWhileContinuous = 100
        reader.startContinuous(fast)
        assertTrue(reader.stopContinuous() != null, "never quiet")
        assertTrue(reader.continuousRead)
    }

    @Test fun anEcuLeftAnsweringIsQuietAfterTheInit() {
        reader.startContinuous(fast)
        val again = SsmReader(ecu, clock) // the app was restarted
        ecu.read(ByteArray(0), 0)
        assertTrue(again.init() is io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome.Failed, "swallowed by the interruption")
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
        assertEquals(listOf("f") to "", split(p("f", RAM, 4)), "one float alone")
        assertEquals(emptyList<String>() to "fa", split(p("f", RAM, 4), p("a", RAM + 0x20)), "a second request costs more")
        assertEquals(listOf("fg") to "a", split(p("g", RAM + 4, 4), p("a", 0x120), p("f", RAM, 4)))
        assertEquals(emptyList<String>() to "a", split(p("a", RAM)))
    }

    /**
     * Drive of 2026-12-24: 32 items did not fit one request, and 0x0D to 0x15 were read as a block whenever the
     * intake air temperature closed the gap. The ECU filled that answer with FF: 255 km/h, throttle 100 %, 215 C.
     */
    @Test fun theLoggerAddressesOfTheEcuAreNeverReadAsABlock() {
        repeat(9) { ecu.putMemory(0x0D + it, it + 1) }
        repeat(34) { ecu.putMemory(0x200 + 2 * it, it) }
        val run = List(9) { p("r$it", 0x0D + it) }
        val c = cycles(items = run + List(34) { p("p$it", 0x200 + 2 * it) }) // 43 addresses
        repeat(6) { assertEquals(List(9) { i -> i + 1.0 }, c.next().values.filter { it.parameterId.startsWith("r") }.map { it.value }) }
        assertFalse(c.continuous)
        assertTrue(modes().none { it.startsWith("a0") })
    }

    @Test fun blockReadsGiveTheSameValuesAndAreGivenUpWhenUnanswered() {
        val floats = listOf(p("f", RAM, 4), p("a", 0x120), p("g", RAM + 4, 4))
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

    /** One new synthetic ECU per link, as after unplugging the adapter; [block] gets the source and the links so far. */
    private fun links(items: List<SsmParameterAddress>, setUp: (FakeVehicleTransport) -> Unit = {}, block: suspend TestScope.(SsmEcuSource, List<FakeVehicleTransport>) -> Unit) = runTest {
        val all = mutableListOf<FakeVehicleTransport>()
        val src = SsmEcuSource({
            FakeVehicleTransport(clock).also { e -> repeat(0x40) { e.putMemory(0x100 + it, it); e.putMemory(RAM + it, it) }; setUp(e); all += e }
        }, items.associateBy { it.parameterId }, backgroundScope, clock, SsmEcuSourceConfig(fastReads = true))
        src.start(AcquisitionRequest(items.map { it.parameterId }, AcquisitionRequest.FASTEST)) { }
        runCurrent()
        block(src, all)
        src.stop()
    }

    private fun TestScope.run(ms: Long) { advanceTimeBy(ms); runCurrent() }

    /** rc.9 on the car, 2026-12-26: after the adapter was pulled out and put back, 20 Hz had become 7 Hz for good. */
    @Test fun afterUnpluggingTheEcuIsReadContinuouslyAgain() = links(fast) { src, all ->
        repeat(5) { n ->
            run(300)
            assertEquals(n + 1, all.size)
            assertTrue(all.last().sendingContinuously, "link ${n + 1}")
            assertEquals(SsmEcuSource.CONTINUOUS, src.state.value.detail)
            all.last().unplugged = true
            run(10_000)
        }
    }

    /** Ignition off: the adapter stays, the ECU says nothing until the next link. */
    @Test fun afterTheEcuWasSwitchedOffItIsReadContinuouslyAgain() = links(fast) { src, all ->
        repeat(5) { n ->
            run(300)
            assertTrue(all.last().sendingContinuously, "link ${n + 1}")
            all.last().silentWhen = { true }
            all.last().continuousFilter = { _, _ -> ByteArray(0) }
            run(10_000)
        }
        assertEquals(SsmEcuSource.CONTINUOUS, src.state.value.detail)
    }

    @Test fun afterUnpluggingBlocksAreReadAgain() = links(List(48) { p("p$it", 0x200 + 2 * it) } + List(3) { p("f$it", RAM + 4 * it, 4) }) { _, all ->
        repeat(4) { n ->
            run(500)
            assertTrue(all.last().requests.takeLast(4).any { it[4] == 0xA0.toByte() }, "link ${n + 1}")
            all.last().unplugged = true
            run(10_000)
        }
    }

    @Test fun anEcuThatDiesOfAContinuousRequestIsReadSinglyAfterThreeLinks() = links(fast, { e ->
        var dead = false
        e.supportsContinuous = false
        e.silentWhen = { r -> dead = dead || r[4] == 0xA8.toByte() && r[5].toInt() == 1; dead }
    }) { src, all ->
        run(30_000)
        assertEquals(4, all.size)
        assertEquals(SourceStatus.RUNNING to SsmEcuSource.CONTINUOUS_GIVEN_UP, src.state.value.let { it.status to it.detail })
    }

    @Test fun whatTheEcuCannotDoIsNotTriedAgainAfterUnplugging() = links(fast, { it.supportsContinuous = false }) { src, all ->
        run(2_500)
        assertEquals(SsmEcuSource.CONTINUOUS_GIVEN_UP, src.state.value.detail)
        all.last().unplugged = true
        run(10_000)
        assertEquals(2, all.size)
        assertTrue(all.last().requests.none { it[4] == 0xA8.toByte() && it[5].toInt() == 1 })
        assertEquals(SsmEcuSource.CONTINUOUS_GIVEN_UP, src.state.value.detail)
    }

    private companion object {
        /** Real memory, where the items of one ROM version are. */
        const val RAM = 0xFF1000
    }
}
