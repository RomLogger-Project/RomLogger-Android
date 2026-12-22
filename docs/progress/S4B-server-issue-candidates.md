# S4-B Server 側 Issue 候補（S4-A BLOCKED 1〜3 と表示プリセット契約）

- 作成: 2026-12-21 17:40 JST、S4-B タスク B3（[指示書](../instructions/2026-12-21_S4B_field_apk_preflight.md) §3 B3）。基準 `8ba1cea`。
- 出典: [S4-A3 報告](S4-A3-server-e2e.md) §1・§5（Server main `b2c46fc7f0fce3cb2a286a531617123c95b991cb` で照合・隔離試験）、[S4 台帳](S4.md)「BLOCKED」。
- **Issue は作成していない。Server（zawa356/RomRaiderServer）のコード・契約も変更していない。** 起票するかはオーナー判断（S4 台帳「ユーザー判断が必要な事項」3.）。以下は起票する場合の文面案。
- 重複確認は `gh api -X GET search/issues`（REST）で 2026-12-21 17:35 JST に実施（§5）。

## 1. 初回受入のブロッカーではない理由（共通）

S4-B の初回実車確認（[s4b-first-field-check.md](../testing/s4b-first-field-check.md)）で使う field 版は、**Server 接続なし（ローカル記録のみ）・遠隔計画 claim/reconcile/apply なし・表示プリセット受信なし**で、固定の 1〜2 項目を端末内 DB に MEASURED で記録するだけ。下の 4 件はいずれも「Server からの計画配送・適用・観測確認・表示変更」の経路でだけ現れる問題であり、field 版はその経路を通らない。通常版も製品既定で `RemoteConfigFlags.PRODUCTION`（適用 OFF）・`RemoteCommandPolicy.CLAIM_RECONCILE_ENABLED = false` のため、本番でも発生しない（BLOCKED-2 は apply 有効の試験モードのみ）。したがって固定プロファイルのローカル実車記録を妨げず、初回受入のブロッカーにしない。

## 2. 優先順と依存

| 順 | 候補 | 優先 | 依存 | 理由 |
|---|---|---|---|---|
| 1 | C-3 unknown apply の管理者終結 | P2 | なし（単独で可） | 遠隔計画を Lab で再開した時点で、プロセス死 1 回で同端末の claim が止まり続ける（運用上の詰まり）。CLI のみで小さく閉じられる |
| 2 | C-1 複数 sensor_kind の観測照合 | P2 | Server #71（計測計画 MVP）の quality 判定。C-2 と同じ report/claim 周辺なので同時期に設計するとよい | GNSS/IMU を含む計画が常に `unverifiable`。ECU のみの計画では問題なし |
| 3 | C-2 claim の適用済み計画版の分離 | P3 | C-1 と同時設計が望ましい（apply 報告の版の意味を揃える） | apply 有効の試験モードでのみ `suspend_ai_changes` 配送が遅れる。本番は claim OFF で影響なし |
| 4 | C-4 表示プリセット配信契約 | P3（既存 Issue #94） | 既存 #94 / 親 #76。Android メーターの実機安定後 | 既存 Issue で「Server MVP の非ブロッカー」と整理済み。新規起票は不要 |

Android 側は各 Issue の契約確定後に対応する（Android だけでサーバー仕様を変更扱いにしない。AGENTS.md）。実車の遠隔動的変更はいずれの候補でも範囲外（別承認ゲート）。

## 3. Issue 候補（文面案）

### C-1. [Server] apply 報告で複数の観測 profile revision を照合できるようにする（S4-A BLOCKED-1）

- 背景: Android は S2-B 以降、1 profile revision = 1 sensor_kind（ECU 主 revision ＋ GNSS/IMU 派生 revision。Server の segment→profile 固定に合わせた設計）。apply 報告（IF-005 report）は `observed_profile_revision_id` を 1 つしか持てず、quality は「その profile が計画項目をすべて含む観測」だけを `observed` とするため、ECU＋GNSS/IMU の混在計画は必ず `unverifiable`（`observed_profile_lacks_planned_parameters`）。S4-A3 の隔離 E2E B4 で確認（Server b2c46fc）。
- 提案（どちらか、wire v1 後方互換の任意項目として）:
  - (a) report に任意 `observed_profile_revision_ids[]` を追加し、quality はその和集合で計画項目を照合する。
  - (b) profile 登録に任意 `parent_profile_revision_id` を追加し、quality で親子 revision を合算する。
- 受入条件:
  - 既存の単一 `observed_profile_revision_id` だけの報告は従来どおりの判定（後方互換）。
  - 合成端末で ECU＋GNSS＋IMU の計画を適用 → 各 sensor_kind の revision を報告 → quality `observed`。一部の sensor_kind の観測が欠ければ `unverifiable` のまま。
  - 未登録 revision を含む報告は従来どおり 422 `UNKNOWN_PROFILE_REVISION`。別端末・別車両の revision は拒否。
  - 実車・本番の計画適用は OFF のまま（試験は模擬配送フラグの隔離 Server のみ）。
- 範囲外: Android の revision 分割方式の変更、実車への配送。

### C-2. [Server] claim に端末の適用済み計画版 `applied_plan_revision_id` を分離する（S4-A BLOCKED-2）

- 背景: claim の `current_plan_revision_id` は、apply では「端末の現行計画と異なるときだけ配送」、他 action（`suspend_ai_changes`）では「現行計画と一致するときだけ配送」と逆向きに使われる。Android は apply 有効時に適用済み計画を送るため、新しく承認された計画の task に対する `suspend_ai_changes` は、端末がその計画を適用するまで配送されない（S4-A3 §5）。本番は claim 無効のため影響なし。
- 提案: claim に任意 `applied_plan_revision_id`（端末で適用・検証済みの計測計画）を追加し、apply の重複判定はこれで行う。`current_plan_revision_id` は従来の意味（承認範囲の照合）に戻す。未送信の端末は従来の判定（後方互換）。
- 受入条件:
  - `applied_plan_revision_id` なしの claim は現行どおり。
  - あり: 同じ計画は再配送されない／新計画の task に対する `suspend_ai_changes` が未適用でも配送される。
  - 状態遷移・report_id 冪等・期限の既存試験が通る。
