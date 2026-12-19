package io.github.zawa356.romlogger.core.sync

import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ParamValue
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance
import io.github.zawa356.romlogger.core.model.RecordKind
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.model.StoredRecord
import io.github.zawa356.romlogger.core.model.SyncEligibility
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class WireMapperTest {
    private fun obs(channel: ChannelKind = ChannelKind.ECU, prov: Provenance = Provenance.MEASURED,
                    elig: SyncEligibility = SyncEligibility.SENDABLE, values: List<ParamValue> = listOf(ParamValue("ecu.x", 1.5)),
                    segment: String? = uuid()) =
        StoredRecord(uuid(), uuid(), segment, 7, RecordKind.OBSERVATION, channel, prov, 1791799201234, uuid(), values,
            eligibility = elig)

    @Test fun ecuMeasuredAndSynthetic() {
        val m = WireMapper.toWire(obs()) as WireMapper.Mapping.Mapped
        assertEquals("observation", m.record.kind)
        assertEquals("ecu", m.record.sourceKind)
        assertEquals("2026-10-12T10:00:01.234Z", m.record.capturedAt)
        assertEquals(7L, m.record.sequence)
        val s = WireMapper.toWire(obs(prov = Provenance.SYNTHETIC)) as WireMapper.Mapping.Mapped
        assertEquals("synthetic", s.record.sourceKind)
        val keys = Json.parseToJsonElement(WireJson.batch.encodeToString(WireRecord.serializer(), m.record)).jsonObject.keys
        assertEquals(FakeAgentServer.OBS_KEYS, keys)
    }

    @Test fun gnssImuAndLocalOnlyAreNeverMapped() {
        assertIs<WireMapper.Mapping.NotSendable>(WireMapper.toWire(obs(ChannelKind.GNSS)))
        assertIs<WireMapper.Mapping.NotSendable>(WireMapper.toWire(obs(ChannelKind.IMU)))
        assertIs<WireMapper.Mapping.NotSendable>(WireMapper.toWire(obs(ChannelKind.GNSS, elig = SyncEligibility.LOCAL_ONLY)))
        assertIs<WireMapper.Mapping.NotSendable>(WireMapper.toWire(obs(elig = SyncEligibility.LOCAL_ONLY)))
    }

    @Test fun structurallyInvalidObservations() {
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(obs(values = emptyList())))
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(obs(segment = null)))
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(obs(values = listOf(ParamValue("a", 1.0), ParamValue("a", 2.0)))))
    }

    @Test fun eventMapping() {
        val e = StoredRecord(uuid(), uuid(), null, 3, RecordKind.EVENT, ChannelKind.AGENT, Provenance.SYNTHETIC, 0, null,
            eventType = "logging_start", dataJson = """{"a":1}""", eligibility = SyncEligibility.SENDABLE)
        val m = (WireMapper.toWire(e) as WireMapper.Mapping.Mapped).record
        assertEquals("agent", m.sourceKind)
        assertNull(m.sequence)
        assertEquals(JsonObject(mapOf("a" to JsonPrimitive(1))), m.data)
        val keys = Json.parseToJsonElement(WireJson.batch.encodeToString(WireRecord.serializer(), m)).jsonObject.keys
        assertEquals(FakeAgentServer.EVENT_REQUIRED, keys)
        val noData = (WireMapper.toWire(e.copy(dataJson = null, kind = RecordKind.GAP)) as WireMapper.Mapping.Mapped).record
        assertEquals("gap", noData.kind)
        assertEquals(JsonObject(emptyMap()), noData.data)
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(e.copy(dataJson = "nope")))
        assertIs<WireMapper.Mapping.Invalid>(WireMapper.toWire(e.copy(eventType = null)))
    }

    @Test fun profileOnlyEcuParameters() {
        val rev = ProfileRevision(uuid(), "p", 1, "fp", listOf(StandardParameters.ENGINE_SPEED, StandardParameters.GNSS_LAT,
            StandardParameters.ACC_X), 0)
        val req = WireMapper.toProfileRequest(rev, "d", "v")!!
        assertEquals(listOf("ecu.engine_speed"), req.parameters.map { it.parameterId })
        assertEquals("fp", req.loggerDefinitionFingerprint)
        assertNull(WireMapper.toProfileRequest(rev.copy(parameters = listOf(StandardParameters.GNSS_LAT)), "d", "v"))
    }
}
