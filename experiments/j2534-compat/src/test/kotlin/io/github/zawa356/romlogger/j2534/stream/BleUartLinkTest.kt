package io.github.zawa356.romlogger.j2534.stream

import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun u(short: Int): UUID = BleUartProfiles.uuid16(short)

private val FFF0 = GattServiceInfo(u(0xFFF0), listOf(
    GattCharacteristicInfo(1, u(0xFFF1), canNotify = true),
    GattCharacteristicInfo(2, u(0xFFF2), canWrite = true, canWriteNoResponse = true),
))
private val DEVICE_INFO = GattServiceInfo(u(0x180A), listOf(GattCharacteristicInfo(9, u(0x2A29))))

/** Scripted peripheral. Callbacks come from another thread unless [synchronous]. */
private class FakeGatt(
    private val services: List<GattServiceInfo> = listOf(DEVICE_INFO, FFF0),
    private val peerMtu: Int = 247,
    private val synchronous: Boolean = false,
) : GattPort {
    enum class Step { CONNECT, MTU, DISCOVER, SUBSCRIBE, WRITE }

    lateinit var listener: GattListener
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val writes: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())
    val outstanding = AtomicInteger()
    val maxOutstanding = AtomicInteger()
    val closes = AtomicInteger()

    /** Steps that are accepted but never complete / not started / completed with this status. */
    val silent = mutableSetOf<Step>()
    val refused = mutableSetOf<Step>()
    val status = mutableMapOf<Step, Int>()
    var onWrite: (Int) -> Unit = {}

    private fun answer(step: Step, call: String, callback: (Int) -> Unit): Boolean {
        calls += call
        if (step in refused) return false
        maxOutstanding.accumulateAndGet(outstanding.incrementAndGet(), ::maxOf)
        if (step in silent) return true
        val run = { outstanding.decrementAndGet(); callback(status[step] ?: 0) }
        if (synchronous) run() else Thread(run).start()
        return true
    }

    override fun connect(listener: GattListener): Boolean {
        this.listener = listener
        return answer(Step.CONNECT, "connect") { if (it == 0) listener.onConnected() else listener.onDisconnected(it) }
    }

    override fun requestMtu(mtu: Int) =
        answer(Step.MTU, "mtu $mtu") { listener.onMtuChanged(if (it == 0) minOf(mtu, peerMtu) else 23, it) }

    override fun discoverServices() = answer(Step.DISCOVER, "discover") { listener.onServicesDiscovered(services, it) }

    override fun subscribe(characteristic: GattCharacteristicInfo, indicate: Boolean) =
        answer(Step.SUBSCRIBE, "subscribe ${characteristic.id} indicate=$indicate") { listener.onSubscribed(characteristic.id, it) }

    override fun write(characteristic: GattCharacteristicInfo, value: ByteArray, withResponse: Boolean): Boolean {
        writes += value
        onWrite(writes.size)
        return answer(Step.WRITE, "write ${characteristic.id} response=$withResponse") { listener.onWritten(characteristic.id, it) }
    }

    override fun close() { closes.incrementAndGet() }
}

class BleUartProfilesTest {
    private fun service(short: Int, vararg c: GattCharacteristicInfo) = GattServiceInfo(u(short), c.toList())

    @Test
    fun tableIsWellFormed() {
        assertEquals(BleUartProfiles.ALL.size, BleUartProfiles.ALL.map { it.id }.toSet().size)
        assertTrue(BleUartProfiles.ALL.all { it.source.startsWith("https://") && it.reportedOn.isNotEmpty() })
        assertEquals("0000fff0-0000-1000-8000-00805f9b34fb", u(0xFFF0).toString())
    }

    @Test
    fun picksTheKnownServiceByRole() {
        val s = BleUartProfiles.select(listOf(DEVICE_INFO, FFF0))!!
        assertEquals(listOf("fff0", 1, 2, false), listOf(s.profile.id, s.rx.id, s.tx.id, s.rolesFromProperties))
        val single = BleUartProfiles.select(listOf(service(0xFFE0,
            GattCharacteristicInfo(4, u(0xFFE1), canNotify = true, canWriteNoResponse = true))))!!
        assertEquals(listOf("ffe0", 4, 4), listOf(single.profile.id, single.rx.id, single.tx.id))
    }

