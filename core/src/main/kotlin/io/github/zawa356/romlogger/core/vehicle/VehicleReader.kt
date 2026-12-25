package io.github.zawa356.romlogger.core.vehicle

import io.github.zawa356.romlogger.core.vehicle.faults.FaultClearPermit

/**
 * Byte transport to the vehicle interface (USB bulk endpoints on Android).
 * Read-only protocol code (T09) builds requests from an allowlist; there is no API
 * that accepts arbitrary ECU write/flash commands. The one exception to reading is [clearFaultMemory].
 */
interface VehicleTransport : AutoCloseable {
    fun write(bytes: ByteArray, timeoutMs: Int): Int
    fun read(buffer: ByteArray, timeoutMs: Int): Int

    /**
     * Sends the one fixed "clear trouble codes" request. It takes no bytes, only a single-use [permit], and
     * is refused ([VehicleSafetyRefusedException], nothing sent) unless a transport supports it.
     */
    fun clearFaultMemory(permit: FaultClearPermit) {
        throw VehicleSafetyRefusedException("clearing trouble codes is not supported by this link")
    }

    /** Counters for diagnosis (no ECU data), or null when this transport has none. */
    fun linkFacts(): EcuLinkFacts? = null
}
