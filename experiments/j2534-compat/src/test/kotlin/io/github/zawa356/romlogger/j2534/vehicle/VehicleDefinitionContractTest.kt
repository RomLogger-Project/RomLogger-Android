package io.github.zawa356.romlogger.j2534.vehicle

import io.github.zawa356.romlogger.j2534.measure.DataOrigin
import io.github.zawa356.romlogger.j2534.measure.SupportEvidence
import io.github.zawa356.romlogger.j2534.measure.VehicleProtocol
import io.github.zawa356.romlogger.j2534.obd.Obd2Pids
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Contract every maker/model definition has to pass (see docs/research/j2534-compat/extending.md). */
class VehicleDefinitionContractTest {
    private val std = VehicleDefinitions.standardObd()
    private val rpm = std.parameters.first { it.id == "obd.01.0C" }

    /** An invented manufacturer specific entry; the id, address and source are fake on purpose. */
    private val vendor = ParameterDefinition(
        id = "fictional.boost_target", protocol = VehicleProtocol.SYNTHETIC_OTHER, origin = DataOrigin.MANUFACTURER_SPECIFIC,
        address = 0x1234, name = "Boost target (invented)", unit = "kPa", dataLength = 2,
        decoder = DecoderRef.Linear(2, 0.1), supportBasis = SupportBasis.DEFINITION_ONLY,
        source = "invented for the contract test; no real document",
    )
    private val fixture = vendor.copy(id = "fixture.counter", origin = DataOrigin.SYNTHETIC_FIXTURE, address = 0x1, unit = "count", dataLength = 1, decoder = DecoderRef.Linear(1, 1.0), source = "")

    private fun synthetic(vararg p: ParameterDefinition) = VehicleDefinition("Fictional definition (synthetic)", true, p.toList())

    private fun assertInvalid(def: VehicleDefinition, fragment: String) {
        val errors = VehicleDefinitions.validate(def)
        assertTrue(errors.any { it.contains(fragment) }, "expected '$fragment' in $errors")
    }

    @Test
    fun standardCatalogueIsAValidDefinition() {
        assertEquals(emptyList(), VehicleDefinitions.validate(std))
        assertEquals(emptyList(), VehicleDefinitions.validate(VehicleDefinitions.standardObd(VehicleProtocol.OBD2_KLINE)))
        assertEquals(Obd2Pids.ALL.size, std.parameters.size)
        assertTrue(std.parameters.all { it.origin == DataOrigin.STANDARD_OBD && it.supportBasis == SupportBasis.ECU_BITMAP })
        assertEquals(SupportEvidence.NO_EVIDENCE, rpm.initialEvidence())
        assertEquals("rpm", rpm.key().unit)
        assertEquals(emptyList(), VehicleDefinitions.validate(synthetic(vendor, fixture, rpm)))
        assertEquals(SupportEvidence.DEFINITION_ONLY, vendor.initialEvidence())
    }

    @Test
    fun structuralViolationsAreReported() {
        assertInvalid(synthetic(), "no parameters")
        assertInvalid(synthetic(vendor, vendor.copy(address = 0x2222)), "duplicate parameter id")
        assertInvalid(synthetic(vendor, vendor.copy(id = "fictional.other")), "duplicate address")
        assertInvalid(synthetic(vendor.copy(unit = " ")), "unit is blank")
        assertInvalid(synthetic(vendor.copy(id = "NoDots")), "id must look like")
        assertInvalid(synthetic(vendor.copy(dataLength = 1)), "decoder consumes 2 bytes")
        assertInvalid(synthetic(vendor.copy(dataLength = 5, decoder = DecoderRef.Linear(5, 1.0))), "1..4 bytes")
        assertInvalid(synthetic(vendor.copy(decoder = DecoderRef.Linear(2, 0.0))), "non-zero scale")
        assertInvalid(synthetic(vendor.copy(decoder = DecoderRef.Linear(2, Double.NaN))), "non-zero scale")
    }

