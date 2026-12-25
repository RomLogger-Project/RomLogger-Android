package io.github.zawa356.romlogger.core.vehicle.faults

import io.github.zawa356.romlogger.core.model.StandardParameters
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.SsmReader
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.product.ProductCatalog
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmInitResponse
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmOutcome

/** Subaru's own trouble codes over SSM; cleared only through [clearFaults]. */
class FaultCodeSession(transport: VehicleTransport, private val catalog: ProductCatalog, private val codes: FaultCodeReader, clock: Clock) : FaultLink {
    private val reader = SsmReader(transport, clock)

    /** Identifies the ECU. The first request may fall into the rest of an earlier answer, so it is tried twice. */
    fun connect(): SsmInitResponse? = (1..INIT_ATTEMPTS).firstNotNullOfOrNull { (reader.init() as? SsmOutcome.Ok)?.value }

    override fun read(): FaultReadResult = when (val r = codes.read(reader)) {
        is SsmOutcome.Ok -> FaultReadResult.Read(r.value)
        is SsmOutcome.Failed -> FaultReadResult.Failed(FaultProblem.ECU_NO_ANSWER, r.error)
    }

    override fun clear(permit: FaultClearPermit): FaultClearAnswer = reader.clearFaultMemory(permit)

    override fun motionProblem(): FaultProblem? {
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
