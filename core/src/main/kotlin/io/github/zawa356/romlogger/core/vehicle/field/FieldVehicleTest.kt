package io.github.zawa356.romlogger.core.vehicle.field

import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.VehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.adapter.AllowlistedSsmTransport
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortTimeouts
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * S4-B field vehicle test path (docs/vehicle/s4b-field-test-design.md).
 *
 * Only the fieldTest build type of the app references this package (CI
 * check-field-gate.sh). Standard debug/release keep the LiveEcuGate build constant false and
 * never construct anything here. Nothing in this package reads persisted settings, intents,
 * remote configuration or environment variables: an authorization exists only in memory,
 * after the owner confirmed the checklist on screen, for one session.
 */
object FieldVehicleLimits {
    /** Pin 16 (vehicle battery) window for the vehicle path: below = weak battery / not a car, above = charging fault. */
    const val MIN_VEHICLE_MV = 11_000
    const val MAX_VEHICLE_MV = 15_500

    /** First field acceptance: the owner picks 1..2 parameters verified against their definition. */
    const val MAX_PARAMETERS = 2

    /** Conservative poll rate for the first acceptance. */
    const val TARGET_HZ = 2.0

    /** An armed authorization must be used (open) within this time, otherwise it expires. */
    const val ARM_TTL_MS = 120_000L

    /**
     * Remote switch hand-over: the new source waits at most this long for the previous source's
     * link (adapter cleanup + USB close) to be closed before it may open the adapter.
     */
    const val LINK_HANDOVER_MS = 5_000L

    /**
     * Adapter firmware text from `ari` (e.g. "main code version : 1.17.4877"). Only the
     * OpenPort 2.0 1.x firmware line seen on both owner adapters (1.15.4340 genuine,
     * 1.17.4877 clone) is accepted; anything else fails closed.
     */
    val FIRMWARE_PATTERN = Regex("""^main code version\s*:\s*1\.\d{1,3}\.\d{1,6}$""")

    fun isAcceptedFirmware(firmware: String?): Boolean = firmware != null && FIRMWARE_PATTERN.matches(firmware.trim())

    fun isVehicleVoltage(mv: Int?): Boolean = mv != null && mv in MIN_VEHICLE_MV..MAX_VEHICLE_MV
}

/** What the owner confirmed on screen for one session. All must be true. */
data class FieldConfirmation(
    val stationaryParked: Boolean,
    val ownerPresent: Boolean,
    val noOtherDiagnosticTool: Boolean,
    /** Firmware text shown by the adapter check and confirmed by the owner. */
    val confirmedFirmware: String?,
    /** Definition parameter IDs (SSM protocol), 1..[FieldVehicleLimits.MAX_PARAMETERS]. */
    val parameterIds: List<String>,
    /** Fingerprint of the definition file the parameters were bound from. */
    val definitionFingerprint: String?,
)

/**
 * One-time permission to open the vehicle K-line once. Created only by [FieldTestArming.arm].
 * [claimOpen] succeeds a single time, before [expiresAtMs], and never after [revoke]: a
 * reconnect attempt of the source therefore fails closed instead of re-opening the link.
 */
