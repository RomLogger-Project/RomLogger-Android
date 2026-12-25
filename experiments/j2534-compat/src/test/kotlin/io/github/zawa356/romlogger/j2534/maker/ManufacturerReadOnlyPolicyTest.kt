package io.github.zawa356.romlogger.j2534.maker

import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.obd.Obd2ReadOnlyPolicy
import io.github.zawa356.romlogger.j2534.vehicle.ReviewedAllowlist
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManufacturerReadOnlyPolicyTest {
    private val def = SyntheticManufacturerVehicle.definition()
    private val policy = ManufacturerReadOnlyPolicy(def, def.optIn("test"))
    private val engine = def.ecus[0]
    private val gearbox = def.ecus[1]

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun msg(id: Int, payload: ByteArray, flags: Int = 0, protocol: Int = J2534Protocol.ISO15765) =
        PassThruMsg(protocol, 0, flags, 0, J2534CanData.build(id, payload))

    @Test
    fun allServicesExceptTheTwoReadsAreRefusedWithAnyTail() {
        val tails = listOf(b(), b(0x05), b(0x40, 0x01), b(0x01, 0x40, 0x01), b(0x40, 0x01, 0x40, 0x02), b(0x40, 0x01, 0, 0, 0, 0))
        for (sid in 0..0xFF) for (tail in tails) {
            val request = b(sid) + tail
            val expected = (sid == 0x21 && tail.contentEquals(b(0x05))) ||
                (sid == 0x22 && (tail.contentEquals(b(0x40, 0x01)) || tail.contentEquals(b(0x40, 0x01, 0x40, 0x02))))
            val text = "service %02X with %d bytes".format(sid, tail.size)
            assertEquals(expected, policy.checkPayload(engine, request) == null, text)
            assertEquals(expected, policy.check(msg(0x7E0, request)) == null, text)
        }
    }

    @Test
    fun everyIdentifierOutsideTheDefinitionIsRefused() {
        val known = def.parameters.map { it.record }.toSet()
        for (ecu in def.ecus) {
            for (id in 0..0xFFFF) {
                assertEquals(RecordRef(ecu, ReadService.DATA_ID, id) in known, policy.checkPayload(ecu, b(0x22, id ushr 8, id)) == null, "%s 22 %04X".format(ecu.name, id))
            }
            for (id in 0..0xFF) {
                assertEquals(RecordRef(ecu, ReadService.LOCAL_ID, id) in known, policy.checkPayload(ecu, b(0x21, id)) == null, "%s 21 %02X".format(ecu.name, id))
            }
        }
    }

    @Test
    fun offWithoutOptInAndOnlyAsWideAsTheOptIn() {
        for (none in listOf(ManufacturerReadOnlyPolicy(def), ManufacturerReadOnlyPolicy(def, ReviewedAllowlist.NONE))) {
            for (p in def.parameters) assertNotNull(none.checkPayload(p.record.ecu, requestOf(p.record)))
        }
        val one = ManufacturerReadOnlyPolicy(def, def.optIn("test", setOf("mfr.synthetic.boost")))
        assertNull(one.checkPayload(engine, b(0x22, 0x40, 0x02)))
        assertNotNull(one.checkPayload(engine, b(0x22, 0x40, 0x01)))
        assertNotNull(one.checkPayload(engine, b(0x22, 0x40, 0x02, 0x40, 0x01)), "one refused identifier refuses the request")
    }

    @Test
    fun identifierCountIsBounded() {
        assertNull(policy.checkPayload(engine, b(0x22, 0x40, 0x01, 0x40, 0x02, 0x40, 0x03)))
        assertNotNull(policy.checkPayload(engine, b(0x22, 0x40, 0x01, 0x40, 0x02, 0x40, 0x03, 0x40, 0x10)))
        assertNotNull(policy.checkPayload(engine, b(0x22, 0x40, 0x01, 0x40, 0x01)), "duplicate")
        assertNotNull(policy.checkPayload(gearbox, b(0x22, 0x50, 0x01, 0x50, 0x01)), "limit of this unit is 1")
        assertNotNull(policy.checkPayload(engine, b(0x21, 0x05, 0x05)))
    }

    @Test
    fun onlyTheNamedPhysicalDestinations() {
        val read = b(0x22, 0x40, 0x01)
        for (id in 0..0x7FF) assertEquals(id == 0x7E0, policy.check(msg(id, read)) == null, "%X".format(id))
        assertNull(policy.check(msg(0x18DA1EF1, b(0x22, 0x50, 0x01), J2534TxFlags.CAN_29BIT_ID)))
        assertNotNull(policy.check(msg(0x18DA1EF1, b(0x22, 0x40, 0x01), J2534TxFlags.CAN_29BIT_ID)), "identifier of the other unit")
        assertNotNull(policy.check(msg(0x18DA1EF1, b(0x22, 0x50, 0x01))), "id width must match")
        assertNotNull(policy.check(msg(0x18DB33F1, b(0x22, 0x50, 0x01), J2534TxFlags.CAN_29BIT_ID)), "functional")
        assertNotNull(policy.check(msg(0x7E0, read, J2534TxFlags.CAN_29BIT_ID)))
        assertNotNull(policy.check(msg(0x7E0, read, J2534TxFlags.ISO15765_ADDR_TYPE)))
        assertNotNull(policy.check(msg(0x7E0, b())))
        for (p in listOf(J2534Protocol.CAN, J2534Protocol.ISO9141, J2534Protocol.ISO14230)) assertNotNull(policy.check(msg(0x7E0, read, protocol = p)))
    }

    @Test
    fun addressRules() {
        for ((req, resp) in listOf(0x7E0 to 0x7E8, 0x700 to 0x708, 0x79B to 0x7BB, 0x761 to 0x762, 0x18DA10F1 to 0x18DAF110)) {
            assertNull(ManufacturerReadOnlyPolicy.addressRefusal(req, resp), "%X".format(req))
        }
        val bad = listOf(
            0x7DF to 0x7E8, 0x6F1 to 0x612, 0x7E8 to 0x7E0, 0x7E0 to 0x7E0, 0x7E0 to 0x100, 0x7E0 to 0x7DF, 0 to 0x7E8, -1 to 0x7E8,
            0x18DB33F1 to 0x18DAF110, 0x18DA33F1 to 0x18DAF133, 0x18DAFFF1 to 0x18DAF1FF, 0x18DA10F1 to 0x18DAF111, 0x18DAF110 to 0x18DA10F1, 0x800 to 0x808,
        )
        for ((req, resp) in bad) assertNotNull(ManufacturerReadOnlyPolicy.addressRefusal(req, resp), "%X".format(req))
    }

    @Test
    fun identityIdentifiersAreForbiddenEvenWhenADefinitionListsThem() {
        for (id in listOf(0xF190, 0xF18C, 0xF187, 0xF1FF, 0xF802, 0xF804, 0xF200, 0xF300)) {
            assertNotNull(ForbiddenIdentifiers.refusal(ReadService.DATA_ID, id), "%04X".format(id))
            // The parser refuses such a file; build the definition by hand to reach the second barrier.
            val p = def.parameters.first()
            val record = RecordRef(engine, ReadService.DATA_ID, id)
            val forged = ManufacturerParameter(p.definition.copy(address = ManufacturerDefinitionParser.address(record)), record, p.decoder, p.plausible, p.sources, "")
            val bad = ManufacturerDefinition("bad", "x", "x", "", true, listOf(engine), listOf(forged), emptyList())
            assertNotNull(ManufacturerReadOnlyPolicy(bad, bad.optIn("test")).checkPayload(engine, b(0x22, id ushr 8, id)))
        }
        for (id in listOf(0x80, 0x81, 0x83, 0x84)) assertNotNull(ForbiddenIdentifiers.refusal(ReadService.LOCAL_ID, id))
        assertNull(ForbiddenIdentifiers.refusal(ReadService.DATA_ID, 0xF45C))
    }

    @Test
    fun unionAllowsWhatOneMemberAllows() {
        val union = ReadOnlyPolicyUnion(listOf(Obd2ReadOnlyPolicy(), policy))
        assertNull(union.check(msg(0x7E0, b(0x01, 0x0C))))
        assertNull(union.check(msg(0x7E0, b(0x22, 0x40, 0x01))))
        for (sid in listOf(0x04, 0x10, 0x11, 0x14, 0x23, 0x27, 0x28, 0x2E, 0x2F, 0x31, 0x34, 0x3B, 0x3D, 0x3E, 0x85)) {
            assertNotNull(union.check(msg(0x7E0, b(sid, 0x01))), "%02X".format(sid))
        }
        assertTrue(runCatching { ReadOnlyPolicyUnion(emptyList()) }.isFailure)
    }

    private fun requestOf(r: RecordRef) =
        if (r.service == ReadService.LOCAL_ID) b(0x21, r.identifier) else b(0x22, r.identifier ushr 8, r.identifier)
}
