package io.github.zawa356.romlogger.j2534.legacy

import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LegacyAllowlistTest {
    private fun b(vararg v: Int) = bytesOf(v.toList())

    /** Written out again on purpose: a change of a list has to be made twice. */
    private val consult = setOf(0x00, 0x01, 0x04, 0x05, 0x08, 0x09, 0x0B, 0x0C, 0x0D, 0x11, 0x14, 0x15, 0x16, 0x17, 0x1A, 0x1B)
    private val mut = setOf(0x06, 0x10, 0x11, 0x13, 0x14, 0x15, 0x17, 0x1A, 0x21, 0x2F)
    private val sdl = setOf(0x04, 0x05, 0x07, 0x08, 0x09, 0x0B, 0x0C, 0x0F, 0x10, 0x11, 0x13, 0x16)

    @Test
    fun everySingleByteIsAllowedOnlyWhenListed() {
        for (v in 0..0xFF) {
            assertEquals(v in consult, ConsultAllowlist.check(b(v), afterSelect = true) == null, "register %02X".format(v))
            assertEquals(v in setOf(0x5A, 0xF0, 0x30), ConsultAllowlist.check(b(v), afterSelect = false) == null, "command %02X".format(v))
            assertEquals(v in mut, MutAllowlist.check(b(v)) == null, "MUT %02X".format(v))
            assertNotNull(SdlAllowlist.check(b(v)))
            assertEquals(v in sdl, SdlAllowlist.check(bytesOf(sdlFrame(0x13, listOf(v)))) == null, "SDL address %02X".format(v))
            assertEquals(v == 0x13, SdlAllowlist.check(bytesOf(sdlFrame(v, listOf(0x04)))) == null, "SDL header %02X".format(v))
        }
    }

    @Test
    fun longerWritesAreRefused() {
        assertNull(ConsultAllowlist.check(b(0xFF, 0xFF, 0xEF), false))
        for (w in listOf(b(), b(0xFF, 0xFF, 0xEA), b(0xFF, 0xFF, 0xEF, 0xF0), b(0x5A, 0x00), b(0x0A, 0x88, 0x01))) assertNotNull(ConsultAllowlist.check(w, false))
        assertNotNull(ConsultAllowlist.check(b(0x00, 0x01), true))
        assertNotNull(ConsultAllowlist.check(b(0xFF, 0xFF, 0xEF), true))
        assertNotNull(MutAllowlist.check(b()))
        assertNotNull(MutAllowlist.check(b(0x21, 0x21)))
        val good = sdlFrame(0x13, listOf(4, 5))
        assertNull(SdlAllowlist.check(bytesOf(good)))
        assertNotNull(SdlAllowlist.check(bytesOf(sdlFrame(0x13, emptyList()))))
        assertNotNull(SdlAllowlist.check(bytesOf(sdlFrame(0x13, listOf(4, 4)))))
        assertNotNull(SdlAllowlist.check(bytesOf(good.dropLast(1) + (good.last() xor 1))))
        assertNotNull(SdlAllowlist.check(bytesOf(good + 0)))
    }

    @Test
    fun sessionsWriteNothingForUnlistedAddresses() {
        val all = (-1..0x100).toList()
        val c = VirtualConsultEcu(mutableMapOf())
        val m = VirtualMutEcu(mutableMapOf())
        val s = VirtualSdlEcu(mutableMapOf())
        val mutSession = MutSession(m).also { assertTrue(it.start()) }
        for ((reader, unit, listed) in listOf(Triple(ConsultSession(c), c, consult), Triple(mutSession, m, mut), Triple(SdlSession(s), s, sdl))) {
            val unlisted = all - listed
            val r = reader.read(unlisted)
            assertEquals(unlisted.toSet(), r.keys)
            r.values.forEach { assertEquals(MissingReason.REFUSED_BY_POLICY, assertIs<LegacyByte.Lost>(it).missing.reason) }
            assertEquals(emptyList(), unit.written)
        }
    }

    @Test
    fun definitionsStayInsideTheListsAndClaimNoMoreThanPublished() {
        for ((defs, listed) in listOf(LegacyDefinitions.NISSAN_CONSULT to consult, LegacyDefinitions.MITSUBISHI_MUT to mut, LegacyDefinitions.SUZUKI_SDL to sdl)) {
            assertEquals(listed, defs.flatMap { it.addresses }.toSet(), "every listed address has a use")
            defs.forEach { assertTrue(it.key.confidence in setOf(DefinitionConfidence.PUBLISHED_UNVERIFIED, DefinitionConfidence.PREDICTED)) }
        }
        assertTrue(consult.size <= 20, "published limit of registers in one request")
    }
}
