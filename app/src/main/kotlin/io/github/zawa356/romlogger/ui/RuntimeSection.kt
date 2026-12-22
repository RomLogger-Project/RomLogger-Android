package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.remote.display.RemoteDisplayStatus
import io.github.zawa356.romlogger.service.NoteLevel
import io.github.zawa356.romlogger.service.RuntimeNote
import io.github.zawa356.romlogger.usb.UsbAutoStartController

/** Permission / USB auto-start state shown in settings. Pure data. */
data class RuntimeUi(
    val permissionNotes: List<RuntimeNote> = emptyList(),
    /** True when a system permission dialog would still ask something. */
    val canRequestPermissions: Boolean = false,
    val usbAutoStart: Boolean = false,
    /** Current attach / auto-start status text, null when nothing is attached. */
    val usbStatus: String? = null,
    /** S3-D(1) GNSS upload switch (device-local, default ON). */
    val gnssUpload: Boolean = true,
    /** A change is not applied yet (waiting for a send in progress). */
    val gnssUploadPending: Boolean = false,
    /** The last change could not be saved. */
    val gnssUploadFailed: Boolean = false,
    /** Debug builds only: the measured GNSS/IMU switch is shown (S3-C C-6). */
    val deviceSensorModeAvailable: Boolean = false,
    /** Stored choice: measured GNSS/IMU with ECU UNSUPPORTED instead of MOCK. */
    val deviceSensorMode: Boolean = false,
    /** S5: this build may offer the owner-enabled remote measurement test session. */
    val remoteTestAvailable: Boolean = false,
    /** S10: this build offers the stored permission for remote measurement changes. */
    val remotePermissionAvailable: Boolean = false,
    val remotePermission: Boolean = false,
    /** S12: display preset received from the Server (held / last problem). */
    val remoteDisplay: RemoteDisplayStatus = RemoteDisplayStatus(),
    /** S13: the Server suspended AI changes; only [RuntimeCallbacks.onResumeAiChanges] ends it. */
    val aiChangesSuspended: Boolean = false,
)

data class RuntimeCallbacks(
    val onRequestPermissions: () -> Unit = {},
    val onOpenAppSettings: () -> Unit = {},
    val onSetUsbAutoStart: (Boolean) -> Unit = {},
    val onSetGnssUpload: (Boolean) -> Unit = {},
    val onSetDeviceSensorMode: (Boolean) -> Unit = {},
    /** S5: owner turns the remote measurement test session on (current run only) or off. */
    val onRemoteTestSession: (Boolean) -> Unit = {},
    /** S10: owner allows remote measurement changes (stored) or turns them off. */
    val onSetRemotePermission: (Boolean) -> Unit = {},
    /** S12: owner shows the held display preset now (parked), or refuses it. */
    val onApplyHeldDisplay: () -> Unit = {},
    val onDismissHeldDisplay: () -> Unit = {},
    /** S13: owner ends the Server's suspension of AI changes (after a confirmation). */
    val onResumeAiChanges: () -> Unit = {},
    /** S5: owner confirms `unknown` remote commands after checking the device (never re-executed). */
    val onAcknowledgeUnknown: () -> Unit = {},
)

/**
 * All runtime settings in one column (kept for tests and reuse). The settings screen uses the
 * parts below individually: normal parts at the top, developer parts under 詳細設定 (S6).
 */
@Composable
fun RuntimeSection(ui: RuntimeUi, callbacks: RuntimeCallbacks, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PermissionSection(ui, callbacks)
        UsbAutoStartSection(ui, callbacks, showStatus = true)
        GnssUploadSection(ui, callbacks)
        RemotePermissionSection(ui, callbacks)
        RemoteSessionSection(ui, callbacks, includeAcknowledge = true)
        DeviceSensorSection(ui, callbacks)
    }
}

/** Runtime permission notes and buttons; used while parked only (no prompt from the meter). */
@Composable
fun PermissionSection(ui: RuntimeUi, callbacks: RuntimeCallbacks) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (ui.permissionNotes.isEmpty()) {
            Text("権限: 問題なし", color = MeterColors.Ok)
        } else {
            for (n in ui.permissionNotes) {
                Text("・${n.text}", color = if (n.level == NoteLevel.CAUTION) MeterColors.Caution else MeterColors.Dim)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = callbacks.onRequestPermissions, enabled = ui.canRequestPermissions) { Text("権限を許可") }
            OutlinedButton(onClick = callbacks.onOpenAppSettings) { Text("アプリ設定を開く") }
        }
        Text(
            "拒否しても記録は止まりません（位置なし=GNSS未記録、通知なし=常駐通知が非表示）。" +
                "再度表示されない場合はアプリ設定から許可してください。",
            color = MeterColors.Dim, fontSize = 13.sp,
        )
    }
}

