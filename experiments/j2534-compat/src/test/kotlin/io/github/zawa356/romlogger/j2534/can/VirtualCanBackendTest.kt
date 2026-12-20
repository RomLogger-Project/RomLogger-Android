package io.github.zawa356.romlogger.j2534.can

import io.github.zawa356.romlogger.j2534.api.BackendChannel
import io.github.zawa356.romlogger.j2534.api.J2534Config
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.obd.VirtualObd2Ecu
import org.junit.After
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal fun isoMsg(id: Int, vararg payload: Int, flags: Int = J2534TxFlags.ISO15765_FRAME_PAD) =
    PassThruMsg(J2534Protocol.ISO15765, 0, flags, 0, J2534CanData.build(id, bytesOf(*payload)))

internal fun idMsg(protocol: Int, id: Int, flags: Int = 0) = PassThruMsg(protocol, 0, flags, 0, J2534CanData.build(id))

internal fun fcFilter(ch: BackendChannel, filterId: Int, rxId: Int, txId: Int, ext: Boolean = false, pad: Boolean = true): Int {
    val f = if (ext) J2534TxFlags.CAN_29BIT_ID else 0
    return ch.startFlowControlFilter(
        filterId,
        idMsg(J2534Protocol.ISO15765, if (ext) 0x1FFFFFFF else 0x7FF, f),
        idMsg(J2534Protocol.ISO15765, rxId, f),
        idMsg(J2534Protocol.ISO15765, txId, f or (if (pad) J2534TxFlags.ISO15765_FRAME_PAD else 0)),
    )
}

/** Receives until a message satisfying [pred] arrives (others are collected), or fails. */
internal fun BackendChannel.await(timeoutMs: Int = 2_000, pred: (PassThruMsg) -> Boolean): PassThruMsg {
    val deadline = System.currentTimeMillis() + timeoutMs
    val seen = mutableListOf<PassThruMsg>()
    while (System.currentTimeMillis() < deadline) {
        val m = receive(50) ?: continue
        if (pred(m)) return m
        seen += m
    }
    throw AssertionError("message not received; saw $seen")
}

private fun status(block: () -> Unit): Int = assertFailsWith<J2534Exception> { block() }.status

class VirtualCanBackendTest {
    private val closeables = mutableListOf<AutoCloseable>()
    private fun <T : AutoCloseable> T.track(): T = also { closeables += it }

    @After
    fun tearDown() {
        closeables.reversed().forEach { runCatching { it.close() } }
    }

    private fun backend(bus: VirtualCanBus, options: VirtualCanBackend.Options = VirtualCanBackend.Options()) =
        VirtualCanBackend(bus, options = options).track().also { it.open() }

    // ------------------------------------------------------------------ connect

    @Test
    fun connectValidation() {
        val bus = VirtualCanBus()
        val notOpen = VirtualCanBackend(bus).track()
        assertEquals(J2534Status.ERR_DEVICE_NOT_CONNECTED, status { notOpen.connect(J2534Protocol.CAN, 0, 500_000) })
        val b = backend(bus)
        assertEquals(J2534Status.ERR_NOT_SUPPORTED, status { b.connect(J2534Protocol.ISO9141, 0, 10_400) })
        assertEquals(J2534Status.ERR_INVALID_BAUDRATE, status { b.connect(J2534Protocol.CAN, 0, 123_456) })
        assertEquals(J2534Status.ERR_INVALID_FLAGS, status { b.connect(J2534Protocol.CAN, J2534ConnectFlags.ISO9141_K_LINE_ONLY, 500_000) })
        assertTrue(b.supportsProtocol(J2534Protocol.ISO15765) && b.supportsProtocol(J2534Protocol.CAN))
        assertTrue(b.firmwareVersion().contains("synthetic"))
        assertNull(b.readVbattMillivolts(), "the virtual backend cannot measure pin 16")
        b.close(); b.close() // idempotent
        assertEquals(J2534Status.ERR_DEVICE_NOT_CONNECTED, status { b.connect(J2534Protocol.CAN, 0, 500_000) })
    }

