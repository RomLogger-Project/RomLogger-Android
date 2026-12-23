package io.github.zawa356.romlogger.core.vehicle.adapter

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport
import io.github.zawa356.romlogger.core.vehicle.ManualClock
import io.github.zawa356.romlogger.core.vehicle.SsmEcuSource
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.UnsupportedEcuSource
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmRequests
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

/** Builds a tester->ECU frame with a correct checksum for arbitrary data (test only). */
private fun rawRequest(vararg data: Int): ByteArray {
    val out = ByteArray(data.size + 5)
    out[0] = 0x80.toByte(); out[1] = 0x10; out[2] = 0xF0.toByte(); out[3] = data.size.toByte()
    data.forEachIndexed { i, b -> out[4 + i] = b.toByte() }
    out[out.size - 1] = SsmProtocol.checksum(out, 0, out.size - 1).toByte()
    return out
}

@OptIn(ExperimentalCoroutinesApi::class)
class VehicleAdapterTest {
    @Test
    fun allowlistPassesInitAndReads() {
        val fake = FakeVehicleTransport()
        val t = AllowlistedSsmTransport(fake)
        t.write(SsmRequests.init().toBytes(), 100)
        t.write(SsmRequests.readAddresses(listOf(0x8, 0x9)).toBytes(), 100)
        t.write(SsmRequests.readAddresses(listOf(0x8, 0x9), continuous = true).toBytes(), 100)
        t.write(SsmRequests.readBlock(0x8, SsmProtocol.MAX_BLOCK_LENGTH).toBytes(), 100)
        assertEquals(4, fake.requests.size)
        assertFailsWith<IllegalArgumentException> { SsmRequests.readBlock(0x8, SsmProtocol.MAX_BLOCK_LENGTH + 1) }
        assertFailsWith<IllegalArgumentException> { SsmRequests.readBlock(SsmProtocol.MAX_ADDRESS, 2) }
    }

    @Test
    fun allowlistRefusesWriteCommandsAndGarbageBeforeTheDelegate() {
        val fake = FakeVehicleTransport()
        val t = AllowlistedSsmTransport(fake)
        val refused = listOf(
            rawRequest(0xB8, 0x00, 0x00, 0x08, 0x01), // single address write
            rawRequest(0xB0, 0x00, 0x00, 0x08, 0x01), // block write
            rawRequest(0xA0, 0x00, 0x00, 0x00, 0x08, 0x20), // block read of 33 bytes
            rawRequest(0xA0, 0x01, 0x00, 0x00, 0x08, 0x01), // block read, unknown mode
            rawRequest(0xA0, 0x00, 0x00, 0x00, 0x08), // block read without a length
            rawRequest(0xA8, 0x02, 0x00, 0x00, 0x08), // unknown read mode
            rawRequest(0xA8, 0x00, 0x00, 0x00), // truncated address
            rawRequest(0xBF, 0x00), // init with extra data
            rawRequest(0xBF, 0xB8, 0x00, 0x00, 0x08, 0x01), // init carrying a write-like payload
            rawRequest(0xA8, 0x00), // read without any address
            rawRequest(0xBF) + rawRequest(0xBF), // two frames in one write
            bytes(0x80, 0xF0, 0x10, 0x01, 0xBF, 0x40), // ECU->tester direction
            bytes(0x80, 0x10, 0xF0, 0x01, 0xBF, 0x41), // bad checksum
            bytes(0x61, 0x74, 0x69, 0x0D, 0x0A), // adapter-style ASCII command
            ByteArray(0),
        )
        for (b in refused) assertFailsWith<IOException> { t.write(b, 100) }
        assertTrue(fake.requests.isEmpty(), "nothing may reach the delegate")
    }

    @Test
    fun allowlistAcceptsTheAddressLimitAndTheLengthByteCannotExceedIt() {
        // The explicit address-count check in AllowlistedSsmTransport is defence in depth:
        // a valid SSM frame (length byte <= 255) cannot carry more than the limit.
        val fake = FakeVehicleTransport()
        val t = AllowlistedSsmTransport(fake)
        val max = List(SsmProtocol.MAX_ADDRESSES_PER_REQUEST) { it }
        t.write(SsmRequests.readAddresses(max).toBytes(), 100)
        assertEquals(1, fake.requests.size)
        val tooMany = IntArray(2 + 3 * (SsmProtocol.MAX_ADDRESSES_PER_REQUEST + 1)).also { it[0] = 0xA8 }
        assertTrue(tooMany.size > SsmProtocol.MAX_DATA_LENGTH, "the length byte cannot carry more addresses")
    }

    @Test
    fun mockRpmBytesComeFromOneSample() {
        val clock = ManualClock()
        val reader = SsmReader(AllowlistedSsmTransport(MockSsmTransport(clock)), clock)
        reader.init()
        val plan = reader.plan(MockSsmCatalog.catalog().values.toList())
        repeat(500) {
            clock.now += 37
            val rpm = reader.poll(plan).values.first { it.parameterId == "ecu.engine_speed" }.value
            assertTrue(rpm in 900.0..3920.0, "rpm=$rpm")
        }
    }

