package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.SsmParameterAddress
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionCatalogStore
import io.github.zawa356.romlogger.core.vehicle.product.DefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.ImportResult
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags
import io.github.zawa356.romlogger.j2534.api.PassThruMsg
import io.github.zawa356.romlogger.j2534.can.J2534CanData
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus
import io.github.zawa356.romlogger.j2534.elm327.Elm327Address
import io.github.zawa356.romlogger.j2534.elm327.Elm327Allowlist
import io.github.zawa356.romlogger.j2534.elm327.Elm327Config
import io.github.zawa356.romlogger.j2534.elm327.Elm327Destination
import io.github.zawa356.romlogger.j2534.elm327.Elm327Protocol
import io.github.zawa356.romlogger.j2534.elm327.Elm327Quirks
import io.github.zawa356.romlogger.j2534.elm327.Elm327RequestPolicy
import io.github.zawa356.romlogger.j2534.elm327.J1850Framing
import io.github.zawa356.romlogger.j2534.elm327.J1939Parameters
import io.github.zawa356.romlogger.j2534.elm327.VirtualElm327
import io.github.zawa356.romlogger.j2534.elm327.VirtualElmEcu
import io.github.zawa356.romlogger.j2534.obd.Obd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2VehicleProfile
import io.github.zawa356.romlogger.j2534.obd.ObdOnUds
import io.github.zawa356.romlogger.j2534.obd.ObdOnUdsPolicy
import io.github.zawa356.romlogger.j2534.obd.VirtualObd2Ecu
import io.github.zawa356.romlogger.j2534.openportcan.FakeOpenPortCanAdapter
import io.github.zawa356.romlogger.j2534.openportcan.FakeOpenPortCanUsb
import io.github.zawa356.romlogger.j2534.ssmcan.SsmCanClient
import io.github.zawa356.romlogger.j2534.ssmcan.SsmCanReadOnlyPolicy
import io.github.zawa356.romlogger.j2534.ssmcan.SsmCanReads
import io.github.zawa356.romlogger.j2534.ssmcan.SsmCanResult
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** SSM over CAN, J1850, OBD on UDS, BMW addressing and J1939. Every ECU is made up. */
class NewProtocolsTest {
    private val config = Elm327Config(commandTimeoutMs = 150, resetTimeoutMs = 500, requestTimeoutMs = 200, maxRequestTimeoutMs = 400, searchTimeoutMs = 1_000, quietMs = 15, tryObdOnUds = true)
    private val auth = TestAuthorization()
    private val data = mapOf(0x0C to byteArrayOf(0x1A, 0xF8.toByte()), 0x0D to byteArrayOf(60), 0x05 to byteArrayOf(0x7B), 0x5B to byteArrayOf(0x80.toByte()))

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
    private fun open(catalog: ObdCatalog, elm: VirtualElm327) = ObdProduct.elm327Any(catalog, auth, false, config) { elm }.open()
    private fun ObdSession.one(id: String) = read(listOf(id)).single()

    // ---- SSM over CAN -----------------------------------------------------------------------

    private val definition = run {
        val files = object : DefinitionFiles {
            val m = HashMap<String, ByteArray>()
            override fun read(name: String) = m[name]
            override fun writeAtomically(name: String, bytes: ByteArray) { m[name] = bytes }
            override fun delete(name: String) { m.remove(name) }
        }
        assertIs<ImportResult.Imported>(DefinitionCatalogStore(files, SystemClock).import("synthetic", SyntheticProductDefinition.bytes(), synthetic = true)).catalog
    }
    private val ssm = ObdProduct.ssmOverCan(definition)