    // ------------------------------------------------------------------ raw CAN

    @Test
    fun rawCanBetweenTwoChannels() {
        val bus = VirtualCanBus()
        val a = backend(bus).connect(J2534Protocol.CAN, 0, 500_000)
        val b = backend(bus).connect(J2534Protocol.CAN, 0, 500_000)
        a.transmit(PassThruMsg(J2534Protocol.CAN, 0, 0, 0, J2534CanData.build(0x123, bytesOf(1, 2, 3))), 100)
        val m = assertNotNull(b.receive(500))
        assertEquals(J2534Protocol.CAN, m.protocolId)
        assertContentEquals(bytesOf(0, 0, 1, 0x23, 1, 2, 3), m.data)
        assertEquals(0, m.rxStatus)
        assertNull(a.receive(20), "no echo without LOOPBACK")
        assertNull(b.receive(0))
    }

    @Test
    fun rawCanLoopbackAnd29Bit() {
        val bus = VirtualCanBus()
        val a = backend(bus).connect(J2534Protocol.CAN, J2534ConnectFlags.CAN_ID_BOTH, 500_000)
        val b = backend(bus).connect(J2534Protocol.CAN, J2534ConnectFlags.CAN_29BIT_ID, 500_000)
        assertEquals(J2534Status.STATUS_NOERROR, a.applyConfig(J2534Config.LOOPBACK, 1))
        assertEquals(J2534Status.ERR_INVALID_IOCTL_VALUE, a.applyConfig(J2534Config.LOOPBACK, 2))
        a.transmit(PassThruMsg(J2534Protocol.CAN, 0, J2534TxFlags.CAN_29BIT_ID, 0, J2534CanData.build(0x18DB33F1, bytesOf(2, 1, 0))), 100)
        val echo = assertNotNull(a.receive(100))
        assertEquals(J2534RxStatus.TX_MSG_TYPE or J2534RxStatus.CAN_29BIT_ID, echo.rxStatus)
        val rx = assertNotNull(b.receive(500))
        assertEquals(J2534RxStatus.CAN_29BIT_ID, rx.rxStatus)
        assertEquals(0x18DB33F1, J2534CanData.readId(rx.data))
        // 11-bit frames never reach a 29-bit-only channel
        a.transmit(PassThruMsg(J2534Protocol.CAN, 0, 0, 0, J2534CanData.build(0x7DF, bytesOf(1))), 100)
        assertNull(b.receive(50))
    }

    @Test
    fun rawCanMessageValidation() {
        val bus = VirtualCanBus()
        val a = backend(bus).connect(J2534Protocol.CAN, 0, 500_000)
        assertEquals(J2534Status.ERR_INVALID_MSG, status { a.transmit(PassThruMsg(J2534Protocol.CAN, 0, 0, 0, J2534CanData.build(0x100, ByteArray(9))), 10) })
        assertEquals(J2534Status.ERR_INVALID_MSG, status { a.transmit(PassThruMsg(J2534Protocol.CAN, 0, 0, 0, bytesOf(0, 1)), 10) })
        assertEquals(J2534Status.ERR_INVALID_MSG, status { a.transmit(PassThruMsg(J2534Protocol.CAN, 0, 0, 0, J2534CanData.build(0x800)), 10) })
        assertEquals(J2534Status.ERR_INVALID_MSG, status { a.transmit(PassThruMsg(J2534Protocol.CAN, 0, J2534TxFlags.CAN_29BIT_ID, 0, J2534CanData.build(0x18DB33F1)), 10) })
        assertEquals(J2534Status.ERR_MSG_PROTOCOL_ID, status { a.transmit(PassThruMsg(J2534Protocol.ISO15765, 0, 0, 0, J2534CanData.build(0x100)), 10) })
        assertEquals(J2534Status.STATUS_NOERROR, a.applyConfig(J2534Config.DATA_RATE, 500_000))
        assertEquals(J2534Status.ERR_NOT_SUPPORTED, a.applyConfig(J2534Config.DATA_RATE, 250_000))
        assertEquals(J2534Status.ERR_NOT_SUPPORTED, a.applyConfig(J2534Config.P1_MAX, 20))
        assertEquals(J2534Status.ERR_NOT_SUPPORTED, a.applyConfig(J2534Config.ISO15765_BS, 0))
        assertEquals(J2534Status.ERR_NOT_SUPPORTED, fcFilter(a, 1, 0x7E8, 0x7E0))
    }

