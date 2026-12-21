package io.github.zawa356.romlogger.variant

/**
 * Build-variant policy of the S4-B field vehicle test candidate (build type fieldTest only).
 *
 * - No Server: the field candidate records locally only (production connection is a
 *   separate, unapproved gate). connectionScope() is always null, so no telemetry, status,
 *   remote command or enrollment request leaves the device.
 * - No USB auto-start: a vehicle read starts only from FieldTestActivity after the owner's
 *   explicit per-session confirmation (docs/vehicle/s4b-field-test-design.md).
 */
object VariantPolicy {
    const val SERVER_SYNC_ALLOWED: Boolean = false
    const val USB_AUTO_START_ALLOWED: Boolean = false
    const val FIELD_VEHICLE_PATH: Boolean = true
}
