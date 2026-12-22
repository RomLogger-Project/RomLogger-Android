package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.db.SqlDriver
import io.github.zawa356.romlogger.core.db.SqlRow
import io.github.zawa356.romlogger.core.util.Clock

/**
 * Persistent local execution journal for remote commands (tables prefixed `remote_`).
 *
 * - One row per command_id (lease JSON, local state, terminal flag, timestamps).
 * - One report row per (command_id, state): the report_id is generated once per state and
 *   every field of the report body except device/vehicle IDs is stored, so a retry sends
 *   identical content (Server hashes report bodies and answers `already_recorded`).
 * - Meta: monotonic client_state_revision, last_command_id, current plan revision, and the
 *   last reconcile body (re-sent verbatim while local state is unchanged, because Server
 *   answers 409 for the same revision with different content).
 *
 * Not thread-safe; [RemoteCommandProcessor] serializes access.
 */
class CommandJournal(private val db: SqlDriver, private val clock: Clock) {

    data class Entry(
        val commandId: String,
        val action: String,
        val planRevisionId: String?,
        val leaseJson: String,
        val state: CommandState,
        val terminal: Boolean,
        /** Closed by an explicit local decision (e.g. user acknowledged an `unknown` outcome). */
        val locallyClosed: Boolean,
        val resultReason: String?,
        val createdAtMs: Long,
        val updatedAtMs: Long,
        /** S13: Server origin + device + vehicle the command came from; its results go only there. */
        val scope: String? = null,
    )

    enum class Delivery { PENDING, SENT, UNDELIVERABLE }

    data class Report(
        val seq: Long,
        val reportId: String,
        val commandId: String,
        val state: CommandState,
        val resultReason: String?,
        val observedProfileRevisionId: String?,
        val reportedAt: String,
        val delivery: Delivery,
        val attempts: Long,
        val lastError: String?,
        /** S5 (#145 candidate): all observed revisions, null when not recorded. */
        val observedProfileRevisionIds: List<String>? = null,
        /** S13: answers "profile not registered yet" only (delivery failures count in [attempts]). */
        val profileWaits: Long = 0,
    )

    /** Last reconcile body for the current client_state_revision. */
    data class ReconcileSnapshot(
        val revision: String,
        val fingerprint: String,
        val bodyJson: String,
        val acknowledged: Boolean,
    )

    init {
        db.execute(
            """CREATE TABLE IF NOT EXISTS remote_commands(
                command_id TEXT PRIMARY KEY,
                action TEXT NOT NULL,
                plan_revision_id TEXT,
                lease_json TEXT NOT NULL,
                state TEXT NOT NULL,
                terminal INTEGER NOT NULL,
                locally_closed INTEGER NOT NULL DEFAULT 0,
                result_reason TEXT,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL)""")
        db.execute(
            """CREATE TABLE IF NOT EXISTS remote_reports(
                seq INTEGER PRIMARY KEY AUTOINCREMENT,
                report_id TEXT NOT NULL UNIQUE,
                command_id TEXT NOT NULL,
                state TEXT NOT NULL,
                result_reason TEXT,
                observed_profile_revision_id TEXT,
                reported_at TEXT NOT NULL,
                delivery TEXT NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0,
                last_error TEXT,
                UNIQUE(command_id, state))""")
        db.execute("CREATE TABLE IF NOT EXISTS remote_meta(key TEXT PRIMARY KEY, value TEXT)")
        // S5 additive migration: multi-revision observed list (#145 candidate). Existing rows keep NULL.
        val cols = db.query("PRAGMA table_info(remote_reports)", emptyList()) { it.string("name") }
        if ("observed_profile_revision_ids" !in cols) {
            db.execute("ALTER TABLE remote_reports ADD COLUMN observed_profile_revision_ids TEXT")
        }
        // S13 additive migration: where a command came from (see [bindScope]) and registration waits.
        if ("profile_waits" !in cols) {
            db.execute("ALTER TABLE remote_reports ADD COLUMN profile_waits INTEGER NOT NULL DEFAULT 0")
        }
        if ("scope" !in db.query("PRAGMA table_info(remote_commands)", emptyList()) { it.string("name") }) {
            db.execute("ALTER TABLE remote_commands ADD COLUMN scope TEXT")
        }
    }

