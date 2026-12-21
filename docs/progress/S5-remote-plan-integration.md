# S5-A 遠隔計測プロファイル変更の製品配線・模擬E2E — 台帳

- 指示書: `docs/instructions/2026-12-21_S5_remote_plan_integration.md`（instructions/s5-remote-plan-integration。更新 8f1d764「動く縦断経路優先・同一 Field Test APK」、追補「2 秒ポーリング・承認→記録 10 秒以内」を反映）
- Issue: #60。Server 側 #144 / #145 / #146（RomRaiderServer instructions/m3-remote-plan-integration）
- 統合 branch: `sprint/s5-remote-plan-integration`、main 向け Draft PR #61。S4-A #59 は main にマージ済み（b252f4d）で取り込み済み。更新方針に従いタスク branch は作らず統合 branch に集約。
- Server 基準: RomRaiderServer main `dc829377dd62128c97cd7b3305bbbddaad40e320`（読取・隔離起動のみ。Server 変更なし）
- S4-B（`sprint/s4b-field-preflight`）とは別 branch。共有ファイルの変更は下表のとおり最小限。

## 実装（2026-12-21）

| 項目 | 内容 | 主なファイル |
| --- | --- | --- |
| A1 製品配線 | `RemotePlanRuntime` が Translator→Applier→`SessionProfileSwitcher` を AppGraph に接続。同一 run・新 segment・新 revision、旧データ保持。非記録中は `rejected:not_logging` | core/remote/RemotePlanRuntime.kt、AppGraph.kt |
| 所有者試験セッション | `RemoteTestSession`: 端末 UI の所有者操作でのみ有効。1 run 限定・最長 60 分・停止/別 run/再起動で終了。Server から有効化不可。`RemoteCommandPolicy.REMOTE_TEST_SESSION_ALLOWED=false`（標準ビルド）。実測ソースの切替はセッション中のみ（`measured_sources_need_owner_session`） | core/remote/RemoteTestSession.kt、app/sync/RemoteCommandPolicy.kt、ui/RuntimeSection.kt |
| 表示 | `AppliedMeasurementView`: 実際に記録中の revision の項目ごとに 合成/実測/古い/前 segment/欠測 を判定（欠測は値なし、前 segment の値は現在値として出さない）。メーター上部に構成・遠隔要求の結果・未取得件数・試験残り時間 | core/remote/AppliedMeasurement.kt、ui/MeterScreen.kt |
| 2 秒ポーリング | `RemotePollScheduler`: 記録中かつ遠隔有効時のみ claim を 2 秒間隔・テレメトリより先。有効化時は即時。失敗は 2→4→…→60 秒の指数バックオフ、Retry-After 優先。停止中・無効時は従来 30 秒（無効なら何も送らない） | core/remote/RemotePollScheduler.kt、app/sync/BackgroundCycle.kt |
| 連続適用の保護 | 未送達 report がある間は新しい lease を取らない（`ReportsPending`）。apply 有効時は `aligned` を得るまで reconcile を再送 | RemoteCommandProcessor.kt |
| A2 契約候補（既定 OFF） | `RemoteContractFeatures`（LEGACY = Server main の wire、未知キーを送らない）。#146 `applied_plan_revision_id`、#145 `observed_profile_revision_ids`（主＋派生 GNSS/IMU、journal に加算 migration）、#144 reconcile `resolved_commands` で一致する unknown をローカル終結（再実行なし・成功扱いなし） | WireModels.kt、CommandJournal.kt、RemoteCommandProcessor.kt |
| #59 P2 | SyncEngine: 409/422/413 応答を処理する前に pinned scope を再検査（割当変更後に隔離しない）。修正を外すと新試験が FAIL することを確認 | SyncEngine.kt |
| A3 ゲート検査 | `check-vehicle-gate.sh` が BUILD_ENABLED / CLAIM_RECONCILE_ENABLED / REMOTE_TEST_SESSION_ALLOWED を個別に「1 回だけ定義・false」で検査。true 化・削除で FAIL を確認 | docs/testing/scripts/check-vehicle-gate.sh |

## 隔離 Server E2E（2026-12-21 JST、Server dc82937、PostgreSQL 16、コンテナ内 loopback）

