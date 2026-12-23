package io.github.zawa356.romlogger.core.remote.display

import io.github.zawa356.romlogger.core.db.SqlDriver
import io.github.zawa356.romlogger.core.db.SqlRow

/** Local state of one display request. [OPEN] ones may still be shown; the others are settled. */
enum class DisplayRequestState {
    /** Stored, not evaluated yet. */
    RECEIVED,
    /** Only stored by versions up to rc.3, which waited for a standstill; shown on the next check. */
    HELD,
    /** Switch started; settled after a restart by looking at the stored selection. */
    APPLYING,
    APPLIED, REJECTED, FAILED, EXPIRED,
    /** Closed or withdrawn by the Server: nothing to report, may be offered again. */
    DISCARDED;

    val wire: String get() = name.lowercase()

    companion object {
        val OPEN = listOf(RECEIVED, HELD, APPLYING)
    }
}

data class DisplayRequest(
    val requestId: String,
    /** Assignment of this device when the request was received; reports go only there. */
    val deviceId: String,
    val vehicleId: String,
    val source: String,
    val afterPlanRevisionId: String?,
    val expiresAtMs: Long,
    val contentHash: String,
    val presetJson: String,
    val presetVersion: Int?,
    val state: DisplayRequestState,
    val reason: String?,
    val updatedAtMs: Long,
)

data class DisplayReport(
    val reportId: String,
    val requestId: String,
    val deviceId: String,
    val vehicleId: String,
    val state: String,
    val reason: String?,
    val displayedId: String?,
    val displayedVersion: Int?,
    val reportedAt: String,
    val createdAtMs: Long,
    val attempts: Int,
)

/**
 * Persistent display requests and their unsent reports (tables `remote_display_*`, separate from the
 * measurement command journal). Reports are stored in the transaction that changes the state and are
 * re-sent with the same ID and content.
 */
class DisplayRequestStore(private val db: SqlDriver) {
    init {
        db.execute("""CREATE TABLE IF NOT EXISTS remote_display_requests(
            request_id TEXT PRIMARY KEY, device_id TEXT NOT NULL, vehicle_id TEXT NOT NULL,
            source TEXT NOT NULL, after_plan TEXT, expires_at INTEGER NOT NULL, content_hash TEXT NOT NULL,
            preset_json TEXT NOT NULL, preset_version INTEGER, state TEXT NOT NULL, reason TEXT,
            updated_at INTEGER NOT NULL)""")
        db.execute("""CREATE TABLE IF NOT EXISTS remote_display_reports(
            seq INTEGER PRIMARY KEY AUTOINCREMENT, report_id TEXT NOT NULL UNIQUE, request_id TEXT NOT NULL,
            device_id TEXT NOT NULL, vehicle_id TEXT NOT NULL, state TEXT NOT NULL, reason TEXT,
            displayed_id TEXT, displayed_version INTEGER, reported_at TEXT NOT NULL,
            created_at INTEGER NOT NULL, delivery TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0)""")
    }

    fun <T> transaction(block: () -> T): T = db.transaction(block)

    fun get(requestId: String): DisplayRequest? =
        db.query("SELECT * FROM remote_display_requests WHERE request_id=?", listOf(requestId), ::request).firstOrNull()

    fun open(): List<DisplayRequest> =
        db.query("SELECT * FROM remote_display_requests WHERE state IN ('RECEIVED','HELD','APPLYING') ORDER BY updated_at, request_id",
            emptyList(), ::request)

    /** Most recently changed request of this assignment (for the status shown to the user). */
    fun latest(deviceId: String, vehicleId: String): DisplayRequest? =
        db.query("""SELECT * FROM remote_display_requests WHERE device_id=? AND vehicle_id=? AND state<>'DISCARDED'
            ORDER BY updated_at DESC LIMIT 1""", listOf(deviceId, vehicleId), ::request).firstOrNull()

    /** Newest custom preset ever shown for this vehicle. */
    fun lastAppliedCustom(vehicleId: String): DisplayRequest? =
        db.query("""SELECT * FROM remote_display_requests WHERE vehicle_id=? AND source='custom' AND state='APPLIED'
            ORDER BY preset_version DESC, updated_at DESC LIMIT 1""", listOf(vehicleId), ::request).firstOrNull()

