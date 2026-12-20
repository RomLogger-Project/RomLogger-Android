package io.github.zawa356.romlogger.core.config

/** Mutable app settings. Token is NOT part of this object (kept in protected storage). */
data class AppSettings(
    /** https://host[:port] base URL, or null when not configured (local-only logger). */
    val serverBaseUrl: String? = null,
    /** Server-issued UUIDs; null until provisioned. */
    val deviceId: String? = null,
    val vehicleId: String? = null,
    val ackedRetentionDays: Int = 7,
    val maxAckedBytes: Long = 512L * 1024 * 1024,
    val minFreeBytesWarning: Long = 200L * 1024 * 1024,
    val activeMeasurementProfileId: String = "standard",
    val activeDisplayPresetId: String = "standard",
    /** Mock sources are the only acquisition mode until real hardware is accepted. */
    val acquisitionMode: AcquisitionMode = AcquisitionMode.MOCK,
    val gnssHz: Double = 1.0,
    val imuHz: Double = 20.0,
)

enum class AcquisitionMode { MOCK, REAL_ECU_UNSUPPORTED }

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
}

/** Settings persistence (T06 implements with SharedPreferences). Changes apply to future data only. */
interface SettingsRepository {
    val settings: kotlinx.coroutines.flow.StateFlow<AppSettings>
    fun update(transform: (AppSettings) -> AppSettings)
}
