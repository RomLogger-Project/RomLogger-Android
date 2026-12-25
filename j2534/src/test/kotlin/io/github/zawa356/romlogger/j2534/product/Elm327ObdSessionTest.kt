package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import io.github.zawa356.romlogger.j2534.elm327.Elm327Config
import io.github.zawa356.romlogger.j2534.elm327.Elm327Protocol
import io.github.zawa356.romlogger.j2534.elm327.Elm327Quirks
import io.github.zawa356.romlogger.j2534.elm327.VirtualElm327
import io.github.zawa356.romlogger.j2534.elm327.VirtualElmEcu
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class TestAuthorization(@Volatile override var isRevoked: Boolean = false) : VehicleOpenAuthorization {
    @Volatile override var isStopping = false
    var firmwares = mutableListOf<String>()
    var firmwareOk = true
    override fun acceptsFirmware(firmware: String): Boolean { firmwares += firmware; return firmwareOk }
}

internal val EXISTING_REASONS = SsmMissingReasons.run { setOf(NO_RESPONSE, BAD_RESPONSE, DECODE_FAILED, NOT_DEFINED) }

/** The product session over a pretend ELM327. All synthetic. */
class Elm327ObdSessionTest {
    private val config = Elm327Config(commandTimeoutMs = 150, resetTimeoutMs = 500, requestTimeoutMs = 200, maxRequestTimeoutMs = 400, searchTimeoutMs = 1_000, quietMs = 15)
    private val auth = TestAuthorization()
    private val data = mapOf(
        0x0B to byteArrayOf(180.toByte()), 0x33 to byteArrayOf(100), 0x0C to byteArrayOf(0x1A, 0xF8.toByte()), 0x0D to byteArrayOf(60),
        0x05 to byteArrayOf(0x7B), 0x0F to byteArrayOf(0x46), 0x0E to byteArrayOf(148.toByte()), 0x42 to byteArrayOf(0x36, 0xB0.toByte()),
    )

    private fun ecu(pids: Map<Int, ByteArray> = data, records: Map<Pair<Int, Int>, ByteArray> = emptyMap()) =
        VirtualElmEcu(0x7E8, Obd2VehicleProfile(pids, Obd2VehicleProfile.SYNTHETIC_VIN), records = records)

    private fun factory(set: String? = null, link: () -> ByteStreamLink) =
        ObdProduct.elm327(ObdProduct.catalog(set) as DefinedObdCatalog, auth, true, config, link)

    private fun VirtualElm327.count(vararg request: Int) = busRequests.count { it.contentEquals(ByteArray(request.size) { i -> request[i].toByte() }) }
    private fun ObdSession.one(id: String) = read(listOf(id)).single()

    @Test fun `values in order, unsupported and unreadable items missing without a request`() {
        val elm = VirtualElm327(ecus = listOf(ecu()))
        factory { elm }.open().use { s ->
            assertTrue(s.alive)
            assertNull(s.endReason)
            assertEquals("ELM327V2.2 / CAN_11BIT_500K", s.info)
            val ids = listOf("ecu.boost", "ecu.engine_speed", "ecu.iam", "ecu.maf", "ecu.coolant_temp", "ecu.engine_speed", "ecu.ignition_timing", "nonsense", "ecu.battery_voltage")
            val expected = listOf(80.0, 1726.0, null, null, 83.0, 1726.0, 10.0, null, 14.0)
            repeat(2) {
                val r = s.read(ids)
                assertEquals(ids, r.map { it.parameterId })
                assertEquals(expected, r.map { it.value })
                assertEquals(expected.map { if (it == null) SsmMissingReasons.NOT_DEFINED else null }, r.map { it.missingReason })
            }
            // MAF is not in the ECU's list; the rest went out as one request per call.
            assertTrue(elm.busRequests.none { 0x10.toByte() in it.drop(1) })
            assertEquals(2, elm.busRequests.count { it.size == 7 })
        }
        // Current data only: no vehicle information, no manufacturer service.
        assertTrue(elm.busRequests.all { it[0].toInt() == 0x01 })
    }