    @Test
    fun bitRateMismatchMeansNoTraffic() {
        val bus = VirtualCanBus(bitRate = 500_000)
        val a = backend(bus).connect(J2534Protocol.CAN, 0, 250_000)
        val b = backend(bus).connect(J2534Protocol.CAN, 0, 500_000)
        a.transmit(PassThruMsg(J2534Protocol.CAN, 0, 0, 0, J2534CanData.build(0x123, bytesOf(1))), 10)
        assertNull(b.receive(50))
    }

    @Test
    fun rawCanDisconnect() {
        val bus = VirtualCanBus()
        val a = backend(bus).connect(J2534Protocol.CAN, 0, 500_000)
        bus.disconnect()
        assertEquals(J2534Status.ERR_DEVICE_NOT_CONNECTED, status { a.transmit(PassThruMsg(J2534Protocol.CAN, 0, 0, 0, J2534CanData.build(0x1, bytesOf(1))), 10) })
        assertEquals(J2534Status.ERR_DEVICE_NOT_CONNECTED, status { a.receive(10) })
        a.close(); a.close()
        assertEquals(J2534Status.ERR_INVALID_CHANNEL_ID, status { a.receive(1) })
    }

    // ------------------------------------------------------------------ ISO15765 + ECU

    private fun testerWithEcu(options: VirtualCanBackend.Options = VirtualCanBackend.Options(), ecuPad: Boolean = true): Triple<VirtualCanBus, BackendChannel, VirtualObd2Ecu> {
        val bus = VirtualCanBus()
        val ecu = VirtualObd2Ecu(bus, padResponses = ecuPad).track()
        val ch = backend(bus, options).connect(J2534Protocol.ISO15765, 0, 500_000)
        return Triple(bus, ch, ecu)
    }

    @Test
    fun writeWithoutFlowControlFilterIsRefused() {
        val (_, ch, ecu) = testerWithEcu()
        assertEquals(J2534Status.ERR_NO_FLOW_CONTROL, status { ch.transmit(isoMsg(0x7E0, 0x01, 0x0C), 100) })
        assertEquals(J2534Status.ERR_NO_FLOW_CONTROL, status { ch.transmit(isoMsg(0x7DF, 0x01, 0x0C), 100) })
        Thread.sleep(50)
        assertTrue(ecu.requests.isEmpty(), "nothing reached the bus")
    }

    @Test
    fun singleFrameRequestResponseWithIndications() {
        val (bus, ch, _) = testerWithEcu()
        assertEquals(J2534Status.STATUS_NOERROR, fcFilter(ch, 1, 0x7E8, 0x7E0))
        ch.transmit(isoMsg(0x7E0, 0x01, 0x0C), 500)
        val ind = ch.await { it.rxStatus and J2534RxStatus.TX_INDICATION != 0 }
        assertEquals(J2534RxStatus.TX_MSG_TYPE or J2534RxStatus.TX_INDICATION, ind.rxStatus)
        assertContentEquals(J2534CanData.build(0x7E0), ind.data)
        assertTrue(ind.timestampUs != 0L)
        val resp = ch.await { it.rxStatus == 0 }
        assertContentEquals(J2534CanData.build(0x7E8, bytesOf(0x41, 0x0C, 0x1A, 0xF8)), resp.data)
        // request went out padded
        val req = bus.traceFrames().first { it.id == 0x7E0 }
        assertEquals(8, req.dlc)
    }

