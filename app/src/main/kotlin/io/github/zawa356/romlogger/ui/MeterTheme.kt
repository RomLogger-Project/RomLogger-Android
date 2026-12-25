package io.github.zawa356.romlogger.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import io.github.zawa356.romlogger.core.acquisition.LoggerState
import io.github.zawa356.romlogger.core.acquisition.SourceStatus
import io.github.zawa356.romlogger.core.config.display.Freshness
import io.github.zawa356.romlogger.core.config.display.WarningLevel
import io.github.zawa356.romlogger.core.config.display.WidgetDisplay
import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.model.ChannelKind
import io.github.zawa356.romlogger.core.sync.SyncPhase

/** Fixed dark palette for in-car use (no dynamic color, high contrast). */
object MeterColors {
    val Background = Color(0xFF000000)
    val Panel = Color(0xFF111418)
    val Track = Color(0xFF2A2F36)
    val Text = Color(0xFFF2F4F7)
    val Dim = Color(0xFF7D8590)
    val Value = Color(0xFF4FC3F7)
    val Ok = Color(0xFF66BB6A)
    val Warn = Color(0xFFFF5252)
    val Caution = Color(0xFFFFB300)
    /** Gauge lighting: scale, needle and bars. Never the only sign of a problem; that is [Alert] with a text. */
    val Gauge = Color(0xFFFF2D23)
    val GaugeScale = Color(0xFFE5554C)
    /** Names, units and scale ends of the gauges: read from the driver's seat. */
    val GaugeText = Color(0xFFB4BBC4)
    val GaugeTrack = Color(0xFF33110F)
    /** A value outside its limits; not red, which every gauge already is. */
    val Alert = Color(0xFFFFD600)
    val Synthetic = Color(0xFFFF6D00)
}

@Composable
fun RomLoggerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = MeterColors.Background,
            surface = MeterColors.Panel,
            onBackground = MeterColors.Text,
            onSurface = MeterColors.Text,
            primary = MeterColors.Value,
            onPrimary = Color.Black,
            error = MeterColors.Warn,
        ),
        // Buttons are read from the driver's seat too.
        typography = Typography().let { it.copy(labelLarge = it.labelLarge.copy(fontSize = 17.sp)) },
        content = content,
    )
}

internal fun valueColor(d: WidgetDisplay): Color = when {
    d.freshness == Freshness.NOT_RECEIVED -> MeterColors.Dim
    d.freshness == Freshness.STALE -> MeterColors.Dim
    d.warning != WarningLevel.NONE -> MeterColors.Alert
    else -> MeterColors.Text
}

internal fun loggerLabel(s: LoggerState): String = when (s) {
    LoggerState.NOT_STARTED -> tr("未開始")
    LoggerState.STARTING -> tr("開始中")
    LoggerState.LOGGING -> tr("記録中")
    LoggerState.STOPPED -> tr("停止")
    LoggerState.ERROR -> tr("記録エラー")
}

internal fun loggerColor(s: LoggerState): Color = when (s) {
    LoggerState.LOGGING -> MeterColors.Ok
    LoggerState.STARTING -> MeterColors.Caution
    LoggerState.ERROR -> MeterColors.Warn
    else -> MeterColors.Dim
}

internal fun sourceLabel(s: SourceStatus): String = when (s) {
    SourceStatus.IDLE -> tr("待機")
    SourceStatus.CONNECTING -> tr("接続中")
    SourceStatus.RUNNING -> tr("取得中")
    SourceStatus.UNAVAILABLE -> tr("利用不可")
    SourceStatus.PERMISSION_DENIED -> tr("権限なし")
    SourceStatus.UNSUPPORTED -> tr("非対応")
    SourceStatus.ERROR -> tr("エラー")
}

internal fun sourceColor(s: SourceStatus): Color = when (s) {
    SourceStatus.RUNNING -> MeterColors.Ok
    SourceStatus.CONNECTING -> MeterColors.Caution
    SourceStatus.ERROR, SourceStatus.PERMISSION_DENIED -> MeterColors.Warn
    else -> MeterColors.Dim
}

internal fun channelLabel(c: ChannelKind): String = when (c) {
    ChannelKind.ECU -> "ECU"
    ChannelKind.GNSS -> "GNSS"
    ChannelKind.IMU -> "IMU"
    ChannelKind.AGENT -> "AGENT"
}

internal fun syncLabel(p: SyncPhase?): String = when (p) {
    null -> tr("同期:未構成")
    SyncPhase.NOT_CONFIGURED -> tr("同期:未設定")
    SyncPhase.IDLE -> tr("同期:待機")
    SyncPhase.SENDING -> tr("同期:送信中")
    SyncPhase.BACKOFF -> tr("同期:再試行待ち")
    SyncPhase.AUTH_FAILED -> tr("同期:認証失敗")
    SyncPhase.INCOMPATIBLE -> tr("同期:非互換")
    SyncPhase.ERROR -> tr("同期:エラー")
}

internal fun syncColor(p: SyncPhase?): Color = when (p) {
    SyncPhase.IDLE, SyncPhase.SENDING -> MeterColors.Ok
    SyncPhase.BACKOFF -> MeterColors.Caution
    SyncPhase.AUTH_FAILED, SyncPhase.INCOMPATIBLE, SyncPhase.ERROR -> MeterColors.Warn
    else -> MeterColors.Dim
}
