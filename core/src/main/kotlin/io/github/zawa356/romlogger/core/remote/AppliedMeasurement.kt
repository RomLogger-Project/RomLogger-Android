package io.github.zawa356.romlogger.core.remote

import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SessionSnapshot
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.model.ProfileRevision
import io.github.zawa356.romlogger.core.model.Provenance

/**
 * What the meter shows for each parameter of the measurement configuration that is ACTUALLY
 * in effect (the session's active revision), S5-A1. Missing values stay missing: nothing is
 * replaced by zero or by a value from a previous configuration.
 */
enum class AppliedValueStatus {
    /** Fresh value from a measuring source in the current segment. */
    MEASURED,
    /** Fresh value from a synthetic source (never presented as measured). */
    SYNTHETIC,
    /** Value from the current segment, older than the freshness limit. */
    STALE,
    /** Only a value from before the current segment exists; it is not shown as current. */
    PREVIOUS_SEGMENT,
    /** No value yet. */
    MISSING,
}

data class AppliedParameter(
    val parameterId: String,
    val name: String,
    val unit: String,
    val channel: ChannelKind,
    val status: AppliedValueStatus,
    /** Null unless [status] is MEASURED, SYNTHETIC or STALE. */
    val value: Double?,
    val ageMs: Long?,
)

object AppliedMeasurementView {
    const val DEFAULT_STALE_AFTER_MS = 3_000L

    /** Parameters of [revision] (ECU) plus GNSS/IMU parameters, each with its current state. Empty when not logging. */
    fun build(
        snapshot: SessionSnapshot,
        revision: ProfileRevision?,
        nowMs: Long,
        staleAfterMs: Long = DEFAULT_STALE_AFTER_MS,
    ): List<AppliedParameter> {
        if (revision == null || snapshot.loggerState != LoggerState.LOGGING) return emptyList()
        if (snapshot.profileRevisionId != revision.profileRevisionId) return emptyList()
        val segStart = snapshot.segmentStartedAtMs
        return revision.parameters.map { p ->
            val lv = snapshot.latest[p.parameterId]
            val status: AppliedValueStatus
            var value: Double? = null
            var age: Long? = null
            when {
                lv == null -> status = AppliedValueStatus.MISSING
                segStart != null && lv.capturedAtMs < segStart -> status = AppliedValueStatus.PREVIOUS_SEGMENT
                else -> {
                    age = (nowMs - lv.capturedAtMs).coerceAtLeast(0)
                    value = lv.value.value
                    status = when {
                        age > staleAfterMs -> AppliedValueStatus.STALE
                        lv.provenance == Provenance.SYNTHETIC -> AppliedValueStatus.SYNTHETIC
                        else -> AppliedValueStatus.MEASURED
                    }
                }
            }
            AppliedParameter(p.parameterId, p.name, p.unit, p.channel, status, value, age)
        }
    }
}

/** Remote plan facts for the meter/settings screens (S5-A1). Read-only; built from the journal and session. */
data class RemotePlanSummary(
    /** False in every product build (RemoteConfigFlags.PRODUCTION); true only in isolated tests. */
    val remoteApplyEnabled: Boolean,
    /** Plan this device applied and verified last (null: never). */
    val appliedPlanRevisionId: String?,
    /** The applied plan's profile revision is the one recording right now. */
    val appliedPlanActive: Boolean,
    val lastCommand: LastRemoteCommand?,
    /** S8-C: plan whose configuration is recording now but was not (yet) verified; null otherwise. */
    val unverifiedPlanRevisionId: String? = null,
)

data class LastRemoteCommand(
    val commandId: String,
    val action: String,
    /** Plan the command was approved for (requested), not necessarily applied. */
    val planRevisionId: String?,
    val state: CommandState,
    val reason: String?,
    val updatedAtMs: Long,
)

/** One short status chip for the meter (S5-A1). [caution] = shown highlighted. */
data class MeasurementChip(val text: String, val caution: Boolean)

