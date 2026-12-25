package io.github.zawa356.romlogger.j2534.openportcan

import io.github.zawa356.romlogger.j2534.api.J2534Protocol.ISO15765
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanRecord.Kind
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals

/** The backend's own joining of message parts, for wires that report parts. SYNTHETIC. */
class OpenPortCanBackendTailTest {
    private val records = ArrayDeque<OpenPortCanRecord>()
    private val wire = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(OpenPortCanWire::class.java)) { _, m, _ ->
        when (m.name) {
            "open" -> "synthetic"
            "poll" -> records.removeFirstOrNull()
            "startFilter" -> 0
            "getDeliversWholeMessages" -> false
            else -> null
        }
    } as OpenPortCanWire
    private val channel = OpenPortCanBackendCandidate.overParts(wire).also { it.open() }.connect(ISO15765, 0, 500_000)

    private fun rec(kind: Kind, us: Long, vararg data: Int) =
        OpenPortCanRecord(ISO15765, kind, false, us, J2534CanData.build(0x7E8, ByteArray(data.size) { data[it].toByte() }))

    private fun answers(vararg r: OpenPortCanRecord): List<String> {
        records.addAll(r)
        val out = mutableListOf<String>()
        while (records.isNotEmpty()) channel.receive(0)?.let { m -> if (m.rxStatus == 0) out += J2534CanData.payload(m.data).joinToString("") { "%02X".format(it) } }
        return out
    }

    private fun ask() = channel.transmit(PassThruMsg(ISO15765, 0, 0x40, 0, J2534CanData.build(0x7E0, byteArrayOf(1, 0x0C))), 100)

    @Test fun `tail of an earlier or beheaded answer is not a complete answer`() {
        assertEquals(emptyList(), answers(rec(Kind.MESSAGE_START, 1), rec(Kind.MESSAGE_PART, 2, 1, 2, 3)))
        ask()
        assertEquals(emptyList(), answers(rec(Kind.MESSAGE_END, 3, 0x41, 0x0C, 0x30, 0x31)))
        assertEquals(emptyList(), answers(rec(Kind.MESSAGE_PART, 4, 1, 2, 3), rec(Kind.MESSAGE_END, 5, 0x41, 0x0C, 0x30, 0x31)))
        assertEquals(listOf("410C1AF8"), answers(rec(Kind.MESSAGE_END, 6, 0x41, 0x0C, 0x1A, 0xF8)))
        assertEquals(listOf("0102030405060708"), answers(rec(Kind.MESSAGE_START, 7), rec(Kind.MESSAGE_PART, 8, 1, 2, 3, 4, 5, 6), rec(Kind.MESSAGE_END, 9, 7, 8)))
    }
}
