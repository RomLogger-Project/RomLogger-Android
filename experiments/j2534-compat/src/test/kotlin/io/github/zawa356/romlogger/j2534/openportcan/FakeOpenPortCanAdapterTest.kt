package io.github.zawa356.romlogger.j2534.openportcan

import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Filter
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status as S
import io.github.zawa356.romlogger.j2534.can.CanFrame
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanRecord.Kind
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** State machine of the synthetic adapter, exercised directly on the wire interface. */
class FakeOpenPortCanAdapterTest {
    private val bus = VirtualCanBus()
    private val node = bus.attach("test-node")
    private val fake = FakeOpenPortCanAdapter(bus)
    private val zero = ByteArray(4)

    @After
    fun tearDown() {
        fake.close()
        node.close()
    }

    private fun status(block: () -> Unit): Int = assertFailsWith<J2534Exception> { block() }.status

    @Test fun `calls out of order are rejected`() {
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, status { fake.openChannel(J2534Protocol.CAN, 0, 500_000) })
        fake.open()
        assertEquals(S.ERR_DEVICE_IN_USE, status { fake.open() })
        assertEquals(S.ERR_INVALID_CHANNEL_ID, status { fake.transmit(J2534Protocol.CAN, 0, J2534CanData.build(0x7DF, zero), 100) })
        assertEquals(S.ERR_INVALID_CHANNEL_ID, status { fake.poll(J2534Protocol.CAN, 0) })
        assertEquals(S.ERR_INVALID_CHANNEL_ID, status { fake.startFilter(J2534Protocol.CAN, J2534Filter.PASS_FILTER, 0, zero, zero, null) })
        assertEquals(S.ERR_INVALID_PROTOCOL_ID, status { fake.openChannel(J2534Protocol.ISO9141, 0, 10_400) })
        fake.openChannel(J2534Protocol.CAN, 0, 500_000)
        assertEquals(S.ERR_CHANNEL_IN_USE, status { fake.openChannel(J2534Protocol.CAN, 0, 500_000) })
        assertEquals(S.ERR_INVALID_MSG, status { fake.startFilter(J2534Protocol.CAN, J2534Filter.FLOW_CONTROL_FILTER, 0, zero, zero, zero) })
        assertEquals(S.ERR_INVALID_FILTER_ID, status { fake.stopFilter(J2534Protocol.CAN, 99) })
        fake.closeChannel(J2534Protocol.CAN)
        fake.closeChannel(J2534Protocol.CAN) // not an error
        fake.close()
        fake.close()
        assertEquals(FakeOpenPortCanAdapter.State.CLOSED, fake.state)
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, status { fake.openChannel(J2534Protocol.CAN, 0, 500_000) })
        assertEquals(0, fake.transmitCount)
    }

    @Test fun `raw CAN reports nothing until a filter exists`() {
        fake.open()
        fake.openChannel(J2534Protocol.CAN, 0, 500_000)
        node.send(CanFrame.std(0x7E8, 0x04, 0x41, 0x0C, 0x1A, 0xF8))
        assertNull(fake.poll(J2534Protocol.CAN, 100), "no filter, no record")
        val id = fake.startFilter(J2534Protocol.CAN, J2534Filter.PASS_FILTER, 0, zero, zero, null)
        node.send(CanFrame.std(0x7E8, 0x04, 0x41, 0x0C, 0x1A, 0xF8))
        val r = assertNotNull(fake.poll(J2534Protocol.CAN, 500))
        assertEquals(Kind.RAW_FRAME, r.kind)
        assertContentEquals(J2534CanData.build(0x7E8, byteArrayOf(0x04, 0x41, 0x0C, 0x1A, 0xF8.toByte())), r.data)
        fake.stopFilter(J2534Protocol.CAN, id)
        node.send(CanFrame.std(0x7E8, 0x01))
        assertNull(fake.poll(J2534Protocol.CAN, 100))
    }

    @Test fun `silent and unplugged adapters fail differently`() {
        fake.open()
        fake.openChannel(J2534Protocol.CAN, 0, 500_000)
        fake.commandsSilent = true
        assertEquals(S.ERR_TIMEOUT, status { fake.setConfig(J2534Protocol.CAN, 3, 0) })
        assertNull(fake.poll(J2534Protocol.CAN, 20))
        fake.commandsSilent = false
        fake.unplug()
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, status { fake.poll(J2534Protocol.CAN, 20) })
        assertEquals(S.ERR_DEVICE_NOT_CONNECTED, status { fake.open() })
        fake.close() // never throws
        assertEquals(FakeOpenPortCanAdapter.State.UNPLUGGED, fake.state)
    }
}