    @Test
    fun swappedRolesFollowThePropertiesOnlyWhenUnambiguous() {
        val swapped = service(0xFFF0,
            GattCharacteristicInfo(1, u(0xFFF1), canWrite = true), GattCharacteristicInfo(2, u(0xFFF2), canNotify = true))
        val s = BleUartProfiles.select(listOf(swapped))!!
        assertEquals(listOf(2, 1, true), listOf(s.rx.id, s.tx.id, s.rolesFromProperties))
        val ambiguous = service(0xFFF0, *swapped.characteristics.toTypedArray(),
            GattCharacteristicInfo(3, u(0xFFF3), canWrite = true))
        assertNull(BleUartProfiles.select(listOf(ambiguous)))
    }

    @Test
    fun unknownServicesAreNeverUsed() {
        val unknown = service(0x1234, GattCharacteristicInfo(1, u(0x1235), canNotify = true, canWrite = true))
        assertNull(BleUartProfiles.select(listOf(unknown)))
        assertNull(BleUartProfiles.matching(listOf(u(0x1234))))
        assertEquals("18f0", BleUartProfiles.matching(listOf(u(0x180A), u(0x18F0)))?.id)
    }
}

class BleUartLinkTest {
    private val fast = BleUartOptions(connectTimeoutMs = 60, discoverTimeoutMs = 60, operationTimeoutMs = 60)

    @Test
    fun setUpOrderAndIdentificationExchange() {
        val g = FakeGatt()
        BleUartLink.open(g).use { link ->
            assertEquals(listOf("connect", "mtu 247", "discover", "subscribe 1 indicate=false"), g.calls.toList())
            assertEquals(247, link.mtu)
            link.write(ascii("ATI\r"))
            assertEquals("write 2 response=true", g.calls.last())
            g.listener.onNotification(1, ascii("ELM327"))
            g.listener.onNotification(9, ascii("other characteristic"))
            g.listener.onNotification(1, ascii(" v1.5\r\r>"))
            assertEquals("ELM327 v1.5\r\r>", link.readExactly(14))
            assertEquals(0, link.read(ByteArray(4), 0))
        }
        assertEquals(1, g.closes.get())
    }

    @Test
    fun synchronousCallbacksWorkToo() {
        val g = FakeGatt(synchronous = true)
        BleUartLink.open(g).use { it.write(ascii("ATI\r")) }
        assertEquals(1, g.writes.size)
    }

    @Test
    fun writesAreChunkedToTheMtuWithOneOutstanding() {
        val g = FakeGatt(peerMtu = 23)
        val data = ByteArray(50) { it.toByte() }
        BleUartLink.open(g).use { it.write(data) }
        assertEquals(listOf(20, 20, 10), g.writes.map { it.size })
        assertTrue(g.writes.flatMap { it.toList() } == data.toList())
        assertEquals(1, g.maxOutstanding.get())
    }

    @Test
    fun anUnbelievableMtuIsCapped() {
        val g = FakeGatt(peerMtu = 517)
        BleUartLink.open(g, BleUartOptions(requestMtu = 517)).use {
            assertEquals(517, it.mtu)
            it.write(ByteArray(300))
        }
        assertEquals(listOf(244, 56), g.writes.map { it.size })
    }

    @Test
    fun mtuIsOptional() {
        for (prepare in listOf<(FakeGatt) -> Unit>(
            { it.refused += FakeGatt.Step.MTU },
            { it.silent += FakeGatt.Step.MTU },
            { it.status[FakeGatt.Step.MTU] = 4 },
        )) {
            val g = FakeGatt().also(prepare)
            BleUartLink.open(g, BleUartOptions(operationTimeoutMs = 500)).use { assertEquals(23, it.mtu) }
        }
        val g = FakeGatt()
        BleUartLink.open(g, BleUartOptions(requestMtu = null)).close()
        assertFalse(g.calls.any { it.startsWith("mtu") })
    }

    @Test
    fun everyFailedStepEndsOpenWithinItsTimeoutAndClosesThePort() {
        val needed = listOf(FakeGatt.Step.CONNECT, FakeGatt.Step.DISCOVER, FakeGatt.Step.SUBSCRIBE)
        for (step in needed) for (how in 0..2) {
            val g = FakeGatt()
            when (how) {
                0 -> g.refused += step
                1 -> g.silent += step
                else -> g.status[step] = 133
            }
            assertFailsWith<IOException>("$step/$how") { BleUartLink.open(g, fast) }
            assertEquals(1, g.closes.get(), "$step/$how")
        }
    }

