package io.github.zawa356.romlogger.variant

/**
 * Build-variant policy of the product: build types release (S7) and daily (S6 candidate), source
 * set src/product. The normal MainActivity/meter is the launcher; the read-only ECU path lives in
 * src/product (DailyVehicleFeature). Rationale per constant (docs/progress/S6-C-wiring.md):
 *
 * - SERVER_SYNC_ALLOWED: daily use records to the owner's enrolled Server (no Server is
 *   preconfigured; local recording works without enrollment). GNSS upload stays default OFF.
 * - USB_AUTO_START_ALLOWED: the X10 attach -> start flow exists, but the user switch defaults
 *   OFF in this build (RuntimePrefs, BuildConfig.DAILY_VEHICLE) until the in-car acceptance;
 *   an attach start opens the vehicle only when the switch is ON and the safety
 *   acknowledgement is given (DailyVehicleAccess).
 * - FIELD_VEHICLE_PATH: the APK contains the read-only vehicle open path (identify, accepted
 *   firmware, pin 16 window, SSM allowlist, one link).
 * - REMOTE_TEST_SESSION_ALLOWED / REMOTE_CONTRACT_M3: remote measurement changes (Server #147
 *   M3) are offered, but only inside the owner's on-device remote session (one run, time
 *   limited, never enabled from the Server); local stop and OFF take priority.
 */
object VariantPolicy {
    const val SERVER_SYNC_ALLOWED: Boolean = true
    const val USB_AUTO_START_ALLOWED: Boolean = true
    const val FIELD_VEHICLE_PATH: Boolean = true
    const val REMOTE_TEST_SESSION_ALLOWED: Boolean = true
    const val REMOTE_CONTRACT_M3: Boolean = true
}
