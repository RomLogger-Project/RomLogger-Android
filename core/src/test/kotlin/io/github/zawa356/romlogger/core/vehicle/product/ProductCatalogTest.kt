package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.model.StandardParameters as SP
import io.github.zawa356.romlogger.core.vehicle.EcuParameterSupport
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SYNTHETIC definitions only (invented IDs, addresses and ROM IDs; no real definition content). */
class ProductCatalogTest {
    private fun catalog(xml: String) =
        DefinitionProductCatalog.build(LoggerDefinitionParser().parse(xml.byteInputStream()), "t.xml", 1L, synthetic = true)

    private fun init(rom: String, caps: ByteArray = byteArrayOf(0xFF.toByte(), 0xFF.toByte())) =
        SsmInitResponse(ByteArray(3), rom.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), caps)

    private fun wrap(params: String, ecuparams: String = "") =
        """<logger version="t1"><protocols><protocol id="SSM"><parameters>$params</parameters><ecuparams>$ecuparams</ecuparams></protocol></protocols></logger>"""

    private fun p(id: String, name: String, conv: String, addr: String = "0x000010", extra: String = "") =
        """<parameter id="$id" name="$name" $extra><address>$addr</address><conversions>$conv</conversions></parameter>"""

    @Test fun bundledSyntheticDefinitionMapsAll12AndKnockIsEcuSpecific() {
        val c = catalog(String(SyntheticProductDefinition.bytes()))
        val items = c.items().associateBy { it.parameterId }
        assertTrue(items.keys.containsAll(SP.ECU_ALL.map { it.parameterId }))
        for (std in SP.ECU_ALL) {
            val it = items.getValue(std.parameterId)
            assertEquals(std.unit, it.unit)
            if (std == SP.KNOCK_CORRECTION) {
                assertEquals(CatalogItemKind.ECU_SPECIFIC, it.kind)
                assertFalse(it.available)
                assertEquals(UnsupportedReason.ECU_ID_MISMATCH, it.unsupported)
            } else {
                assertTrue(it.available, "${std.parameterId}: ${it.unsupported} ${it.detail}")
                assertEquals(CatalogItemKind.STANDARD, it.kind)
            }
        }
        assertEquals(12, SP.ECU_ALL.count { items.getValue(it.parameterId).unsupported in setOf(null, UnsupportedReason.ECU_ID_MISMATCH) })
        // Vocabulary includes the ECU-specific item (decided at bind) and nothing else.
        assertNotNull(c.vocabulary().find(SP.KNOCK_CORRECTION.parameterId))
        assertNull(c.vocabulary().find("X1"))
        assertNull(c.vocabulary().find("gnss.latitude"))
        // After init with the synthetic ROM ID every item is available.
        val withInit = c.items(init(SyntheticProductDefinition.ROM_ID_HEX, SyntheticSsmEcu.DEFAULT_CAPABILITIES))
        assertEquals(listOf("ecu.S90"), withInit.filter { !it.available }.map { it.parameterId }, "a calculation without a reference")
    }

    @Test fun bindRekeysToStandardIdsAndDecodes() {
        val c = catalog(String(SyntheticProductDefinition.bytes()))
        val b = c.bind(listOf(SP.ENGINE_SPEED.parameterId, SP.COOLANT_TEMP.parameterId, SP.KNOCK_CORRECTION.parameterId, "ecu.unknown"), null)
        assertEquals(listOf("ecu.engine_speed", "ecu.coolant_temp"), b.addresses.keys.toList())
        assertEquals(2000.0, b.addresses.getValue("ecu.engine_speed").decode(byteArrayOf(0x1F, 0x40)))
        assertEquals(EcuParameterSupport.DEFINITION_MISMATCH, b.statuses.getValue("ecu.knock_correction").support)
        assertEquals(EcuParameterSupport.NOT_IN_DEFINITION, b.statuses.getValue("ecu.unknown").support)
        assertEquals("C", b.statuses.getValue("ecu.coolant_temp").unit)
        // No definition IDs leak into keys or statuses.
        assertTrue(b.statuses.keys.none { it.startsWith("S") || it.startsWith("X") })
    }

    @Test fun mapsOnlyUniqueNameAndUnitMatchesWithReasons() {
        val c = catalog(wrap(
            p("A1", "Engine Speed", """<conversion units="rpm" expr="x/4" storagetype="uint16"/>""").replace("<address>", "<address length=\"2\">") +
                p("A2", "Engine Speed", """<conversion units="rpm" expr="x"/>""", "0x000020") +
                p("A3", "Vehicle Speed", """<conversion units="mph" expr="x"/>""") +
                """<parameter id="A4" name="Battery Voltage"><depends><ref parameter="A3"/></depends><conversions><conversion units="V" expr="x"/></conversions></parameter>""" +
                p("A5", "Mass Airflow", """<conversion units="g/s" expr="sqrt(x)"/>""") +
                p("A6", "Intake Air Temperature (combined)", """<conversion units="C" expr="x-40"/>""") +
                p("A7", "Coolant Temperature", """<conversion units="F" expr="x"/><conversion units="C" expr="x-40"/>"""),
        ))
        val items = c.items().associateBy { it.parameterId }
        assertEquals(UnsupportedReason.AMBIGUOUS, items.getValue("ecu.engine_speed").unsupported)
        assertEquals(UnsupportedReason.CONVERSION_UNSUPPORTED, items.getValue("ecu.vehicle_speed").unsupported, "mph is never read as km/h")
        assertEquals(UnsupportedReason.CONVERSION_UNSUPPORTED, items.getValue("ecu.battery_voltage").unsupported, "calculated")
        assertEquals(UnsupportedReason.CONVERSION_UNSUPPORTED, items.getValue("ecu.maf").unsupported, "unsafe expression")
        assertEquals(UnsupportedReason.NOT_IN_DEFINITION, items.getValue("ecu.intake_air_temp").unsupported, "combined is not IAT")
        assertTrue(items.getValue("ecu.coolant_temp").available)
        assertEquals(UnsupportedReason.NOT_IN_DEFINITION, items.getValue("ecu.afr").unsupported)
        // What no standard item takes is still offered under its own ID, with its own unit.
        assertEquals(listOf("ecu.A1", "ecu.A2", "ecu.A3", "ecu.A6"), items.values.filter { it.available }.map { it.parameterId } - "ecu.coolant_temp")
        assertEquals("mph", items.getValue("ecu.A3").unit)
        assertEquals(5, c.summary.mappedParameters)
        // Coolant binds the C conversion, not the primary F one.
        val b = c.bind(listOf("ecu.coolant_temp"), null)
        assertEquals(60.0, b.addresses.getValue("ecu.coolant_temp").decode(byteArrayOf(100)))
        assertNull(c.vocabulary().find("ecu.engine_speed"))
    }

    @Test fun ecuSpecificBindsOnlyForExactRomId() {
        val ecu = """<ecuparam id="E900" name="Feedback Knock Correction*"><ecu id="5E5E5E5E01,5E5E5E5E03"><address>0x000300</address></ecu>
              <ecu id="5E5E5E5E02"><address>0x000301</address></ecu><conversions><conversion units="degrees" expr="(x-128)/4"/></conversions></ecuparam>
            <ecuparam id="E901" name="Feedback Knock Correction (1-byte)**"><ecu id="5E5E5E5E03"><address>0x000302</address></ecu>
              <conversions><conversion units="degrees" expr="x"/></conversions></ecuparam>"""
        val c = catalog(wrap(p("A1", "Engine Speed", """<conversion units="rpm" expr="x"/>"""), ecu))
        val id = SP.KNOCK_CORRECTION.parameterId
        val before = c.items().single { it.parameterId == id }
        assertEquals(CatalogItemKind.ECU_SPECIFIC, before.kind)
        assertEquals(UnsupportedReason.ECU_ID_MISMATCH, before.unsupported)
        val b1 = c.bind(listOf(id), init("5E5E5E5E02"))
        assertEquals(listOf(0x000301), b1.addresses.getValue(id).addresses)
        assertEquals(-32.0, b1.addresses.getValue(id).decode(byteArrayOf(0)))
        val none = c.bind(listOf(id), init("5E5E5E5E09"))
        assertTrue(none.addresses.isEmpty())
        assertEquals("no address for this ECU ID", none.statuses.getValue(id).detail)
        assertEquals(UnsupportedReason.ECU_ID_MISMATCH, c.items(init("5E5E5E5E09")).single { it.parameterId == id }.unsupported)
        // Two candidates for the same ROM ID: never guessed.
        assertEquals(UnsupportedReason.AMBIGUOUS, c.items(init("5E5E5E5E03")).single { it.parameterId == id }.unsupported)
        assertTrue(c.bind(listOf(id), init("5E5E5E5E03")).addresses.isEmpty())
        // ROM IDs never appear in statuses.
        assertTrue(none.statuses.values.none { "5E5E" in it.detail })
    }

    @Test fun ecuSpecificFloatReadsFourConsecutiveBytes() {
        val ecu = """<ecuparam id="E900" name="Feedback Knock Correction (4-byte)*"><ecu id="5E5E5E5E01"><address length="4">0xFE0100</address></ecu>
              <conversions><conversion units="degrees" expr="x" storagetype="float"/></conversions></ecuparam>"""
        val c = catalog(wrap(p("A1", "Engine Speed", """<conversion units="rpm" expr="x"/>"""), ecu))
        val a = c.bind(listOf("ecu.knock_correction"), init("5E5E5E5E01")).addresses.getValue("ecu.knock_correction")
        assertEquals(listOf(0xFE0100, 0xFE0101, 0xFE0102, 0xFE0103), a.addresses)
        assertEquals(4, a.byteLength)
        assertEquals(-1.5, a.decode(byteArrayOf(0xBF.toByte(), 0xC0.toByte(), 0, 0))) // IEEE 754, big endian
    }

    @Test fun standardItemWinsOverEcuSpecific() {
        val c = catalog(wrap(p("A1", "IAM", """<conversion units="multiplier" expr="x/16"/>"""),
            """<ecuparam id="E1" name="IAM*"><ecu id="5E5E5E5E01"><address>0x000400</address></ecu><conversions><conversion units="multiplier" expr="x"/></conversions></ecuparam>"""))
        val it = c.items().single { it.parameterId == "ecu.iam" }
        assertEquals(CatalogItemKind.STANDARD, it.kind)
        assertTrue(it.available)
        assertEquals(listOf(0x000010), c.bind(listOf("ecu.iam"), init("5E5E5E5E01")).addresses.getValue("ecu.iam").addresses)
    }

    /** An ECU that reports the standard item as unsupported may still offer the ECU-specific one. */
    @Test fun unsupportedStandardItemFallsBackToTheOnlyEcuSpecificCandidate() {
        fun specific(id: String, name: String, roms: String, addr: String) =
            """<ecuparam id="$id" name="$name"><ecu id="$roms"><address length="4">$addr</address></ecu>
              <conversions><conversion units="multiplier" expr="x" storagetype="float"/></conversions></ecuparam>"""
        val c = catalog(wrap(
            p("A1", "IAM", """<conversion units="multiplier" expr="x/16"/>""", extra = """ecubyteindex="8" ecubit="0""""),
            specific("E1", "IAM (4-byte)*", "5E5E5E5E01,5E5E5E5E03", "0xFE0100") + specific("E2", "IAM*", "5E5E5E5E03", "0xFE0200"),
        ))
        val id = "ecu.iam"
        fun addresses(rom: String, caps: Int) = c.bind(listOf(id), init(rom, byteArrayOf(caps.toByte()))).addresses[id]
        fun item(rom: String, caps: Int) = c.items(init(rom, byteArrayOf(caps.toByte()))).single { it.parameterId == id }

        val a = assertNotNull(addresses("5E5E5E5E01", 0x00))
        assertEquals(listOf(0xFE0100, 0xFE0101, 0xFE0102, 0xFE0103), a.addresses)
        assertEquals(0.5, a.decode(byteArrayOf(0x3F, 0, 0, 0)))
        assertTrue(item("5E5E5E5E01", 0x00).available)
        assertEquals(CatalogItemKind.ECU_SPECIFIC, item("5E5E5E5E01", 0x00).kind)
        // The settings list the item read in its place too: it must not look unsupported there.
        assertEquals(mapOf(id to "ecu.E1"), c.standIns(init("5E5E5E5E01", byteArrayOf(0x00))))
        assertEquals(emptyMap(), c.standIns(init("5E5E5E5E01", byteArrayOf(0x01))))
        assertEquals(emptyMap(), c.standIns(init("5E5E5E5E09", byteArrayOf(0x00))))
        // The standard item stays the choice while the ECU supports it, and before the first init.
        assertEquals(listOf(0x000010), addresses("5E5E5E5E01", 0x01)?.addresses)
        assertEquals(CatalogItemKind.STANDARD, item("5E5E5E5E01", 0x01).kind)
        assertEquals(listOf(0x000010), c.bind(listOf(id), null).addresses.getValue(id).addresses)
        // No address for this ECU: the ECU's own answer stays the reason.
        assertNull(addresses("5E5E5E5E09", 0x00))
        assertEquals(UnsupportedReason.NOT_SUPPORTED_BY_ECU, item("5E5E5E5E09", 0x00).unsupported)
        // Two candidates for this ECU: never guessed.
        assertNull(addresses("5E5E5E5E03", 0x00))
        assertEquals(UnsupportedReason.AMBIGUOUS, item("5E5E5E5E03", 0x00).unsupported)
    }

    @Test fun capabilityBitClearIsNotSupportedByEcu() {
        val c = catalog(wrap(p("A1", "Coolant Temperature", """<conversion units="C" expr="x-40"/>""", extra = """ecubyteindex="8" ecubit="0"""")))
        val clear = init("5E5E5E5E01", byteArrayOf(0x00))
        val item = c.items(clear).single { it.parameterId == "ecu.coolant_temp" }
        assertFalse(item.available)
        assertEquals(UnsupportedReason.NOT_SUPPORTED_BY_ECU, item.unsupported)
        assertEquals(EcuParameterSupport.NOT_SUPPORTED, c.bind(listOf("ecu.coolant_temp"), clear).statuses.getValue("ecu.coolant_temp").support)
        assertTrue(c.items(init("5E5E5E5E01", byteArrayOf(0x01))).single { it.parameterId == "ecu.coolant_temp" }.available)
    }

    /** Newer items have their bit beyond the answer of an older ECU: it does not know them. */
    @Test fun anItemBeyondTheCapabilityBytesOfTheEcuIsUnsupported() {
        val c = catalog(wrap(p("A1", "Engine Speed", """<conversion units="rpm" expr="x"/>""") +
            p("P155", "Common Rail Pressure", """<conversion units="MPa" expr="x"/>""", extra = """ecubyteindex="60" ecubit="0"""")))
        fun item(caps: ByteArray) = c.items(init("5E5E5E5E01", caps)).single { it.parameterId == "ecu.P155" }
        assertEquals(UnsupportedReason.NOT_SUPPORTED_BY_ECU, item(ByteArray(48) { -1 }).unsupported)
        assertTrue(item(ByteArray(96) { -1 }).available)
        assertTrue(item(ByteArray(0)).available, "no capability bytes at all: unknown")
    }

    @Test fun baseNameStripsMarkersAndWidthOnly() {
        assertEquals("Feedback Knock Correction", ProductSsmVocabulary.baseName(" Feedback Knock Correction (4-byte)* "))
        assertEquals("IAM", ProductSsmVocabulary.baseName("IAM (1-byte)**"))
        assertEquals("A/F Correction #3 (16-bit ECU)", ProductSsmVocabulary.baseName("A/F Correction #3 (16-bit ECU)"))
    }
}