    @Test
    fun anUnknownPeripheralIsReportedAndNothingIsWritten() {
        val g = FakeGatt(services = listOf(DEVICE_INFO))
        val e = assertFailsWith<BleUartNotFoundException> { BleUartLink.open(g) }
        assertEquals(listOf(DEVICE_INFO), e.services)
        assertTrue(g.writes.isEmpty() && g.calls.none { it.startsWith("subscribe") })
        assertEquals(1, g.closes.get())
    }

    @Test
    fun indicationAndWriteWithoutResponseAreUsedWhenThatIsAllThereIs() {
        val g = FakeGatt(services = listOf(GattServiceInfo(u(0xFFE0),
            listOf(GattCharacteristicInfo(5, u(0xFFE1), canIndicate = true, canWriteNoResponse = true)))))
        BleUartLink.open(g).use { it.write(ascii("ATI\r")) }
        assertTrue(g.calls.contains("subscribe 5 indicate=true"))
        assertEquals("write 5 response=false", g.calls.last())
    }

    @Test
    fun aFailedChunkStopsTheCommandAndBreaksTheLink() {
        for (how in 0..2) {
            val g = FakeGatt(peerMtu = 23)
            g.onWrite = { n ->
                if (n == 2) when (how) {
                    0 -> g.refused += FakeGatt.Step.WRITE
                    1 -> g.silent += FakeGatt.Step.WRITE
                    else -> g.status[FakeGatt.Step.WRITE] = 3
                }
            }
            BleUartLink.open(g, BleUartOptions(operationTimeoutMs = 300)).use { link ->
                assertFailsWith<IOException> { link.write(ByteArray(60)) }
                assertEquals(2, g.writes.size, "nothing after the failed chunk")
                g.listener.onWritten(2, 0) // late completion
                assertFailsWith<IOException> { link.write(ascii("x")) }
                assertFailsWith<IOException> { link.read(ByteArray(4), 0) }
                assertEquals(2, g.writes.size)
            }
        }
    }

    @Test
    fun disconnectDeliversWhatArrivedThenFails() {
        val g = FakeGatt()
        BleUartLink.open(g).use { link ->
            g.listener.onNotification(1, ascii("part"))
            g.listener.onDisconnected(8)
            assertEquals("part", link.readExactly(4))
            assertTrue(assertFailsWith<IOException> { link.read(ByteArray(4), 1_000) }.message!!.contains("status 8"))
            assertFailsWith<IOException> { link.write(ascii("x")) }
        }
    }

    @Test
    fun disconnectAndCloseEndABlockedReadAndWrite() {
        for (end in listOf<(FakeGatt, BleUartLink) -> Unit>({ g, _ -> g.listener.onDisconnected(19) }, { _, l -> l.close() })) {
            val g = FakeGatt()
            val link = BleUartLink.open(g, BleUartOptions(operationTimeoutMs = 60_000))
            g.silent += FakeGatt.Step.WRITE
            val r = inBackground { link.read(ByteArray(4), 60_000) }
            val w = inBackground { link.write(ascii("ATI\r")) }
            end(g, link)
            assertIoFailure(r)
            assertIoFailure(w)
            repeat(2) { link.close() }
            assertEquals(1, g.closes.get())
            g.listener.onNotification(1, ascii("late"))
            assertFailsWith<IOException> { link.read(ByteArray(4), 0) }
        }
    }

    @Test
    fun overflowIsAnExplicitFailure() {
        val g = FakeGatt()
        BleUartLink.open(g, BleUartOptions(receiveCapacity = 8)).use { link ->
            g.listener.onNotification(1, ascii("12345678"))
            g.listener.onNotification(1, ascii("9"))
            assertEquals("12345678", link.readExactly(8))
            assertTrue(assertFailsWith<IOException> { link.read(ByteArray(4), 0) }.message!!.contains("overflow"))
        }
    }

    @Test
    fun closeRacingWithWritesNeverHangs() {
        repeat(50) {
            val g = FakeGatt(peerMtu = 23)
            val link = BleUartLink.open(g)
            val w = inBackground { while (true) link.write(ByteArray(45)) }
            link.close()
            assertIoFailure(w)
        }
    }
}
