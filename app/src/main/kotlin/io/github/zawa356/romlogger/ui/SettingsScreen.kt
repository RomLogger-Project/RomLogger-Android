package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.config.AppSettings
import io.github.zawa356.romlogger.core.config.display.DisplayPreset

@Composable
private fun SectionTitle(text: String) {
    Text(text, color = MeterColors.Text, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
}

@Composable
private fun <T> RadioList(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Column {
        for (o in options) {
            Row(
                Modifier.fillMaxWidth().selectable(selected = o == selected, onClick = { onSelect(o) }, role = Role.RadioButton)
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = o == selected, onClick = null)
                Text(label(o), color = MeterColors.Text, modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
}

/**
 * Settings (used while parked). Persists nothing itself: it validates and hands values to
 * the callbacks. The stored token is never displayed; only "設定済み/未設定" is shown and
 * the input field starts empty. Changes apply to future data only.
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    tokenConfigured: Boolean,
    displayPresets: List<DisplayPreset>,
    measurementProfileIds: List<String>,
    loggerState: LoggerState,
    onSaveSettings: (AppSettings) -> Unit,
    onSaveToken: (String) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    runtime: RuntimeUi = RuntimeUi(),
    runtimeCallbacks: RuntimeCallbacks = RuntimeCallbacks(),
    enrollment: EnrollmentUi = EnrollmentUi(),
    enrollmentCallbacks: EnrollmentCallbacks = EnrollmentCallbacks(),
) {
    // Keyed by the form fields only: switches stored in AppSettings outside the form (e.g. the
    // debug device-sensor mode) must not discard unsaved edits.
    val initial = remember(settings) { SettingsForm.fromSettings(settings) }
    var url by remember(initial) { mutableStateOf(initial.serverBaseUrl) }
    var device by remember(initial) { mutableStateOf(initial.deviceId) }
    var vehicle by remember(initial) { mutableStateOf(initial.vehicleId) }
    var days by remember(initial) { mutableStateOf(initial.ackedRetentionDays) }
    var presetId by remember(initial) { mutableStateOf(initial.displayPresetId) }
    var profileId by remember(initial) { mutableStateOf(initial.measurementProfileId) }
    var errors by remember { mutableStateOf(emptyList<String>()) }
    var message by remember { mutableStateOf<String?>(null) }
    var token by remember { mutableStateOf("") }
    var tokenMessage by remember { mutableStateOf<String?>(null) }
    var showAdvanced by remember { mutableStateOf(false) }
    val logging = loggerState == LoggerState.LOGGING || loggerState == LoggerState.STARTING
    // No settings writes while an enrollment is switching the connection (would race with it).
    val enrolling = enrollment.state == io.github.zawa356.romlogger.core.enrollment.EnrollmentState.InProgress

    Column(
        modifier.fillMaxSize().background(MeterColors.Background).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← メーター", fontSize = 16.sp) }
            Text("設定", color = MeterColors.Text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        }

        SectionTitle("記録")
        Text("状態: ${loggerLabel(loggerState)}", color = loggerColor(loggerState))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onStart, enabled = !logging) { Text("記録開始") }
            OutlinedButton(onClick = onStop, enabled = logging) { Text("記録停止") }
        }

        SectionTitle("権限・USB")
        RuntimeSection(runtime, runtimeCallbacks)

        SectionTitle("端末登録")
        EnrollmentSection(enrollment, settings.serverBaseUrl, logging, enrollmentCallbacks)

        SectionTitle("データ保持")
        OutlinedTextField(days, { days = it }, label = { Text("ACK済みデータ保持日数") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())

        SectionTitle("表示プリセット")
        RadioList(displayPresets.map { it.presetId }, presetId,
            label = { id -> displayPresets.firstOrNull { it.presetId == id }?.name ?: id }) { presetId = it }

        SectionTitle("計測プロファイル")
        if (measurementProfileIds.isEmpty()) {
            Text("選択可能なプロファイルなし", color = MeterColors.Dim)
        } else {
            RadioList(measurementProfileIds, profileId, label = { it }) { profileId = it }
        }
        Text("設定変更はこれ以降のログにのみ適用されます（過去の記録は変更しません）。", color = MeterColors.Dim, fontSize = 13.sp)

        // Normal save keeps the stored connection; unsaved manual-connection edits are not included.
        Button(onClick = {
            val input = SettingsFormInput(initial.serverBaseUrl, initial.deviceId, initial.vehicleId, days, presetId, profileId)
            when (val r = SettingsForm.validate(input, settings)) {
                is SettingsFormResult.Valid -> { errors = emptyList(); message = "保存しました"; onSaveSettings(r.settings) }
                is SettingsFormResult.Invalid -> { errors = r.errors; message = null }
            }
        }, enabled = !enrolling) { Text("設定を保存") }
        for (e in errors) Text("・$e", color = MeterColors.Warn)
        message?.let { Text(it, color = MeterColors.Ok) }

        TextButton(onClick = { showAdvanced = !showAdvanced }) {
            Text(if (showAdvanced) "▼ 開発者向け詳細設定（手動接続）" else "▶ 開発者向け詳細設定（手動接続）", fontSize = 16.sp)
        }
        if (showAdvanced) {
            Text("通常はペアリングコードで登録してください。手動の値は下の「手動接続設定を保存」で保存されます（検証エラーは上に表示）。", color = MeterColors.Dim, fontSize = 13.sp)
            OutlinedTextField(url, { url = it }, label = { Text("Server URL（手動）") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(device, { device = it }, label = { Text("端末ID (UUID)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(vehicle, { vehicle = it }, label = { Text("車両ID (UUID)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            // Manual save changes only the connection; other unsaved edits are not included.
            Button(onClick = {
                val input = SettingsFormInput(url, device, vehicle, initial.ackedRetentionDays, initial.displayPresetId, initial.measurementProfileId)
                when (val r = SettingsForm.validate(input, settings)) {
                    is SettingsFormResult.Valid -> { errors = emptyList(); message = "保存しました"; onSaveSettings(r.settings) }
                    is SettingsFormResult.Invalid -> { errors = r.errors; message = null }
                }
            }, enabled = !enrolling) { Text("手動接続設定を保存") }

            SectionTitle("端末トークン")
            Text(if (tokenConfigured) "トークン: 設定済み（表示しません）" else "トークン: 未設定",
                color = if (tokenConfigured) MeterColors.Ok else MeterColors.Caution)
            OutlinedTextField(token, { token = it }, label = { Text("新しいトークン（上書き）") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth())
            Button(enabled = !enrolling, onClick = {
                val err = SettingsForm.tokenError(token)
                if (err == null) {
                    onSaveToken(token)
                    token = ""
                    tokenMessage = "トークンを保存しました"
                } else {
                    tokenMessage = err
                }
            }) { Text("トークンを保存") }
            tokenMessage?.let { Text(it, color = MeterColors.Dim) }
        }
    }
}
