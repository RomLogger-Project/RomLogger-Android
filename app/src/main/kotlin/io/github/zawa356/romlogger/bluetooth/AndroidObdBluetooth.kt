package io.github.zawa356.romlogger.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import io.github.zawa356.romlogger.j2534.stream.BleUartLink
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import io.github.zawa356.romlogger.vehicle.obd.LinkGuard
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * rc.7: the phone's Bluetooth for an ELM327-type adapter. It never pairs, never asks for a permission,
 * never switches Bluetooth on and logs nothing.
 */
@SuppressLint("MissingPermission") // every use is behind problem(); a permission taken away meanwhile is caught
class AndroidObdBluetooth(private val context: Context) : ObdBluetooth {
    private val adapter: BluetoothAdapter?
        get() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    /** Devices of the last scan: an unpaired BLE address alone does not say what kind of address it is. */
    private val scanned = ConcurrentHashMap<String, BluetoothDevice>()

    private fun granted(scan: Boolean) = BtPolicy.permissions(Build.VERSION.SDK_INT, scan)
        .all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    override fun problem(): BtProblem? {
        val a = adapter ?: return BtProblem.NO_BLUETOOTH
        return when {
            !granted(scan = false) -> BtProblem.NO_PERMISSION
            !a.isEnabled -> BtProblem.OFF
            else -> null
        }
    }

    override fun paired(): List<BtDevice> = if (problem() != null) emptyList() else try {
        adapter?.bondedDevices.orEmpty().map { d ->
            BtDevice(d.address, d.name, radio(d), paired = true, services = d.uuids.orEmpty().mapNotNull { it?.uuid }.toSet())
        }
    } catch (_: SecurityException) { emptyList() }

    private fun radio(d: BluetoothDevice): BtRadio = when (d.type) {
        BluetoothDevice.DEVICE_TYPE_CLASSIC -> BtRadio.CLASSIC
        BluetoothDevice.DEVICE_TYPE_LE -> BtRadio.LE
        BluetoothDevice.DEVICE_TYPE_DUAL -> BtRadio.DUAL
        else -> BtRadio.UNKNOWN
    }

    override fun scan(seconds: Int): List<BtDevice> {
        if (problem() != null || !granted(scan = true)) throw IOException("scan not permitted")
        val scanner = adapter?.bluetoothLeScanner ?: throw IOException("no BLE scanner")
        val seen = ConcurrentHashMap<String, BtDevice>()
        val failed = CountDownLatch(1)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                try {
                    val d = result.device ?: return
                    val services = result.scanRecord?.serviceUuids.orEmpty().mapNotNull { it?.uuid }.toSet()
                    scanned[d.address] = d
                    // The name and the services may come in different packets.
                    seen.merge(d.address, BtDevice(d.address, result.scanRecord?.deviceName ?: d.name, radio(d), paired = false, services = services)) { old, new ->
                        BtDevice(new.address, new.name ?: old.name, new.radio, paired = false, services = old.services + new.services)
                    }
                } catch (_: SecurityException) {}
            }

            override fun onScanFailed(errorCode: Int) = failed.countDown()
        }
        try {
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            if (failed.await(seconds.toLong(), TimeUnit.SECONDS)) throw IOException("scan failed")
        } catch (_: SecurityException) {
            throw IOException("scan not permitted")
        } finally {
            try { scanner.stopScan(callback) } catch (_: RuntimeException) {} // Bluetooth switched off meanwhile
        }
        return seen.values.filter { it.looksLikeObd }
    }

    override fun open(address: String, kind: BtLinkKind, guard: LinkGuard): ByteStreamLink {
        problem()?.let { throw IOException("Bluetooth not ready: ${it.name}") }
        try {
            val device = scanned[address] ?: adapter?.getRemoteDevice(address) ?: throw IOException("no Bluetooth")
            return when (kind) {
                BtLinkKind.CLASSIC -> ClassicSppLink.connect(device, guard)
                BtLinkKind.BLE -> {
                    val port = EndableGattPort(AndroidGattPort(context, device))
                    guard.track(AutoCloseable { port.end() })
                    BleUartLink.open(port)
                }
            }
        } catch (e: IOException) {
            throw e
        } catch (e: RuntimeException) {
            throw IOException("Bluetooth failed: ${e.javaClass.simpleName}") // the message of others may name the device
        }
    }
}
