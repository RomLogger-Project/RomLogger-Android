package io.github.zawa356.romlogger.j2534.kline

import io.github.zawa356.romlogger.core.vehicle.adapter.SsmRequestAllowlist
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SsmSingleReadAllowlistTest {
    private fun request(to: Int, vararg data: Int): ByteArray {
        val b = intArrayOf(0x80, to, 0xF0, data.size) + data
        return ByteArray(b.size + 1) { (if (it < b.size) b[it] else b.sum()).toByte() }
    }

    @Test fun `init and single reads of the engine ECU only, although the product allows more`() {
        assertNull(SsmSingleReadAllowlist.check(request(0x10, 0xBF)))
        assertNull(SsmSingleReadAllowlist.check(request(0x10, 0xA8, 0, 0, 0, 0x0E)))
        val more = listOf(request(0x10, 0xA8, 1, 0, 0, 0x0E), request(0x10, 0xA0, 0, 0, 0, 0x0E, 1), request(0x18, 0xBF), request(0x18, 0xA8, 0, 0, 0, 0x0E))
        for (r in more) {
            assertNull(SsmRequestAllowlist.check(r))
            assertNotNull(SsmSingleReadAllowlist.check(r))
        }
        assertNotNull(SsmSingleReadAllowlist.check(request(0x10, 0xB8, 0, 0, 0, 1)))
        assertNotNull(SsmSingleReadAllowlist.check(ByteArray(0)))
    }
}
