# S8 共有契約・担当分け（統括が決定、2026-12-22 JST）

指示書: `docs/instructions/2026-12-22_S8_offline_diagnostics.md`（#69）。基礎: main `27e8a42`。統合 branch `sprint/s8-offline-diagnostics`。型は `core/.../core/diagnostics/DiagnosticsContract.kt`。

## 状態の意味

| 状態 | 表示 | 意味 |
| --- | --- | --- |
| NOT_RUN | 未実施 | 今回まだ試していない。前回の成功・失敗を流用しない |
| NOT_APPLICABLE | 対象外 | この構成では不要（車両経路のない build、合成ECU時の USB、Server 未登録の同期など） |
| WAITING | 待機 | 進行中、または待てば進む可能性がある（許可待ち、接続中、再接続、圏外の再送待ち） |
| OK | 完了 | **今回**確認できた |
| FAILED | 失敗 | 対処しないと進まない |

- 「今回」= 現在記録中（開始中を含む）の run。停止後、ECU・記録の段階は NOT_RUN（次の開始待ち）へ戻し、結果は直近の記録サマリーが示す。ただし開始拒否は次の開始まで失敗として残す。
- USB 検出・許可・定義は現在の実状態、アダプターは現在接続中の機器に対する確認結果（取外しで消える）。
- `firstBlocked` は USB→記録の順で最初の OK／対象外でない段階。車両側が全て OK のときだけ同期の FAILED を挙げる。同期の待機・未登録は「詰まり」にしない（ローカル記録は可能）。
- 端末全体の未送信数（`SpoolStats.pendingRecords`）と当該 run の件数（`RunSyncCounts`）を別の行・別の名前で示す。
- 記録サマリーは DB から再構成する。スキーマ・記録形式は変えない。ACK 済みの自動削除（既定 7 日）で行が減った場合、取得元別件数は不明とする。

## 不変条件

- 観測だけ。診断画面の表示・更新は USB open、許可ダイアログ、ECU 要求、開始、再接続を起こさない。操作は既存の画面（設定・開始ボタン）へ文章で案内する。
- 共有文は型付きの許可リスト（列挙・数値・検証済みの版文字列）だけから組み立てる。String の自由入力・例外文・プロファイル名・アダプター文字列を引数に取らない。
- 集計は SQL の集約で行い、全件をメモリへ展開しない。`SqliteSpool` の monitor を長時間保持しない（読取専用の別クラス）。

## 担当（衝突回避。所有者以外は触らない）

| 担当 | branch | 所有 |
| --- | --- | --- |
| A 接続段階 | `task/s8-a-connection` | `core/diagnostics/ConnectionEvaluator.kt`（`ConnectionEvaluator.evaluate`、`ecuIssueOf`）、`DiagnosticsText.kt`（段階・問題・対処の日本語）とその試験、`app/src/product/**`、`VehicleFeature.kt`（追加メンバー `diagnosticFacts()` のみ） |
| B サマリー・共有 | `task/s8-b-summary` | `core/diagnostics/RunSummaryReader.kt`、`RunSummaryText.kt`、`DiagnosticsShareText.kt` とその試験 |
| C 回帰・試験 | `task/s8-c-regression` | #66 照合 `docs/progress/S8-regression.md`、`core/src/test/.../e2e/**`、再現した不具合の最小修正（acquisition／vehicle／remote） |
| 統括 | `sprint/s8-offline-diagnostics` | 契約、`app/src/main/**`（UI・配線）と app 試験、CI スモーク、台帳、受入手順、統合 |
