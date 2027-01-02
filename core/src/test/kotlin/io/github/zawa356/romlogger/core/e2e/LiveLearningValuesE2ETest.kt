package io.github.zawa356.romlogger.core.e2e

import io.github.zawa356.romlogger.core.definitions.LoggerDefinitionParser
import io.github.zawa356.romlogger.core.sync.ConnectionScope
import io.github.zawa356.romlogger.core.sync.ConnectionScopes
import io.github.zawa356.romlogger.core.sync.OkHttpAgentApi
import io.github.zawa356.romlogger.core.util.SystemClock
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.addon.LearningHistory
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRanges
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRangesHost
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRangesState
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRangesStore
import io.github.zawa356.romlogger.core.vehicle.addon.LearningRangesSync
import io.github.zawa356.romlogger.core.vehicle.addon.LearningReader
import io.github.zawa356.romlogger.core.vehicle.addon.LearningReading
import io.github.zawa356.romlogger.core.vehicle.addon.LearningSent
import io.github.zawa356.romlogger.core.vehicle.addon.LearningTrigger
import io.github.zawa356.romlogger.core.vehicle.addon.LearningUpload
import io.github.zawa356.romlogger.core.vehicle.addon.LearningValues
import io.github.zawa356.romlogger.core.vehicle.addon.VehicleAddons
import io.github.zawa356.romlogger.core.vehicle.product.InMemoryDefinitionFiles
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticProductDefinition
import io.github.zawa356.romlogger.core.vehicle.product.SyntheticSsmEcu
import org.junit.Assume.assumeTrue
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Learned values against a disposable REAL Server (live-server-up.sh): the ranges registered with the
 * Server's own code, taken, used on the SYNTHETIC ECU and the reading sent. Skipped without a live Server
 * or when that Server has no learned values.
 */
class LiveLearningValuesE2ETest {
    private val url = System.getenv("ROMLOGGER_LIVE_SERVER_URL")?.trimEnd('/')
    private val adminCmd = System.getenv("ROMLOGGER_LIVE_ADMIN_CMD")
    private val pyCmd = System.getenv("ROMLOGGER_LIVE_PY_CMD")
    private val sqlCmd = System.getenv("ROMLOGGER_LIVE_SQL_CMD")

    private inner class Phone(d: LiveAdmin.Device) {
        val scope = ConnectionScope(url!!, d.token, d.deviceId, d.vehicleId, ConnectionScopes.originOf(url))
        private val files = InMemoryDefinitionFiles()
        val store = LearningRangesStore(files)
        val history = LearningHistory(files)
        private var state = LearningRangesState.UNCHECKED

        /** A new one each time: asks at once. */
        fun check(): LearningRangesState {
            LearningRangesSync({ scope }, OkHttpAgentApi.factory(), object : LearningRangesHost {
                override fun wanted() = true
                override fun current() = store.load()
                override fun replace(scope: ConnectionScope, ranges: LearningRanges?) = store.save(ranges)
                override fun onState(state: LearningRangesState) { this@Phone.state = state }
            }, SystemClock).runOnce()
            return state
        }

        fun upload() = LearningUpload(history, { scope }, OkHttpAgentApi.factory(), SystemClock).runOnce()

        fun add(v: LearningValues, trigger: LearningTrigger = LearningTrigger.MANUAL, id: String = UUID.randomUUID().toString(), addon: String = VehicleAddons.LEGACY_4.id) = id.also {
            history.add(LearningReading(it, SystemClock.nowMs(), addon, true, trigger, if (trigger == LearningTrigger.RUN_START) UUID.randomUUID().toString() else null, "e", v, scope.registrationKey))
        }
        fun sent(id: String) = history.all().single { it.id == id }.sent
    }

    private fun read(ranges: LearningRanges): LearningValues {
        val definition = LoggerDefinitionParser().parse(SyntheticProductDefinition.bytes().inputStream())
        val reader = SsmReader(SyntheticSsmEcu(SystemClock), SystemClock).also { it.init() }
        return LearningReader.of(definition, VehicleAddons.LEGACY_4.learning!!)!!.read(reader, ranges)!!
    }

