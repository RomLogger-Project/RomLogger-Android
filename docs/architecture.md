# Android 基本設計（初版）
要件: [requirements.md](requirements.md)。実装時の最小境界はA0で具体化・凍結する。多モジュール化を目的としない。

## データ経路
```mermaid
flowchart TD
  A[ECU 読取ソース / Mock] --> C[取得・セッション管理]
  B[GNSS / IMU] --> C
  C --> D[単一の順序割当・永続化]
  D --> E[Room / SQLite ローカル原本とACK]
  D --> F[最新値スナップショット]
  F --> G[Compose メーター]
  E --> H[HTTPS転送・再送]
  H --> I[RomRaiderServer]
  I --> J[承認済設定の取得・検証]
  J --> C
  J --> G
```
- 取得源は最小のinterfaceで、実ソースと明示的Mockを切替。Mockは実測ラベルを付けず、実車通信が未完成なら実モードは安全に未対応表示する。
- 計測管理（単一writer/sequence allocator）が、source、capture time、run/segment、profile revision、record ID、有限数・単位・品質を確定。プロファイル変更は新しい不変revision/必要なsegmentで区切る。計測プロファイルと表示プリセットは分離。最新UI更新は保存経路から独立し、負荷と鮮度を管理する。
- ローカルDBに観測・定義・割当・送信状態・操作履歴。未設定時のローカル識別子とServer発行IDの対応を明示し、登録後送信する場合も履歴の端末/車両誤割当を防ぐ。割当不明時は利用者確認まで保持。削除/保持期限はACK済みのみ。再起動でも記録IDを維持。
- USB・センサー取得とForeground ServiceはOSライフサイクル・権限を順守。実車プロトコルは読み取りallowlistに隔離し、無制限コマンドや任意ECUアドレス書込みを許さない。
- HTTP転送は端末発信のみ。Foreground Service中の低遅延転送とWorkManager等のネット復旧後再送を単一送信責任で調停。定義先行、バッチはrun/割当ごと。ACK本文・ID・件数・statusを検証して該当集合を確定。失敗は保持し、再送/隔離と診断。異なる本文に同batch IDを再利用しない。認証失効や恒久エラーで連打しない。Server配信設定は期限/承認/対象/版/対応項目を照合し、操作ID永続化、結果報告、再起動時に照合する。
- UIは最新値のスナップショットのみ消費。実測・合成・未取得・古い値を識別、通信断表示。車載実機での視認性と操作は後日停車時確認。

## Server境界
2026-12-20 作成時のServer main: `b9f97cd86119f7ddfea97e390b7f7342d09799a5`。
[固定基準 wire v1](https://github.com/zawa356/RomRaiderServer/blob/b9f97cd86119f7ddfea97e390b7f7342d09799a5/docs/interfaces/server_agent_wire_v1.md) / [OpenAPI](https://github.com/zawa356/RomRaiderServer/blob/b9f97cd86119f7ddfea97e390b7f7342d09799a5/docs/interfaces/agent_api_v1.openapi.json)。A0で着手時のmainと実装を読んで固定し、文書と実装の差を記録。
- v1設計: HTTPS、端末Bearer、profile-revisions/{id} PUT、telemetry/batches POST、status POST、capability-snapshots/{id} PUT、commands/claim、commands/{id}/report、reconcile（共通prefix /api/agent/v1/）。設計書の状態と実装有無は区別。
- ACKはHTTP 200かつstatus=committed、batch_id・record_count一致、inserted+duplicate=count。409/422等の異常時は原本保全、413は新batch IDで分割。最新と古い未ACK双方に送信機会。
- 上記固定基準では観測source_kindはecu/syntheticのみ。GPS/IMU拡張（Server #78/#79等）は着手時にマージ・契約確認する。未対応の実センサーはローカル保持し、ecu/syntheticへの偽装禁止。表示プロフィールの遠隔更新も契約がなければ模擬のみ。独自本番endpointを勝手に発明しない。

## 実装構成の目安
単一app＋必要最小限のパッケージ（model、acquisition、vehicle、definitions、sensors、spool、sync、config、ui、service）。A0が型・責任・依存方向、テストfixture、ビルドファイル・Manifest編集担当を固定してから並列実装。形式・名前は実装に合わせて調整可。共有型変更は統合担当に依頼。