class FieldVehicleAuthorization internal constructor(
    val sessionId: String,
    val parameterIds: List<String>,
    val confirmedFirmware: String,
    val expiresAtMs: Long,
    /**
     * At most one open adapter link: held from USB open until the transport is closed. Owned by
     * [FieldTestArming], so it is shared by every authorization it issues: a restart right after
     * a stop also waits for the previous session's close.
     */
    internal val link: Semaphore,
) : VehicleOpenAuthorization {
    private val used = AtomicBoolean(false)
    @Volatile private var revoked = false

    override val isRevoked: Boolean get() = revoked

    /** Consumes the authorization; returns a refusal reason, or null when the open may proceed. */
    fun claimOpen(nowMs: Long): String? {
        if (revoked) return "field authorization revoked (stop/detach/error)"
        if (nowMs > expiresAtMs) return "field authorization expired; confirm again"
        if (!used.compareAndSet(false, true)) return "field authorization already used; no automatic reconnect"
        return null
    }

    fun revoke() { revoked = true }

    /**
     * S5 remote switch inside this session: one extra open for exactly one new factory (the
     * source built for the new profile). The old source's reconnect has no ticket and stays
     * refused, so a lost link is still never re-opened automatically.
     *
     * The ticket starts inactive. The caller activates it only when the old source is stopped
     * by the switch itself while its link is still healthy ([ReopenTicket.confirmPreviousLinkHealthy]);
     * a ticket for a link that already failed is never activated and the reopen is refused.
     */
    fun grantReopen(): ReopenTicket? = if (revoked || !used.get()) null else ReopenTicket(this)

    internal fun claimReopen(ticket: ReopenTicket): String? {
        if (revoked) return "field authorization revoked (stop/detach/error)"
        if (ticket.owner !== this) return "reopen ticket of another session"
        if (!ticket.isActive) return "previous link was not healthy when switching; no automatic reconnect"
        if (!ticket.use()) return "reopen ticket already used; no automatic reconnect"
        return null
    }

    override fun toString(): String = "FieldVehicleAuthorization(session=$sessionId, params=${parameterIds.size})"
}

/** Single-use permission to re-open the K-line once after an owner-enabled remote profile switch. */
class ReopenTicket internal constructor(internal val owner: FieldVehicleAuthorization) {
    private val used = AtomicBoolean(false)
    @Volatile private var active = false
    internal val isActive: Boolean get() = active
    internal fun use(): Boolean = used.compareAndSet(false, true)

    /** Called when the previous source was stopped by the switch while it was still reading (RUNNING). */
    fun confirmPreviousLinkHealthy() { active = true }
}

/**
 * In-memory arming state for the field vehicle test. Never persisted: a process restart
 * always starts [State.DISARMED]. One session at a time.
 */
class FieldTestArming(private val clock: Clock, private val newId: () -> String) {
    enum class State { DISARMED, ACTIVE }

    sealed interface ArmResult {
        class Armed(val authorization: FieldVehicleAuthorization) : ArmResult
        class Refused(val reasons: List<String>) : ArmResult
    }

    @Volatile var state: State = State.DISARMED
        private set
    @Volatile var current: FieldVehicleAuthorization? = null
        private set

    /** Adapter link lock shared by all authorizations of this arming (see [FieldVehicleAuthorization.link]). */
    private val link = Semaphore(1)

    /** Checks [c] and, if everything holds, returns a fresh single-use authorization (state ACTIVE). */
    @Synchronized
    fun arm(c: FieldConfirmation): ArmResult {
        val reasons = refusalReasons(c)
        if (reasons.isNotEmpty()) return ArmResult.Refused(reasons)
        val auth = FieldVehicleAuthorization(
            newId(), c.parameterIds.distinct(), c.confirmedFirmware!!.trim(), clock.nowMs() + FieldVehicleLimits.ARM_TTL_MS, link)
        current = auth
        state = State.ACTIVE
        return ArmResult.Armed(auth)
    }

    fun refusalReasons(c: FieldConfirmation): List<String> {
        val r = ArrayList<String>()
        if (state == State.ACTIVE) r += "a field session is already active"
        if (!c.stationaryParked) r += "not confirmed: vehicle stationary / parking brake"
        if (!c.ownerPresent) r += "not confirmed: owner present"
        if (!c.noOtherDiagnosticTool) r += "not confirmed: no other diagnostic tool connected"
        if (!FieldVehicleLimits.isAcceptedFirmware(c.confirmedFirmware)) r += "adapter firmware not confirmed or not accepted"
        val ids = c.parameterIds.distinct()
        if (ids.isEmpty() || ids.size > FieldVehicleLimits.MAX_PARAMETERS) r += "select 1..${FieldVehicleLimits.MAX_PARAMETERS} parameters"
        if (c.definitionFingerprint.isNullOrBlank()) r += "no definition file loaded"
        return r
    }