    fun put(r: DisplayRequest) {
        db.update("""INSERT OR REPLACE INTO remote_display_requests(request_id,device_id,vehicle_id,source,after_plan,expires_at,
            content_hash,preset_json,preset_version,state,reason,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)""",
            listOf(r.requestId, r.deviceId, r.vehicleId, r.source, r.afterPlanRevisionId, r.expiresAtMs, r.contentHash,
                r.presetJson, r.presetVersion, r.state.name, r.reason, r.updatedAtMs))
    }

    fun addReport(r: DisplayReport) {
        db.update("""INSERT INTO remote_display_reports(report_id,request_id,device_id,vehicle_id,state,reason,displayed_id,
            displayed_version,reported_at,created_at,delivery) VALUES (?,?,?,?,?,?,?,?,?,?,'PENDING')""",
            listOf(r.reportId, r.requestId, r.deviceId, r.vehicleId, r.state, r.reason, r.displayedId, r.displayedVersion,
                r.reportedAt, r.createdAtMs))
    }

    fun lastReport(requestId: String): DisplayReport? =
        db.query("SELECT * FROM remote_display_reports WHERE request_id=? ORDER BY seq DESC LIMIT 1", listOf(requestId), ::report).firstOrNull()

    fun pendingReports(deviceId: String, vehicleId: String): List<DisplayReport> =
        db.query("SELECT * FROM remote_display_reports WHERE delivery='PENDING' AND device_id=? AND vehicle_id=? ORDER BY seq",
            listOf(deviceId, vehicleId), ::report)

    fun markReport(reportId: String, sent: Boolean) {
        db.update("UPDATE remote_display_reports SET delivery=?, attempts=attempts+1 WHERE report_id=?",
            listOf(if (sent) "SENT" else "UNDELIVERABLE", reportId))
    }

    /** The Server offers a settled request again: send its accepted result once more (bounded). */
    fun resendLast(requestId: String, maxAttempts: Int) {
        db.update("""UPDATE remote_display_reports SET delivery='PENDING' WHERE delivery='SENT' AND attempts<? AND
            seq=(SELECT MAX(seq) FROM remote_display_reports WHERE request_id=?)""", listOf(maxAttempts, requestId))
    }

    /** Settled entries older than [beforeMs]; the newest shown custom preset per vehicle and [keepId] stay. */
    fun purge(beforeMs: Long, keepId: String?) = db.transaction {
        db.update("""DELETE FROM remote_display_requests WHERE updated_at<? AND request_id<>? AND state NOT IN ('RECEIVED','HELD','APPLYING')
            AND NOT (source='custom' AND state='APPLIED' AND preset_version=(SELECT MAX(o.preset_version) FROM remote_display_requests o
              WHERE o.vehicle_id=remote_display_requests.vehicle_id AND o.source='custom' AND o.state='APPLIED'))""",
            listOf(beforeMs, keepId ?: ""))
        db.update("DELETE FROM remote_display_reports WHERE created_at<? AND request_id NOT IN (SELECT request_id FROM remote_display_requests)",
            listOf(beforeMs))
    }

    private fun request(r: SqlRow) = DisplayRequest(
        r.string("request_id"), r.string("device_id"), r.string("vehicle_id"), r.string("source"), r.stringOrNull("after_plan"),
        r.long("expires_at"), r.string("content_hash"), r.string("preset_json"), r.longOrNull("preset_version")?.toInt(),
        DisplayRequestState.valueOf(r.string("state")), r.stringOrNull("reason"), r.long("updated_at"))

    private fun report(r: SqlRow) = DisplayReport(
        r.string("report_id"), r.string("request_id"), r.string("device_id"), r.string("vehicle_id"), r.string("state"),
        r.stringOrNull("reason"), r.stringOrNull("displayed_id"), r.longOrNull("displayed_version")?.toInt(),
        r.string("reported_at"), r.long("created_at"), r.long("attempts").toInt())
}
