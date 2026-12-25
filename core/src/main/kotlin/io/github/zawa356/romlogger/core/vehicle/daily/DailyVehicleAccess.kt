package io.github.zawa356.romlogger.core.vehicle.daily

import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.util.Clock
import io.github.zawa356.romlogger.core.vehicle.VehicleSafetyRefusedException
import io.github.zawa356.romlogger.core.vehicle.VehicleTransport
import io.github.zawa356.romlogger.core.vehicle.VehicleTransportFactory
import io.github.zawa356.romlogger.core.vehicle.adapter.AllowlistedSsmTransport
import io.github.zawa356.romlogger.core.vehicle.field.FieldVehicleLimits
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortSession
import io.github.zawa356.romlogger.core.vehicle.openport.OpenPortTimeouts
import io.github.zawa356.romlogger.core.vehicle.openport.UsbBulkIo
import io.github.zawa356.romlogger.core.vehicle.openport.VehicleOpenAuthorization
import java.io.IOException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * S6 daily product candidate: read-only vehicle access of the normal logger (build type
 * `daily`, docs/progress/S6-C-wiring.md). Same open path as the S4-B field test (identify ->
 * accepted firmware -> pin 16 vehicle window -> SSM allowlist, one adapter link at a time),
 * but the owner acknowledges the conditions once (persisted, versioned) instead of a per-session
 * checklist, and one run may reconnect a bounded number of times.
 *
 * Nothing here reads intents, Server data or environment variables. A run authorization exists
 * only in memory and only after a start the owner made (manual) or allowed (USB auto-start
 * switch + acknowledgement).
 */
object DailyVehicleLimits {
    /** Bump when the wording/conditions of the owner acknowledgement change: everyone re-acknowledges. */
    const val SAFETY_ACK_VERSION = 1

    /** Consecutive reconnects allowed after a lost link (then the ECU source stops in ERROR). */
    const val MAX_CONSECUTIVE_RECONNECTS = 3

    /**
     * Quick reconnects per run, even with stable periods in between: the absolute cap of a manual run.
     * An automatic run continues at [STANDBY_RETRY_MS] (bounded by [MAX_STANDBY_RETRIES] without a stable link).
     */
    const val MAX_RECONNECTS_PER_RUN = 10

    /** Back-off before the 1st/2nd/3rd consecutive reconnect. */
    val RECONNECT_BACKOFF_MS: List<Long> = listOf(2_000L, 5_000L, 10_000L)

    /** A link that stayed open at least this long resets the consecutive reconnect count. */
    const val STABLE_LINK_MS = 60_000L

    /**
     * S10: standby of an automatically started run (USB attach / process restart). The adapter is often
     * attached before the ECU has power (ACC on, engine not started yet) and may stay attached while the
     * engine is off. After the quick reconnects the link is tried again at this slow pace, at most
     * [MAX_STANDBY_RETRIES] times (about 30 min) until a link was stable again. Manual runs: no standby.
     */
    const val STANDBY_RETRY_MS = 30_000L
    const val MAX_STANDBY_RETRIES = 60

    /** S10: pace of looking for a detached adapter in the USB device list (nothing is opened or sent). */
    const val ADAPTER_ABSENT_POLL_MS = 2_000L

    /** Remote switch hand-over: the new link waits at most this long for the old one to close. */
    const val LINK_HANDOVER_MS = FieldVehicleLimits.LINK_HANDOVER_MS
}

/** Why a run is being started (decides whether the vehicle may be opened without the owner's tap). */
enum class RunStartTrigger {
    /** Start button in the app. */
    MANUAL,
    /** USB attach auto-start (needs the user's auto-start switch). */
    USB_ATTACH,
    /** The owner asked for it through the Server; the permission for remote changes was checked before. */
    REMOTE_REQUEST,
    /** Service restarted by the system after process death (treated like an automatic start). */
    PROCESS_RESTART,
}

/** Storage of the acknowledged version (app: SharedPreferences, commit()). */
interface SafetyAckStore {
    fun readAcknowledgedVersion(): Int?
    /** Durable write; null clears. Returns false when it was not stored. */
    fun writeAcknowledgedVersion(version: Int?): Boolean
}

