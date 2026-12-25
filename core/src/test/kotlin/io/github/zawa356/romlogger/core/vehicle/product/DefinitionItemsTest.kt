package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.capability.CapabilityAvailability
import io.github.zawa356.romlogger.core.capability.CapabilityViews
import io.github.zawa356.romlogger.core.capability.EcuCapabilityObserver
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.config.display.DisplayPresetValidator
import io.github.zawa356.romlogger.core.config.display.PresetValidation
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfileValidator
import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.remote.MeasurementPlanJson
import io.github.zawa356.romlogger.core.remote.MeasurementPlanTranslator
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Items beyond the 12 with a name of their own. Invented definition, addresses and ROM IDs. */
class DefinitionItemsTest {
    private val xml = """<logger version="t"><protocols><protocol id="SSM"><parameters>
        <parameter id="P1" name="Engine Speed" ecubyteindex="8" ecubit="0"><address length="2">0x10</address><conversions><conversion units="rpm" expr="x/4"/></conversions></parameter>
        <parameter id="P2" name="Air" ecubyteindex="8" ecubit="1"><address length="2">0x12</address><conversions><conversion units="g/s" expr="x/100" format="0.00" gauge_min="0" gauge_max="300"/><conversion units="lb/min" expr="x/756"/></conversions></parameter>
        <parameter id="P3" name="Absent" ecubyteindex="8" ecubit="2"><address>0x14</address><conversions><conversion units="%" expr="x"/></conversions></parameter>
        <parameter id="P4" name="IAM" ecubyteindex="8" ecubit="2"><address>0x15</address><conversions><conversion units="multiplier" expr="x/16"/></conversions></parameter>
        <parameter id="P5" name="Gearbox Temp" target="2"><address>0x16</address><conversions><conversion units="C" expr="x-40"/></conversions></parameter>
        <parameter id="P6" name="Trim (16-bit ECU)" ecubyteindex="8" ecubit="0"><address>0x17</address><conversions><conversion units="%" expr="x-128"/></conversions></parameter>
        <parameter id="P7" name="Trim (32-bit ECU)" ecubyteindex="8" ecubit="0"><address>0x17</address><conversions><conversion units="%" expr="x/10"/></conversions></parameter>
        <parameter id="P200" name="Load"><depends><ref parameter="P1"/><ref parameter="P2"/></depends><conversions><conversion units="g/rev" expr="(P2*60)/P1" format="0.00"/></conversions></parameter>
        <parameter id="P201" name="Load in lb"><depends><ref parameter="P2"/><ref parameter="P200"/></depends><conversions><conversion units="x" expr="[P2:lb/min]+P200"/></conversions></parameter>
        <parameter id="P202" name="Needs Absent"><depends><ref parameter="P3"/></depends><conversions><conversion units="%" expr="P3*2"/></conversions></parameter>
        </parameters><switches>
        <switch id="S1" name="Clutch" byte="0x20" bit="3" ecubyteindex="8" target="1"/>
        <switch id="S9" name="Park" byte="0x21" bit="0" ecubyteindex="8" target="2"/>
        <switch id="S2" name="Not Here" byte="0x20" bit="2" ecubyteindex="8" target="1"/>
        </switches><ecuparams>
        <ecuparam id="E1" name="IAM (4-byte)*"><ecu id="5E5E5E5E01"><address length="4">0xFF0000</address></ecu><conversions><conversion units="multiplier" expr="x" storagetype="float"/></conversions></ecuparam>
        <ecuparam id="E2" name="Fine Learning Knock*"><ecu id="5E5E5E5E01"><address length="4">0xFF0010</address></ecu><conversions><conversion units="degrees" expr="x" storagetype="float" format="0.00"/></conversions></ecuparam>
        <ecuparam id="E4" name="Target Boost (4-byte)*"><ecu id="5E5E5E5E01"><address length="4">0xFF0030</address></ecu><conversions><conversion units="kPa" expr="x*2"/><conversion units="mmHg" expr="x" storagetype="float"/></conversions></ecuparam>
        <ecuparam id="E3" name="Other Car*"><ecu id="5E5E5E5E09"><address length="4">0xFF0020</address></ecu><conversions><conversion units="degrees" expr="x" storagetype="float"/></conversions></ecuparam>
        </ecuparams></protocol></protocols></logger>"""
    private fun catalogOf(xml: String) =
        DefinitionProductCatalog.build(LoggerDefinitionParser().parse(xml.byteInputStream()), "t.xml", 1L, synthetic = false)
    private val c = catalogOf(xml)
    /** Capability byte 0: bits 0, 1 and 3 set. */
    private val init = SsmInitResponse(ByteArray(3), "5E5E5E5E01".chunked(2).map { it.toInt(16).toByte() }.toByteArray(), byteArrayOf(0x0B))

