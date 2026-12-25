package io.github.zawa356.romlogger.bluetooth

import io.github.zawa356.romlogger.j2534.stream.GattListener
import io.github.zawa356.romlogger.j2534.stream.GattPort

/**
 * After BluetoothGatt.close() no callback arrives, so a BleUartLink still waiting for one would sit out its
 * time limit. [end] closes the port and reports the lost connection itself.
 */
internal class EndableGattPort(private val port: GattPort) : GattPort by port {
    @Volatile private var listener: GattListener? = null

    override fun connect(listener: GattListener): Boolean {
        this.listener = listener
        return port.connect(listener)
    }

    fun end() {
        port.close()
        listener?.onDisconnected(0)
    }
}