    @Test fun `SSM over CAN reads the items of the definition, one address per request on an ELM327`() {
        val elm = SyntheticObdCar.ssmOverCan()
        open(ssm, elm).use { s ->
            assertTrue(s.info.endsWith("SSM over CAN"))
            val ids = ssm.items.filter { it.readable }.map { it.parameterId }
            assertTrue(ids.size > 10)
            val r = s.read(ids + "nonsense")
            assertEquals(ids + "nonsense", r.map { it.parameterId })
            assertTrue(r.dropLast(1).count { it.value != null } >= ids.size - 1, r.toString())
            assertEquals(SsmMissingReasons.NOT_DEFINED, r.last().missingReason)
            assertTrue(s.alive)
        }
        // The adapter's opening request, then nothing but the identification and single address reads.
        assertContentEquals(bytes(1, 0), elm.busRequests.first())
        assertContentEquals(bytes(0xAA), elm.busRequests[1])
        assertTrue(elm.busRequests.drop(2).all { it.size == 5 && it[0] == 0xA8.toByte() && it[1].toInt() == 0 })
        assertTrue(elm.executedLines.contains("ATSH7E0"))
    }

    @Test fun `items the ECU is silent about do not hide the others`() {
        val car = SyntheticObdCar.ssmOverCan()
        val ecu = car.ecus.single()
        val ids = ssm.items.filter { it.readable }.map { it.parameterId }.take(6)
        val silent = HashSet<List<Byte>>()
        val elm = VirtualElm327(ecus = listOf(VirtualElmEcu(0x7E8, other = { r -> if (r.toList() in silent) null else ecu.other(r) })))
        open(ssm, elm).use { s ->
            for (id in ids.take(2)) { val n = elm.busRequests.size; s.one(id); silent += elm.busRequests.drop(n).filter { it[0] == 0xA8.toByte() }.map { it.toList() } }
            repeat(2) { s.read(ids) }
            assertEquals(ids.drop(2), s.read(ids).filter { it.value != null }.map { it.parameterId })
        }
    }

    @Test fun `SSM over CAN needs an ECU that knows it, and a definition`() {
        assertTrue(ObdProduct.catalog(ObdProduct.SSM_OVER_CAN).items.isEmpty())
        val e = assertFailsWith<IOException> { open(ssm, VirtualElm327()) }
        assertTrue("does not answer" in e.message!!)
        assertFailsWith<IOException> { open(ssm, VirtualElm327(Elm327Protocol.ISO9141_2)) }
        assertTrue(ssm.fingerprint != definition.summary.fingerprint && ssm.fingerprint.length == 64)
    }

    @Test fun `SSM requests have one permitted form`() {
        val ok = listOf(bytes(0xAA), bytes(0xA8, 0, 0, 0, 0x0E), SsmCanReads.read(List(40) { it }))
        for (p in ok) for (id in listOf(0x7E0, 0x7E1)) assertNull(SsmCanReads.refusal(id, p))
        val bad = listOf(
            bytes(), bytes(0xAA, 0), bytes(0xA8, 1, 0, 0, 0x0E), bytes(0xA8, 0), bytes(0xA8, 0, 0, 0), bytes(0xA8, 0, 0, 0, 1, 2), bytes(0xA0, 0, 0, 0, 0, 1),
            bytes(0xB0, 0, 0, 0, 1), bytes(0xB8, 0, 0, 0, 1), bytes(0xBF), bytes(0x04), bytes(0x27, 1), bytes(0x10, 3), bytes(0xA8, 0) + ByteArray(41 * 3),
        )
        val policy = SsmCanReadOnlyPolicy()
        fun msg(id: Int, p: ByteArray, flags: Int = J2534TxFlags.ISO15765_FRAME_PAD, protocol: Int = J2534Protocol.ISO15765) = PassThruMsg(protocol, 0, flags, 0, J2534CanData.build(id, p))
        for (p in bad) { assertNotNull(SsmCanReads.refusal(0x7E0, p)); assertNotNull(policy.check(msg(0x7E0, p))) }
        for (p in ok) {
            assertNull(policy.check(msg(0x7E0, p)))
            for (id in listOf(0x7DF, 0x7E2, 0x7E8, 0x700)) assertNotNull(policy.check(msg(id, p)))
            assertNotNull(policy.check(msg(0x7E0, p, J2534TxFlags.CAN_29BIT_ID)))
            assertNotNull(policy.check(msg(0x7E0, p, protocol = J2534Protocol.CAN)))
        }
        // The outer limit of the adapter path holds even for a policy that allows everything.
        val anything = Elm327RequestPolicy { _, _ -> null }
        val here = Elm327Destination(Elm327Protocol.CAN_11BIT_500K, false, 0x7E0)
        assertNull(Elm327Allowlist.checkRequest(bytes(0xA8, 0, 0, 0, 1), here, anything))
        for (p in bad) assertNotNull(Elm327Allowlist.checkRequest(p, here, anything))
        for (d in listOf(here.copy(functional = true), here.copy(requestId = 0x7E3), here.copy(protocol = Elm327Protocol.CAN_29BIT_500K), here.copy(protocol = null), here.copy(protocol = Elm327Protocol.ISO9141_2))) {
            assertNotNull(Elm327Allowlist.checkRequest(bytes(0xAA), d, anything))
        }
    }

