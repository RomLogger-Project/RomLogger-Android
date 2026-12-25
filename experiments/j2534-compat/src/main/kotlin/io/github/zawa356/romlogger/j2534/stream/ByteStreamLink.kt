package io.github.zawa356.romlogger.j2534.stream

import java.io.IOException

/**
 * A plain bidirectional byte stream to a serial-like adapter (Issue #50, sprint 3): Bluetooth
 * Classic SPP, BLE UART-style GATT services, TCP (Wi-Fi adapters) or a USB serial chip. It
 * knows nothing about the adapter's language; the ELM327 layer sits on top.
 *
 * Contract:
 * - blocking, single-threaded use (one caller at a time), except [close];
 * - bytes may arrive in pieces of any size; no message boundaries are implied;
 * - a lost connection is an [IOException] from [read]/[write], never "no data";
 * - after [close] every call throws [IOException]. [close] is idempotent, never throws, may
 *   be called from another thread and ends a blocked [read].
 * - no reconnect inside a link: a new connection is a new link object.
 */
interface ByteStreamLink : AutoCloseable {
    /** Short description for diagnostics ("tcp", "bt-spp"…). Never a MAC address, name or serial number. */
    val kind: String

    /** Writes all of [bytes] or throws. */
    @Throws(IOException::class)
    fun write(bytes: ByteArray)

    /**
     * Reads what is available, at least one byte, waiting up to [timeoutMs]. Returns the number
     * of bytes stored at the start of [buffer], or 0 when nothing arrived in time.
     */
    @Throws(IOException::class)
    fun read(buffer: ByteArray, timeoutMs: Int): Int

    override fun close()
}
