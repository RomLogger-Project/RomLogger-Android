package io.github.zawa356.romlogger.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.zawa356.romlogger.core.i18n.tr

/**
 * Runtime-permission facts the app depends on. Pure data so the policy below can be
 * unit-tested for every API level 26..35 without a device.
 *
 * Only foreground ("while in use") location is used: the measurement service is started
 * from a visible activity with foregroundServiceType=location, so
 * ACCESS_BACKGROUND_LOCATION is never requested.
 */
data class PermissionSnapshot(
    val sdkInt: Int,
    val fineLocation: Boolean,
    val coarseLocation: Boolean,
    /** POST_NOTIFICATIONS on API 33+; always true below 33 (install-time). */
    val postNotifications: Boolean,
    /** User switch for the app's notifications (any API). */
    val notificationsEnabled: Boolean,
    /** False on devices without a USB host stack; the logger then cannot use OpenPort. */
    val usbHost: Boolean,
) {
    val anyLocation: Boolean get() = fineLocation || coarseLocation

    companion object {
        fun read(context: Context): PermissionSnapshot {
            fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
            val sdk = Build.VERSION.SDK_INT
            return PermissionSnapshot(
                sdkInt = sdk,
                fineLocation = granted(Manifest.permission.ACCESS_FINE_LOCATION),
                coarseLocation = granted(Manifest.permission.ACCESS_COARSE_LOCATION),
                postNotifications = if (sdk >= Build.VERSION_CODES.TIRAMISU) granted(Manifest.permission.POST_NOTIFICATIONS) else true,
                notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled(),
                usbHost = context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST),
            )
        }

        /** Opens the system app-details page (used after "don't ask again"). */
        fun appSettingsIntent(context: Context): Intent =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/** Severity of a runtime note shown on the meter status line. */
enum class NoteLevel { INFO, CAUTION }

data class RuntimeNote(val text: String, val level: NoteLevel)

object RuntimePermissionPolicy {
    /** Android 13 (API 33): POST_NOTIFICATIONS became a runtime permission. */
    private const val API_POST_NOTIFICATIONS = 33

    /**
     * Permissions to ask in one system dialog. Fine and coarse are requested together
     * (required on API 31+). GNSS needs FINE: AndroidGnssSource reads GPS_PROVIDER, which
     * approximate location cannot use, so FINE stays requested while only coarse is held
     * (API 31+ then offers "precise" as an upgrade).
     * Nothing is requested that is not needed for local measurement (no background
     * location, no boot permission). A denial never blocks ECU/IMU logging.
     */
    fun permissionsToRequest(s: PermissionSnapshot): List<String> {
        val out = ArrayList<String>(3)
        if (!s.fineLocation) {
            out += Manifest.permission.ACCESS_FINE_LOCATION
            out += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (s.sdkInt >= API_POST_NOTIFICATIONS && !s.postNotifications) {
            out += Manifest.permission.POST_NOTIFICATIONS
        }
        return out
    }

    /**
     * Auto-prompt only from a user launch (launcher icon), never when the activity was
     * opened by USB attach: in the car that may be while driving, and a dialog must not
     * demand interaction then. Also only once per install; later requests are manual
     * (settings screen).
     */
    fun shouldAutoPrompt(s: PermissionSnapshot, launchedByUsbAttach: Boolean, alreadyAsked: Boolean): Boolean =
        !launchedByUsbAttach && !alreadyAsked && permissionsToRequest(s).isNotEmpty()

    /**
     * Short, user-facing consequences of the current state (empty when all is fine).
     *
     * [syntheticGnss]: the active mode records synthetic GNSS (MOCK), which never reads the
     * location provider, so a missing location permission does not stop it. The note then
     * says so (INFO) instead of claiming that no GNSS is recorded while the meter shows
     * synthetic GNSS being acquired (S3-C finding 4).
     */
    fun notes(s: PermissionSnapshot, syntheticGnss: Boolean = false): List<RuntimeNote> {
        val out = ArrayList<RuntimeNote>(4)
        when {
            !s.anyLocation && syntheticGnss ->
                out += RuntimeNote(tr("位置権限なし: 実測GNSSは記録不可（MOCKの合成GNSSは継続）"), NoteLevel.INFO)
            !s.fineLocation && syntheticGnss ->
                out += RuntimeNote(tr("位置: おおよそのみ→実測GNSSは記録不可（MOCKの合成GNSSは継続）"), NoteLevel.INFO)
            !s.anyLocation -> out += RuntimeNote(tr("位置権限なし: GNSS未記録（ECU/IMUは継続）"), NoteLevel.CAUTION)
            !s.fineLocation -> out += RuntimeNote(tr("位置: おおよそのみ→GNSS未記録（正確な位置の許可が必要）"), NoteLevel.CAUTION)
        }
        if (!s.postNotifications || !s.notificationsEnabled) {
            out += RuntimeNote(tr("通知オフ: 計測中表示が見えません（記録は継続）"), NoteLevel.INFO)
        }
        if (!s.usbHost) out += RuntimeNote(tr("USBホスト非対応端末: OpenPort接続不可"), NoteLevel.CAUTION)
        return out
    }
}
