package io.github.zawa356.romlogger.data

import android.content.Context
import android.content.SharedPreferences
import io.github.zawa356.romlogger.core.config.display.PressureUnit
import io.github.zawa356.romlogger.core.config.AcquisitionMode
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.SettingsRepository
import io.github.zawa356.romlogger.core.config.StorageWriteException
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfileJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [SettingsRepository] on private SharedPreferences (plain keys, no secrets: the token
 * lives in [KeystoreTokenStore]). Unknown/corrupt stored values fall back to defaults.
 * Validation of URLs/IDs is the caller's (T07 config validation) responsibility.
 */
class SharedPrefsSettingsRepository internal constructor(
    private val prefs: SharedPreferences,
    /** Shown until the user (or a remote request) has chosen a display. */
    private val defaultDisplayPresetId: String = AppSettings().activeDisplayPresetId,
) : SettingsRepository {
    constructor(context: Context, prefsName: String = PREFS_NAME, defaultDisplayPresetId: String = AppSettings().activeDisplayPresetId) :
        this(context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE), defaultDisplayPresetId)

    private val _settings = MutableStateFlow(read(prefs, defaultDisplayPresetId))
    override val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    @Synchronized
    override fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        if (next == _settings.value) return
        // Publish only what reached disk: a failed commit leaves the previous settings live.
        if (!write(prefs, next)) throw StorageWriteException("settings commit failed")
        _settings.value = next
    }

    companion object {
        const val PREFS_NAME = "romlogger_settings"
        private const val K_SERVER = "server_base_url"
        private const val K_DEVICE = "device_id"
        private const val K_VEHICLE = "vehicle_id"
        private const val K_VEHICLE_NAME = "vehicle_display_name"
        private const val K_RETENTION = "acked_retention_days"
        private const val K_MAX_ACKED = "max_acked_bytes"
        private const val K_MIN_FREE = "min_free_bytes_warning"
        private const val K_PROFILE = "active_measurement_profile_id"
        private const val K_PRESET = "active_display_preset_id"
        private const val K_REMOTE_PROFILE = "remote_measurement_profile"
        private const val K_SELECTED_ECU = "selected_ecu_parameters"
        private const val K_SELECTED_DISPLAY = "selected_display_parameters"
        private const val K_SELECTED_STYLES = "selected_display_styles"
        private const val K_PRESSURE = "pressure_unit"
        private const val K_MODE = "acquisition_mode"
        private const val K_GNSS_HZ = "gnss_hz"
        private const val K_IMU_HZ = "imu_hz"

        internal fun read(p: SharedPreferences, defaultDisplayPresetId: String = AppSettings().activeDisplayPresetId): AppSettings {
            val d = AppSettings()
            return AppSettings(
                serverBaseUrl = p.getString(K_SERVER, d.serverBaseUrl),
                deviceId = p.getString(K_DEVICE, d.deviceId),
                vehicleId = p.getString(K_VEHICLE, d.vehicleId),
                vehicleDisplayName = p.getString(K_VEHICLE_NAME, d.vehicleDisplayName),
                ackedRetentionDays = p.safeInt(K_RETENTION, d.ackedRetentionDays),
                maxAckedBytes = p.safeLong(K_MAX_ACKED, d.maxAckedBytes),
                minFreeBytesWarning = p.safeLong(K_MIN_FREE, d.minFreeBytesWarning),
                activeMeasurementProfileId = p.getString(K_PROFILE, null) ?: d.activeMeasurementProfileId,
                activeDisplayPresetId = p.getString(K_PRESET, null) ?: defaultDisplayPresetId,
                remoteProfile = p.getString(K_REMOTE_PROFILE, null)?.let { runCatching { MeasurementProfileJson.decode(it) }.getOrNull() },
                selectedEcuParameters = p.idList(K_SELECTED_ECU),
                selectedDisplayParameters = p.idList(K_SELECTED_DISPLAY),
                selectedDisplayStyles = p.idList(K_SELECTED_STYLES).mapNotNull { line ->
                    line.split('\t').takeIf { it.size == 2 }?.let { it[0] to it[1] }
                }.toMap(),
                pressureUnit = PressureUnit.parse(p.getString(K_PRESSURE, null)),
                acquisitionMode = p.getString(K_MODE, null)
                    ?.let { name -> AcquisitionMode.entries.firstOrNull { it.name == name } }
                    ?: d.acquisitionMode,
                gnssHz = p.safeDouble(K_GNSS_HZ, d.gnssHz),
                imuHz = p.safeDouble(K_IMU_HZ, d.imuHz),
            )
        }

        internal fun write(p: SharedPreferences, s: AppSettings): Boolean {
            // commit(): settings changes are rare and must survive an immediate process kill.
            return p.edit()
                .putString(K_SERVER, s.serverBaseUrl)
                .putString(K_DEVICE, s.deviceId)
                .putString(K_VEHICLE, s.vehicleId)
                .putString(K_VEHICLE_NAME, s.vehicleDisplayName)
                .putInt(K_RETENTION, s.ackedRetentionDays)
                .putLong(K_MAX_ACKED, s.maxAckedBytes)
                .putLong(K_MIN_FREE, s.minFreeBytesWarning)
                .putString(K_PROFILE, s.activeMeasurementProfileId)
                .putString(K_PRESET, s.activeDisplayPresetId)
                .putString(K_REMOTE_PROFILE, s.remoteProfile?.let(MeasurementProfileJson::encode))
                .putString(K_SELECTED_ECU, s.selectedEcuParameters.joinToString("\n"))
                .putString(K_SELECTED_DISPLAY, s.selectedDisplayParameters.joinToString("\n"))
                .putString(K_SELECTED_STYLES, s.selectedDisplayStyles.entries.joinToString("\n") { "${it.key}\t${it.value}" })
                .putString(K_PRESSURE, s.pressureUnit.name)
                .putString(K_MODE, s.acquisitionMode.name)
                .putString(K_GNSS_HZ, s.gnssHz.toString())
                .putString(K_IMU_HZ, s.imuHz.toString())
                .commit()
        }

        private fun SharedPreferences.idList(k: String): List<String> =
            getString(k, null).orEmpty().split('\n').filter { it.isNotEmpty() }.distinct()
        private fun SharedPreferences.safeInt(k: String, def: Int) =
            try { getInt(k, def) } catch (e: ClassCastException) { def }
        private fun SharedPreferences.safeLong(k: String, def: Long) =
            try { getLong(k, def) } catch (e: ClassCastException) { def }
        private fun SharedPreferences.safeDouble(k: String, def: Double): Double =
            try { getString(k, null)?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: def } catch (e: ClassCastException) { def }
    }
}