class InMemorySafetyAckStore(private var version: Int? = null) : SafetyAckStore {
    override fun readAcknowledgedVersion(): Int? = version
    override fun writeAcknowledgedVersion(version: Int?): Boolean { this.version = version; return true }
}

/** Owner's one-time acknowledgement of the read-only vehicle use conditions. */
class DailySafetyAcknowledgement(
    private val store: SafetyAckStore,
    val currentVersion: Int = DailyVehicleLimits.SAFETY_ACK_VERSION,
) {
    /** True only for the current version (an older acknowledgement does not count). */
    val isAcknowledged: Boolean get() = runCatching { store.readAcknowledgedVersion() }.getOrNull() == currentVersion

    /** Returns false when the acknowledgement could not be stored (then it is not in effect). */
    fun set(acknowledged: Boolean): Boolean =
        runCatching { store.writeAcknowledgedVersion(if (acknowledged) currentVersion else null) }.getOrDefault(false)
}

/**
 * Permission for one run to open the vehicle K-line: the first open, a bounded number of
 * reconnects ([DailyVehicleLimits]) and one open per approved remote switch ([grantSwitch]).
 * Revoked on stop, detach, run end or a new run; a revoked authorization never opens again
 * and its open transport sends nothing more ([isRevoked], checked by OpenPortSession).
 */
