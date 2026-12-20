package io.github.zawa356.romlogger.core.enrollment

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class PairingCodeTest {
    @Test fun keepsLeadingZerosAsString() = assertEquals("00012345", PairingCode.parse("00012345")!!.digits)

    @Test fun normalizesSeparatorsAndFullWidth() {
        assertEquals("01234567", PairingCode.parse(" 0123-4567 ")!!.digits)
        assertEquals("01234567", PairingCode.parse("0123 4567")!!.digits)
        assertEquals("01234567", PairingCode.parse("０１２３－４５６７")!!.digits)
        assertEquals("01234567", PairingCode.parse("01.23.45.67\n")!!.digits)
    }

    @Test fun rejectsWrongLengthOrForeignCharacters() {
        assertNull(PairingCode.parse(""))
        assertNull(PairingCode.parse("1234567"))
        assertNull(PairingCode.parse("123456789"))
        assertNull(PairingCode.parse("1234567a"))
        assertNull(PairingCode.parse("1234+5678"))
        assertNull(PairingCode.parse("1".repeat(65)))
    }

    @Test fun toStringNeverShowsDigits() = assertFalse(PairingCode.parse("98765432").toString().contains("9876"))
}

class EnrollmentUrlPolicyTest {
    private fun ok(s: String) = (EnrollmentUrlPolicy.check(s) as EnrollmentUrlPolicy.Check.Ok).normalized
    private fun rejected(s: String) = EnrollmentUrlPolicy.check(s) is EnrollmentUrlPolicy.Check.Rejected

    @Test fun acceptsHttpsAndNormalizes() {
        assertEquals("https://logger.example.test", ok(" https://logger.example.test/ "))
        assertEquals("https://logger.example.test:8443/rr", ok("https://Logger.example.test:8443/rr/"))
    }

    @Test fun refusesHttpEvenForLoopbackAndOtherUnsafeForms() {
        for (u in listOf("http://127.0.0.1:8080", "http://localhost", "http://logger.example.test", "ftp://x.test",
                "https://user:pw@logger.example.test", "https://logger.example.test/?a=1", "https://logger.example.test/#f",
                "logger.example.test", "", "https://logger.example.test/a b")) {
            assert(rejected(u)) { "should reject: $u" }
        }
    }
}
