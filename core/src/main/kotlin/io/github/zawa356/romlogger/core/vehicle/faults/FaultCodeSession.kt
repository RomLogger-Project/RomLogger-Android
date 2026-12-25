package io.github.zawa356.romlogger.core.vehicle.faults

import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome

/** Reads and, with the owner's permission, clears trouble codes over one open link outside a recording. */
class FaultCodeSession(transport: VehicleTransport, private val catalog: ProductCatalog, private val codes: FaultCodeReader, clock: Clock) {
    private val reader = SsmReader(transport, clock)

    /** Identifies the ECU. The first request may fall into the rest of an earlier answer, so it is tried twice. */
    fun connect(): SsmInitResponse? = (1..INIT_ATTEMPTS).firstNotNullOfOrNull { (reader.init() as? SsmOutcome.Ok)?.value }

    fun read(): FaultReadResult = when (val r = codes.read(reader)) {
        is SsmOutcome.Ok -> FaultReadResult.Read(r.value)
        is SsmOutcome.Failed -> FaultReadResult.Failed(FaultProblem.ECU_NO_ANSWER, r.error)
    }

    /**
     * Clears the codes once if, in this order: [allowed]; the codes read now are the [confirmed] ones;
     * [save] stored them; engine speed and vehicle speed read right before are both exactly 0; still [allowed].
     * Anything that cannot be determined refuses.
     */
    fun clear(confirmed: Set<String>, allowed: () -> Boolean, save: (FaultReadout) -> Boolean): FaultClearResult {
        if (!allowed()) return FaultClearResult.NotSent(FaultProblem.NOT_ALLOWED)
        val readout = when (val r = read()) {
            is FaultReadResult.Failed -> return FaultClearResult.NotSent(r.problem)
            is FaultReadResult.Read -> r.readout
        }
        if (confirmed.isEmpty() || readout.all != confirmed) return FaultClearResult.NotSent(FaultProblem.CODES_CHANGED)
        if (!save(readout)) return FaultClearResult.NotSent(FaultProblem.NOT_SAVED)
        motionProblem()?.let { return FaultClearResult.NotSent(it) }
        if (!allowed()) return FaultClearResult.NotSent(FaultProblem.NOT_ALLOWED)
        return when (reader.clearFaultMemory(FaultClearPermit())) {
            FaultClearAnswer.ACCEPTED -> FaultClearResult.Accepted
            FaultClearAnswer.UNKNOWN -> FaultClearResult.Unknown
            FaultClearAnswer.NOT_SENT -> FaultClearResult.NotSent(FaultProblem.LINK_REFUSED)
        }
    }

    private fun motionProblem(): FaultProblem? {
        val bound = catalog.bind(MOTION, reader.lastInit).addresses
        if (!bound.keys.containsAll(MOTION)) return FaultProblem.MOTION_UNKNOWN
        val values = reader.poll(reader.plan(bound.values.toList())).values.associate { it.parameterId to it.value }
        if (MOTION.any { values[it] == null }) return FaultProblem.MOTION_UNKNOWN
        return if (MOTION.all { values[it] == 0.0 }) null else FaultProblem.NOT_AT_REST
    }

    private companion object {
        const val INIT_ATTEMPTS = 2
        val MOTION = listOf(StandardParameters.ENGINE_SPEED.parameterId, StandardParameters.VEHICLE_SPEED.parameterId)
    }
}
