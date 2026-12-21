package io.github.zawa356.romlogger.variant

/**
 * Build-variant policy of the standard app (debug and release; source set src/standard).
 * The fieldTest build type compiles src/fieldTest/.../VariantPolicy.kt instead.
 * Standard builds never contain the field vehicle path (S4-B, docs/vehicle/s4b-field-test-design.md).
 */
object VariantPolicy {
    /** Telemetry/status/remote sync and enrollment may use the configured Server. */
    const val SERVER_SYNC_ALLOWED: Boolean = true

    /** USB attach may auto-start a (MOCK/sensor) run when the user enabled it. */
    const val USB_AUTO_START_ALLOWED: Boolean = true

    /** This APK contains the S4-B field vehicle test path. Always false here. */
    const val FIELD_VEHICLE_PATH: Boolean = false
}
