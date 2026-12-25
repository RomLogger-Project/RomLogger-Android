package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.maker.ManufacturerDefinition
import io.github.zawa356.romlogger.j2534.maker.ManufacturerEcu
import io.github.zawa356.romlogger.j2534.maker.ManufacturerMeasurementSource
import io.github.zawa356.romlogger.j2534.maker.ManufacturerReadOnlyPolicy
import io.github.zawa356.romlogger.j2534.measure.MeasurementSample
import io.github.zawa356.romlogger.j2534.measure.MeasurementSource
import io.github.zawa356.romlogger.j2534.measure.MissingReason
import io.github.zawa356.romlogger.j2534.measure.ParameterKey
import io.github.zawa356.romlogger.j2534.measure.Reading
import io.github.zawa356.romlogger.j2534.vehicle.ReviewedAllowlist

/** [Elm327RequestPolicy] forms of the other read-only policies. */
object Elm327Policies {
    /** [ManufacturerReadOnlyPolicy] of [definition]: physical requests to its control units only; everything is refused without [optIn]. */
    @JvmStatic
    fun manufacturer(definition: ManufacturerDefinition, optIn: ReviewedAllowlist): Elm327RequestPolicy {
        val policy = ManufacturerReadOnlyPolicy(definition, optIn)
        return Elm327RequestPolicy { payload, destination ->
            val id = destination.requestId
            val ecu = if (destination.functional || destination.protocol?.isCan != true) null else definition.ecus.firstOrNull { it.requestId == id && it.target == destination.target }
            if (ecu == null) "not addressed to a control unit of definition '${definition.id}'" else policy.checkPayload(ecu, payload)
        }
    }

    /** Allows what one member allows. The session needs [Elm327RequestPolicy.STANDARD_OBD] in it for the opening request. */
    @JvmStatic
    fun anyOf(vararg policies: Elm327RequestPolicy): Elm327RequestPolicy {
        require(policies.isNotEmpty()) { "a union needs at least one policy" }
        return Elm327RequestPolicy { payload, destination ->
            val refusals = policies.map { it.check(payload, destination) }
            if (refusals.any { it == null }) null else refusals.filterNotNull().distinct().joinToString("; ")
        }
    }

    /** Generic OBD-II, over UDS too, next to the opted-in reads of [definition]. */
    @JvmStatic
    fun obdAnd(definition: ManufacturerDefinition, optIn: ReviewedAllowlist): Elm327RequestPolicy =
        anyOf(Elm327RequestPolicy.OBD, manufacturer(definition, optIn))
}

/**
 * [ManufacturerMeasurementSource] over a started session (whose policy must be
 * [Elm327Policies.obdAnd] with the same opt-in). One transport per control unit; switching
 * happens inside the session. A control unit with the other CAN id length than the session's
 * protocol is [MissingReason.NOT_ATTEMPTED]: that needs a session of its own.
 *
 * As in [Elm327MeasurementSource], a transport failure keeps its real reason. When different
 * failures of one control unit fall into one poll, they cannot be told apart per parameter and
 * the reading stays [MissingReason.LINK_DOWN].
 */
class Elm327ManufacturerSource @JvmOverloads constructor(
    private val session: Elm327Session,
    val definition: ManufacturerDefinition,
    synthetic: Boolean,
    optIn: ReviewedAllowlist = ReviewedAllowlist.NONE,
    private val lateAnswerWindowMs: Int = 300,
) : MeasurementSource {
    private val protocol327 = checkNotNull(session.info) { "session is not started" }.protocol
    private val transports = HashMap<ManufacturerEcu, Elm327Obd2Transport>()
    private val ecuOf = definition.parameters.associate { it.key to it.record.ecu }

    /** The wrapped source, e.g. for `resetSession()`. */
    val source = ManufacturerMeasurementSource(definition, synthetic, optIn, lateAnswerWindowMs = lateAnswerWindowMs) { transport(it) }

    override val protocol get() = source.protocol
    override fun catalog() = source.catalog()

    private fun transport(ecu: ManufacturerEcu): Elm327Obd2Transport? {
        val address = Elm327Address.of(ecu) ?: return null
        if (!protocol327.isCan || address.extended != (protocol327.framing == Elm327Framing.CAN_29BIT)) return null
        return transports.getOrPut(ecu) { Elm327Obd2Transport(session, lateAnswerWindowMs = lateAnswerWindowMs, target = address) }
    }

    override fun poll(keys: List<ParameterKey>, nowMs: Long): List<MeasurementSample> {
        transports.values.forEach { it.raised.clear() }
        return source.poll(keys, nowMs).map { s ->
            val r = s.reading as? Reading.Missing ?: return@map s
            if (r.reason != MissingReason.LINK_DOWN) return@map s
            val error = transports[ecuOf[s.key]]?.raised?.singleOrNull() ?: return@map s
            s.copy(reading = Reading.Missing(error.missing, "adapter: ${error.name}", r.evidence))
        }
    }
}
