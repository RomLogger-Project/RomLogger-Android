package io.github.zawa356.romlogger.j2534.diag

import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmErrorKind
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.obd.Obd2Client
import io.github.zawa356.romlogger.j2534.obd.Obd2Result
import io.github.zawa356.romlogger.j2534.obd.Obd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2Value
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class OutcomeClassifierTest {
    private fun missing(r: Reading) = assertIs<Reading.Missing>(r)

    @Test fun `J2534 status maps by phase and never to unsupported`() {
        assertNull(OutcomeClassifier.j2534Reason(J2534Status.STATUS_NOERROR))
        assertEquals(MissingReason.ADAPTER_ABSENT, OutcomeClassifier.j2534Reason(J2534Status.ERR_DEVICE_NOT_CONNECTED, LinkPhase.OPENING))
        assertEquals(MissingReason.LINK_DOWN, OutcomeClassifier.j2534Reason(J2534Status.ERR_DEVICE_NOT_CONNECTED))
        assertEquals(MissingReason.LINK_DOWN, OutcomeClassifier.j2534Reason(J2534Status.ERR_INVALID_CHANNEL_ID))
        assertEquals(MissingReason.TIMEOUT, OutcomeClassifier.j2534Reason(J2534Status.ERR_TIMEOUT))
        assertEquals(MissingReason.TIMEOUT, OutcomeClassifier.j2534Reason(J2534Status.ERR_BUFFER_EMPTY))
        assertEquals(MissingReason.REFUSED_BY_POLICY, OutcomeClassifier.j2534Reason(J2534Status.ERR_INVALID_MSG))
        assertEquals(MissingReason.AMBIGUOUS_RESPONSE, OutcomeClassifier.j2534Reason(J2534Status.ERR_BUFFER_OVERFLOW))
        assertEquals(MissingReason.NOT_ATTEMPTED, OutcomeClassifier.j2534Reason(J2534Status.ERR_NOT_SUPPORTED))
        val unsupportedish = setOf(MissingReason.NOT_SUPPORTED_BY_ECU, MissingReason.POSSIBLY_UNSUPPORTED)
        for (st in 0x01..0x1A) for (ph in LinkPhase.values()) assert(OutcomeClassifier.j2534Reason(st, ph) !in unsupportedish)
    }

    @Test fun `NRC 11 12 31 declare unsupported, other NRCs are only negative responses`() {
        for (nrc in listOf(0x11, 0x12, 0x31)) {
            val m = missing(OutcomeClassifier.obd2(Obd2Result.Negative(0x01, nrc)))
            assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, m.reason)
            assertEquals(SupportEvidence.ECU_DECLARED_UNSUPPORTED, m.evidence)
        }
        for (nrc in listOf(0x10, 0x13, 0x21, 0x22, 0x78, 0x7F)) {
            val m = missing(OutcomeClassifier.obd2(Obd2Result.Negative(0x01, nrc)))
            assertEquals(MissingReason.NEGATIVE_RESPONSE, m.reason, "NRC 0x%02X".format(nrc))
            assertEquals(SupportEvidence.NO_EVIDENCE, m.evidence)
        }
    }

    @Test fun `every Obd2Result case has its own reason`() {
        val ok = OutcomeClassifier.obd2(Obd2Result.Ok(Obd2Value(0x0D, "speed", 60.0, "km/h", byteArrayOf(0x3C))))
        assertEquals(60.0, assertIs<Reading.Value>(ok).value)
        assertEquals(listOf<Byte>(0x3C), ok.raw)
        assertEquals(SupportEvidence.OBSERVED_RESPONSE, ok.evidence)
        // A non-finite decode is missing, not a number.
        assertEquals(MissingReason.DECODE_FAILED, missing(OutcomeClassifier.obd2(Obd2Result.Ok(Obd2Value(0x0D, "x", Double.NaN, "", byteArrayOf())))).reason)

        val unsupported = Obd2Result.Unsupported("free text the classifier does not parse")
        val byBitmap = missing(OutcomeClassifier.obd2(unsupported, EcuDeclaration.UNSUPPORTED))
        assertEquals(MissingReason.NOT_SUPPORTED_BY_ECU, byBitmap.reason)
        assertEquals(SupportEvidence.ECU_DECLARED_UNSUPPORTED, byBitmap.evidence)
        assertEquals(MissingReason.NOT_DEFINED, missing(OutcomeClassifier.obd2(unsupported, hasClientDecoder = false)).reason)
        // Without a structured basis the classifier does not claim an ECU statement.
        val unknown = missing(OutcomeClassifier.obd2(unsupported))
        assertEquals(MissingReason.NOT_ATTEMPTED, unknown.reason)
        assertEquals(SupportEvidence.NO_EVIDENCE, unknown.evidence)

        val silent = missing(OutcomeClassifier.obd2(Obd2Result.NoResponse(100)))
        assertEquals(MissingReason.TIMEOUT, silent.reason)
        assertEquals(SupportEvidence.NO_EVIDENCE, silent.evidence)
        assertEquals(SupportEvidence.ECU_DECLARED_SUPPORTED, missing(OutcomeClassifier.obd2(Obd2Result.NoResponse(100), EcuDeclaration.SUPPORTED)).evidence)
        assertEquals(MissingReason.UNEXPECTED_RESPONSE, missing(OutcomeClassifier.obd2(Obd2Result.NoResponse(100), rx = Obd2RxObservation(2, 0))).reason)

        val decode = missing(OutcomeClassifier.obd2(Obd2Result.DecodeError("short", byteArrayOf(0x41, 0x0C, 0x1A))))
        assertEquals(MissingReason.DECODE_FAILED, decode.reason)
        assertEquals(SupportEvidence.OBSERVED_RESPONSE, decode.evidence)
        assertEquals(false, decode.detail.contains("1A", ignoreCase = true), "no payload bytes in the detail")

        assertEquals(MissingReason.LINK_DOWN, missing(OutcomeClassifier.obd2(Obd2Result.TransportError(J2534Status.ERR_DEVICE_NOT_CONNECTED, "x"))).reason)
        assertEquals(MissingReason.TIMEOUT, missing(OutcomeClassifier.obd2(Obd2Result.TransportError(J2534Status.ERR_TIMEOUT, "x"))).reason)
        assertEquals(MissingReason.REFUSED_BY_POLICY, missing(OutcomeClassifier.obd2(Obd2Result.Refused("mode 04"))).reason)
    }

    @Test fun `response pending without a final answer is a negative response, seen through the probe`() {
        // Scripted transport: one 7F 01 78, then silence.
        val script = ArrayDeque(listOf(byteArrayOf(0x7F, 0x01, 0x78)))
        val probe = Obd2RxProbe(object : Obd2Transport {
            override fun send(request: ByteArray, functional: Boolean) = Unit
            override fun receive(timeoutMs: Int): ByteArray? = script.removeFirstOrNull()
        })
        val client = Obd2Client(probe, responseTimeoutMs = 20, pendingTimeoutMs = 20)
        probe.begin()
        val r = client.readPid(0x0D)
        assertIs<Obd2Result.NoResponse>(r)
        assertEquals(Obd2RxObservation(1, 1), probe.observation())
        assertEquals(MissingReason.NEGATIVE_RESPONSE, missing(OutcomeClassifier.obd2(r, rx = probe.observation())).reason)
    }

    @Test fun `SSM error kinds and product codes`() {
        assertEquals(MissingReason.TIMEOUT, OutcomeClassifier.ssmError(SsmErrorKind.TIMEOUT))
        assertEquals(MissingReason.LINK_DOWN, OutcomeClassifier.ssmError(SsmErrorKind.TRANSPORT))
        assertEquals(MissingReason.MALFORMED_FRAME, OutcomeClassifier.ssmError(SsmErrorKind.CHECKSUM_MISMATCH))
        assertEquals(MissingReason.MALFORMED_FRAME, OutcomeClassifier.ssmError(SsmErrorKind.GARBAGE))
        assertEquals(MissingReason.UNEXPECTED_RESPONSE, OutcomeClassifier.ssmError(SsmErrorKind.UNEXPECTED_RESPONSE))
        assertEquals(MissingReason.UNEXPECTED_RESPONSE, OutcomeClassifier.ssmError(SsmErrorKind.BAD_DIRECTION))

        fun code(c: String, vararg k: SsmErrorKind) = OutcomeClassifier.ssmCode(c, k.toList())
        // "ecu_no_response" is timeout or broken transport; only unanimous transport errors make it LINK_DOWN.
        assertEquals(MissingReason.TIMEOUT, code(SsmMissingReasons.NO_RESPONSE).reason)
        assertEquals(MissingReason.TIMEOUT, code(SsmMissingReasons.NO_RESPONSE, SsmErrorKind.TIMEOUT, SsmErrorKind.TRANSPORT).reason)
        assertEquals(MissingReason.LINK_DOWN, code(SsmMissingReasons.NO_RESPONSE, SsmErrorKind.TRANSPORT).reason)
        assertEquals(MissingReason.MALFORMED_FRAME, code(SsmMissingReasons.BAD_RESPONSE, SsmErrorKind.CHECKSUM_MISMATCH, SsmErrorKind.TIMEOUT).reason)
        assertEquals(MissingReason.UNEXPECTED_RESPONSE, code(SsmMissingReasons.BAD_RESPONSE, SsmErrorKind.UNEXPECTED_RESPONSE).reason)
        assertEquals(MissingReason.AMBIGUOUS_RESPONSE, code(SsmMissingReasons.BAD_RESPONSE, SsmErrorKind.CHECKSUM_MISMATCH, SsmErrorKind.UNEXPECTED_RESPONSE).reason)
        assertEquals(MissingReason.DECODE_FAILED, code(SsmMissingReasons.DECODE_FAILED).reason)
        assertEquals(MissingReason.NOT_DEFINED, code(SsmMissingReasons.NOT_DEFINED).reason)
        // The J2534 client's single-cycle "unsupported address" heuristic is recorded as silence only.
        val alone = code(OutcomeClassifier.SSM_J2534_SILENT_ALONE)
        assertEquals(MissingReason.TIMEOUT, alone.reason)
        assertEquals(SupportEvidence.NO_EVIDENCE, alone.evidence)
        assertEquals(MissingReason.NOT_ATTEMPTED, code(OutcomeClassifier.SSM_J2534_NOT_READ).reason)
        assertEquals(MissingReason.AMBIGUOUS_RESPONSE, code("some_future_code").reason)
    }
}
