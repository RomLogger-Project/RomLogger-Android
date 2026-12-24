package io.github.zawa356.romlogger.core.remote.recording

import io.github.zawa356.romlogger.core.db.SqlDriver
import io.github.zawa356.romlogger.core.db.SqlRow

/** Reported states of a recording start request; all but [WAITING_ECU] are final. */
enum class RecordingState {
    WAITING_ECU, STARTED, REJECTED, FAILED, EXPIRED;

    val wire: String get() = name.lowercase()
}

data class RecordingReport(
    val reportId: String,
    val requestId: String,
    /** Assignment the request was received under; the report goes only there. */
    val deviceId: String,
    val vehicleId: String,
    val state: String,
    val reason: String?,
    val runId: String?,
    val reportedAt: String,
)

/**
 * Results of recording start requests (table `remote_recording_reports`). A result is stored before it is
 * sent and re-sent with the same ID and content. A request with a final result is never executed again;
 * one without is only continued when the Server offers it again.
 */
class RecordingRequestStore(private val db: SqlDriver) {
    init {
        db.execute("""CREATE TABLE IF NOT EXISTS remote_recording_reports(
            seq INTEGER PRIMARY KEY AUTOINCREMENT, report_id TEXT NOT NULL UNIQUE, request_id TEXT NOT NULL,
            device_id TEXT NOT NULL, vehicle_id TEXT NOT NULL, state TEXT NOT NULL, reason TEXT, run_id TEXT,
            reported_at TEXT NOT NULL, created_at INTEGER NOT NULL, delivery TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0)""")
    }

    fun isFinal(requestId: String): Boolean =
        db.query("SELECT 1 AS x FROM remote_recording_reports WHERE request_id=? AND state<>'waiting_ecu' LIMIT 1", listOf(requestId)) { 1 }.isNotEmpty()

    fun has(requestId: String, state: RecordingState): Boolean =
        db.query("SELECT 1 AS x FROM remote_recording_reports WHERE request_id=? AND state=? LIMIT 1", listOf(requestId, state.wire)) { 1 }.isNotEmpty()

    fun add(r: RecordingReport, atMs: Long) {
        db.update("""INSERT INTO remote_recording_reports(report_id,request_id,device_id,vehicle_id,state,reason,run_id,reported_at,
            created_at,delivery) VALUES (?,?,?,?,?,?,?,?,?,'PENDING')""",
            listOf(r.reportId, r.requestId, r.deviceId, r.vehicleId, r.state, r.reason, r.runId, r.reportedAt, atMs))
    }

    fun pending(deviceId: String, vehicleId: String): List<RecordingReport> =
        db.query("SELECT * FROM remote_recording_reports WHERE delivery='PENDING' AND device_id=? AND vehicle_id=? ORDER BY seq",
            listOf(deviceId, vehicleId), ::report)

    fun mark(reportId: String, sent: Boolean) {
        db.update("UPDATE remote_recording_reports SET delivery=?, attempts=attempts+1 WHERE report_id=?",
            listOf(if (sent) "SENT" else "UNDELIVERABLE", reportId))
    }

    /** The Server offers a request with a final result again: send that result once more (bounded). */
    fun resendFinal(requestId: String, maxAttempts: Int) {
        db.update("""UPDATE remote_recording_reports SET delivery='PENDING' WHERE delivery='SENT' AND attempts<? AND
            seq=(SELECT MAX(seq) FROM remote_recording_reports WHERE request_id=? AND state<>'waiting_ecu')""", listOf(maxAttempts, requestId))
    }

    fun purge(beforeMs: Long) { db.update("DELETE FROM remote_recording_reports WHERE created_at<?", listOf(beforeMs)) }

    private fun report(r: SqlRow) = RecordingReport(r.string("report_id"), r.string("request_id"), r.string("device_id"),
        r.string("vehicle_id"), r.string("state"), r.stringOrNull("reason"), r.stringOrNull("run_id"), r.string("reported_at"))
}