    @Test
    fun catalogClassifiesKnownAdapters() {
        assertEquals(VehicleAdapterKind.OPENPORT2, UsbAdapterCatalog.classify(0x0403, 0xCC4D))
        assertEquals(VehicleAdapterKind.UNKNOWN, UsbAdapterCatalog.classify(0x0403, 0xCC4B), "bootloader mode: fail closed")
        assertEquals(VehicleAdapterKind.UNKNOWN, UsbAdapterCatalog.classify(0x0403, 0xCC4C), "storage mode: fail closed")
        assertEquals(VehicleAdapterKind.KKL_FTDI, UsbAdapterCatalog.classify(0x0403, 0x6001))
        assertEquals(VehicleAdapterKind.UNKNOWN, UsbAdapterCatalog.classify(0x0403, 0x6015))
        assertEquals(VehicleAdapterKind.UNKNOWN, UsbAdapterCatalog.classify(0x1A86, 0x7523))
    }

    @Test
    fun registryKeepsRealAdaptersUnsupported() {
        for (k in listOf(VehicleAdapterKind.OPENPORT2, VehicleAdapterKind.KKL_FTDI, VehicleAdapterKind.UNKNOWN)) {
            val a = VehicleAdapterRegistry.forKind(k)
            assertIs<VehicleAdapter.Unsupported>(a)
            assertEquals(null, a.provenance, "unsupported adapters produce no data and claim no provenance")
        }
        assertIs<VehicleAdapter.Mock>(VehicleAdapterRegistry.forKind(VehicleAdapterKind.MOCK))
    }

    @Test
    fun unsupportedAdapterSourceNeverEmits() = runTest {
        val a = VehicleAdapterRegistry.forKind(VehicleAdapterKind.OPENPORT2)
        val src = VehicleAdapterRegistry.ecuSource(a, MockSsmCatalog.catalog(), backgroundScope)
        assertIs<UnsupportedEcuSource>(src)
        val got = mutableListOf<RawObservation>()
        src.start(AcquisitionRequest(listOf("ecu.engine_speed"), 5.0)) { got += it }
        runCurrent()
        assertEquals(SourceStatus.UNSUPPORTED, src.state.value.status)
        assertEquals(VehicleAdapterRegistry.REASON_OPENPORT2, src.state.value.detail)
        assertTrue(got.isEmpty())
    }

    @Test
    fun mockTransportAnswersInitAndReadsThroughTheSsmReader() {
        val clock = ManualClock()
        val reader = SsmReader(AllowlistedSsmTransport(MockSsmTransport(clock)), clock)
        val init = reader.init()
        assertIs<SsmOutcome.Ok<*>>(init)
        assertContentEquals(MockSsmTransport.SYNTHETIC_ROM_ID, reader.lastInit!!.romId)
        val plan = reader.plan(MockSsmCatalog.catalog().values.toList())
        val r = reader.poll(plan)
        assertTrue(r.missing.isEmpty(), "missing=${r.missing}")
        val byId = r.values.associate { it.parameterId to it.value }
        assertTrue(byId.getValue("ecu.engine_speed") in 800.0..4000.0)
        assertTrue(byId.getValue("ecu.coolant_temp") in 50.0..140.0)
        assertTrue(byId.getValue("ecu.throttle") in 0.0..100.0)
    }

    @Test
    fun mockTransportIgnoresNonAllowlistedFramesAndReportsClosed() {
        val clock = ManualClock()
        val t = MockSsmTransport(clock)
        t.write(rawRequest(0xB8, 0x00, 0x00, 0x08, 0x01), 100)
        assertEquals(0, t.read(ByteArray(64), 10), "silent like an ECU")
        t.close()
        assertEquals(-1, t.read(ByteArray(64), 10))
        assertFailsWith<IOException> { t.write(SsmRequests.init().toBytes(), 100) }
    }

    @Test
    fun mockAdapterSourceIsSyntheticAndRunsTheSsmPath() = runTest {
        val clock = ManualClock()
        val adapter = VehicleAdapterRegistry.forKind(VehicleAdapterKind.MOCK, clock)
        val src = VehicleAdapterRegistry.ecuSource(adapter, MockSsmCatalog.catalog(), backgroundScope, clock)
        assertIs<SsmEcuSource>(src)
        assertEquals(Provenance.SYNTHETIC, src.provenance)
        val got = Collections.synchronizedList(mutableListOf<RawObservation>())
        src.start(AcquisitionRequest(listOf("ecu.engine_speed", "ecu.coolant_temp", "ecu.iam"), 5.0)) { got += it }
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(SourceStatus.RUNNING, src.state.value.status)
        assertTrue(got.isNotEmpty())
        val o = got.first()
        assertEquals(ChannelKind.ECU, o.channel)
        assertEquals(Provenance.SYNTHETIC, o.provenance)
        assertEquals(setOf("ecu.engine_speed", "ecu.coolant_temp"), o.values.map { it.parameterId }.toSet())
        assertEquals(listOf("ecu.iam"), o.missing.map { it.parameterId }, "undefined parameter is missing, not zero")
    }

    @Test
    fun ssmEcuSourceDefaultProvenanceStaysMeasured() = runTest {
        val src = SsmEcuSource({ FakeVehicleTransport() }, MockSsmCatalog.catalog(), backgroundScope)
        assertEquals(Provenance.MEASURED, src.provenance)
    }
}
