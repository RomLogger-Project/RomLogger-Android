package io.github.zawa356.romlogger.core.vehicle.faults

import io.github.zawa356.romlogger.core.i18n.tr

/** The area a code belongs to, as far as its form says (SAE J2012); the car does not send any text. */
object ObdCodeText {
    fun area(code: String): String {
        if (code.length < 5) return ""
        return when (code[0]) {
            'C' -> tr("車台（ブレーキなど）")
            'B' -> tr("車体（エアバッグなど）")
            'U' -> tr("車内の通信")
            else -> when {
                // P2 and P3400 on are common to all makes too, but their areas are not grouped by number.
                code[1] == '1' || code[1] == '3' && code[2] < '4' -> tr("メーカー独自のコード")
                code[1] != '0' -> tr("エンジン・変速機")
                else -> when (code[2]) {
                    '0', '1', '2' -> tr("燃料・吸気")
                    '3' -> tr("点火・失火")
                    '4' -> tr("排出ガス浄化")
                    '5' -> tr("車速・アイドリング")
                    '6' -> tr("制御コンピューター")
                    '7', '8', '9' -> tr("変速機")
                    'A' -> tr("ハイブリッド")
                    else -> tr("エンジン・変速機")
                }
            }
        }
    }
}