    /** Stop / detach / error / screen closed: revokes the authorization and returns to DISARMED. Idempotent. */
    @Synchronized
    fun disarm() {
        current?.revoke()
        current = null
        state = State.DISARMED
    }
}

/**
 * Vehicle-connected OpenPort opening for one field session:
 * authorization claim (single use, not expired, not revoked) -> [openUsb] -> identify ->
 * firmware must equal the confirmed one -> [OpenPortSession.openSsmTransportForVehicle]
 * (pin 16 must be inside the vehicle window) -> read-only allowlist.
 *
 * Every refusal is a [VehicleSafetyRefusedException], so [io.github.zawa356.romlogger.core
 * .vehicle.SsmEcuSource] stops instead of retrying. Because the claim is single use, any
 * second [open] (the source's reconnect after a lost link, failed init or polling error) is
 * refused **before** USB is touched: no automatic reconnect sends to the vehicle.
 */
class FieldVehicleTransportFactory(
    private val authorization: FieldVehicleAuthorization,
    private val clock: Clock,
    private val timeouts: OpenPortTimeouts = OpenPortTimeouts(),
    /** Null for the session's first open; a ticket for the one re-open after a remote switch. */
    private val reopenTicket: ReopenTicket? = null,
    private val handoverMs: Long = FieldVehicleLimits.LINK_HANDOVER_MS,
    private val openUsb: () -> UsbBulkIo,
) : VehicleTransportFactory {
    /** Last session's diagnostics (firmware, pin 16, failed step) for the field screen. */
    @Volatile var lastFirmware: String? = null
        private set
    @Volatile var lastMillivolts: Int? = null
        private set
    @Volatile var lastFailedStep: String? = null
        private set

    override fun open(): VehicleTransport {
        val refusal = if (reopenTicket == null) authorization.claimOpen(clock.nowMs()) else authorization.claimReopen(reopenTicket)
        refusal?.let { throw VehicleSafetyRefusedException(it) }
        // Remote switch: the old source's close runs asynchronously after its cancel. Never let two
        // links talk to the same adapter: wait until the previous transport is closed.
        val gotLink = try {
            authorization.link.tryAcquire(handoverMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (!gotLink) {
            lastFailedStep = "link_handover"
            throw VehicleSafetyRefusedException("previous adapter link did not close in time")
        }
        val released = AtomicBoolean(false)
        val releaseLink = { if (released.compareAndSet(false, true)) authorization.link.release() }
        val io = try {
            openUsb()
        } catch (e: Exception) {
            releaseLink()
            // Missing device / no permission: still final for this authorization (no retry loop).
            throw VehicleSafetyRefusedException("adapter could not be opened: ${e.javaClass.simpleName}")
        }
        val session = OpenPortSession(io, clock, timeouts, applyTiming = false)
        try {
            val id = session.identify()
            lastFirmware = id.firmware
            lastMillivolts = id.batteryMillivolts
            if (!FieldVehicleLimits.isAcceptedFirmware(id.firmware) || id.firmware.trim() != authorization.confirmedFirmware) {
                throw VehicleSafetyRefusedException("adapter firmware differs from the confirmed adapter")
            }
            if (authorization.isRevoked) throw VehicleSafetyRefusedException("field authorization revoked")
            return LinkReleasingTransport(AllowlistedSsmTransport(session.openSsmTransportForVehicle(authorization)), releaseLink)
        } catch (e: Exception) {
            lastFailedStep = session.failedStep
            try { session.close() } finally { releaseLink() }
            if (e is VehicleSafetyRefusedException) throw e
            // Any failure while opening (timeout, out of sync, unplug, pin 16 unreadable or out
            // of range) ends this authorization: report it as a safety refusal, never retried.
            throw VehicleSafetyRefusedException("OpenPort vehicle open failed (${session.failedStep ?: e.javaClass.simpleName})")
        }
    }
}

/** Releases the session's adapter link once the wrapped transport (adapter cleanup + USB) is closed. */
private class LinkReleasingTransport(private val inner: VehicleTransport, private val release: () -> Unit) : VehicleTransport by inner {
    override fun close() {
        try { inner.close() } finally { release() }
    }
}