手順は S4-A3 と同じ（`live-server-up.sh` + `LIVE_SIMULATED_PLAN_DELIVERY=1`、venv 再利用）。

- `LiveRemotePlanE2ETest`（S4-A3 既存）: PASS（A〜C、B4 混在計画は quality=unverifiable のまま＝#145 待ち）
- `LiveServerSyncE2ETest` / `LiveServerSensorContractTest`: PASS
- `LiveRemotePlanLatencyE2ETest`（新規）: 製品配線（PRODUCTION flags＋所有者セッション）で、2 秒ループ（remote 先行）・実時間の模擬ソース・実 Server。9 回（ECU のみ／ECU+GNSS／ECU+IMU を交互）:

| 指標（issue CLI 完了 → ） | 最小 | 中央値 | 最大 |
| --- | --- | --- | --- |
| 新 revision の最初の観測を記録 | 95 ms | 438 ms | 1,994 ms |
| 端末で verified | 159 ms | 495 ms | 2,056 ms |
| Server の application=verified（CLI ポーリング 0.5〜1 秒刻み） | 2,648 ms | 2,914 ms | 4,761 ms |

  目標 10 秒に対し最大 2.0 秒（記録開始）。Server 側の verified 反映は新 profile の登録（テレメトリ）後の report 送達を含む。t0 は CLI プロセス終了時刻のため、配送可能になった実時刻より最大でプロセス終了分だけ遅い（測定値は過小側）。実車・本番の遅延、通信断・ECU 不応答時は未検証で、10 秒の保証ではない。
- 独立レビュー（pr-review-toolkit code-reviewer、P0 なし）の P1×3・P2 修正後に再測定（9 回）: 記録開始 最小 102 / 中央値 443 / 最大 1,993 ms、端末 verified 最大 2,064 ms、Server verified ≦ 4,756 ms。S4-A3 既存 E2E・同期 E2E も PASS。`LiveEnrollmentTest` は HTTPS の 2 本目の Server が必要で今回は skip（S5 で登録経路は未変更）。後片付け: uvicorn 停止、`rl_live_*` DB 0、state 削除を確認。
- 初回測定で発見・修正: 連続適用時、前回の verified report が profile 登録待ちのまま reconcile=action_required となり、次の lease を `server_state_not_aligned` で拒否していた → 上表「連続適用の保護」で修正し 9 回連続 PASS。

## 独立レビュー（2026-12-21）の指摘と対応

| 指摘 | 対応 |
| --- | --- |
| P1 apply 有効時、reconcile が aligned でなくても claim し、承認済み command を `server_state_not_aligned` で使い切る | aligned でなければ claim しない（`PollOutcome.NotAligned`、バックオフ対象） |
| P1 適用済み計画の記録が run をまたいで残る（新 run で同じ計画を再承認しても拒否、claim が実行していない計画を報告） | 適用済みを run 単位で記録し、「現在有効」は適用時の revision が実際に記録中のときだけ（`currentAppliedPlan()`）。同一 run 内の二重適用・同一 command の再実行は従来どおり拒否 |
| P1 report 送達エラー時に `ReportsPending` がバックオフを解除（2 秒ごとに再送、Retry-After 無視） | 送達エラーを `ReportsPending(failed=true, retryAfterSec)` で返し、スケジューラがバックオフ／Retry-After。profile 登録待ちはバックオフしない |
| P2 `RemoteTestSession.isActive()` が非同期で有効化直後を消しうる | `@Synchronized` |
| P2 試験開始の拒否理由が無表示 | Toast で表示（記録中のみ開始できます 等） |
| P2 `resolved_commands` の state 未使用 | 現状はローカル終結のみ（安全側）。#144 確定契約で照合 |

## ChatGPT レビュー（PR #61、HEAD 14249ac）対応と Server #147 確定契約の結合（2026-12-21 JST）

確定契約: RomRaiderServer PR #147（Wire v1.3、レビュー時 f52c471、結合時 head **bfd50a2**）。`RemoteContractFeatures.M3`
= applied_plan_revision_id（#146）+ observed_profile_revision_ids（#145）、`serverResolvedUnknown`（#144）は **OFF**
（確定契約に resolved_commands が無いため）。製品の `CONTRACT_FEATURES` は **LEGACY のまま**（本番 Server が v1.3 に
なってから、または Field Test 統合時に S4-B が切替える）。

