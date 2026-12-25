package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.obd.Obd2Client
import io.github.zawa356.romlogger.j2534.obd.Obd2Result
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.stream.BleUartLink
import io.github.zawa356.romlogger.j2534.stream.BleUartOptions
import io.github.zawa356.romlogger.j2534.stream.BleUartProfiles
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import io.github.zawa356.romlogger.j2534.stream.CdcAcmLink
import io.github.zawa356.romlogger.j2534.stream.GattCharacteristicInfo
import io.github.zawa356.romlogger.j2534.stream.GattListener
import io.github.zawa356.romlogger.j2534.stream.GattPort
import io.github.zawa356.romlogger.j2534.stream.GattServiceInfo
import io.github.zawa356.romlogger.j2534.stream.PumpedStreamLink
import io.github.zawa356.romlogger.j2534.stream.TcpStreamLink
import io.github.zawa356.romlogger.j2534.stream.UsbSerialPort
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A whole session over each link implementation, the virtual ELM327 being at the far end. */
class Elm327OverLinksTest {
    private val config = Elm327Config(commandTimeoutMs = 500, resetTimeoutMs = 1_000, requestTimeoutMs = 700, maxRequestTimeoutMs = 1_000, searchTimeoutMs = 2_000, quietMs = 25, writeTimeoutMs = 400)

    /** GATT "UART" peripheral around a [VirtualElm327]; callbacks come from other threads. */
    private class ElmGatt(val elm: VirtualElm327, private val peerMtu: Int) : GattPort {
        private val rx = GattCharacteristicInfo(1, BleUartProfiles.uuid16(0xFFF1), canNotify = true)
        private val tx = GattCharacteristicInfo(2, BleUartProfiles.uuid16(0xFFF2), canWrite = true)
        private lateinit var listener: GattListener
        @Volatile var mtu = 23
        @Volatile var stallWrites = false
        val largestWrite = AtomicInteger()
        val largestNotification = AtomicInteger()

        private fun later(f: () -> Unit): Boolean { thread(isDaemon = true) { f() }; return true }

        override fun connect(listener: GattListener): Boolean { this.listener = listener; return later { listener.onConnected() } }
        override fun requestMtu(mtu: Int) = later { this.mtu = minOf(mtu, peerMtu); listener.onMtuChanged(this.mtu, 0) }
        override fun discoverServices() = later { listener.onServicesDiscovered(listOf(GattServiceInfo(BleUartProfiles.uuid16(0xFFF0), listOf(rx, tx))), 0) }

        override fun subscribe(characteristic: GattCharacteristicInfo, indicate: Boolean): Boolean {
            thread(isDaemon = true) {
                val buf = ByteArray(mtu - 3)
                try {
                    while (true) {
                        val n = elm.read(buf, 1_000)
                        largestNotification.accumulateAndGet(n, ::maxOf)
                        if (n > 0) listener.onNotification(rx.id, buf.copyOf(n))
                    }
                } catch (_: IOException) {
                    listener.onDisconnected(8)
                }
            }
            return later { listener.onSubscribed(rx.id, 0) }
        }

        override fun write(characteristic: GattCharacteristicInfo, value: ByteArray, withResponse: Boolean): Boolean {
            largestWrite.accumulateAndGet(value.size, ::maxOf)
            if (stallWrites) return true
            return later { try { elm.write(value); listener.onWritten(tx.id, 0) } catch (_: IOException) {} }
        }

        override fun close() = elm.close()
    }

    /** One-connection TCP server around a [VirtualElm327]. */
    private class ElmTcp(elm: VirtualElm327) : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort

        init {
            thread(isDaemon = true) {
                try {
                    server.accept().use { s ->
                        thread(isDaemon = true) {
                            val buf = ByteArray(7)
                            try { while (true) { val n = elm.read(buf, 1_000); if (n > 0) s.getOutputStream().write(buf, 0, n) } } catch (_: IOException) { s.close() }
                        }
                        val buf = ByteArray(64)
                        while (true) { val n = s.getInputStream().read(buf); if (n < 0) break; elm.write(buf.copyOf(n)) }
                    }
                } catch (_: IOException) {}
                elm.close()
            }
        }