    @Test fun `boost needs both pressures of the same call`() {
        val noBaro = VirtualElm327(ecus = listOf(ecu(data - 0x33)))
        factory { noBaro }.open().use {
            assertEquals(ObdValue("ecu.boost", null, SsmMissingReasons.NOT_DEFINED), it.one("ecu.boost"))
            assertEquals(0, noBaro.count(1, 0x0B))
            assertEquals(180.0, it.one("ecu.obd_manifold_pressure").value)
        }
        val elm = VirtualElm327(ecus = listOf(ecu()))
        factory { elm }.open().use {
            assertEquals(80.0, it.one("ecu.boost").value)
            elm.replyFilter = { line, r -> if (line == "0133" || line.startsWith("01") && line.length > 4) "NO DATA" else r }
            assertEquals(ObdValue("ecu.boost", null, SsmMissingReasons.NO_RESPONSE), it.one("ecu.boost"))
        }
    }

    @Test fun `a refused PID is not asked again`() {
        val elm = VirtualElm327(ecus = listOf(ecu()))
        elm.replyFilter = { line, r -> if (line == "010C") "7E8037F0131000000 00".replace(" ", "") else r }
        factory { elm }.open().use { s ->
            repeat(3) { assertEquals(SsmMissingReasons.NOT_DEFINED, s.one("ecu.engine_speed").missingReason) }
            assertEquals(1, elm.count(1, 0x0C))
            assertEquals(60.0, s.one("ecu.vehicle_speed").value)
        }
    }

    @Test fun `a silent item is asked less often and does not block the others`() {
        val elm = VirtualElm327(quirks = Elm327Quirks(), ecus = listOf(ecu()))
        elm.replyFilter = { line, r -> if (line == "010C" || line.startsWith("01") && line.length > 4) "NO DATA" else r }
        factory { elm }.open().use { s ->
            val ids = listOf("ecu.engine_speed", "ecu.vehicle_speed")
            repeat(20) {
                val (rpm, speed) = s.read(ids)
                assertEquals(SsmMissingReasons.NO_RESPONSE, rpm.missingReason)
                assertEquals(60.0, speed.value)
            }
            assertEquals(SourceObdSession.SILENT_LIMIT, elm.count(1, 0x0C))
            elm.replyFilter = { _, r -> r }
            assertTrue((1..SourceObdSession.SILENT_PAUSE).any { s.read(ids)[0].value == 1726.0 })
        }
    }

    @Test fun `an ECU that is off costs one group of requests per call and is read again when it is back`() {
        val e = ecu()
        val elm = VirtualElm327(ecus = listOf(e))
        factory { elm }.open().use { s ->
            val ids = listOf("ecu.engine_speed", "ecu.vehicle_speed", "ecu.boost", "ecu.coolant_temp", "ecu.intake_air_temp", "ecu.battery_voltage", "ecu.ignition_timing")
            assertTrue(s.read(ids).all { it.value != null })
            e.silent = true
            val before = elm.busRequests.size
            assertTrue(s.read(ids).all { it.missingReason == SsmMissingReasons.NO_RESPONSE })
            assertTrue(elm.busRequests.drop(before).none { 0x0E.toByte() in it.drop(1) }, elm.busRequests.drop(before).joinToString { it.joinToString("") { b -> "%02X".format(b) } })
            assertTrue(s.alive)
            repeat(3) { s.read(ids) }
            e.silent = false
            assertTrue((1..10).any { s.read(ids).all { v -> v.value != null } })
        }
    }

    @Test fun `manufacturer reads only for the chosen set, on its own unit`() {
        fun car() = VirtualElm327(ecus = listOf(ecu(), VirtualElmEcu(0x7E9, null, records = mapOf((0x22 to 0x1017) to byteArrayOf(130.toByte())))))
        val id = "ecu.mfr_subaru_cvt_cvt_temp"
        val off = car()
        factory { off }.open().use { assertEquals(SsmMissingReasons.NOT_DEFINED, it.one(id).missingReason) }
        assertTrue(off.busRequests.all { it[0].toInt() == 0x01 })
        val on = car()
        factory("subaru_cvt") { on }.open().use {
            val r = it.read(listOf("ecu.engine_speed", id))
            assertEquals(listOf(1726.0, 80.0), r.map { v -> v.value })
            assertEquals(1726.0, it.one("ecu.engine_speed").value)
        }
        assertEquals(setOf(0x01, 0x22), on.busRequests.map { it[0].toInt() }.toSet())
        assertEquals(1, on.count(0x22, 0x10, 0x17))
        // On a K-line car the set cannot be read; generic OBD still can.
        val kline = VirtualElm327(Elm327Protocol.ISO14230_FAST)
        factory("subaru_cvt") { kline }.open().use {
            assertEquals(SsmMissingReasons.NOT_DEFINED, it.one(id).missingReason)
            assertEquals(1726.0, it.one("ecu.engine_speed").value)
        }
    }