class DailyRunAuthorization internal constructor(
    val runToken: String,
    val trigger: RunStartTrigger,
    private val clock: Clock,
    /** At most one open adapter link (shared by every run of one [DailyVehicleAccess]). */
    internal val link: Semaphore,
    private val maxConsecutive: Int = DailyVehicleLimits.MAX_CONSECUTIVE_RECONNECTS,
    private val maxPerRun: Int = DailyVehicleLimits.MAX_RECONNECTS_PER_RUN,
    private val stableLinkMs: Long = DailyVehicleLimits.STABLE_LINK_MS,
) : VehicleOpenAuthorization {
    @Volatile private var revoked = false
    private var initialUsed = false
    /** The factory (link generation) that may reconnect; older factories are refused. */
    private var activeGeneration = 0L
    private val generations = AtomicLong(0)
    private var consecutive = 0
    private var total = 0
    private var standbyRetries = 0
    /** S13: the link of a remote switch may be replaced once by the previous configuration. */
    private var restoreLeft = false
    private var lastLinkOpenMs: Long? = null
    private var lastLinkDurationMs: Long = 0
    /** Firmware of the adapter seen at the run's first open; later opens must match it. */
    @Volatile var pinnedFirmware: String? = null
        private set

    override val isRevoked: Boolean get() = revoked

    @Volatile private var stopping = false
    override val isStopping: Boolean get() = stopping || revoked
    override fun acceptsFirmware(firmware: String): Boolean = pinFirmware(firmware)

    /** Before [revoke]: no further open and no further request, but the open link may still be closed properly. */
    fun beginStop() { stopping = true }

    /** Reconnects used in this run (UI "再接続 n/3"). */
    @get:Synchronized val consecutiveReconnects: Int get() = consecutive
    @get:Synchronized val totalReconnects: Int get() = total

    /** S10: started without the owner's tap (allowed by the auto-start switch or asked for remotely): may stand by for the ECU. */
    val automatic: Boolean get() = trigger != RunStartTrigger.MANUAL

    /** S10: the quick reconnects are used up and the run is waiting for the ECU at the slow pace. */
    @get:Synchronized val standingBy: Boolean get() = !revoked && standbyRetries > 0

    /** S10: whether another reconnect would still be allowed now. */
    @get:Synchronized val mayReconnect: Boolean
        get() = !isStopping && (lastLinkDurationMs >= stableLinkMs || quickLeft() || standbyLeft())

    private fun quickLeft() = consecutive < maxConsecutive && total < maxPerRun
    private fun standbyLeft() = automatic && standbyRetries < DailyVehicleLimits.MAX_STANDBY_RETRIES

    /** A link that stayed open long enough gives the consecutive and standby budgets back. */
    private fun settleLastLink() {
        if (lastLinkDurationMs >= stableLinkMs) { consecutive = 0; standbyRetries = 0 }
        lastLinkDurationMs = 0
    }

    /** S10: wait before the next [claimReconnect] of an automatic run. */
    @Synchronized
    internal fun nextReconnectDelayMs(): Long {
        settleLastLink()
        val quick = DailyVehicleLimits.RECONNECT_BACKOFF_MS
        return if (quickLeft()) quick[minOf(consecutive, quick.size - 1)] else DailyVehicleLimits.STANDBY_RETRY_MS
    }

    fun revoke() { revoked = true }

    internal fun newGeneration(): Long = generations.incrementAndGet()

    @Synchronized
    internal fun claimInitial(generation: Long): String? {
        if (isStopping) return "vehicle authorization revoked (stop/detach/run end)"
        if (initialUsed) return "the run's first open was already used"
        initialUsed = true
        activeGeneration = generation
        return null
    }

    @Synchronized
    internal fun claimSwitch(ticket: SwitchTicket, generation: Long): String? {
        if (revoked) return "vehicle authorization revoked (stop/detach/run end)"
        if (ticket.owner !== this) return "switch ticket of another run"
        if (!ticket.isActive) return "previous link was not reading when switching; not reopened"
        if (!ticket.use()) return "switch ticket already used"
        activeGeneration = generation
        consecutive = 0
        standbyRetries = 0
        restoreLeft = !ticket.restore
        return null
    }

    @Synchronized
    internal fun claimReconnect(generation: Long): String? {
        if (isStopping) return "vehicle authorization revoked (stop/detach/run end)"
        if (generation != activeGeneration) return "link replaced by a remote switch; old link not reopened"
        settleLastLink()
        if (!quickLeft() && standbyLeft()) {
            standbyRetries++
            return null
        }
        if (consecutive >= maxConsecutive) return "reconnect limit reached ($maxConsecutive in a row)"
        if (total >= maxPerRun) return "reconnect limit reached ($maxPerRun per run)"
        consecutive++
        total++
        return null
    }

    @Synchronized
    internal fun pinFirmware(firmware: String): Boolean {
        val pinned = pinnedFirmware
        if (pinned == null) { pinnedFirmware = firmware; return true }
        return pinned == firmware
    }

    @Synchronized internal fun linkOpened() { lastLinkOpenMs = clock.nowMs() }

    @Synchronized internal fun linkClosed() {
        val opened = lastLinkOpenMs ?: return
        lastLinkDurationMs = clock.nowMs() - opened
        lastLinkOpenMs = null
    }

    /**
     * One open for exactly one new link after an owner-approved remote switch. Starts inactive:
     * the caller activates it only when the old link is stopped by the switch while it is still
     * reading ([SwitchTicket.confirmPreviousLinkHealthy]); otherwise the new link is refused.
     */
    @Synchronized
    fun grantSwitch(): SwitchTicket? = if (revoked || !initialUsed) null else SwitchTicket(this)

    /**
     * S13: one open to go back to the previous configuration after a remote switch really took the link
     * over (only from a reading link) and then failed. Used up by the first call; a restored link never
     * grants another one. The open itself checks adapter, firmware and pin 16 like every other.
     */
    @Synchronized
    fun grantRestore(): SwitchTicket? {
        if (revoked || !restoreLeft) return null
        restoreLeft = false
        return SwitchTicket(this, restore = true).also { it.confirmPreviousLinkHealthy() }
    }

    override fun toString(): String = "DailyRunAuthorization(run=$runToken, trigger=$trigger)"
}

/** Single-use permission for the new link of one approved remote switch. */
class SwitchTicket internal constructor(internal val owner: DailyRunAuthorization, internal val restore: Boolean = false) {
    private val used = AtomicBoolean(false)
    @Volatile private var active = false
    internal val isActive: Boolean get() = active
    internal fun use(): Boolean = used.compareAndSet(false, true)
    fun confirmPreviousLinkHealthy() { active = true }
}

/**
 * Process-wide daily vehicle access: the acknowledgement plus at most one run authorization.
 * In memory: a process restart starts with no authorization (a sticky restart is a
 * [RunStartTrigger.PROCESS_RESTART], allowed only like a USB auto-start).
 */