- 依存: C-1 と同じ report/claim の版の意味を扱うため、同時に設計するとよい。
- 範囲外: claim の本番有効化（`ROMLOGGER_ENABLE_COMMAND_CLAIM` は本番 false のまま）。

### C-3. [Server] unknown になった apply を管理者が理由付きで終結できるようにする（S4-A BLOCKED-3）

- 背景: 適用中にプロセスが落ちると Android は再起動後 `unknown` を報告し再実行しない（安全側）。Server は unknown を「遅延 report が来るまで同端末の claim を止める」設計（measurement_plan_v1 §6 運用注意）。Android の `acknowledgeUnknownByUser` はローカルで reconcile から外すだけで、Server の command は unknown のまま残り、解消手段が契約にない（S4-A3 隔離 E2E B8）。
- 提案: 管理 CLI（必要なら管理 API）で unknown のコマンドを `resolve --as failed|cancelled --reason <文字列>` のように終結できるようにする。監査には「端末の実状態は不明。管理者が終結」と、端末状態を断定しない文言で残す。終結後、その端末の claim 保留を解除。
- 受入条件:
  - unknown 以外の状態には適用できない（拒否）。
  - 終結後に遅れて届いた report は記録するが状態を巻き戻さない（または既存規則どおり拒否）—どちらにするか Issue 内で決める。
  - 監査記録に実行者・時刻・理由・元状態が残る。
  - 模擬端末: 適用中プロセス死 → unknown → 管理者終結 → 以後の claim が再開、を試験。
- 範囲外: 端末側からの自動終結、実車。

### C-4. 表示プリセット配信契約 → **既存 Issue #94 を使う（新規起票しない）**

- 既存: [RomRaiderServer#94](https://github.com/zawa356/RomRaiderServer/issues/94)「[Server/Android] 表示プリセットの配信契約（#76 の具体化）」（open、2026-12-20 更新、親 #76）。`display_preset_revision`、Server 側検査、承認方式・配送方式の決定、端末側の停車中のみ切替・失敗時維持・報告、本番既定 OFF、受入（合成・模擬端末）まで記載済みで、S4-A の整理（契約なしのため Android の `RemoteDisplayPresetReceiver` は flag OFF・未配線）と矛盾しない。
- S4-A からの追記候補（オーナーが望めば #94 にコメント）: Android 側は受け口が flag OFF のまま S4-A 統合済み、field 版は表示プリセットを受けない、の 2 点。コメントも本タスクでは投稿していない。

## 4. 関連する既存 Issue（重複ではないが参照先）

| Issue | 状態 | 関係 |
|---|---|---|
| [#71](https://github.com/zawa356/RomRaiderServer/issues/71) [M3] Server主導の計測設定・配送 MVP | open | C-1〜C-3 の親領域（配送・結果/適用状態の保存）。チェック項目に複数 sensor_kind 照合・unknown 終結・版の分離は無い |
| [#128](https://github.com/zawa356/RomRaiderServer/issues/128) [Web Console / W4] 計測計画の確認・承認 | open | C-3 の終結操作を Web から出す場合の置き場候補。現状の範囲には含まれない |
| [#10](https://github.com/zawa356/RomRaiderServer/issues/10) Phase 5–6: 安全Supervisor・計測計画 | open | 上位方針（走行中変更は無効）。"unknown" の一般記述のみ |
| [#76](https://github.com/zawa356/RomRaiderServer/issues/76) 表示プロファイル | open | #94 の親 |
| [#68](https://github.com/zawa356/RomRaiderServer/issues/68) GNSS/IMU 受信契約 | closed | sensor_kind の分離（C-1 の前提） |

## 5. 重複確認の結果（2026-12-21 17:35 JST）

コマンド形式: `gh api -X GET search/issues -f q='repo:zawa356/RomRaiderServer is:issue <語>'`（`is:issue`/`is:pull-request` の指定がないと 422 になるため付与）。PR も同じ語で確認。

| 語 | Issue | PR | 判定 |
|---|---|---|---|
| `observed_profile_revision_ids` / `observed_profile` / `parent_profile_revision_id` | 0 | 0 | C-1 重複なし |
| `unverifiable` / `quality` | 0 | 1 / 6（いずれも closed の実装・統合 PR） | C-1 重複なし |
| `sensor_kind` | #68（closed） | #78/#79/#82（closed） | 前提の実装のみ。重複なし |
| `applied_plan_revision_id` / `applied_plan` / `current_plan_revision_id` / `plan_revision` | 0 | 0 | C-2 重複なし |
| `suspend_ai_changes` | 0 | 3（closed） | C-2 重複なし |
| `claim` | #71、#128、#6 | 13（closed） | 親領域のみ。C-2/C-3 の具体項目なし |
| `unknown` / `unknown コマンド` | #10 のみ | 8（closed） | C-3 重複なし（#10 は一般方針） |
| `resolve` / `unknown 解決` / `管理者 終結` / `cancel command` | 0 | 0 | C-3 重複なし |
| `preset` / `表示` | **#94**（open）、#76 ほか | — | **C-4 は #94 と重複 → 新規起票しない** |
| `measurement_plan` | 0 | #84/#86（closed） | 参照のみ |

open Issue 全 32 件の題名も目視し、C-1〜C-3 に当たるものは無かった。
