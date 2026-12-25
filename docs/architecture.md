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
  I --> K[登録済み定義XMLの取得・検査・保存]
  M[端末で選んだ定義XML] --> K
  K --> C
  J --> C
  J --> G
```
- 取得源は最小のinterfaceで、実ソースと明示的Mockを切替。Mockは実測ラベルを付けず、実車通信が未完成なら実モードは安全に未対応表示する。
- 計測管理（単一writer/sequence allocator）が、source、capture time、run/segment、profile revision、record ID、有限数・単位・品質を確定。プロファイル変更は新しい不変revision/必要なsegmentで区切る。計測プロファイルと表示プリセットは分離。最新UI更新は保存経路から独立し、負荷と鮮度を管理する。
- ローカルDBに観測・定義・割当・送信状態・操作履歴。未設定時のローカル識別子とServer発行IDの対応を明示し、登録後送信する場合も履歴の端末/車両誤割当を防ぐ。割当不明時は利用者確認まで保持。削除/保持期限はACK済みのみ。再起動でも記録IDを維持。
- USB・センサー取得とForeground ServiceはOSライフサイクル・権限を順守。実車プロトコルは読み取りallowlistに隔離し、無制限コマンドや任意ECUアドレス書込みを許さない。故障コードの消去は、バイト列を受け取らない専用の入口から、スバルの SSM の固定の1フレームか OBD-II のサービス 04 だけを送る（[仕様](progress/fault-codes.md)）。
- HTTP転送は端末発信のみ。Foreground Service中の低遅延転送とWorkManager等のネット復旧後再送を単一送信責任で調停。定義先行、バッチはrun/割当ごと。ACK本文・ID・件数・statusを検証して該当集合を確定。失敗は保持し、再送/隔離と診断。異なる本文に同batch IDを再利用しない。認証失効や恒久エラーで連打しない。接続の失敗で延びた待ち時間（最長5分）は、約10秒ごとの状態報告が再び届いた時点で打ち切り、すぐ送信を再開する。Serverが指定した待ち時間（Retry-After）は守る。Server配信設定は期限/承認/対象/版/対応項目を照合し、操作ID永続化、結果報告、再起動時に照合する。
- 定義XML（RomRaider Logger Definitions）は、Serverに登録されたものを端末が自動で取り込む。端末のファイル選択も予備として残す。どちらも同じ検査・同じ保存先を通り、合格したときだけ使用中の定義を置き換える。端末に写しを持つので、取り込み後は圏外・Server停止でも計測できる。詳細は「定義XMLの取り込み」。
- UIは最新値のスナップショットのみ消費。実測・合成・未取得・古い値を識別、通信断表示。車載実機での視認性と操作は後日停車時確認。

## Server境界
2026-12-20 作成時のServer main: `b9f97cd86119f7ddfea97e390b7f7342d09799a5`。
[固定基準 wire v1](https://github.com/RomLogger-Project/RomLogger-Server/blob/b9f97cd86119f7ddfea97e390b7f7342d09799a5/docs/interfaces/server_agent_wire_v1.md) / [OpenAPI](https://github.com/RomLogger-Project/RomLogger-Server/blob/b9f97cd86119f7ddfea97e390b7f7342d09799a5/docs/interfaces/agent_api_v1.openapi.json)。A0で着手時のmainと実装を読んで固定し、文書と実装の差を記録。
- v1設計: HTTPS、端末Bearer、profile-revisions/{id} PUT、telemetry/batches POST、status POST、capability-snapshots/{id} PUT、commands/claim、commands/{id}/report、reconcile（共通prefix /api/agent/v1/）。設計書の状態と実装有無は区別。
- ACKはHTTP 200かつstatus=committed、batch_id・record_count一致、inserted+duplicate=count。409/422等の異常時は原本保全、413は新batch IDで分割。最新と古い未ACK双方に送信機会。
- 上記固定基準では観測source_kindはecu/syntheticのみ。GPS/IMU拡張（Server #78/#79等）は着手時にマージ・契約確認する。未対応の実センサーはローカル保持し、ecu/syntheticへの偽装禁止。表示プロフィールの遠隔更新も契約がなければ模擬のみ。独自本番endpointを勝手に発明しない。

### 定義XMLの取り込み（2026-12-22 追加）
契約の正本はRomRaiderServerの `docs/interfaces/logger_definition_delivery_v1.md`（版 1.0、Server [PR #164](https://github.com/RomLogger-Project/RomLogger-Server/pull/164)、main `1211945`）。この節はAndroid側の設計だけを書く。値や形式が食い違ったら契約を優先する。

| 操作 | 端末からの通信（共通prefix /api/agent/v1/） |
| --- | --- |
| 今の版の確認 | `logger-definition/check` POST。登録なしは `none`、ありは `available` とSHA-256・サイズ・表示名 |
| 本文の取得 | `logger-definition/{sha256}/content` GET。今の版でなければ404 |

- 版はファイルのSHA-256で表し、登録は車両ごとに1つ。計測プロファイル（profile-revisions）とは別物で、上の「定義先行」は計測プロファイルを指す。
- 発信は端末からだけ。認証は他の端末APIと同じBearerトークン。登録・置き換え・削除は所有者がServerで行い、AI（MCP）からはできない。計測項目を変える操作ではないため、遠隔変更の許可とは独立に動く。
- 確認はペアリング後・起動後・利用者の操作で直ちに、以後は同期処理の中で行う。間隔は定義がない間は1分以上、ある間は15分以上。失敗は15秒から最長30分まで間隔を延ばして再試行する。
- 計測の開始・停止処理中と記録中は通信も置き換えもしない。取得中に計測が始まったら取得を中断し、開始を待たせない。1つの記録の途中で定義は変わらない。
- 本文は8 MiBを上限に、サイズ・SHA-256・XMLの形式の順に検査する。内部のDOCTYPE宣言は受け付け、ENTITY宣言と外部参照は拒否する。不合格なら手元の定義を使い続け、同じ版はアプリが更新されるまで取り直さない。
- Serverで削除された場合も手元の定義は消さない。端末で別のXMLを選んだら、Serverの版が変わるか利用者が「Serverから取り込む」を押すまで端末の選択を優先する。
- 適用の報告専用APIは持たない。能力情報（capability-snapshots）の `definition_fingerprint` が使用中の定義のSHA-256になる。
- Serverがこの契約に未対応でも、従来のファイル選択で動く。定義XMLの実物はAPK・公開リポジトリ・CIに入れない。

実装の場所と試験結果は [台帳](progress/definition-delivery.md)。

## 実装構成の目安
単一app＋必要最小限のパッケージ（model、acquisition、vehicle、definitions、sensors、spool、sync、config、ui、service）。A0が型・責任・依存方向、テストfixture、ビルドファイル・Manifest編集担当を固定してから並列実装。形式・名前は実装に合わせて調整可。共有型変更は統合担当に依頼。
