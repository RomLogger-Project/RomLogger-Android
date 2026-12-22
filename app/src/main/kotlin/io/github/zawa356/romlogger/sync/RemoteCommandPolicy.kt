package io.github.zawa356.romlogger.sync

/**
 * Product wiring of Server-driven commands (S4-A3, Issue #36). Code constants only: no
 * setting and no remote command can change them. (S10: the product builds have a separate stored
 * owner permission, `VariantPolicy.REMOTE_PERSISTENT_PERMISSION_ALLOWED` + `RuntimePrefs`.)
 *
 * - [CLAIM_RECONCILE_ENABLED]: device-side stop switch for `commands/claim`, `reconcile` and
 *   command reports. OFF: RomRaiderServer production keeps `ROMLOGGER_ENABLE_COMMAND_CLAIM`
 *   false, so nothing is lost, and the device never polls for commands before real-vehicle
 *   acceptance. Status reports (`/status`) and telemetry are unaffected.
 * - Remote measurement plan / display preset changes stay OFF regardless
 *   (`RemoteConfigFlags.PRODUCTION`; the apply handler is wired disabled). They are exercised
 *   only by isolated synthetic tests in `:core` against a disposable Server.
 */
object RemoteCommandPolicy {
    const val CLAIM_RECONCILE_ENABLED: Boolean = false

    /**
     * S5: this build may offer the owner-enabled remote measurement test session
     * (`RemoteTestSession`: device UI only, one run, time limited, never from the Server).
     * false in standard debug/release. The integrated Field Test candidate is the only build
     * meant to set it true (S4-B integration, docs/progress/S5-remote-plan-integration.md).
     * While false, claim/reconcile/apply stay off exactly as before.
     */
    const val REMOTE_TEST_SESSION_ALLOWED: Boolean = false

    /**
     * S5: Server contract extensions (#144 #145 #146). LEGACY (= Server main dc82937 wire)
     * until the Server's confirmed contract SHA is recorded in the S5 ledger.
     */
    val CONTRACT_FEATURES = io.github.zawa356.romlogger.core.remote.RemoteContractFeatures.LEGACY
}
