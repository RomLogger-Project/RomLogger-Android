package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.definitions.DefinitionParseException
import io.github.zawa356.romlogger.core.definitions.LoggerDefinition
import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.MissingValue
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RawObservation
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport.COMMUNICATION_ERROR
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport.DEFINITION_MISMATCH
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport.NOT_IN_DEFINITION
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport.NOT_SUPPORTED
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport.POSSIBLY_SUPPORTED
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport.VERIFIED_READABLE
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * S4-A1: synthetic Logger Definition XML -> SSM addresses, units, conversions,
 * capability bits and readability classification. No real definition asset or ECU ID.
 */
class SsmDefinitionBindingTest {
    private val def: LoggerDefinition =
        LoggerDefinitionParser().parse(javaClass.getResourceAsStream("/definitions/synthetic_ssm_binding.xml")!!)

    /** Invented init: ROM ID 7A00000001 (matches the fixture's synthetic ECU entry), caps bit0+bit1 set, bit2 clear. */
    private val init = SsmInitResponse(byteArrayOf(1, 2, 3), byteArrayOf(0x7A, 0, 0, 0, 1), byteArrayOf(0x03))
    private val all = listOf("X_RPM", "X_TEMP", "X_UNSUP", "X_NOBIT", "X_SIGNED", "X_BADSTORE", "X_WIDE", "X_CALC", "X_ECU", "X_NONE")

