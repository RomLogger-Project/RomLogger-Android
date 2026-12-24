package io.github.zawa356.romlogger.j2534.measure

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MeasurementContractTest {
    private val key = ParameterKey("obd.01.0C", VehicleProtocol.OBD2_ISO15765, DataOrigin.STANDARD_OBD, "Engine speed", "rpm")

    @Test
    fun missingSampleHasNoValue() {
        val s = MeasurementSample(key, Reading.Missing(MissingReason.TIMEOUT), 1L, synthetic = true)
        assertNull(s.valueOrNull)
        assertEquals(MissingReason.TIMEOUT, s.missingReasonOrNull)
        assertEquals(SupportEvidence.NO_EVIDENCE, s.reading.evidence)
    }

    @Test
    fun timeoutAloneIsNotDeclaredUnsupported() {
        // Silence maps to the product's "no response", never to a "not supported" statement.
        assertEquals("ecu_no_response", MissingReason.TIMEOUT.productCode)
        assertEquals("ecu_no_response", MissingReason.POSSIBLY_UNSUPPORTED.productCode)
        assertNull(MissingReason.NOT_SUPPORTED_BY_ECU.productCode)
    }
}
