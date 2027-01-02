package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import io.github.zawa356.romlogger.core.config.display.GaugeValueFormatter
import io.github.zawa356.romlogger.core.config.display.PressureUnit
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.service.NoteLevel
import io.github.zawa356.romlogger.vehicle.VehicleUi
import java.util.Locale

/** Pages of the settings, in the order of the menu. */
enum class SettingsPage(private val japanese: String) {
    ITEMS("計測と表示"),
    VEHICLE("車両"),
    FAULTS("故障コード"),
    LEARNING("学習値"),
    AUTOMATION("自動開始・AI"),
    SERVER("送信と登録"),
    PERMISSIONS("権限"),
    ADVANCED("詳細設定"),
    ;

    val label: String get() = tr(japanese)
}

@Composable
internal fun SectionTitle(text: String) {
    Text(text, color = MeterColors.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 10.dp))
}

/** One short explanation, only where the label alone is not enough. */
@Composable
internal fun Hint(text: String) = Text(text, color = MeterColors.GaugeText, fontSize = 15.sp)

/** Name of a display preset in every list. */
internal fun displayPresetLabel(id: String, p: DisplayPreset): String = if (id == p.presetId) tr(p.name) else tr("受信: {0}", p.name)

private class Choice(val id: String, val title: String, val detail: String?)

