# S6 再レビュー（c08707e）P1 修正記録

対象: ChatGPT 再レビュー（#65、対象 `c08707eb918eef6f0ca38d49429a3d50e389756a`）の P1-1〜P1-4 と小さい P2。
branch `task/s6-review-p1`（基点 `sprint/s6-product-logger` c08707e）。実機・実車・本番 Server は操作していない。
fieldTest（#63）の経路は変更していない（`vehicle == null` の build では新しい hook はすべて null／既定値で、従来と同じ動作）。

## 共通の小さな部品（core）

| 部品 | 役割 |
| --- | --- |
| `core/acquisition/RunSequencer.kt` | プロセス共通（`AppGraph.runSequencer`）。run の開始・停止・保守（アダプター確認／定義取込／取得元変更）を 1 本の worker と run 世代で直列化。開始中の停止要求は即座に開始を取り消し、続く停止タスクが開始の残りを終わらせる。保守は run の開始中・記録中・停止中は拒否、開始は保守の終了を最大 5 s 待ち、超えたら理由付きで拒否 |
| `core/vehicle/daily/EcuLinkReadiness.kt` | 遠隔切替後の**新** ECU リンクの準備判定（最初の ECU 値）。最大 8 s、ローカル停止優先。失敗理由 `EcuReadinessReasons`（`ecu_not_ready:*`） |
| `DailyVehicleAccess.endRun(runToken)` / `tryAcquireAdapter()` | 指定 run の認可だけを失効（後の run を失効させない）／アダプター確認も run リンクと同じ 1 リンク semaphore を取得 |
| `SsmEcuSource` | 停止中に（ブロッキングな）open が返ったら即 close して終了（後方互換の追加のみ） |

## P1-1 遠隔変更を新 ECU リンク成功前に VERIFIED にしていた

- 原因: `SessionProfileSwitcher.switchTo` は revision が切り替わった時点で true、`ApplyMeasurementPlanHandler.verify` は revision ID の一致だけで VERIFIED と applied-plan 保存。`SsmEcuSource` の open/init/rebind/容量確認/読取は非同期なので、新リンクが失敗しても先に成功報告が出た。
- 修正: `ApplyMeasurementPlanHandler` / `RemotePlanRuntime` に任意の `switchReadiness: ((MeasurementProfile) -> String?)?`（既定 null = 従来どおり）。daily（`vehicle != null`）だけ `AppGraph.dailySwitchReadiness` を渡す: ECU 項目を含むプランなら `VehicleFeature.awaitSwitchReady(8000 ms)` で、新リンクの open（識別・FW・pin16）→ init → post-init rebind/容量確認を通過し、ECU 値を 1 つ以上含む観測が**セッションに記録された後**まで待つ。`ERROR`（init 失敗・容量超過・安全拒否・無応答）は即失敗、値が来ないまま 8 s で失敗、ローカル停止・run 終了・停止処理中は即中止。失敗時は `failed`（`verification_failed:ecu_not_ready:<理由>`、既存の `verification_failed:` 系の reason 形式。Server wire v1 §報告: `verified` のみが計測品質まで確認した成功）。applied-plan は保存しない。新 ECU リンクは停止（明示的な安全状態。GNSS/IMU は記録継続、未 ACK は保持）、UI に理由を表示。待機の後に revision が変わっていれば `profile_not_active`。
- 判断: 「旧設定へ戻す」は旧リンクが既に閉じており、再 open は新たな USB/K-line 接続になるため行わない（安全側 = ECU 停止）。`unknown` は再起動中断用の既存状態なので使わない（待機結果は常に確定できる）。
- ファイル: `RemoteConfigApplier.kt`、`RemotePlanRuntime.kt`、`EcuLinkReadiness.kt`、`AppGraph.kt`、`VehicleFeature.kt`（追加メンバー `awaitSwitchReady`、既定 null）、`DailyVehicleFeature.kt`（Link 毎の readiness、観測は session 記録後に readiness へ）。
- 試験（`DailySyntheticE2ETest`、合成 OpenPort/SSM、実時間、旧リンク正常→新リンク）:

| ケース | 結果 | 応答時間 |
| --- | --- | --- |
| 成功（VERIFIED の時点で新 revision の ECU 値が spool にある、applied-plan 保存） | PASS | 47 ms |
| 新リンクの init 失敗 | PASS: FAILED `ecu_not_ready:ecu_init_failed`、新リンク停止・全アダプター close、run 継続、旧 segment 保持→ACK | 2.3 s |
| init 後の容量超過（rebind 拒否） | PASS: FAILED `ecu_not_ready:plan_refused_after_init` | 17 ms |
| 無応答（init は応答、読取が無応答） | PASS: FAILED `ecu_not_ready:ecu_no_response` | 3.3 s |
| 待機中のローカル停止 | PASS: FAILED `ecu_not_ready:stopped_before_ready`（または `profile_not_active`）、< 4 s、STOPPED、リンクなし | 0.7 s |
| 失敗後に同じ planRevisionId を再送（`MeasurementUnchanged` 経路） | PASS: VERIFIED にならず applied-plan も null（追加修正、下記） | — |

- 追加修正（独立レビュー 2 回目、ae73b7f 対象）: `apply()` の `MeasurementUnchanged` 分岐が `switchedProfiles` に記録していなかったため、FAILED の後に同じプランが再送されると `verify` が readiness 確認を飛ばして VERIFIED になっていた。`MeasurementUnchanged` でも `switchedProfiles[commandId]` を記録し、verify で必ず readiness を確認するよう修正。試験 `samePlanResentAfterAFailedLinkIsNotVerified` は修正前に FAIL（Actual: VERIFIED）、修正後 PASS を確認。

## P1-2 記録開始と停止の競合で停止後に実 ECU 開始が残り得た

- 原因: `MeasurementService` の start/stop が別 coroutine で、停止は開始途中の job を待たず `running` だけで判定。開始が定義読込等で遅れている間の STOP は `session.stop()`（NOT_STARTED）と `onRunEnded()` を先に終え、その後に開始側が `sourcesFor → authorizeRun → session.start` に到達し得た。前 run の遅延 `onRunEnded` が次 run の認可を失効させる可能性もあった。
- 修正: `MeasurementService` を `RunSequencer` 経由に。開始は「`activeProfileRevision`（定義読込・検証）→ `ensureActive` → `sourcesFor`（daily: run 認可作成）→ `ensureActive` → `session.start`」。停止要求は即座にその世代を取消済みにし、開始側は次の確認点で中止して `onRunEnded(generation)` で自分の認可を失効。`session.start` 直後の停止は直列の停止タスクが `session.stop()` + `onRunEnded(generation)` を実行し、進行中の初回 open は認可失効（OpenPortSession が送信しない／factory が拒否）と `SsmEcuSource` の open 後 close で閉じる。`VehicleFeature.onRunEnded(runGeneration)`（追加メンバー、既定は従来の `onRunEnded()`）: daily は古い世代を無視し、その run の認可トークンだけを `DailyVehicleAccess.endRun(token)` で失効。onDestroy の後始末も同じ worker で実行。停止処理中の開始要求は従来どおり無視（`Busy`）。
- ファイル: `RunSequencer.kt`、`MeasurementService.kt`、`DailyVehicleAccess.kt`、`SsmEcuSource.kt`、`VehicleFeature.kt`、`DailyVehicleFeature.kt`。
- 試験（`DailyRunRaceTest`、実スレッド、遅延注入）: 定義読込中の停止→USB open 0・認可なし／認可作成後の停止→認可失効・open 0・session 未開始／初回 open 進行中の停止→open 1 回のみ・close 済み・再 open なし／stop→次 run（停止中の開始は Busy、前 run の遅延 endRun は次 run の認可を失効させない）: PASS。

## P1-3 診断用アダプター確認が run と排他されていなかった

- 原因: `checkAdapter()` は daily run の semaphore を通らず直接 USB open。UI の開始ボタンは `!logging` のみ、USB 自動開始は別経路。
- 修正: `checkAdapter` は (1) `runSequencer.runActive`（開始中・記録中・停止中）なら拒否、(2) `tryBeginMaintenance()` で保守枠を取得（開始は終了を最大 5 s 待ち、超過で理由付き拒否＋通知）、(3) `DailyVehicleAccess.tryAcquireAdapter()` で run リンクと**同じ 1 リンク semaphore**を取得してから identify。サービス側で保証（UI だけに依存しない）。UI も `vehicle.busy` 中は開始ボタンを無効化。
- ファイル: `DailyVehicleFeature.kt`、`DailyVehicleAccess.kt`、`RunSequencer.kt`、`MeasurementService.kt`、`SettingsScreen.kt`（1 行）。
- 試験（`DailyRunRaceTest`）: 開始中・記録中の確認拒否、記録中は semaphore 取得不可、run 後は可／確認中の開始は待機して開始（5 回、確認時間を変えて）で**同時 open 数の最大 = 1**（偽 opener が同時 open を計数）／保守が終わらない場合は開始拒否（open 0）: PASS。