/** USB auto start switch; [showStatus] adds the attach/auto-start diagnostics line. */
@Composable
fun UsbAutoStartSection(ui: RuntimeUi, callbacks: RuntimeCallbacks, showStatus: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("USB接続で記録を自動開始", color = MeterColors.Text, modifier = Modifier.weight(1f))
            Switch(checked = ui.usbAutoStart, onCheckedChange = callbacks.onSetUsbAutoStart)
        }
        Text(
            "アダプター接続とUSB許可で記録を開始し、自動開始した記録はアダプターが外れて" +
                "${UsbAutoStartController.DEFAULT_DETACH_GRACE_MS / 1000}秒以内に戻らなければ停止します。" +
                "手動で開始した記録は止めません。自動開始した記録は、エンジン始動前など ECU が応答しない間も最長約30分待って読み取りを始めます。" +
                "停止ボタンで止めたときは、アダプターが${UsbAutoStartController.DEFAULT_DETACH_GRACE_MS / 1000}秒以上外れてから再び接続されるまで自動開始しません。",
            color = MeterColors.Dim, fontSize = 13.sp,
        )
        if (showStatus) UsbStatusLine(ui)
    }
}

@Composable
fun UsbStatusLine(ui: RuntimeUi) {
    Text("USB: ${ui.usbStatus ?: "接続なし"}", color = MeterColors.Dim)
}

/** GNSS upload privacy switch (S3-D). */
@Composable
fun GnssUploadSection(ui: RuntimeUi, callbacks: RuntimeCallbacks) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("位置情報（GNSS）をServerへ送信", color = MeterColors.Text, modifier = Modifier.weight(1f))
            Switch(checked = ui.gnssUpload, onCheckedChange = callbacks.onSetGnssUpload)
        }
        Text(
            "OFFにしても、端末内の記録（位置情報を含む）は続きます。OFFの間に記録した位置情報と、" +
                "OFFにした時点で未送信だった位置情報はServerへ送りません。あとでONに戻しても、それらは送信されません" +
                "（ONに戻した後の記録から送信します）。送信済みのデータはServerから削除されません。" +
                "加速度・ジャイロ（IMU）とECUのデータの送信には影響しません。" +
                "位置の値を含まない記録の区切りや取得状態の通知は、OFF中も送信します。",
            color = MeterColors.Dim, fontSize = 13.sp,
        )
        if (ui.gnssUploadPending) Text("切替を反映中…（通信中の送信の完了を待っています）", color = MeterColors.Caution)
        if (ui.gnssUploadFailed) Text(gnssUploadFailureText(ui.gnssUpload), color = MeterColors.Caution)
    }
}

/** S10: stored owner permission for remote measurement changes (product builds). */
@Composable
fun RemotePermissionSection(ui: RuntimeUi, callbacks: RuntimeCallbacks) {
    if (!ui.remotePermissionAvailable) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("遠隔からの計測・表示の変更を許可", color = MeterColors.Text, modifier = Modifier.weight(1f))
            Switch(checked = ui.remotePermission, onCheckedChange = callbacks.onSetRemotePermission)
        }
        Text(
            "ONにすると、記録中だけServerから計測計画（読み取り項目と周期だけ）を受け取り、記録を続けたまま切り替えます。" +
                "設定は次の記録やアプリの再起動後も続き、OFFにすると新しい変更を受け取りません。" +
                "Serverから記録を開始・再開することや、この設定をONにすることはできません。" +
                "記録を停止すると変更も止まります。ECUを読み取れていない間は切り替えません。" +
                "切替の直後にECUを正常に読み取れなかった場合は、安全を確認できるときだけ元の計測に1回戻し、" +
                "戻せないときはその記録のECU読取を停止します（位置と加速度の記録は続きます）。" +
                "メーターの表示項目の変更も受け取ります。表示は停車を確認できてから切り替え、計測には影響しません。" +
                "OFFの間も、受け取り済みの変更の結果だけはServerへ報告します。",
            color = MeterColors.Dim, fontSize = 13.sp,
        )
        val display = ui.remoteDisplay
        val held = display.heldReason
        val problem = display.lastProblem
        if (held != null) {
            Text("保留中の表示変更: ${display.heldName ?: "不明"}（${displayReasonText(held)}）", color = MeterColors.Caution)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = callbacks.onApplyHeldDisplay, enabled = held != "vehicle_moving") { Text("停車中なので反映する") }
                OutlinedButton(onClick = callbacks.onDismissHeldDisplay) { Text("この変更を使わない") }
            }
        } else if (problem != null) {
            Text("前回の表示変更は反映していません（${displayReasonText(problem)}）", color = MeterColors.Dim)
        }
        if (ui.aiChangesSuspended) AiSuspensionSection(callbacks)
    }
}