/** Cards to choose one of; a tap applies the choice at once. */
@Composable
private fun ChoiceCards(choices: List<Choice>, selected: String, columns: Int, enabled: Boolean, onSelect: (String) -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    for (row in choices.chunked(columns)) {
        Row(Modifier.fillMaxWidth().height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (c in row) {
                val on = c.id == selected
                Column(
                    Modifier.weight(1f).fillMaxHeight().clip(shape).background(MeterColors.Panel)
                        .border(3.dp, if (on) MeterColors.Value else MeterColors.Panel, shape)
                        .selectable(selected = on, enabled = enabled, role = Role.RadioButton) { if (!on) onSelect(c.id) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(c.title, color = MeterColors.Text, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                    c.detail?.let { Text(it, color = MeterColors.GaugeText, fontSize = 14.sp, lineHeight = 19.sp) }
                }
            }
            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/**
 * Settings (used while parked): a menu of pages beside the open page (narrow screens: above it). A choice
 * or switch applies at once; only typed values have a save button. The stored token is never displayed.
 * Changes apply to future data only. Persists nothing itself: values go to the callbacks.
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
    garage: GarageUi = GarageUi(),
    garageCallbacks: GarageCallbacks = GarageCallbacks(),
) {
    val logging = loggerState == LoggerState.LOGGING || loggerState == LoggerState.STARTING
    // No settings writes while an enrollment is switching the connection (would race with it).
    val enrolling = enrollment.state == io.github.zawa356.romlogger.core.enrollment.EnrollmentState.InProgress
    val pages = SettingsPage.entries.filter {
        when (it) {
            SettingsPage.VEHICLE, SettingsPage.FAULTS -> vehicle != null
            SettingsPage.LEARNING -> vehicle?.learning?.addonName != null
            else -> true
        }
    }
    // What is missing before the first recording comes first.
    var page by rememberSaveable { mutableStateOf(if (vehicle != null && !vehicle.safetyAcknowledged) SettingsPage.VEHICLE else SettingsPage.ITEMS) }
    val attention = buildSet {
        if (vehicle != null && vehicle.startBlockers.isNotEmpty()) add(SettingsPage.VEHICLE)
        if (vehicle != null && vehicle.faults.latest?.new?.isNotEmpty() == true) add(SettingsPage.FAULTS)
        if (sync?.authError != null) add(SettingsPage.SERVER)
        if (runtime.permissionNotes.any { it.level == NoteLevel.CAUTION }) add(SettingsPage.PERMISSIONS)
    }

    @Composable
    fun Content(columns: Int, modifier: Modifier) = key(page) { // every page starts at its top
        Column(modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (page) {
                SettingsPage.ITEMS -> ItemsPage(settings, displayPresets, measurementProfileIds, columns, logging, enrolling, vehicle, vehicleCallbacks, profileLabel, onSaveSettings)
                SettingsPage.VEHICLE -> if (vehicle != null) {
                    if (!vehicle.safetyAcknowledged) VehicleSafetyCard(vehicleCallbacks)
                    GarageSection(garage, !logging && !enrolling, garageCallbacks)
                    VehicleSection(vehicle, logging, vehicleCallbacks)
                }
                SettingsPage.FAULTS -> if (vehicle != null) FaultSection(vehicle, logging, vehicleCallbacks)
                SettingsPage.LEARNING -> if (vehicle != null) LearningSection(vehicle, logging, vehicleCallbacks)
                SettingsPage.AUTOMATION -> {
                    UsbAutoStartSection(runtime, runtimeCallbacks, showStatus = false)
                    RemotePermissionSection(runtime, runtimeCallbacks)
                    RemoteSessionSection(runtime, runtimeCallbacks, includeAcknowledge = false)
                }
                SettingsPage.SERVER -> {
                    if (sync != null) SyncStateSection(sync)
                    GnssUploadSection(runtime, runtimeCallbacks)
                    SectionTitle(tr("端末登録"))
                    EnrollmentSection(enrollment, settings.serverBaseUrl, logging, enrollmentCallbacks)
                }
                SettingsPage.PERMISSIONS -> PermissionSection(runtime, runtimeCallbacks)
                SettingsPage.ADVANCED -> AdvancedPage(settings, tokenConfigured, logging, enrolling, runtime, runtimeCallbacks, vehicle, vehicleCallbacks, sync, onSaveSettings, onSaveToken)
            }
        }
    }

    Column(modifier.fillMaxSize().background(MeterColors.Background)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text(tr("← メーター"), fontSize = 18.sp) }
            Text(tr("設定"), color = MeterColors.Text, fontSize = 24.sp, fontWeight = FontWeight.Bold)
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            if (maxWidth >= 700.dp) {
                val columns = if (maxWidth >= 1000.dp) 3 else 2
                Row(Modifier.fillMaxSize()) {
                    Column(Modifier.width(210.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (p in pages) PageTab(p, p == page, p in attention, Modifier.fillMaxWidth()) { page = p }
                    }
                    Content(columns, Modifier.weight(1f).fillMaxHeight())
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), Arrangement.spacedBy(4.dp)) {
                        for (p in pages) PageTab(p, p == page, p in attention) { page = p }
                    }
                    Content(1, Modifier.weight(1f).fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun PageTab(page: SettingsPage, selected: Boolean, attention: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(
        modifier.clip(RoundedCornerShape(10.dp)).background(if (selected) MeterColors.Track else MeterColors.Background)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick).padding(horizontal = 14.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(page.label, color = if (selected) MeterColors.Value else MeterColors.Text, fontSize = 19.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal, maxLines = 1)
        if (attention) Text("!", color = MeterColors.Caution, fontSize = 19.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ColumnScope.ItemsPage(
    settings: AppSettings,
    displayPresets: List<Pair<String, DisplayPreset>>,
    measurementProfileIds: List<String>,
    columns: Int,
    logging: Boolean,
    enrolling: Boolean,
    vehicle: VehicleUi?,
    vehicleCallbacks: VehicleCallbacks,
    profileLabel: (String) -> String,
    onSaveSettings: (AppSettings) -> Unit,
) {
    var pickingItems by remember { mutableStateOf(false) }
    var arranging by remember { mutableStateOf(false) }
    SectionTitle(tr("画面に出す項目"))
    ChoiceCards(displayPresets.map { (id, p) -> Choice(id, displayPresetLabel(id, p), p.widgets.joinToString(tr("、")) { tr(it.label) }.ifEmpty { null }) },
        settings.activeDisplayPresetId, columns, !enrolling) { onSaveSettings(settings.copy(activeDisplayPresetId = it)) }

    SectionTitle(tr("圧力の単位"))
    ChoiceCards(PressureUnit.entries.map { Choice(it.name, it.text, null) }, settings.pressureUnit.name, PressureUnit.entries.size, !enrolling) {
        onSaveSettings(settings.copy(pressureUnit = PressureUnit.parse(it)))
    }

    SectionTitle(tr("記録する項目"))
    val remote = settings.remoteProfile?.takeIf { vehicle != null }
    val offered = listOfNotNull(remote?.profileId) + measurementProfileIds.filter { it != SelectedItems.ID || settings.selectedEcuParameters.isNotEmpty() }
    ChoiceCards(offered.map { id ->
        Choice(id, profileLabel(id), listOfNotNull(
            if (id == SelectedItems.ID) tr("{0}項目", settings.selectedEcuParameters.size) else null,
            if (id == remote?.profileId) tr("{0}項目", remote.ecuParameters.size) else null,
            vehicle?.expectedHz?.get(id)?.let { String.format(Locale.ROOT, tr("毎秒 約%.0f回"), it) },
        ).joinToString(tr("、")).ifEmpty { null })
    }, settings.activeMeasurementProfileId, columns, !enrolling) { onSaveSettings(settings.copy(activeMeasurementProfileId = it)) }
    if (logging) Hint(tr("記録する項目の変更は、次の記録から使います。"))

    if (vehicle == null) return
    SectionTitle(tr("自分で選ぶ"))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = { pickingItems = true }, enabled = vehicle.params.isNotEmpty() && !enrolling) { Text(tr("項目を選ぶ")) }
        OutlinedButton(onClick = { arranging = true }, enabled = settings.selectedDisplayParameters.isNotEmpty() && !enrolling) { Text(tr("順番と形を変える")) }
    }
    if (vehicle.params.isEmpty()) Hint(tr("定義XMLを読み込むと選べます。"))
    if (pickingItems) {
        ItemPickerDialog(vehicle.params, settings.selectedEcuParameters, settings.selectedDisplayParameters, vehicleCallbacks.expectedHzOf,
            onDismiss = { pickingItems = false },
            onSave = { measured, displayed ->
                pickingItems = false
                // Items that stay keep the order the user gave them.
                val kept = settings.selectedDisplayParameters.filter { it in displayed }
                onSaveSettings(settings.copy(selectedEcuParameters = measured, selectedDisplayParameters = kept + (displayed - kept.toSet()),
                    activeMeasurementProfileId = SelectedItems.ID,
                    activeDisplayPresetId = if (displayed.isEmpty()) settings.activeDisplayPresetId else SelectedItems.ID))
            })
    }
    if (arranging) {
        ItemArrangeDialog(settings.selectedDisplayParameters, settings.selectedDisplayStyles, vehicleCallbacks.widgetOf,
            name = { id -> vehicle.params.firstOrNull { it.parameterId == id }?.let { itemName(it.name) } ?: id },
            onDismiss = { arranging = false },
            onSave = { order, styles ->
                arranging = false
                onSaveSettings(settings.copy(selectedDisplayParameters = order, selectedDisplayStyles = styles, activeDisplayPresetId = SelectedItems.ID))
            })
    }
}

/** Sync state (from the meter state; never contains the token). */
@Composable
private fun SyncStateSection(sync: SyncUi) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionTitle(tr("送信"))
        Text(syncLabel(sync.phase), color = syncColor(sync.phase))
        Text(tr("未送信: {0}", sync.pendingRecords?.let { tr("{0}件", it) } ?: tr("不明")), color = MeterColors.Text)
        if (sync.quarantined > 0) Text(tr("送信できない記録: {0}件", sync.quarantined), color = MeterColors.Caution)
        Text(tr("最後の送信: {0}", sync.lastAckAgeMs?.let { tr("{0}前", GaugeValueFormatter.ageText(it)) } ?: tr("なし")), color = MeterColors.Text)
        sync.authError?.let { Text(tr("認証エラー: {0}（登録し直してください）", it), color = MeterColors.Warn) }
    }
}

/** Typed connection values, the token, retention and the developer switches. */
@Composable
private fun AdvancedPage(
    settings: AppSettings,
    tokenConfigured: Boolean,
    logging: Boolean,
    enrolling: Boolean,
    runtime: RuntimeUi,
    runtimeCallbacks: RuntimeCallbacks,
    vehicle: VehicleUi?,
    vehicleCallbacks: VehicleCallbacks,
    sync: SyncUi?,
    onSaveSettings: (AppSettings) -> Unit,
    onSaveToken: (String) -> Unit,
) {
    // Keyed by the form fields only: switches stored in AppSettings outside the form must not discard unsaved edits.
    val initial = remember(settings) { SettingsForm.fromSettings(settings) }
    var url by remember(initial) { mutableStateOf(initial.serverBaseUrl) }
    var device by remember(initial) { mutableStateOf(initial.deviceId) }
    var vehicleId by remember(initial) { mutableStateOf(initial.vehicleId) }
    var days by remember(initial) { mutableStateOf(initial.ackedRetentionDays) }
    var token by remember { mutableStateOf("") }
    var tokenMessage by remember { mutableStateOf<String?>(null) }
    var daysResult by remember { mutableStateOf<List<String>?>(null) }
    var connectionResult by remember { mutableStateOf<List<String>?>(null) }
    // Each button saves its own fields only; an empty list means saved.
    fun save(input: SettingsFormInput): List<String> = when (val r = SettingsForm.validate(input, settings)) {
        is SettingsFormResult.Valid -> { onSaveSettings(r.settings); emptyList() }
        is SettingsFormResult.Invalid -> r.errors
    }

    @Composable
    fun Result(errors: List<String>?) {
        if (errors != null && errors.isEmpty()) Text(tr("保存しました"), color = MeterColors.Ok)
        for (e in errors.orEmpty()) Text(e, color = MeterColors.Warn)
    }

    if (vehicle != null) RiskySection(vehicle, vehicleCallbacks)
    if (vehicle != null) DebugModeSection(vehicle, logging, vehicleCallbacks)
    DeviceSensorSection(runtime, runtimeCallbacks)
    UsbStatusLine(runtime)
    sync?.lastError?.let { Text(tr("同期の最終エラー: {0}", it), color = MeterColors.GaugeText) }
    if (runtime.remoteTestAvailable || runtime.remotePermissionAvailable) UnknownRemoteAckButton(runtimeCallbacks)

    SectionTitle(tr("データ保持"))
    OutlinedTextField(days, { days = it; daysResult = null }, label = { Text(tr("送信済みデータの保持日数")) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
    Button(enabled = !enrolling, onClick = { daysResult = save(initial.copy(ackedRetentionDays = days)) }) { Text(tr("保持日数を保存")) }
    Result(daysResult)

    SectionTitle(tr("手動接続"))
    OutlinedTextField(url, { url = it; connectionResult = null }, label = { Text(tr("Server URL（手動）")) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
    OutlinedTextField(device, { device = it; connectionResult = null }, label = { Text(tr("端末ID (UUID)")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    OutlinedTextField(vehicleId, { vehicleId = it; connectionResult = null }, label = { Text(tr("車両ID (UUID)")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Button(enabled = !enrolling, onClick = { connectionResult = save(initial.copy(serverBaseUrl = url, deviceId = device, vehicleId = vehicleId)) }) { Text(tr("手動接続設定を保存")) }
    Result(connectionResult)

    SectionTitle(tr("端末トークン"))
    Text(if (tokenConfigured) tr("設定済み") else tr("未設定"), color = if (tokenConfigured) MeterColors.Ok else MeterColors.Caution)
    OutlinedTextField(token, { token = it }, label = { Text(tr("新しいトークン（上書き）")) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth())
    Button(enabled = !enrolling, onClick = {
        val err = SettingsForm.tokenError(token)
        if (err == null) {
            onSaveToken(token)
            token = ""
            tokenMessage = tr("トークンを保存しました")
        } else {
            tokenMessage = err
        }
    }) { Text(tr("トークンを保存")) }
    tokenMessage?.let { Text(it, color = MeterColors.GaugeText) }
}
