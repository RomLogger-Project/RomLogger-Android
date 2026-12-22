package io.github.zawa356.romlogger.variant

/**
 * Build-variant policy of the S4-B integrated field vehicle test candidate (build type fieldTest only).
 *
 * - Server: used only after the owner enrolls a Server on the device at acceptance time (no
 *   Server is preconfigured). Remote measurement changes additionally need the owner's
 *   on-device remote test session (one run, max 60 min); the Server cannot enable them.
 * - No USB auto-start: a vehicle read starts only from FieldTestActivity after the owner's
 *   explicit per-session confirmation (docs/vehicle/s4b-field-test-design.md).
 */
object VariantPolicy {
    const val SERVER_SYNC_ALLOWED: Boolean = true
    const val USB_AUTO_START_ALLOWED: Boolean = false
    const val FIELD_VEHICLE_PATH: Boolean = true

    /** S5 owner-enabled remote measurement test session may be offered (device UI only, one run, max 60 min). */
    const val REMOTE_TEST_SESSION_ALLOWED: Boolean = true

    /** Use the Server Wire v1.3 contract features (RomRaiderServer #147). */
    const val REMOTE_CONTRACT_M3: Boolean = true

    /** S10: the stored permission of the product builds is not offered here (per-run session only). */
    const val REMOTE_PERSISTENT_PERMISSION_ALLOWED: Boolean = false
}
