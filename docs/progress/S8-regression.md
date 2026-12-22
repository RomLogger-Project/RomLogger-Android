# S8-C 回帰確認（#66 照合と模擬シナリオ）

branch `task/s8-c-regression`（基点 `ffb0cad`）。合成データのみ。実機・実車・本番 Server は操作していない。
確認の種類: **試験** = `:core:test` で実行、**コード** = 読解のみ（この環境では `:app` をコンパイルできない）。
略記: Seq=`RunSequencer.kt`、Acc=`DailyVehicleAccess.kt`、Proc=`RemoteCommandProcessor.kt`、Appl=`RemoteConfigApplier.kt`、Feat=`DailyVehicleFeature.kt`、Svc=`MeasurementService.kt`。

## #66 の照合

| # | 項目 | 判定 | 根拠 | 対応 |
| --- | --- | --- | --- | --- |
| 1 | アダプター確認と記録開始の競合（USB 2 本） | 解消済み。副次の不具合 1 件を再現・修正 | 保守枠 Seq:158、開始側の待機 Seq:107、共通の 1 リンク semaphore Acc:255、確認側 Feat:308-339。試験 `DailyRunRaceTest`: `adapterCheckIsRefusedWhileARunIsStartingOrRecording`、`aStartDuringAnAdapterCheckWaitsAndTwoUsbOpensNeverOverlap`、`aStartIsRefusedWhenTheMaintenanceDoesNotEnd`、追加 `detachDuringAnAdapterCheckReleasesTheExclusion` | 修正 F1 |
| 2 | 遠隔切替の「適用」と新リンク open の前後（成功判定） | 主問題（VERIFIED の早出し）は解消済み。周辺の取り違え 5 件を再現・修正 | `EcuLinkReadiness.kt`:57 は「値を見た」かつ「spool へ保存済み」だけを成功にする。試験 `DailySyntheticE2ETest`: `switchIsVerifiedOnlyAfterTheNewLinkDeliveredAnEcuValue`、`verifiedWaitsForTheWriterToStoreTheFirstNewValue`、`failedSpoolWriteOfTheFirstNewValueIsNeverVerified`、`newLinkInitFailureIsReportedFailed` ほか | 修正 F2〜F6、契約事項 K1〜K3 |
| 3 | ECU 接続後に読めない項目の理由が一律 `not_in_ecu_definition` | 未解消（再現） | `SsmEcuSource.kt`:181。`OfflineDiagnosisScenarioTest.itemNotDefinedForTheConnectedEcuIsRecordedAsMissing` が現状を固定 | 変更なし。理由コードの追加は記録・Server に見える語彙の変更（K4）。UI は `onRebound` で区別済み |
| 4 | 前 run の遅延 `onRunEnded()` が次 run の認可を失効 | 認可については解消済み。サービス終了側に類似の競合あり（コード） | Acc:243、Feat:405-409。世代なし `onRunEnded()` の製品からの呼出しは 0 件（Svc:103/113/121/179 はすべて世代付き）。試験 `DailyRunRaceTest.lateEndOfThePreviousRunNeverRevokesTheNextRun` | R2（統合時に修正） |
| 5 | GNSS/IMU のみの遠隔プラン後に記録中でも定義変更可 | 解消済み | 適用前に拒否（`DailySyntheticE2ETest.sensorOnlyPlanIsRefusedOnDailyAndAnEcuPlanStillWorksAfterwards`）、定義・取得元は run 状態でロック（Feat:274・295・382） | なし |
| 6 | ERROR 直後に「再接続 n/3」へ戻る文言 | 未解消（コード） | `SsmEcuSource.kt`:166・204 で ERROR の後、待機して CONNECTING に戻る。Feat の表示はそれをそのまま出す | P3。表示は担当 A の範囲 |
| 7 | daily は使い捨て鍵で上書き更新不可 | 対象外 | S7 #67 の正式署名で扱う | なし |
| 8 | K-line 時間モデルの実測、`engine` の容量超過 | 対象外（実車が必要） | `KLineCapacity.kt` の値は仮定のまま | NOT RUN |
| 9 | 既存 live test 3 件の FAIL | 解消済み（環境要因） | S6-review-fixes「既存 live 3 件の切り分け」。今回は live 環境なしのため再実行していない（skip 7） | なし |
| 10 | 安全確認の取消 UI、X10 実解像度 | 対象外（未実装・実機が必要） | — | NOT RUN |

## 再現した不具合と修正（いずれも失敗する試験を先に追加し、修正後 PASS）

