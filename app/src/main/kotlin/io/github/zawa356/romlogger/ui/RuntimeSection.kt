package io.github.zawa356.romlogger.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
)

data class RuntimeCallbacks(
    val onRequestPermissions: () -> Unit = {},
    val onOpenAppSettings: () -> Unit = {},
    val onSetUsbAutoStart: (Boolean) -> Unit = {},
)

/** Settings section; used while parked only (no prompt is shown from the meter). */
@Composable
fun RuntimeSection(ui: RuntimeUi, callbacks: RuntimeCallbacks, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("USB接続で記録を自動開始", color = MeterColors.Text, modifier = Modifier.weight(1f))
            Switch(checked = ui.usbAutoStart, onCheckedChange = callbacks.onSetUsbAutoStart)
        }
        Text(
            "アダプター接続とUSB許可で記録を開始し、自動開始した記録はアダプターが外れて" +
                "${UsbAutoStartController.DEFAULT_DETACH_GRACE_MS / 1000}秒以内に戻らなければ停止します。" +
                "手動で開始した記録は止めません。",
            color = MeterColors.Dim, fontSize = 13.sp,
        )
        ui.usbStatus?.let { Text("USB: $it", color = MeterColors.Dim) }
    }
}
