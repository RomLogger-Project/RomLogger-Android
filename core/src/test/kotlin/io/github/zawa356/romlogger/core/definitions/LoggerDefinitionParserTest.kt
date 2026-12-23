package io.github.zawa356.romlogger.core.definitions

import io.github.zawa356.romlogger.core.definitions.DefinedParameterKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LoggerDefinitionParserTest {
    private val fixture: ByteArray = javaClass.getResourceAsStream("/definitions/synthetic_logger_definition.xml")!!.readBytes()
    private fun parse(s: String, limits: DefinitionLimits = DefinitionLimits()) =
        LoggerDefinitionParser(limits).parse(s.byteInputStream())

    @Test fun parsesFixture() {
        val d = LoggerDefinitionParser().parse(fixture.inputStream())
        assertEquals("synthetic-0.1", d.version)
        assertEquals(listOf("SSM", "OBD"), d.protocols.map { it.id })
        assertEquals(5, d.protocols[0].parameterCount, "four parameters and one switch")
        assertEquals(LoggerDefinitionParser.sha256Hex(fixture), d.fingerprint)
        assertEquals(64, d.fingerprint.length)

        val t1 = d.find("SSM", "T1")!!
        assertEquals("Test Engine Speed", t1.name)
        assertEquals(DefinedParameterKind.STANDARD, t1.kind)
        assertEquals(listOf(DefinedAddress(0xA000, 2)), t1.addresses)
        assertEquals("rpm", t1.primaryUnit)
        assertEquals("uint16", t1.conversions[0].storageType)
        assertEquals("big", t1.conversions[0].endian)
        assertEquals(1000.0, t1.conversions[0].expression!!.evaluate(4000.0))

        val t2 = d.find("SSM", "T2")!!
        assertEquals(listOf("C", "F"), t2.units)
        assertEquals(212.0, t2.conversions[1].expression!!.evaluate(140.0))

        val t3 = d.find("SSM", "T3")!!
        assertTrue(t3.isCalculated)
        assertEquals(listOf("T1", "T2"), t3.dependsOn)
        assertFalse(t3.conversions[0].isEvaluable, "parameter references are not evaluated")

        val e1 = d.find("SSM", "E1")!!
        assertEquals(DefinedParameterKind.ECU_SPECIFIC, e1.kind)
        assertEquals(listOf(DefinedAddress(0xFF0010, 4)), e1.addressesFor("0000000002"))
        assertEquals(listOf(DefinedAddress(0xFF0020, 4)), e1.addressesFor("0000000003"))
        assertTrue(e1.addressesFor("9999999999").isEmpty())

        // Same ID in another protocol is a different parameter.
        assertEquals("OBD Test Speed", d.find("OBD", "T1")!!.name)
        assertEquals(DefinedParameterKind.SWITCH, d.find("SSM", "S1")!!.kind)

        val cat = d.catalog("SSM")
        assertEquals("rpm", cat.find("T1")!!.unit)
        assertNull(cat.find("missing"))
    }

    @Test fun fingerprintChangesWithBytes() {
        val a = LoggerDefinitionParser().parse(fixture.inputStream()).fingerprint
        val b = LoggerDefinitionParser().parse((String(fixture) + "\n").byteInputStream()).fingerprint
        assertTrue(a != b)
    }

    @Test fun rejectsXxeExternalEntity() {
        val xxe = """<?xml version="1.0"?>
            <!DOCTYPE logger [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <logger><protocols><protocol id="P"><parameters>
            <parameter id="A" name="&xxe;"><address>0x01</address><conversions><conversion units="u" expr="x"/></conversions></parameter>
            </parameters></protocol></protocols></logger>"""
        assertFailsWith<DefinitionParseException> { parse(xxe) }
    }

    @Test fun rejectsBillionLaughs() {
        val bomb = buildString {
            append("<?xml version=\"1.0\"?>\n<!DOCTYPE lolz [\n<!ENTITY lol \"lol\">\n")
            for (i in 1..9) append("<!ENTITY lol$i \"" + "&lol${if (i == 1) "" else i - 1};".repeat(10) + "\">\n")
            append("]>\n<logger version=\"&lol9;\"><protocols><protocol id=\"P\"/></protocols></logger>")
        }
        assertFailsWith<DefinitionParseException> { parse(bomb) }
    }

    @Test fun acceptsOnlyTheSimpleRomRaiderDoctype() {
        val body = "<logger version=\"370\"><protocols><protocol id=\"SSM\"><parameters><parameter id=\"P8\" name=\"Engine Speed\">" +
            "<address length=\"2\">0x00000E</address><conversions><conversion units=\"rpm\" expr=\"x/4\"/></conversions></parameter>" +
            "</parameters></protocol></protocols></logger>"
        // RomRaider logger definitions start like this; the DTD is never read.
        val d = parse("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE logger SYSTEM \"logger.dtd\">\n$body")
        assertEquals("P8", d.parameters.single().id)
        assertNotNull(parse("<!DOCTYPE logger>$body"))
        assertFailsWith<DefinitionParseException>("other root") { parse("<!DOCTYPE x SYSTEM \"logger.dtd\">$body") }
        assertFailsWith<DefinitionParseException>("two doctypes") { parse("<!DOCTYPE logger><!DOCTYPE logger>$body") }
        assertFailsWith<DefinitionParseException> { parse("<?xml version=\"1.0\"?><!doctype logger SYSTEM \"http://example.invalid/x.dtd\"><logger/>") }
        assertFailsWith<DefinitionParseException> { parse("<!DOCTYPE x [<!ENTITY % p SYSTEM \"http://example.invalid/p\"> %p;]><logger/>") }
        assertFailsWith<DefinitionParseException>("entity without doctype") { parse("<logger><!ENTITY a \"b\"></logger>") }
    }

    /** Structure of the DTD inside real RomRaider definitions (v370); the content is synthetic. */
    private val realShapeSubset = """
        <!ELEMENT address ( #PCDATA ) >
        <!ATTLIST address length CDATA #IMPLIED >
        <!ATTLIST address bit ( 0 | 1 | 2 ) #IMPLIED >

        <!ELEMENT ref EMPTY >
        <!ATTLIST ref parameter IDREF #IMPLIED >
        <!ELEMENT conversion ( replace* ) >
        <!ATTLIST conversion format ( 0 | 0.0 | 0.00) #REQUIRED >
        <!ELEMENT parameter ( ( address+, conversions?) | (depends, conversions?) ) >
        <!ATTLIST parameter id ID #REQUIRED
                            name CDATA #REQUIRED >
        <!ELEMENT logger ( protocols ) >
        """

    private fun withDoctype(doctype: String) = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!--synthetic header-->\n$doctype\n" +
        "<logger version=\"370\"><protocols><protocol id=\"SSM\"><parameters><parameter id=\"P8\" name=\"Engine Speed\">" +
        "<address length=\"2\">0x00000E</address><conversions><conversion units=\"rpm\" expr=\"x/4\"/></conversions></parameter>" +
        "</parameters></protocol></protocols></logger>"

    @Test fun acceptsAnInternalSubsetOfPlainElementAndAttlistDeclarations() {
        for (doctype in listOf("<!DOCTYPE logger [$realShapeSubset]>", "<!DOCTYPE logger[]>", "<!DOCTYPE logger [ ] >",
            "<!DOCTYPE logger [${realShapeSubset.replace("\n", "\r\n")}]>")) {
            val xml = withDoctype(doctype)
            val d = parse(xml)
            assertEquals("370", d.version, doctype)
            assertEquals("P8", d.parameters.single().id)
            assertEquals(LoggerDefinitionParser.sha256Hex(xml.toByteArray()), d.fingerprint, "fingerprint is over the original bytes")
        }
    }

    @Test fun acceptsALargeInternalSubset() {
        val many = "<!ELEMENT a ( b | c ) >\n".repeat(50_000)
        assertEquals("P8", parse(withDoctype("<!DOCTYPE logger [$many]>")).parameters.single().id)
        val long = "<!ELEMENT a ( b${" | c".repeat(200_000)} ) >"
        assertEquals("P8", parse(withDoctype("<!DOCTYPE logger [$long]>")).parameters.single().id)
    }

    @Test fun rejectsEverythingElseInAnInternalSubset() {
        val ok = "<!ELEMENT logger ANY>"
        val bad = mapOf(
            "general entity" to "<!DOCTYPE logger [$ok<!ENTITY a \"b\">]>",
            "external entity" to "<!DOCTYPE logger [$ok<!ENTITY a SYSTEM \"file:///etc/passwd\">]>",
            "parameter entity" to "<!DOCTYPE logger [<!ENTITY % p SYSTEM \"http://example.invalid/p\">%p;]>",
            "parameter reference" to "<!DOCTYPE logger [$ok%p;]>",
            "parameter reference in a declaration" to "<!DOCTYPE logger [<!ELEMENT logger %p;>]>",
            "notation" to "<!DOCTYPE logger [$ok<!NOTATION n SYSTEM \"x\">]>",
            "notation attribute" to "<!DOCTYPE logger [<!ATTLIST logger a NOTATION (n) #IMPLIED>]>",
            "entity attribute" to "<!DOCTYPE logger [<!ATTLIST logger a ENTITY #IMPLIED>]>",
            "entities attribute" to "<!DOCTYPE logger [<!ATTLIST logger a ENTITIES #IMPLIED>]>",
            "processing instruction" to "<!DOCTYPE logger [$ok<?x y?>]>",
            "comment" to "<!DOCTYPE logger [$ok<!-- c -->]>",
            "default value" to "<!DOCTYPE logger [<!ATTLIST logger version CDATA \"9\">]>",
            "default value, single quotes" to "<!DOCTYPE logger [<!ATTLIST logger version CDATA '9'>]>",
            "fixed value" to "<!DOCTYPE logger [<!ATTLIST logger version CDATA #FIXED \"9\">]>",
            "conditional section" to "<!DOCTYPE logger [<![INCLUDE[$ok]]>]>",
            "text" to "<!DOCTYPE logger [$ok x]>",
            "other declaration name" to "<!DOCTYPE logger [<!ELEMENTX logger ANY>]>",
            "nested doctype" to "<!DOCTYPE logger [$ok<!DOCTYPE logger>]>",
            "second doctype" to "<!DOCTYPE logger [$ok]><!DOCTYPE logger>",
            "other root" to "<!DOCTYPE x [$ok]>",
            "external DTD and internal subset" to "<!DOCTYPE logger SYSTEM \"logger.dtd\" [$ok]>",
            "unclosed declaration" to "<!DOCTYPE logger [<!ELEMENT logger ANY",
            "unclosed subset" to "<!DOCTYPE logger [$ok",
            "no closing bracket" to "<!DOCTYPE logger [$ok]",
        )
        for ((what, doctype) in bad) {
            // The rejection must come from the byte-level check: Android's parser may ignore the hardening features.
            val e = assertFailsWith<DefinitionParseException>(what) { parse(withDoctype(doctype)) }
            assertTrue("DOCTYPE is not allowed" in e.message!! || "ENTITY declarations" in e.message!!, "$what: ${e.message}")
        }
    }

    @Test fun realWorldShapesLongEcuIdListsLongDescAndBadEntriesAreTolerated() {
        val ids = (1..3000).joinToString(",") { "%010X".format(it) }
        val xml = """<logger><protocols><protocol id="SSM"><parameters>
            <parameter id="P8" name="Engine Speed" desc="${"d".repeat(2000)}"><address length="2">0x00000E</address>
              <conversions><conversion units="rpm" expr="x/4" format="0"/></conversions></parameter>
            <parameter id="PBAD" name="broken"><address>nothex</address><conversions><conversion units="u" expr="x"/></conversions></parameter>
            </parameters><ecuparams>
            <ecuparam id="E1" name="Long list"><ecu id="$ids"><address>0x020000</address></ecu>
              <conversions><conversion units="u" expr="x"/></conversions></ecuparam>
            </ecuparams></protocol></protocols></logger>"""
        val d = parse(xml)
        assertEquals(listOf("P8"), d.parametersOf("SSM").filter { it.kind == DefinedParameterKind.STANDARD }.map { it.id })
        assertEquals(1, d.skippedParameters, "only PBAD is skipped")
        assertEquals(3000, d.find("SSM", "E1")!!.ecuAddresses.size)
        assertEquals(512, d.find("SSM", "P8")!!.description!!.length, "long desc truncated, not rejected")
    }

    @Test fun rejectsXInclude() {
        val xi = """<logger xmlns:xi="http://www.w3.org/2001/XInclude"><protocols><protocol id="P"><parameters>
            <parameter id="A" name="a"><address>0x01</address><conversions><conversion units="u" expr="x"/></conversions>
            <xi:include href="file:///etc/passwd" parse="text"/></parameter></parameters></protocol></protocols></logger>"""
        // XInclude is not processed: the element is simply ignored and no file content appears.
        val d = parse(xi)
        assertFalse(d.parameters.single().name.contains("root"))
    }

    @Test fun readsTheEncodingAliasUtf8WithAndWithoutBom() {
        val xml = "<?xml version=\"1.0\" encoding=\"UTF8\"?>\n<!DOCTYPE logger [\n<!ELEMENT logger ANY>\n]>\n" +
            "<logger version=\"1\"><protocols><protocol id=\"SSM\"><parameters><parameter id=\"P8\" name=\"エンジン回転数\">" +
            "<address>0x00000E</address><conversions><conversion units=\"rpm\" expr=\"x/4\"/></conversions></parameter>" +
            "</parameters></protocol></protocols></logger>"
        for (text in listOf(xml, "\uFEFF$xml")) assertEquals("エンジン回転数", parse(text).parameters.single().name)
    }

    @Test fun rejectsNonUtf8Encodings() {
        val utf16 = "\uFEFF<logger/>".toByteArray(Charsets.UTF_16)
        assertFailsWith<DefinitionParseException> { LoggerDefinitionParser().parse(utf16.inputStream()) }
        assertFailsWith<DefinitionParseException> { parse("<?xml version=\"1.0\" encoding=\"UTF-7\"?><logger/>") }
        // UTF-16 without BOM starts with '<' 0x00: refused (the ASCII DOCTYPE/ENTITY scan cannot see it).
        val noBom = "<logger/>".toByteArray(Charsets.UTF_16LE)
        assertFailsWith<DefinitionParseException> { LoggerDefinitionParser().parse(noBom.inputStream()) }
    }

    @Test fun enforcesSizeAndCountLimits() {
        assertFailsWith<DefinitionParseException> {
            LoggerDefinitionParser(DefinitionLimits(maxBytes = 1024)).parse(fixture.inputStream())
        }
        assertFailsWith<DefinitionParseException> {
            LoggerDefinitionParser(DefinitionLimits(maxParameters = 3)).parse(fixture.inputStream())
        }
        assertFailsWith<DefinitionParseException> { parse("") }
        assertNotNull(LoggerDefinitionParser(DefinitionLimits(maxParameters = 6)).parse(fixture.inputStream()))
    }

    @Test fun rejectsMalformedStructureAndSkipsUnreadableEntries() {
        val p = "<parameter id=\"A\" name=\"a\">%s<conversions><conversion units=\"u\" expr=\"x\"/></conversions></parameter>"
        fun doc(vararg params: String) = "<logger><protocols><protocol id=\"P\"><parameters>${params.joinToString("")}</parameters></protocol></protocols></logger>"
        assertFailsWith<DefinitionParseException> { parse("<notlogger/>") }
        assertFailsWith<DefinitionParseException> { parse("<logger><protocols/></logger>") }
        assertFailsWith<DefinitionParseException> { parse("<logger><unclosed></logger>") }
        assertFailsWith<DefinitionParseException> { parse("garbage") }
        // One unreadable entry is skipped and counted; it is never half-read.
        for ((what, entry) in listOf(
            "bad address" to p.format("<address>123</address>"),
            "address range" to p.format("<address>0x1FFFFFFFF</address>"),
            "bad length" to p.format("<address length=\"99\">0x01</address>"),
            "no address" to p.format(""),
            "no conversion" to "<parameter id=\"A\" name=\"a\"><address>0x01</address></parameter>",
            "missing name" to "<parameter id=\"A\"><address>0x01</address><conversions><conversion units=\"u\" expr=\"x\"/></conversions></parameter>",
        )) {
            val d = parse(doc(entry))
            assertTrue(d.parameters.isEmpty(), what)
            assertEquals(1, d.skippedParameters, what)
        }
        // A duplicate ID is ambiguous: neither entry is used (never silently the first one).
        val dup = parse(doc(p.format("<address>0x01</address>"), p.format("<address>0x02</address>")))
        assertTrue(dup.parameters.isEmpty())
        assertEquals(2, dup.skippedParameters)
        // A broken first entry does not shadow a valid second entry with the same ID.
        val fixed = parse(doc(p.format("<address>nothex</address>"), p.format("<address>0x02</address>")))
        assertEquals(0x02L, fixed.parameters.single().addresses.single().address)
        assertEquals(1, fixed.skippedParameters)
        val e = parse("<logger><protocols><protocol id=\"P\"><ecuparams><ecuparam id=\"E\" name=\"e\"><conversions><conversion units=\"u\" expr=\"x\"/></conversions></ecuparam></ecuparams></protocol></protocols></logger>")
        assertEquals(1, e.skippedParameters, "ecuparam without ecu")
    }
}