    @Test
    fun originRulesAreEnforced() {
        // Standard OBD entries cannot be redefined.
        assertInvalid(synthetic(rpm.copy(unit = "1/min")), "differs from the standard decoder")
        assertInvalid(synthetic(rpm.copy(dataLength = 1)), "decoder consumes 2 bytes")
        assertInvalid(synthetic(rpm.copy(id = "obd.01.0D")), "must be obd.01.0C")
        assertInvalid(synthetic(rpm.copy(protocol = VehicleProtocol.SSM2_KLINE)), "non-OBD protocol")
        assertInvalid(synthetic(rpm.copy(supportBasis = SupportBasis.DEFINITION_ONLY)), "ECU bitmap")
        assertInvalid(synthetic(rpm.copy(decoder = DecoderRef.StandardObdPid(0x1C), dataLength = 1)), "decoder consumes -1")
        // Manufacturer specific entries name their source and stay out of the standard id space.
        assertInvalid(synthetic(vendor.copy(source = "")), "must name its source")
        assertInvalid(synthetic(vendor.copy(id = "obd.01.0C")), "reserved for standard PIDs")
        assertInvalid(synthetic(vendor.copy(decoder = DecoderRef.StandardObdPid(0x0C))), "cannot use a standard OBD decoder")
        // Fixtures cannot leak into a non-synthetic definition.
        assertInvalid(VehicleDefinition("Looks real", false, listOf(fixture)), "non-synthetic definition")
        assertInvalid(VehicleDefinition("Looks real", false, listOf(vendor)), "SYNTHETIC_OTHER protocol")
    }

    @Test
    fun manufacturerSpecificIsRefusedUnlessReviewed() {
        val def = synthetic(rpm, vendor, fixture)
        assertNull(VehicleDefinitions.sendRefusal(def, rpm), "standard OBD is acceptable (still subject to Obd2ReadOnlyPolicy)")
        assertNull(VehicleDefinitions.sendRefusal(def, fixture), "fixture inside a synthetic definition")
        assertTrue(assertNotNull(VehicleDefinitions.sendRefusal(def, vendor)).contains("reviewed allowlist"))

        val reviewed = ReviewedAllowlist(setOf(vendor.id), "contract test: pretend review #0")
        assertNull(VehicleDefinitions.sendRefusal(def, vendor, reviewed))
        assertFailsWith<IllegalArgumentException> { ReviewedAllowlist(setOf(vendor.id), " ") }

        // An allowlist does not rescue an invalid definition or a foreign parameter.
        val broken = synthetic(rpm, vendor.copy(source = ""))
        assertNotNull(VehicleDefinitions.sendRefusal(broken, broken.parameters[1], reviewed))
        assertNotNull(VehicleDefinitions.sendRefusal(broken, rpm))
        assertNotNull(VehicleDefinitions.sendRefusal(synthetic(rpm), vendor, reviewed))
    }

    @Test
    fun linearDecoderIsExactAndRefusesWrongLengths() {
        assertEquals(1234.5, DecoderRef.Linear(2, 0.1).decode(byteArrayOf(0x30, 0x39))!!, 1e-9) // 12345 * 0.1
        assertEquals(-40.0, DecoderRef.Linear(1, 1.0, -40.0).decode(byteArrayOf(0)))
        assertEquals(-1.0, DecoderRef.Linear(2, 1.0, signed = true).decode(byteArrayOf(0xFF.toByte(), 0xFF.toByte())))
        assertEquals(65535.0, DecoderRef.Linear(2, 1.0).decode(byteArrayOf(0xFF.toByte(), 0xFF.toByte())))
        assertEquals(4294967295.0, DecoderRef.Linear(4, 1.0).decode(ByteArray(4) { 0xFF.toByte() }))
        assertNull(DecoderRef.Linear(2, 1.0).decode(byteArrayOf(1)), "a short answer is not padded")
        assertNull(DecoderRef.Linear(2, 1.0).decode(byteArrayOf(1, 2, 3)))
    }
}
