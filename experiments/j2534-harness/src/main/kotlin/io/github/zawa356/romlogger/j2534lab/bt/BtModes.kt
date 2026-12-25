package io.github.zawa356.romlogger.j2534lab.bt

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import io.github.zawa356.romlogger.j2534.stream.BleUartLink
import io.github.zawa356.romlogger.j2534.stream.BleUartNotFoundException
import io.github.zawa356.romlogger.j2534.stream.ByteStreamLink
import io.github.zawa356.romlogger.j2534lab.Json
import java.io.IOException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bluetooth modes of the harness. Output never contains an address or a device name.
 *
 *   --es mode bt-grant                          permission dialog (owner present only)
 *   --es mode bt-list [--ei scan_s 1..15]       bonded devices; a BLE scan only when asked for
 *   --es mode bt-connect --ei index N [--es link auto|spp|ble] [--ez force true]
 *                                               connect, ATI + AT@1, disconnect
 *   --es mode elm-read --ei index N --ez vehicle_ok true [--ei cycles 1..100] [--es link …] [--ez force true]
 *                                               generic OBD-II mode 01 reads, see [ElmRead]
 *
 * N refers to the last bt-list of the same process, so it cannot drift to another device.
 */
internal class BtModes(private val activity: Activity, private val emit: (String) -> Unit) {
    /** Runs [mode] on the calling worker thread; false when it is not a Bluetooth mode. */
    fun handle(mode: String, intent: Intent?): Boolean {
        when (mode) {
            MODE_GRANT -> activity.runOnUiThread { requestGrant() }
            MODE_LIST -> runList((intent?.getIntExtra("scan_s", 0) ?: 0).coerceIn(0, MAX_SCAN_S))
            MODE_CONNECT -> runConnect(intent?.getIntExtra("index", -1) ?: -1, intent?.getStringExtra("link"),
                intent?.getBooleanExtra("force", false) ?: false)
            MODE_ELM_READ -> runElmRead(intent)
            else -> return false
        }
        return true
    }

    private fun summary(mode: String, result: String, vararg more: Pair<String, Any?>) =
        emit(Json.obj("type" to "summary", "mode" to mode, "result" to result, *more))

    // --- permissions -----------------------------------------------------------------------