    // ---- commands ----

    fun get(commandId: String): Entry? =
        db.query("SELECT * FROM remote_commands WHERE command_id=?", listOf(commandId), ::entry).firstOrNull()

    /** Newest first, for UI / diagnostics. */
    fun entries(limit: Int = 50): List<Entry> =
        db.query("SELECT * FROM remote_commands ORDER BY created_at DESC, command_id LIMIT ?",
            listOf(limit), ::entry)

    /** Entries whose outcome is not final and not closed locally (reported in reconcile). */
    fun openEntries(): List<Entry> =
        db.query("SELECT * FROM remote_commands WHERE terminal=0 AND locally_closed=0 ORDER BY created_at, command_id",
            emptyList(), ::entry)

    /** As [openEntries], only commands of [scope] (another assignment's Server does not know the others). */
    fun openEntries(scope: String): List<Entry> = openEntries().filter { it.scope == scope }

    /**
     * S13: the Server origin + device + vehicle in use now. The first call after the update adopts the
     * existing rows (they were recorded under the settings still in place). A different scope keeps every
     * command and unsent report (sent again only when their own scope is back) and forgets what was
     * learned from the previous Server, so the new assignment starts clean. The AI suspension stays.
     */
    fun bindScope(scope: String) {
        val known = meta(K_SCOPE)
        if (known == scope) return
        db.transaction {
            if (known == null) {
                db.update("UPDATE remote_commands SET scope=? WHERE scope IS NULL", listOf(scope))
            } else {
                listOf(K_LAST_COMMAND, K_PLAN, K_APPLIED_PLAN, K_REC_STATUS, K_REC_REV, K_REC_FP, K_REC_BODY, K_REC_ACK)
                    .forEach { setMeta(it, null) }
            }
            setMeta(K_SCOPE, scope)
        }
    }

    /**
     * Journals a newly claimed command together with its first local state (received,
     * rejected or expired) in one transaction. Returns false (and changes nothing) if the
     * command_id is already journaled.
     */
    fun insert(
        commandId: String,
        action: String,
        planRevisionId: String?,
        leaseJson: String,
        initialState: CommandState,
        reason: String?,
        observedProfileRevisionId: String?,
        reportedAt: String,
        newReportId: () -> String,
        queueReport: Boolean = true,
        observedProfileRevisionIds: List<String>? = null,
        scope: String? = null,
    ): Boolean = db.transaction {
        val now = clock.nowMs()
        val inserted = db.update(
            """INSERT OR IGNORE INTO remote_commands
               (command_id,action,plan_revision_id,lease_json,state,terminal,locally_closed,result_reason,created_at,updated_at,scope)
               VALUES (?,?,?,?,?,?,0,?,?,?,?)""",
            listOf(commandId, action, planRevisionId, leaseJson, initialState.wire,
                if (initialState.terminal) 1L else 0L, reason, now, now, scope)) == 1
        if (inserted && queueReport) {
            queue(newReportId(), commandId, initialState, reason, observedProfileRevisionId, reportedAt, observedProfileRevisionIds)
        }
        inserted
    }

    /**
     * Persists [state] for [commandId] and queues its report (get-or-create report_id for
     * that state). [queueReport]=false records the state locally only.
     */
    fun transition(
        commandId: String,
        state: CommandState,
        reason: String?,
        observedProfileRevisionId: String?,
        reportedAt: String,
        newReportId: () -> String,
        queueReport: Boolean = true,
        observedProfileRevisionIds: List<String>? = null,
    ) {
        db.transaction {
            val now = clock.nowMs()
            val n = db.update(
                "UPDATE remote_commands SET state=?, terminal=?, result_reason=?, updated_at=? WHERE command_id=?",
                listOf(state.wire, if (state.terminal) 1L else 0L, reason, now, commandId))
            check(n == 1) { "command not journaled" }
            if (queueReport) {
                queue(newReportId(), commandId, state, reason, observedProfileRevisionId, reportedAt, observedProfileRevisionIds)
            }
        }
    }

