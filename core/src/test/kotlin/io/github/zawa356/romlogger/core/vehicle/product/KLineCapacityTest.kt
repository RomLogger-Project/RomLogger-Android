package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.acquisition.AcquisitionRequest
import io.github.zawa356.romlogger.core.config.profile.BuiltInProfiles
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfileValidator
import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinder
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinding
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.util.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KLineCapacityTest {
    private val catalog = DefinitionProductCatalog.build(
        LoggerDefinitionParser().parse(SyntheticProductDefinition.bytes().inputStream()), "synthetic", 0L, true)
    private val init = SsmInitResponse(ByteArray(3), ByteArray(5) { 0x5E }, SyntheticSsmEcu.DEFAULT_CAPABILITIES)

    private fun addr(n: Int, width: Int = 1) = (0 until n).map { SsmParameterAddress.contiguous("p$it", 0x100 + it * 8, width) { 0.0 } }

    private fun fakeBinding(n: Int): Pair<SsmDefinitionBinding, List<String>> {
        val a = addr(n)
        return SsmDefinitionBinding(a.associateBy { it.parameterId }, emptyMap()) to a.map { it.parameterId }
    }

    @Test fun estimateFollowsTheDocumentedModel() {
        val e = KLineCapacity.estimate(addr(4))
        assertEquals(1, e.requests)
        // request 5+2+12=19, response 5+1+4=10 bytes; 29*10/4800 s = 60.42 ms + 8.
        assertEquals(29, e.bytesPerCycle)
        assertEquals(29 * 10 * 1000.0 / 4800 + 8.0, e.cycleMs, 1e-9)
        assertEquals(e.maxHz * KLineCapacity.MARGIN, e.recommendedMaxHz, 1e-9)
    }

    /** RomRaider on the owner's car, 2026-12-22 (X270): 2, 4 and 10 addresses. */
    @Test fun modelMatchesTheMeasuredCycles() {
        for ((addresses, ms) in mapOf(2 to 51.8, 4 to 68.2, 10 to 118.5)) {
            assertEquals(ms, KLineCapacity.estimate(addr(addresses)).cycleMs, 0.3, "$addresses addresses")
        }
    }

    /** X270 on the owner's car, 2026-12-23. */
    @Test fun continuousModelMatchesTheMeasuredRates() {
        for ((addresses, hz) in mapOf(3 to 47.6, 5 to 39.9, 10 to 27.8, 17 to 20.0)) {
            assertEquals(hz, 1000.0 / KLineSetting().continuousMs(addresses), hz * 0.02, "$addresses addresses")
        }
        val monitor = BuiltInProfiles.byId(BuiltInProfiles.VEHICLE_MONITOR)!!.ecuParameters
        val b = catalog.bind(monitor, init)
        assertTrue(KLineCapacity.continuousHz(b, monitor) > 2 * KLineCapacity.fastestHz(b, monitor))
    }

    @Test fun fastestHasNoRateToRefuseAndIsEstimatedFromTheAddresses() {
        val (b, ids) = fakeBinding(20)
        assertNull(KLineCapacity.refusal(b, ids, AcquisitionRequest.FASTEST))
        assertTrue(KLineCapacity.refusal(b, ids + List(45) { "x$it" }, AcquisitionRequest.FASTEST)!!.contains("多すぎ"))
        assertEquals(KLineCapacity.estimate(addr(20)).maxHz, KLineCapacity.fastestHz(b, ids), 1e-9)
        assertEquals(KLineCapacity.estimate(addr(1, 4)).maxHz, KLineCapacity.fastestHz(b, listOf("unknown")), 1e-9, "not bound yet")
        // Slow values take turns, so adding them costs less than an address in every cycle.
        val fast = listOf("ecu.engine_speed", "ecu.boost")
        val slow = fast + listOf("ecu.coolant_temp", "ecu.battery_voltage")
        val hz = KLineCapacity.fastestHz(catalog.bind(slow, init), slow)
        assertTrue(hz < KLineCapacity.fastestHz(catalog.bind(fast, init), fast))
        assertTrue(hz > KLineCapacity.estimate(catalog.bind(slow, init).addresses.values.toList()).maxHz)
    }

    @Test fun chunksLikeSsmReaderPlan() {
        // 40 four-byte parameters = 160 addresses, 40 per request.
        val params = addr(40, 4)
        val e = KLineCapacity.estimate(params)
        val reader = SsmReader(io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport(), Clock { 0L }, maxParameters = 64)
        assertEquals(reader.plan(params).requestCount, e.requests)
        assertEquals(4, e.requests)
    }

    @Test fun moreAddressesThanOneRequestHoldsAreNotExpectedToComeContinuously() {
        val (b40, ids40) = fakeBinding(40)
        val (b41, ids41) = fakeBinding(41)
        assertEquals(10.2, KLineCapacity.continuousHz(b40, ids40), 0.2, "measured on the owner's car")
        assertEquals(2.7, KLineCapacity.fastestHz(b40, ids40), 0.1, "measured on the owner's car")
        assertEquals(KLineCapacity.fastestHz(b41, ids41), KLineCapacity.continuousHz(b41, ids41), 1e-9)
    }

    @Test fun refusesWithoutClampingOrDropping() {
        val (b20, ids20) = fakeBinding(20)
        assertNull(KLineCapacity.refusal(b20, ids20, 2.0))
        val (b65, ids65) = fakeBinding(65)
        assertTrue(KLineCapacity.refusal(b65, ids65, 1.0)!!.contains("多すぎ"))
        val tooFast = KLineCapacity.refusal(b20, ids20, 10.0)
        assertNotNull(tooFast)
        assertTrue("K-Line 容量超過" in tooFast && "Hz 以下" in tooFast, tooFast)
        assertTrue(KLineCapacity.refusal(b20, ids20 + ids20.first(), 1.0)!!.contains("重複"))
        assertTrue(KLineCapacity.refusal(b20, emptyList(), 1.0)!!.contains("選択"))
        assertTrue(KLineCapacity.refusal(b20, ids20, -1.0)!!.contains("範囲外"))
        assertTrue(KLineCapacity.refusal(b20, ids20, Double.NaN)!!.contains("範囲外"))
        val nothing = catalog.bind(listOf("ecu.knock_correction"), null)
        assertTrue(KLineCapacity.refusal(nothing, listOf("ecu.knock_correction"), 1.0)!!.contains("読み取れる"))
        // Partially bound: allowed, the unbound item is reported missing by the source.
        val partial = catalog.bind(listOf("ecu.engine_speed", "ecu.knock_correction"), null)
        assertNull(KLineCapacity.refusal(partial, listOf("ecu.engine_speed", "ecu.knock_correction"), 2.0))
    }

    @Test fun productPresetsAreValidStandardVocabularyAndWithinCapacity() {
        val validator = MeasurementProfileValidator()
        val productValidator = MeasurementProfileValidator(catalog.vocabulary())
        assertEquals(setOf("vehicle_first", "vehicle_basic", "vehicle_boost", "vehicle_engine_state", "vehicle_fuel", "vehicle_monitor"), BuiltInProfiles.PRODUCT_IDS)
        assertTrue(BuiltInProfiles.PRODUCT_IDS.none { it in BuiltInProfiles.IDS })
        for (p in BuiltInProfiles.PRODUCT) {
            assertTrue(validator.validate(p).isValid, "${p.profileId}: ${validator.validate(p).issues}")
            assertTrue(productValidator.validate(p).isValid, "${p.profileId}: ${productValidator.validate(p).issues}")
            assertTrue(p.ecuParameters.all { StandardParameters.byId(it)?.channel == ChannelKind.ECU })
            assertEquals(p, BuiltInProfiles.byId(p.profileId))
            val b = catalog.bind(p.ecuParameters, init)
            assertEquals(p.ecuParameters.toSet(), b.addresses.keys, p.profileId)
            assertNull(KLineCapacity.refusal(b, p.ecuParameters, p.ecuTargetHz), p.profileId)
            // Also within capacity if every item were 2 bytes wide (other definitions may differ).
            val wide = p.ecuParameters.map { SsmParameterAddress.contiguous(it, 0x10, 2) { 0.0 } }
            assertTrue(p.ecuTargetHz <= KLineCapacity.estimate(wide).recommendedMaxHz, p.profileId)
            // Only the first check keeps a set rate; the others read as fast as the K-Line allows.
            assertEquals(p.profileId == BuiltInProfiles.VEHICLE_FIRST, p.ecuTargetHz != AcquisitionRequest.FASTEST, p.profileId)
        }
    }

    @Test fun existingProfilesUnchangedButEngineExceedsTheEstimate() {
        assertEquals(listOf("standard", "engine", "driving", "logger"), BuiltInProfiles.ALL.map { it.profileId })
        // Documented finding (not changed in S6-B): the existing 8 Hz engine preset (10 items)
        // is above the K-Line estimate with the synthetic definition's widths.
        val engine = BuiltInProfiles.byId("engine")!!
        val b = catalog.bind(engine.ecuParameters, init)
        assertNotNull(KLineCapacity.refusal(b, engine.ecuParameters, engine.ecuTargetHz))
        // Existing binder still decodes filler IDs directly (used by the throughput test).
        assertEquals(12, SsmDefinitionBinder.bind(catalog.definition, SyntheticProductDefinition.FILLER_IDS, init).addresses.size)
    }
}
