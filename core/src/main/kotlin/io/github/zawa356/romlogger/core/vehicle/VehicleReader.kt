package io.github.zawa356.romlogger.core.vehicle

/**
 * Byte transport to the vehicle interface (USB bulk endpoints on Android).
 * Read-only protocol code (T09) builds requests from an allowlist; there is no API
 * that accepts arbitrary ECU write/flash/DTC-clear commands.
 */
interface VehicleTransport : AutoCloseable {
    fun write(bytes: ByteArray, timeoutMs: Int): Int
    fun read(buffer: ByteArray, timeoutMs: Int): Int

    /** Counters for diagnosis (no ECU data), or null when this transport has none. */
    fun linkFacts(): EcuLinkFacts? = null
}
