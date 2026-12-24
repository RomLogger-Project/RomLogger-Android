# S4-A3 Server 結合・遠隔計測の模擬端末 E2E — 担当報告

- 指示書: `docs/instructions/2026-12-21_S4_cloud_preflight.md` §2・§3 S4-A3
- branch: `task/s4-a3-server-e2e`（基準 `e437dd5`、PR 先 `sprint/s4-android-preflight`）
- Server: RomRaiderServer main `b2c46fc7f0fce3cb2a286a531617123c95b991cb`（読取・隔離起動のみ。変更・commit・push なし）
- 関連: Issue #36（恒久 409・claim 停止スイッチ）、#27/#33（登録。再実装なし）、Server #88/W4（計測計画・模擬配送）

## 1. 契約照合（Server b2c46fc → Android）

| Server 契約・コード | Android 実装 | 結果 |
| --- | --- | --- |
| wire v1 §4.2〜4.3 原子的 ACK（`committed`・件数一致のみ ACK） | `SyncEngine.postChecked` | 一致（変更なし）。隔離 Server で ACK・重複 0 を確認 |
| wire v1 §3 定義先行、422 `UNKNOWN_PROFILE_REVISION` | `SyncEngine.registerProfiles` / 422 で再登録 | 一致。登録前の観測は 422・PENDING 保持→登録後 ACK |
| wire v1 §4.5 sensor_kind / source_kind（#68） | `WireMapper`・派生 revision | 一致。(ecu/gnss/imu, synthetic) と (gnss/imu, device_sensor) |
| `store._ensure_run` 409 `RUN_CONFLICT`、`PROFILE_SCOPE`、`SEGMENT_CONFLICT`、`SEGMENT_PROFILE_CONFLICT`（`record_id` なし、`retryable=false`） | **修正（#36）**: `SyncEngine.PERMANENT_409`。RUN_CONFLICT はバッチを隔離、他は二分して該当レコードだけ隔離。backoff しない | 以前は全体 backoff で他 run も停止 |
| 未知の 409 コード（wire v1 §7「未知コードは安全側に保留」） | 従来どおり保持＋backoff | 変更なし |
| IF-005 claim、`ROMLOGGER_ENABLE_COMMAND_CLAIM`（本番 false） | **追加（#36）**: `RemoteCommandProcessor(enabled=…)`。app は `RemoteCommandPolicy.CLAIM_RECONCILE_ENABLED = false`（コード定数） | 停止時は claim/reconcile/report を一切送らない |
| IF-005 v1.2 lease 任意 `measurement_plan`（`delivery.lease_plan`: schema, plan_revision_id, content_hash, purpose, capability_snapshot_id, parameters[parameter_id,name,unit,sensor_kind,rate_hz]） | `WireCommandLease.measurementPlan: JsonObject?` → `MeasurementPlanJson`（未知キー拒否・64KiB/200件）→ `MeasurementPlanTranslator` | 名称を Draft* から確定名へ変更。schema `romlogger.measurement_plan.v1` |
| claim: apply は `plan_revision_id IS DISTINCT FROM current_plan_revision_id` のときだけ配送（一致＝適用済み） | **再導出**: apply ハンドラー有効時のみ claim の `current_plan_revision_id` に「端末で適用・検証済みの計画」(`CommandJournal.appliedPlanRevisionId`) を送る。無効時（本番）は従来どおり reconcile で採用した計画 | S2-D の暫定規則（`no_current_plan`）は b2c46fc では全 lease 拒否になるため置換 |
| reconcile `server_expected_plan_revision_id` は承認済み計画（実適用とは別、measurement_plan_v1 §6） | precheck は「最後の reconcile が `aligned`」を要求（`server_state_not_aligned`）。適用済み判定は端末ジャーナル | |
| report: apply の `applied_unverified`/`verified` は登録済み `observed_profile_revision_id` 必須（422 `UNKNOWN_PROFILE_REVISION`） | 新 revision の登録は SyncEngine（定義先行）に任せ、その 422 だけ報告を保留して再送（最大 20 回、順序維持）。以降は undeliverable | 隔離 Server で applying→（登録）→applied_unverified→verified を確認 |
| report 状態遷移・report_id 冪等・reconcile は自動再実行しない | 既存 `CommandJournal`/`recoverInterrupted`（中断は `unknown`、再実行しない） | 一致。隔離 Server で確認 |
| `get_plan_status.stages`（accepted / delivery / application / quality を別状態） | 試験で段階ごとに検証 | 一致 |
| quality: 報告 profile が計画項目を全部含む観測だけ `observed` | Android は 1 revision = 1 sensor_kind（S2-B） | **ECU のみの計画は observed、GNSS/IMU を含む計画は `unverifiable`**（BLOCKED-1） |
| 表示 preset の遠隔変更 | 契約なし（measurement_plan_v1 §6 で Issue 候補） | 本番配線しない（`RemoteDisplayPresetReceiver` は flag OFF のまま） |
| enrollment v1.0（#33） | 既存 `EnrollmentController` | `LiveEnrollmentTest` を隔離 HTTPS Server で再実行し PASS |