    @Test fun `what this car offers`() {
        val ids = listOf("ecu.engine_speed", "ecu.boost", "ecu.maf", "ecu.iam", "ecu.mfr_subaru_cvt_cvt_temp", "nonsense")
        factory("subaru_cvt") { VirtualElm327(ecus = listOf(ecu())) }.open().use {
            assertEquals(setOf("ecu.engine_speed", "ecu.boost", "ecu.mfr_subaru_cvt_cvt_temp"), it.readable(ids))
        }
        val kline = VirtualElm327(Elm327Protocol.ISO14230_FAST)
        factory("subaru_cvt") { kline }.open().use {
            assertEquals(setOf("ecu.engine_speed", "ecu.maf"), it.readable(ids))
            val before = kline.busRequests.size
            it.read(ids - it.readable(ids))
            assertEquals(before, kline.busRequests.size)
        }
        // A PID the ECU lists but refuses is not offered any more.
        val elm = VirtualElm327(ecus = listOf(ecu())).also { e -> e.replyFilter = { line, r -> if (line == "010C") "7E8037F013100000000" else r } }
        factory { elm }.open().use { s ->
            s.one("ecu.engine_speed")
            assertEquals(emptySet(), s.readable(listOf("ecu.engine_speed")))
        }
    }

    @Test fun `a slow cycle comes in parts, the two pressures of the boost in one`() {
        val kline = VirtualElm327(Elm327Protocol.ISO14230_FAST, ecus = listOf(VirtualElmEcu(VirtualElm327.defaultAddress(Elm327Protocol.ISO14230_FAST), Obd2VehicleProfile(data, Obd2VehicleProfile.SYNTHETIC_VIN))))
        factory { kline }.open().use { s ->
            kline.extraDelayMs = { 110 }
            val parts = ArrayList<List<String>>()
            val ids = listOf("ecu.engine_speed", "ecu.iam", "ecu.vehicle_speed", "ecu.boost", "ecu.coolant_temp")
            s.read(ids) { p -> assertTrue(p.all { it.value != null || it.parameterId == "ecu.iam" }); parts += p.map { it.parameterId } }
            assertEquals(listOf(listOf("ecu.iam", "ecu.boost"), listOf("ecu.engine_speed"), listOf("ecu.vehicle_speed"), listOf("ecu.coolant_temp")), parts)
            kline.extraDelayMs = { 0 }
            parts.clear()
            s.read(ids) { p -> parts += p.map { it.parameterId } }
            assertTrue(parts.size < 4)
            assertEquals(ids.sorted(), parts.flatten().sorted())
        }
    }

    /** Counts writes and revokes before the n-th one. */
    private inner class Revoking(val elm: VirtualElm327, private val before: Int) : ByteStreamLink by elm {
        val writes = AtomicInteger()
        private var bytes = 0
        override fun write(bytes: ByteArray) {
            assertFalse(auth.isRevoked, "written after the revocation")
            elm.write(bytes)
            if (writes.incrementAndGet() == before) auth.isRevoked = true
            this.bytes += bytes.size
        }
        fun assertNothingElse() = assertEquals(bytes, elm.bytesReceived)
    }

    @Test fun `nothing is written after the revocation, whichever write it falls behind`() {
        val total = Revoking(VirtualElm327(ecus = listOf(ecu())), -1).also { l ->
            factory { l }.open().use { it.read(listOf("ecu.engine_speed")) }
        }.writes.get()
        assertTrue(total > 20)
        for (n in 1..total) {
            auth.isRevoked = false
            val link = Revoking(VirtualElm327(ecus = listOf(ecu())), n)
            val session = try {
                factory { link }.open()
            } catch (_: VehicleSafetyRefusedException) {
                null
            }
            if (session != null) {
                session.read(listOf("ecu.engine_speed"))
                assertFalse(session.alive)
                assertEquals("authorization revoked", session.endReason)
                assertEquals(SsmMissingReasons.NO_RESPONSE, session.one("ecu.engine_speed").missingReason)
                session.close()
            }
            assertEquals(n, link.writes.get())
            link.assertNothingElse()
        }
        var opened = false
        assertFailsWith<VehicleSafetyRefusedException> { factory { opened = true; VirtualElm327() }.open() }
        assertFalse(opened)
    }

