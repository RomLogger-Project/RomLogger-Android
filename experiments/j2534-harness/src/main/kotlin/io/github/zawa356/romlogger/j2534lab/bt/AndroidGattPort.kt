package io.github.zawa356.romlogger.j2534lab.bt

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import io.github.zawa356.romlogger.j2534.stream.GattCharacteristicInfo
import io.github.zawa356.romlogger.j2534.stream.GattListener
import io.github.zawa356.romlogger.j2534.stream.GattPort
import io.github.zawa356.romlogger.j2534.stream.GattServiceInfo
import java.util.UUID

/**
 * [GattPort] over BluetoothGatt; no logic beyond translating calls and callbacks. One
 * instance = one connection attempt. Callbacks arrive on a binder thread.
 *
 * API 33 replaced the calls that carry the value inside the characteristic object. Both
 * forms are used here depending on the platform version.
 */
// The caller has checked BLUETOOTH_CONNECT; a revoked permission makes a call report "not started".
@SuppressLint("MissingPermission")
internal class AndroidGattPort(private val context: Context, private val device: BluetoothDevice) : GattPort {
    private val lock = Any()
    private var gatt: BluetoothGatt? = null
    private var closed = false

    /** Characteristics by [GattCharacteristicInfo.id]; replaced as a whole on discovery. */
    @Volatile
    private var known: List<BluetoothGattCharacteristic> = emptyList()

    private fun started(call: () -> Boolean): Boolean = try {
        call()
    } catch (_: RuntimeException) { // SecurityException, or a stack that died
        false
    }

    private fun withGatt(call: (BluetoothGatt) -> Boolean): Boolean {
        val g = synchronized(lock) { if (closed) null else gatt } ?: return false
        return started { call(g) }
    }

    override fun connect(listener: GattListener): Boolean = started {
        // autoConnect = false: a direct attempt. TRANSPORT_LE: dual-mode adapters may otherwise be tried over BR/EDR.
        val g = device.connectGatt(context, false, Callback(listener), BluetoothDevice.TRANSPORT_LE)
        val late = synchronized(lock) {
            gatt = g
            closed
        }
        if (late) g?.close()
        g != null && !late
    }

    override fun requestMtu(mtu: Int): Boolean = withGatt { it.requestMtu(mtu) }

    override fun discoverServices(): Boolean = withGatt { it.discoverServices() }

    override fun subscribe(characteristic: GattCharacteristicInfo, indicate: Boolean): Boolean = withGatt { g ->
        val c = known.getOrNull(characteristic.id)
        val cccd = c?.getDescriptor(CCCD)
        val value = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        when {
            c == null || cccd == null -> false
            !g.setCharacteristicNotification(c, true) -> false
            Build.VERSION.SDK_INT >= 33 -> g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
            else -> writeDescriptorLegacy(g, cccd, value)
        }
    }

    override fun write(characteristic: GattCharacteristicInfo, value: ByteArray, withResponse: Boolean): Boolean = withGatt { g ->
        val c = known.getOrNull(characteristic.id)
        val type = if (withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        when {
            c == null -> false
            Build.VERSION.SDK_INT >= 33 -> g.writeCharacteristic(c, value, type) == BluetoothStatusCodes.SUCCESS
            else -> writeCharacteristicLegacy(g, c, value, type)
        }
    }

    @Suppress("DEPRECATION")
    private fun writeDescriptorLegacy(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean =
        d.setValue(value) && g.writeDescriptor(d)

    @Suppress("DEPRECATION")
    private fun writeCharacteristicLegacy(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, type: Int): Boolean {
        c.writeType = type
        return c.setValue(value) && g.writeCharacteristic(c)
    }

    override fun close() {
        val g = synchronized(lock) {
            if (closed) return
            closed = true
            gatt
        } ?: return
        started { g.disconnect(); true }
        started { g.close(); true }
    }

    private inner class Callback(private val listener: GattListener) : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            // May run before connectGatt returned; the next operation needs the client.
            synchronized(lock) { if (this@AndroidGattPort.gatt == null) this@AndroidGattPort.gatt = gatt }
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) listener.onConnected()
            else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) listener.onDisconnected(status)
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) = listener.onMtuChanged(mtu, status)

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val all = mutableListOf<BluetoothGattCharacteristic>()
            val services = gatt.services.map { s ->
                GattServiceInfo(s.uuid, s.characteristics.map { c -> all += c; info(all.size - 1, c) })
            }
            known = all
            listener.onServicesDiscovered(services, status)
        }

        private fun info(id: Int, c: BluetoothGattCharacteristic): GattCharacteristicInfo {
            fun has(property: Int) = c.properties and property != 0
            return GattCharacteristicInfo(
                id, c.uuid,
                canWrite = has(BluetoothGattCharacteristic.PROPERTY_WRITE),
                canWriteNoResponse = has(BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE),
                canNotify = has(BluetoothGattCharacteristic.PROPERTY_NOTIFY),
                canIndicate = has(BluetoothGattCharacteristic.PROPERTY_INDICATE),
            )
        }

        /** By instance first: UUIDs may repeat. */
        private fun idOf(c: BluetoothGattCharacteristic): Int {
            val same = known.indexOfFirst { it === c }
            return if (same >= 0) same else known.indexOfFirst { it.uuid == c.uuid && it.instanceId == c.instanceId }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == CCCD) listener.onSubscribed(idOf(descriptor.characteristic), status)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
            listener.onWritten(idOf(characteristic), status)

        /** API 33+. Not calling super, whose default forwards to the old form below. */
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) =
            listener.onNotification(idOf(characteristic), value.copyOf())

        @Deprecated("Called by the platform up to API 32")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val value = characteristic.value?.copyOf() ?: return
            listener.onNotification(idOf(characteristic), value)
        }
    }

    private companion object {
        /** Client Characteristic Configuration descriptor. */
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
