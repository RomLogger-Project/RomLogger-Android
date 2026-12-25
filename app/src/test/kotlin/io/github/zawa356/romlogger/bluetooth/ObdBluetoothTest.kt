package io.github.zawa356.romlogger.bluetooth

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import io.github.zawa356.romlogger.j2534.stream.BleUartLink
import io.github.zawa356.romlogger.j2534.stream.GattCharacteristicInfo
import io.github.zawa356.romlogger.j2534.stream.GattListener
import io.github.zawa356.romlogger.j2534.stream.GattPort
import io.github.zawa356.romlogger.service.PermissionSnapshot
import io.github.zawa356.romlogger.service.RuntimePermissionPolicy
import io.github.zawa356.romlogger.vehicle.BluetoothLinkChoice
import io.github.zawa356.romlogger.vehicle.obd.LinkGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
class ObdBluetoothTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private fun device(radio: BtRadio, paired: Boolean = true, spp: Boolean = false, name: String? = "x") =
        BtDevice("AA:BB:CC:00:11:22", name, radio, paired, if (spp) setOf(BtDevice.SPP_UUID) else emptySet())

    @Test fun linkIsClassicOnlyForADevicePairedAsSuch() {
        fun auto(d: BtDevice?) = BtPolicy.linkKind(d, BluetoothLinkChoice.AUTO)
        assertEquals(BtLinkKind.CLASSIC, auto(device(BtRadio.CLASSIC)))
        assertEquals(BtLinkKind.CLASSIC, auto(device(BtRadio.DUAL)))
        assertEquals(BtLinkKind.CLASSIC, auto(device(BtRadio.UNKNOWN, spp = true)))
        assertEquals(BtLinkKind.BLE, auto(device(BtRadio.UNKNOWN)))
        assertEquals(BtLinkKind.BLE, auto(device(BtRadio.LE)))
        assertEquals(BtLinkKind.BLE, auto(device(BtRadio.DUAL, paired = false)))
        assertEquals(BtLinkKind.BLE, auto(null))
        assertEquals(BtLinkKind.BLE, BtPolicy.linkKind(device(BtRadio.DUAL), BluetoothLinkChoice.BLE))
        assertEquals(BtLinkKind.CLASSIC, BtPolicy.linkKind(null, BluetoothLinkChoice.CLASSIC))
    }

    @Test fun bluetoothPermissionsAreSeparateFromTheOnesAskedAtTheFirstLaunch() {
        val bt = listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        for (sdk in 31..35) {
            assertEquals(bt, BtPolicy.permissions(sdk, scan = true))
            assertEquals(bt.take(1), BtPolicy.permissions(sdk, scan = false))
        }
        for (sdk in 26..30) {
            assertEquals(emptyList<String>(), BtPolicy.permissions(sdk, scan = false))
            assertEquals(listOf(Manifest.permission.ACCESS_FINE_LOCATION), BtPolicy.permissions(sdk, scan = true))
        }
        for (sdk in 26..35) assertTrue(RuntimePermissionPolicy.permissionsToRequest(PermissionSnapshot(sdk, false, false, false, true, true)).none { "BLUETOOTH" in it })
    }

    @Config(sdk = [34])
    @Test fun manifestAsksForNoMoreThanTheAdapterNeeds() {
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS or PackageManager.GET_CONFIGURATIONS)
        val names = info.requestedPermissions!!.toList()
        assertTrue(Manifest.permission.BLUETOOTH_CONNECT in names)
        assertTrue(Manifest.permission.BLUETOOTH_SCAN in names)
        val scan = java.io.File("src/main/AndroidManifest.xml").readLines().single { "BLUETOOTH_SCAN" in it }
        assertTrue("neverForLocation" in scan)
        assertFalse(names.any { it.endsWith("BLUETOOTH_ADVERTISE") || it.endsWith("BACKGROUND_LOCATION") })
        assertTrue(info.reqFeatures!!.filter { it.name?.contains("bluetooth") == true }.none { it.flags and android.content.pm.FeatureInfo.FLAG_REQUIRED != 0 })
    }

    @Config(sdk = [34])
    @Test fun withoutPermissionOrWithBluetoothOffNothingIsTouched() {
        val bt = AndroidObdBluetooth(app)
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        assertEquals(BtProblem.NO_PERMISSION, bt.problem())
        assertTrue(bt.paired().isEmpty())
        val e = assertThrows(IOException::class.java) { bt.open("AA:BB:CC:00:11:22", BtLinkKind.CLASSIC, LinkGuard()) }
        assertFalse(e.message!!.contains("AA:BB"))
        assertThrows(IOException::class.java) { bt.scan(1) }
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(adapter).setEnabled(false)
        assertEquals(BtProblem.OFF, bt.problem())
        shadowOf(adapter).setEnabled(true)
        assertNull(bt.problem())
        // Not paired: refused instead of raising the pairing dialog.
        assertEquals("adapter is not paired", assertThrows(IOException::class.java) { bt.open("AA:BB:CC:00:11:22", BtLinkKind.CLASSIC, LinkGuard()) }.message)
    }

    @Test fun devicesNeverPrintTheirAddressOrName() {
        val text = device(BtRadio.LE, name = "Secret").toString()
        assertFalse("AA:BB" in text || "Secret" in text)
        assertTrue(device(BtRadio.LE, name = "VEEPEAK").looksLikeObd)
        assertFalse(device(BtRadio.LE, name = "Headphones").looksLikeObd)
    }

    /** A closed BluetoothGatt never calls back; the open must not sit out its 12 s for that. */
    @Test fun aStopEndsABleConnectAtOnce() {
        val connecting = CountDownLatch(1)
        val silent = object : GattPort {
            override fun connect(listener: GattListener): Boolean { connecting.countDown(); return true }
            override fun requestMtu(mtu: Int) = false
            override fun discoverServices() = false
            override fun subscribe(characteristic: GattCharacteristicInfo, indicate: Boolean) = false
            override fun write(characteristic: GattCharacteristicInfo, value: ByteArray, withResponse: Boolean) = false
            override fun close() {}
        }
        val guard = LinkGuard()
        var failure: Exception? = null
        val t = thread {
            try {
                val port = EndableGattPort(silent)
                guard.track(AutoCloseable { port.end() })
                BleUartLink.open(port)
            } catch (e: Exception) { failure = e }
        }
        assertTrue(connecting.await(5, TimeUnit.SECONDS))
        guard.abort()
        t.join(5_000)
        assertFalse(t.isAlive)
        assertTrue(failure is IOException)
        assertThrows(IOException::class.java) { guard.track(AutoCloseable {}) } // nothing new after a stop
    }
}
