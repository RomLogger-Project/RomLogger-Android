# 定義XMLを Server から自動で取り込む

- 依頼：2026-12-22。車載機で XML を選ぶ手間をなくす。登録は PC のブラウザで1回、車載機はペアリング後に自動で取り込む。
- 契約の正本：RomRaiderServer `docs/interfaces/logger_definition_delivery_v1.md`、版 1.0（[PR #164](https://github.com/zawa356/RomRaiderServer/pull/164) の `83e7d92`、未マージ）。
- 前提：PR #83（DOCTYPE 付き XML の読み込み）→ #84（APK 一本化）の後に入れる。

## 動き

| 場面 | 動作 |
| --- | --- |
| ペアリング直後・アプリ起動後・「Serverから取り込む」 | すぐ確認する |
| 定期 | 同期処理のたびに期限を見る。定義がない間は1分以上、ある間は15分以上あける。記録していないときの同期処理は約15分ごと |
| 記録中（開始・停止の処理中を含む） | 確認も取得もしない。取得中に記録が始まったら中断し、記録後にやり直す |
| Server の版が変わった | 長さ・SHA-256・形式を検査し、合格したら置き換える |
| 端末で別の XML を選んだ | Server の版が変わるまで端末の選択を優先する。ボタンで Server のものに戻せる |
| Server で削除された・圏外・破損・未対応 | 手元の定義を使い続ける |
| 形式の検査で不採用 | 理由を表示し、Server の版かアプリの版が変わるまで取り直さない |

- 遠隔変更の許可とは無関係。定義の登録・置き換えは所有者だけが行い、AI（MCP）からはできない（契約 §1）。
- 適用の報告は送らない。能力情報の `definition_fingerprint` が使用中の定義の SHA-256 になる。
- 実物の定義 XML はリポジトリ・試験・CI に入れない。試験は自作の定義だけを使う。

## 実装

- `core/vehicle/product/ServerDefinitionSync.kt`：判断と再試行。`core/sync/DefinitionWire.kt`・`OkHttpAgentApi`：通信。
- `DailyVehicleFeature`：保存（既存の `DefinitionCatalogStore`）と画面の状態。`BackgroundCycle`：能力情報の送信の直前に1回呼ぶ。

## 試験

| 項目 | 結果 |
| --- | --- |
| 取り込み・置き換え・手動優先・記録中・切断・破損・拒否・認証・再試行（`ServerDefinitionSyncTest`、模擬 Server） | PASS（2026-12-22） |
| 本物の Server（`435202f`、使い捨て環境）との結合：登録・取り込み・全バイト一致・置き換え・再ペアリング・別車両・削除・失効（`LiveDefinitionDeliveryE2ETest`） | PASS（2026-12-22） |
| 同じ Server での既存の結合試験（同期・計測変更 M3・能力情報・表示 S12・センサー） | PASS（2026-12-22） |
| 未対応の Server（`035fa7a`）：404 を「未対応」と判定し、取り込みを行わない | 確認済み（2026-12-22）。「定義XMLを選択」は Server と無関係に動く |
| エミュレーターのアプリと本物の Server（`adb-capability-e2e.sh` 手順5） | CI（`android.yml` の Server を `435202f` に固定） |
| 実機（ubuntu-adb）・X10・本番 Server | NOT RUN |