/** S13: shown while the Server's stop instruction holds; ending it takes a confirmation on the device. */
@Composable
fun AiSuspensionSection(callbacks: RuntimeCallbacks) {
    var confirming by remember { mutableStateOf(false) }
    Text("Serverの指示により、遠隔からの計測変更を停止中です。許可をONにし直しても、アプリを再起動しても解除されません。",
        color = MeterColors.Caution)
    OutlinedButton(onClick = { confirming = true }) { Text("遠隔変更の停止を解除") }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("遠隔変更の停止を解除しますか？") },
            text = { Text("解除後は、許可がONで記録中のときに新しい計測変更を受け取ります。停止中に断った変更は実行しません。") },
            confirmButton = { TextButton(onClick = { confirming = false; callbacks.onResumeAiChanges() }) { Text("解除する") } },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("やめる") } },
        )
    }
}

/** Reasons of display delivery v1 (§6) in plain words; unknown ones are shown as they are. */
internal fun displayReasonText(reason: String): String = when (reason) {
    "vehicle_moving" -> "走行中のため停車待ち"
    "stop_state_unknown" -> "停車を確認できないため待機"
    "expired", "expired_while_held" -> "期限切れ"
    "rejected_by_user" -> "この端末で取り消し"
    "remote_changes_not_permitted" -> "許可がOFF"
    "local_safety_gate:logging_stopped_by_user" -> "記録を停止したため"
    "local_safety_gate:ai_changes_suspended" -> "Serverの停止指示中"
    "linked_plan_not_applied" -> "対象の計測変更が適用されていない"
    "display_preset_invalid" -> "表示の内容が不正または未対応"
    "display_preset_version_not_newer" -> "古い版"
    "wrong_target" -> "別の端末・車両宛て"
    "display_save_failed" -> "保存に失敗"
    else -> reason
}

/** Owner remote measurement session (S5); shown only where the build allows it. */
@Composable
fun RemoteSessionSection(ui: RuntimeUi, callbacks: RuntimeCallbacks, includeAcknowledge: Boolean) {
    if (!ui.remoteTestAvailable) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("遠隔計測変更の試験（停車中・所有者のみ）", color = MeterColors.Text)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = { callbacks.onRemoteTestSession(true) }) { Text("この記録で試験を開始") }
            OutlinedButton(onClick = { callbacks.onRemoteTestSession(false) }) { Text("終了") }
        }
        if (ui.aiChangesSuspended && !ui.remotePermissionAvailable) AiSuspensionSection(callbacks)
        if (includeAcknowledge) UnknownRemoteAckButton(callbacks)
        Text(
            "記録中のみ開始できます。開始すると、承認済みの計測計画（読み取り項目と周期だけ）をServerから受け取り、" +
                "この記録の中で切り替えます。記録の停止・別の記録・60分経過・アプリ再起動で自動的に終了します。" +
                "Serverから有効にすることはできません。状態はメーター上部に表示されます。" +
                "「結果不明」は再実行しません。端末の実際の計測状態を確認してから確認済みにしてください" +
                "（Server側は管理者が別途終結します）。",
            color = MeterColors.Dim, fontSize = 13.sp,
        )
    }
}

@Composable
fun UnknownRemoteAckButton(callbacks: RuntimeCallbacks) {
    OutlinedButton(onClick = callbacks.onAcknowledgeUnknown) { Text("結果不明の遠隔指示を確認済みにする") }
}

/** Debug/Lab acquisition mode switch (S3-C C-6); only where the build allows it. */
@Composable
fun DeviceSensorSection(ui: RuntimeUi, callbacks: RuntimeCallbacks) {
    if (!ui.deviceSensorModeAvailable) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("【debug】端末のGNSS/IMUを実測で記録", color = MeterColors.Text, modifier = Modifier.weight(1f))
            Switch(checked = ui.deviceSensorMode, onCheckedChange = callbacks.onSetDeviceSensorMode)
        }
        Text(
            "ONにすると次回の記録開始から、位置（GNSS）と加速度・ジャイロ（IMU）を端末のセンサーで実測します。" +
                "ECUは未対応のまま取得せず、アダプターへは何も送信しません。合成データは記録しません。" +
                "位置権限がない場合、GNSSは未記録になります（値を補いません）。OFFで合成データ（MOCK）に戻ります。",
            color = MeterColors.Dim, fontSize = 13.sp,
        )
    }
}

/**
 * Issue #31(1): what a failed save means, without hiding that sending can resume.
 * The choice applies in this process either way; only a restart reads the old saved value.
 */
internal fun gnssUploadFailureText(requestedOn: Boolean): String =
    if (requestedOn) {
        "位置情報の送信ONを保存できませんでした。今は送信しますが、アプリを再起動すると前回保存された設定（OFFの可能性があります）に戻ります。もう一度ONにしてください。"
    } else {
        "位置情報の送信OFFを保存できませんでした。今は送信しませんが、このままアプリを再起動すると" +
            "位置情報の送信が再開します（OFFの間の記録は送信しません）。もう一度OFFにしてください。"
    }