## 2. 安全上の扱い

- 実車・本番は計画変更 OFF 固定: app は `RemoteConfigFlags.PRODUCTION`（全 OFF）と無効ハンドラーを配線。永続設定・リモートから ON にする経路なし。さらに claim/reconcile 自体を `RemoteCommandPolicy.CLAIM_RECONCILE_ENABLED = false` で停止。
- 適用を有効にするのは隔離合成試験のコード内フラグ（`RemoteConfigFlags(applyMeasurementPlan = true)`）と、試験用 Server を `LIVE_SIMULATED_PLAN_DELIVERY=1` で起動したときだけ。
- Server の `simulated` は管理者ラベルで実車の安全証明ではない。隔離試験 A で「simulated 端末＋Android 本番フラグ」→ lease は届くが Android が `unsupported_action` で拒否し切替 0 を確認。
- MCP 下書き → 管理者承認 → 配送 → 端末適用 → 観測は別状態として試験（下書きのみ・承認のみでは claim が none、issue 後 delivery=pending、適用は端末報告、観測は Server 判定）。
- 旧設定保持と失敗を区別: 計画が不正なら `rejected`（何も変えない）、切替不能は `failed: profile_switch_refused`（直前 revision を維持）。
- 再起動で未知結果を再実行しない: 適用中のプロセス死 → 再起動後 `unknown` を報告、再配送されても実行しない。

## 3. 隔離 E2E 手順

Docker デーモンはこのコンテナで利用不可（`docker info` 失敗）のため、既存スクリプト（venv＋コンテナ内 PostgreSQL 16、loopback のみ）で代替。

```bash
git -C /home/user/RomRaiderServer worktree add /home/user/wt/server-s4 b2c46fc7f0fce3cb2a286a531617123c95b991cb
python3 -m venv /home/user/wt/server-s4-venv && /home/user/wt/server-s4-venv/bin/pip install -r /home/user/wt/server-s4/requirements.txt
service postgresql start
LIVE_SERVER_REPO=/home/user/wt/server-s4 LIVE_VENV=/home/user/wt/server-s4-venv LIVE_SIMULATED_PLAN_DELIVERY=1 \
  bash docs/testing/scripts/live-server-up.sh b2c46fc7f0fce3cb2a286a531617123c95b991cb
source <state>/env.sh          # ROMLOGGER_LIVE_SERVER_* と ROMLOGGER_LIVE_ADMIN_CMD（使い捨て DB 向け Server CLI）
./gradlew :core:test --tests '*e2e.Live*'
bash docs/testing/scripts/live-server-down.sh <state>
```

- `live-server-up.sh` の追加: `LIVE_VENV`（既存 venv 再利用、削除しない）、`LIVE_SIMULATED_PLAN_DELIVERY=1`（その uvicorn だけに claim/模擬配送フラグ）、`<state>/admin.sh`（権限 700、使い捨て DB に対して `python -m <Server CLI>`）。
- 登録試験（`LiveEnrollmentTest`）は同じ DB に対し、私設 CA の `localhost` 証明書で 2 本目の uvicorn を 127.0.0.1:18443 で HTTPS 起動し、`ROMLOGGER_ENROLLMENT_SECRET` を state 内ファイルから与えて実行（issue27 記録と同じ手順）。
- token・DB パスワード・登録 secret は state ディレクトリ内のみ。ログ・PR に出していない。

