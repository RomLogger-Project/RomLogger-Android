package io.github.zawa356.romlogger.core.diagnostics

/**
 * S8: Japanese wording of the connection stages, short enough for a landscape head unit.
 * [action] only names existing buttons and things to do while parked; it never suggests a way
 * around a safety check. Exhaustive `when`s: a new enum value must get its text here.
 */
object DiagnosticsText {
    private const val SECTION = "設定の「実車（ECU・読み取り専用）」"
    private const val CHECK_ADAPTER = "記録停止中に、$SECTION で「アダプターを確認」を押す"
    private const val RESTART = "停車中に「記録停止」→「記録開始」で開始し直す"

    fun stageLabel(id: DiagStageId): String = when (id) {
        DiagStageId.USB_DETECTED -> "USB検出"
        DiagStageId.USB_PERMISSION -> "USB許可"
        DiagStageId.ADAPTER -> "アダプター"
        DiagStageId.DEFINITION -> "定義"
        DiagStageId.ECU_FIRST_RESPONSE -> "ECU応答"
        DiagStageId.RECORDING -> "記録"
        DiagStageId.SYNC -> "同期"
    }

    fun statusLabel(status: DiagStatus): String = when (status) {
        DiagStatus.NOT_RUN -> "未実施"
        DiagStatus.NOT_APPLICABLE -> "対象外"
        DiagStatus.WAITING -> "待機"
        DiagStatus.OK -> "完了"
        DiagStatus.FAILED -> "失敗"
    }

    fun issueText(issue: DiagIssue): String = when (issue) {
        DiagIssue.USB_NO_DEVICE -> "OpenPortが接続されていません"
        DiagIssue.USB_UNSUPPORTED_DEVICE -> "OpenPort 2.0が見つかりません（他のUSB機器のみ）"
        DiagIssue.USB_PERMISSION_MISSING -> "USBの使用許可がありません"
        DiagIssue.USB_PERMISSION_PENDING -> "USBの使用許可を待っています"
        DiagIssue.USB_PERMISSION_DENIED -> "USBの使用が許可されませんでした"
        DiagIssue.ADAPTER_NOT_CHECKED -> "アダプターは未確認です"
        DiagIssue.ADAPTER_CHECKING -> "アダプターを確認しています"
        DiagIssue.ADAPTER_OPEN_FAILED -> "アダプターを開けませんでした"
        DiagIssue.ADAPTER_SETTING_FAILED -> "OpenPort の通信設定に失敗しました"
        DiagIssue.ADAPTER_IDENTIFY_FAILED -> "アダプターを識別できませんでした"
        DiagIssue.ADAPTER_FIRMWARE_UNSUPPORTED -> "対応外のファームウェアです"
        DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE -> "車両電圧が範囲外です（11.0〜15.5 V）"
        DiagIssue.ADAPTER_VOLTAGE_UNREADABLE -> "車両電圧を読み取れません"
        DiagIssue.ADAPTER_BLUETOOTH_FAILED -> "Bluetooth のアダプターにつながりません"
        DiagIssue.DEFINITION_MISSING -> "定義XMLが読み込まれていません"
        DiagIssue.DEFINITION_SYNTHETIC_FOR_REAL_ECU -> "合成定義では実車を読み取れません"
        DiagIssue.DEFINITION_REAL_FOR_SYNTHETIC_ECU -> "合成ECUには合成定義が必要です"
        DiagIssue.DEFINITION_ITEMS_UNREADABLE -> "定義では読めない項目があります"
        DiagIssue.ECU_CONNECTING -> "ECUに接続しています"
        DiagIssue.ECU_RECONNECTING -> "ECUへ再接続しています"
        DiagIssue.ECU_STANDBY -> "ECUの応答を待っています（自動開始）"
        DiagIssue.ECU_INIT_FAILED -> "ECUとの通信を開始できません"
        DiagIssue.ECU_NO_RESPONSE -> "ECUの応答が途絶えました"
        DiagIssue.ECU_NO_VALUE_YET -> "ECUの最初の値を待っています"
        DiagIssue.ECU_PLAN_REFUSED -> "選んだ項目をこのECUでは記録できません"
        DiagIssue.ECU_LINK_REFUSED -> "ECUの読取を停止しました（再接続の上限か安全条件）"
        DiagIssue.ECU_LINK_ERROR -> "ECUとの通信が停止しました"
        DiagIssue.ECU_NOT_IN_PROFILE -> "この記録にECU項目はありません"
        DiagIssue.SAFETY_NOT_ACKNOWLEDGED -> "車両読取の安全確認が済んでいません"
        DiagIssue.READY_TO_START -> "開始待ちです"
        DiagIssue.STARTING -> "記録を開始しています"
        DiagIssue.WAITING_FIRST_RECORD -> "最初の記録を待っています"
        DiagIssue.START_REFUSED -> "記録を開始できませんでした"
        DiagIssue.STORAGE_WRITE_FAILED -> "端末への保存に失敗しました"
        DiagIssue.SYNC_NOT_REGISTERED -> "Server未登録（端末内に記録します）"
        DiagIssue.SYNC_SENDING -> "未送信の記録を送信しています"
        DiagIssue.SYNC_RETRY_WAIT -> "通信できず、再送を待っています"
        DiagIssue.SYNC_AUTH_FAILED -> "Serverの認証に失敗しました"
        DiagIssue.SYNC_INCOMPATIBLE -> "Serverとアプリの版が合いません"
        DiagIssue.SYNC_ERROR -> "Serverが記録を受け付けませんでした"
    }