    @Test
    fun multiFrameResponseDeliversStartOfMessageThenPayload() {
        val (_, ch, _) = testerWithEcu()
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        ch.transmit(isoMsg(0x7E0, 0x09, 0x02), 500)
        val som = ch.await { it.rxStatus and J2534RxStatus.START_OF_MESSAGE != 0 }
        assertContentEquals(J2534CanData.build(0x7E8), som.data, "START_OF_MESSAGE carries the CAN id only")
        val vin = ch.await { it.rxStatus == 0 }
        val payload = J2534CanData.payload(vin.data)
        assertEquals(20, payload.size)
        assertEquals("SYNTH0BD2TEST0001", String(payload, 3, 17, Charsets.US_ASCII))
    }

    @Test
    fun functionalSingleFrameNeedsAnyFilter() {
        val (_, ch, _) = testerWithEcu()
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        ch.transmit(isoMsg(0x7DF, 0x01, 0x0D), 500)
        val resp = ch.await { it.rxStatus == 0 }
        assertContentEquals(J2534CanData.build(0x7E8, bytesOf(0x41, 0x0D, 0x3C)), resp.data)
        // multi-frame to an id without its own filter is still refused
        assertEquals(J2534Status.ERR_NO_FLOW_CONTROL, status { ch.transmit(isoMsg(0x7DF, *IntArray(8) { it }), 100) })
    }

    @Test
    fun loopbackEchoesWholeMessage() {
        val (_, ch, _) = testerWithEcu()
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        ch.applyConfig(J2534Config.LOOPBACK, 1)
        ch.transmit(isoMsg(0x7E0, 0x01, 0x05), 500)
        val echo = ch.await { it.rxStatus == J2534RxStatus.TX_MSG_TYPE }
        assertContentEquals(J2534CanData.build(0x7E0, bytesOf(0x01, 0x05)), echo.data)
    }

    @Test
    fun filterValidation() {
        val (_, ch, _) = testerWithEcu()
        val bad5 = PassThruMsg(J2534Protocol.ISO15765, 0, 0, 0, bytesOf(0, 0, 7, 0xE8, 0))
        assertEquals(J2534Status.ERR_INVALID_MSG, ch.startFlowControlFilter(1, bad5, bad5, bad5))
        val ext = idMsg(J2534Protocol.ISO15765, 0x7E0, J2534TxFlags.ISO15765_ADDR_TYPE)
        assertEquals(J2534Status.ERR_NOT_SUPPORTED, ch.startFlowControlFilter(1, idMsg(6, 0x7FF), idMsg(6, 0x7E8), ext))
        assertEquals(J2534Status.ERR_INVALID_MSG, fcFilter(ch, 1, 0x7E8, 0x7E0, ext = true), "29-bit filter on an 11-bit channel")
        assertEquals(J2534Status.STATUS_NOERROR, fcFilter(ch, 1, 0x7E8, 0x7E0))
        assertEquals(J2534Status.ERR_NOT_UNIQUE, fcFilter(ch, 2, 0x7E8, 0x7E1))
        assertEquals(J2534Status.ERR_NOT_UNIQUE, fcFilter(ch, 3, 0x7E9, 0x7E0))
        assertEquals(J2534Status.ERR_NOT_UNIQUE, fcFilter(ch, 1, 0x7E9, 0x7E1))
        for (i in 1..9) assertEquals(J2534Status.STATUS_NOERROR, fcFilter(ch, 10 + i, 0x700 + i, 0x600 + i))
        assertEquals(J2534Status.ERR_EXCEEDED_LIMIT, fcFilter(ch, 99, 0x750, 0x650))
        ch.stopFlowControlFilter(1)
        assertEquals(J2534Status.ERR_NO_FLOW_CONTROL, status { ch.transmit(isoMsg(0x7E0, *IntArray(10) { 1 }), 100) })
    }