| 指摘 | 対応 |
| --- | --- |
| P1-1 #146 明示 null | `includeAppliedPlan`（M3 のみ true）で `OkHttpAgentApi.encodeClaim` が `applied_plan_revision_id` を null／UUID で必ず出力、LEGACY ではキー自体を出さない。実 JSON を単体試験で確認、#147 実 Server で null（初回配送）と UUID（適用済み A は再配送されない）を E2E 確認 |
| P1-2 承認範囲の更新 | M3 では reconcile を毎回送り、claim の current = 承認済み scope、applied = 実適用計画。#147 実 Server で「D 適用中に E を承認（apply 未発行・端末状態不変）→ E の scope の suspend を投入」→ **217 ms で配送・verified** |
| #144 | 確定契約に resolved_commands 無し → 機能 OFF。実経路 = 端末で利用者が「結果不明の遠隔指示を確認済みにする」+ 運用者 `resolve-unknown --device-state-checked`。#147 実 Server で apply 中のプロセス停止 → unknown → resolve-unknown(failed) + ローカル確認 → 次の command が verified、終結済み command は verified にならない、を確認 |
| #145 | report は登録済みの実 revision のみ: ECU 項目のない primary は含めない、primary と派生 GNSS/IMU は sensor_kind ごと。GNSS/IMU のみの計画は M3 のときだけ許可、それ以外は `plan_rejected:sensor_only_plan_unsupported` で明示拒否。#147 実 Server で ECU+GNSS+IMU（3 revision）と GNSS のみ（1 revision）がともに quality=observed |
| Field Test 条件 | 実 bindings は未統合（S4-B が統合）。旧指示の別 run 適用防止: Accepted 時の run を保持し、apply 時に run が変わっていれば `run_changed`、試験セッション終了なら `remote_apply_disabled_before_apply` で失敗（旧設定維持）。適用済み記録は run 単位 |
| P2 「旧設定を維持」 | 切替前に止まった理由（not_accepted、scope_changed、run_changed 等）のときだけ「失敗・旧設定を維持」、それ以外は「失敗・計測状態を確認」 |

隔離 E2E（Server bfd50a2、PG16、loopback、合成データのみ）:
- `LiveM3ContractE2ETest`（新規、`ROMLOGGER_LIVE_CONTRACT=m3`）: PASS。suspend は Server に CLI が無いため、Server 自身の M3 試験と同じ INSERT を試験用 `sql.sh`（live-server-up.sh が隔離 DB 用に生成）で投入。
- `LiveRemotePlanLatencyE2ETest`（M3）: 6 回、記録開始 最小 434 / 中央値 712 / 最大 2,011 ms、Server verified ≦ 4,863 ms（目標 10 秒）。
- LEGACY 構成の既存 Live E2E（S4-A3、同期、センサ契約、遅延）も #147 上で PASS（後方互換）。後片付け: `rl_live_*` DB 0。
- 実サービス（本番 Server・実回線・実 ECU）での遅延は未確認。Field Test で確認する。

## 契約待ち・未完了

| 項目 | 状態 |
| --- | --- |
| Server #145/#146/#144 | #147（bfd50a2）で確定・隔離 Server で照合済み（上節）。製品の `CONTRACT_FEATURES` は LEGACY。本番 Server の v1.3 反映後、または Field Test 統合時に M3 へ切替 |
| 能力 snapshot（IF-004）の端末送信 | 未接続（P2）。隔離試験は従来どおり試験コードが合成 snapshot を登録 |
| Field Test への組込み | S4-B 統括が統合時に fieldTest の `REMOTE_TEST_SESSION_ALLOWED` と Server 接続、実 ECU 用 bindings（定義 XML の catalog）を接続する。標準ビルドの gate 検査は main ソースのみ対象なので fieldTest 側は S4-B の field 検査で扱う |
| 表示プリセット | Server #94 待ち（今回対象外） |

## 安全境界（指示書 §2 の要約）

- 物理端末・USB・ADB 実機・OpenPort・実車・本番 Server/DB/フラグは触っていない。
- 標準 debug/release は claim/reconcile/apply とも OFF のまま（CI gate 検査で強制）。