    /** Answers from [memory]; may refuse, stay silent, or change the memory between requests. */
    private class FakeUnit(val memory: (Int) -> Int, var most: Int = 40, val bad: Int = -1, val nrc: Int = 0x31, val ignoresLong: Boolean = false) : Obd2Transport {
        var pendingOnly = false
        val requests = ArrayList<List<Int>>()
        var silent = false
        private var answer: ByteArray? = null
        override fun send(request: ByteArray, functional: Boolean) {
            val a = request.drop(2).chunked(3).map { (x, y, z) -> ((x.toInt() and 255) shl 16) or ((y.toInt() and 255) shl 8) or (z.toInt() and 255) }
            requests += a
            answer = if (silent || ignoresLong && a.size > most) null else if (pendingOnly) byteArrayOf(0x7F, 0xA8.toByte(), 0x78) else if (bad in a) byteArrayOf(0x7F, 0xA8.toByte(), nrc.toByte()) else if (a.size > most) byteArrayOf(0x7F, 0xA8.toByte(), 0x13) else byteArrayOf(0xE8.toByte()) + a.map { memory(it).toByte() }
        }
        override fun receive(timeoutMs: Int) = answer.also { answer = null }
    }

    private fun item(start: Int, n: Int) = SsmParameterAddress.contiguous("p$start", start, n) { 0.0 }

    @Test fun `two halves of a value never come from different moments`() {
        var reads = 0
        // 0x0FFF turns into 0x1000 after the first byte was read.
        val unit = FakeUnit({ a -> val v = if (++reads == 1) 0x0FFF else 0x1000; if (a == 0) v shr 8 else v and 255 })
        val r = SsmCanClient(unit, addressesPerRequest = 1).read(listOf(item(0, 2))).values.single()
        assertContentEquals(bytes(0x10, 0x00), assertIs<SsmCanResult.Ok<ByteArray>>(r).value)
        assertEquals(7, unit.requests.size)
        var n = 0
        assertIs<SsmCanResult.Bad>(SsmCanClient(FakeUnit({ n++ }), addressesPerRequest = 1).read(listOf(item(0, 2))).values.single())
        // A float: the two bytes with sign and exponent frame the rest, whichever end they are at.
        val little = SsmParameterAddress("f", listOf(0, 1, 2, 3), 4, { 0.0 }, io.github.zawa356.romlogger.core.vehicle.ssm.SsmModule.ENGINE, lowByte = 0)
        val float = FakeUnit({ it })
        assertContentEquals(bytes(0, 1, 2, 3), assertIs<SsmCanResult.Ok<ByteArray>>(SsmCanClient(float, addressesPerRequest = 1).read(listOf(little)).values.single()).value)
        assertEquals(listOf(3, 2, 1, 0, 3, 2, 1), float.requests.map { it.single() })
    }

    @Test fun `a value that crossed a carry and came back is read again`() {
        val seen = ArrayDeque(listOf(0x0CFF, 0x0D00, 0x0CFF, 0x0CFF, 0x0CFF))
        val unit = FakeUnit({ a -> val v = seen.removeFirstOrNull() ?: 0x0CFF; if (a == 0) v shr 8 else v and 255 })
        assertContentEquals(bytes(0x0C, 0xFF), assertIs<SsmCanResult.Ok<ByteArray>>(SsmCanClient(unit, addressesPerRequest = 1).read(listOf(item(0, 2))).values.single()).value)
        assertEquals(8, unit.requests.size)
    }