class DailyVehicleAccess(
    val acknowledgement: DailySafetyAcknowledgement,
    private val clock: Clock,
    private val newId: () -> String,
) {
    private val link = Semaphore(1)

    @Volatile var current: DailyRunAuthorization? = null
        private set

    sealed interface Result {
        class Authorized(val authorization: DailyRunAuthorization) : Result
        class Refused(val reason: String) : Result
    }

    /** User-facing (Japanese) refusal reason for [trigger], or null when a run may open the vehicle. */
    fun refusal(trigger: RunStartTrigger, usbAutoStartEnabled: Boolean): String? = when {
        !acknowledgement.isAcknowledged -> tr("車両読取の安全確認（初回のみ）が済んでいません")
        trigger != RunStartTrigger.MANUAL && trigger != RunStartTrigger.REMOTE_REQUEST && !usbAutoStartEnabled ->
            tr("自動開始では車両を読み取りません（USB 自動開始が OFF）。画面の開始ボタンから開始してください")
        else -> null
    }

    /** Revokes any previous run and authorizes a new one. */
    @Synchronized
    fun authorizeRun(trigger: RunStartTrigger, usbAutoStartEnabled: Boolean): Result {
        current?.revoke()
        current = null
        refusal(trigger, usbAutoStartEnabled)?.let { return Result.Refused(it) }
        val a = DailyRunAuthorization(newId(), trigger, clock, link)
        current = a
        return Result.Authorized(a)
    }

    /** Stop / detach / run end. Idempotent. */
    @Synchronized
    fun endRun() {
        current?.revoke()
        current = null
    }

    /**
     * S6 review P1-2: end of one specific run. Revokes only when [runToken] is still the current
     * authorization, so a late end of an earlier run never revokes a later run's authorization.
     */
    @Synchronized
    fun endRun(runToken: String) {
        val c = current ?: return
        if (c.runToken != runToken) return
        c.revoke()
        current = null
    }

    /**
     * S6 review P1-3: the adapter for a diagnostic identify (adapter check) under the same one-link
     * exclusion as every run link. Returns a release function, or null when a link is open (or
     * did not close within [timeoutMs]): the check is then refused, never run beside a link.
     */
    fun tryAcquireAdapter(timeoutMs: Long = 0): (() -> Unit)? {
        val ok = try { link.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) {
            Thread.currentThread().interrupt(); false
        }
        if (!ok) return null
        val released = AtomicBoolean(false)
        return { if (released.compareAndSet(false, true)) link.release() }
    }
}

/**
 * Vehicle-connected OpenPort opening for one link of a daily run:
 * claim (first open / switch ticket / bounded reconnect) -> one-link semaphore -> [openUsb]
 * (the app refuses unknown adapters and missing permission there) -> identify -> accepted
 * firmware, equal to the run's first one -> [OpenPortSession.openSsmTransportForVehicle]
 * (pin 16 inside the vehicle window) -> read-only allowlist.
 *
 * Final refusals ([VehicleSafetyRefusedException], SsmEcuSource stops in ERROR): claim refused
 * (revoked, budget spent, replaced link), hand-over timeout, firmware, pin 16. Transient
 * failures (USB open, timeouts) are plain [IOException]s: the source retries with back-off,
 * each retry consuming the run's reconnect budget.
 *
 * S10, automatic runs only: pin 16 below the window is transient (cranking dips below 11 V just when
 * the head unit wakes up). The channel still opens only with pin 16 inside the window; every open
 * reads it again. While [adapterPresent] is false nothing is opened and no budget is used.
 */