    private fun value(id: String, vararg bytes: Int) =
        c.bind(listOf(id), init).addresses.getValue(id).decode(ByteArray(bytes.size) { bytes[it].toByte() })

    @Test fun everyItemOfTheDefinitionIsListedWithItsOwnNameUnitAndKind() {
        val items = c.items().associateBy { it.parameterId }
        assertEquals("Air" to "g/s", items.getValue("ecu.P2").let { it.name to it.unit })
        assertEquals(CatalogItemKind.CALCULATED, items.getValue("ecu.P200").kind)
        assertEquals(CatalogItemKind.SWITCH, items.getValue("ecu.S1").kind)
        assertEquals(UnsupportedReason.ECU_ID_MISMATCH, items.getValue("ecu.E2").unsupported, "decided by the ECU")
        assertNotNull(c.vocabulary().find("ecu.E2"))
        assertFalse("ecu.P1" in items, "already there as ecu.engine_speed")
        val gearbox = items.getValue("ecu.P5")
        assertEquals("TCU Gearbox Temp" to true, gearbox.name to gearbox.transmission)
        assertEquals(listOf(2, 4, 4, 1), listOf("ecu.P2", "ecu.E2", "ecu.P200", "ecu.S1").map { items.getValue(it).addresses })
    }

    @Test fun theConnectedEcuDecidesWhatIsAvailable() {
        val now = c.items(init).associateBy { it.parameterId }
        assertEquals(setOf("ecu.engine_speed", "ecu.iam", "ecu.P2", "ecu.P7", "ecu.P200", "ecu.P201", "ecu.S1", "ecu.E2", "ecu.E4"),
            now.values.filter { it.available }.map { it.parameterId }.toSet())
        assertEquals(UnsupportedReason.NOT_SUPPORTED_BY_ECU, now.getValue("ecu.P202").unsupported, "calculated from an unsupported item")
        assertEquals(UnsupportedReason.ECU_ID_MISMATCH, now.getValue("ecu.E3").unsupported)
        assertFalse("ecu.E1" in now, "is ecu.iam on this ECU")
    }

    @Test fun valuesAreConvertedCalculatedAndPickedFromTheirBit() {
        assertEquals(12.0, value("ecu.P2", 0x04, 0xB0))
        assertEquals(0.36, value("ecu.P200", 0x04, 0xB0, 0x1F, 0x40)!!, 1e-9) // 12 g/s at 2000 rpm
        assertNull(value("ecu.P200", 0x04, 0xB0, 0, 0), "no division by zero rpm")
        assertEquals(1200 / 756.0 + 0.36, value("ecu.P201", 0x04, 0xB0, 0x04, 0xB0, 0x1F, 0x40)!!, 1e-9)
        assertEquals(listOf(1.0, 0.0), listOf(value("ecu.S1", 0x08), value("ecu.S1", 0xF7)))
        assertEquals(-1.5, value("ecu.E2", 0xBF, 0xC0, 0, 0))
        assertEquals(EcuParameterSupport.NOT_SUPPORTED, c.bind(listOf("ecu.S2"), init).statuses.getValue("ecu.S2").support)
    }

    /** The public definition declares one-byte items (gear) as float; one byte can only be a plain number. */
    @Test fun aOneByteItemDeclaredAsFloatIsReadAsANumber() {
        val gear = catalogOf(xml.replace("""<conversion units="%" expr="x"/>""", """<conversion units="-" expr="x" storagetype="float"/>"""))
        assertEquals(4.0, gear.bind(listOf("ecu.P3"), null).addresses.getValue("ecu.P3").decode(byteArrayOf(4)))
    }

    /** Seen in the public definition: one conversion of a float item has no type, and reading it as a number gives 150 million kPa. */
    @Test fun aConversionWithoutATypeUsesTheTypeOfTheOthers() = assertEquals(-3.0, value("ecu.E4", 0xBF, 0xC0, 0, 0))

    @Test fun anUnusedMemoryCellIsNotAValue() {
        assertNull(value("ecu.P2", 0xFF, 0xFF))
        assertEquals(655.34, value("ecu.P2", 0xFF, 0xFE))
        assertEquals(25.5, value("ecu.P7", 0xFF), "one byte may really be 255")
    }

    @Test fun theConversionOfAnotherEcuGenerationIsNotOffered() {
        val i = c.items(init).single { it.parameterId == "ecu.P6" }
        assertEquals(UnsupportedReason.ECU_ID_MISMATCH, i.unsupported)
        assertTrue("別の世代" in i.detail!!, i.detail)
        assertTrue(c.bind(listOf("ecu.P6"), init).addresses.isEmpty())
        assertTrue(c.items().single { it.parameterId == "ecu.P6" }.available, "not known before the ECU answered")
    }

