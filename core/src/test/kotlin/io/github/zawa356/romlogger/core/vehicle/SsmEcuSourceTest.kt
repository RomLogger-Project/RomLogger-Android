package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmModule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SsmEcuSourceTest {
    private val catalog = mapOf(
        TestParams.rpm.parameterId to TestParams.rpm,
        TestParams.coolant.parameterId to TestParams.coolant,
    )

    @Test
    fun pollsAndEmitsMeasuredEcuObservationsWithMissingForUndefined() = runTest {
        val clock = ManualClock()
        val fake = FakeVehicleTransport(clock, echo = true).also { TestParams.fill(it) }
        val got = Collections.synchronizedList(mutableListOf<RawObservation>())
        val src = SsmEcuSource({ fake }, catalog, backgroundScope, clock)
        assertEquals(ChannelKind.ECU, src.channel)
        assertEquals(Provenance.MEASURED, src.provenance)
        src.start(AcquisitionRequest(listOf("ecu.engine_speed", "ecu.coolant_temp", "ecu.unknown"), 10.0)) { got += it }
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertTrue(got.size in 5..15, "about 10 Hz, got ${got.size}")
        val first = got.first()
        assertEquals(ChannelKind.ECU, first.channel)
        assertEquals(Provenance.MEASURED, first.provenance)
        assertEquals(2000.0, first.values.single { it.parameterId == "ecu.engine_speed" }.value)
        assertEquals(SsmMissingReasons.NOT_DEFINED, first.missing.single { it.parameterId == "ecu.unknown" }.reason)
        src.stop()
        assertEquals(SourceStatus.IDLE, src.state.value.status)
        runCurrent()
        assertTrue(fake.closed)
        assertTrue(fake.rejected.isEmpty())
    }

    @Test
    fun ecuSilenceGivesMissingThenErrorAndReconnect() = runTest {
        val clock = ManualClock()
        var opens = 0
        val transports = mutableListOf<FakeVehicleTransport>()
        val got = Collections.synchronizedList(mutableListOf<RawObservation>())
        val src = SsmEcuSource({
            opens++
            FakeVehicleTransport(clock).also { TestParams.fill(it); transports += it }
        }, catalog, backgroundScope, clock,
            SsmEcuSourceConfig(maxConsecutiveFailedCycles = 3, reconnectDelayMs = 500))
        src.start(AcquisitionRequest(listOf("ecu.coolant_temp"), 5.0)) { got += it }
        runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        transports.single().silentWhen = { true }
        advanceTimeBy(250)
        runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        val silent = got.filter { it.values.isEmpty() }
        assertTrue(silent.size >= 3)
        assertTrue(silent.all { o -> o.missing.single().reason == SsmMissingReasons.NO_RESPONSE })
        assertTrue(got.none { o -> o.values.any { it.value == 0.0 } })
        advanceTimeBy(600)
        runCurrent()
        assertEquals(2, opens)
        assertTrue(transports.first().closed)
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        src.stop()
    }

    @Test
    fun theHookRunsOnceBeforeTheFirstCycleAndItsFailureChangesNothing() = runTest {
        val clock = ManualClock()
        val transports = mutableListOf<FakeVehicleTransport>()
        var calls = 0
        val got = mutableListOf<RawObservation>()
        val src = SsmEcuSource({ FakeVehicleTransport(clock).also { TestParams.fill(it); transports += it } }, catalog, backgroundScope, clock,
            SsmEcuSourceConfig(maxConsecutiveFailedCycles = 3, reconnectDelayMs = 500),
            beforeFirstCycle = { r, _ -> calls++; assertTrue(got.isEmpty()); r.readBytes(listOf(0x10)); throw IllegalStateException("x") })
        src.start(AcquisitionRequest(listOf("ecu.coolant_temp"), 5.0)) { got += it }
        runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertTrue(got.isNotEmpty())
        transports.single().silentWhen = { true }
        advanceTimeBy(900)
        runCurrent()
        assertEquals(2, transports.size)
        assertEquals(1, calls)
        src.stop()
    }

    /** Cars with a manual gearbox: the engine items are recorded as without the item of the transmission. */
    @Test
    fun anItemOfTheTransmissionIsReadWhereThereIsOneAndMissingElsewhere() = runTest {
        for (present in listOf(true, false)) {
            val clock = ManualClock()
            val fake = FakeVehicleTransport(clock).also { TestParams.fill(it) }
            if (present) fake.tcu = FakeVehicleTransport().also { it.putMemory(0x49, 90) }
            val gear = SsmParameterAddress("ecu.P104", listOf(0x49), 1, { it[0] - 50.0 }, SsmModule.TRANSMISSION)
            val got = Collections.synchronizedList(mutableListOf<RawObservation>())
            val src = SsmEcuSource({ fake }, catalog + (gear.parameterId to gear), backgroundScope, clock, SsmEcuSourceConfig(fastReads = true))
            src.start(AcquisitionRequest(listOf("ecu.coolant_temp", "ecu.P104"), AcquisitionRequest.FASTEST)) { got += it }
            runCurrent(); advanceTimeBy(500); runCurrent()
            assertEquals(SourceStatus.RUNNING, src.state.value.status)
            assertTrue(got.size > 5 && got.all { o -> o.values.any { it.parameterId == "ecu.coolant_temp" } })
            if (present) assertEquals(setOf<Double?>(40.0), got.map { o -> o.values.single { it.parameterId == "ecu.P104" }.value }.toSet())
            else assertEquals(setOf(SsmMissingReasons.TCU_NO_RESPONSE), got.map { it.missing.single().reason }.toSet())
            assertEquals(if (present) SsmEcuSource.SINGLE_READS_TCU else SsmEcuSource.CONTINUOUS, src.state.value.detail)
            src.stop(); runCurrent()
        }
    }

    /** The screen says why the ECU is asked once per answer: how many addresses the chosen items have. */
    @Test
    fun moreAddressesThanOneRequestAreNamedInTheState() = runTest {
        val clock = ManualClock()
        val fake = FakeVehicleTransport(clock)
        val items = (0 until 13).associate { i -> "p$i" to SsmParameterAddress.contiguous("p$i", 0x1000 + 8 * i, 4) { 1.0 } }
        items.values.flatMap { it.addresses }.forEach { fake.putMemory(it, 1) }
        val src = SsmEcuSource({ fake }, items, backgroundScope, clock, SsmEcuSourceConfig(fastReads = true))
        src.start(AcquisitionRequest(items.keys.toList(), AcquisitionRequest.FASTEST)) { }
        runCurrent(); advanceTimeBy(500); runCurrent()
        assertEquals("${SsmEcuSource.SINGLE_READS}52", src.state.value.detail)
        src.stop()
    }

    @Test
    fun guardRejectsTooManyParameters() = runTest {
        val many = (0 until 65).associate { i -> "p$i" to SsmParameterAddress.contiguous("p$i", 0x1000 + i, 1) { 1.0 } }
        var opened = false
        val src = SsmEcuSource({ opened = true; FakeVehicleTransport() }, many, backgroundScope, ManualClock())
        src.start(AcquisitionRequest(many.keys.toList(), 1.0)) {}
        runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertTrue(src.state.value.detail!!.contains("bandwidth guard"))
        assertEquals(false, opened)
    }

    @Test
    fun noDefinedParametersIsError() = runTest {
        val src = SsmEcuSource({ FakeVehicleTransport() }, catalog, backgroundScope, ManualClock())
        src.start(AcquisitionRequest(listOf("gnss.latitude"), 1.0)) {}
        assertEquals(SourceStatus.ERROR, src.state.value.status)
    }

    @Test
    fun transportOpenFailureIsUnavailable() = runTest {
        val src = SsmEcuSource({ throw java.io.IOException("no device") }, catalog, backgroundScope, ManualClock())
        src.start(AcquisitionRequest(listOf("ecu.coolant_temp"), 1.0)) {}
        runCurrent()
        assertEquals(SourceStatus.UNAVAILABLE, src.state.value.status)
        src.stop()
    }

    @Test
    fun initFailureIsError() = runTest {
        val clock = ManualClock()
        val src = SsmEcuSource({ FakeVehicleTransport(clock).apply { silentResponses = 100 } }, catalog, backgroundScope, clock)
        src.start(AcquisitionRequest(listOf("ecu.coolant_temp"), 1.0)) { error("must not emit") }
        runCurrent()
        assertEquals(SourceStatus.ERROR, src.state.value.status)
        assertTrue(src.state.value.detail!!.startsWith("ECU init failed"))
        src.stop()
    }

    @Test
    fun unsupportedSourceNeverEmits() {
        val src = UnsupportedEcuSource()
        assertEquals(SourceStatus.UNSUPPORTED, src.state.value.status)
        assertEquals(ChannelKind.ECU, src.channel)
        src.start(AcquisitionRequest(listOf("ecu.engine_speed"), 10.0)) { error("must not emit") }
        assertEquals(SourceStatus.UNSUPPORTED, src.state.value.status)
        assertTrue(src.state.value.detail!!.contains("OpenPort"))
        src.stop()
        assertEquals(SourceStatus.UNSUPPORTED, src.state.value.status)
    }
}
