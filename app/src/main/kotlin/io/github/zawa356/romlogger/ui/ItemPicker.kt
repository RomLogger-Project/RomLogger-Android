package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.zawa356.romlogger.core.config.display.DisplayPresetValidator
import io.github.zawa356.romlogger.core.config.profile.ProfileLimits
import io.github.zawa356.romlogger.core.definitions.UnverifiedMark
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.vehicle.ssm.SsmProtocol
import io.github.zawa356.romlogger.vehicle.VehicleParamUi
import java.util.Locale

/** What is ticked, in the order it was ticked. A shown item is always measured. */
/** Name of an item in the language of the app; the stored and sent name never changes. */
internal fun itemName(name: String): String = UnverifiedMark.shown(name)

internal data class ItemSelection(val measured: List<String>, val shown: List<String>) {
    val canMeasureMore: Boolean get() = measured.size < MAX_MEASURED
    fun canShow(id: String): Boolean = shown.size < DisplayPresetValidator.MAX_WIDGETS && (id in measured || canMeasureMore)

    fun measure(id: String, on: Boolean): ItemSelection = when {
        !on -> ItemSelection(measured - id, shown - id)
        id in measured || !canMeasureMore -> this
        else -> copy(measured = measured + id)
    }

    fun show(id: String, on: Boolean): ItemSelection = when {
        !on -> copy(shown = shown - id)
        id in shown || !canShow(id) -> this
        else -> measure(id, true).copy(shown = shown + id)
    }

    companion object { val MAX_MEASURED = ProfileLimits().maxEcuParameters }
}

/** Items to offer: every word of [query] in the name or ID; [onlyThisEcu] hides what the vehicle's ECU cannot deliver. */
internal fun filterItems(params: List<VehicleParamUi>, query: String, onlyThisEcu: Boolean, only: Collection<String>?): List<VehicleParamUi> {
    val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    // What this vehicle cannot deliver stays in the list, marked, after everything else.
    return params.sortedBy { it.onThisEcu == false }.filter { p ->
        (only == null || p.parameterId in only) && (!onlyThisEcu || p.onThisEcu != false) &&
            words.all { p.name.contains(it, ignoreCase = true) || itemName(p.name).contains(it, ignoreCase = true) || p.parameterId.contains(it, ignoreCase = true) }
    }
}

/** Full-screen list of the definition's items with one tick for measuring and one for showing. */
@Composable
internal fun ItemPickerDialog(
    params: List<VehicleParamUi>,
    measured: List<String>,
    shown: List<String>,
    expectedHzOf: (List<String>) -> Double?,
    onDismiss: () -> Unit,
    onSave: (measured: List<String>, shown: List<String>) -> Unit,
) {
    // Items of another definition cannot be measured with this one.
    val known = remember(params) { params.map { it.parameterId }.toSet() }
    var selection by remember { mutableStateOf(ItemSelection(measured.filter { it in known }, shown.filter { it in known })) }
    var query by remember { mutableStateOf("") }
    val ecuKnown = params.any { it.onThisEcu != null }
    var onlyThisEcu by remember { mutableStateOf(false) }
    var onlySelected by remember { mutableStateOf(false) }
    val rows = remember(params, query, onlyThisEcu, onlySelected, if (onlySelected) selection else null) {
        filterItems(params, query, onlyThisEcu, selection.measured.takeIf { onlySelected })
    }
    val hz = remember(selection.measured) { expectedHzOf(selection.measured) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(MeterColors.Background).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Text(tr("計測 {0}/{1}  表示 {2}/{3}", selection.measured.size, ItemSelection.MAX_MEASURED, selection.shown.size, DisplayPresetValidator.MAX_WIDGETS) +
                    (hz?.let { String.format(Locale.ROOT, tr("  見込み 毎秒 約%.0f回"), it) } ?: ""),
                    color = MeterColors.Text, fontWeight = FontWeight.Bold, modifier = Modifier.widthIn(min = 200.dp).weight(1f))
                if (needsSeveralRequests(params, selection.measured)) Text(SEVERAL_REQUESTS, color = MeterColors.Caution, fontSize = 13.sp)
                OutlinedButton(onClick = onDismiss) { Text(tr("やめる")) }
                Button(onClick = { onSave(selection.measured, selection.shown) }, enabled = selection.measured.isNotEmpty()) { Text(tr("この項目を使う")) }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(query, { query = it }, label = { Text(tr("検索（例: boost）")) }, singleLine = true, modifier = Modifier.widthIn(min = 200.dp).weight(1f))
                if (ecuKnown) Tick(tr("この車で読める項目だけ"), onlyThisEcu) { onlyThisEcu = it }
                Tick(tr("選択中だけ"), onlySelected) { onlySelected = it }
            }
            if (!ecuKnown) Hint(tr("ECUに一度つなぐと、この車で読める項目が分かります。"))
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                items(rows, key = { it.parameterId }) { p ->
                    ItemRow(p, p.parameterId in selection.measured, p.parameterId in selection.shown, selection,
                        onMeasure = { selection = selection.measure(p.parameterId, it) }, onShow = { selection = selection.show(p.parameterId, it) })
                }
            }
        }
    }
}

/** More addresses than one request holds (an item without a known count is not counted). */
internal fun needsSeveralRequests(params: List<VehicleParamUi>, measured: List<String>): Boolean =
    params.filter { it.parameterId in measured }.sumOf { it.addresses ?: 0 } > SsmProtocol.ADDRESSES_PER_REQUEST

internal val SEVERAL_REQUESTS: String get() = tr("{0}番地を超えるため、分けて読みます（遅くなります）", SsmProtocol.ADDRESSES_PER_REQUEST)

@Composable
private fun ItemRow(p: VehicleParamUi, measured: Boolean, shown: Boolean, selection: ItemSelection,
                    onMeasure: (Boolean) -> Unit, onShow: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Tick(tr("計測"), measured, enabled = measured || selection.canMeasureMore, describedAs = tr("計測 {0}", itemName(p.name)), onChange = onMeasure)
        Tick(tr("表示"), shown, enabled = shown || selection.canShow(p.parameterId), describedAs = tr("表示 {0}", itemName(p.name)), onChange = onShow)
        Column(Modifier.weight(1f)) {
            Text(itemName(p.name) + (if (p.unit.isNotEmpty()) " (${p.unit})" else ""), color = MeterColors.Text)
            Text(tr("{0} ・ {1}{2} ・ {3}", paramKindLabel(p), p.parameterId, p.addresses?.let { tr(" ・ {0}番地", it) }.orEmpty(), supportLabel(p.support)) +
                (p.detail?.let { " - $it" } ?: ""),
                color = if (supportReadable(p.support)) MeterColors.Dim else MeterColors.Caution, fontSize = 12.sp)
        }
    }
}

@Composable
private fun Tick(label: String, checked: Boolean, enabled: Boolean = true, describedAs: String = label, onChange: (Boolean) -> Unit) {
    Row(Modifier.toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange)
        .semantics { contentDescription = describedAs }.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(label, color = if (enabled) MeterColors.Text else MeterColors.Dim, modifier = Modifier.padding(start = 4.dp))
    }
}