    @Test fun registeredTakenReadSentAndRemoved() {
        assumeTrue("no live Server", url != null && adminCmd != null && pyCmd != null && sqlCmd != null)
        val admin = LiveAdmin(adminCmd!!, url!!)
        val device = admin.newDevice("Synthetic learned values vehicle")
        val phone = Phone(device)
        val first = phone.check()
        assumeTrue("Server without learned values", first != LearningRangesState.UNSUPPORTED_BY_SERVER)
        assertEquals(LearningRangesState.NOT_REGISTERED, first)

        fun server(call: String) = LiveAdmin(pyCmd!!, url).run("-c", "from uuid import UUID; from product_v1 import learning_values as l; v=UUID('${device.vehicleId}'); $call")
        fun register(rom: String) = server("l.register(v, dict(addon_id='subaru_legacy_bl_bp', rom_id='$rom', af_airflow=[5.6,10,40], load=[1,1.5,2,2.5], rpm=[1200,1800,2400,3000,3600,4200,4800]))")
        register(SyntheticProductDefinition.ROM_ID_HEX.lowercase())
        assertEquals(LearningRangesState.AVAILABLE, phone.check())
        val ranges = assertNotNull(phone.store.load())
        assertEquals(SyntheticProductDefinition.LEARNING_RANGES.copy(revision = ranges.revision), ranges)
        assertFalse(ranges.addressConfirmed)

        val values = read(ranges)
        assertTrue(values.knock != null && values.airFuel != null)
        val manual = phone.add(values)
        val atStart = phone.add(values, LearningTrigger.RUN_START)
        assertFalse(phone.upload())
        assertEquals(listOf(LearningSent.SENT, LearningSent.SENT), listOf(phone.sent(manual), phone.sent(atStart)))
        val sql = LiveSql(sqlCmd!!)
        fun rows(what: String, id: String) = sql.query("SELECT $what FROM v1_learning_readings WHERE reading_id='$id'").trim()
        assertEquals("synthetic|${values.knock!!.values.size}|${values.rangesRevision}",
            rows("source_kind,jsonb_array_length(payload->'flkc'->'values'),payload->>'ranges_revision'", manual))
        assertFalse(SyntheticProductDefinition.ROM_ID_HEX in rows("payload", manual).uppercase())

        // The answer got lost: the same again is a duplicate, other content under the same ID is refused.
        val again = Phone(device)
        again.history.add(phone.history.all().first { it.id == manual })
        again.history.mark(manual, LearningSent.SENT)
        again.history.add(phone.history.all().first { it.id == atStart }.copy(sent = null))
        again.upload(); assertEquals(LearningSent.SENT, again.sent(atStart))
        val changed = Phone(device).also { it.add(values.copy(info = emptyList()), id = manual); it.upload() }
        assertEquals(LearningSent.REFUSED, changed.sent(manual))

        // A Server that does not know the model yet: the reading waits.
        val newer = phone.add(values, addon = "newer_model")
        assertFalse(phone.upload())
        assertNull(phone.sent(newer))
        phone.history.mark(newer, LearningSent.REFUSED)

        server("l.set_address_confirmed(v, '${ranges.revision}', True)")
        phone.check()
        assertTrue(phone.store.load()!!.addressConfirmed)

        // Ranges of another ECU: no table, and the values without the borders are accepted.
        register("FFFFFFFFFF")
        phone.check()
        val other = read(phone.store.load()!!)
        assertTrue(other.knock == null && other.airFuel!!.airflow == null && other.rangesRevision == null)
        val without = phone.add(other)
        phone.upload()
        assertEquals(LearningSent.SENT, phone.sent(without))

        server("l.remove(v, '${phone.store.load()!!.revision}')")
        val late = phone.add(values)
        assertEquals(LearningRangesState.NOT_REGISTERED, phone.check())
        assertNull(phone.store.load())
        phone.upload()
        assertEquals(LearningSent.SENT, phone.sent(late), "sent after the removal too")

        // Another vehicle sees nothing of it.
        register(SyntheticProductDefinition.ROM_ID_HEX)
        assertEquals(LearningRangesState.NOT_REGISTERED, Phone(admin.newDevice("Another synthetic vehicle")).check())
    }
}