## P1-4 センサーのみの遠隔プランで ECU 復帰不可・記録中の定義変更が可能だった

- 修正:
  - daily では GNSS/IMU のみのプランを適用前に拒否（`RemotePlanRuntime(sensorOnlyPlansAllowed = false)` → 既存理由 `plan_rejected:sensor_only_plan_unsupported`、REJECTED、何も変わらない）。他 variant は契約どおり `features.multiObservedRevisions`。
  - 定義取込・合成定義・取得元の変更は Link の有無ではなく run 状態（`RunSequencer` の保守枠。開始中・記録中・停止中は拒否、取込中の開始は待機/拒否）でロック。
  - 定義スナップショット: run 世代ごとに最初に参照したカタログを固定し、開始時の fingerprint・語彙・束縛と以後の遠隔切替が同じカタログを使う（`activeCatalog()`、run 終了で解除）。
- ファイル: `RemotePlanRuntime.kt`、`AppGraph.kt`、`DailyVehicleFeature.kt`。
- 試験: `DailySyntheticE2ETest.sensorOnlyPlanIsRefusedOnDailyAndAnEcuPlanStillWorksAfterwards`（センサーのみ→REJECTED・revision/リンク不変・open なし → 続く ECU プランは VERIFIED）PASS。記録中の取込拒否は `DailyRunRaceTest.adapterCheckIsRefusedWhileARunIsStartingOrRecording`（同じ保守枠）で core 側を確認。app の取込 UI の実操作は CI emulator smoke 範囲外（NOT RUN）。

## P2（小さいもの）

- VERIFIED キャッシュ: 定義 fingerprint × 接続 ECU の識別（端末毎の乱数 salt 付き SHA-256 の先頭 8 byte）。生の ROM ID は保存・ログしない。ECU が init されるまで（このプロセスで識別されるまで）は過去の VERIFIED を表示せず、別 ECU になれば実行時の support をリセット。旧キー（fingerprint のみ）は参照しない。
- メーターのプロファイル表示（daily のみ）: 記録中は使用中 revision（`遠隔計画` または組込プリセット名＋「（記録中）」）、停止中は解決済みの次回プリセット（「次回 vehicle_first…」の名前）。標準/fieldTest は従来表示。

## 既存 live 3 件の切り分け（40 分以内）

| 条件 | LiveServerSyncE2ETest | LiveM3ContractE2ETest | LiveRemotePlanLatencyE2ETest |
| --- | --- | --- | --- |
| Server `b9f97cd`（M3 #145/#146 以前の main）、`LIVE_SIMULATED_PLAN_DELIVERY=1` | FAIL `{ACKED=22, PENDING=44}` | FAIL | FAIL |
| Server `98c9f87`（現 main、#147）、`LIVE_SIMULATED_PLAN_DELIVERY=1`、`ROMLOGGER_LIVE_CONTRACT=m3` | PASS | PASS | PASS |
| 同 98c9f87、本 branch の `LiveDailyProductE2ETest` | — | — | PASS |

