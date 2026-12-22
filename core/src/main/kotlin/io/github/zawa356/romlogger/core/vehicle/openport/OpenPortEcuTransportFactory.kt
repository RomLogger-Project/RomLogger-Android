package io.github.zawa356.romlogger.core.vehicle.openport

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.LiveEcuGate
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.VehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.adapter.AllowlistedSsmTransport

/**
 * Future live-ECU wiring point (S4-A1): OpenPort USB bulk pipe -> [OpenPortSession] ->
 * K-line [VehicleTransport] wrapped in [AllowlistedSsmTransport], for
 * [io.github.zawa356.romlogger.core.vehicle.SsmEcuSource].
 *
 * - [gate] closed: [open] throws [VehicleSafetyRefusedException] **before** [openUsb] is
 *   called, so no USB device is opened, claimed or written.
 * - Gate open: identify, then [OpenPortSession.openSsmTransport], which still enforces the
 *   S3 adapter-only pin 16 rule. A pin 16 refusal is reported as
 *   [VehicleSafetyRefusedException] (not retried). Any failure closes the session (`atc3`
 *   / `ata` best effort, then USB) before the exception leaves [open].
 *
 * [openUsb] performs permission and device checks outside core (Android `UsbManager`); it
 * throws when the device is missing, unsupported or not permitted.
 */
class OpenPortEcuTransportFactory(
    private val gate: LiveEcuGate,
    private val clock: Clock,
    private val timeouts: OpenPortTimeouts = OpenPortTimeouts(),
    private val openUsb: () -> UsbBulkIo,
) : VehicleTransportFactory {
    override fun open(): VehicleTransport {
        if (!gate.isOpen) throw VehicleSafetyRefusedException(gate.reason)
        val io = openUsb()
        val session = OpenPortSession(io, clock, timeouts)
        try {
            session.identify()
            return AllowlistedSsmTransport(session.openSsmTransport())
        } catch (e: Exception) {
            session.close()
            val step = session.failedStep
            if (step != null && step.startsWith(SAFETY_STEP_PREFIX)) {
                throw VehicleSafetyRefusedException("OpenPort refused to open K-line ($step)")
            }
            throw e
        }
    }

    companion object {
        /** `open:vbatt_unreadable` / `open:vbatt_too_high` from [OpenPortSession]. */
        private const val SAFETY_STEP_PREFIX = "open:vbatt"
    }
}
