package io.github.zawa356.romlogger.j2534.obd

import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A mode 01 negative response carries no PID. When it arrives after an unanswered request it
 * must not be pinned on the next PID as "ECU declared unsupported" (S2 review P2-1).
 */
class Obd2MeasurementSourceAttributionTest {
    /** Scripted transport: each send selects the responses the following receives return. */
    private class Scripted(private val script: List<List<ByteArray>>) : Obd2Transport {
        private var step = -1
        private var queue = ArrayDeque<ByteArray>()
        override fun send(request: ByteArray, functional: Boolean) {
            step++
            queue = ArrayDeque(script.getOrElse(step) { emptyList() })
        }
        override fun receive(timeoutMs: Int): ByteArray? = queue.removeFirstOrNull()
    }

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun lateNegativeResponseIsNotPinnedOnTheNextPid() {
        val transport = Scripted(
            listOf(
                emptyList(), // 0x0C: no answer in time
                listOf(b(0x7F, 0x01, 0x31)), // 0x05: the late NRC of the earlier request arrives
                listOf(b(0x41, 0x05, 0x7B)), // 0x05 again: answered
                listOf(b(0x7F, 0x01, 0x31)), // 0x0B: a negative response right after a success
            ),
        )
        val source = Obd2MeasurementSource(Obd2Client(transport, responseTimeoutMs = 20), synthetic = true)
        val rpm = source.keyOf(0x0C)
        val coolant = source.keyOf(0x05)
        val map = source.keyOf(0x0B)

        assertEquals(MissingReason.TIMEOUT, source.poll(listOf(rpm), 1).single().missingReasonOrNull)

        val ambiguous = source.poll(listOf(coolant), 2).single()
        assertNull(ambiguous.valueOrNull)
        assertEquals(MissingReason.AMBIGUOUS_RESPONSE, ambiguous.missingReasonOrNull)
        assertEquals(SupportEvidence.NO_EVIDENCE, ambiguous.reading.evidence)

        // A following negative response is still not attributable; a success re-establishes sync.
        assertEquals(83.0, source.poll(listOf(coolant), 3).single().valueOrNull)
        val declared = source.poll(listOf(map), 4).single()
        assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, declared.missingReasonOrNull)
        assertEquals(SupportEvidence.ECU_DECLARED_UNSUPPORTED, declared.reading.evidence)
    }
}