- 分類: **テスト環境**（Android/Server 契約の不整合ではない）。S6-C の実行記録（`/tmp/s6c-live-up.log`）では `live-server-up.sh` の既定 `origin/main` が未 fetch のローカル clone で `b9f97cd` に解決されており、M3 以前の Server に M3 前提の Android（GNSS/IMU の複数 revision 報告・measurement CLI）を当てていた。上の表で同じ失敗が `b9f97cd` で再現し、`98c9f87` では 3 件とも PASS。
- 再現: `LIVE_SIMULATED_PLAN_DELIVERY=1 LIVE_SERVER_REPO=<clone> bash docs/testing/scripts/live-server-up.sh b9f97cd` → `source <state>/env.sh; export ROMLOGGER_LIVE_CONTRACT=m3; ./gradlew :core:test --rerun --tests '*LiveServerSyncE2ETest*' --tests '*LiveM3ContractE2ETest*' --tests '*LiveRemotePlanLatencyE2ETest*'`。SHA を `98c9f87` にすると PASS。
- 注意（受入手順への反映候補）: (1) live-server-up.sh には SHA を明示する（未 fetch の `origin/main` に頼らない）。(2) Gradle の test は環境変数を入力として扱わず build cache から結果が復元されるため、live 試験は `--rerun` を付ける（付けないと前回の SKIP/PASS が再表示される。今回の切り分け中に実際に発生）。
- 混合センサー＋遠隔の実 Server 受入（GNSS/IMU を含む daily 製品経路）は今回も未実施（live 3 件は既存 fixture、daily live は ECU のみ）。

## テスト結果

| テスト | 結果 |
| --- | --- |
| `DailyRunRaceTest`（7、新規） | PASS |
| `DailySyntheticE2ETest`（9、うち新規 6） | PASS |
| `DailyVehicleAccessTest`（17）、`RemotePlanRuntimeTest`（19）、`SsmEcuSourceTest`（7） | PASS |
| `:core:test` 全体（コンテナ、`--rerun`、307e44b） | PASS: 484 件（skip 7 = env 未設定の live、失敗 0） |
| CI（build / emulator-smoke / daily-emulator-smoke / field-apk / field-emulator-smoke） | 307e44b: 5/5 success（run 50938483922）。2249bc1 は DailyRunRaceTest の試験側競合で build FAIL→307e44b で決定化。最終 HEAD は統合報告参照 |
| 実機・実 OpenPort・実車・実 Server・10 s の実経路（2 s ポーリング込み） | NOT RUN |

## 残課題

- 失敗後に ECU を再開するには記録の停止→開始が必要（同 run 内の自動復帰はしない。安全側の仕様）。
- 停止処理中に来た開始要求は無視（従来どおり）。開始ボタンを押し直す必要がある。
- 新しい readiness/sequencer の app 側配線は CI の compile/smoke のみで確認（daily の app unit test はない）。

## 再レビュー（a67efd1）残 P1: VERIFIED が spool 保存を保証していなかった

- 原因: readiness は `LinkSource` の tap で ECU 値を「見た」時点（`valueSeen`）で成功していた。`SessionManager.onObservation` は非同期キュー投入のみで、キュー満杯の破棄・gate 閉鎖・writer の batch 遅延（既定 100 ms）・append 失敗を呼出元から判別できない。また `valueSeen` が link `ERROR` の確認より先に評価されていた。既存の成功試験は `session.flush()` 後に spool を見ていたため、VERIFIED 時点の保存を確認できていなかった。
- 修正:
  - `SessionManager` は `spool.append` が成功した batch のうち、値を持つ ECU 観測の `run|revision` を記録し、`MeasurementSession.ecuValuePersisted(runId, revisionId)` で答える（既定実装は false = 成功にしない）。append 失敗の batch は数えない。新 run で消去。
  - `EcuLinkReadiness.await` に必須引数 `persisted` を追加。毎回 停止 → link `ERROR`/`IDLE` → (`valueSeen` かつ `persisted()`) の順に判定し、値を見ただけでは成功にしない。値を見たが bound 内に保存されなければ `ecu_not_ready:ecu_value_not_persisted`。logger ERROR（書込失敗）は既存の abort（`loggerState != LOGGING`）で `stopped_before_ready`。
  - daily `awaitSwitchReady` は切替後のセッションの run/revision を渡す。待機上限（8 s）、失敗時の安全停止・未 ACK 保持は従来どおり。Server ACK は待たない。
- 試験（`DailySyntheticE2ETest`、`session.flush()` を使わず spool を直接確認）:

| ケース | 修正前 | 修正後 |
| --- | --- | --- |
| 成功: VERIFIED 時点で新 revision の ECU 値が spool にある | FAIL | PASS |
| 新 revision 最初の append を 1.5 s 遅延 | FAIL（遅延前に VERIFIED） | PASS: VERIFIED は 1,637 ms、保存後 |
| 新 revision の append 失敗 | FAIL（VERIFIED） | PASS: FAILED `ecu_not_ready:stopped_before_ready`（120 ms）、applied-plan なし |
