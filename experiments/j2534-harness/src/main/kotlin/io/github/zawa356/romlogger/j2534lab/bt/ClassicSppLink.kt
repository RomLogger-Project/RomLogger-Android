package io.github.zawa356.romlogger.j2534lab.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import io.github.zawa356.romlogger.j2534.stream.Deadline
import io.github.zawa356.romlogger.j2534.stream.PumpedStreamLink
import java.io.IOException

/**
 * Bluetooth Classic serial port (SPP over RFCOMM) to an already bonded adapter. Never pairs:
 * connecting to an unbonded device would raise the system pairing dialog.
 *
 * BluetoothSocket has neither a connect nor a read timeout, but its close() ends a blocked
 * call. [Deadline] and [PumpedStreamLink] build both timeouts on that.
 */
internal class ClassicSppLink private constructor(link: ByteStreamLink) : ByteStreamLink by link {
    companion object {
        // The caller has checked BLUETOOTH_CONNECT; a revoked permission still becomes an IOException.
        @SuppressLint("MissingPermission")
        fun connect(device: BluetoothDevice, timeoutMs: Long = 12_000): ClassicSppLink {
            try {
                if (device.bondState != BluetoothDevice.BOND_BONDED) throw IOException("adapter is not bonded")
                val socket = device.createRfcommSocketToServiceRecord(BtReport.SPP_UUID)
                try {
                    Deadline.run(timeoutMs, "bt-spp connect", { socket.close() }) { socket.connect() }
                    return ClassicSppLink(PumpedStreamLink("bt-spp", socket.inputStream, socket.outputStream) { socket.close() })
                } catch (e: Exception) {
                    try { socket.close() } catch (_: IOException) {}
                    throw e
                }
            } catch (e: SecurityException) {
                throw IOException("Bluetooth permission missing")
            }
        }
    }
}
