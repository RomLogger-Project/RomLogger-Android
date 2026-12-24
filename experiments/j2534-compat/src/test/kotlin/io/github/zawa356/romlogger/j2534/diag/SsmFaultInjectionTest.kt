package io.github.zawa356.romlogger.j2534.diag

import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.device.BackendFactory
import io.github.zawa356.romlogger.j2534.device.PassThruDevice
import io.github.zawa356.romlogger.j2534.kline.VirtualClock
import io.github.zawa356.romlogger.j2534.kline.VirtualKLineBackend
import io.github.zawa356.romlogger.j2534.kline.VirtualSsmEcu
import io.github.zawa356.romlogger.j2534.kline.VirtualSsmEcu.Fault
import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.ssm.SsmOverJ2534
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val RPM = SsmParameterAddress.contiguous("rpm", 0x100, 2) { b -> (((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)) / 4.0 }
private val COOLANT = SsmParameterAddress.contiguous("coolant", 0x102, 1) { b -> (b[0].toInt() and 0xFF) - 40.0 }
private val THROTTLE = SsmParameterAddress.contiguous("throttle", 0x103, 1) { b -> (b[0].toInt() and 0xFF) / 2.55 }
private val GHOST = SsmParameterAddress.contiguous("ghost", 0x7777, 1) { b -> b[0].toDouble() }
private val UNDECODABLE = SsmParameterAddress.contiguous("nan", 0x201, 1) { null }

/**
 * Synthetic fault injection on the SSM path. The exact reason assertions run on the product
 * `SsmReader` (unchanged core) over the virtual ECU; the SSM-over-J2534 client is only
 * checked for the invariants that must hold however its synchronisation handling evolves.
 */
class SsmFaultInjectionTest {
    private val clock = VirtualClock()
    private val ecu = VirtualSsmEcu()
    private val rpm = ssmKey("rpm")
    private val coolant = ssmKey("coolant")
    private val throttle = ssmKey("throttle")
    private val ghost = ssmKey("ghost")
    private val nan = ssmKey("nan")
    private val truth = mapOf(rpm to 2000.0, coolant to 85.0, throttle to 20.0)
    private val idOf: (ParameterKey) -> String = { it.name }

    // ---- product SsmReader: two requests per cycle ([rpm] and [coolant, throttle]) ------------

    private val reader = SsmReader(ecu.vehicleTransport(), clock, maxAddressesPerRequest = 2)
    private val tracker = SupportTracker()

    private fun productCycle(params: List<SsmParameterAddress> = listOf(RPM, COOLANT, THROTTLE), keys: List<ParameterKey> = listOf(rpm, coolant, throttle)): CycleReport {
        val samples = OutcomeClassifier.ssmProductCycle(reader.poll(reader.plan(params)), keys, idOf, synthetic = true)
        return tracker.observe(samples, clock.nowMs()).also { assertNoFabrication(it.samples, truth) }
    }

    /** Fault on the first request of the cycle; the second request must be unaffected (partial failure). */
    private fun firstRequestFault(fault: Fault): CycleReport {
        ecu.inject(fault)
        return productCycle().also {
            assertEquals(85.0, it.samples.of(coolant).valueOrNull)
            assertEquals(20.0, it.samples.of(throttle).valueOrNull!!, 0.01)
        }
    }

    @Test fun `timeout, checksum, wrong length and unrelated response are different reasons`() {
        assertEquals(3, productCycle().diagnostics.values)
        val silent = firstRequestFault(Fault.NO_REPLY)
        assertEquals(MissingReason.TIMEOUT, silent.samples.reasonOf(rpm))
        assertEquals(LinkState.UP, silent.diagnostics.linkState)
        val checksum = firstRequestFault(Fault.BAD_CHECKSUM)
        assertEquals(MissingReason.MALFORMED_FRAME, checksum.samples.reasonOf(rpm))
        assertEquals(LinkState.DEGRADED, checksum.diagnostics.linkState)
        assertEquals(MissingReason.MALFORMED_FRAME, firstRequestFault(Fault.WRONG_LENGTH).samples.reasonOf(rpm))
        assertEquals(MissingReason.UNEXPECTED_RESPONSE, firstRequestFault(Fault.UNEXPECTED_CODE).samples.reasonOf(rpm))
        // After all those faults a clean cycle reads current values again.
        ecu.poke(0x102, 130)
        val clean = tracker.observe(OutcomeClassifier.ssmProductCycle(reader.poll(reader.plan(listOf(RPM, COOLANT))), listOf(rpm, coolant), idOf, true), clock.nowMs())
        assertEquals(90.0, clean.samples.of(coolant).valueOrNull)
        assertEquals(2000.0, clean.samples.of(rpm).valueOrNull)
    }

    @Test fun `value conversion error is not a communication error`() {
        val r = productCycle(listOf(RPM, UNDECODABLE), listOf(rpm, nan))
        assertEquals(2000.0, r.samples.of(rpm).valueOrNull)
        assertEquals(MissingReason.DECODE_FAILED, r.samples.reasonOf(nan))
        assertEquals(LinkState.UP, r.diagnostics.linkState)
    }

    @Test fun `link drop mid-cycle - first request read, the rest LINK_DOWN`() {
        ecu.inject(Fault.SPLIT_DELIVERY, Fault.DISCONNECT) // first request answered normally, link drops on the second
        val r = productCycle()
        assertEquals(2000.0, r.samples.of(rpm).valueOrNull)
        assertEquals(MissingReason.LINK_DOWN, r.samples.reasonOf(coolant))
        assertEquals(MissingReason.LINK_DOWN, r.samples.reasonOf(throttle))
        assertEquals(LinkState.DOWN, r.diagnostics.linkState)
        // Still down in the next cycle: every parameter, including the one that had a value.
        val next = productCycle()
        assertTrue(next.samples.all { it.missingReasonOrNull == MissingReason.LINK_DOWN })
    }

    @Test fun `silent address on the product reader - possibly unsupported after repeats, never ECU-declared`() {
        // [rpm] answers, [ghost] is an address the virtual ECU ignores (silence).
        val keys = listOf(rpm, ghost)
        fun cycle(): CycleReport = productCycle(listOf(RPM, GHOST), keys).also { clock.advance(1_000) }
        assertEquals(MissingReason.TIMEOUT, cycle().samples.reasonOf(ghost))
        assertEquals(MissingReason.TIMEOUT, cycle().samples.reasonOf(ghost))
        assertEquals(MissingReason.POSSIBLY_UNSUPPORTED, cycle().samples.reasonOf(ghost))
        // The ECU as a whole going quiet is not held against single parameters.
        ecu.inject(Fault.NO_REPLY)
        assertEquals(MissingReason.TIMEOUT, productCycle(listOf(RPM, GHOST), keys).samples.reasonOf(rpm))
    }

    // ---- adapter absent (J2534 open fails) -----------------------------------------------------

    @Test fun `adapter absent - every parameter ADAPTER_ABSENT, no request reaches the ECU`() {
        val backend = VirtualKLineBackend(ecu, clock, clock).also { it.failOpenWith = J2534Status.ERR_DEVICE_NOT_CONNECTED }
        val client = SsmOverJ2534(PassThruDevice(BackendFactory { backend }, clock), clock)
        val status = client.open()
        assertNotEquals(J2534Status.STATUS_NOERROR, status)
        val keys = listOf(rpm, coolant, throttle)
        val samples = OutcomeClassifier.allMissing(keys, OutcomeClassifier.j2534Missing(status, LinkPhase.OPENING), clock.nowMs(), synthetic = true)
        val r = SupportTracker().observe(samples, clock.nowMs())
        assertTrue(r.samples.all { it.missingReasonOrNull == MissingReason.ADAPTER_ABSENT })
        assertEquals(LinkState.ADAPTER_ABSENT, r.diagnostics.linkState)
        assertTrue(ecu.requests.isEmpty())
        assertNoFabrication(r.samples, truth)
    }

    // ---- SSM-over-J2534 client: invariants only ------------------------------------------------

    private fun j2534Client(): SsmOverJ2534 {
        val backend = VirtualKLineBackend(ecu, clock, clock)
        return SsmOverJ2534(PassThruDevice(BackendFactory { backend }, clock), clock).also { assertEquals(J2534Status.STATUS_NOERROR, it.open()) }
    }

    @Test fun `J2534 client - a silent address is never ECU-declared unsupported and never a value`() {
        val c = j2534Client()
        val t = SupportTracker()
        val keys = listOf(rpm, coolant, ghost)
        repeat(4) {
            val samples = OutcomeClassifier.ssmJ2534Cycle(c.read(listOf(RPM, COOLANT, GHOST)), keys, idOf, synthetic = true)
            val r = t.observe(samples, clock.nowMs())
            assertNoFabrication(r.samples, truth)
            assertNull(r.samples.of(ghost).valueOrNull)
            assertNotEquals(MissingReason.NOT_SUPPORTED_BY_ECU, r.samples.reasonOf(ghost))
            clock.advance(1_000)
        }
        c.close()
    }

    @Test fun `J2534 client - late same-width answer is never attributed to the next different request`() {
        val c = j2534Client()
        // The coolant answer comes far too late; then throttle (same width, other address) is requested.
        ecu.responseDelayMs = 5_000
        val first = OutcomeClassifier.ssmJ2534Cycle(c.read(listOf(COOLANT)), listOf(coolant), idOf, synthetic = true)
        assertNull(first.of(coolant).valueOrNull)
        ecu.responseDelayMs = 20
        repeat(3) {
            val next = OutcomeClassifier.ssmJ2534Cycle(c.read(listOf(THROTTLE)), listOf(throttle), idOf, synthetic = true)
            // Missing is acceptable (fail closed); 85.0 (the coolant value) as throttle is not.
            assertNoFabrication(next, truth)
        }
        c.close()
    }

    // ---- attribution guard with a naive line model ---------------------------------------------

    /**
     * A line without any flush: answers arrive at their own time and a read returns the
     * oldest arrived answer, whoever it was meant for. Models the hazard itself, so the
     * classification can be tested without depending on any client's synchronisation.
     */
    private class NaiveLine(private val memory: Map<Int, Int>) {
        private val inFlight = ArrayDeque<Pair<Long, Int>>() // arrival time, data byte
        var now = 0L

        /** Sends a 1-byte read of [address]; returns the byte read within [timeoutMs], or null. */
        fun read(address: Int, answerDelayMs: Long, timeoutMs: Long): Int? {
            inFlight.addLast(now + answerDelayMs to memory.getValue(address))
            val arrived = inFlight.filter { it.first <= now + timeoutMs }.minByOrNull { it.first }
            if (arrived == null) { now += timeoutMs; return null }
            inFlight.remove(arrived)
            now = maxOf(now, arrived.first)
            return arrived.second
        }

        fun reconnect() = inFlight.clear()
    }

    @Test fun `late same-width answer - guarded samples are AMBIGUOUS until resynchronised`() {
        val line = NaiveLine(mapOf(0x102 to 125, 0x103 to 0x33))
        val guard = AttributionGuard()
        val t = SupportTracker()
        fun sample(key: ParameterKey, p: SsmParameterAddress, delay: Long): MeasurementSample {
            val byte = line.read(p.addresses[0], delay, timeoutMs = 500)
            val reading: Reading = if (byte == null) {
                guard.noteUnansweredRequest()
                Reading.Missing(MissingReason.TIMEOUT)
            } else {
                // An SSM read response carries no address: it cannot identify its own request.
                guard.admit(Reading.Value(p.decode(byteArrayOf(byte.toByte()))!!, listOf(byte.toByte())), selfIdentifying = false)
            }
            return MeasurementSample(key, reading, line.now, synthetic = true)
        }

        // Coolant answers 10 ms after its deadline; throttle is requested right at the deadline.
        val c1 = sample(coolant, COOLANT, delay = 510)
        assertEquals(MissingReason.TIMEOUT, c1.missingReasonOrNull)
        val t1 = sample(throttle, THROTTLE, delay = 20)
        // The unguarded line delivers the coolant byte here (see the next test); guarded, it is discarded.
        assertIs<Reading.Missing>(t1.reading)
        assertEquals(MissingReason.AMBIGUOUS_RESPONSE, t1.missingReasonOrNull)
        // Every following answer is shifted by one, so the guard stays closed.
        val c2 = sample(coolant, COOLANT, delay = 20)
        assertEquals(MissingReason.AMBIGUOUS_RESPONSE, c2.missingReasonOrNull)
        val report = t.observe(listOf(c2, sample(throttle, THROTTLE, delay = 20)), line.now)
        assertEquals(LinkState.DEGRADED, report.diagnostics.linkState)
        assertEquals(0, report.diagnostics.values)
        assertNoFabrication(report.samples, truth)

        // Only a confirmed resynchronisation (here: reconnect) opens it again.
        line.reconnect()
        guard.noteResynchronised()
        val after = t.observe(listOf(sample(coolant, COOLANT, delay = 20), sample(throttle, THROTTLE, delay = 20)), line.now)
        assertEquals(85.0, after.samples.of(coolant).valueOrNull)
        assertEquals(20.0, after.samples.of(throttle).valueOrNull!!, 0.01)
    }

    @Test fun `naive line really misattributes without the guard (the hazard is real in the model)`() {
        val line = NaiveLine(mapOf(0x102 to 125, 0x103 to 0x33))
        assertNull(line.read(0x102, answerDelayMs = 510, timeoutMs = 500))
        assertEquals(125, line.read(0x103, answerDelayMs = 20, timeoutMs = 500), "coolant byte delivered for the throttle request")
    }
}
