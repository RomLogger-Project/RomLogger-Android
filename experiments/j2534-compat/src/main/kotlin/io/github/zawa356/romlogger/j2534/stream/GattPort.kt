package io.github.zawa356.romlogger.j2534.stream

import java.util.UUID

/** A characteristic of the connected peripheral. [id] is chosen by the [GattPort] and unique per connection (UUIDs may repeat). */
data class GattCharacteristicInfo(
    val id: Int,
    val uuid: UUID,
    val canWrite: Boolean = false,
    val canWriteNoResponse: Boolean = false,
    val canNotify: Boolean = false,
    val canIndicate: Boolean = false,
)

data class GattServiceInfo(val uuid: UUID, val characteristics: List<GattCharacteristicInfo>)

/**
 * The few GATT client operations [BleUartLink] needs, shaped after Android's BluetoothGatt so
 * that the adapter stays thin and all logic is testable with a fake.
 *
 * Every operation only starts something: false means it was not started and no callback will
 * follow. Results arrive on [GattListener], from any thread, possibly before the call
 * returns. The caller keeps at most one operation outstanding. Nothing here throws.
 */
interface GattPort : AutoCloseable {
    fun connect(listener: GattListener): Boolean

    fun requestMtu(mtu: Int): Boolean

    fun discoverServices(): Boolean

    /** Local routing plus the CCCD write; [indicate] selects indications instead of notifications. */
    fun subscribe(characteristic: GattCharacteristicInfo, indicate: Boolean): Boolean

    fun write(characteristic: GattCharacteristicInfo, value: ByteArray, withResponse: Boolean): Boolean

    /** Disconnects and releases the client. Idempotent; allowed from any thread. */
    override fun close()
}

/** `status` is the platform's GATT status, 0 = success. */
interface GattListener {
    fun onConnected()
    fun onDisconnected(status: Int)
    fun onMtuChanged(mtu: Int, status: Int)
    fun onServicesDiscovered(services: List<GattServiceInfo>, status: Int)
    fun onSubscribed(characteristicId: Int, status: Int)
    fun onWritten(characteristicId: Int, status: Int)
    fun onNotification(characteristicId: Int, value: ByteArray)
}
