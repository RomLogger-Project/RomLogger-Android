package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.enrollment.EnrollmentMessages
import io.github.zawa356.romlogger.core.enrollment.EnrollmentState

/** Pairing enrollment state shown in settings. Pure data; never holds the code or token. */
data class EnrollmentUi(
    val state: EnrollmentState = EnrollmentState.Idle,
    /** Vehicle name from the last enrollment; null for manual setup or not enrolled. */
    val vehicleDisplayName: String? = null,
    /** True when URL, IDs and a token bound to that URL are all present (sync can run). */
    val connectionConfigured: Boolean = false,
    /** Unsent records on this device (all assignments), null when unknown. */
    val pendingRecords: Long? = null,
)

data class EnrollmentCallbacks(
    /** The integrator runs the exchange off the main thread (EnrollmentController.submit blocks). */
    val onEnroll: (url: String, code: String) -> Unit = { _, _ -> },
)

/**
 * "Server URL + pairing code" registration (Issue #27). The code field uses plain
 * remember (not rememberSaveable) so the code never enters saved instance state, is
 * cleared after success, and is never copied anywhere by the app.
 */
@Composable
fun EnrollmentSection(
    ui: EnrollmentUi,
    currentServerUrl: String?,
    logging: Boolean,
    callbacks: EnrollmentCallbacks,
    modifier: Modifier = Modifier,
) {
    var url by remember(currentServerUrl) { mutableStateOf(currentServerUrl.orEmpty()) }
    var code by remember { mutableStateOf("") }
    var confirmReplace by remember { mutableStateOf(false) }
    // S6: once registered, the URL/code fields stay hidden until the owner asks to re-register.
    var reEnroll by remember { mutableStateOf(false) }
    val inProgress = ui.state == EnrollmentState.InProgress
    val alreadyConfigured = ui.connectionConfigured || ui.vehicleDisplayName != null

    LaunchedEffect(ui.state) {
        if (ui.state is EnrollmentState.Succeeded) { code = ""; confirmReplace = false; reEnroll = false }
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when {
            ui.vehicleDisplayName != null -> Text("登録済み: ${ui.vehicleDisplayName}", color = MeterColors.Ok, fontSize = 16.sp)
            ui.connectionConfigured -> Text("接続設定済み（手動設定）", color = MeterColors.Ok)
            else -> Text("未登録（ローカル記録のみ）", color = MeterColors.Caution)
        }
        if (alreadyConfigured) {
            Text(if (ui.connectionConfigured) "接続設定: 有効" else "接続設定: 未完了（再登録が必要）",
                color = if (ui.connectionConfigured) MeterColors.Ok else MeterColors.Caution)
        }
        val showForm = !alreadyConfigured || reEnroll || inProgress || ui.state is EnrollmentState.Failed
        if (!showForm) {
            Text("登録は完了しています。通常は再入力の必要はありません。", color = MeterColors.Dim, fontSize = 13.sp)
            OutlinedButton(onClick = { reEnroll = true }) { Text("別のServer・車両で登録し直す") }
        } else {
            OutlinedTextField(url, { url = it }, label = { Text("Server URL (https://...)") }, singleLine = true,
                enabled = !inProgress,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(code, { if (it.length <= 32) code = it }, label = { Text("ペアリングコード（8桁）") }, singleLine = true,
                enabled = !inProgress,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth())
            if (logging) Text("記録中は登録できません。記録を停止してから登録してください", color = MeterColors.Caution, fontSize = 13.sp)

            if (confirmReplace) {
                Text(replaceWarning(ui), color = MeterColors.Warn, fontSize = 14.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { confirmReplace = false; callbacks.onEnroll(url, code) }, enabled = !inProgress && !logging) {
                        Text("置き換えて登録")
                    }
                    OutlinedButton(onClick = { confirmReplace = false }) { Text("キャンセル") }
                }
            } else {
                Button(
                    onClick = { if (alreadyConfigured) confirmReplace = true else callbacks.onEnroll(url, code) },
                    enabled = !inProgress && !logging && code.isNotBlank() && url.isNotBlank(),
                ) { Text(if (alreadyConfigured) "登録し直す" else "登録") }
            }
        }
        EnrollmentMessages.text(ui.state)?.let { msg ->
            val color = when (ui.state) {
                is EnrollmentState.Succeeded -> MeterColors.Ok
                is EnrollmentState.Failed -> MeterColors.Warn
                else -> MeterColors.Dim
            }
            Text(msg, color = color)
        }
        Text("コードは管理者が発行します（有効期限あり・1回限り）。新しいコードが必要な場合は管理者に依頼してください。",
            color = MeterColors.Dim, fontSize = 13.sp)
    }
}

/** Shown before replacing an existing registration. */
fun replaceWarning(ui: EnrollmentUi): String {
    val current = ui.vehicleDisplayName?.let { "現在の登録（$it）" } ?: "現在の接続設定"
    val pending = ui.pendingRecords?.takeIf { it > 0 }?.let {
        "未送信の記録${it}件は端末に残ります。これまでの登録で記録した分は、新しい登録では送信されません。"
    } ?: "これまでの登録で記録した未送信データは、新しい登録では送信されません。"
    return "$current を置き換えます。$pending"
}