## 4. 結果（2026-12-21、Server b2c46fc、PostgreSQL 16、JDK 21 コンテナ）

| 試験 | 結果 | 内容 |
| --- | --- | --- |
| `LiveServerSensorContractTest`（既存） | PASS | オフライン→再起動→117 件全 ACK。組 (ecu,synthetic)(gnss,synthetic)(imu,synthetic)(gnss,device_sensor)(imu,device_sensor) |
| `LiveEnrollmentTest`（既存、HTTPS） | PASS | 未信頼 CA は TLS 失敗、無効コードで既存設定保持、区切り入力で 201→切替、同コード再送 400、旧登録 run 非送信・新登録 run ACK、失効後 401/AUTH_FAILED |
| `LiveServerSyncE2ETest`（新規） | PASS | 1) オフライン 3 回 ACK=0→再起動→66 件（観測 55）全 ACK、Server 観測 55 件・record_id 一致、sequence 0..65 連続。2) 66 件再送: inserted 0 / duplicate 66、行の重複 0。3) 定義未登録の観測は 422 `UNKNOWN_PROFILE_REVISION`・PENDING 保持→登録後 ACK。4) 割当変更: A の未 ACK run は B では送られず PENDING、B の run は B のみ、A に戻すと A へ ACK。5) #36 `RUN_CONFLICT`: 5 件 QUARANTINED（保持）、同端末の別 run は ACK、backoff 0、A の Server データ不変。6) GNSS 送信 OFF: Server には ecu/imu のみ、GNSS 3 件は LOCAL_ONLY。7) 端末失効: AUTH_FAILED、run は PENDING 63/LOCAL_ONLY 3 で保持、Server 401 |
| `LiveRemotePlanE2ETest`（新規） | PASS | A) simulated 端末＋本番フラグ: `unsupported_action`、切替 0。B1) 下書きのみ・承認のみでは claim none、issue 後 delivery=pending。B2) 記録中に適用→新 revision・新 segment、オフライン中 40 件保持→全 ACK、stages = approved / delivered / verified / quality **observed**（ecu.boost, ecu.engine_speed, ecu.throttle、source_kinds=[synthetic], synthetic=true）。B3) 同計画は再配送されない。B4) ECU+GNSS 計画: application=verified、quality=**unverifiable**（`observed_profile_lacks_planned_parameters`、BLOCKED-1）。B5) 単位不一致（capability `ecu.boost`=psi）→ `plan_rejected:unit_mismatch`、revision 不変。B6) 利用者停止 → `local_safety_gate:logging_stopped_by_user`。B7) 期限切れ → expired。B8) 適用中プロセス死 → 再起動後 unknown、再実行なし、以後の claim は Server が保留。C) 非 simulated 端末への issue は Server が `conflict`。run 5,304 件の sequence 重複 0・隔離 0 |

ローカル `:core:test`（env なし＝CI 相当）: 354 件、skip 4（Live 4 本）、失敗 0。後片付け: uvicorn 2 本停止、`rl_live_*` DB/role 0、state ディレクトリ削除を確認。

注: 隔離試験の ECU 計画可能項目は、試験コードが合成端末の token で capability snapshot（`possibly_supported`、evidence に「合成 mock、実 ECU ではない」）を登録して作った。承認は `--accept-unverified` を明示。Android 本体は capability snapshot をまだ送らない（下記 P2）。

## 5. BLOCKED と Server Issue 候補（Server Issue は作成していない）

### BLOCKED-1: GNSS/IMU を含む計画の観測確認ができない
- 事実: Android は S2-B 以降 1 profile revision = 1 sensor_kind（ECU 主 revision ＋ GNSS/IMU 派生 revision、Server の segment→profile 固定に合わせた設計）。apply 報告は `observed_profile_revision_id` を 1 つしか持てず、Server の quality は「その profile が計画項目をすべて含む」ことを要求するため、混在計画は必ず `unverifiable`。
- Issue 案（Server）: 「apply 報告で複数の観測 profile revision を受け付ける（例: 任意 `observed_profile_revision_ids[]`、または派生 revision の親 `parent_profile_revision_id` を profile 登録に任意追加し quality で親子を合算）。wire v1 後方互換の任意項目として。」

