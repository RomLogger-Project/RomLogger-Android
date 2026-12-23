package io.github.zawa356.romlogger.core.vehicle.ssm

import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

class SsmRequestsTest {
    @Test
    fun initRequestBytes() {
        assertContentEquals(bytes(0x80, 0x10, 0xF0, 0x01, 0xBF, 0x40), SsmRequests.init().toBytes())
    }

    @Test
    fun readRequestEncodesSingleResponseModeAnd24BitAddresses() {
        val r = SsmRequests.readAddresses(listOf(0x000008, 0x12ABCD))
        val wire = r.toBytes()
        val expectedBody = bytes(0x80, 0x10, 0xF0, 0x08, 0xA8, 0x00, 0x00, 0x00, 0x08, 0x12, 0xAB, 0xCD)
        assertContentEquals(expectedBody, wire.copyOf(expectedBody.size))
        assertEquals(SsmProtocol.checksum(wire, 0, wire.size - 1), wire.last().toInt() and 0xFF)
        assertEquals(2, r.addressCount)
        assertEquals(0xA8, r.command)
    }

    @Test
    fun readRequestBounds() {
        assertFailsWith<IllegalArgumentException> { SsmRequests.readAddresses(emptyList()) }
        assertFailsWith<IllegalArgumentException> { SsmRequests.readAddresses(listOf(0x1000000)) }
        assertFailsWith<IllegalArgumentException> { SsmRequests.readAddresses(listOf(-1)) }
        val max = List(SsmProtocol.MAX_ADDRESSES_PER_REQUEST) { it }
        val wire = SsmRequests.readAddresses(max).toBytes()
        assertTrue((wire[3].toInt() and 0xFF) <= SsmProtocol.MAX_DATA_LENGTH)
        assertFailsWith<IllegalArgumentException> { SsmRequests.readAddresses(max + 0) }
    }

    /** Every public way to obtain an SsmRequest yields only 0xBF or 0xA8. */
    @Test
    fun allPublicBuildersEmitOnlyAllowlistedCommands() {
        val builders = SsmRequests::class.java.declaredMethods
            .filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && it.returnType == SsmRequest::class.java }
        assertEquals(setOf("init", "readAddresses", "readBlock"), builders.map { it.name }.toSet(),
            "new request builders must be reviewed against the read-only allowlist")
        val sampleArgs: Map<Class<*>, Any> = mapOf(java.util.List::class.java to listOf(0x000008, 0x00000E),
            Boolean::class.javaPrimitiveType!! to true, Int::class.javaPrimitiveType!! to 8, SsmModule::class.java to SsmModule.TRANSMISSION)
        val commands = builders.map { m ->
            val args = m.parameterTypes.map { sampleArgs.getValue(it) }.toTypedArray()
            val req = m.invoke(SsmRequests, *args) as SsmRequest
            req.toBytes()[4].toInt() and 0xFF
        }.toSet()
        assertEquals(setOf(0xBF, 0xA8, 0xA0), commands)
        assertEquals(setOf(0xBF, 0xA8, 0xA0), SsmProtocol.ALLOWED_REQUEST_COMMANDS)

        // No public constructor or public factory elsewhere for SsmRequest / SsmFrame.
        assertTrue(SsmRequest::class.java.constructors.none { !it.isSynthetic })
        assertTrue(SsmFrame::class.java.constructors.none { !it.isSynthetic })
        val publicFrameFactories = SsmFrame.Companion::class.java.declaredMethods.filter {
            // Kotlin `internal` members are public in bytecode with a mangled `$module` name.
            Modifier.isPublic(it.modifiers) && it.returnType == SsmFrame::class.java && !it.name.contains('$')
        }
        assertTrue(publicFrameFactories.isEmpty(), "SsmFrame must not expose a public encoder: $publicFrameFactories")
    }
}