    @Test
    fun messageValidation() {
        val (_, ch, _) = testerWithEcu()
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        assertEquals(J2534Status.ERR_INVALID_MSG, status { ch.transmit(PassThruMsg(J2534Protocol.ISO15765, 0, 0, 0, J2534CanData.build(0x7E0)), 10) })
        assertEquals(J2534Status.ERR_INVALID_MSG, status { ch.transmit(PassThruMsg(J2534Protocol.ISO15765, 0, 0, 0, J2534CanData.build(0x7E0, ByteArray(4096))), 10) })
        assertEquals(J2534Status.ERR_NOT_SUPPORTED, status { ch.transmit(isoMsg(0x7E0, 1, 0, flags = J2534TxFlags.ISO15765_ADDR_TYPE), 10) })
        assertEquals(J2534Status.ERR_MSG_PROTOCOL_ID, status { ch.transmit(PassThruMsg(J2534Protocol.CAN, 0, 0, 0, J2534CanData.build(0x7E0, bytesOf(1))), 10) })
    }

    @Test
    fun applyConfigIsoTpParameters() {
        val bus = VirtualCanBus()
        val ch = backend(bus).connect(J2534Protocol.ISO15765, 0, 500_000) as Iso15765Channel
        assertEquals(J2534Status.STATUS_NOERROR, ch.applyConfig(J2534Config.ISO15765_BS, 8))
        assertEquals(J2534Status.STATUS_NOERROR, ch.applyConfig(J2534Config.ISO15765_STMIN, 0xF3))
        assertEquals(J2534Status.STATUS_NOERROR, ch.applyConfig(J2534Config.BS_TX, 2))
        assertEquals(J2534Status.STATUS_NOERROR, ch.applyConfig(J2534Config.STMIN_TX, 5))
        assertEquals(J2534Status.STATUS_NOERROR, ch.applyConfig(J2534Config.ISO15765_WFT_MAX, 3))
        val c = ch.currentConfig
        assertEquals(listOf(8, 0xF3, 2, 5, 3), listOf(c.blockSize, c.stMinRaw, c.txBlockSizeOverride, c.txStMinOverrideRaw, c.wftMax))
        assertEquals(J2534Status.STATUS_NOERROR, ch.applyConfig(J2534Config.BS_TX, 0xFFFF))
        assertEquals(J2534Status.STATUS_NOERROR, ch.applyConfig(J2534Config.STMIN_TX, 0xFFFF))
        assertNull(ch.currentConfig.txBlockSizeOverride)
        assertNull(ch.currentConfig.txStMinOverrideRaw)
        // RomRaider's J2534ConnectionISO15765.setConfig sequence is accepted as is
        for ((p, v) in listOf(J2534Config.LOOPBACK to 0, J2534Config.ISO15765_BS to 0, J2534Config.ISO15765_STMIN to 0,
            J2534Config.BS_TX to 0xFFFF, J2534Config.STMIN_TX to 0xFFFF, J2534Config.ISO15765_WFT_MAX to 0)) {
            assertEquals(J2534Status.STATUS_NOERROR, ch.applyConfig(p, v), "param 0x%X".format(p))
        }
        assertEquals(J2534Status.ERR_INVALID_IOCTL_VALUE, ch.applyConfig(J2534Config.ISO15765_BS, 256))
        assertEquals(J2534Status.ERR_INVALID_IOCTL_VALUE, ch.applyConfig(J2534Config.ISO15765_STMIN, 0x80))
        assertEquals(J2534Status.ERR_INVALID_IOCTL_VALUE, ch.applyConfig(J2534Config.STMIN_TX, 0xFA))
        assertEquals(J2534Status.ERR_INVALID_IOCTL_VALUE, ch.applyConfig(J2534Config.ISO15765_WFT_MAX, -1))
        assertEquals(J2534Status.ERR_NOT_SUPPORTED, ch.applyConfig(J2534Config.P2_MAX, 50))
        assertEquals(J2534Status.STATUS_NOERROR, ch.applyConfig(J2534Config.DATA_RATE, 500_000))
    }

