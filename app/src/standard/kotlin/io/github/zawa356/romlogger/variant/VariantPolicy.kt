package io.github.zawa356.romlogger.variant

/**
 * Build-variant policy of the standard debug app (source set src/standard; S7: release uses src/product).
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

    /** S5 owner-enabled remote measurement test session may be offered (device UI only, one run, max 60 min). */
    const val REMOTE_TEST_SESSION_ALLOWED: Boolean = false

    /** Use the Server Wire v1.3 contract features (RomRaiderServer #147). */
    const val REMOTE_CONTRACT_M3: Boolean = false

    /**
     * S10 addendum: the owner may allow remote measurement changes once in the device settings; the
     * choice is stored (default OFF) and holds for later runs and process restarts until turned OFF.
     */
    const val REMOTE_PERSISTENT_PERMISSION_ALLOWED: Boolean = false
}
