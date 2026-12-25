package io.github.zawa356.romlogger.core.diagnostics

import io.github.zawa356.romlogger.core.i18n.tr

/**
 * S8: Japanese wording of the connection stages, short enough for a landscape head unit.
 * [action] only names existing buttons and things to do while parked; it never suggests a way
 * around a safety check. Exhaustive `when`s: a new enum value must get its text here.
 */
object DiagnosticsText {
    private val SECTION: String get() = tr("設定の「車両」")
    private val CHECK_ADAPTER: String get() = tr("記録停止中に、{0} で「アダプターを確認」を押す", SECTION)
    private val RESTART: String get() = tr("停車中に「記録停止」→「記録開始」で開始し直す")

    fun stageLabel(id: DiagStageId): String = when (id) {
        DiagStageId.USB_DETECTED -> tr("USB検出")
        DiagStageId.USB_PERMISSION -> tr("USB許可")
        DiagStageId.ADAPTER -> tr("アダプター")
        DiagStageId.DEFINITION -> tr("定義")
        DiagStageId.ECU_FIRST_RESPONSE -> tr("ECU応答")
        DiagStageId.RECORDING -> tr("記録")
        DiagStageId.SYNC -> tr("同期")
    }

    fun statusLabel(status: DiagStatus): String = when (status) {
        DiagStatus.NOT_RUN -> tr("未実施")
        DiagStatus.NOT_APPLICABLE -> tr("対象外")
        DiagStatus.WAITING -> tr("待機")
        DiagStatus.OK -> tr("完了")
        DiagStatus.FAILED -> tr("失敗")
    }

    fun issueText(issue: DiagIssue): String = when (issue) {
        DiagIssue.USB_NO_DEVICE -> tr("OpenPortが接続されていません")
        DiagIssue.USB_UNSUPPORTED_DEVICE -> tr("OpenPort 2.0が見つかりません（他のUSB機器のみ）")
        DiagIssue.USB_PERMISSION_MISSING -> tr("USBの使用許可がありません")
        DiagIssue.USB_PERMISSION_PENDING -> tr("USBの使用許可を待っています")
        DiagIssue.USB_PERMISSION_DENIED -> tr("USBの使用が許可されませんでした")
        DiagIssue.ADAPTER_NOT_CHECKED -> tr("アダプターは未確認です")
        DiagIssue.ADAPTER_CHECKING -> tr("アダプターを確認しています")
        DiagIssue.ADAPTER_OPEN_FAILED -> tr("アダプターを開けませんでした")
        DiagIssue.ADAPTER_SETTING_FAILED -> tr("OpenPort の通信設定に失敗しました")
        DiagIssue.ADAPTER_IDENTIFY_FAILED -> tr("アダプターを識別できませんでした")
        DiagIssue.ADAPTER_FIRMWARE_UNSUPPORTED -> tr("対応外のファームウェアです")
        DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE -> tr("車両電圧が範囲外です（11.0〜15.5 V）")
        DiagIssue.ADAPTER_VOLTAGE_UNREADABLE -> tr("車両電圧を読み取れません")
        DiagIssue.ADAPTER_BLUETOOTH_FAILED -> tr("Bluetooth のアダプターにつながりません")
        DiagIssue.DEFINITION_MISSING -> tr("定義XMLが読み込まれていません")
        DiagIssue.DEFINITION_SYNTHETIC_FOR_REAL_ECU -> tr("合成定義では実車を読み取れません")
        DiagIssue.DEFINITION_REAL_FOR_SYNTHETIC_ECU -> tr("合成ECUには合成定義が必要です")
        DiagIssue.DEFINITION_ITEMS_UNREADABLE -> tr("定義では読めない項目があります")
        DiagIssue.ECU_CONNECTING -> tr("ECUに接続しています")
        DiagIssue.ECU_RECONNECTING -> tr("ECUへ再接続しています")
        DiagIssue.ECU_STANDBY -> tr("ECUの応答を待っています（自動開始）")
        DiagIssue.ECU_INIT_FAILED -> tr("ECUとの通信を開始できません")
        DiagIssue.ECU_NO_RESPONSE -> tr("ECUの応答が途絶えました")
        DiagIssue.ECU_NO_VALUE_YET -> tr("ECUの最初の値を待っています")
        DiagIssue.ECU_PLAN_REFUSED -> tr("選んだ項目をこのECUでは記録できません")
        DiagIssue.ECU_LINK_REFUSED -> tr("ECUの読取を停止しました（再接続の上限か安全条件）")
        DiagIssue.ECU_LINK_ERROR -> tr("ECUとの通信が停止しました")
        DiagIssue.ECU_NOT_IN_PROFILE -> tr("この記録にECU項目はありません")
        DiagIssue.SAFETY_NOT_ACKNOWLEDGED -> tr("車両読取の安全確認が済んでいません")
        DiagIssue.READY_TO_START -> tr("開始待ちです")
        DiagIssue.STARTING -> tr("記録を開始しています")
        DiagIssue.WAITING_FIRST_RECORD -> tr("最初の記録を待っています")
        DiagIssue.START_REFUSED -> tr("記録を開始できませんでした")
        DiagIssue.STORAGE_WRITE_FAILED -> tr("端末への保存に失敗しました")
        DiagIssue.SYNC_NOT_REGISTERED -> tr("Server未登録（端末内に記録します）")
        DiagIssue.SYNC_SENDING -> tr("未送信の記録を送信しています")
        DiagIssue.SYNC_RETRY_WAIT -> tr("通信できず、再送を待っています")
        DiagIssue.SYNC_AUTH_FAILED -> tr("Serverの認証に失敗しました")
        DiagIssue.SYNC_INCOMPATIBLE -> tr("Serverとアプリの版が合いません")
        DiagIssue.SYNC_ERROR -> tr("Serverが記録を受け付けませんでした")
    }

