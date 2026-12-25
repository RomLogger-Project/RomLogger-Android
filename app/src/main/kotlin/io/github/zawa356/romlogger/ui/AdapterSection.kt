package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.j2534.product.MakerSet
import io.github.zawa356.romlogger.vehicle.BluetoothLinkChoice
import io.github.zawa356.romlogger.vehicle.VehicleSourceMode
import io.github.zawa356.romlogger.vehicle.VehicleUi

private val ADAPTERS get() = listOf(
    VehicleSourceMode.OPENPORT to tr("OpenPort（K-Line）"),
    VehicleSourceMode.ELM327_BLUETOOTH to tr("Bluetooth（ELM327）"),
    VehicleSourceMode.OPENPORT_CAN to tr("OpenPort（CAN）"),
)

private val LINKS get() = listOf(BluetoothLinkChoice.AUTO to tr("自動"), BluetoothLinkChoice.CLASSIC to "Classic", BluetoothLinkChoice.BLE to "BLE")

internal fun makerSetText(s: MakerSet): String = if (s.fromDefinitionFile) tr("{0} {1}（定義ファイルの項目）", s.make, s.scope) else tr("{0} {1}（{2}項目{3}）", s.make, s.scope, s.published + s.predicted, if (s.predicted > 0) tr("、うち推定{0}", s.predicted) else "")

private val NO_MAKER_SET: String get() = tr("使わない")

/** rc.7: which adapter reads the car, and what the OBD ones need. The check button and its result belong to every adapter. */
@Composable
fun AdapterSection(ui: VehicleUi, logging: Boolean, callbacks: VehicleCallbacks, modifier: Modifier = Modifier) {
    val idle = !logging && !ui.busy
    val obd = ui.obd
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle(tr("アダプター"))
        for ((mode, label) in ADAPTERS) Choice(label, ui.mode == mode, idle) { callbacks.onSetSourceMode(mode) }
        Hint(tr("OpenPort（CAN）は、CAN通信の車だけで使ってください。"))

        if (ui.mode == VehicleSourceMode.ELM327_BLUETOOTH) {
            SectionTitle(tr("使うアダプター"))
            when {
                obd.permissionMissing -> {
                    Note(tr("Bluetooth の許可が必要です"), problem = true)
                    Action(tr("許可する"), idle, callbacks.onRequestBluetoothPermission)
                }
                obd.bluetoothOff -> Note(tr("端末の Bluetooth をオンにしてください"), problem = true)
            }
            for (d in obd.devices) {
                Choice(d.name + if (d.paired) tr("（ペアリング済み）") else "", obd.selectedKey == d.key, idle) { callbacks.onSelectBluetoothDevice(d.key) }
            }
            if (!obd.permissionMissing && !obd.bluetoothOff) {
                Action(if (obd.scanning) tr("検索中…") else tr("ほかのアダプターを探す"), idle, callbacks.onScanBluetooth)
            }
            SectionTitle(tr("つなぎ方"))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                for ((link, label) in LINKS) Choice(label, obd.link == link, idle, Modifier) { callbacks.onSetBluetoothLink(link) }
            }
        }

        Action(tr("アダプターを確認"), idle, callbacks.onCheckAdapter)
        Text(ui.adapterLine, color = if (ui.adapterOk) MeterColors.Ok else MeterColors.Caution, fontSize = 16.sp)

        if (ui.mode.obd) {
            SectionTitle(tr("メーカー別の項目"))
            val chosen = obd.makerSets.firstOrNull { it.id == obd.makerSetId }
            // About 40 entries: listed only on request.
            var choosing by remember { mutableStateOf(false) }
            if (choosing) {
                fun pick(id: String?) { choosing = false; callbacks.onSetMakerSet(id) }
                Choice(NO_MAKER_SET, chosen == null, idle) { pick(null) }
                for (s in obd.makerSets) Choice(makerSetText(s), obd.makerSetId == s.id, idle) { pick(s.id) }
            } else {
                Text(chosen?.let(::makerSetText) ?: NO_MAKER_SET, color = MeterColors.Text, fontSize = 16.sp)
                Action(tr("車種を選ぶ"), idle) { choosing = true }
            }
            if (chosen?.elm327Only == true && ui.mode == VehicleSourceMode.OPENPORT_CAN) Note(tr("選んだ車種の項目は、OpenPort では読めません。ELM327 のアダプターを使ってください。"), problem = true)
            Hint(tr("メーカー別の項目は実車未確認です。"))
            var sources by remember { mutableStateOf<String?>(null) }
            Action(tr("定義の出典"), true) { sources = callbacks.definitionSources() ?: tr("表示できません") }
            sources?.let { DefinitionSources(it) { sources = null } }
        }
    }
}

/** Lines, not one text: the list is long. */
@Composable
private fun DefinitionSources(text: String, onClose: () -> Unit) = AlertDialog(
    onDismissRequest = onClose,
    confirmButton = { TextButton(onClick = onClose) { Text(tr("閉じる"), fontSize = 16.sp) } },
    text = { LazyColumn { items(text.lines()) { Text(it.trimStart('#', ' '), fontSize = 16.sp) } } },
)

@Composable
private fun Note(text: String, problem: Boolean = false) =
    Text(text, color = if (problem) MeterColors.Caution else MeterColors.Dim, fontSize = 16.sp)

@Composable
private fun Action(text: String, enabled: Boolean, onClick: () -> Unit) =
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(text, fontSize = 16.sp) }

@Composable
private fun Choice(text: String, selected: Boolean, enabled: Boolean, modifier: Modifier = Modifier.fillMaxWidth(), onClick: () -> Unit) {
    Row(
        modifier.heightIn(min = 48.dp).selectable(selected = selected, enabled = enabled, onClick = onClick, role = Role.RadioButton),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(text, color = if (enabled || selected) MeterColors.Text else MeterColors.Dim, fontSize = 16.sp, modifier = Modifier.padding(start = 8.dp))
    }
}
