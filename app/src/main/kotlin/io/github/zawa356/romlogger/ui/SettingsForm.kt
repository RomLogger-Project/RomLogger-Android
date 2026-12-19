package io.github.zawa356.romlogger.ui

import io.github.zawa356.romlogger.core.config.AppSettings

/** Raw text of the settings form (token is handled separately and never prefilled). */
data class SettingsFormInput(
    val serverBaseUrl: String,
    val deviceId: String,
    val vehicleId: String,
    val ackedRetentionDays: String,
    val displayPresetId: String,
    val measurementProfileId: String,
)

sealed class SettingsFormResult {
    data class Valid(val settings: AppSettings) : SettingsFormResult()
    data class Invalid(val errors: List<String>) : SettingsFormResult()
}

/** Pure validation of the settings form. Changes apply to future data only. */
object SettingsForm {
    private val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val HTTPS_BASE = Regex("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?/?")
    const val MAX_RETENTION_DAYS = 365
    const val MAX_TOKEN_LENGTH = 4096

    fun fromSettings(s: AppSettings) = SettingsFormInput(
        serverBaseUrl = s.serverBaseUrl ?: "",
        deviceId = s.deviceId ?: "",
        vehicleId = s.vehicleId ?: "",
        ackedRetentionDays = s.ackedRetentionDays.toString(),
        displayPresetId = s.activeDisplayPresetId,
        measurementProfileId = s.activeMeasurementProfileId,
    )

    fun validate(input: SettingsFormInput, base: AppSettings): SettingsFormResult {
        val errors = mutableListOf<String>()
        val url = input.serverBaseUrl.trim()
        if (url.isNotEmpty() && !HTTPS_BASE.matches(url)) {
            errors += "Server URL は https://ホスト[:ポート] の形式（パスなし・TLS必須）"
        }
        val device = input.deviceId.trim().lowercase()
        if (device.isNotEmpty() && !UUID.matches(device)) errors += "端末IDはUUID形式"
        val vehicle = input.vehicleId.trim().lowercase()
        if (vehicle.isNotEmpty() && !UUID.matches(vehicle)) errors += "車両IDはUUID形式"
        val days = input.ackedRetentionDays.trim().toIntOrNull()
        if (days == null || days !in 1..MAX_RETENTION_DAYS) errors += "ACK済み保持日数は1〜$MAX_RETENTION_DAYS"
        if (input.displayPresetId.isBlank()) errors += "表示プリセットを選択"
        if (input.measurementProfileId.isBlank()) errors += "計測プロファイルを選択"
        if (errors.isNotEmpty()) return SettingsFormResult.Invalid(errors)
        return SettingsFormResult.Valid(
            base.copy(
                serverBaseUrl = url.trimEnd('/').ifEmpty { null },
                deviceId = device.ifEmpty { null },
                vehicleId = vehicle.ifEmpty { null },
                ackedRetentionDays = days!!,
                activeDisplayPresetId = input.displayPresetId,
                activeMeasurementProfileId = input.measurementProfileId,
            ),
        )
    }

    /** Returns an error message, or null when the token text is acceptable. */
    fun tokenError(token: String): String? = when {
        token.isBlank() -> "トークンが空"
        token.length > MAX_TOKEN_LENGTH -> "トークンが長すぎる"
        token.any { it.isWhitespace() || it.isISOControl() } -> "トークンに空白・制御文字は使えない"
        else -> null
    }
}
