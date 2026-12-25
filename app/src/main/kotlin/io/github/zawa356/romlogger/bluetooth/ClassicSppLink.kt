package io.github.zawa356.romlogger.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import io.github.zawa356.romlogger.j2534.stream.Deadline
import io.github.zawa356.romlogger.j2534.stream.PumpedStreamLink
import io.github.zawa356.romlogger.vehicle.obd.LinkGuard
import java.io.IOException

/**
 * Bluetooth Classic serial port (SPP over RFCOMM) to an already paired adapter. Never pairs:
 * connecting to an unpaired device would raise the system pairing dialog.
 *
 * BluetoothSocket has neither a connect nor a read timeout, but its close() ends a blocked
 * call. [Deadline] and [PumpedStreamLink] build both timeouts on that.
 */
internal object ClassicSppLink {
    // The caller has checked BLUETOOTH_CONNECT; a revoked permission still becomes an IOException.
    @SuppressLint("MissingPermission")
    fun connect(device: BluetoothDevice, guard: LinkGuard, timeoutMs: Long = 12_000): ByteStreamLink {
        try {
            if (device.bondState != BluetoothDevice.BOND_BONDED) throw IOException("adapter is not paired")
            val socket = device.createRfcommSocketToServiceRecord(BtDevice.SPP_UUID)
            guard.track(AutoCloseable { socket.close() })
            try {
                Deadline.run(timeoutMs, "bt-spp connect", { socket.close() }) { socket.connect() }
                return PumpedStreamLink("bt-spp", socket.inputStream, socket.outputStream) { socket.close() }
            } catch (e: Exception) {
                try { socket.close() } catch (_: IOException) {}
                throw e
            }
        } catch (e: SecurityException) {
            throw IOException("Bluetooth permission missing")
        }
    }
}
