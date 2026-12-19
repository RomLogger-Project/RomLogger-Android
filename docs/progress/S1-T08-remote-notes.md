# S1-T08 遠隔設定・操作 メモ

基準: Server main `b9f97cd`（wire v1 §6 IF-005/IF-006、`product_v1/commands.py`、OpenAPI CommandLease/Claim/Report/Reconcile）。
実装: `core/src/main/kotlin/io/github/zawa356/romlogger/core/remote/`（`:core`、Android SDK 不要）。

## 1. 実装したもの（実契約に沿う部分）

| 部品 | 内容 |
|---|---|
| `CommandJournal` | SQLite（`remote_commands` / `remote_reports` / `remote_meta`、`CREATE TABLE IF NOT EXISTS`）。command_id ごとに lease JSON・ローカル状態・終端フラグ・時刻。報告は (command_id, state) ごとに report_id を1回だけ採番し、本文（reported_at 含む）を保存して再送時に同一内容を送る（Server は本文ハッシュで冪等判定）。`client_state_revision` は永続カウンタで単調増加。`last_command_id`、採用中の plan revision、最後の reconcile 本文を保持。 |
| `RemoteCommandProcessor` | `reconcile()`（起動・再接続時）と `pollOnce()`（claim 1回）。lease は実行前にローカルで検証: 許可リスト＋有効な handler、各 ID が UUID、issued_at/expires_at の解析と期間、期限切れ（猶予なし。未来の issued_at のみ時計ずれ許容 既定120秒）、plan revision が現在値と一致、expected_profile_revision_id（非null時）が実際の適用中 revision と一致、ローカル安全ゲート、handler 個別検査。不正は `rejected`（理由付き）または `expired` を報告。正当なら received → applying → applied_unverified → verified/failed。各状態は永続化してから報告。報告失敗は順序を保って次回同じ report_id で再送。404/409/422 は再送不能として記録し停止しない。 |
| 重複・再起動 | journal に存在する command_id は再配送されても**再実行しない**（最後の報告を再送）。再起動時に received/applying/applied_unverified の項目は `unknown` にして報告し、reconcile の `local_execution_records` に載せる（自動再実行なし）。利用者が `acknowledgeUnknownByUser()` で閉じるまで載せ続ける。 |
| reconcile 本文 | Server は「同じ revision で内容が違うと 409」「claim は直近 reconcile と同じ revision かつ local_execution_records 空のときだけ lease を返す」。そのため状態が変わらなければ保存済み本文をそのまま再送し、変わったら revision を進める。409 を受けたら次回は新 revision。 |
| plan revision | Server は `current_plan_revision_id` と一致する plan の command しか配送しない。reconcile 応答が `aligned` のときだけ `server_expected_plan_revision_id` を採用する（配送対象を選ぶだけで、lease は毎回ローカル検証する）。 |
| `SuspendAiChangesHandler` | `suspend_ai_changes`（Server が配送する唯一の action）。永続フラグ「AI主導の変更を停止」を立てて検証する。車両・ロガーへの作用なし。解除は利用者のローカル操作 `RemoteFlags.resumeAiChangesByUser()` のみ（遠隔解除なし）。 |
| `DefaultLocalSafetyGate` | 利用者が遠隔変更を一時停止中 → 全 action 拒否。利用者が記録を停止中、または AI 変更停止中 → 計測を変える action（`apply_measurement_plan`）を拒否。Server から解除・上書きできない。 |

## 2. 模擬（mock）に限るもの

- `MockApplyMeasurementPlanHandler`（`apply_measurement_plan`）: **既定無効**（本番配線は `enabled=false` → `unsupported_action` で拒否）。Server b9f97cd はこの action を配送せず、wire v1 に計画本文（取得項目など）が無い（`plan_revision_id` のみ）ため。試験・模擬時のみ有効化し、`(planRevisionId) -> Boolean` の検証と適用コールバックを差し込む。ECU 書込みではなくロガー設定の切替を想定。
- 表示プリセットの遠隔更新: 契約に無いので**未実装**。
- 試験は `FakeCommandServer`（commands.py の claim/report/reconcile の主要規則を模した in-memory 偽 Server）で実施。実 Server・実 HTTP（T03 の OkHttp 実装）との結合は未実施（NOT RUN）。

## 3. 試験

`./gradlew :core:test --tests '*remote*'` → 17件 PASS（ファイル DB による再起動試験を含む）。
CT-12（旧 plan revision、期限切れ、expected profile 競合、再起動後の重複再配送→実行1回）、未知 action 拒否、不正 ID/時刻拒否、`applying` 中の再起動→`unknown` 報告と reconcile 掲載、報告再送で report_id 再利用、ローカルゲート拒否、client_state_revision の再起動越し単調性、未設定時は通信しない、reconcile 失敗時は claim しない。

## 4. Server への Issue 候補（Android 側だけで仕様変更扱いにしない）

1. **unknown の解消手順が無い**: reconcile に local_execution_records がある限り claim は none、`unknown` 状態の command があると新規配送も止まる。Supervisor による裁定 API（または records を閉じる正式手順）が必要。Android は利用者確認で journal 側を閉じるだけで、Server 側の `unknown` は残る。
2. **plan revision の取得経路**: claim の `current_plan_revision_id` は Agent が知っている必要があるが、wire v1 では reconcile 応答の `server_expected_plan_revision_id` しか手段が無い。採用条件（aligned 時のみ等）を契約に明記してほしい。
3. **`apply_measurement_plan` の計画本文が無い**: plan の内容（取得項目・周期・profile revision）を取得する endpoint/フィールドが無いため、実適用は実装不能。
4. **表示プリセット遠隔更新の契約が無い**（必要なら action と payload の定義が必要）。
5. **report の 404/409 の扱い**: 終端後の遅延報告や Server 側取消時の 409 をどう再同期すべきか（現状 Android は再送不能として記録し reconcile に委ねる）。
6. `local_execution_records` の要素形式が `dict` のみで未規定（Android は command_id/action/plan_revision_id/state/result_reason/updated_at を送る）。

## 5. 統合時の配線（統括向け）

- `CommandJournal(androidSqlDriver, SystemClock)`、`RemoteFlags(journal)`。
- handlers: `suspend_ai_changes` → `SuspendAiChangesHandler(flags)`、`apply_measurement_plan` → `MockApplyMeasurementPlanHandler(enabled = false, ...)`。
- gate: `DefaultLocalSafetyGate(remoteChangesPaused = 設定, loggingStoppedByUser = 利用者停止状態, aiChangesSuspended = { flags.aiChangesSuspended })`。
- localState: 現在の run_id と実際に適用中の profile revision id（UUID）。
- 起動・再接続時に `reconcile()`、以後 SyncRunner/WorkManager から `pollOnce()`（ブロッキング I/O、バックグラウンドスレッド）。claim は Server 側 `ROMLOGGER_ENABLE_COMMAND_CLAIM=true` 時のみ有効。
