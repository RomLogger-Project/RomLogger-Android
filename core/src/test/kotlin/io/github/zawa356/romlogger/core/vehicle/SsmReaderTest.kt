package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmErrorKind
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Invented test parameters/addresses (not from any real ECU definition). */
internal object TestParams {
    val rpm = SsmParameterAddress.contiguous("ecu.engine_speed", 0x000100, 2) { b ->
        (((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)) / 4.0
    }
    val coolant = SsmParameterAddress.contiguous("ecu.coolant_temp", 0x000110, 1) { b -> (b[0].toInt() and 0xFF) - 40.0 }
    val neverDecodes = SsmParameterAddress.contiguous("ecu.throttle", 0x000120, 1) { null }

    fun fill(fake: FakeVehicleTransport) {
        fake.putMemory(0x000100, 0x1F, 0x40) // 8000/4 = 2000 rpm
        fake.putMemory(0x000110, 0x7A)       // 122-40 = 82 C
    }
}

class SsmReaderTest {
    private val clock = ManualClock()
    private val fake = FakeVehicleTransport(clock).also { TestParams.fill(it) }
    private val reader = SsmReader(fake, clock)

    @Test
    fun initThenPollDecodesValues() {
        assertIs<SsmOutcome.Ok<SsmInitResponse>>(reader.init())
        val plan = reader.plan(listOf(TestParams.rpm, TestParams.coolant))
        assertEquals(1, plan.requestCount)
        val r = reader.poll(plan)
        assertEquals(mapOf("ecu.engine_speed" to 2000.0, "ecu.coolant_temp" to 82.0), r.values.associate { it.parameterId to it.value })
        assertTrue(r.missing.isEmpty())
        val obs = r.toRawObservation(Provenance.MEASURED)
        assertEquals(ChannelKind.ECU, obs.channel)
        assertEquals(clock.now, obs.capturedAtMs)
    }

    @Test
    fun timeoutReportsMissingNeverZero() {
        val plan = reader.plan(listOf(TestParams.rpm, TestParams.coolant))
        fake.silentResponses = 1
        val r = reader.poll(plan)
        assertTrue(r.values.isEmpty())
        assertEquals(setOf("ecu.engine_speed", "ecu.coolant_temp"), r.missing.map { it.parameterId }.toSet())
        assertTrue(r.missing.all { it.reason == SsmMissingReasons.NO_RESPONSE })
        assertTrue(r.allFailed)
        assertEquals(SsmErrorKind.TIMEOUT, r.errors.single().kind)
    }

    @Test
    fun checksumErrorIsBadResponse() {
        val plan = reader.plan(listOf(TestParams.coolant))
        fake.corruptChecksumResponses = 1
        val r = reader.poll(plan)
        assertEquals(SsmMissingReasons.BAD_RESPONSE, r.missing.single().reason)
    }

    @Test
    fun decodeFailureIsMissingOthersKept() {
        val r = reader.poll(reader.plan(listOf(TestParams.coolant, TestParams.neverDecodes)))
        assertEquals(listOf("ecu.coolant_temp"), r.values.map { it.parameterId })
        assertEquals(SsmMissingReasons.DECODE_FAILED, r.missing.single().reason)
    }

    @Test
    fun decodeExceptionAndNonFiniteAreMissing() {
        val boom = SsmParameterAddress.contiguous("x.boom", 0x200, 1) { error("bad") }
        val nan = SsmParameterAddress.contiguous("x.nan", 0x201, 1) { Double.NaN }
        val r = reader.poll(reader.plan(listOf(boom, nan)))
        assertTrue(r.values.isEmpty())
        assertEquals(2, r.missing.size)
    }

    @Test
    fun itemCountGuard() {
        val many = List(65) { i -> SsmParameterAddress.contiguous("p$i", 0x1000 + i, 1) { 0.0 } }
        assertFailsWith<IllegalArgumentException> { reader.plan(many) }
        reader.plan(many.take(64))
        val small = SsmReader(fake, clock, maxParameters = 2)
        assertFailsWith<IllegalArgumentException> { small.plan(many.take(3)) }
        assertFailsWith<IllegalArgumentException> { SsmReader(fake, clock, maxParameters = 0) }
        assertFailsWith<IllegalArgumentException> { reader.plan(listOf(TestParams.rpm, TestParams.rpm)) }
    }

    @Test
    fun splitsRequestsWithoutSplittingParametersAndIsolatesFailures() {
        val boost = SsmParameterAddress.contiguous("ecu.boost", 0x000130, 2) { b -> (b[1].toInt() and 0xFF).toDouble() }
        fake.putMemory(0x000130, 0x00, 0x64)
        val r3 = SsmReader(fake, clock, maxAddressesPerRequest = 3)
        val plan = r3.plan(listOf(TestParams.rpm, TestParams.coolant, boost))
        assertEquals(2, plan.requestCount) // [rpm(2)+coolant(1)] [boost(2)]
        assertEquals(3, r3.poll(plan).values.size)
        // Silence only the request that contains address 0x000130.
        fake.silentWhen = { req -> req.toList().windowed(3).any { it == listOf<Byte>(0x00, 0x01, 0x30) } }
        val r = r3.poll(plan)
        assertEquals(setOf("ecu.engine_speed", "ecu.coolant_temp"), r.values.map { it.parameterId }.toSet())
        assertEquals(listOf("ecu.boost"), r.missing.map { it.parameterId })
        assertEquals(false, r.allFailed)
    }

    @Test
    fun addressValidation() {
        assertFailsWith<IllegalArgumentException> { SsmParameterAddress("a", listOf(1, 2), 1) { 0.0 } }
        assertFailsWith<IllegalArgumentException> { SsmParameterAddress("a", listOf(0x1000000), 1) { 0.0 } }
        assertFailsWith<IllegalArgumentException> { SsmParameterAddress("", listOf(1), 1) { 0.0 } }
    }
}
