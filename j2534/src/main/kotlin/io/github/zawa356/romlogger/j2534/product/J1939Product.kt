package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.definitions.ParameterCatalog
import io.github.zawa356.romlogger.core.definitions.UnverifiedMark
import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.vehicle.SsmMissingReasons
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import io.github.zawa356.romlogger.j2534.elm327.Elm327Config
import io.github.zawa356.romlogger.j2534.elm327.Elm327Reply
import io.github.zawa356.romlogger.j2534.elm327.Elm327RequestPolicy
import io.github.zawa356.romlogger.j2534.elm327.Elm327Session
import io.github.zawa356.romlogger.j2534.elm327.J1939Parameter
import io.github.zawa356.romlogger.j2534.elm327.J1939Parameters
import io.github.zawa356.romlogger.j2534.measure.DefinitionConfidence
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import java.io.IOException
import java.security.MessageDigest

/** What heavy vehicles broadcast; the app only listens. */
internal object J1939Catalog : ObdCatalog {
    override val makerSetId = ObdProduct.J1939

    /** Same meaning and unit as the core's item; the others get ids of their own, which never change. */
    private val STANDARD = mapOf("engine_speed" to StandardParameters.ENGINE_SPEED, "vehicle_speed" to StandardParameters.VEHICLE_SPEED,
        "coolant_temp" to StandardParameters.COOLANT_TEMP, "intake_temp" to StandardParameters.INTAKE_AIR_TEMP, "battery_voltage" to StandardParameters.BATTERY_VOLTAGE)

    val parameters: Map<String, J1939Parameter> = J1939Parameters.ALL.associateBy { STANDARD[it.id]?.parameterId ?: "ecu.j1939_${it.id}" }
    override val items: List<ObdItem> = parameters.map { (id, p) -> ObdItem(id, p.name + UnverifiedMark.UNVERIFIED, p.unit, DefinitionConfidence.PUBLISHED_UNVERIFIED, true) }
    override val vocabulary: ParameterCatalog = vocabularyOf(items)
    override val fingerprint: String = MessageDigest.getInstance("SHA-256")
        .digest(parameters.entries.joinToString("\n", "j1939 1\n") { (id, p) -> "$id|${p.name}|${p.unit}|${p.pgn}|${p.byte}|${p.count}|${p.scale}|${p.offset}" }.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    override val slow: Set<String> = parameters.filterValues { it.unit == "C" || it.id == "battery_voltage" || it.id == "barometric_pressure" }.keys
}

/** Listens to one parameter group after the other through an ELM327. Nothing is ever sent to the vehicle. */
internal class J1939ObdSession private constructor(private val authorization: VehicleOpenAuthorization, private val session: Elm327Session) : ObdSession {
    override val info = "${displayText(session.info!!.identity)} / J1939"

    /** Calls to skip a parameter group nobody sends. */
    private val absent = HashMap<Int, Int>()

    private val endLock = Any()
    private var end: String? = null
    override val endReason: String?
        get() = synchronized(endLock) {
            if (end == null) end = if (authorization.isRevoked) "authorization revoked" else if (session.ready) null else "adapter: ${session.endError?.name ?: "closed"}"
            end
        }
    override val alive: Boolean get() = endReason == null

    override fun close() {
        synchronized(endLock) { if (end == null) end = "closed" }
        session.close()
    }

    override fun read(parameterIds: List<String>): List<ObdValue> {
        val byId = HashMap<String, ObdValue>()
        read(parameterIds) { part -> part.associateByTo(byId) { it.parameterId } }
        return parameterIds.map(byId::getValue)
    }

    override fun read(parameterIds: List<String>, onPart: (List<ObdValue>) -> Unit) {
        val (known, unknown) = parameterIds.distinct().partition { it in J1939Catalog.parameters }
        if (unknown.isNotEmpty()) onPart(unknown.map { ObdValue(it, null, SsmMissingReasons.NOT_DEFINED) })
        var silent = 0
        for ((pgn, ids) in known.groupBy { J1939Catalog.parameters.getValue(it).pgn }) {
            val pause = absent[pgn] ?: 0
            // Every group is repeated at least once a second; two of them missing in a row mean a quiet bus.
            val reply = if (!alive || silent >= 2 || pause > 0) null else session.listen(pgn, LISTEN_MS)
            if (pause > 0) absent[pgn] = pause - 1
            else if (reply is Elm327Reply.Failed) { silent++; absent[pgn] = ABSENT_PAUSE }
            else if (reply != null) silent = 0
            val data = (reply as? Elm327Reply.Messages)?.messages?.single()?.payload
            onPart(ids.map { id ->
                val v = data?.let { J1939Catalog.parameters.getValue(id).decode(it) }
                ObdValue(id, v, if (v != null) null else if (data != null) SsmMissingReasons.NOT_DEFINED else SsmMissingReasons.NO_RESPONSE)
            })
        }
        // The bus was quiet rather than single groups absent: try all of them next time.
        if (silent >= 2) absent.clear()
    }

    companion object {
        private const val LISTEN_MS = 1_500
        private const val ABSENT_PAUSE = 20

        fun open(authorization: VehicleOpenAuthorization, config: Elm327Config, openLink: () -> ByteStreamLink): J1939ObdSession {
            authorization.require()
            val link = RevocableLink(openAdapter(openLink), authorization)
            try {
                val session = Elm327Session(link, config.derived(listen = true), Elm327RequestPolicy { _, _ -> "listening only" })
                session.start()
                val s = J1939ObdSession(authorization, session)
                if (J1939Parameters.PGNS.none { session.ready && session.listen(it, LISTEN_MS) is Elm327Reply.Messages }) throw IOException("ECU does not answer: no J1939 message heard")
                return s
            } catch (e: Exception) {
                link.close()
                throw elm327OpenFailure(e, authorization)
            }
        }
    }
}
