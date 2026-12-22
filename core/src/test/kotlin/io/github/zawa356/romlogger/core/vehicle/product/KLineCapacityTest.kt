package io.github.zawa356.romlogger.core.vehicle.product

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
        // request 5+2+12=19, response 5+1+4=10 bytes; 29*10/4800 s = 60.42 ms + 20 + 5.
        assertEquals(29, e.bytesPerCycle)
        assertEquals(29 * 10 * 1000.0 / 4800 + 25.0, e.cycleMs, 1e-9)
        assertEquals(e.maxHz * KLineCapacity.MARGIN, e.recommendedMaxHz, 1e-9)
    }

    @Test fun chunksLikeSsmReaderPlan() {
        // 40 four-byte parameters = 160 addresses > 84 per request.
        val params = addr(40, 4)
        val e = KLineCapacity.estimate(params)
        val reader = SsmReader(io.github.zawa356.romlogger.core.vehicle.FakeVehicleTransport(), Clock { 0L }, maxParameters = 64)
        assertEquals(reader.plan(params).requestCount, e.requests)
        assertEquals(2, e.requests)
    }

    @Test fun refusesWithoutClampingOrDropping() {
        val (b20, ids20) = fakeBinding(20)
        assertNull(KLineCapacity.refusal(b20, ids20, 2.0))
        val (b21, ids21) = fakeBinding(21)
        assertTrue(KLineCapacity.refusal(b21, ids21, 1.0)!!.contains("多すぎ"))
        val tooFast = KLineCapacity.refusal(b20, ids20, 10.0)
        assertNotNull(tooFast)
        assertTrue("K-Line 容量超過" in tooFast && "Hz 以下" in tooFast, tooFast)
        assertTrue(KLineCapacity.refusal(b20, ids20 + ids20.first(), 1.0)!!.contains("重複"))
        assertTrue(KLineCapacity.refusal(b20, emptyList(), 1.0)!!.contains("選択"))
        assertTrue(KLineCapacity.refusal(b20, ids20, 0.0)!!.contains("範囲外"))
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
        assertEquals(setOf("vehicle_first", "vehicle_basic", "vehicle_boost", "vehicle_engine_state", "vehicle_fuel"), BuiltInProfiles.PRODUCT_IDS)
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
