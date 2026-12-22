# S2-D 計測プロファイル・表示プリセットの Server 受信 — 担当報告

> 2026-12-22: 表示 preset の「契約なし」「欠落」は [S12-D](S12-D.md) で解消（表示配送契約 v1）。以下の表示に関する記述は当時の記録。

- 指示書: `docs/instructions/2026-12-20_S2_parallel.md` §3 S2-D / `docs/progress/S2-briefs.md`
- branch: `task/s2-d-remote-profile`（基準 `51e47b6`）→ PR 先 `sprint/s2-android-parallel`
- 所有範囲: `core/remote/**`、`core/definitions/**`、`core/config/**`（display 除く）、`app/sync/**` の遠隔適用部分

## 1. Server 契約の照合結果（RomRaiderServer main `acbdbf6`、読取のみ）

| 項目 | main の状態 | 根拠 |
| --- | --- | --- |
| 配送可能 action | `suspend_ai_changes` のみ | `product_v1/commands.py` `DELIVERABLE_ACTIONS = ("suspend_ai_changes",)` |
| `apply_measurement_plan` | OpenAPI enum にあるが配送されない | 同上 |
| 計画 payload | **なし**（lease は `plan_revision_id` のみ） | wire v1 IF-005 / `_lease_payload` |
| 版/対象/期限 | lease の `plan_revision_id`・`expires_at`・`issued_at`・`expected_profile_revision_id`、対象は claim の device/vehicle scope | wire v1 §6 |
| report / reconcile | 既存どおり（状態遷移、reconcile は計画変更を認可しない） | `commands.py` |
| 表示 preset | **契約なし** | wire v1 に概念なし |

未統合の [RomRaiderServer#84](https://github.com/zawa356/RomRaiderServer/pull/84)（S3-C、head `861884d`、base `sprint/server-s2-s4`）が lease に任意 `measurement_plan` を追加する案を持つが、指示書どおり**本番契約とみなさない**。

結論: main に利用可能な契約がないため、**受信/検証/適用インターフェイスと模擬試験のみ**。本番フラグは OFF（`RemoteConfigFlags.PRODUCTION`）。Android 側に endpoint・wire 項目は追加していない（`WireCommandLease` 未変更）。

## 2. 実装（`core/remote/`）

| ファイル | 内容 |
| --- | --- |
| `RemoteConfigModels.kt` | `RemoteConfigFlags`（既定・本番とも OFF）、#84 の draft 形の `DraftMeasurementPlan` と厳格デコーダ（未知キー拒否・64KiB/200件上限）、`RemoteApplyResult` |
| `MeasurementPlanTranslator.kt` | 計画→`MeasurementProfile`。ECU 項目は必須引数の `ParameterCatalog`（ユーザー提供 XML 定義の `LoggerDefinition.catalog()` を想定、mock 時のみ StandardParameterCatalog）で存在・チャネル・単位を検証。GNSS/IMU は StandardParameters の語彙（S2-B 統合後は Server カタログ名 `gnss.latitude` 等）。周期の混在拒否。最終的に `MeasurementProfileValidator`（K-Line 20項目ガード・周期範囲）を必ず通す |
| `RemoteConfigApplier.kt` | `RemoteConfigApplier`（計測: 内容ハッシュが変わる時だけ新 `ProfileRevision`→新 segment、同一なら維持。表示: preset のみ差替え、計測 profile 不変）、`ApplyMeasurementPlanHandler`（フラグ OFF なら disabled）、`RemoteDisplayPresetReceiver`（wire action なし、フラグ OFF） |
| `RemoteModels.kt` / `RemoteCommandProcessor.kt` | `CommandHandler.requiresCurrentPlanMatch`（既定 true）を追加。新しい計画を入れる action だけ false にでき、その場合 handler の precheck が版規則を持つ。既存 action の挙動は不変 |

拒否される指示（処理器の既存検査＋handler 検査）:
- フラグ OFF → `unsupported_action`
- 同一 command_id の再配送 → 再実行せず前回 report を再送（既存）
- 適用済み計画の別 command → `plan_already_applied`／現行計画と同一 → `plan_already_current`
- 期限切れ → `expired`／`suspend_ai_changes` 後・利用者停止・遠隔変更一時停止 → `local_safety_gate:*`
- payload 欠落・不正・版不一致 → `plan_payload_missing` / `plan_malformed` / `plan_revision_mismatch`
- reconcile で現行計画が未採用 → `no_current_plan`
- 未知項目・単位不一致・未対応 sensor・周期混在・上限超過 → `plan_rejected:<code>`
- 受付後に端末/車両の割当が変わった → `failed: scope_changed`
- 切替拒否 → `failed: profile_switch_refused`（直前 revision を維持）

`suspend_ai_changes` は従来どおり（`SuspendAiChangesHandler` 未変更）。解除はローカル利用者のみ。

## 3. 試験

`core/src/test/kotlin/.../core/remote/RemoteConfigTest.kt`（合成 fixture のみ）。結果は PR 本文に記載。

## 4. Server 対応待ち・再開条件

| 待ち | 対象 | 再開条件 |
| --- | --- | --- |
| **版規則の再導出** | RomRaiderServer#84（#71）| 現在の「lease は新しい計画を運ぶので current と一致不要（ただし reconcile で current を採用済みであることは必須、`no_current_plan`）」は #84 由来の暫定規則。Server main の claim（`commands.py:157`）は `plan_revision_id == current_plan_revision_id` の lease しか返さないため、main 相手では全 lease が `plan_already_current` で拒否される（フラグ OFF なので無害）。Server 契約統合後に版規則を再導出する |
| `content_hash` 照合・`capability_snapshot_id` | 同上 | **延期**。Server の正規化ハッシュ方式が契約に無く、Agent は capability snapshot ID を保持していないため照合しない。契約で方式が定まったら照合を追加 |
| 表示 preset 受信の期限・対象端末/車両・重複指示の検査 | Server に契約なし | **欠落**（検査できる項目が無い）。現状は同一 preset・同 ID の非新版のみ拒否。フラグを ON にする前に契約と同時に追加すること |
| 計画 payload の wire 契約 | RomRaiderServer#84（#71）| Server main に統合され、wire v1/OpenAPI に `measurement_plan` が確定したら、`WireCommandLease`（core/sync、共有）へ任意項目を追加し `ApplyMeasurementPlanHandler.planPayload` に接続。schema 名・項目名を再照合 |
| Server 側 parameter ID と Android ID の対応 | S2-B / Server capability | ECU は capability snapshot の ID、GNSS/IMU は #78 の ID。対応表が決まるまで Android 語彙で検証 |
| 適用後の profile revision 登録 | #84 は `applied_unverified`/`verified` に登録済み `observed_profile_revision_id` を要求 | app 側 switcher 実装時、verified 報告前に新 revision を `putProfileRevision` 済みにする |
| 表示 preset の遠隔配信 | Server に契約なし（#84 §6 で Issue 候補） | Server 契約ができたら `RemoteDisplayPresetReceiver.receive()` に接続 |
| 実車での動的適用 | Server/Android とも未解禁 | ユーザー判断と実機受入後 |

## 5. 未実施・範囲外

- app 側の配線（`AppGraph` は共有ファイルのため未変更。現行の `MockApplyMeasurementPlanHandler(enabled=false)` のまま本番挙動は不変）。実 switcher（`LoggingSession` の segment 切替）と表示 sink の実装は、契約確定後に統括/S2-C と調整。
- 実機・実 Server: NOT RUN（クラウド範囲外）。
