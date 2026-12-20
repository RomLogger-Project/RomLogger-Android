package io.github.zawa356.romlogger.core.config.validation

import io.github.zawa356.romlogger.core.config.AcquisitionMode
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.profile.MeasurementProfileValidator
import io.github.zawa356.romlogger.core.config.profile.ValidationIssue
import io.github.zawa356.romlogger.core.config.profile.ValidationResult
import io.github.zawa356.romlogger.core.util.isUuid
import java.net.URI
import java.net.URISyntaxException

data class SettingsLimits(
    val retentionDays: IntRange = 1..365,
    val maxAckedBytes: LongRange = (16L * 1024 * 1024)..(64L * 1024 * 1024 * 1024),
    val minFreeBytesWarning: LongRange = 0L..(64L * 1024 * 1024 * 1024),
    val gnssHz: ClosedFloatingPointRange<Double> = 0.2..10.0,
    val imuHz: ClosedFloatingPointRange<Double> = 1.0..100.0,
    val maxUrlLength: Int = 2048,
    val maxVehicleNameLength: Int = 100,
)

/**
 * Validates [AppSettings] before they are stored or applied. Returns all reasons at once.
 * The token is not part of AppSettings and is not checked here.
 */
class SettingsValidator(
    private val limits: SettingsLimits = SettingsLimits(),
    /** Debug builds only: accept REAL_ECU_UNSUPPORTED (measured GNSS/IMU, ECU unsupported). */
    private val allowDeviceSensorMode: Boolean = false,
) {

    fun validate(s: AppSettings): ValidationResult {
        val out = ArrayList<ValidationIssue>()
        s.serverBaseUrl?.let { url -> serverUrlProblem(url)?.let { out += ValidationIssue(INVALID_SERVER_URL, "serverBaseUrl", it) } }
        if (s.deviceId != null && !isUuid(s.deviceId)) out += ValidationIssue(INVALID_UUID, "deviceId", "deviceId must be a lowercase UUID")
        if (s.vehicleId != null && !isUuid(s.vehicleId)) out += ValidationIssue(INVALID_UUID, "vehicleId", "vehicleId must be a lowercase UUID")
        s.vehicleDisplayName?.let { n ->
            if (n.isBlank() || n.length > limits.maxVehicleNameLength || n.any { it.isISOControl() }) {
                out += ValidationIssue(INVALID_NAME, "vehicleDisplayName", "vehicle name must be 1..${limits.maxVehicleNameLength} printable characters")
            }
        }
        if (s.ackedRetentionDays !in limits.retentionDays) {
            out += ValidationIssue(OUT_OF_RANGE, "ackedRetentionDays", "retention must be ${limits.retentionDays.first}..${limits.retentionDays.last} days")
        }
        if (s.maxAckedBytes !in limits.maxAckedBytes) {
            out += ValidationIssue(OUT_OF_RANGE, "maxAckedBytes", "maxAckedBytes must be ${limits.maxAckedBytes.first}..${limits.maxAckedBytes.last}")
        }
        if (s.minFreeBytesWarning !in limits.minFreeBytesWarning) {
            out += ValidationIssue(OUT_OF_RANGE, "minFreeBytesWarning", "minFreeBytesWarning out of range")
        }
        if (!s.gnssHz.isFinite() || s.gnssHz !in limits.gnssHz) out += ValidationIssue(OUT_OF_RANGE, "gnssHz", "gnssHz must be ${limits.gnssHz}")
        if (!s.imuHz.isFinite() || s.imuHz !in limits.imuHz) out += ValidationIssue(OUT_OF_RANGE, "imuHz", "imuHz must be ${limits.imuHz}")
        if (!MeasurementProfileValidator.PROFILE_ID_RE.matches(s.activeMeasurementProfileId)) {
            out += ValidationIssue(INVALID_ID, "activeMeasurementProfileId", "invalid profile id")
        }
        if (!MeasurementProfileValidator.PROFILE_ID_RE.matches(s.activeDisplayPresetId)) {
            out += ValidationIssue(INVALID_ID, "activeDisplayPresetId", "invalid preset id")
        }
        if (s.acquisitionMode != AcquisitionMode.MOCK &&
            !(allowDeviceSensorMode && s.acquisitionMode == AcquisitionMode.REAL_ECU_UNSUPPORTED)
        ) {
            out += ValidationIssue(UNSUPPORTED_MODE, "acquisitionMode", "only MOCK acquisition is accepted in this build")
        }
        return ValidationResult(out)
    }

    /** Returns null when [url] is an acceptable server base URL, otherwise the reason. */
    fun serverUrlProblem(url: String): String? {
        if (url.isEmpty() || url.length > limits.maxUrlLength) return "URL length must be 1..${limits.maxUrlLength}"
        if (url.any { it.isWhitespace() || it.isISOControl() }) return "URL must not contain whitespace or control characters"
        val uri = try { URI(url) } catch (_: URISyntaxException) { return "URL is malformed" }
        if (!uri.isAbsolute || uri.isOpaque) return "URL must be absolute"
        val scheme = uri.scheme.lowercase()
        if (uri.rawUserInfo != null) return "URL must not contain user info"
        if (uri.rawQuery != null) return "URL must not contain a query"
        if (uri.rawFragment != null) return "URL must not contain a fragment"
        val host = uri.host ?: return "URL must contain a host"
        if (uri.port != -1 && uri.port !in 1..65535) return "invalid port"
        val path = uri.rawPath.orEmpty()
        if (path.split('/').any { it == ".." || it == "." }) return "URL path must not contain dot segments"
        return when (scheme) {
            "https" -> null
            "http" -> if (isLoopback(host)) null else "http is only allowed for loopback hosts; use https"
            else -> "URL scheme must be https"
        }
    }

    private fun isLoopback(host: String): Boolean {
        val h = host.lowercase().removePrefix("[").removeSuffix("]")
        if (h == "localhost" || h == "::1" || h == "0:0:0:0:0:0:0:1") return true
        val parts = h.split('.')
        return parts.size == 4 && parts[0] == "127" && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true && p.length in 1..3 }
    }

    companion object {
        const val INVALID_SERVER_URL = "INVALID_SERVER_URL"
        const val INVALID_UUID = "INVALID_UUID"
        const val OUT_OF_RANGE = "OUT_OF_RANGE"
        const val INVALID_ID = "INVALID_ID"
        const val UNSUPPORTED_MODE = "UNSUPPORTED_MODE"
        const val INVALID_NAME = "INVALID_NAME"
    }
}
