package io.github.zawa356.romlogger.j2534.product

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.faults.FaultLink
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import io.github.zawa356.romlogger.j2534.api.J2534Exception
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl
import io.github.zawa356.romlogger.j2534.api.J2534Protocol
import io.github.zawa356.romlogger.j2534.api.J2534Status
import io.github.zawa356.romlogger.j2534.api.PassThruApi
import io.github.zawa356.romlogger.j2534.api.TransmitPolicy
import io.github.zawa356.romlogger.j2534.device.PassThruDevice
import io.github.zawa356.romlogger.j2534.device.PassThruDeviceOptions
import io.github.zawa356.romlogger.j2534.obd.Obd2CanIds
import io.github.zawa356.romlogger.j2534.obd.Obd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2TransportException
import io.github.zawa356.romlogger.j2534.obd.PassThruObd2Transport
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortCanBackendCandidate
import io.github.zawa356.romlogger.j2534.openportcan.OpenPortUsbCanWire
import java.io.IOException

/**
 * The app's CAN client of the J2534 layer: an open OpenPort 2.0 on a 500 kbit/s, 11-bit bus, with a flow
 * control filter for the engine ECU. Opening, filters, requests and answers go through [PassThruApi]; the
 * voltage and authorization rules are in [OpenPortUsbCanWire].
 */
internal class OpenPortCan private constructor(
    private val wire: OpenPortUsbCanWire,
    private val backend: OpenPortCanBackendCandidate,
    private val api: PassThruApi,
    private val channel: Int,
    private val policy: TransmitPolicy,
) : AutoCloseable {
    val firmware: String get() = backend.firmwareVersion()
    val usable: Boolean get() = wire.usable

    /** Why the link ended by itself, or null. */
    val endReason: String?
        get() = wire.vehicleRefusal?.text ?: if (wire.usable) null else "adapter: does not answer or was unplugged"

    private val filters = HashMap<Pair<Int, Int>, Boolean>().apply { put(ENGINE.physicalRequest to ENGINE.response, true) }

    /** A filter makes the adapter answer first frames of that unit, so only units that are asked get one. */
    fun reaches(ids: Obd2CanIds): Boolean = filters.getOrPut(ids.physicalRequest to ids.response) {
        PassThruObd2Transport.installFilter(api, channel, ids) == J2534Status.STATUS_NOERROR
    }

    /** [fresh]: drops what arrived before a request, so that a late answer never passes for the new value. */
    fun transport(ids: Obd2CanIds, writeMs: Int, fresh: Boolean = false): Obd2Transport {
        val plain = PassThruObd2Transport(api, channel, ids, policy, writeTimeoutMs = writeMs)
        if (!fresh) return plain
        return object : Obd2Transport by plain {
            override fun send(request: ByteArray, functional: Boolean) {
                val status = api.passThruIoctl(channel, J2534Ioctl.CLEAR_RX_BUFFER, null, null)
                if (status != J2534Status.STATUS_NOERROR) throw Obd2TransportException(status, api.passThruGetLastError())
                plain.send(request, functional)
            }
        }
    }

    fun faults(uds: Boolean, responseMs: Int): FaultLink = ObdFaultLink(OpenPortFaultBus(wire, uds, responseMs, transport(ENGINE, responseMs, fresh = true)) {
        if (reaches(TRANSMISSION)) transport(TRANSMISSION, responseMs, fresh = true) else null
    })

    /**
     * Closes channel and adapter; from any thread, more than once. Waits for a command in progress (at most its
     * own time limit) but not for a read, so it goes past the device layer, which would.
     */
    override fun close() = backend.close()

    companion object {
        val ENGINE = Obd2CanIds()
        val TRANSMISSION = Obd2CanIds(physicalRequest = 0x7E1, response = 0x7E9)

        /**
         * Lets [start] make the session. On failure everything is closed again; the exception says whether
         * another try makes sense.
         */
        fun <T> open(
            authorization: VehicleOpenAuthorization,
            clock: Clock,
            openUsb: () -> UsbBulkIo,
            policy: TransmitPolicy,
            makerPairs: Set<Pair<Int, Int>>,
            start: (OpenPortCan) -> T,
        ): T {
            authorization.require()
            val io = openAdapter(openUsb)
            val wire = OpenPortUsbCanWire({ io }, clock, OpenPortUsbCanWire.Mode.VEHICLE_READ_ONLY, policy, authorization = authorization, makerPairs = makerPairs)
            val backend = OpenPortCanBackendCandidate.overVehicle(wire, policy)
            // One wait per ReadMsgs: the wire already cuts it into USB reads.
            val api = PassThruDevice({ backend }, clock, PassThruDeviceOptions(receiveSliceMs = Int.MAX_VALUE))
            fun check(status: Int) { if (status != J2534Status.STATUS_NOERROR) throw J2534Exception(status, api.passThruGetLastError()) }
            var onTheBus = false
            try {
                val id = IntArray(1)
                check(api.passThruOpen(null, id))
                if (!authorization.acceptsFirmware(backend.firmwareVersion())) throw VehicleSafetyRefusedException("adapter firmware differs from the run's adapter")
                onTheBus = true
                check(api.passThruConnect(id[0], J2534Protocol.ISO15765, 0, OpenPortUsbCanWire.VEHICLE_BIT_RATE, id))
                check(PassThruObd2Transport.installFilter(api, id[0], ENGINE))
                return start(OpenPortCan(wire, backend, api, id[0], policy))
            } catch (e: Exception) {
                // close() keeps the refusal; it is read first all the same.
                val refusal = wire.vehicleRefusal
                val linkGood = wire.usable
                try { backend.close() } finally { io.close() }
                authorization.require()
                if (refusal != null && refusal != OpenPortUsbCanWire.VehicleRefusal.VOLTAGE_LOW) throw VehicleSafetyRefusedException("OpenPort: ${refusal.text}")
                if (e is VehicleSafetyRefusedException) throw e
                if (onTheBus && refusal == null) {
                    throw NoAnswerOverCanException("OpenPort: " + if (linkGood) e.message ?: "no answer" else "the adapter stopped answering")
                }
                throw IOException("OpenPort: " + (refusal?.text ?: (e as? J2534Exception)?.message ?: (e as? IOException)?.message ?: e.javaClass.simpleName))
            }
        }
    }
}