    /** Safe next step (parked), or what is being waited for. */
    fun action(issue: DiagIssue): String = when (issue) {
        DiagIssue.USB_NO_DEVICE -> tr("停車中に、OpenPort 2.0とUSBケーブルの接続を確認する")
        DiagIssue.USB_UNSUPPORTED_DEVICE -> tr("停車中に、OpenPort 2.0を接続する（USBの他のアダプターには非対応）")
        DiagIssue.USB_PERMISSION_MISSING -> tr("{0}。表示された画面でUSBを許可する", CHECK_ADAPTER)
        DiagIssue.USB_PERMISSION_PENDING -> tr("表示中の確認画面でUSBを許可する")
        DiagIssue.USB_PERMISSION_DENIED -> tr("{0}。表示された画面でUSBを許可する", CHECK_ADAPTER)
        DiagIssue.ADAPTER_NOT_CHECKED -> CHECK_ADAPTER
        DiagIssue.ADAPTER_CHECKING -> tr("確認が終わるまで待つ")
        DiagIssue.ADAPTER_OPEN_FAILED -> tr("停車して記録を停止し、USBを挿し直してから「アダプターを確認」を押す")
        DiagIssue.ADAPTER_SETTING_FAILED -> tr("停車して記録を停止し、USBを挿し直してから開始し直してください。続くときは診断テキストを共有してください")
        DiagIssue.ADAPTER_IDENTIFY_FAILED -> tr("停車して記録を停止し、USBを挿し直してから「アダプターを確認」を押す")
        DiagIssue.ADAPTER_FIRMWARE_UNSUPPORTED -> tr("このアダプターは使用せず、対応するOpenPort 2.0を使う")
        DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE -> tr("使用を中止し、停車中に車両側コネクターとバッテリー電圧を点検する")
        DiagIssue.ADAPTER_VOLTAGE_UNREADABLE -> tr("停車中に車両側コネクターの接続を確認する。直らなければ使用を中止する")
        DiagIssue.ADAPTER_BLUETOOTH_FAILED -> tr("停車中に、アダプターの差し込みと端末の Bluetooth を確認する。続く場合は記録を停止して「アダプターを確認」を押す")
        DiagIssue.DEFINITION_MISSING -> tr("記録停止中に、{0} で「定義XMLを選択」を押す", SECTION)
        DiagIssue.DEFINITION_SYNTHETIC_FOR_REAL_ECU -> tr("記録停止中に、{0} で「定義XMLを選択」から所有者の定義を読み込む", SECTION)
        DiagIssue.DEFINITION_REAL_FOR_SYNTHETIC_ECU -> tr("記録停止中に、{0} で「合成デモ定義を読込」を押す", SECTION)
        DiagIssue.DEFINITION_ITEMS_UNREADABLE -> tr("記録停止中に、設定の「記録する項目」で別のものを選ぶ")
        DiagIssue.ECU_CONNECTING -> tr("そのまま待つ")
        DiagIssue.ECU_RECONNECTING -> tr("そのまま待つ（回数の上限で自動停止します）")
        DiagIssue.ECU_STANDBY -> tr("そのまま待つ（エンジン始動後に自動で読み取ります）。始動後も続く場合は停車中に車両側コネクターを確認する")
        DiagIssue.ECU_INIT_FAILED -> tr("そのまま待つ（自動で再接続します）。続く場合は停車中にイグニッションONと車両側コネクターを確認する")
        DiagIssue.ECU_NO_RESPONSE -> tr("そのまま待つ（自動で再接続します）。続く場合は停車中にイグニッションONと車両側コネクターを確認する")
        DiagIssue.ECU_NO_VALUE_YET -> tr("そのまま待つ。続く場合は停車中にイグニッションONを確認する")
        DiagIssue.ECU_PLAN_REFUSED -> tr("停車して記録を停止し、設定の「記録する項目」で項目の少ないものを選ぶ")
        DiagIssue.ECU_LINK_REFUSED -> tr("停車中にイグニッションONとコネクターを確認し、記録を停止して設定の「アダプターを確認」を押す")
        DiagIssue.ECU_LINK_ERROR -> tr("停車中にアダプターと車両側コネクターを確認する。{0}", RESTART)
        DiagIssue.ECU_NOT_IN_PROFILE -> tr("ECUも記録する場合は、停止後に設定の「記録する項目」を選び直す")
        DiagIssue.SAFETY_NOT_ACKNOWLEDGED -> tr("停車中に、設定の「実車で使う前の確認」を読み「上記を確認しました」を押す")
        DiagIssue.READY_TO_START -> tr("停車中に「記録開始」を押す")
        DiagIssue.STARTING -> tr("そのまま待つ")
        DiagIssue.WAITING_FIRST_RECORD -> tr("そのまま待つ。続く場合は停車中に設定の「権限」を確認する")
        DiagIssue.START_REFUSED -> tr("{0} の「記録開始の前に必要なこと」と表示された理由を確認する", SECTION)
        DiagIssue.STORAGE_WRITE_FAILED -> tr("記録は終了しています。停車中に端末の空き容量を確認してから開始し直す（アプリのデータは消さない）")
        DiagIssue.SYNC_NOT_REGISTERED -> tr("このまま記録できます。送信する場合だけ、停車中に設定の「端末登録」で登録する")
        DiagIssue.SYNC_SENDING -> tr("そのまま待つ（記録は続けられます）")
        DiagIssue.SYNC_RETRY_WAIT -> tr("そのまま待つ。記録は端末内に残り、つながると自動で再送します")
        DiagIssue.SYNC_AUTH_FAILED -> tr("記録停止後に、設定の「端末登録」で登録し直す（記録は端末内に残ります）")
        DiagIssue.SYNC_INCOMPATIBLE -> tr("Server管理者に対応する版を確認する（記録は端末内に残ります）")
        DiagIssue.SYNC_ERROR -> tr("Server管理者に確認する（記録は端末内に残ります）")
    }

    /** One line for the top of the details; [recording] = a run is in progress. */
    fun headline(d: ConnectionDiagnostics, recording: Boolean): String {
        val b = d.firstBlocked ?: return if (recording) tr("記録中です（端末内に保存しています）") else tr("停止中です")
        val reason = b.issue?.let { issueText(it) } ?: statusLabel(b.status)
        return when {
            b.issue == DiagIssue.READY_TO_START -> tr("準備完了。記録を開始できます")
            b.id == DiagStageId.SYNC -> (if (recording) tr("記録中です（同期のみ失敗）: ") else tr("同期のみ失敗: ")) + reason
            // GNSS/IMU are stored although the ECU part is not working.
            recording && d.stage(DiagStageId.RECORDING).status == DiagStatus.OK -> tr("記録中です（ECU以外）: {0}", reason)
            else -> tr("{0}・{1}: {2}", stageLabel(b.id), statusLabel(b.status), reason)
        }
    }
}
