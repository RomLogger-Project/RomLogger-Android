package io.github.zawa356.romlogger.core.vehicle.openport

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.LiveEcuGate
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSourceConfig
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.TestParams
import io.github.zawa356.romlogger.core.vehicle.UnsupportedEcuSource
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.adapter.SsmRequestAllowlist
import io.github.zawa356.romlogger.core.vehicle.adapter.VehicleAdapter
import io.github.zawa356.romlogger.core.vehicle.adapter.VehicleAdapterKind
import io.github.zawa356.romlogger.core.vehicle.adapter.VehicleAdapterRegistry
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * S4-A1: the future live path OpenPort USB bulk I/O -> OpenPortSession -> allowlisted
 * K-line transport -> SsmReader -> SsmEcuSource, driven end to end with a SYNTHETIC
 * OpenPort ([FakeOpenPortDevice]) and SYNTHETIC SSM ECU ([FakeVehicleTransport]).
 * No real USB device, adapter or ECU is involved.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveEcuPathTest {
    private val clock = ManualClock()
    private val catalog = mapOf(TestParams.rpm.parameterId to TestParams.rpm, TestParams.coolant.parameterId to TestParams.coolant)
    private val request = AcquisitionRequest(listOf("ecu.engine_speed", "ecu.coolant_temp"), 10.0)

    private fun device(): FakeOpenPortDevice =
        FakeOpenPortDevice(clock, FakeVehicleTransport().also { TestParams.fill(it) })

    private fun TestScope.source(
        factory: VehicleTransportFactoryProbe,
        config: SsmEcuSourceConfig = SsmEcuSourceConfig(maxConsecutiveFailedCycles = 3, reconnectDelayMs = 500),
    ) = SsmEcuSource(factory.factory, catalog, backgroundScope, clock, config, Provenance.SYNTHETIC)

    /** Gated factory over fresh synthetic devices, counting how often USB was opened. */
    private class VehicleTransportFactoryProbe(gate: LiveEcuGate, clock: ManualClock, val next: () -> FakeOpenPortDevice) {
        val devices = mutableListOf<FakeOpenPortDevice>()
        var usbOpens = 0
        val factory = OpenPortEcuTransportFactory(gate, clock) {
            usbOpens++
            next().also { devices += it }
        }
    }

    // ---- gate ----------------------------------------------------------------------------

    @Test fun buildGateIsClosedAndNeverOpensUsb() {
        assertFalse(LiveEcuGate.BUILD_ENABLED, "Sprint 4-A builds must not transmit to a vehicle")
        assertFalse(LiveEcuGate.build.isOpen)
        var opens = 0
        val f = OpenPortEcuTransportFactory(LiveEcuGate.build, clock) { opens++; device() }
        repeat(3) { assertFailsWith<VehicleSafetyRefusedException> { f.open() } }
        assertEquals(0, opens, "closed gate must not touch USB at all")
    }

    @Test fun registryWiringPointWithBuildGateIsUnsupportedAndInert() = runTest {
        var opens = 0
        val src = VehicleAdapterRegistry.openPortEcuSource(LiveEcuGate.build, { opens++; device() }, catalog, backgroundScope, clock)
        assertIs<UnsupportedEcuSource>(src)
        val got = mutableListOf<RawObservation>()
        src.start(request) { got += it }
        advanceTimeBy(10_000); runCurrent()
        assertEquals(SourceStatus.UNSUPPORTED, src.state.value.status)
        assertEquals(LiveEcuGate.REASON_CLOSED, src.state.value.detail)
        assertTrue(got.isEmpty())
        assertEquals(0, opens)
        // The adapter registry still treats OpenPort as unsupported.
        assertIs<VehicleAdapter.Unsupported>(VehicleAdapterRegistry.forKind(VehicleAdapterKind.OPENPORT2))
    }

    @Test fun closedGateStopsTheSourceWithoutRetryOrData() = runTest {
        val probe = VehicleTransportFactoryProbe(LiveEcuGate.build, clock, ::device)
        val src = source(probe)
        val got = mutableListOf<RawObservation>()
        src.start(request) { got += it }
        runCurrent(); advanceTimeBy(30_000); runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertTrue(src.state.value.detail!!.contains("safety"))
        assertEquals(0, probe.usbOpens)
        assertTrue(got.isEmpty())
    }

    @Test fun gateIsOnlyAConstantAndTheTestOpenerIsNotUsedByProductionCode() {
        val root = generateSequence(java.io.File("").absoluteFile) { it.parentFile }
            .first { java.io.File(it, "settings.gradle.kts").exists() }
        val mainTrees = listOf("core/src/main", "app/src/main", "app/src/debug", "app/src/release")
            .map { java.io.File(root, it) }.filter { it.exists() }
        assertTrue(mainTrees.isNotEmpty())
        val offenders = mutableListOf<String>()
        for (tree in mainTrees) tree.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.forEach { f ->
            val text = f.readText()
            val isGate = f.name == "LiveEcuGate.kt"
            if (!isGate && "openForSyntheticTest" in text) offenders += "${f.path}: test opener"
            if (!isGate && Regex("BUILD_ENABLED\\s*=").containsMatchIn(text)) offenders += "${f.path}: assigns BUILD_ENABLED"
            // Nothing persistent or remote may feed the live gate.
            if (!isGate && "LiveEcuGate" in text && Regex("SharedPreferences|getIntent|intent\\.get|Extra\\(|DataStore|RemoteConfig|System\\.getenv|System\\.getProperty").containsMatchIn(text)) {
                offenders += "${f.path}: LiveEcuGate next to a persistent/remote setting source"
            }
        }
        assertTrue(offenders.isEmpty(), offenders.joinToString("\n"))
        val gateSrc = java.io.File(root, "core/src/main/kotlin/io/github/zawa356/romlogger/core/vehicle/LiveEcuGate.kt").readText()
        assertTrue(Regex("const val BUILD_ENABLED: Boolean = false").containsMatchIn(gateSrc))
        assertTrue("private constructor" in gateSrc)
    }

    // ---- pin 16 / safety refusals --------------------------------------------------------

    @Test fun vehicleVoltageOnPin16IsRefusedBeforeTheChannelOpensAndNotRetried() = runTest {
        val probe = VehicleTransportFactoryProbe(LiveEcuGate.openForSyntheticTest(), clock) {
            device().also { it.batteryMillivolts = 12_600 }
        }
        val src = source(probe)
        val got = mutableListOf<RawObservation>()
        src.start(request) { got += it }
        runCurrent(); advanceTimeBy(30_000); runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertEquals(1, probe.usbOpens, "safety refusal is not retried")
        val d = probe.devices.single()
        assertTrue(d.lines.none { it.startsWith("ato") || it.startsWith("att") }, "${d.lines}")
        assertEquals("ata", d.lines.last().split(' ').first(), "outputs switched off on refusal")
        assertTrue(d.closed)
        assertTrue(d.ecu!!.requests.isEmpty(), "nothing reached the ECU")
        assertTrue(got.isEmpty())
    }

    @Test fun unreadablePin16IsASafetyRefusal() {
        val d = device().also { it.batteryMillivolts = null }
        val f = OpenPortEcuTransportFactory(LiveEcuGate.openForSyntheticTest(), clock) { d }
        assertFailsWith<VehicleSafetyRefusedException> { f.open() }
        assertTrue(d.lines.none { it.startsWith("ato") })
        assertTrue(d.closed)
    }

    @Test fun permissionMissingOrDeviceGoneGivesNoDataAndNoEcuTraffic() = runTest {
        var tries = 0
        val f = OpenPortEcuTransportFactory(LiveEcuGate.openForSyntheticTest(), clock) {
            tries++; throw SecurityException("USB permission not granted (synthetic)")
        }
        val src = SsmEcuSource(f, catalog, backgroundScope, clock, SsmEcuSourceConfig(reconnectDelayMs = 500), Provenance.SYNTHETIC)
        val got = mutableListOf<RawObservation>()
        src.start(request) { got += it }
        runCurrent(); advanceTimeBy(1_200); runCurrent()
        assertEquals(SourceStatus.UNAVAILABLE, src.state.value.status)
        assertTrue(tries >= 2)
        assertTrue(got.isEmpty())
        src.stop()
    }

    @Test fun identifyFailureClosesTheSessionAndThrows() {
        val d = device().also { it.dropNextReplyFor.add("i") }
        val f = OpenPortEcuTransportFactory(LiveEcuGate.openForSyntheticTest(), clock) { d }
        val e = assertFailsWith<IOException> { f.open() }
        assertFalse(e is VehicleSafetyRefusedException)
        assertTrue(d.closed)
        assertTrue(d.lines.none { it.startsWith("ato") || it.startsWith("att") })
    }

    // ---- end-to-end polling --------------------------------------------------------------

    @Test fun pollsThroughOpenPortAndStopsCleanly() = runTest {
        val probe = VehicleTransportFactoryProbe(LiveEcuGate.openForSyntheticTest(), clock, ::device)
        val src = source(probe)
        val got = Collections.synchronizedList(mutableListOf<RawObservation>())
        src.start(request) { got += it }
        runCurrent(); advanceTimeBy(1_000); runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertTrue(got.size >= 5, "got ${got.size}")
        val o = got.first()
        assertEquals(ChannelKind.ECU, o.channel)
        assertEquals(Provenance.SYNTHETIC, o.provenance)
        assertEquals(mapOf("ecu.engine_speed" to 2000.0, "ecu.coolant_temp" to 82.0), o.values.associate { it.parameterId to it.value })
        src.stop(); runCurrent()
        val d = probe.devices.single()
        assertTrue(d.closed)
        val heads = d.lines.map { it.split(' ').first() }
        assertEquals(listOf("atc3", "ata"), heads.takeLast(2), "manual stop releases channel and outputs")
        assertAllowlisted(d)
    }

    @Test fun badChecksumIsMissingNeverZeroAndRecovers() = runTest {
        val probe = VehicleTransportFactoryProbe(LiveEcuGate.openForSyntheticTest(), clock, ::device)
        val src = source(probe)
        val got = Collections.synchronizedList(mutableListOf<RawObservation>())
        src.start(request) { got += it }
        runCurrent()
        probe.devices.single().ecu!!.corruptChecksumResponses = 2
        advanceTimeBy(1_000); runCurrent()
        val bad = got.filter { it.values.isEmpty() }
        assertTrue(bad.isNotEmpty())
        assertTrue(bad.all { o -> o.missing.all { it.reason == SsmMissingReasons.BAD_RESPONSE || it.reason == SsmMissingReasons.NO_RESPONSE } })
        assertTrue(got.none { o -> o.values.any { it.value == 0.0 } })
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertTrue(got.last().values.isNotEmpty(), "recovers after the corrupted answers")
        src.stop()
    }

    @Test fun silentEcuTimesOutStopsAndReconnectsOnAFreshSession() = runTest {
        val probe = VehicleTransportFactoryProbe(LiveEcuGate.openForSyntheticTest(), clock, ::device)
        val src = source(probe)
        val got = Collections.synchronizedList(mutableListOf<RawObservation>())
        src.start(request) { got += it }
        runCurrent()
        probe.devices.single().ecu!!.silentWhen = { true }
        advanceTimeBy(400); runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertTrue(probe.devices.first().closed, "failed session closed before reconnect")
        assertTrue(got.filter { it.values.isEmpty() }.all { o -> o.missing.all { it.reason == SsmMissingReasons.NO_RESPONSE } })
        advanceTimeBy(600); runCurrent()
        assertEquals(2, probe.usbOpens)
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertTrue(got.last().values.isNotEmpty())
        assertTrue(got.none { o -> o.values.any { it.value == 0.0 } })
        src.stop()
        probe.devices.forEach { assertAllowlisted(it) }
    }

    @Test fun lostTransmitAckGoesOutOfSyncAndReconnects() = runTest {
        val probe = VehicleTransportFactoryProbe(LiveEcuGate.openForSyntheticTest(), clock, ::device)
        val src = source(probe)
        val got = Collections.synchronizedList(mutableListOf<RawObservation>())
        src.start(request) { got += it }
        runCurrent()
        val first = probe.devices.single()
        first.dropNextReplyFor.add("o") // the next att3 never gets its aro
        advanceTimeBy(5_000); runCurrent()
        assertTrue(probe.usbOpens >= 2, "out-of-sync link is replaced by a new session")
        assertTrue(first.closed)
        // After the unanswered transmit, the old link sent only cleanup (atc3/ata), no further att3.
        val afterTimeout = first.lines.dropWhile { !it.startsWith("att") }.drop(1)
        val lastAtt = first.lines.indexOfLast { it.startsWith("att") }
        assertTrue(first.lines.drop(lastAtt + 1).all { it.startsWith("atc3") || it.startsWith("ata") }, "$afterTimeout")
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertTrue(got.none { o -> o.values.any { it.value == 0.0 } })
        src.stop()
    }

    @Test fun strayReplyNumbersAreIgnoredWhilePolling() = runTest {
        val probe = VehicleTransportFactoryProbe(LiveEcuGate.openForSyntheticTest(), clock, ::device)
        val src = source(probe)
        val got = Collections.synchronizedList(mutableListOf<RawObservation>())
        src.start(request) { got += it }
        runCurrent()
        val d = probe.devices.single()
        d.inject("aro 9999\r\n")
        d.inject("arr 16 130 4242\r\n")
        advanceTimeBy(1_000); runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertEquals(1, probe.usbOpens)
        assertTrue(got.takeLast(3).all { it.values.size == 2 })
        src.stop()
    }

    @Test fun detachMidRunStopsWritingAndReconnects() = runTest {
        val probe = VehicleTransportFactoryProbe(LiveEcuGate.openForSyntheticTest(), clock, ::device)
        val src = source(probe)
        val got = Collections.synchronizedList(mutableListOf<RawObservation>())
        src.start(request) { got += it }
        runCurrent()
        val first = probe.devices.single()
        first.unplug()
        val before = got.size
        advanceTimeBy(2_000); runCurrent()
        assertEquals(0, first.writesAfterUnplug, "nothing is written after detach")
        assertTrue(first.closed)
        assertTrue(probe.usbOpens >= 2)
        assertTrue(got.drop(before).filter { it.values.isEmpty() }.all { o -> o.missing.all { it.reason == SsmMissingReasons.NO_RESPONSE } })
        assertEquals(SourceStatus.RUNNING, src.state.value.status, "re-attached synthetic device polls again")
        src.stop()
    }

    // ---- allowlist -----------------------------------------------------------------------

    @Test fun everyNonReadOnlyCommandByteIsRefusedBeforeTheWire() {
        val d = device()
        val t = OpenPortEcuTransportFactory(LiveEcuGate.openForSyntheticTest(), clock) { d }.open()
        val linesBefore = d.lines.size
        for (cmd in 0..0xFF) {
            if (cmd in SsmProtocol.ALLOWED_REQUEST_COMMANDS) continue
            for (payload in listOf(byteArrayOf(), byteArrayOf(0x00, 0x00, 0x01, 0x00), byteArrayOf(0x00, 0x00, 0x10, 0x00, 0x01))) {
                val frame = ssmFrame(byteArrayOf(cmd.toByte()) + payload)
                assertFailsWith<IOException>("0x%02X".format(cmd)) { t.write(frame, 100) }
                assertFailsWith<IllegalArgumentException> { OpenPortCommand.TransmitSsm(frame) }
            }
        }
        // Read-only commands in a non-read-only shape: init with data, unknown read mode, long block, ECU->tester direction.
        for (bad in listOf(
            ssmFrame(byteArrayOf(0xBF.toByte(), 0x01)),
            ssmFrame(byteArrayOf(0xA8.toByte(), 0x02, 0x00, 0x00, 0x10)),
            ssmFrame(byteArrayOf(0xA0.toByte(), 0x00, 0x00, 0x00, 0x10, 0x7F)),
            ssmFrame(byteArrayOf(0xA8.toByte(), 0x00, 0x00, 0x10)),
            ssmFrame(byteArrayOf(0xBF.toByte()), dst = 0xF0, src = 0x10),
            byteArrayOf(0x41, 0x54, 0x5A, 0x0D, 0x0A), // raw "ATZ\r\n"
            ascii("ata 1\r\n"),
            byteArrayOf(),
        )) {
            assertFailsWith<IOException> { t.write(bad, 100) }
        }
        assertEquals(linesBefore, d.lines.size, "no refused input reached the adapter")
        assertTrue(d.ecu!!.requests.isEmpty())
        t.close()
        assertAllowlisted(d)
    }

    private fun assertAllowlisted(d: FakeOpenPortDevice) {
        d.lines.forEach { assertTrue(ALLOWED_LINE.matches(it), "unexpected adapter command: $it") }
        d.ecu!!.requests.forEach { r ->
            assertEquals(null, SsmRequestAllowlist.check(r), "non-allowlisted SSM request reached the ECU")
            assertTrue((r[4].toInt() and 0xFF) in SsmProtocol.ALLOWED_REQUEST_COMMANDS)
        }
    }

    private fun ssmFrame(data: ByteArray, dst: Int = SsmProtocol.ADDR_ECU, src: Int = SsmProtocol.ADDR_TESTER): ByteArray {
        val head = byteArrayOf(SsmProtocol.HEADER.toByte(), dst.toByte(), src.toByte(), data.size.toByte()) + data
        return head + SsmProtocol.checksum(head).toByte()
    }

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

    companion object {
        /** Every adapter line the app may emit: identify, pin 16 read, close, K-line open/filter/close, SSM transmit. */
        val ALLOWED_LINE = Regex("^(ati|atr 16 \\d+|ata \\d+|ato3 512 4800 0 \\d+|ats3 (7 1|10 1|12 0|32 0|22 0)|atf3 1 0 1 \\d+|atc3 \\d+|att3 \\d+ 0 \\d+ \\d+)$")
    }
}
