package io.github.zawa356.romlogger.core.vehicle.faults

import io.github.zawa356.romlogger.core.vehicle.product.DefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.InMemoryDefinitionFiles
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FaultHistoryTest {
    private val files = InMemoryDefinitionFiles()
    private fun event(at: Long, kind: FaultEventKind, vararg stored: String, ecu: String = "e") =
        FaultEvent(at, kind, ecu, true, FaultReadout(emptyList(), stored.toList()))

    @Test fun survivesARestartAndKeepsTheNewest() {
        val h = FaultHistory(files)
        for (i in 1..FaultHistory.MAX_EVENTS + 5L) assertTrue(h.add(event(i, FaultEventKind.READ, "P$i")))
        assertEquals((6..FaultHistory.MAX_EVENTS + 5L).toList(), FaultHistory(files).all().map { it.atMs })
    }

    @Test fun aFailedWriteIsReportedAndADamagedFileIsKept() {
        val broken = object : DefinitionFiles by files { override fun writeAtomically(name: String, bytes: ByteArray) = throw java.io.IOException("full") }
        val h = FaultHistory(broken)
        assertFalse(h.add(event(1, FaultEventKind.READ)))
        assertTrue(h.all().isEmpty())
        val bad = "not json".toByteArray()
        files.writeAtomically(FaultHistory.FILE, bad)
        assertTrue(FaultHistory(files).add(event(2, FaultEventKind.READ)))
        assertContentEquals(bad, files.read(FaultHistory.DAMAGED_FILE))
    }

    @Test fun aClearIsUnknownUntilItsResultIsStored() {
        val h = FaultHistory(files)
        h.add(event(1, FaultEventKind.READ, "A")); h.add(event(2, FaultEventKind.CLEAR_UNKNOWN, "A"))
        assertEquals(FaultEventKind.CLEAR_UNKNOWN, FaultHistory(files).all().last().kind)
        h.finishClear(FaultEventKind.CLEAR_ACCEPTED)
        assertEquals(FaultEventKind.CLEAR_ACCEPTED, FaultHistory(files).all().last().kind)
        h.finishClear(null)
        assertEquals(FaultEventKind.READ, h.all().single().kind)
        assertFalse(h.finishClear(null), "a reading is never removed")
    }

    @Test fun latestMarksNewCodesPerEcu() {
        assertNull(FaultHistory.latest(emptyList()))
        val r1 = event(1, FaultEventKind.READ, "A")
        assertEquals(emptySet(), FaultHistory.latest(listOf(r1))!!.new)
        val r2 = event(3, FaultEventKind.READ, "A", "B")
        assertEquals(setOf("B"), FaultHistory.latest(listOf(r1, event(2, FaultEventKind.READ, "X", ecu = "other"), r2))!!.new)
        val clear = event(4, FaultEventKind.CLEAR_ACCEPTED, "A", "B")
        assertEquals(clear, FaultHistory.latest(listOf(r1, r2, clear))!!.clearedSince)
        val after = FaultHistory.latest(listOf(r1, r2, clear, event(5, FaultEventKind.READ, "B")))!!
        assertEquals(setOf("B"), after.new)
        assertNotNull(after.clearedBefore)
        assertNull(after.clearedSince)
    }
}