    @Test fun `one refused address does not make all requests shorter, a busy unit is not asked in pieces`() {
        val unit = FakeUnit({ it and 255 }, bad = 7)
        val client = SsmCanClient(unit)
        val r = client.read((0 until 40).map { item(it, 1) })
        assertEquals(listOf("p7"), r.filterValues { it is SsmCanResult.Refused }.keys.map { it.parameterId })
        assertEquals(39, r.values.count { it is SsmCanResult.Ok })
        assertEquals(40, client.addressesPerRequest)
        val busy = FakeUnit({ 0 }, bad = 7, nrc = 0x21)
        SsmCanClient(busy).read((0 until 40).map { item(it, 1) })
        assertEquals(1, busy.requests.size)
    }

    @Test fun `requests become shorter when the unit ignores long ones`() {
        val unit = FakeUnit({ it and 255 }, most = 12, ignoresLong = true)
        val client = SsmCanClient(unit, lateAnswerMs = 1)
        val items = (0 until 40).map { item(it, 1) }
        repeat(3) { client.read(items) }
        assertEquals(10, client.addressesPerRequest)
        assertTrue(client.read(items).values.all { it is SsmCanResult.Ok })
        // From then on silence means that the unit is off.
        unit.silent = true
        client.read(items)
        assertEquals(10, client.addressesPerRequest)
    }

    @Test fun `after an announced delay the next question waits longer`() {
        val unit = FakeUnit({ 1 })
        val client = SsmCanClient(unit, lateAnswerMs = 1, lateAnswerAfterPendingMs = 200)
        unit.pendingOnly = true
        assertIs<SsmCanResult.Silent>(client.read(listOf(item(0, 1))).values.single())
        unit.pendingOnly = false
        val from = System.nanoTime()
        assertIs<SsmCanResult.Ok<ByteArray>>(client.read(listOf(item(1, 1))).values.single())
        assertTrue(System.nanoTime() - from >= 150_000_000)
    }

    @Test fun `long requests are shortened when the unit refuses them, and silence is no value`() {
        val unit = FakeUnit({ it and 255 }, most = 10)
        val items = (0 until 30).map { item(it * 2, 2) }
        val client = SsmCanClient(unit, lateAnswerMs = 30)
        val r = client.read(items)
        for (p in items) assertContentEquals(ByteArray(2) { (p.addresses[it]).toByte() }, assertIs<SsmCanResult.Ok<ByteArray>>(r.getValue(p)).value)
        assertEquals(10, client.addressesPerRequest)
        unit.silent = true
        assertIs<SsmCanResult.Silent>(client.read(items.take(1)).values.single())
        val from = System.nanoTime()
        client.read(items.take(1))
        assertTrue(System.nanoTime() - from >= 20_000_000, "asked again while a late answer was possible")
    }

    @Test fun `SSM over CAN through an OpenPort sends nothing but its two reads`() {
        val bus = VirtualCanBus()
        val usb = FakeOpenPortCanUsb(FakeOpenPortCanAdapter(bus, options = FakeOpenPortCanAdapter.Options(identification = "main code version : 1.17.4877"))).also { it.pin16 = { 12_600 } }
        VirtualObd2Ecu(bus).use { ecu ->
            // This ECU knows OBD only: the session must not open, and must not fall back to OBD.
            val e = assertFailsWith<IOException> { ObdProduct.openPortCan(ssm, auth, SystemClock) { usb.open() }.open() }
            assertIs<NoAnswerOverCanException>(e)
            assertTrue(ecu.requests.all { it.contentEquals(bytes(0xAA)) }, ecu.requests.joinToString { it.toList().toString() })
        }
        assertEquals(listOf("atc6", "ata"), usb.lines.takeLast(2).map { it.substringBefore(' ') })
    }