    /** Two ISO15765 channels talking to each other with mirrored filters. */
    private fun peers(ext: Boolean = false, options: VirtualCanBackend.Options = VirtualCanBackend.Options()): Pair<BackendChannel, BackendChannel> {
        val bus = VirtualCanBus()
        val flags = if (ext) J2534ConnectFlags.CAN_29BIT_ID else 0
        val a = backend(bus, options).connect(J2534Protocol.ISO15765, flags, 500_000)
        val b = backend(bus, options).connect(J2534Protocol.ISO15765, flags, 500_000)
        val (ia, ib) = if (ext) 0x18DA10F1 to 0x18DAF110 else 0x7E0 to 0x7E8
        assertEquals(J2534Status.STATUS_NOERROR, fcFilter(a, 1, ib, ia, ext))
        assertEquals(J2534Status.STATUS_NOERROR, fcFilter(b, 1, ia, ib, ext))
        return a to b
    }

    @Test
    fun multiFrameTransmitBetweenPeersWithBlockSizeAndStmin() {
        val (a, b) = peers()
        b.applyConfig(J2534Config.ISO15765_BS, 3)
        b.applyConfig(J2534Config.ISO15765_STMIN, 1)
        val payload = IntArray(300) { it and 0xFF }
        a.transmit(isoMsg(0x7E0, *payload), 3_000)
        val got = b.await { it.rxStatus == 0 }
        assertContentEquals(J2534CanData.build(0x7E0, bytesOf(*payload)), got.data)
        a.await { it.rxStatus and J2534RxStatus.TX_INDICATION != 0 }
    }

    @Test
    fun multiFrame29BitPeers() {
        val (a, b) = peers(ext = true)
        val payload = IntArray(4095) { (it * 3) and 0xFF }
        a.transmit(isoMsg(0x18DA10F1, *payload, flags = J2534TxFlags.CAN_29BIT_ID), 10_000)
        val som = b.await { it.rxStatus and J2534RxStatus.START_OF_MESSAGE != 0 }
        assertEquals(J2534RxStatus.START_OF_MESSAGE or J2534RxStatus.CAN_29BIT_ID, som.rxStatus)
        val got = b.await(5_000) { it.rxStatus == J2534RxStatus.CAN_29BIT_ID }
        assertEquals(4 + 4095, got.data.size)
        assertContentEquals(bytesOf(*payload), J2534CanData.payload(got.data))
    }