    @Test fun parserKeepsCapabilityBitAttributes() {
        val rpm = def.find("SSM", "X_RPM")!!
        assertEquals(8, rpm.ecuByteIndex)
        assertEquals(0, rpm.ecuBit)
        assertNull(def.find("SSM", "X_NOBIT")!!.ecuByteIndex)
        fun xml(attrs: String) = """<logger><protocols><protocol id="SSM"><parameters>
            <parameter id="A" name="a" $attrs><address>0x1</address><conversions><conversion units="u" expr="x"/></conversions></parameter>
            </parameters></protocol></protocols></logger>"""
        for (bad in listOf("""ecubyteindex="8"""", """ecubit="1"""", """ecubyteindex="8" ecubit="8"""", """ecubyteindex="-1" ecubit="0"""", """ecubyteindex="x" ecubit="0"""")) {
            // malformed/unpaired capability bits -> capability unknown, the definition still loads
            val a = LoggerDefinitionParser().parse(xml(bad).byteInputStream()).find("SSM", "A")!!
            assertNull(a.ecuByteIndex, bad)
            assertNull(a.ecuBit, bad)
        }
    }

    @Test fun classifiesEveryRequestedIdBeforeAnyRead() {
        val b = SsmDefinitionBinder.bind(def, all, init)
        val s = b.statuses.mapValues { it.value.support }
        assertEquals(POSSIBLY_SUPPORTED, s["X_RPM"])
        assertEquals(POSSIBLY_SUPPORTED, s["X_TEMP"])
        assertEquals(NOT_SUPPORTED, s["X_UNSUP"])
        assertEquals(POSSIBLY_SUPPORTED, s["X_NOBIT"], "no capability bit in definition -> unknown, not verified")
        assertEquals(POSSIBLY_SUPPORTED, s["X_SIGNED"])
        assertEquals(DEFINITION_MISMATCH, s["X_BADSTORE"])
        assertEquals(DEFINITION_MISMATCH, s["X_WIDE"])
        assertEquals(DEFINITION_MISMATCH, s["X_CALC"])
        assertEquals(POSSIBLY_SUPPORTED, s["X_ECU"], "ECU-specific address chosen by the synthetic ROM ID")
        assertEquals(NOT_IN_DEFINITION, s["X_NONE"])
        // Nothing is verified just because it is in the catalog.
        assertTrue(b.statuses.values.none { it.support == VERIFIED_READABLE })
        // Only pollable parameters get addresses; not-supported / mismatch are never read.
        assertEquals(setOf("X_RPM", "X_TEMP", "X_NOBIT", "X_SIGNED", "X_ECU"), b.addresses.keys)
        assertEquals("rpm", b.statuses["X_RPM"]!!.unit)
        assertEquals("C", b.statuses["X_TEMP"]!!.unit, "primary conversion's unit")
        // Status details never carry the ROM ID.
        assertTrue(b.statuses.values.none { it.detail.contains("7A00000001") })
    }

    @Test fun addressesAndConversionsFollowTheDefinition() {
        val a = SsmDefinitionBinder.bind(def, all, init).addresses
        assertEquals(listOf(0x100, 0x101), a.getValue("X_RPM").addresses)
        assertEquals(2000.0, a.getValue("X_RPM").decode(byteArrayOf(0x1F, 0x40)))
        assertEquals(82.0, a.getValue("X_TEMP").decode(byteArrayOf(0x7A)))
        // int16 little endian: bytes FE FF -> 0xFFFE = -2 -> /2 = -1
        assertEquals(-1.0, a.getValue("X_SIGNED").decode(byteArrayOf(0xFE.toByte(), 0xFF.toByte())))
        assertEquals(listOf(0x200, 0x201, 0x202, 0x203), a.getValue("X_ECU").addresses)
        val f = java.lang.Float.floatToIntBits(1.5f)
        assertEquals(1.5, a.getValue("X_ECU").decode(byteArrayOf((f ushr 24).toByte(), (f ushr 16).toByte(), (f ushr 8).toByte(), f.toByte())))
    }

    @Test fun ecuSpecificNeedsAMatchingEcuIdAndCapabilityNeedsInit() {
        val noInit = SsmDefinitionBinder.bind(def, listOf("X_ECU", "X_UNSUP"))
        assertEquals(DEFINITION_MISMATCH, noInit.statuses["X_ECU"]!!.support, "ECU ID unknown")
        assertEquals(POSSIBLY_SUPPORTED, noInit.statuses["X_UNSUP"]!!.support, "capability unknown without init")
        val other = SsmDefinitionBinder.bind(def, listOf("X_ECU"), ecuId = "7A00000009")
        assertEquals(DEFINITION_MISMATCH, other.statuses["X_ECU"]!!.support)
        val shortCaps = SsmInitResponse(byteArrayOf(1, 2, 3), byteArrayOf(0x7A, 0, 0, 0, 1), byteArrayOf())
        assertEquals(POSSIBLY_SUPPORTED, SsmDefinitionBinder.bind(def, listOf("X_UNSUP"), shortCaps).statuses["X_UNSUP"]!!.support)
    }

    @Test fun boundAddressesPollThroughTheSsmReaderAndOnlyMeasuredReadsVerify() {
        val clock = ManualClock()
        val ecu = FakeVehicleTransport(clock).apply {
            putMemory(0x100, 0x1F, 0x40)
            putMemory(0x110, 0x7A)
            putMemory(0x130, 0x96)
            putMemory(0x140, 0xFE, 0xFF)
            capabilities = byteArrayOf(0x03)
        }
        val reader = SsmReader(ecu, clock)
        val initResp = assertIs<SsmOutcome.Ok<SsmInitResponse>>(reader.init()).value
        val b = SsmDefinitionBinder.bind(def, listOf("X_RPM", "X_TEMP", "X_NOBIT", "X_SIGNED"), initResp)
        val plan = reader.plan(b.addresses.values.toList())
        val obs = reader.poll(plan).toRawObservation(Provenance.SYNTHETIC)
        assertEquals(mapOf("X_RPM" to 2000.0, "X_TEMP" to 82.0, "X_NOBIT" to 12.0, "X_SIGNED" to -1.0), obs.values.associate { it.parameterId to it.value })
        // A synthetic read leaves everything possibly_supported.
        val afterSynthetic = b.afterObservation(obs)
        assertTrue(afterSynthetic.statuses.values.all { it.support == POSSIBLY_SUPPORTED })
        // The same read labelled MEASURED (what real hardware would produce) verifies.
        val afterMeasured = b.afterObservation(obs.copy(provenance = Provenance.MEASURED))
        assertTrue(afterMeasured.statuses.values.all { it.support == VERIFIED_READABLE })
        assertTrue(ecu.rejected.isEmpty())
    }

    @Test fun communicationErrorDecodeFailureAndUnsupportedStayDistinct() {
        val b = SsmDefinitionBinder.bind(def, listOf("X_RPM", "X_TEMP", "X_NOBIT", "X_UNSUP"), init)
        fun o(values: List<ParamValue>, missing: List<MissingValue>, p: Provenance = Provenance.MEASURED) =
            RawObservation(ChannelKind.ECU, p, 0, values, missing)
        val s1 = b.afterObservation(o(emptyList(), listOf(
            MissingValue("X_RPM", SsmMissingReasons.NO_RESPONSE),
            MissingValue("X_TEMP", SsmMissingReasons.BAD_RESPONSE),
            MissingValue("X_NOBIT", SsmMissingReasons.DECODE_FAILED),
        ))).statuses
        assertEquals(COMMUNICATION_ERROR, s1["X_RPM"]!!.support)
        assertEquals(COMMUNICATION_ERROR, s1["X_TEMP"]!!.support)
        assertEquals(DEFINITION_MISMATCH, s1["X_NOBIT"]!!.support)
        assertEquals(NOT_SUPPORTED, s1["X_UNSUP"]!!.support, "never polled, unchanged")
        // Recovery after a communication error, then a later timeout does not un-verify.
        val s2 = SsmDefinitionBinding(b.addresses, s1).afterObservation(o(listOf(ParamValue("X_RPM", 800.0)), emptyList()))
        assertEquals(VERIFIED_READABLE, s2.statuses["X_RPM"]!!.support)
        val s3 = s2.afterObservation(o(emptyList(), listOf(MissingValue("X_RPM", SsmMissingReasons.NO_RESPONSE))))
        assertEquals(VERIFIED_READABLE, s3.statuses["X_RPM"]!!.support)
        // Non-ECU observations are ignored.
        val s4 = b.afterObservation(RawObservation(ChannelKind.GNSS, Provenance.MEASURED, 0, listOf(ParamValue("X_RPM", 1.0))))
        assertEquals(POSSIBLY_SUPPORTED, s4.statuses["X_RPM"]!!.support)
    }
}