    @Test fun itemsOfTheTransmissionNeedItsAnswer() {
        val ids = listOf("ecu.P5", "ecu.S9")
        assertEquals(setOf(SsmModule.TRANSMISSION), c.bind(ids, null).addresses.values.map { it.module }.toSet())
        assertTrue(c.bind(ids, init).addresses.isEmpty())
        assertEquals(UnsupportedReason.TRANSMISSION_NOT_SEEN, c.items(init).single { it.parameterId == "ecu.P5" }.unsupported)
        // Its own capability bits: 0 is set for Park.
        val both = init.withTransmission(SsmInitResponse(ByteArray(3), ByteArray(5), byteArrayOf(0x01)))
        assertEquals(ids, c.bind(ids, both).addresses.keys.toList())
        val o = EcuCapabilityObserver().apply {
            beginRun("r"); onEcuIdentified("k", both, c.summary.fingerprint, false)
            onEcuIdentified("k", init, c.summary.fingerprint, false) // the next run does not ask the transmission
        }
        assertTrue(CapabilityViews.of(c, o.current("r", c.summary.fingerprint)).parameters.map { it.parameterId }.containsAll(ids))
    }

    @Test fun aStandInAndItsOwnItemCanBeBoundTogether() {
        val b = c.bind(listOf("ecu.E1", "ecu.iam", "ecu.E2"), init)
        assertEquals(listOf("ecu.E1", "ecu.iam", "ecu.E2"), b.addresses.keys.toList())
    }

    @Test fun theServerIsToldWhatThisVehicleCanDeliver() {
        assertEquals(12, CapabilityViews.of(c, null).parameters.size)
        val o = EcuCapabilityObserver().apply { beginRun("r"); onEcuIdentified("k", init, c.summary.fingerprint, false); onRead("ecu.E2") }
        val told = CapabilityViews.of(c, o.current("r", c.summary.fingerprint)).parameters.associateBy { it.parameterId }
        assertEquals(setOf("ecu.P2", "ecu.P7", "ecu.P200", "ecu.P201", "ecu.S1", "ecu.E2", "ecu.E4"), told.keys.filter { it.substringAfter('.').first().isUpperCase() }.toSet())
        assertEquals(CapabilityAvailability.VERIFIED_READABLE, told.getValue("ecu.E2").availability)
        assertEquals("Fine Learning Knock*" to "degrees", told.getValue("ecu.E2").let { it.name to it.unit })
        assertFalse(told.toString().contains("FF0010"), "addresses stay on the device")
    }

    @Test fun aRemotePlanMayNameThem() {
        val plan = MeasurementPlanJson.decode("""{"schema":"romlogger.measurement_plan.v1","plan_revision_id":"11111111-1111-4111-8111-111111111111",
            "content_hash":"${"a".repeat(64)}","purpose":"t","capability_snapshot_id":null,"parameters":[
            {"parameter_id":"ecu.E2","sensor_kind":"ecu","unit":"degrees"},{"parameter_id":"ecu.P200","sensor_kind":"ecu"}]}""")
        val p = assertIs<MeasurementPlanTranslator.Result.Ok>(MeasurementPlanTranslator(c.vocabulary()).translate(plan)).profile
        assertEquals(listOf("ecu.E2", "ecu.P200"), p.ecuParameters)
    }

    @Test fun theUsersOwnChoiceIsMeasuredAndShown() {
        assertNull(SelectedItems.profile(AppSettings()))
        val s = AppSettings(selectedEcuParameters = listOf("ecu.P2", "ecu.E2", "ecu.engine_speed", "ecu.S1"),
            selectedDisplayParameters = listOf("ecu.E2", "ecu.P2", "ecu.engine_speed", "ecu.gone"))
        assertTrue(MeasurementProfileValidator(c.vocabulary()).validate(SelectedItems.profile(s)!!).isValid)
        val d = SelectedItems.display(s, c.vocabulary()::find, c::gauge)!!
        assertIs<PresetValidation.Accepted>(DisplayPresetValidator.validate(d))
        assertEquals(listOf("Fine Learning Knock degrees 2", "Air g/s 2", "RPM rpm 0"), d.widgets.map { "${it.label} ${it.unit} ${it.decimals}" })
        assertEquals(0.0 to 300.0, d.widgets[1].min to d.widgets[1].max)
        // The user's look is used where the item has a scale; ecu.E2 has none and stays a number.
        val looks = SelectedItems.display(s.copy(selectedDisplayStyles = mapOf("ecu.P2" to "BAR", "ecu.E2" to "ANALOG", "ecu.engine_speed" to "DIGITAL")), c.vocabulary()::find, c::gauge)!!
        assertEquals(listOf("DIGITAL", "BAR", "DIGITAL"), looks.widgets.map { it.style })
        assertNull(SelectedItems.display(s.copy(selectedDisplayParameters = listOf("ecu.gone")), c.vocabulary()::find, c::gauge))
    }
}
