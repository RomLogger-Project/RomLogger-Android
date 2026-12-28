package io.github.zawa356.romlogger.core.config

import io.github.zawa356.romlogger.core.config.display.PressureUnit
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfile

/** Mutable app settings. Token is NOT part of this object (kept in protected storage). */
data class AppSettings(
    /** https://host[:port] base URL, or null when not configured (local-only logger). */
    val serverBaseUrl: String? = null,
    /** Server-issued UUIDs; null until provisioned. */
    val deviceId: String? = null,
    val vehicleId: String? = null,
    /** Vehicle name returned by pairing enrollment (display only; null for manual setup). */
    val vehicleDisplayName: String? = null,
    val ackedRetentionDays: Int = 7,
    val maxAckedBytes: Long = 512L * 1024 * 1024,
    val minFreeBytesWarning: Long = 200L * 1024 * 1024,
    val activeMeasurementProfileId: String = "standard",
    val activeDisplayPresetId: String = "standard",
    /** The last remote plan that worked; used by the next runs while its ID is [activeMeasurementProfileId]. See [RemoteItems]. */
    val remoteProfile: MeasurementProfile? = null,
    /** ECU items of measurement profile "selected" and, of those, the ones display preset "selected" shows. */
    val selectedEcuParameters: List<String> = emptyList(),
    val selectedDisplayParameters: List<String> = emptyList(),
    /** Look (WidgetStyle name) the user chose for an item of "selected"; others keep their usual look. */
    val selectedDisplayStyles: Map<String, String> = emptyMap(),
    /** For the meter only; recordings and uploads keep the unit of the definition. */
    val pressureUnit: PressureUnit = PressureUnit.KPA,
    /** MOCK by default; see [AcquisitionModePolicy] for where the device-sensor mode is allowed. */
    val acquisitionMode: AcquisitionMode = AcquisitionMode.MOCK,
    val gnssHz: Double = 1.0,
    val imuHz: Double = 20.0,
    /**
     * Which vehicle of this device these settings belong to; not stored. Settings read from one vehicle
     * are never saved to another one.
     */
    val vehicleSlot: String = "",
)

/**
 * MOCK: synthetic ECU/GNSS/IMU (default, the only mode in release builds).
 * REAL_ECU_UNSUPPORTED: Android GNSS/IMU are measured (source_kind=device_sensor) and the
 * ECU source is UNSUPPORTED: it opens no adapter and sends nothing to any USB device.
 */
enum class AcquisitionMode { MOCK, REAL_ECU_UNSUPPORTED }

/**
 * Which acquisition mode is actually used. The device-sensor mode is a debug/Lab aid
 * (S3-C C-6) until real GNSS/IMU are accepted for the product; builds that do not allow it
 * fall back to MOCK even if the mode was stored, so a release never reads real sensors
 * from a leftover setting.
 */
object AcquisitionModePolicy {
    fun effective(requested: AcquisitionMode, deviceSensorModeAllowed: Boolean): AcquisitionMode =
        if (requested == AcquisitionMode.REAL_ECU_UNSUPPORTED && !deviceSensorModeAllowed) AcquisitionMode.MOCK else requested

    /** True when GNSS comes from the synthetic source (location permission is not used). */
    fun syntheticGnss(mode: AcquisitionMode): Boolean = mode == AcquisitionMode.MOCK
}

/** Protected secret storage (Android Keystore-backed in :app, in-memory in tests). */
interface TokenStore {
    fun getToken(): String?
    fun setToken(token: String?)

    /**
     * Server origin (scheme://host[:port]) the token was entered for. A token is only ever
     * sent to this origin (see ConnectionScope); null means unbound (never sent by the app
     * wiring). Implementations clear it together with the token.
     */
    fun getTokenOrigin(): String? = null
    fun setTokenOrigin(origin: String?) {}

    /** Stores [token] bound to [origin]; null/empty either clears both. Persistent stores do this in one commit. */
    fun setTokenFor(token: String?, origin: String?) {
        if (token.isNullOrEmpty() || origin.isNullOrEmpty()) { setToken(null); setTokenOrigin(null); return }
        setToken(token); setTokenOrigin(origin)
    }

    /**
     * Token and the origin it is bound to, read as one consistent pair. Scope building must
     * use this, never getToken() followed by getTokenOrigin(): a concurrent re-provisioning
     * between the two calls would pair one server's token with another server's origin.
     * Persistent implementations override this under the same lock as their writes; this
     * default is only correct for single-threaded stores (tests).
     */
    fun getBoundToken(): BoundToken? = getToken()?.takeIf { it.isNotEmpty() }?.let { BoundToken(it, getTokenOrigin()) }
}

/** A token plus the server origin it was entered for (null = unbound). Never prints the token. */
class BoundToken(val token: String, val origin: String?) {
    override fun toString(): String = "BoundToken(origin=$origin)"
}

/**
 * A settings/token write did not reach persistent storage (e.g. SharedPreferences.commit()
 * returned false). Thrown by the persistent stores; callers must not report success.
 */
class StorageWriteException(message: String) : IllegalStateException(message)

/** Settings persistence (T06 implements with SharedPreferences). Changes apply to future data only. */
interface SettingsRepository {
    val settings: kotlinx.coroutines.flow.StateFlow<AppSettings>
    /** Throws [StorageWriteException] when the value could not be persisted; [settings] then keeps the old value. */
    fun update(transform: (AppSettings) -> AppSettings)
}
