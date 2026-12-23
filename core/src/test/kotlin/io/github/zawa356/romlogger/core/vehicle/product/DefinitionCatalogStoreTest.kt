package io.github.zawa356.romlogger.core.vehicle.product

import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.util.Clock
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** SYNTHETIC definitions only. */
class DefinitionCatalogStoreTest {
    private val clock = Clock { 42_000L }
    private val good = """<logger version="v1"><protocols><protocol id="SSM"><parameters>
        <parameter id="A1" name="Engine Speed"><address length="2">0x000010</address><conversions><conversion units="rpm" expr="x/4" storagetype="uint16"/></conversions></parameter>
        </parameters></protocol></protocols></logger>""".toByteArray()
    private val good2 = String(good).replace("v1", "v2").toByteArray()

    private fun rejected(store: DefinitionCatalogStore, bytes: ByteArray): String =
        assertIs<ImportResult.Rejected>(store.import("x.xml", bytes)).reason

    @Test fun importPersistsAndRestores() {
        val files = InMemoryDefinitionFiles()
        val s = DefinitionCatalogStore(files, clock)
        assertNull(s.active())
        val c = assertIs<ImportResult.Imported>(s.import("my\ndef.xml", good)).catalog
        assertSame(c, s.active())
        assertEquals(LoggerDefinitionParser.sha256Hex(good), c.summary.fingerprint)
        assertEquals("mydef.xml", c.summary.fileLabel)
        assertEquals(42_000L, c.summary.importedAtMs)
        assertEquals("v1", c.summary.version)
        assertEquals(1, c.summary.mappedParameters)
        assertEquals(false, c.summary.synthetic)
        // Fresh process.
        val r = DefinitionCatalogStore(files, Clock { 99L }).active()
        assertNotNull(r)
        assertEquals(c.summary, r.summary)
        // Replace: old XML removed, only the new one + meta remain.
        assertIs<ImportResult.Imported>(s.import("b.xml", good2))
        assertEquals(setOf(DefinitionCatalogStore.META_FILE, DefinitionCatalogStore.xmlName(LoggerDefinitionParser.sha256Hex(good2))), files.names())
        s.clear()
        assertNull(s.active())
        assertTrue(files.names().isEmpty())
    }

    @Test fun rejectsUnsafeOrUnusableInputAndKeepsOldCatalog() {
        val files = InMemoryDefinitionFiles()
        val s = DefinitionCatalogStore(files, clock)
        val old = assertIs<ImportResult.Imported>(s.import("a.xml", good)).catalog
        val before = files.names().associateWith { files.read(it)!!.toList() }
        val cases = listOf(
            ByteArray(DefinitionCatalogStore.MAX_DEFINITION_BYTES + 1) { ' '.code.toByte() } to "大きすぎ",
            ByteArray(0) to "空",
            """<?xml version="1.0"?><!DOCTYPE logger [<!ENTITY x SYSTEM "file:///etc/passwd">]><logger>&x;</logger>""".toByteArray() to "ENTITY",
            """<!DOCTYPE logger [<!ELEMENT logger ANY><?x y?>]><logger/>""".toByteArray() to "DOCTYPE",
            String(good).replace("Engine Speed", "Engine\u0000Speed").toByteArray() to "UTF-8",
            "<logger><protocols><protocol id=\"SSM\">".toByteArray() to "構文",
            "<notlogger/>".toByteArray() to "<logger>",
            """<logger><protocols><protocol id="OBD"><parameters><parameter id="O1" name="Engine Speed"><address>0x0C</address><conversions><conversion units="rpm" expr="x"/></conversions></parameter></parameters></protocol></protocols></logger>""".toByteArray() to "SSM",
            """<logger><protocols><protocol id="SSM"><parameters><parameter id="Z1" name="Something Else"><address>0x01</address><conversions><conversion units="x" expr="sqrt(x)"/></conversions></parameter></parameters></protocol></protocols></logger>""".toByteArray() to "読み取れる ECU 項目",
        )
        for ((bytes, expect) in cases) {
            val reason = rejected(s, bytes)
            assertTrue(expect in reason, "expected '$expect' in: $reason")
            assertSame(old, s.active())
        }
        assertEquals(before, files.names().associateWith { files.read(it)!!.toList() })
    }

