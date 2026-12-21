package io.github.zawa356.romlogger.core.vehicle

import java.io.IOException

/**
 * Build-time gate in front of every real-hardware ECU transport (S4-A1).
 *
 * The only gate production code can obtain is [build], whose state is the compile-time
 * constant [BUILD_ENABLED]. It is **false** in Sprint 4-A: no debug or release APK built
 * from this source opens a USB transport towards the ECU. There is deliberately no
 * setter, no constructor reachable from other modules, and nothing reads SharedPreferences,
 * remote configuration, intent extras or environment variables here. Turning live
 * transmission on needs an explicit owner approval, a source change of [BUILD_ENABLED] and
 * a dedicated build (docs/progress/S4-A1-ecu-path.md §2).
 *
 * Even with an open gate the transport keeps every other guard: the read-only SSM
 * allowlist (checked twice), timeouts and fail-stop, and the S3 pin 16 "no vehicle
 * connected" check in [io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession].
 * A vehicle-connected open path does not exist yet (S4-B).
 */
class LiveEcuGate private constructor(
    /** True only when live ECU transport may be opened. */
    val isOpen: Boolean,
    /** Why the gate is in this state (shown to the user / in source state; no secrets). */
    val reason: String,
) {
    override fun toString(): String = "LiveEcuGate(isOpen=$isOpen)"

    companion object {
        /** Sprint 4-A: false. Changing it requires owner approval and a dedicated build. */
        const val BUILD_ENABLED: Boolean = false

        const val REASON_CLOSED =
            "実車ECU送信はこのビルドで無効です（LiveEcuGate=false、オーナー承認と専用ビルドが必要） " +
                "(live ECU transmission is disabled in this build; no USB I/O is performed)"
        private const val REASON_OPEN = "live ECU transport enabled at build time"
        private const val REASON_SYNTHETIC = "synthetic test gate (core unit tests only; fake USB I/O)"

        /** The gate of this build. */
        val build: LiveEcuGate = LiveEcuGate(BUILD_ENABLED, if (BUILD_ENABLED) REASON_OPEN else REASON_CLOSED)

        /**
         * An open gate for core unit tests that drive the path with a fake [io.github.zawa356
         * .romlogger.core.vehicle.openport.UsbBulkIo]. `internal`: other modules (the app)
         * cannot call it; a test scans the sources so production code in core does not either.
         */
        internal fun openForSyntheticTest(): LiveEcuGate = LiveEcuGate(true, REASON_SYNTHETIC)
    }
}

/**
 * Opening a real-hardware ECU transport was refused for a safety reason (closed gate,
 * vehicle voltage on pin 16 while only adapter-only opening exists, unreadable safety
 * state). Not retryable: the source stops instead of reconnecting, and no ECU value is
 * produced.
 */
class VehicleSafetyRefusedException(message: String) : IOException(message)