        override fun close() = server.close()
    }

    private fun pumped(elm: VirtualElm327): ByteStreamLink = PumpedStreamLink("bt-spp", object : InputStream() {
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray): Int { while (true) { val n = elm.read(b, 1_000); if (n > 0) return n } }
    }, object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))
        override fun write(b: ByteArray) = elm.write(b)
    }) { elm.close() }

    private fun usb(elm: VirtualElm327): ByteStreamLink = CdcAcmLink.open(object : UsbSerialPort {
        override val inPacketSize = 64
        override fun controlOut(requestType: Int, request: Int, value: Int, index: Int, data: ByteArray, timeoutMs: Int) = data.size
        override fun bulkOut(bytes: ByteArray, timeoutMs: Int): Int { elm.write(bytes); return bytes.size }
        override fun bulkIn(buffer: ByteArray, timeoutMs: Int) = try { elm.read(buffer, timeoutMs) } catch (_: IOException) { -1 }
        override fun close() = elm.close()
    }, commInterface = 0)

    /** Start, bitmap, value, VIN (multi-frame), a lost byte with recovery, then a lost connection. */
    private fun assertWorks(name: String, elm: VirtualElm327, link: ByteStreamLink) {
        val s = Elm327Session(link, config)
        val info = s.start()
        assertTrue(info.echoInterlock, name)
        val t = Elm327Obd2Transport(s, lateAnswerWindowMs = 30)
        val source = Elm327MeasurementSource(t, info.protocol, synthetic = true, multiPid = true)
        source.refreshSupport()
        repeat(5) { assertEquals(listOf(1726.0, 60.0, 14.0), source.poll(listOf(0x0C, 0x0D, 0x42).map { source.keyOf(it) }, 0).map { it.valueOrNull }, name) }
        assertEquals(Obd2VehicleProfile.SYNTHETIC_VIN, assertIs<Obd2Result.Ok<String>>(Obd2Client(t).readVin()).value, name)
        assertEquals(0, s.resyncs, name)
        var armed = true
        elm.replyFilter = { l, x -> if (armed && l == "0105") x.drop(1).also { armed = false } else x }
        fun coolant() = source.poll(listOf(source.keyOf(5)), 0).single()
        assertEquals(MissingReason.MALFORMED_FRAME, coolant().missingReasonOrNull, name)
        assertEquals(83.0, coolant().valueOrNull, name)
        elm.loseLink()
        assertEquals(MissingReason.LINK_DOWN, coolant().missingReasonOrNull, name)
        assertTrue(s.failed, name)
        assertFailsWith<IOException>(name) { link.read(ByteArray(1), 1) }
    }

    @Test
    fun bleWithSmallAndLargeMtu() {
        for (mtu in listOf(23, 185, 247)) {
            val gatt = ElmGatt(VirtualElm327(quirks = Elm327Quirks(spacesStuckOn = true)), mtu)
            assertWorks("mtu $mtu", gatt.elm, BleUartLink.open(gatt, BleUartOptions(requestMtu = if (mtu == 23) null else mtu)))
            assertTrue(gatt.largestWrite.get() <= mtu - 3 && gatt.largestNotification.get() <= mtu - 3)
        }
    }

    @Test
    fun tcpLoopback() {
        val elm = VirtualElm327()
        ElmTcp(elm).use { assertWorks("tcp", elm, TcpStreamLink.connect("127.0.0.1", it.port)) }
    }

    @Test
    fun pumpedStreamsAndUsbSerial() {
        VirtualElm327().let { assertWorks("spp-like", it, pumped(it)) }
        VirtualElm327().let { assertWorks("usb-cdc", it, usb(it)) }
    }

    /** Writes block until close, as a full RFCOMM or TCP send buffer does. */
    private class StuckWrites(private val inner: ByteStreamLink) : ByteStreamLink by inner {
        @Volatile var stuck = false
        val closes = AtomicInteger()
        private val released = CountDownLatch(1)
        override fun write(bytes: ByteArray) {
            if (stuck) { released.await(5, TimeUnit.SECONDS); throw IOException("link is closed") }
            inner.write(bytes)
        }
        override fun close() { closes.incrementAndGet(); released.countDown(); inner.close() }
    }

    @Test
    fun aWriteThatNeverReturnsEndsTheSession() {
        val stuckAtStart = StuckWrites(VirtualElm327()).also { it.stuck = true }
        val t0 = System.nanoTime()
        assertEquals(Elm327Error.LINK_LOST, assertFailsWith<Elm327Exception> { Elm327Session(stuckAtStart, config).start() }.error)
        assertTrue(System.nanoTime() - t0 < 3_000_000_000L && stuckAtStart.closes.get() >= 1)

        val link = StuckWrites(VirtualElm327())
        val s = Elm327Session(link, config).also { it.start() }
        link.stuck = true
        assertEquals(Elm327Error.LINK_LOST, assertIs<Elm327Reply.Failed>(s.request(byteArrayOf(1, 0x0C))).error)
        assertTrue(s.failed)

        val gatt = ElmGatt(VirtualElm327(), 23)
        val b = Elm327Session(BleUartLink.open(gatt, BleUartOptions(requestMtu = null)), config).also { it.start() }
        gatt.stallWrites = true
        assertEquals(Elm327Error.LINK_LOST, assertIs<Elm327Reply.Failed>(b.request(byteArrayOf(1, 0x0C))).error)
    }

    @Test
    fun closeFromAnotherThreadEndsAWaitingRequest() {
        val elm = VirtualElm327()
        ElmTcp(elm).use { tcp ->
            val s = Elm327Session(TcpStreamLink.connect("127.0.0.1", tcp.port), Elm327Config(quietMs = 25)).also { it.start() }
            elm.extraDelayMs = { 4_000 }
            val got = Collections.synchronizedList(mutableListOf<Elm327Reply>())
            val worker = thread { got += s.request(byteArrayOf(1, 0x0C)) }
            Thread.sleep(150)
            s.close()
            worker.join(1_000)
            assertEquals(Elm327Error.LINK_LOST, assertIs<Elm327Reply.Failed>(got.single()).error)
            assertEquals(Elm327Error.SESSION_DOWN, assertIs<Elm327Reply.Failed>(s.request(byteArrayOf(1, 0x0C))).error)
        }
    }
}