    /** rc.1 on the X10: the owner's definition has its DTD inside the file and was refused. */
    @Test fun importsAndRestoresADefinitionWithItsDtdInside() {
        val text = String(good)
        val at = text.indexOf("<logger")
        val withDtd = (text.substring(0, at) + "<!DOCTYPE logger [\n<!ELEMENT logger ( protocols ) >\n<!ATTLIST logger version CDATA #IMPLIED >\n]>\n" +
            text.substring(at)).toByteArray()
        val files = InMemoryDefinitionFiles()
        val plain = assertIs<ImportResult.Imported>(DefinitionCatalogStore(InMemoryDefinitionFiles(), clock).import("a.xml", good)).catalog
        val c = assertIs<ImportResult.Imported>(DefinitionCatalogStore(files, clock).import("a.xml", withDtd)).catalog
        assertEquals(plain.summary.mappedParameters, c.summary.mappedParameters)
        // The original bytes are stored, so a restart validates the same file again.
        assertTrue(files.read(DefinitionCatalogStore.xmlName(LoggerDefinitionParser.sha256Hex(withDtd)))!!.contentEquals(withDtd))
        assertEquals(c.summary, assertNotNull(DefinitionCatalogStore(files, clock).active()).summary)
    }

    @Test fun writeFailureKeepsOldCatalogAndFiles() {
        val files = InMemoryDefinitionFiles()
        val s = DefinitionCatalogStore(files, clock)
        val old = assertIs<ImportResult.Imported>(s.import("a.xml", good)).catalog
        val failingMeta = object : DefinitionFiles by files {
            override fun writeAtomically(name: String, bytes: ByteArray) {
                if (name == DefinitionCatalogStore.META_FILE) throw IOException("disk full")
                files.writeAtomically(name, bytes)
            }
        }
        val s2 = DefinitionCatalogStore(failingMeta, clock)
        assertEquals(old.summary, s2.active()?.summary)
        val r = assertIs<ImportResult.Rejected>(s2.import("b.xml", good2))
        assertTrue("保存" in r.reason)
        assertEquals(old.summary, s2.active()?.summary)
        assertEquals(setOf(DefinitionCatalogStore.META_FILE, DefinitionCatalogStore.xmlName(old.summary.fingerprint)), files.names())
        assertEquals(old.summary, DefinitionCatalogStore(files, clock).active()?.summary)
    }

    @Test fun corruptOrMismatchingFilesRestoreNullWithoutDeleting() {
        val files = InMemoryDefinitionFiles()
        val fp = assertIs<ImportResult.Imported>(DefinitionCatalogStore(files, clock).import("a.xml", good)).catalog.summary.fingerprint
        // XML altered on disk -> fingerprint mismatch.
        files.writeAtomically(DefinitionCatalogStore.xmlName(fp), good2)
        val s = DefinitionCatalogStore(files, clock)
        assertNull(s.active())
        assertEquals("fingerprint mismatch", s.restoreProblem)
        assertEquals(2, files.names().size)
        // Corrupt metadata.
        files.writeAtomically(DefinitionCatalogStore.META_FILE, "garbage".toByteArray())
        val s2 = DefinitionCatalogStore(files, clock)
        assertNull(s2.active())
        assertEquals("metadata corrupt", s2.restoreProblem)
        // Missing XML.
        val f3 = InMemoryDefinitionFiles()
        DefinitionCatalogStore(f3, clock).import("a.xml", good)
        f3.delete(DefinitionCatalogStore.xmlName(fp))
        assertNull(DefinitionCatalogStore(f3, clock).active())
        assertEquals(setOf(DefinitionCatalogStore.META_FILE), f3.names())
    }

    @Test fun bundledSyntheticIsAlwaysLabelledSynthetic() {
        val s = DefinitionCatalogStore(InMemoryDefinitionFiles(), clock)
        val c = assertIs<ImportResult.Imported>(s.import("looks-real.xml", SyntheticProductDefinition.bytes(), synthetic = false)).catalog
        assertTrue(c.summary.synthetic)
        assertEquals("synthetic-s6-1", c.summary.version)
        assertEquals(SyntheticProductDefinition.fingerprint(), c.summary.fingerprint)
    }

    @Test fun directoryFilesAreAtomicAndNameChecked() {
        val dir = Files.createTempDirectory("defs").toFile()
        try {
            val f = DirectoryDefinitionFiles(java.io.File(dir, "definitions"))
            val s = DefinitionCatalogStore(f, clock)
            assertIs<ImportResult.Imported>(s.import("a.xml", good))
            assertNotNull(DefinitionCatalogStore(DirectoryDefinitionFiles(java.io.File(dir, "definitions")), clock).active())
            assertTrue(java.io.File(dir, "definitions").listFiles()!!.none { it.name.endsWith(".tmp") })
            kotlin.test.assertFailsWith<IllegalArgumentException> { f.read("../x") }
            kotlin.test.assertFailsWith<IllegalArgumentException> { f.writeAtomically("a/b", ByteArray(1)) }
        } finally {
            dir.deleteRecursively()
        }
    }
}
