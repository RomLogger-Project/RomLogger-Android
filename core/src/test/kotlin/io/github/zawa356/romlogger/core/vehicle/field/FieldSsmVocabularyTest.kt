package io.github.zawa356.romlogger.core.vehicle.field

import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport
import kotlin.test.Test
import io.github.zawa356.romlogger.core.vehicle.SsmDefinitionBinder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SYNTHETIC definition: invented IDs/addresses, shaped like a RomRaider logger definition. */
class FieldSsmVocabularyTest {
    private val xml = """<logger><protocols><protocol id="SSM"><parameters>
        <parameter id="Q8" name="Engine Speed"><address length="2">0x00000E</address>
          <conversions><conversion units="rpm" expr="x/4" storagetype="uint16"/></conversions></parameter>
        <parameter id="Q2" name="Coolant Temperature"><address>0x000008</address>
          <conversions><conversion units="F" expr="(x-40)*9/5+32"/><conversion units="C" expr="x-40"/></conversions></parameter>
        <parameter id="Q9" name="Vehicle Speed"><address>0x000010</address>
          <conversions><conversion units="mph" expr="x*0.621371"/></conversions></parameter>
        <parameter id="Q11a" name="Intake Air Temperature"><address>0x000012</address>
          <conversions><conversion units="C" expr="x-40"/></conversions></parameter>
        <parameter id="Q11b" name="Intake Air Temperature"><address>0x000013</address>
          <conversions><conversion units="C" expr="x-40"/></conversions></parameter>
        </parameters></protocol></protocols></logger>"""
    private val def = LoggerDefinitionParser().parse(xml.byteInputStream())

    @Test fun unitMatchingNormalizesDegreesButNeverMatchesBlank() {
        assertTrue(SsmDefinitionBinder.unitsMatch("degrees", "°"))
        assertTrue(SsmDefinitionBinder.unitsMatch("RPM", "rpm"))
        assertFalse(SsmDefinitionBinder.unitsMatch("", "degrees"))
        assertFalse(SsmDefinitionBinder.unitsMatch(" ", ""))
        assertFalse(SsmDefinitionBinder.unitsMatch("kPa relative sea level", "kPa"))
    }

    @Test fun mapsOnlyUniqueNameAndUnitMatches() {
        val m = FieldSsmVocabulary.map(def).associateBy { it.standard.parameterId }
        assertEquals("Q8", m["ecu.engine_speed"]?.definitionId)
        assertEquals("Q2", m["ecu.coolant_temp"]?.definitionId)
        assertNull(m["ecu.vehicle_speed"], "no km/h conversion -> unavailable")
        assertNull(m["ecu.intake_air_temp"], "ambiguous -> unavailable")
    }

    @Test fun bindsUnderStandardIdsWithTheStandardUnitConversion() {
        val maps = FieldSsmVocabulary.map(def)
        val b = FieldSsmVocabulary.bind(def, maps, listOf("ecu.coolant_temp", "ecu.engine_speed", "ecu.boost"))
        assertEquals(setOf("ecu.coolant_temp", "ecu.engine_speed"), b.addresses.keys)
        val coolant = b.addresses.getValue("ecu.coolant_temp")
        assertEquals("ecu.coolant_temp", coolant.parameterId)
        assertEquals(50.0, coolant.decode(byteArrayOf(90)), "C conversion chosen, not the first (F)")
        assertEquals(EcuParameterSupport.NOT_IN_DEFINITION, b.statuses.getValue("ecu.boost").support)
        assertTrue(b.statuses.keys.none { it.startsWith("Q") })
    }

    @Test fun partialBindingsAndOtherRatesAreRefusedBeforeAnySwitch() {
        val maps = FieldSsmVocabulary.map(def)
        val ok = listOf("ecu.engine_speed", "ecu.coolant_temp")
        assertNull(FieldSsmVocabulary.profileRefusal(FieldSsmVocabulary.bind(def, maps, ok), ok, FieldVehicleLimits.TARGET_HZ))
        // One readable + one unreadable (BOOST not in this definition): no partial application.
        val partial = listOf("ecu.engine_speed", "ecu.boost")
        val r = FieldSsmVocabulary.profileRefusal(FieldSsmVocabulary.bind(def, maps, partial), partial, FieldVehicleLimits.TARGET_HZ)
        assertTrue(r != null && "ecu.boost" in r, r)
        // An approved plan at another rate is refused instead of silently polled at 2 Hz.
        for (hz in listOf(1.0, 5.0)) {
            assertTrue(FieldSsmVocabulary.profileRefusal(FieldSsmVocabulary.bind(def, maps, ok), ok, hz) != null, "$hz Hz")
        }
        val three = ok + "ecu.vehicle_speed"
        assertTrue(FieldSsmVocabulary.profileRefusal(FieldSsmVocabulary.bind(def, maps, three), three, FieldVehicleLimits.TARGET_HZ) != null)
        assertTrue(FieldSsmVocabulary.profileRefusal(FieldSsmVocabulary.bind(def, maps, emptyList()), emptyList(), FieldVehicleLimits.TARGET_HZ) != null)
    }
}