    @Test
    fun flowControlTimeoutReturnsErrTimeout() {
        val bus = VirtualCanBus()
        val ch = backend(bus, VirtualCanBackend.Options(nBsMicros = 100_000)).connect(J2534Protocol.ISO15765, 0, 500_000)
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        val t0 = System.nanoTime()
        assertEquals(J2534Status.ERR_TIMEOUT, status { ch.transmit(isoMsg(0x7E0, *IntArray(20)), 5_000) })
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms in 90..2_000, "N_Bs ~100 ms, took $ms")
        // the link is usable again afterwards
        assertEquals(J2534Status.ERR_TIMEOUT, status { ch.transmit(isoMsg(0x7E0, *IntArray(20)), 5_000) })
    }

    @Test
    fun overallWriteTimeoutShorterThanNbs() {
        val bus = VirtualCanBus()
        val ch = backend(bus).connect(J2534Protocol.ISO15765, 0, 500_000)
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        assertEquals(J2534Status.ERR_TIMEOUT, status { ch.transmit(isoMsg(0x7E0, *IntArray(20)), 50) })
    }

    @Test
    fun waitFrameLimitOnRealTimeBackend() {
        val bus = VirtualCanBus()
        VirtualObd2Ecu(bus, isoTp = IsoTpConfig(fcPadding = true, rxWaitFramesBeforeCts = 2, rxWaitIntervalMicros = 5_000)).track()
        val ch = backend(bus).connect(J2534Protocol.ISO15765, 0, 500_000)
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        // WFT_MAX default 0: first WAIT aborts the (synthetic, malformed) 10-byte request
        assertEquals(J2534Status.ERR_FAILED, status { ch.transmit(isoMsg(0x7E0, 0x01, *IntArray(9) { 0x0C }), 2_000) })
        ch.applyConfig(J2534Config.ISO15765_WFT_MAX, 2)
        ch.transmit(isoMsg(0x7E0, 0x01, *IntArray(9) { 0x0C }), 2_000)
        val nrc = ch.await { it.rxStatus == 0 }
        assertContentEquals(J2534CanData.build(0x7E8, bytesOf(0x7F, 0x01, 0x12)), nrc.data)
    }

    @Test
    fun paddingErrorReportedWhenRequired() {
        val (_, ch, _) = testerWithEcu(VirtualCanBackend.Options(rxRequirePadding = true), ecuPad = false)
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        ch.transmit(isoMsg(0x7E0, 0x01, 0x0D), 500)
        val resp = ch.await { it.rxStatus and J2534RxStatus.TX_INDICATION == 0 }
        assertEquals(J2534RxStatus.ISO15765_PADDING_ERROR, resp.rxStatus)
    }

    @Test
    fun lostConsecutiveFrameIsDroppedNotDelivered() {
        val (bus, ch, _) = testerWithEcu(VirtualCanBackend.Options(nCrMicros = 100_000))
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        bus.faultInjector = { _, f -> if (f.id == 0x7E8 && f.data[0].toInt() == 0x22) emptyList() else listOf(f) }
        ch.transmit(isoMsg(0x7E0, 0x09, 0x02), 500)
        ch.await { it.rxStatus and J2534RxStatus.START_OF_MESSAGE != 0 }
        Thread.sleep(300)
        var m = ch.receive(0)
        while (m != null) {
            assertTrue(m.rxStatus != 0, "an incomplete message must never be delivered: $m")
            m = ch.receive(0)
        }
        assertEquals(listOf(IsoTpError.TIMEOUT_CR), (ch as Iso15765Channel).rxErrors)
    }

    @Test
    fun wrongSequenceNumberIsDropped() {
        val (bus, ch, _) = testerWithEcu()
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        bus.faultInjector = { _, f ->
            if (f.id == 0x7E8 && f.data[0].toInt() == 0x22) listOf(CanFrame(f.id, false, f.data.copyOf().also { it[0] = 0x23 })) else listOf(f)
        }
        ch.transmit(isoMsg(0x7E0, 0x09, 0x02), 500)
        Thread.sleep(200)
        assertEquals(listOf(IsoTpError.WRONG_SN), (ch as Iso15765Channel).rxErrors)
    }

    @Test
    fun rxQueueOverflowDropsOldest() {
        val (a, b) = peers(options = VirtualCanBackend.Options(rxQueueCapacity = 4))
        repeat(10) { a.transmit(isoMsg(0x7E0, 0x01, it), 500) }
        Thread.sleep(100)
        val bb = b as Iso15765Channel
        assertTrue(bb.rxOverflowCount >= 6, "overflow ${bb.rxOverflowCount}")
        val first = assertNotNull(b.receive(0))
        assertEquals(6, J2534CanData.payload(first.data)[1].toInt(), "oldest were dropped")
        b.clearRx()
        assertNull(b.receive(0))
    }

    @Test
    fun disconnectDuringUse() {
        val (bus, ch, _) = testerWithEcu()
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        bus.disconnect()
        assertEquals(J2534Status.ERR_DEVICE_NOT_CONNECTED, status { ch.transmit(isoMsg(0x7E0, 0x01, 0x0C), 200) })
        assertEquals(J2534Status.ERR_DEVICE_NOT_CONNECTED, status { ch.receive(200) })
    }

    @Test
    fun disconnectWhileWaitingForFlowControl() {
        val bus = VirtualCanBus()
        val ch = backend(bus).connect(J2534Protocol.ISO15765, 0, 500_000)
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        val t = Thread { Thread.sleep(100); bus.disconnect() }.apply { start() }
        assertEquals(J2534Status.ERR_DEVICE_NOT_CONNECTED, status { ch.transmit(isoMsg(0x7E0, *IntArray(20)), 3_000) })
        t.join()
    }

    @Test
    fun closeReleasesEverything() {
        val bus = VirtualCanBus()
        val b = backend(bus)
        val ch = b.connect(J2534Protocol.ISO15765, 0, 500_000)
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        b.close()
        assertEquals(J2534Status.ERR_INVALID_CHANNEL_ID, status { ch.transmit(isoMsg(0x7E0, 1, 0), 10) })
        assertEquals(J2534Status.ERR_INVALID_CHANNEL_ID, status { ch.receive(0) })
        ch.close()
        Thread.sleep(50)
        assertTrue(Thread.getAllStackTraces().keys.none { it.name.startsWith("virtual-iso15765") && it.isAlive }, "worker thread must stop on close")
    }

    @Test
    fun romRaiderStyleFilterWithFullMask() {
        // RomRaider uses mask FF FF FF FF, pattern = ECU id, flowControl = tester id.
        val (_, ch, _) = testerWithEcu()
        assertEquals(J2534Status.STATUS_NOERROR, ch.startFlowControlFilter(
            1, idMsg(J2534Protocol.ISO15765, -1), idMsg(J2534Protocol.ISO15765, 0x7E8),
            idMsg(J2534Protocol.ISO15765, 0x7E0, J2534TxFlags.ISO15765_FRAME_PAD)))
        ch.transmit(isoMsg(0x7E0, 0x09, 0x02), 500)
        val vin = ch.await { it.rxStatus == 0 }
        assertEquals(24, vin.data.size)
    }

    @Test
    fun timestampIsNeverZeroEvenOnAZeroClock() {
        val bus = VirtualCanBus()
        val clock = FakeClock(0)
        val a = VirtualCanBackend(bus, clock).track().also { it.open() }.connect(J2534Protocol.CAN, 0, 500_000)
        val b = VirtualCanBackend(bus, clock).track().also { it.open() }.connect(J2534Protocol.CAN, 0, 500_000)
        a.transmit(PassThruMsg(J2534Protocol.CAN, 0, 0, 0, J2534CanData.build(0x100, bytesOf(1))), 10)
        assertEquals(1L, assertNotNull(b.receive(200)).timestampUs)
    }

    @Test
    fun deterministicNbsWithFakeClock() {
        val clock = FakeClock()
        val bus = VirtualCanBus()
        val ch = VirtualCanBackend(bus, clock).track().also { it.open() }.connect(J2534Protocol.ISO15765, 0, 500_000)
        fcFilter(ch, 1, 0x7E8, 0x7E0)
        val result = java.util.concurrent.atomic.AtomicInteger(-1)
        val t = Thread {
            result.set(runCatching { ch.transmit(isoMsg(0x7E0, *IntArray(20)), 0); 0 }.exceptionOrNull().let { (it as? J2534Exception)?.status ?: 0 })
        }.apply { start() }
        Thread.sleep(100)
        assertEquals(-1, result.get(), "no real time passes on a fake clock")
        clock.advanceMillis(1_000)
        t.join(2_000)
        assertEquals(J2534Status.ERR_TIMEOUT, result.get())
    }
}
