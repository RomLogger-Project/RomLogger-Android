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
import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.config.display.DisplayPreset
import io.github.zawa356.romlogger.vehicle.VehicleUi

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

/** S6: sync state for the settings screen (from the meter state; never contains the token). */
@Composable
private fun SyncStateSection(sync: SyncUi) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(syncLabel(sync.phase), color = syncColor(sync.phase))
        Text("未送信: ${sync.pendingRecords?.let { "${it}件" } ?: "不明"}", color = MeterColors.Text)
        if (sync.quarantined > 0) Text("隔離: ${sync.quarantined}件（送信できない記録）", color = MeterColors.Caution)
        Text("最終ACK: ${sync.lastAckAgeMs?.let { "${io.github.zawa356.romlogger.core.config.display.GaugeValueFormatter.ageText(it)}前" } ?: "なし"}",
            color = MeterColors.Dim)
        sync.authError?.let { Text("認証エラー: $it（登録し直してください）", color = MeterColors.Warn) }
        Text("通信できない間も記録は端末内に保存され、つながると自動で再送します。", color = MeterColors.Dim, fontSize = 13.sp)
    }
}

/**
 * Settings (used while parked). Persists nothing itself: it validates and hands values to
 * the callbacks. The stored token is never displayed; only "設定済み/未設定" is shown and
 * the input field starts empty. Changes apply to future data only.
 *
 * S6 order: recording, vehicle safety (first use), vehicle name, presets, vehicle/definition
 * (only with the vehicle feature), GNSS upload, USB auto start, remote, sync, permissions,
 * enrollment; developer items (manual connection, IDs, token, USB diagnostics, error details,
 * Lab acquisition switch, unknown remote ack, retention) under a collapsed 詳細設定.
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    tokenConfigured: Boolean,
    displayPresets: List<Pair<String, DisplayPreset>>,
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
    vehicle: VehicleUi? = null,
    vehicleCallbacks: VehicleCallbacks = VehicleCallbacks(),
    sync: SyncUi? = null,
    profileLabel: (String) -> String = { it },
) {
    // Keyed by the form fields only: switches stored in AppSettings outside the form (e.g. the
    // debug device-sensor mode) must not discard unsaved edits.
    val initial = remember(settings) { SettingsForm.fromSettings(settings) }
    var url by remember(initial) { mutableStateOf(initial.serverBaseUrl) }
    var device by remember(initial) { mutableStateOf(initial.deviceId) }
    var vehicleId by remember(initial) { mutableStateOf(initial.vehicleId) }
    var days by remember(initial) { mutableStateOf(initial.ackedRetentionDays) }
    var presetId by remember(initial) { mutableStateOf(initial.displayPresetId) }
    var profileId by remember(initial) { mutableStateOf(initial.measurementProfileId) }
    var errors by remember { mutableStateOf(emptyList<String>()) }
    var message by remember { mutableStateOf<String?>(null) }
    var token by remember { mutableStateOf("") }
    var tokenMessage by remember { mutableStateOf<String?>(null) }
    var pickingItems by remember { mutableStateOf(false) }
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
            // Review P1-3: also not while an adapter check / definition import runs (the service enforces it too).
            Button(onClick = onStart, enabled = !logging && vehicle?.busy != true) { Text("記録開始") }
            OutlinedButton(onClick = onStop, enabled = logging) { Text("記録停止") }
        }
        Text("登録しなくても端末内に記録できます。", color = MeterColors.Dim, fontSize = 13.sp)

        if (vehicle != null && !vehicle.safetyAcknowledged) VehicleSafetyCard(vehicleCallbacks)

        SectionTitle("車両")
        Text("車両名: ${enrollment.vehicleDisplayName ?: "未登録"}", color = MeterColors.Text)

        SectionTitle("計測プリセット")
        val offeredProfiles = measurementProfileIds.filter { it != SelectedItems.ID || settings.selectedEcuParameters.isNotEmpty() }
        if (offeredProfiles.isEmpty()) {
            Text("選択可能なプロファイルなし", color = MeterColors.Dim)
        } else {
            RadioList(offeredProfiles, profileId, label = { id ->
                profileLabel(id) + (vehicle?.expectedHz?.get(id)?.let { String.format(java.util.Locale.ROOT, "（見込み 毎秒 約%.0f回）", it) } ?: "")
            }) { profileId = it }
        }
        if (vehicle != null) {
            OutlinedButton(onClick = { pickingItems = true }, enabled = vehicle.params.isNotEmpty() && !enrolling) { Text("項目を選ぶ") }
            Text(if (vehicle.params.isEmpty()) "定義XMLを読み込むと、計測・表示する項目を自由に選べます。"
                else "定義XMLにある項目から、計測する項目と画面に出す項目を自由に選べます。", color = MeterColors.Dim, fontSize = 13.sp)
            if (pickingItems) {
                ItemPickerDialog(vehicle.params, settings.selectedEcuParameters, settings.selectedDisplayParameters, vehicleCallbacks.expectedHzOf,
                    onDismiss = { pickingItems = false },
                    onSave = { measured, displayed ->
                        pickingItems = false
                        errors = emptyList()
                        message = "選んだ項目を保存しました"
                        onSaveSettings(settings.copy(selectedEcuParameters = measured, selectedDisplayParameters = displayed,
                            activeMeasurementProfileId = SelectedItems.ID,
                            activeDisplayPresetId = if (displayed.isEmpty()) settings.activeDisplayPresetId else SelectedItems.ID))
                    })
            }
        }
        SectionTitle("表示プリセット")
        RadioList(displayPresets.map { it.first }, presetId,
            label = { id ->
                displayPresets.firstOrNull { it.first == id }?.let { (_, p) -> if (id == p.presetId) p.name else "受信した表示: ${p.name}" } ?: id
            }) { presetId = it }
        Text("計測プリセットは記録する項目、表示プリセットは画面に出す項目です（表示しない項目も記録されます）。" +
            "設定変更はこれ以降のログにのみ適用されます（過去の記録は変更しません）。", color = MeterColors.Dim, fontSize = 13.sp)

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

        if (vehicle != null) {
            SectionTitle("実車（ECU・読み取り専用）")
            VehicleSection(vehicle, logging, vehicleCallbacks)
        }

        SectionTitle("位置送信")
        GnssUploadSection(runtime, runtimeCallbacks)

        SectionTitle("USB自動開始")
        UsbAutoStartSection(runtime, runtimeCallbacks, showStatus = false)

        if (runtime.remoteTestAvailable || runtime.remotePermissionAvailable) {
            SectionTitle("遠隔機能")
            RemotePermissionSection(runtime, runtimeCallbacks)
            RemoteSessionSection(runtime, runtimeCallbacks, includeAcknowledge = false)
        }

        if (sync != null) {
            SectionTitle("同期状態")
            SyncStateSection(sync)
        }

        SectionTitle("権限")
        PermissionSection(runtime, runtimeCallbacks)

        SectionTitle("端末登録")
        EnrollmentSection(enrollment, settings.serverBaseUrl, logging, enrollmentCallbacks)

        TextButton(onClick = { showAdvanced = !showAdvanced }) {
            Text(if (showAdvanced) "▼ 詳細設定（開発者向け）" else "▶ 詳細設定（開発者向け）", fontSize = 16.sp)
        }
        if (showAdvanced) {
            SectionTitle("データ保持")
            OutlinedTextField(days, { days = it }, label = { Text("ACK済みデータ保持日数") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
            Text("保持日数は上の「設定を保存」で保存されます。", color = MeterColors.Dim, fontSize = 13.sp)

            SectionTitle("手動接続")
            Text("通常はペアリングコードで登録してください。手動の値は下の「手動接続設定を保存」で保存されます（検証エラーは上に表示）。", color = MeterColors.Dim, fontSize = 13.sp)
            OutlinedTextField(url, { url = it }, label = { Text("Server URL（手動）") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(device, { device = it }, label = { Text("端末ID (UUID)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(vehicleId, { vehicleId = it }, label = { Text("車両ID (UUID)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            // Manual save changes only the connection; other unsaved edits are not included.
            Button(onClick = {
                val input = SettingsFormInput(url, device, vehicleId, initial.ackedRetentionDays, initial.displayPresetId, initial.measurementProfileId)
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

            SectionTitle("診断")
            UsbStatusLine(runtime)
            sync?.lastError?.let { Text("同期の最終エラー: $it", color = MeterColors.Dim) }
            DeviceSensorSection(runtime, runtimeCallbacks)
            if (vehicle != null) DebugModeSection(vehicle, logging, vehicleCallbacks)
            if (runtime.remoteTestAvailable || runtime.remotePermissionAvailable) UnknownRemoteAckButton(runtimeCallbacks)
        }
    }
}