/** Japanese status chips for the measurement configuration in effect. Pure; unit tested in :core. */
object MeasurementStatusText {
    fun chips(summary: RemotePlanSummary?, applied: List<AppliedParameter>, testSessionRemainingMs: Long?,
              remotePermissionActive: Boolean = false, aiChangesSuspended: Boolean = false): List<MeasurementChip> {
        val out = ArrayList<MeasurementChip>()
        val activePlan = summary?.appliedPlanRevisionId?.takeIf { summary.appliedPlanActive }
        val unverified = summary?.unverifiedPlanRevisionId?.takeIf { activePlan == null }
        out += when {
            activePlan != null -> MeasurementChip(tr("計測: 遠隔計画 {0}", activePlan.take(8)), false)
            unverified != null -> MeasurementChip(tr("計測: 遠隔計画 {0}（未確認）", unverified.take(8)), true)
            else -> MeasurementChip(tr("計測: 端末設定"), false)
        }
        summary?.lastCommand?.takeIf { it.action == RemoteActions.APPLY_MEASUREMENT_PLAN }?.let { c ->
            val applied = c.state == CommandState.VERIFIED && c.planRevisionId == activePlan
            if (!applied) {
                val reason = c.reason?.let { " ($it)".take(48) } ?: ""
                // "previous settings kept" only when the failure happened before any switch.
                val kept = if (c.state == CommandState.FAILED && c.reason in FAILED_BEFORE_SWITCH) tr("・旧設定を維持")
                    else if (c.state == CommandState.FAILED && c.reason.orEmpty().endsWith(";" + ApplyMeasurementPlanHandler.RESTORED)) tr("・元の計測に復帰")
                    else if (c.state == CommandState.FAILED && ";restore_" in c.reason.orEmpty()) tr("・元の計測に戻せずECU停止")
                    else if (c.state == CommandState.FAILED) tr("・計測状態を確認")
                    // Verified earlier (e.g. in a previous run) is not the configuration in effect now.
                    else if (c.state == CommandState.VERIFIED) tr("・現在は使用していません") else ""
                out += MeasurementChip(tr("遠隔要求 {0}: {1}{2}{3}", c.planRevisionId?.take(8) ?: "?", stateLabel(c.state), kept, reason),
                    c.state in setOf(CommandState.REJECTED, CommandState.FAILED, CommandState.UNKNOWN, CommandState.EXPIRED))
            }
        }
        testSessionRemainingMs?.let { out += MeasurementChip(tr("遠隔試験中 残り{0}分", (it + 59_999) / 60_000), true) }
        if (remotePermissionActive) {
            out += if (aiChangesSuspended) MeasurementChip(tr("遠隔変更 停止中（Serverの停止指示）"), true)
                else MeasurementChip(tr("遠隔変更 許可中"), false)
        }
        val missing = applied.count { it.status == AppliedValueStatus.MISSING || it.status == AppliedValueStatus.PREVIOUS_SEGMENT }
        val stale = applied.count { it.status == AppliedValueStatus.STALE }
        if (missing > 0) out += MeasurementChip(tr("未取得 {0}/{1}項目", missing, applied.size), true)
        if (stale > 0) out += MeasurementChip(tr("古い値 {0}項目", stale), true)
        return out
    }

    /** Handler failure reasons that occur before the session switch (nothing changed). */
    val FAILED_BEFORE_SWITCH = setOf("not_accepted", "scope_changed", "run_changed", "remote_apply_disabled_before_apply",
        "not_logging", "measured_sources_need_owner_session", "profile_switch_refused", "expired_before_apply")

    fun stateLabel(s: CommandState): String = when (s) {
        CommandState.RECEIVED -> tr("受信")
        CommandState.APPLYING -> tr("適用中")
        CommandState.APPLIED_UNVERIFIED -> tr("確認中")
        CommandState.VERIFIED -> tr("適用済み")
        CommandState.REJECTED -> tr("拒否")
        CommandState.FAILED -> tr("失敗")
        CommandState.EXPIRED -> tr("期限切れ")
        CommandState.CANCELLED -> tr("取消")
        CommandState.UNKNOWN -> tr("結果不明（再実行しない）")
    }
}
