package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.data.VehicleGarage

data class GarageVehicleUi(
    val id: String,
    /** From the registration, else what the owner called it. */
    val name: String,
    val registered: Boolean = false,
    /** Null when unknown. */
    val pendingRecords: Long? = null,
)

data class GarageUi(val vehicles: List<GarageVehicleUi> = emptyList(), val activeId: String? = null, val message: String? = null) {
    val active: GarageVehicleUi? get() = vehicles.firstOrNull { it.id == activeId }

    /** With one vehicle there is nothing to mix up. */
    val nameToShow: String? get() = active?.name?.takeIf { vehicles.size > 1 }
}

data class GarageCallbacks(
    val onSelect: (id: String) -> Unit = {},
    /** Adds a vehicle and uses it. */
    val onAdd: (name: String) -> Unit = {},
    val onRemove: (id: String) -> Unit = {},
)

/** The vehicles of this device; a tap uses another one from now on. */
@Composable
fun GarageSection(ui: GarageUi, enabled: Boolean, callbacks: GarageCallbacks) {
    var adding by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle(tr("記録する車両"))
        val shape = RoundedCornerShape(10.dp)
        for (v in ui.vehicles) {
            val on = v.id == ui.activeId
            Row(
                Modifier.fillMaxWidth().clip(shape).background(MeterColors.Panel).border(3.dp, if (on) MeterColors.Value else MeterColors.Panel, shape)
                    .selectable(selected = on, enabled = enabled, role = Role.RadioButton) { if (!on) callbacks.onSelect(v.id) }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(v.name, color = MeterColors.Text, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                    Text(listOfNotNull(tr("使用中").takeIf { on }, if (v.registered) tr("登録済み") else tr("未登録"),
                        v.pendingRecords?.takeIf { it > 0 }?.let { tr("未送信 {0}件", it) }).joinToString(tr("・")),
                        color = MeterColors.GaugeText, fontSize = 14.sp)
                }
                if (!on) TextButton(onClick = { removing = v.id; adding = false }, enabled = enabled) { Text(tr("削除")) }
            }
            if (!on && removing == v.id) RemoveConfirmation(v, enabled, { removing = null }) { removing = null; callbacks.onRemove(v.id) }
        }
        ui.message?.let { Text(it, color = MeterColors.Caution) }
        if (adding) {
            var name by remember { mutableStateOf("") }
            OutlinedTextField(name, { name = it.take(VehicleGarage.MAX_NAME) }, label = { Text(tr("車両の名前")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { adding = false; callbacks.onAdd(name) }, enabled = enabled && name.isNotBlank()) { Text(tr("追加して切り替える")) }
                OutlinedButton(onClick = { adding = false }) { Text(tr("キャンセル")) }
            }
        } else OutlinedButton(onClick = { adding = true; removing = null }, enabled = enabled) { Text(tr("車両を追加")) }
        if (ui.vehicles.size > 1) Hint(tr("アダプター、定義XML、登録、項目は車両ごとに保存します。"))
    }
}

/** What is lost, before a vehicle is removed. */
@Composable
private fun RemoveConfirmation(v: GarageVehicleUi, enabled: Boolean, onCancel: () -> Unit, onRemove: () -> Unit) {
    Text(tr("{0} を削除しますか", v.name), color = MeterColors.Text, fontWeight = FontWeight.Bold)
    Text(tr("この車両の登録、アダプター、定義XMLを端末から消します。"), color = MeterColors.Text)
    v.pendingRecords?.takeIf { it > 0 }?.let { Text(tr("未送信の記録{0}件は、Serverへ送られなくなります。", it), color = MeterColors.Warn) }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(onClick = onRemove, enabled = enabled) { Text(tr("削除する")) }
        OutlinedButton(onClick = onCancel) { Text(tr("キャンセル")) }
    }
}