    // ---- J1850 --------------------------------------------------------------------------------

    @Test fun `J1850 checksum and frames`() {
        assertEquals(0x4B, J1850Framing.crc("123456789".toByteArray(), 9).toInt() and 255)
        for (p in listOf(Elm327Protocol.J1850_PWM, Elm327Protocol.J1850_VPW)) {
            val good = J1850Framing.answerFrame(p.framing, 0x10, bytes(0x41, 0x0D, 60))
            assertEquals(0x10, J1850Framing.answer(p.framing, good)!!.first)
            for (i in good.indices) assertNull(J1850Framing.answer(p.framing, good.copyOf().also { it[i] = (it[i] + 1).toByte() }))
        }
    }

    @Test fun `J1850 cars are read like K-Line ones, one value per request`() {
        for (p in listOf(Elm327Protocol.J1850_PWM, Elm327Protocol.J1850_VPW)) {
            // Keep-alive is a K-Line matter: an adapter without that command is fine here.
            val elm = VirtualElm327(p, Elm327Quirks(unknownCommands = listOf("ATSW")), listOf(VirtualElmEcu(0x10, Obd2VehicleProfile(data, Obd2VehicleProfile.SYNTHETIC_VIN))))
            open(ObdProduct.catalog(null), elm).use { s ->
                assertTrue(s.info.endsWith(p.name))
                assertEquals(listOf(1726.0, 60.0, 83.0), s.read(listOf("ecu.engine_speed", "ecu.vehicle_speed", "ecu.coolant_temp")).map { it.value })
            }
            assertTrue(elm.busRequests.all { it.size == 2 && it[0].toInt() == 1 })
            assertTrue(elm.executedLines.none { it.startsWith("ATSH") || it.startsWith("ATCRA") })
        }
    }

    // ---- OBD on UDS ---------------------------------------------------------------------------

    @Test fun `a car without mode 01 is read through UDS identifiers`() {
        for (p in listOf(Elm327Protocol.CAN_11BIT_500K, Elm327Protocol.CAN_29BIT_500K)) {
            val elm = VirtualElm327(p, ecus = listOf(VirtualElmEcu(VirtualElm327.defaultAddress(p), Obd2VehicleProfile(data, Obd2VehicleProfile.SYNTHETIC_VIN), obdOnUds = true)))
            open(ObdProduct.catalog(null), elm).use { s ->
                assertTrue(s.info.endsWith("(UDS)"))
                assertEquals(listOf(1726.0, 60.0, null), s.read(listOf("ecu.engine_speed", "ecu.vehicle_speed", "ecu.maf")).map { it.value })
                assertEquals(128 * 100 / 255.0, s.one("ecu.obd_hybrid_battery").value!!, 1e-9)
            }
            assertTrue(elm.busRequests.all { it.contentEquals(bytes(1, 0)) || ObdOnUds.refusal(it) == null })
        }
        // A car that is off gives the same failure as before.
        val off = assertFailsWith<IOException> { open(ObdProduct.catalog(null), VirtualElm327(ecus = listOf(VirtualElmEcu(0x7E8).apply { silent = true }))) }
        assertTrue("NO_DATA" in off.message!! || "UNABLE_TO_CONNECT" in off.message!!, off.message)
    }

    @Test fun `UDS identifiers outside the OBD page are refused`() {
        for (p in listOf(bytes(0x22, 0xF1, 0x90), bytes(0x22, 0xF8, 2), bytes(0x22, 0xF4), bytes(0x22, 0xF4, 1, 0xF4, 2), bytes(0x2E, 0xF4, 1), bytes(1, 0))) {
            assertNotNull(ObdOnUds.refusal(p))
            assertNotNull(ObdOnUdsPolicy().check(PassThruMsg(J2534Protocol.ISO15765, 0, 0, 0, J2534CanData.build(0x7E0, p))))
        }
        assertNotNull(ObdOnUdsPolicy().check(PassThruMsg(J2534Protocol.ISO15765, 0, 0, 0, J2534CanData.build(0x7E8, bytes(0x22, 0xF4, 1)))))
        val policy = Elm327RequestPolicy.OBD
        assertNotNull(policy.check(bytes(0x22, 0xF4, 1), Elm327Destination(Elm327Protocol.ISO9141_2, true, null)))
        assertNotNull(policy.check(bytes(0x22, 0xF4, 1), Elm327Destination(Elm327Protocol.CAN_11BIT_500K, false, 0x7A0)))
        assertNotNull(policy.check(bytes(0x22, 0xF1, 0x90), Elm327Destination(Elm327Protocol.CAN_11BIT_500K, false, 0x7E0)))
    }