    private fun queue(reportId: String, commandId: String, state: CommandState, reason: String?,
                      observedProfileRevisionId: String?, reportedAt: String, observedIds: List<String>?) {
        // UNIQUE(command_id, state): a state already queued keeps its original report_id.
        db.update(
            """INSERT OR IGNORE INTO remote_reports
               (report_id,command_id,state,result_reason,observed_profile_revision_id,reported_at,delivery,attempts,observed_profile_revision_ids)
               VALUES (?,?,?,?,?,?,?,0,?)""",
            listOf(reportId, commandId, state.wire, reason, observedProfileRevisionId,
                reportedAt, Delivery.PENDING.name, observedIds?.joinToString(",")))
    }

    /** Local decision to stop reporting an `unknown` entry in reconcile. Never re-executes. */
    fun closeLocally(commandId: String): Boolean =
        db.update("UPDATE remote_commands SET locally_closed=1, updated_at=? WHERE command_id=? AND terminal=0",
            listOf(clock.nowMs(), commandId)) == 1

    // ---- reports ----

    fun pendingReports(): List<Report> =
        db.query("SELECT * FROM remote_reports WHERE delivery=? ORDER BY seq", listOf(Delivery.PENDING.name), ::report)

    /** S13: unsent reports of commands received under [scope], in order. */
    fun pendingReports(scope: String): List<Report> =
        db.query("""SELECT r.* FROM remote_reports r JOIN remote_commands c ON c.command_id=r.command_id
            WHERE r.delivery=? AND c.scope=? ORDER BY r.seq""", listOf(Delivery.PENDING.name, scope), ::report)

    fun reports(commandId: String): List<Report> =
        db.query("SELECT * FROM remote_reports WHERE command_id=? ORDER BY seq", listOf(commandId), ::report)

    fun lastReport(commandId: String): Report? = reports(commandId).lastOrNull()

    fun markReportSent(reportId: String) {
        db.update("UPDATE remote_reports SET delivery=?, attempts=attempts+1, last_error=NULL WHERE report_id=?",
            listOf(Delivery.SENT.name, reportId))
    }

    fun markReportUndeliverable(reportId: String, error: String) {
        db.update("UPDATE remote_reports SET delivery=?, attempts=attempts+1, last_error=? WHERE report_id=?",
            listOf(Delivery.UNDELIVERABLE.name, error.take(512), reportId))
    }

    fun recordReportFailure(reportId: String, error: String) {
        db.update("UPDATE remote_reports SET attempts=attempts+1, last_error=? WHERE report_id=?",
            listOf(error.take(512), reportId))
    }

    /** S13: the Server answered, but does not know the observed profile yet. */
    fun recordProfileWait(reportId: String, error: String) {
        db.update("UPDATE remote_reports SET profile_waits=profile_waits+1, last_error=? WHERE report_id=?",
            listOf(error.take(512), reportId))
    }

    // ---- meta ----

    val clientStateRevision: Long get() = meta(K_REVISION)?.toLongOrNull() ?: 0L

    /** Increments and persists the monotonic client_state_revision counter. */
    fun bumpClientStateRevision(): Long = db.transaction {
        val next = clientStateRevision + 1
        setMeta(K_REVISION, next.toString())
        next
    }

    var lastCommandId: String?
        get() = meta(K_LAST_COMMAND)
        set(v) = setMeta(K_LAST_COMMAND, v)

    /** Plan revision the Server expects (adopted from an `aligned` reconcile). Not proof of local application. */
    var currentPlanRevisionId: String?
        get() = meta(K_PLAN)
        set(v) = setMeta(K_PLAN, v)

