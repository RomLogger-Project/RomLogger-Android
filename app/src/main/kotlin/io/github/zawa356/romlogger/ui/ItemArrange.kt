package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.zawa356.romlogger.core.config.SelectedItems
import io.github.zawa356.romlogger.core.config.display.DisplayWidget
import io.github.zawa356.romlogger.core.config.display.WidgetStyle
import io.github.zawa356.romlogger.core.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val STYLES get() = listOf(WidgetStyle.DIGITAL to tr("数字"), WidgetStyle.ANALOG to tr("丸メーター"), WidgetStyle.BAR to tr("バー"))

/** [list] with the item at [index] moved by [by] places; unchanged at the ends. */
internal fun <T> moved(list: List<T>, index: Int, by: Int): List<T> {
    val to = index + by
    if (index !in list.indices || to !in list.indices) return list
    return list.toMutableList().apply { add(to, removeAt(index)) }
}

/** Order and look of the items the user chose for the meter. */
@Composable
internal fun ItemArrangeDialog(
    shown: List<String>,
    styles: Map<String, String>,
    widgetOf: (String) -> DisplayWidget?,
    name: (String) -> String,
    onDismiss: () -> Unit,
    onSave: (order: List<String>, styles: Map<String, String>) -> Unit,
) {
    val narrow = LocalConfiguration.current.screenWidthDp < 600
    var order by remember { mutableStateOf(shown) }
    var chosen by remember { mutableStateOf(styles.filterKeys { it in shown }) }
    // The definition may have to be read first: not on the main thread.
    val widgets by produceState(emptyMap<String, DisplayWidget>()) {
        value = withContext(Dispatchers.Default) { shown.mapNotNull { id -> widgetOf(id)?.let { id to it } }.toMap() }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(MeterColors.Background).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Text(tr("順番と形"), Modifier.weight(1f), color = MeterColors.Text, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                OutlinedButton(onClick = onDismiss) { Text(tr("やめる")) }
                Button(onClick = { onSave(order, chosen) }) { Text(tr("保存")) }
            }
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                order.forEachIndexed { i, id ->
                    val w = widgets[id]
                    val label = w?.label?.let { tr(it) } ?: name(id)
                    val style = chosen[id] ?: w?.style ?: WidgetStyle.DIGITAL.name
                    val styleChips = @Composable {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((s, text) in STYLES) {
                                FilterChip(selected = style == s.name, onClick = { chosen = chosen + (id to s.name) }, label = { Text(text) },
                                    enabled = s == WidgetStyle.DIGITAL || (w != null && SelectedItems.hasScale(w)))
                            }
                        }
                    }
                    Column(Modifier.fillMaxWidth().background(MeterColors.Panel, RoundedCornerShape(8.dp)).padding(horizontal = 12.dp, vertical = 4.dp)) {
                        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f), color = MeterColors.Text, fontSize = 18.sp)
                            if (!narrow) styleChips()
                            OutlinedButton(onClick = { order = moved(order, i, -1) }, enabled = i > 0,
                                modifier = Modifier.semantics { contentDescription = tr("{0} を上へ", label) }) { Text("↑") }
                            OutlinedButton(onClick = { order = moved(order, i, 1) }, enabled = i < order.lastIndex,
                                modifier = Modifier.semantics { contentDescription = tr("{0} を下へ", label) }) { Text("↓") }
                        }
                        // Upright phone: no room for the name beside all five.
                        if (narrow) styleChips()
                    }
                }
            }
        }
    }
}
