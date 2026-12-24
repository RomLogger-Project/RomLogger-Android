package io.github.zawa356.romlogger.j2534.diag

import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.can.CanFrame
import io.github.zawa356.romlogger.j2534.can.VirtualCanBackend
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.obd.BackendChannelObd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2Client
import io.github.zawa356.romlogger.j2534.obd.Obd2Pids
import io.github.zawa356.romlogger.j2534.obd.Obd2Result
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.obd.VirtualObd2Ecu
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Synthetic fault injection on the OBD-II path: Obd2Client → ISO15765 backend → virtual CAN
 * bus → virtual ECU, classified by [OutcomeClassifier] and [SupportTracker].
 * Everything is invented data; nothing here can reach an adapter.
 */
class Obd2FaultInjectionTest {
    private val bus = VirtualCanBus()
    private val ecu = VirtualObd2Ecu(bus)
    private val backend = VirtualCanBackend(bus).also { it.open() }
    private val channel = backend.connect(J2534Protocol.ISO15765, 0, 500_000).also {
        assertEquals(J2534Status.STATUS_NOERROR, BackendChannelObd2Transport.installFilter(it))
    }
    private val probe = Obd2RxProbe(BackendChannelObd2Transport(channel))
    private val client = Obd2Client(probe, responseTimeoutMs = 120, pendingTimeoutMs = 120)
    private val tracker = SupportTracker()
    private var supported: Set<Int>? = null

    private val coolant = obdKey(0x05)
    private val rpm = obdKey(0x0C)
    private val speed = obdKey(0x0D)
    private val throttle = obdKey(0x11)
    private val truth = mapOf(coolant to 83.0, rpm to 1726.0, speed to 60.0, throttle to 20.0)
    private val pidOf = mapOf(coolant to 0x05, rpm to 0x0C, speed to 0x0D, throttle to 0x11)

    @After fun tearDown() { backend.close(); ecu.close() }

    /** One polling cycle; [before] runs ahead of each request (fault injection point). */
    private fun cycle(keys: List<io.github.zawa356.romlogger.j2534.measure.ParameterKey>, nowMs: Long, before: (Int) -> Unit = {}): CycleReport {
        val samples = keys.mapIndexed { i, key ->
            before(i)
            val pid = pidOf.getValue(key)
            probe.begin()
            val result = client.readPid(pid)
            val declaration = supported?.let { if (pid in it) EcuDeclaration.SUPPORTED else EcuDeclaration.UNSUPPORTED } ?: EcuDeclaration.UNKNOWN
            MeasurementSample(key, OutcomeClassifier.obd2(result, declaration, pid in Obd2Pids.ALL, probe.observation()), nowMs, synthetic = true)
        }
        return tracker.observe(samples, nowMs).also { assertNoFabrication(it.samples, truth) }
    }

    /** Drops or rewrites the ECU's single-frame answer `41 <pid> …` on the wire. */
    private fun onEcuAnswer(pid: Int, rewrite: (ByteArray) -> ByteArray?) {
        bus.faultInjector = { sender, frame ->
            val d = frame.data
            if (sender.startsWith("obd-ecu") && d.size >= 3 && d[1] == 0x41.toByte() && (d[2].toInt() and 0xFF) == pid) {
                rewrite(d.copyOf())?.let { listOf(CanFrame(frame.id, frame.extended, it)) } ?: emptyList()
            } else {
                listOf(frame)
            }
        }
    }

    @Test fun `healthy cycle - values with observed-response evidence`() {
        val r = cycle(listOf(coolant, rpm, speed, throttle), 0)
        assertEquals(4, r.diagnostics.values)
        assertEquals(LinkState.UP, r.diagnostics.linkState)
        assertTrue(r.samples.all { it.reading.evidence == SupportEvidence.OBSERVED_RESPONSE })
    }

    @Test fun `timeout of the whole ECU is a link matter`() {
        ecu.silent = true
        val first = cycle(listOf(rpm, speed), 0)
        assertTrue(first.samples.all { it.missingReasonOrNull == MissingReason.TIMEOUT })
        val second = cycle(listOf(rpm, speed), 1_000)
        assertTrue(second.samples.all { it.missingReasonOrNull == MissingReason.LINK_DOWN })
        assertEquals(LinkState.DOWN, second.diagnostics.linkState)
        // The ECU comes back: current values, nothing remembered from before.
        ecu.silent = false
        assertEquals(2, cycle(listOf(rpm, speed), 2_000).diagnostics.values)
    }

