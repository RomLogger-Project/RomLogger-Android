package io.github.zawa356.romlogger.core.vehicle.daily

import io.github.zawa356.romlogger.core.i18n.tr
import io.github.zawa356.romlogger.core.vehicle.field.FieldVehicleLimits
import java.util.Locale

/** What an attached adapter said about itself, in the manual check or in an open of a run. [deviceName] changes with every attach. */
data class IdentifiedAdapter(val deviceName: String, val firmware: String, val millivolts: Int?) {
    private val firmwareOk get() = FieldVehicleLimits.isAcceptedFirmware(firmware)
    private val voltageOk get() = FieldVehicleLimits.isVehicleVoltage(millivolts)
    val ok: Boolean get() = firmwareOk && voltageOk

    val line: String
        get() = "OpenPort 2.0 / ${firmware.substringAfter(':').trim()} / " +
            (millivolts?.let { "%.1f V".format(Locale.ROOT, it / 1000.0) } ?: tr("電圧読取不可")) +
            when {
                !firmwareOk -> tr("（対応外のファームウェア）")
                !voltageOk -> tr("（車両電圧 11.0〜15.5 V の範囲外）")
                else -> ""
            }

    internal val blocker: String?
        get() = when {
            !firmwareOk -> tr("対応外のファームウェアです")
            !voltageOk -> tr("車両電圧が範囲外です（11.0〜15.5 V）")
            else -> null
        }
}

/**
 * Why the attached adapter keeps a recording from starting. Every start identifies the adapter itself, so
 * a check that was not made (or was lost by unplugging) is no reason.
 */
fun adapterStartBlocker(attachedName: String?, permitted: Boolean, known: IdentifiedAdapter?): String? = when {
    attachedName == null -> tr("OpenPort が接続されていません")
    !permitted -> tr("OpenPort の USB 使用許可がありません")
    else -> known?.takeIf { it.deviceName == attachedName }?.blocker
}