    /**
     * Measurement plan revision this device actually applied and verified locally (S4-A3).
     * Distinct from [currentPlanRevisionId]: the Server's reconcile reports the approved
     * plan, which is not the same as what the logger runs (measurement_plan_v1.md §6).
     */
    var appliedPlanRevisionId: String?
        get() = meta(K_APPLIED_PLAN)
        set(v) = setMeta(K_APPLIED_PLAN, v)

    /** `status` of the last acknowledged reconcile (`aligned`, `action_required`, `unknown`), or null. */
    var lastReconcileStatus: String?
        get() = meta(K_REC_STATUS)
        set(v) = setMeta(K_REC_STATUS, v)

    fun reconcileSnapshot(): ReconcileSnapshot? {
        val rev = meta(K_REC_REV) ?: return null
        return ReconcileSnapshot(rev, meta(K_REC_FP) ?: return null, meta(K_REC_BODY) ?: return null,
            meta(K_REC_ACK) == "1")
    }

    fun saveReconcileSnapshot(s: ReconcileSnapshot) = db.transaction {
        setMeta(K_REC_REV, s.revision); setMeta(K_REC_FP, s.fingerprint)
        setMeta(K_REC_BODY, s.bodyJson); setMeta(K_REC_ACK, if (s.acknowledged) "1" else "0")
    }

    /** Forces a new revision on the next reconcile (e.g. Server answered 409). */
    fun invalidateReconcileSnapshot() = db.transaction {
        listOf(K_REC_REV, K_REC_FP, K_REC_BODY, K_REC_ACK).forEach { setMeta(it, null) }
    }

    fun meta(key: String): String? =
        db.query("SELECT value FROM remote_meta WHERE key=?", listOf(key)) { it.stringOrNull("value") }.firstOrNull()

    fun setMeta(key: String, value: String?) {
        if (value == null) db.update("DELETE FROM remote_meta WHERE key=?", listOf(key))
        else db.update("INSERT INTO remote_meta(key,value) VALUES (?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            listOf(key, value))
    }

    private fun entry(r: SqlRow): Entry {
        return Entry(
            commandId = r.string("command_id"),
            action = r.string("action"),
            planRevisionId = r.stringOrNull("plan_revision_id"),
            leaseJson = r.string("lease_json"),
            state = CommandState.fromWire(r.string("state")),
            terminal = r.long("terminal") == 1L,
            locallyClosed = r.long("locally_closed") == 1L,
            resultReason = r.stringOrNull("result_reason"),
            createdAtMs = r.long("created_at"),
            updatedAtMs = r.long("updated_at"),
            scope = r.stringOrNull("scope"),
        )
    }

    private fun report(r: SqlRow) = Report(
        seq = r.long("seq"),
        reportId = r.string("report_id"),
        commandId = r.string("command_id"),
        state = CommandState.fromWire(r.string("state")),
        resultReason = r.stringOrNull("result_reason"),
        observedProfileRevisionId = r.stringOrNull("observed_profile_revision_id"),
        reportedAt = r.string("reported_at"),
        delivery = Delivery.valueOf(r.string("delivery")),
        attempts = r.long("attempts"),
        lastError = r.stringOrNull("last_error"),
        observedProfileRevisionIds = r.stringOrNull("observed_profile_revision_ids")?.split(',')?.filter { it.isNotEmpty() },
        profileWaits = r.long("profile_waits"),
    )

    companion object {
        private const val K_REVISION = "client_state_revision"
        private const val K_LAST_COMMAND = "last_command_id"
        private const val K_PLAN = "current_plan_revision_id"
        private const val K_APPLIED_PLAN = "applied_plan_revision_id"
        private const val K_SCOPE = "scope"
        private const val K_REC_STATUS = "reconcile_status"
        private const val K_REC_REV = "reconcile_revision"
        private const val K_REC_FP = "reconcile_fingerprint"
        private const val K_REC_BODY = "reconcile_body"
        private const val K_REC_ACK = "reconcile_acknowledged"
        const val K_AI_SUSPENDED = "ai_changes_suspended"
    }
}