    @Test fun `close from another thread and a revocation end a waiting read`() {
        for (end in listOf<(ObdSession) -> Unit>({ it.close() }, { auth.isRevoked = true })) {
            auth.isRevoked = false
            val elm = VirtualElm327(ecus = listOf(ecu()))
            val s = ObdProduct.elm327(ObdProduct.catalog(null) as DefinedObdCatalog, auth, true, Elm327Config(requestTimeoutMs = 6_000)) { elm }.open()
            elm.extraDelayMs = { 5_000 }
            thread { Thread.sleep(150); end(s) }
            val t = System.nanoTime()
            assertEquals(SsmMissingReasons.NO_RESPONSE, s.one("ecu.engine_speed").missingReason)
            assertTrue(System.nanoTime() - t < 2_000_000_000L)
            assertFalse(s.alive)
            assertNotNull(s.endReason)
            val written = elm.bytesReceived
            s.one("ecu.engine_speed")
            assertEquals(written, elm.bytesReceived)
        }
    }

    @Test fun `a lost link ends the session, the reason stays after close`() {
        val elm = VirtualElm327(ecus = listOf(ecu()))
        val s = factory { elm }.open()
        elm.loseLink()
        assertEquals(SsmMissingReasons.NO_RESPONSE, s.one("ecu.engine_speed").missingReason)
        assertFalse(s.alive)
        assertEquals("adapter: LINK_LOST", s.endReason)
        s.close()
        assertEquals("adapter: LINK_LOST", s.endReason)
    }

    @Test fun `failures to open - try again or not`() {
        val e = assertFailsWith<IOException> { factory { throw IllegalStateException("AA:BB:CC:DD:EE:FF") }.open() }
        assertFalse("AA:BB" in e.message!!)
        val off = VirtualElm327(ecus = listOf(ecu().also { it.silent = true }))
        assertFalse(assertFailsWith<IOException> { factory { off }.open() } is VehicleSafetyRefusedException)
        assertFailsWith<IOException> { off.write(byteArrayOf(0)) } // closed
        // Keep-alive messages nobody can switch off.
        val noisy = VirtualElm327(Elm327Protocol.ISO9141_2, Elm327Quirks(unknownCommands = listOf("ATSW")))
        assertFailsWith<VehicleSafetyRefusedException> { factory { noisy }.open() }
    }

    @Test fun `only existing reason strings are used`() {
        for (r in MissingReason.entries) assertTrue(SourceObdSession.productReason(r) in EXISTING_REASONS, r.name)
    }

    @Test fun `identification writes ATZ and ATI only and closes the link`() {
        val elm = VirtualElm327(quirks = Elm327Quirks(identity = "OBDII v1.5 0123456789ABCDEF"))
        assertEquals("OBDIIV1.***", ObdProduct.identifyElm327(elm))
        assertEquals(setOf("ATZ", "ATI"), elm.executedLines.toSet())
        assertEquals(0, elm.busRequests.size)
        assertFailsWith<IOException> { elm.write(byteArrayOf(0)) }
        val dead = VirtualElm327().also { it.promptAfter = { false }; it.replyFilter = { _, _ -> "" } }
        assertFailsWith<IOException> { ObdProduct.identifyElm327(dead) }
        assertFailsWith<IOException> { dead.write(byteArrayOf(0)) }
    }

    @Test fun `an interrupted request in the adapter's input is not executed by the identification`() {
        val elm = VirtualElm327().also { it.write("04".toByteArray()) }
        assertEquals("ELM327V2.2", ObdProduct.identifyElm327(elm))
        assertEquals(0, elm.busRequests.size)
    }

    @Test fun `the synthetic car reads every item of every set it can reach`() {
        // Subaru over CAN needs a definition file, see NewProtocolsTest.
        for (set in listOf(null) + ObdProduct.makerSets().map { it.id } - ObdProduct.SSM_OVER_CAN) {
            val c = ObdProduct.catalog(set)
            val ids = c.items.map { it.parameterId }
            ObdProduct.synthetic(c).open().use { s ->
                val r = s.read(ids)
                assertEquals(ids, r.map { it.parameterId })
                for (v in r) {
                    assertTrue((v.value == null) != (v.missingReason == null))
                    assertTrue(v.missingReason == null || v.missingReason in EXISTING_REASONS)
                }
                assertTrue(r.take(12).filter { v -> c.items.first { it.parameterId == v.parameterId }.readable }.all { it.value != null }, "$set $r")
                if (set != null && set != ObdProduct.J1939) assertTrue(r.any { it.parameterId.startsWith("ecu.mfr_") && it.value != null }, "$set $r")
                assertTrue(s.alive)
            }
        }
    }
}
