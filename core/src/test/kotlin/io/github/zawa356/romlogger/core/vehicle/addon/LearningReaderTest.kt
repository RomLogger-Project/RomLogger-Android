package io.github.zawa356.romlogger.core.vehicle.addon

import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.sync.MutableClock
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.product.InMemoryDefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticSsmEcu
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmFrame
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import java.util.ArrayDeque
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Invented definition, ECU and values; the examples are those of the contract. */
class LearningReaderTest {
    private val rom = "0123456789"
    private val json = Json { ignoreUnknownKeys = true }
    private fun example(name: String) = javaClass.getResource("/learning_values_v1/$name")!!.readText()
    private val ranges = json.decodeFromString<LearningRanges>(example("ranges.json"))

    /** Answers 0xBF and 0xA8 from [memory]; 0 elsewhere. */
    private inner class Ecu(val memory: MutableMap<Int, Int> = HashMap()) : VehicleTransport {
        val requests = ArrayList<List<Int>>()
        var silentFrom = Int.MAX_VALUE
        private val rx = ArrayDeque<Byte>()
        fun put(address: Int, v: Float) = repeat(4) { memory[address + it] = v.toRawBits() ushr 8 * (3 - it) and 0xFF }
        override fun write(bytes: ByteArray, timeoutMs: Int): Int {
            val f = (SsmFrame.parse(bytes) as SsmOutcome.Ok).value
            val d = f.data()
            val answer = if (f.command == SsmProtocol.CMD_INIT) byteArrayOf(-1, 0, 0, 0) + rom.chunked(2).map { it.toInt(16).toByte() } + ByteArray(8)
            else {
                val a = (2 until d.size step 3).map { i -> (0..2).fold(0) { n, k -> n shl 8 or (d[i + k].toInt() and 0xFF) } }
                requests += a
                if (requests.size >= silentFrom) return bytes.size
                byteArrayOf(SsmProtocol.RESP_READ_ADDRESSES.toByte()) + a.map { (memory[it] ?: 0).toByte() }
            }
            SsmFrame.response(answer).toBytes().forEach { rx.add(it) }
            return bytes.size
        }
        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            if (rx.isEmpty()) { clock.advance(timeoutMs.toLong()); return 0 }
            var n = 0
            while (n < buffer.size && rx.isNotEmpty()) buffer[n++] = rx.poll()
            return n
        }
        override fun close() {}
    }

    private val clock = MutableClock()

    private fun param(id: String, address: Int, units: String = "%", expr: String = "x*100") =
        """<ecuparam id="$id" name="$id*"><ecu id="$rom"><address length="4">0x${"%06X".format(address)}</address></ecu><conversions><conversion units="$units" expr="$expr" storagetype="float"/></conversions></ecuparam>"""
    private val airFuel = (0..3).map { param("E${44 + it}", 0xFF7000 + 8 * it) }.joinToString("")
    private val knockValue = param("E41", 0xFF7200, "degrees", "x")
    private fun anchor(at: Int) = param("E31", at, "multiplier", "x")

    private fun reader(ecuParams: String) = LearningReader.of(LoggerDefinitionParser().parse("""<?xml version="1.0"?><logger version="t"><protocols><protocol id="SSM"><parameters>
        <parameter id="P2" name="Coolant Temperature"><address>0x000008</address><conversions><conversion units="C" expr="x-40"/></conversions></parameter>
        </parameters><ecuparams>$ecuParams</ecuparams></protocol></protocols></logger>""".toByteArray().inputStream()), VehicleAddons.LEGACY_4.learning!!)

    private fun Ecu.read(params: String, r: LearningRanges = ranges, active: () -> Boolean = { true }): LearningValues? {
        val ssm = SsmReader(this, clock)
        assertTrue(ssm.init() is SsmOutcome.Ok)
        return reader(params)!!.read(ssm, r, active)
    }

    @Test fun theTableIsWhereTheContractSaysAndCellsAreNeverSplit() {
        val ecu = Ecu().apply { memory[8] = 128; put(0xFF7000, 0.054f); put(0xFF8068, -1.40625f) }
        val v = ecu.read(airFuel + knockValue + param("E173", 0xFF8000, "degrees", "x") + anchor(0xFF9000))!!
        val t = v.knock!!
        assertEquals(AddressSource.DEFINITION, t.addressSource)
        assertEquals(8 to 5, t.values.size to t.values[0].size)
        assertEquals(-1.40625, t.values[2][3]) // row 2, column 3 = 0xFF8068
        assertEquals(1, t.values.flatten().count { it != 0.0 })
        assertEquals(88.0, v.info.single { it.id == "P2" }.value)
        assertEquals(5.4, v.airFuel!!.banks.single().values[0]!!, 1e-5)
        assertEquals(ranges.airflow, v.airFuel!!.airflow)
        assertTrue(ecu.requests.all { it.size <= 40 })
        val cells = ecu.requests.filter { r -> r.all { it in 0xFF8000..0xFF8FFF } }
        assertEquals(List(4) { 40 }, cells.map { it.size })
        assertTrue(cells.flatMap { it.chunked(4) }.all { c -> c == List(4) { c[0] + it } })
    }

    @Test fun withoutAStartItemTheAddressIsEstimated() {
        val ecu = Ecu().apply { put(0xFF8014 + 8, -2f) }
        val t = ecu.read(knockValue + anchor(0xFF8000))!!.knock!!
        assertEquals(AddressSource.ESTIMATED, t.addressSource)
        assertEquals(-2.0, t.values[0][1])
    }

    @Test fun whatMustHoldBeforeReadingStopsTheTableWithoutARequest() {
        fun check(reason: LearningMissing, params: String, r: LearningRanges = ranges) {
            val ecu = Ecu().apply { put(0xFF7008, -0.02f) }
            val v = ecu.read(airFuel + params, r)!!
            assertEquals(reason, v.knockMissing)
            assertNull(v.knock)
            assertNotNull(v.airFuel, "the other part stays")
            assertEquals(1, ecu.requests.size, "only the items, nothing of the table")
        }
        val end = param("E173", 0xFFFF00, "degrees", "x") // the table would leave the address space
        check(LearningMissing.ROM_MISMATCH, knockValue + anchor(0xFF8000), ranges.copy(romId = "FFFFFFFFFF"))
        check(LearningMissing.NOT_IN_DEFINITION, knockValue)
        check(LearningMissing.NOT_IN_DEFINITION, anchor(0xFF8000))
        check(LearningMissing.NOT_IN_DEFINITION, param("E173", 0xFEFFFC, "degrees", "x"))
        check(LearningMissing.NOT_IN_DEFINITION, param("E173", 0x010000, "degrees", "x"))
        check(LearningMissing.NOT_IN_DEFINITION, end)
        assertNull(Ecu().apply { put(0xFF7000, 0.01f) }.read(airFuel, ranges.copy(romId = "FFFFFFFFFF"))!!.let { it.rangesRevision ?: it.airFuel!!.airflow })
    }

    @Test fun oneImpossibleCellDiscardsTheTableAndOnlyItselfInTheAirFuelValues() {
        for (bad in listOf(41f, -40.5f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val ecu = Ecu().apply { put(0xFF8000 + 39 * 8, bad); put(0xFF7000, 1.01f); put(0xFF7008, 0.5f) }
            val v = ecu.read(airFuel + param("E173", 0xFF8000, "degrees", "x"))!!
            assertEquals(LearningMissing.IMPLAUSIBLE, v.knockMissing)
            assertEquals(listOf(null, 50.0, 0.0, 0.0), v.airFuel!!.banks.single().values)
        }
        val v = Ecu().apply { repeat(4) { put(0xFF7000 + 8 * it, -3f) } }.read(airFuel + param("E173", 0xFF8000, "degrees", "x"))!!
        assertNull(v.airFuel)
        assertEquals(LearningMissing.IMPLAUSIBLE, v.airFuelMissing)
        assertNotNull(v.knock)
    }

    @Test fun silenceInOnePartKeepsTheOther() {
        val v = Ecu().apply { silentFrom = 3 }.read(airFuel + param("E173", 0xFF8000, "degrees", "x"))!!
        assertEquals(LearningMissing.NO_ANSWER, v.knockMissing)
        assertNotNull(v.airFuel)
        val none = Ecu().apply { silentFrom = 1 }.read(airFuel + param("E173", 0xFF8000, "degrees", "x"))!!
        assertTrue(none.empty && none.airFuelMissing == LearningMissing.NO_ANSWER)
    }

    @Test fun aStoppedRunEndsTheReadingBetweenTwoRequests() {
        val ecu = Ecu()
        assertNull(ecu.read(airFuel + param("E173", 0xFF8000, "degrees", "x"), active = { ecu.requests.size < 3 }))
        assertEquals(3, ecu.requests.size)
    }

    @Test fun aDefinitionWithoutLearnedValuesHasNoReader() = assertNull(reader(param("E99", 0xFF7000)))

    @Test fun theSyntheticEcuHasLearnedValues() {
        val ssm = SsmReader(SyntheticSsmEcu(clock), clock)
        ssm.init()
        val v = LearningReader.of(LoggerDefinitionParser().parse(SyntheticProductDefinition.bytes().inputStream()), VehicleAddons.LEGACY_4.learning!!)!!.read(ssm, SyntheticProductDefinition.LEARNING_RANGES)!!
        assertEquals(-2.8125, v.knock!!.lowest)
        assertEquals(0.9375, v.info.single().value)
        assertEquals(-1.9, v.airFuel!!.banks.single().values[1]!!, 1e-5)
    }

    private fun exampleReading(): LearningReading {
        val o = json.parseToJsonElement(example("reading.json")).jsonObject
        return LearningReading("r1", 1, VehicleAddons.LEGACY_4.id, true, LearningTrigger.MANUAL, null, "e", LearningValues("a".repeat(64), json.decodeFromJsonElement(o["info"]!!),
            json.decodeFromJsonElement(o["af_learning"]!!), null, json.decodeFromJsonElement(o["flkc"]!!), null))
    }

    @Test fun theCsvIsTheOneOfTheContractWithoutTheIdentityOfTheEcu() =
        // The contract adds the columns RomRaider has only with some definitions, empty when not read.
        assertEquals(example("romraider_ltv.csv").replace(rom, "").split("\r\n").mapIndexed { i, l ->
            when (i) { 1 -> l + "A/F #3,A/F #4,TPS VDC,Lrn Timing,"; 2 -> l + ",,,,"; else -> l }
        }.joinToString("\r\n"), LearningCsv.of(exampleReading()))

    @Test fun theHistoryKeepsTheNewestAndComparesOnlyWhatBelongsTogether() {
        val files = InMemoryDefinitionFiles()
        val h = LearningHistory(files)
        val a = exampleReading()
        val t = a.values.knock!!
        val b = a.copy(id = "r2", values = a.values.copy(knock = t.copy(values = t.values.mapIndexed { i, r -> if (i == 0) listOf(-1.0) + r.drop(1) else r })))
        assertTrue(h.add(a) && h.add(a.copy(id = "other", ecu = "x")) && h.add(a.copy(id = "none", values = a.values.copy(knock = null))) && h.add(b))
        assertEquals(setOf(0 to 0), b.changedSince(h.before(b)))
        assertEquals("r1", h.before(b)!!.id)
        assertNull(h.before(a))
        assertEquals(listOf("r1", "other", "none", "r2"), LearningHistory(files).all().map { it.id })
        repeat(LearningHistory.MAX_READINGS) { h.add(a.copy(id = "n$it")) }
        assertEquals("n0", LearningHistory(files).all().first().id)
        assertFalse(rom in files.read(LearningHistory.FILE)!!.decodeToString())
        files.writeAtomically(LearningHistory.FILE, "{".toByteArray())
        assertTrue(LearningHistory(files).all().isEmpty() && files.read(LearningHistory.DAMAGED_FILE) != null)
    }

    @Test fun anEstimatedAddressIsUnconfirmedUntilTheOwnerConfirmsTheSameRegistration() {
        val r = exampleReading()
        val own = ranges.copy(revision = "a".repeat(64))
        assertTrue(r.addressUnconfirmed(null) && r.addressUnconfirmed(own) && r.addressUnconfirmed(own.copy(revision = "b".repeat(64), addressConfirmed = true)))
        assertFalse(r.addressUnconfirmed(own.copy(addressConfirmed = true)))
        assertFalse(r.copy(values = r.values.copy(knock = r.values.knock!!.copy(addressSource = AddressSource.DEFINITION))).addressUnconfirmed(null))
    }

    @Test fun rangesAreChecked() {
        assertTrue(ranges.valid)
        assertFalse("0123456789" in ranges.toString())
        for (bad in listOf(ranges.copy(romId = "123"), ranges.copy(airflow = listOf(1.0, 2.0)), ranges.copy(load = emptyList()), ranges.copy(load = listOf(1.0, 1.0)),
            ranges.copy(rpm = List(8) { 1000.0 + it }), ranges.copy(rpm = listOf(30_000.0)), ranges.copy(load = listOf(Double.NaN)), ranges.copy(revision = "x"))) assertFalse(bad.valid, "$bad")
    }
}