| | 不具合 | 修正 | 試験 |
| --- | --- | --- | --- |
| F1 | アダプター確認の終了待ち中に停止しても、停止が最大 5 秒遅れ、「開始できませんでした」と誤って通知される | 停止要求で待機を直ちに終える（Seq:107） | `DailyRunRaceTest.stopWhileTheStartWaitsForAnAdapterCheckEndsItAtOnce` |
| F2 | run 1 で承認・受理した変更の準備中に停止→新しい記録を始めると、変更が run 2 に適用される | 切替時に run ID を、開始・停止と同じロック内で照合（`SessionManager.kt`:216-221） | `RemotePlanRuntimeTest.switchPreparedInOneRunNeverChangesTheNextRun` |
| F3 | 準備確認の直後に停止すると VERIFIED を報告し、適用済みとして保存（停止後も最後の revision が残るため） | 確認の前後で run を照合（Appl:224・230） | `stopRightAfterTheReadinessCheckIsNotVerified` |
| F4 | 切替中の停止・書込失敗でも端末が「旧設定を維持」と表示 | 同じ run が記録中のときだけ `profile_switch_refused`。他は `recording_ended_during_switch`（Appl:213） | `stopDuringTheSwitchDoesNotClaimThatTheOldSettingsAreKept`、対照 `refusedSwitchWhileRecordingKeepsTheOldSettings` |
| F5 | 表示の取り違え: 確認中・確認失敗後も「計測: 端末設定」、前の run で確認済みの計画を「適用済み」とだけ表示 | 「計測: 遠隔計画 xxxxxxxx（未確認）」、「適用済み・現在は使用していません」（`AppliedMeasurement.kt`:108・119） | `unverifiedSwitchIsShownAsUnverifiedUntilTheRunEnds`、`planVerifiedInAnEarlierRunIsNotShownAsAppliedNow` |
| F6 | 適用中にプロセスが再起動すると、遠隔通信が無効の間（所有者セッションは再起動で消える）「適用中」の表示が残る | 端末内の `unknown` 化を通信可否と独立に行う（Proc:76・86）。無効の間は何も送らない | `RemoteCommandProcessorTest.restartWithRemoteTrafficOffMarksTheInterruptedCommandUnknownWithoutSending` |

Server へ送る項目・状態は変えていない。`result_reason`（自由文字列）の値に `recording_ended_during_switch` が増える（確認段階では `verification_failed:` が前に付く）。

### 承認・適用・実記録の区別（現状）

| 段階 | Server への報告 | 端末の表示 |
| --- | --- | --- |
| 承認済みの指示を受信 | `received` / `applying` | 遠隔要求 …: 受信／適用中 |
| 切替済み、新リンク未確認 | `applied_unverified`（端末の journal に記録し、確認結果と同時に送信。Proc:212） | 計測: 遠隔計画 …（未確認） |
| 新 revision の ECU 値を 1 つ以上保存 | `verified` | 計測: 遠隔計画 … |
| 確認失敗 | `failed`（理由付き）。ECU は停止、GNSS/IMU は継続 | （未確認）＋失敗・計測状態を確認 |
| 途中で再起動 | `unknown`。再実行しない | 結果不明（再実行しない） |

## 契約変更が必要・別途判断（変更していない）

- **K1** `verified` は「ECU 項目の少なくとも 1 つが保存された」意味で、要求した全項目ではない。ECU 接続後に一部が読めない場合も `verified` になり、不足は `values_missing` と端末の「未取得 n/m項目」でのみ分かる。全項目を条件にするなら Server と意味を合わせる必要がある。
- **K2** fieldTest は `switchReadiness` がなく、revision の切替だけで `verified`（S6 で意図的に維持）。
- **K3** 失敗後の ECU 再開は記録の停止→開始が必要（安全側の仕様）。
- **K4** 欠測理由コードの細分（#66-3）。

## app 側の課題（C 担当の報告時点の記述。R1〜R3 は統合時に `551f524` で修正、R4 は P3 として残す）

