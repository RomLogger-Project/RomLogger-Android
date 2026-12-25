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
import io.github.zawa356.romlogger.core.i18n.tr

/** Pairing enrollment state shown in settings. Pure data; never holds the code or token. */
data class EnrollmentUi(
    val state: EnrollmentState = EnrollmentState.Idle,
    /** Vehicle name from the last enrollment; null for manual setup or not enrolled. */
    val vehicleDisplayName: String? = null,
    /** True when URL, IDs and a token bound to that URL are all present (sync can run). */
    val connectionConfigured: Boolean = false,
    /** Unsent records on this device (all assignments), null when unknown. */
    val pendingRecords: Long? = null,
    /** Which vehicle the registration is for; only when the device has several. */
    val target: String? = null,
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
        ui.target?.let { Text(tr("対象の車両: {0}", it), color = MeterColors.Text, fontSize = 16.sp) }
        when {
            ui.vehicleDisplayName != null -> Text(tr("登録済み: {0}", ui.vehicleDisplayName), color = MeterColors.Ok, fontSize = 16.sp)
            ui.connectionConfigured -> Text(tr("接続設定済み（手動設定）"), color = MeterColors.Ok)
            else -> Text(tr("未登録（ローカル記録のみ）"), color = MeterColors.Caution)
        }
        if (alreadyConfigured) {
            if (!ui.connectionConfigured) Text(tr("接続設定が未完了です。登録し直してください。"), color = MeterColors.Caution)
        }
        val showForm = !alreadyConfigured || reEnroll || inProgress || ui.state is EnrollmentState.Failed
        if (!showForm) {
            OutlinedButton(onClick = { reEnroll = true }) { Text(tr("登録し直す")) }
        } else {
            OutlinedTextField(url, { url = it }, label = { Text("Server URL (https://...)") }, singleLine = true,
                enabled = !inProgress,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(code, { if (it.length <= 32) code = it }, label = { Text(tr("ペアリングコード（8桁）")) }, singleLine = true,
                enabled = !inProgress,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth())
            if (logging) Text(tr("記録中は登録できません。記録を停止してから登録してください"), color = MeterColors.Caution, fontSize = 13.sp)

            if (confirmReplace) {
                Text(replaceWarning(ui), color = MeterColors.Warn, fontSize = 14.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { confirmReplace = false; callbacks.onEnroll(url, code) }, enabled = !inProgress && !logging) {
                        Text(tr("置き換えて登録"))
                    }
                    OutlinedButton(onClick = { confirmReplace = false }) { Text(tr("キャンセル")) }
                }
            } else {
                Button(
                    onClick = { if (alreadyConfigured) confirmReplace = true else callbacks.onEnroll(url, code) },
                    enabled = !inProgress && !logging && code.isNotBlank() && url.isNotBlank(),
                ) { Text(if (alreadyConfigured) tr("登録し直す") else tr("登録")) }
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
        if (showForm) Hint(tr("コードはServerの管理画面で発行します。1回だけ使えます。"))
    }
}

/** Shown before replacing an existing registration. */
fun replaceWarning(ui: EnrollmentUi): String {
    val current = ui.vehicleDisplayName?.let { tr("現在の登録（{0}）", it) } ?: tr("現在の接続設定")
    val pending = ui.pendingRecords?.takeIf { it > 0 }?.let {
        tr("未送信の記録{0}件は端末に残ります。これまでの登録で記録した分は、新しい登録では送信されません。", it)
    } ?: tr("これまでの登録で記録した未送信データは、新しい登録では送信されません。")
    return tr("{0} を置き換えます。{1}", current, pending)
}