class DailyVehicleTransportFactory(
    private val authorization: DailyRunAuthorization,
    private val clock: Clock,
    private val timeouts: OpenPortTimeouts = OpenPortTimeouts(),
    /** Null for the run's first link; the ticket of an approved remote switch otherwise. */
    private val switchTicket: SwitchTicket? = null,
    private val handoverMs: Long = DailyVehicleLimits.LINK_HANDOVER_MS,
    private val adapterPresent: () -> Boolean = { true },
    private val openUsb: () -> UsbBulkIo,
) : VehicleTransportFactory {
    private val generation = authorization.newGeneration()
    private val opened = AtomicBoolean(false)

    @Volatile var lastFirmware: String? = null
        private set
    @Volatile var lastMillivolts: Int? = null
        private set
    @Volatile var lastFailedStep: String? = null
        private set

    /** S13: the last open succeeded (adapter identified, pin 16 in range, K-line opened); false while one is in progress. */
    @Volatile var lastOpenOk = false
        private set

    /** S10: wait before the next open of an automatic run (see [SsmEcuSource]'s reconnectDelay). */
    fun nextReconnectDelayMs(): Long =
        if (adapterPresent()) authorization.nextReconnectDelayMs() else DailyVehicleLimits.ADAPTER_ABSENT_POLL_MS

    @Volatile private var identifiedLast = false

    /** What the adapter said in the last open; null when that open did not get as far as asking it. */
    fun identified(deviceName: String): IdentifiedAdapter? =
        lastFirmware?.takeIf { identifiedLast }?.let { IdentifiedAdapter(deviceName, it, lastMillivolts) }

    override fun open(): VehicleTransport {
        lastOpenOk = false
        identifiedLast = false
        return openLink().also { lastOpenOk = true; lastFailedStep = null }
    }

    private fun openLink(): VehicleTransport {
        if (opened.get() && authorization.automatic && !authorization.isRevoked && !adapterPresent()) {
            lastFailedStep = "usb_open"
            throw IOException("adapter not attached")
        }
        lastFailedStep = null
        val first = opened.compareAndSet(false, true)
        val refusal = when {
            !first -> authorization.claimReconnect(generation)
            switchTicket != null -> authorization.claimSwitch(switchTicket, generation)
            else -> authorization.claimInitial(generation)
        }
        refusal?.let { lastFailedStep = "authorization"; throw VehicleSafetyRefusedException(it) }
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
        val releaseLink = {
            if (released.compareAndSet(false, true)) {
                authorization.linkClosed()
                authorization.link.release()
            }
        }
        val io = try {
            openUsb()
        } catch (e: Exception) {
            releaseLink()
            lastFailedStep = "usb_open"
            throw IOException("adapter could not be opened: ${e.javaClass.simpleName}")
        }
        val session = OpenPortSession(io, clock, timeouts)
        try {
            val id = session.identify()
            lastFirmware = id.firmware
            lastMillivolts = id.batteryMillivolts
            identifiedLast = true
            val fw = id.firmware.trim()
            if (!FieldVehicleLimits.isAcceptedFirmware(fw)) throw VehicleSafetyRefusedException("adapter firmware not accepted")
            if (!authorization.pinFirmware(fw)) throw VehicleSafetyRefusedException("adapter firmware differs from the run's adapter")
            if (authorization.isRevoked) throw VehicleSafetyRefusedException("vehicle authorization revoked")
            val t = session.openSsmTransportForVehicle(authorization)
            authorization.linkOpened()
            return LinkReleasingTransport(AllowlistedSsmTransport(t), releaseLink)
        } catch (e: Exception) {
            lastFailedStep = session.failedStep ?: lastFailedStep
            try { session.close() } finally { releaseLink() }
            if (e is VehicleSafetyRefusedException) throw e
            val step = session.failedStep
            if (session.requiredSettingRefused) throw VehicleSafetyRefusedException("OpenPort K-line setting refused (${e.message})")
            if (step == VOLTAGE_WINDOW_STEP && authorization.automatic &&
                (session.lastVehicleMillivolts ?: Int.MAX_VALUE) < FieldVehicleLimits.MIN_VEHICLE_MV) {
                throw IOException("pin 16 below the vehicle window")
            }
            if (step != null && step.startsWith(SAFETY_STEP_PREFIX)) {
                throw VehicleSafetyRefusedException("OpenPort refused to open K-line ($step)")
            }
            throw if (e is IOException) e else IOException("OpenPort vehicle open failed (${step ?: e.javaClass.simpleName})")
        }
    }

    private companion object {
        const val VOLTAGE_WINDOW_STEP = "open:vbatt_out_of_vehicle_range"

        /** `open:vbatt_unreadable` / `open:vbatt_out_of_vehicle_range`: final (S10: except low voltage in an automatic run). */
        const val SAFETY_STEP_PREFIX = "open:vbatt"
    }
}

/** Releases the run's adapter link once the wrapped transport (adapter cleanup + USB) is closed. */
private class LinkReleasingTransport(private val inner: VehicleTransport, private val release: () -> Unit) : VehicleTransport by inner {
    override fun close() {
        try { inner.close() } finally { release() }
    }
}