### BLOCKED-2（設計上の制約、試験モードのみ影響）: claim の `current_plan_revision_id` の二重の意味
- 事実: apply は「端末の現行計画と異なる」ときだけ配送され、他 action（`suspend_ai_changes`）は「現行計画と一致」するときだけ配送される。Android は apply 有効時に適用済み計画を送るため、新しく承認された計画の task に対する `suspend_ai_changes` は、その計画を端末が適用するまで配送されない（本番は apply 無効なので従来どおり）。
- Issue 案（Server）: 「claim に任意 `applied_plan_revision_id`（端末が実際に適用した計測計画）を追加し、apply の重複判定はそちらで行う。`current_plan_revision_id` は従来の意味（承認範囲の照合）に戻す。」

### BLOCKED-3: `unknown` になった apply は端末側から解消できない
- 事実: Server は unknown を「遅延 report が来るまで同端末の claim を止める」設計（measurement_plan_v1 §6 運用注意）。Android の `acknowledgeUnknownByUser` はローカルで reconcile から外すだけで、Server の command は unknown のまま。管理者による解決手段が契約にない。
- Issue 案（Server）: 「unknown のコマンドを管理者が理由付きで終結（例: `resolve --as failed|cancelled`）できる CLI/管理 API。端末の実状態を断定しない文言で監査に残す。」

### 表示 preset の遠隔変更
- 契約なし（Server 側も Issue 候補として記載済み）。本番配線なし、試験もしない。

## 6. 残課題

| 優先 | 内容 |
| --- | --- |
| P2 | `content_hash` を Agent で照合しない（Server の正規化 `store.digest` は Agent が再計算する前提ではない: measurement_plan_v1 §6）。`capability_snapshot_id` も未照合 |
| P2 | Android が capability snapshot（IF-004）を送らない。実際の ECU 計画には利用者提供の定義と実 ECU 根拠が必要で、別スプリント判断 |
| P2 | app 側の `MeasurementProfileSwitcher`（`SessionProfileSwitcher` を core に追加済み）を製品に配線していない。計画変更は製品で OFF 固定のため不要 |
| P3 | RUN_CONFLICT はバッチ単位で隔離するため、大きな run では隔離までに run 件数/128 回の要求が出る（有限・他 run に影響なし） |
| 判断 | `RemoteCommandPolicy.CLAIM_RECONCILE_ENABLED = false` を製品既定にした（本番 Server も claim 無効のため機能損失なし）。Lab で reconcile を観察したい場合は定数変更の専用ビルドが必要 |

## 7. 変更ファイル

- core/sync: `SyncEngine.kt`（#36 恒久 409）、`WireModels.kt`（lease 任意 `measurement_plan`）
- core/remote: `RemoteCommandProcessor.kt`（停止スイッチ、claim の計画版、apply 報告の profile 待ち）、`CommandJournal.kt`（適用済み計画・reconcile 状態）、`RemoteConfigApplier.kt`（版規則再導出、既定 payload）、`RemoteConfigModels.kt`・`MeasurementPlanTranslator.kt`（確定契約名・文書）、`SessionProfileSwitcher.kt`（新規）
- app/sync: `RemoteCommandPolicy.kt`（新規、定数）。共有 `AppGraph.kt` は `enabled = { RemoteCommandPolicy.CLAIM_RECONCILE_ENABLED }` の 1 行とコメント・import のみ
- tests: `SyncEngineTest`、`FakeAgentServer`、`RemoteConfigTest`、`FakeCommandServer`、`SessionProfileSwitcherTest`（新規）、e2e `LiveAdmin`・`LiveServerSyncE2ETest`・`LiveRemotePlanE2ETest`（新規、env が無ければ skip）
- docs/testing/scripts/live-server-up.sh（`LIVE_VENV`、`LIVE_SIMULATED_PLAN_DELIVERY`、admin.sh）