    /** Safe next step (parked), or what is being waited for. */
    fun action(issue: DiagIssue): String = when (issue) {
        DiagIssue.USB_NO_DEVICE -> "停車中に、OpenPort 2.0とUSBケーブルの接続を確認する"
        DiagIssue.USB_UNSUPPORTED_DEVICE -> "停車中に、OpenPort 2.0を接続する（USBの他のアダプターには非対応）"
        DiagIssue.USB_PERMISSION_MISSING -> "$CHECK_ADAPTER。表示された画面でUSBを許可する"
        DiagIssue.USB_PERMISSION_PENDING -> "表示中の確認画面でUSBを許可する"
        DiagIssue.USB_PERMISSION_DENIED -> "$CHECK_ADAPTER。表示された画面でUSBを許可する"
        DiagIssue.ADAPTER_NOT_CHECKED -> CHECK_ADAPTER
        DiagIssue.ADAPTER_CHECKING -> "確認が終わるまで待つ"
        DiagIssue.ADAPTER_OPEN_FAILED -> "停車して記録を停止し、USBを挿し直してから「アダプターを確認」を押す"
        DiagIssue.ADAPTER_SETTING_FAILED -> "停車して記録を停止し、USBを挿し直してから開始し直してください。続くときは診断テキストを共有してください"
        DiagIssue.ADAPTER_IDENTIFY_FAILED -> "停車して記録を停止し、USBを挿し直してから「アダプターを確認」を押す"
        DiagIssue.ADAPTER_FIRMWARE_UNSUPPORTED -> "このアダプターは使用せず、対応するOpenPort 2.0を使う"
        DiagIssue.ADAPTER_VOLTAGE_OUT_OF_RANGE -> "使用を中止し、停車中に車両側コネクターとバッテリー電圧を点検する"
        DiagIssue.ADAPTER_VOLTAGE_UNREADABLE -> "停車中に車両側コネクターの接続を確認する。直らなければ使用を中止する"
        DiagIssue.ADAPTER_BLUETOOTH_FAILED -> "停車中に、アダプターの差し込みと端末の Bluetooth を確認する。続く場合は記録を停止して「アダプターを確認」を押す"
        DiagIssue.DEFINITION_MISSING -> "記録停止中に、$SECTION で「定義XMLを選択」を押す"
        DiagIssue.DEFINITION_SYNTHETIC_FOR_REAL_ECU -> "記録停止中に、$SECTION で「定義XMLを選択」から所有者の定義を読み込む"
        DiagIssue.DEFINITION_REAL_FOR_SYNTHETIC_ECU -> "記録停止中に、$SECTION で「合成デモ定義を読込」を押す"
        DiagIssue.DEFINITION_ITEMS_UNREADABLE -> "記録停止中に、設定の「計測プリセット」で別のプリセットを選ぶ"
        DiagIssue.ECU_CONNECTING -> "そのまま待つ"
        DiagIssue.ECU_RECONNECTING -> "そのまま待つ（回数の上限で自動停止します）"
        DiagIssue.ECU_STANDBY -> "そのまま待つ（エンジン始動後に自動で読み取ります）。始動後も続く場合は停車中に車両側コネクターを確認する"
        DiagIssue.ECU_INIT_FAILED -> "そのまま待つ（自動で再接続します）。続く場合は停車中にイグニッションONと車両側コネクターを確認する"
        DiagIssue.ECU_NO_RESPONSE -> "そのまま待つ（自動で再接続します）。続く場合は停車中にイグニッションONと車両側コネクターを確認する"
        DiagIssue.ECU_NO_VALUE_YET -> "そのまま待つ。続く場合は停車中にイグニッションONを確認する"
        DiagIssue.ECU_PLAN_REFUSED -> "停車して記録を停止し、設定の「計測プリセット」で項目の少ないものを選ぶ"
        DiagIssue.ECU_LINK_REFUSED -> "停車中にイグニッションONとコネクターを確認し、記録を停止して設定の「アダプターを確認」を押す"
        DiagIssue.ECU_LINK_ERROR -> "停車中にアダプターと車両側コネクターを確認する。$RESTART"
        DiagIssue.ECU_NOT_IN_PROFILE -> "ECUも記録する場合は、停止後に設定の「計測プリセット」を選び直す"
        DiagIssue.SAFETY_NOT_ACKNOWLEDGED -> "停車中に、設定の「実車で使う前の確認」を読み「上記を確認しました」を押す"
        DiagIssue.READY_TO_START -> "停車中に「記録開始」を押す"
        DiagIssue.STARTING -> "そのまま待つ"
        DiagIssue.WAITING_FIRST_RECORD -> "そのまま待つ。続く場合は停車中に設定の「権限」を確認する"
        DiagIssue.START_REFUSED -> "$SECTION の「記録開始の前に必要なこと」と表示された理由を確認する"
        DiagIssue.STORAGE_WRITE_FAILED -> "記録は終了しています。停車中に端末の空き容量を確認してから開始し直す（アプリのデータは消さない）"
        DiagIssue.SYNC_NOT_REGISTERED -> "このまま記録できます。送信する場合だけ、停車中に設定の「端末登録」で登録する"
        DiagIssue.SYNC_SENDING -> "そのまま待つ（記録は続けられます）"
        DiagIssue.SYNC_RETRY_WAIT -> "そのまま待つ。記録は端末内に残り、つながると自動で再送します"
        DiagIssue.SYNC_AUTH_FAILED -> "記録停止後に、設定の「端末登録」で登録し直す（記録は端末内に残ります）"
        DiagIssue.SYNC_INCOMPATIBLE -> "Server管理者に対応する版を確認する（記録は端末内に残ります）"
        DiagIssue.SYNC_ERROR -> "Server管理者に確認する（記録は端末内に残ります）"
    }

    /** One line for the top of the details; [recording] = a run is in progress. */
    fun headline(d: ConnectionDiagnostics, recording: Boolean): String {
        val b = d.firstBlocked ?: return if (recording) "記録中です（端末内に保存しています）" else "停止中です"
        val reason = b.issue?.let { issueText(it) } ?: statusLabel(b.status)
        return when {
            b.issue == DiagIssue.READY_TO_START -> "準備完了。記録を開始できます"
            b.id == DiagStageId.SYNC -> (if (recording) "記録中です（同期のみ失敗）: " else "同期のみ失敗: ") + reason
            // GNSS/IMU are stored although the ECU part is not working.
            recording && d.stage(DiagStageId.RECORDING).status == DiagStatus.OK -> "記録中です（ECU以外）: $reason"
            else -> "${stageLabel(b.id)}・${statusLabel(b.status)}: $reason"
        }
    }
}