    /** Runtime permissions: API 31+ has its own Bluetooth ones; before that only a scan needs one (location). */
    private fun missing(scan: Boolean): List<String> {
        val needed = when {
            Build.VERSION.SDK_INT >= 31 && scan -> listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
            Build.VERSION.SDK_INT >= 31 -> listOf(Manifest.permission.BLUETOOTH_CONNECT)
            scan -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
            else -> emptyList()
        }
        return needed.filter { activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    private fun requestGrant() {
        val m = missing(scan = true)
        if (m.isEmpty()) { summary(MODE_GRANT, "ALREADY_GRANTED"); return }
        emit(Json.obj("type" to "info", "mode" to MODE_GRANT, "detail" to "Bluetooth permission dialog shown; waiting for the owner"))
        activity.requestPermissions(m.toTypedArray(), REQUEST_CODE)
    }

    /** From Activity.onRequestPermissionsResult. */
    fun onPermissionsResult(requestCode: Int) {
        if (requestCode != REQUEST_CODE) return
        val m = missing(scan = true)
        summary(MODE_GRANT, if (m.isEmpty()) "GRANTED" else "DENIED", "missing" to m.map { it.substringAfterLast('.') })
    }

    /** The enabled adapter, or null after reporting why not. Never switches Bluetooth on. */
    private fun adapter(mode: String, scan: Boolean): BluetoothAdapter? {
        val a = (activity.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        val m = missing(scan)
        when {
            a == null -> summary(mode, "NO_BLUETOOTH")
            m.isNotEmpty() -> summary(mode, "BLOCKED_NO_PERMISSION", "missing" to m.map { it.substringAfterLast('.') })
            !a.isEnabled -> summary(mode, "BLUETOOTH_OFF")
            else -> return a
        }
        return null
    }

    // --- bt-list ---------------------------------------------------------------------------

    @SuppressLint("MissingPermission") // checked in adapter()
    private fun runList(scanSeconds: Int) {
        val a = adapter(MODE_LIST, scan = scanSeconds > 0) ?: return
        val salt = salt()
        val bonded = a.bondedDevices.orEmpty().map { d ->
            BtDevice(d.address, d.name, type(d), bonded = true, services = d.uuids.orEmpty().mapNotNull { it?.uuid }.toSet())
        }
        val scan = if (scanSeconds > 0) scan(a, scanSeconds) else null
        val devices = BtReport.merge(bonded, scan?.devices.orEmpty(), salt)
        lastListing = devices
        BtReport.listLines(devices, salt, scan?.devices?.size, scan?.note).forEach(emit)
    }

    @SuppressLint("MissingPermission")
    private fun type(d: BluetoothDevice): BtType = when (d.type) {
        BluetoothDevice.DEVICE_TYPE_CLASSIC -> BtType.CLASSIC
        BluetoothDevice.DEVICE_TYPE_LE -> BtType.LE
        BluetoothDevice.DEVICE_TYPE_DUAL -> BtType.DUAL
        else -> BtType.UNKNOWN
    }

    private class Scan(val devices: List<BtDevice>, val note: String?)

    /** One bounded scan; always stopped, also when interrupted. */
    @SuppressLint("MissingPermission")
    private fun scan(a: BluetoothAdapter, seconds: Int): Scan {
        val scanner = a.bluetoothLeScanner ?: return Scan(emptyList(), "no BLE scanner")
        val seen = ConcurrentHashMap<String, BtDevice>()
        val failed = CountDownLatch(1)
        val error = AtomicInteger(0)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device ?: return
                val advertised: Set<UUID> = result.scanRecord?.serviceUuids.orEmpty().mapNotNull { it?.uuid }.toSet()
                val now = BtDevice(d.address, result.scanRecord?.deviceName ?: d.name, type(d), bonded = false, scanned = true, services = advertised)
                // The name and the services may come in different packets.
                seen.merge(d.address, now) { old, new ->
                    BtDevice(new.address, new.name ?: old.name, new.type, bonded = false, scanned = true, services = old.services + new.services)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                error.set(errorCode)
                failed.countDown()
            }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        val broken = try {
            failed.await(seconds.toLong(), TimeUnit.SECONDS)
        } finally {
            try { scanner.stopScan(callback) } catch (_: RuntimeException) {} // Bluetooth switched off meanwhile
        }
        return Scan(seen.values.toList(), if (broken) "scan failed (code ${error.get()})" else null)
    }

    /** Random per installation, kept in the app's private storage; see [BtReport.shortId]. */
    private fun salt(): ByteArray {
        val prefs = activity.getSharedPreferences("bt", Context.MODE_PRIVATE)
        prefs.getString("salt", null)?.let { return it.toByteArray(Charsets.US_ASCII) }
        val s = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        prefs.edit().putString("salt", s).apply()
        return s.toByteArray(Charsets.US_ASCII)
    }

    // --- bt-connect ------------------------------------------------------------------------

    /** An open link with what is worth reporting about it. */
    private class Opened(val link: ByteStreamLink, val common: Array<Pair<String, Any?>>)

    /**
     * Resolves the selection, connects and hands the link to [use], which must report; the link
     * is always closed. Every failure is reported here, with [failure] added to it.
     */
    private fun withLink(mode: String, index: Int, link: String?, force: Boolean, failure: Array<Pair<String, Any?>>, use: (Opened) -> Unit) {
        val a = adapter(mode, scan = false) ?: return
        val choice = when (val c = BtReport.choose(lastListing, index, link, force)) {
            is BtReport.Choice.Refused -> { summary(mode, c.result, "detail" to c.detail); return }
            is BtReport.Choice.Connect -> c
        }
        val common = arrayOf<Pair<String, Any?>>("index" to index, "link" to choice.link.name.lowercase())
        var profile: String? = null
        var mtu: Int? = null
        var stage = "connect"
        try {
            val device = a.getRemoteDevice(choice.device.address)
            val opened: ByteStreamLink = when (choice.link) {
                BtLinkKind.SPP -> ClassicSppLink.connect(device)
                BtLinkKind.BLE -> BleUartLink.open(AndroidGattPort(activity.applicationContext, device)).also {
                    profile = it.selection.profile.id + if (it.selection.rolesFromProperties) " (roles from properties)" else ""
                    mtu = it.mtu
                }
            }
            stage = if (mode == MODE_ELM_READ) "read" else "identify"
            opened.use { use(Opened(it, common + arrayOf("ble_profile" to profile, "mtu" to mtu))) }
        } catch (e: BleUartNotFoundException) {
            summary(mode, "NO_UART_SERVICE", *common, "gatt" to BtReport.gattLayout(e.services), *failure)
        } catch (e: IOException) {
            // Messages of the link classes carry no address; other exceptions are reported by class only.
            summary(mode, "FAILED", *common, "stage" to stage, "ble_profile" to profile, "detail" to safeDetail(e), *failure)
        } catch (e: RuntimeException) {
            summary(mode, "FAILED", *common, "stage" to stage, "detail" to e.javaClass.simpleName, *failure)
        }
    }

    private fun runConnect(index: Int, link: String?, force: Boolean) =
        withLink(MODE_CONNECT, index, link, force, arrayOf("vehicle_requests" to 0)) { o ->
            val r = AdapterIdentify.run(o.link)
            summary(MODE_CONNECT, if (r.identified) "IDENTIFIED" else "NO_REPLY", *o.common,
                "elm_version_claimed" to r.elmVersion,
                "replies" to r.replies.map { mapOf("command" to it.command, "text" to it.text, "complete" to it.complete, "bytes" to it.bytes) },
                "sent" to r.replies.map { it.command }, "vehicle_requests" to 0)
        }

    // --- elm-read ----------------------------------------------------------------------------

    private fun runElmRead(intent: Intent?) {
        // Before anything else, so that without the owner's word not even Bluetooth is looked at.
        if (intent?.getBooleanExtra("vehicle_ok", false) != true) { emit(ElmRead.refusedJson()); return }
        val cycles = intent.getIntExtra("cycles", ElmRead.DEFAULT_CYCLES)
        withLink(MODE_ELM_READ, intent.getIntExtra("index", -1), intent.getStringExtra("link"), intent.getBooleanExtra("force", false), emptyArray()) { o ->
            ElmRead(cycles = cycles).run(o.link, o.common.toList(), emit)
        }
    }

    private fun safeDetail(e: IOException): String =
        (e.message ?: e.javaClass.simpleName).replace(Regex("[0-9A-Fa-fXx]{2}([:-][0-9A-Fa-fXx]{2}){3,}"), "#").take(160)

    companion object {
        const val MODE_GRANT = "bt-grant"
        const val MODE_LIST = "bt-list"
        const val MODE_CONNECT = "bt-connect"
        const val MODE_ELM_READ = ElmRead.MODE
        val MODES = listOf(MODE_GRANT, MODE_LIST, MODE_CONNECT, MODE_ELM_READ)
        private const val MAX_SCAN_S = 15
        private const val REQUEST_CODE = 0x4254

        /** In memory only: this is the one place that keeps addresses between two modes. */
        @Volatile
        private var lastListing: List<BtDevice>? = null
    }
}