- **R1（P1 候補）** 記録の書込失敗で logger が ERROR になっても `RunSequencer` は RUNNING のまま。画面のボタンは「開始」になる（`MeterScreen.kt`:55）が、押しても Busy として無言で無視され（Svc:126）、アダプター確認・定義変更も「記録中」で拒否され続ける。抜け道は通知の「停止」かアプリの終了だけ。データは失われない。案: Svc の `g.session.start(...)` の後で、この世代の間だけ `session.snapshot` の ERROR を待ち、`requestStop { gen, _ -> endSession(gen); requestSyncAfterStop(); leaveForegroundLater() }` を呼ぶ。`session.stop()` は ERROR 表示を残す（`SessionManager.stop`）。
- **R2（P2）** `leaveForegroundLater()`（Svc:130）は世代を見ずに `stopSelf()` する。main thread に積まれた後で次の開始が受理されると、`onDestroy`→`requestStop` で次の run が止まり得る（狭い窓、停止する方向）。案: 世代を渡し、main 上で `currentGeneration` が一致するときだけ実行する。
- **R3（P2）** `identifyAdapter`（Feat:341-375）の完了と取外しが重なると、取外しの表示の後に「確認 OK」を上書きし得る。診断の「結果は取外しで消える」に反する。案: 完了時に同じ機器がまだ接続中か確認する。
- **R4（P3）** 自動開始が拒否されても `UsbAutoStartController` は「自動開始」表示と `startPending` を取外しまで残す（:147-171）。

## 模擬シナリオ（`core/.../e2e/OfflineDiagnosisScenarioTest.kt`、6 件、合計約 3 秒）

| 状況 | 確認した状態 | 結果 |
| --- | --- | --- |
| USB 未許可で open 失敗 | open は 1+3 回で打切り→ERROR。車両へ送信なし、ECU 記録 0 件、run と失敗イベントは残る | PASS |
| 定義に項目がない | run 作成前に拒否。DB 0 件、open 0 回。不足項目を特定可能 | PASS |
| 接続した ECU 用の定義がない項目 | 他項目は記録、該当は欠測イベント（0 で埋めない） | PASS |
| ECU 応答なし | USB・電圧・K-line は成功、`ECU init failed`。ECU 記録 0 件 | PASS |
| 正常記録 | 連番に抜けなし、停止後すべて未 ACK で保持→同期後すべて ACK | PASS |
| 通信断→停止→再起動→別 run→再送（同一 DB ファイル） | 未 ACK は全件保持、各記録の ACK は 1 回、ACK 喪失後の再送でも Server 側は 1 件ずつ、前 run の行と run 情報は不変 | PASS |

再起動は、停止後に DB 接続を閉じ、`SqliteSpool`／`SessionManager`／`SyncEngine` を同じファイルで作り直して模擬した。記録中の強制終了は対象にしていない。

## app 層: 単体試験・CI でのみ確認できるもの

| 対象 | 確認手段 |
| --- | --- |
| USB 使用許可ダイアログと許可結果、`UsbManager.deviceList`／`openDevice` | 状態遷移は `UsbAttachHandlerTest`、自動開始は `UsbAutoStartControllerTest`（CI）。実ダイアログと実 USB は NOT RUN |
| 許可なしの開始拒否（Feat:202） | 自動試験なし（コード）。core は open 失敗として模擬 |
| `MeasurementService`・`DailyVehicleFeature` の配線、今回の chip 文言の画面表示 | CI のビルドとエミュレータースモーク。本 branch では NOT RUN |
| 実 OpenPort・実車・本番 Server | NOT RUN |

## 実行結果

- 照合した既存試験（変更前、`--rerun`）: `DailyRunRaceTest` 7、`DailySyntheticE2ETest` 12、`DailyVehicleAccessTest` 17、`RemotePlanRuntimeTest` 19、`RemoteCommandProcessorTest` 17、`SsmEcuSourceTest` 7、`MeasurementStatusTextTest` 3: PASS。
- 追加試験は修正前に 7 件 FAIL、修正後 PASS。シナリオと競合試験は 4 回連続で PASS。
- `:core:test` 全体（変更後、`--rerun`）: 502 件、失敗 0、skip 7（live 環境なし）。
- `:app`: コンパイル・試験とも NOT RUN（Android SDK なし）。

## 統合後に見つかった不具合

- **F7** 通信断のあと、Server のホスト名に「到達できるアドレス」と「到達できないアドレス」（例: IPv4 と、つながらない IPv6）があると、以後の送信が到達できない側だけを試し続け、アプリを再起動するまで同期が止まる。記録は端末に残る。`OkHttpAgentApi` が接続失敗時に次のアドレスへ進めない設定だったため。GitHub の runner（localhost = 127.0.0.1 + ::1）で `OfflineDiagnosisScenarioTest` が 2 回時間切れになって判明した。次のアドレスへ進むようにし、送信を始めた要求は OkHttp に再送させない（one-shot body）。試験 `AgentApiAddressFallbackTest`（修正前 FAIL、修正後 PASS）。端末登録（`EnrollmentApi`）は 1 回限りのコードを扱うため変更していない。