    @Test fun `link drop mid-cycle - earlier values kept, later ones LINK_DOWN`() {
        val r = cycle(listOf(coolant, rpm, speed, throttle), 0) { i -> if (i == 2) bus.disconnect() }
        assertEquals(83.0, r.samples.of(coolant).valueOrNull)
        assertEquals(1726.0, r.samples.of(rpm).valueOrNull)
        assertEquals(MissingReason.LINK_DOWN, r.samples.reasonOf(speed))
        assertEquals(MissingReason.LINK_DOWN, r.samples.reasonOf(throttle))
        assertEquals(LinkState.DOWN, r.diagnostics.linkState)
    }

    @Test fun `ECU-declared unsupported by bitmap and by NRC, other NRC is only negative`() {
        ecu.profile = Obd2VehicleProfile(Obd2VehicleProfile.synthetic().mode01 - 0x11, Obd2VehicleProfile.SYNTHETIC_VIN)
        supported = assertIs<Obd2Result.Ok<Set<Int>>>(client.supportedPids()).value
        supported!!.let { set -> pidOf.forEach { (key, pid) -> tracker.declare(key.id, pid in set) } }
        ecu.negativeOverrides = mapOf((0x01 to 0x0D) to 0x31, (0x01 to 0x05) to 0x22)
        val r = cycle(listOf(coolant, rpm, speed, throttle), 0)
        assertEquals(1726.0, r.samples.of(rpm).valueOrNull) // partial failure: the rest of the cycle is intact
        assertEquals(MissingReason.NEGATIVE_RESPONSE, r.samples.reasonOf(coolant))
        assertEquals(SupportEvidence.ECU_DECLARED_SUPPORTED, r.samples.of(coolant).reading.evidence)
        for (k in listOf(speed, throttle)) {
            assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, r.samples.reasonOf(k))
            assertEquals(SupportEvidence.ECU_DECLARED_UNSUPPORTED, r.samples.of(k).reading.evidence)
        }
    }

    @Test fun `value conversion error and unrelated response are told apart from silence`() {
        ecu.truncatedPids = setOf(0x0C)
        // The answer to the speed request is rewritten into an answer for another PID.
        onEcuAnswer(0x0D) { it.also { d -> d[2] = 0x05 } }
        val r = cycle(listOf(coolant, rpm, speed), 0)
        assertEquals(83.0, r.samples.of(coolant).valueOrNull)
        assertEquals(MissingReason.DECODE_FAILED, r.samples.reasonOf(rpm))
        assertEquals(MissingReason.UNEXPECTED_RESPONSE, r.samples.reasonOf(speed))
        assertEquals(LinkState.DEGRADED, r.diagnostics.linkState)
    }

    @Test fun `malformed CAN frame is dropped below the client and surfaces as timeout only`() {
        // Invalid ISO-TP PCI: the ISO15765 layer discards it, so this layer cannot see more than silence.
        onEcuAnswer(0x0D) { it.also { d -> d[0] = 0xF0.toByte() } }
        val r = cycle(listOf(rpm, speed), 0)
        assertEquals(1726.0, r.samples.of(rpm).valueOrNull)
        assertEquals(MissingReason.TIMEOUT, r.samples.reasonOf(speed))
    }

    @Test fun `silently unsupported PID becomes possibly unsupported, congestion does not`() {
        // Vehicle A does not implement throttle and the bitmap was not read: the ECU just stays silent.
        ecu.profile = Obd2VehicleProfile(Obd2VehicleProfile.synthetic().mode01 - 0x11, Obd2VehicleProfile.SYNTHETIC_VIN)
        val keys = listOf(rpm, speed, throttle)
        assertEquals(MissingReason.TIMEOUT, cycle(keys, 0).samples.reasonOf(throttle))
        assertEquals(MissingReason.TIMEOUT, cycle(keys, 1_500).samples.reasonOf(throttle))
        val third = cycle(keys, 3_000)
        assertEquals(MissingReason.POSSIBLY_UNSUPPORTED, third.samples.reasonOf(throttle))
        assertEquals(SupportEvidence.NO_EVIDENCE, third.samples.of(throttle).reading.evidence)

        // Vehicle B implements it; its answers get lost now and then (congestion).
        tracker.reset()
        ecu.profile = Obd2VehicleProfile.synthetic()
        assertEquals(20.0, cycle(keys, 10_000).samples.of(throttle).valueOrNull!!, 0.01)
        val lostPerCycle = listOf(0x11, 0x0D, 0x11, 0x11, 0x11)
        lostPerCycle.forEachIndexed { i, pid ->
            onEcuAnswer(pid) { null }
            val r = cycle(keys, 11_500L + 1_500L * i)
            val lost = pidOf.entries.single { it.value == pid }.key
            assertEquals(MissingReason.TIMEOUT, r.samples.reasonOf(lost), "cycle $i")
            assertEquals(SupportEvidence.OBSERVED_RESPONSE, r.samples.of(lost).reading.evidence)
            assertEquals(2, r.diagnostics.values)
        }
    }
}