    // ---- BMW ----------------------------------------------------------------------------------

    @Test fun `BMW units are asked by address byte, and OBD works in between`() {
        val catalog = ObdProduct.catalog("bmw_i3") as DefinedObdCatalog
        val elm = SyntheticObdCar.link(catalog.maker)
        val ids = catalog.items.filter { it.parameterId.startsWith("ecu.mfr_") }.map { it.parameterId }
        open(catalog, elm).use { s ->
            repeat(2) {
                assertNotNull(s.one("ecu.vehicle_speed").value)
                val r = s.read(ids)
                assertTrue(r.count { it.value != null } > ids.size / 2, r.toString())
                assertTrue(r.none { it.missingReason == SsmMissingReasons.NO_RESPONSE }, r.toString())
            }
        }
        assertTrue("ATCEA07" in elm.executedLines && "ATCEA" in elm.executedLines && "ATFCSD07300000" in elm.executedLines)
        // Flow control went to the shared request id for the long records.
        assertTrue(elm.flowControlIds.all { it == 0x6F1 || it == 0x7E0 })
        assertTrue(elm.busRequests.all { it[0].toInt() in setOf(0x01, 0x22) })
    }

    @Test fun `an adapter without extended addressing reads no BMW unit and still reads OBD`() {
        val catalog = ObdProduct.catalog("bmw_i3") as DefinedObdCatalog
        val elm = SyntheticObdCar.link(catalog.maker, Elm327Quirks(unknownCommands = listOf("ATCEA")))
        val id = catalog.items.first { it.parameterId.startsWith("ecu.mfr_") }.parameterId
        open(catalog, elm).use { s ->
            repeat(2) {
                assertNull(s.one(id).value)
                assertNotNull(s.one("ecu.vehicle_speed").value)
            }
        }
        assertTrue(elm.busRequests.none { it[0].toInt() == 0x22 })
    }

    @Test fun `extended addressing exists for single BMW units only`() {
        assertNotNull(Elm327Address.manufacturer(0x6F1, 0x607, 0x07))
        for ((rq, rs, t) in listOf(Triple(0x6F1, 0x608, 0x07), Triple(0x6F0, 0x607, 0x07), Triple(0x7E0, 0x7E8, 0x07), Triple(0x6F1, 0x6DF, 0xDF), Triple(0x6F1, 0x6F1, 0xF1), Triple(0x6F1, 0x600, 0))) {
            assertNull(Elm327Address.manufacturer(rq, rs, t))
        }
        assertNull(Elm327Address.manufacturer(0x6F1, 0x607))
        assertEquals("request longer than 6 bytes", Elm327Allowlist.checkRequest(ByteArray(7) { 0x22 }, Elm327Destination(Elm327Protocol.CAN_11BIT_500K, false, 0x6F1, 7)) { _, _ -> null })
    }

    // ---- J1939 --------------------------------------------------------------------------------

    @Test fun `J1939 is listened to and nothing is sent`() {
        val elm = SyntheticObdCar.truck()
        elm.broadcasts -= 0xFEF2
        val catalog = ObdProduct.catalog(ObdProduct.J1939)
        open(catalog, elm).use { s ->
            val r = s.read(catalog.items.map { it.parameterId }).associate { it.parameterId to it.value }
            assertEquals(1200.0, r["ecu.engine_speed"])
            assertEquals(80.0, r["ecu.vehicle_speed"])
            assertEquals(85.0, r["ecu.coolant_temp"])
            assertEquals(28.0, r["ecu.battery_voltage"])
            assertNull(r["ecu.j1939_fuel_rate"])
            assertEquals(1200.0, s.one("ecu.engine_speed").value)
        }
        assertTrue(elm.busRequests.isEmpty())
        assertTrue(elm.executedLines.indexOf("ATCSM1") in 0 until elm.executedLines.indexOf("ATTPA"))
        // No request can be made of it, and other sessions cannot listen.
        assertNotNull(Elm327Allowlist.checkRequest(bytes(1, 0), Elm327Destination(Elm327Protocol.J1939, true, null)) { _, _ -> null })
        for (l in listOf("ATMPFEF11", "ATTPA", "ATJHF0", "ATCSM1")) { assertNotNull(Elm327Allowlist.checkAt(l)); assertNull(Elm327Allowlist.checkAt(l, listening = true)) }
        for (l in listOf("ATMA", "ATMPFECA1", "ATMPFEF1", "ATCSM0")) assertNotNull(Elm327Allowlist.checkAt(l, listening = true))
    }

    @Test fun `parameter groups nobody sends do not hide the others`() {
        val elm = SyntheticObdCar.truck()
        elm.broadcasts -= listOf(0xFEEF, 0xFEF2)
        open(ObdProduct.catalog(ObdProduct.J1939), elm).use { s ->
            val ids = listOf("ecu.j1939_oil_pressure", "ecu.j1939_fuel_rate", "ecu.j1939_boost")
            assertTrue(s.read(ids).all { it.value == null })
            assertEquals(listOf(null, null, 120.0), s.read(ids).map { it.value })
            assertEquals(listOf(null, null, 120.0), s.read(ids).map { it.value })
        }
    }

    @Test fun `one item comes from one unit`() {
        val elm = SyntheticObdCar.truck()
        var n = 0
        // Three units send the speed: one without a value, one with another value.
        elm.nextSender = { pgn, d -> if (pgn != 0xFEF1) 0 to d else when (n++ % 3) { 0 -> 0x21 to ByteArray(8) { -1 }; 1 -> 0x0B to d; else -> 0x31 to d.copyOf().also { it[2] = 0x10 } } }
        open(ObdProduct.catalog(ObdProduct.J1939), elm).use { s -> repeat(5) { assertEquals(80.0, s.one("ecu.vehicle_speed").value) } }
    }

    @Test fun `an adapter without the proof that listening needs is refused at once`() {
        val elm = SyntheticObdCar.truck(Elm327Quirks(unknownCommands = listOf("ATL")))
        assertFailsWith<VehicleSafetyRefusedException> { open(ObdProduct.catalog(ObdProduct.J1939), elm) }
        assertTrue("ATTPA" !in elm.executedLines)
    }

    @Test fun `an adapter that cannot promise silence is not used for J1939`() {
        val elm = VirtualElm327(quirks = Elm327Quirks(unknownCommands = listOf("ATCSM")), ecus = emptyList())
        assertFailsWith<VehicleSafetyRefusedException> { open(ObdProduct.catalog(ObdProduct.J1939), elm) }
        assertTrue("ATTPA" !in elm.executedLines)
    }

    @Test fun `J1939 state codes are no values`() {
        val rpm = J1939Parameters.ALL.first { it.id == "engine_speed" }
        assertNull(rpm.decode(ByteArray(8) { -1 }))
        assertNull(rpm.decode(bytes(0, 0, 0, 0, 0xFE, 0, 0, 0)))
        assertEquals(0.0, rpm.decode(ByteArray(8)))
    }

    // ---- demo cars ----------------------------------------------------------------------------

    @Test fun `every set has a synthetic car`() {
        for (c in listOf(ssm, ObdProduct.catalog(ObdProduct.J1939))) {
            ObdProduct.synthetic(c).open().use { assertNotNull(it.one("ecu.engine_speed").value) }
        }
        assertEquals(ObdProduct.makerSets().map { it.id }.distinct().size, ObdProduct.makerSets().size)
    }
}
