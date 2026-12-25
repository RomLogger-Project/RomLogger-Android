# S1 / T09 SSM2 実機（停車）試験の次の手順

- タスク: T09 車両読取アダプタ（[統括指示書](../instructions/2026-12-20_S1_overnight.md) §4）
- 前提資料: [T01 OSS調査](../research/s1-vehicle-oss.md) §5・§6
- 作成: 2026-12-20 夜間、クラウド環境。**実機・実車・USB機器への接続は一切していない。**
- 区別: 【実装済】＝本PRのコードと単体試験で確認、【未検証】＝実機が必要、【判断待ち】＝ユーザー判断が必要。

## 1. 今夜できたこと（S1時点）

| 部品 | 状態 | 試験 |
| --- | --- | --- |
| `vehicle/ssm/SsmFrame` | 【実装済】`0x80`/宛先/送信元/長さ/データ/8bit和チェックサムの組立・厳格解析。方向（`0x10←0xF0` / `0xF0←0x10`）以外は拒否。再同期デコーダ（ゴミ・破損フレーム・長さ破損を読み飛ばし） | `SsmFrameTest` |
| `vehicle/ssm/SsmRequests` | 【実装済】**`0xBF`（init）と `0xA8`（アドレス読出、モード `0x00`＝単発応答）だけ**を作れる。任意コマンド・任意ペイロードを受け取るAPIはない。内部エンコーダも allowlist 外を拒否 | `SsmRequestsTest`（公開ビルダーをリフレクションで列挙し、コマンド集合が `{0xBF, 0xA8}` であることを確認） |
| `vehicle/ssm/SsmResponses` | 【実装済】`0xFF` init 応答（SSM ID 3B / ROM ID 5B / 対応ビット列を生のまま保持）、`0xE8` 読出応答（要求アドレス数と一致を検査）、KKLエコー除去、タイムアウト、失敗後の残留バイト排出 | `SsmExchangerTest` |
| `vehicle/SsmReader` | 【実装済】init＋固定項目のポーリング、項目数ガード（既定20、設定可）、要求分割（1項目を跨いで分割しない）、欠測は `MissingValue`（0埋め・前回値保持なし） | `SsmReaderTest` |
| `vehicle/SsmEcuSource` | 【実装済】`AcquisitionSource`（channel=ECU, provenance=MEASURED）。`VehicleTransportFactory` から接続、init再試行、連続無応答で ERROR→再接続 | `SsmEcuSourceTest` |
| `vehicle/UnsupportedEcuSource` | 【実装済】状態 `UNSUPPORTED` と理由文。**S1 アプリはこれを使う**（Android 用 OpenPort/KKL トランスポートが未採用のため） | `SsmEcuSourceTest` |
| Android USB トランスポート | 【判断待ち】未実装（§3） | — |

試験用の `FakeVehicleTransport`（test ソースのみ）は**合成ECU**で、ROM ID・メモリ内容は架空値。実車ログ・実車識別子は含まない。本番コードからは参照されない。

## 2. 安全条件（実機試験でも変えない）

1. **送信できるのは `0xBF` と `0xA8` だけ。** 書込み（`0xB0`/`0xB8`）、リセット、DTC消去、学習値リセット、ROM読書き、ファームウェア更新は実装しておらず、APIからも組み立てられない。新しいコマンドを足す変更は allowlist 試験が失敗するように作ってある。（2026-12-25 追記: 故障コードの消去だけは別の入口を追加した。[仕様](../progress/fault-codes.md)）
2. **走行中に試験しない。** イグニッションON・エンジン停止（または停車中アイドル）で、安全な場所・同乗者なしの状態で行う。画面操作が必要な試験を運転中に行わない。
3. 項目数は既定20以下（K-Line帯域。PC版で項目過多により全欠測の実害あり）。段階的に増やして周期を測る。
4. **ROM ID・VIN・位置情報をログ、スクリーンショット、Issue、CIに出さない。** `SsmInitResponse.toString()` は ROM ID を伏せる。記録が必要なら手元のメモに留める。
5. 実車で得た値は MEASURED、試験用 fake の値は試験内のみ。混在させない。

## 3. 実機試験を止めている判断（T01 §6）

| # | 判断事項 | 何が止まるか |
| --- | --- | --- |
| 1 | 製品ライセンス（GPL系にするか） | OpenPort トランスポートの実装方式（B1 の Apache-2.0 同梱可否）とRomRaider由来物の扱い |
| 2 | OpenPort 2.0 トランスポートを **B1（Apache-2.0 C を JNI 同梱）／B2（公開資料を基に Kotlin 自作）** のどちらにするか、逆解析由来の公開資料を使ってよいか | OpenPort 経由の試験すべて |
| 3 | **usb-serial-for-android（MIT）** の依存追加可否 | KKL ケーブル経由の試験（最短経路） |
| 4 | RomRaider logger 定義XMLを同梱せず利用者指定ファイルとして読むか | 実アドレス・変換式（今は `SsmParameterAddress` を手で与える形） |
| 5 | KKL 対応を初版に含めるか | 下記 §4 経路A |

統括への補足: 判断が出るまでアプリは `UnsupportedEcuSource` を使う。判断後に追加するのは `VehicleTransport` の実装1つ（＋`VehicleTransportFactory`）だけで、プロトコル層・`SsmReader`・`SsmEcuSource` は変更不要の設計にしてある。

## 4. 実機試験の具体的手順（判断後）

### 経路A: KKL ケーブル（FTDI/CH34x 系、判断 #3・#5 が「可」の場合）
1. **車両未接続**で Android（X10）に KKL ケーブルを接続し、`UsbDevice` の VID/PID・interface・endpoint をログに出す（T06 の attach 処理）。
2. 4800bps 8N1 で開き、`VehicleTransport` を実装（`write`/`read(timeoutMs)`、タイムアウト時 0、切断時 -1 か例外）。
3. ループバック確認: KKL は半二重のため、送った `80 10 F0 01 BF 40` がそのまま受信側に返ることを確認（車両未接続でもエコーは返る機種が多い【未検証】）。`SsmExchanger` はこのエコーを自動で読み飛ばす。
4. 停車・イグニッションON・エンジン停止で OBD に接続し、**init（`0xBF`）だけ**を送る。期待: `80 F0 10 LL FF <SSM ID 3B> <ROM ID 5B> <対応ビット列…> CS`。
   - 確認点: チェックサム一致、`LL` と実バイト数の一致、ROM ID が 5 バイト、対応ビット列の長さ（記録のみ、値は外部に出さない）。
   - 応答なし → `TIMEOUT`。ボーレート、K-Line ピン（7番）、イグニッション状態を確認。`SsmTimeouts.responseMs` を一時的に延ばしてよい。
   - `CHECKSUM_MISMATCH`/`GARBAGE` が続く → 受信のバイト分割・エコー二重化・ボーレート誤りを疑い、生バイト列を手元で確認（共有しない）。
5. `0xA8` で冷却水温など **1〜2項目**を読む（アドレス・変換式は利用者指定の定義ファイルから。判断 #4）。期待: `80 F0 10 LL E8 <要求アドレス数ぶんのバイト> CS`。
6. 周期測定: 1→5→10→20 項目と増やし、`SsmEcuSource` の達成周期と欠測率を記録（測定条件・項目数とともに `docs/` へ。実値・識別子は記録しない）。2Hz を下回る点を確認し、`maxParameters` の既定値を見直す。

### 経路B: OpenPort 2.0 互換機（判断 #1・#2 の後）
1. 車両未接続で `UsbDevice` 記述子をダンプ。純正想定 `0403:CC4D`（文献により `CC4B`/`CC4C`）、CDC data interface の 64B bulk IN/OUT か確認。互換機の差異を記録。
2. 選んだ方式（B1/B2）で ISO9141 チャネルを 4800bps で開く `VehicleTransport` を作る。OpenPort の受信フレーム（チャネル番号・長さ・状態・タイムスタンプ付き）からペイロードだけを取り出して `read()` で返す。**送信側は `SsmRequest.toBytes()` のバイト列をそのまま渡すだけ**にし、任意の J2534/ASCII コマンドを外部から指定できる経路を作らない。
3. ファームウェア情報取得など**車両に何も送らない**コマンドだけで疎通確認。
4. 以降は経路Aの 4〜6 と同じ。OpenPort がエコーを返さない場合も `SsmExchanger` はそのまま動く。

### 判定基準（停車試験の合格ライン案）
- init 応答を 10 回連続で正しく解釈できる（チェックサム不一致 0）。
- 5 項目・5分の停車ポーリングで、欠測が `MissingValue` として記録され、0 埋めされた値がない。
- ケーブル抜去でソース状態が `ERROR`/`UNAVAILABLE` になり、再接続で `RUNNING` に戻る。
- 送信ログ（手元のみ）に `0xBF`・`0xA8` 以外のコマンドがない。

## 5. 未検証・既知の制約
- 実ECUの応答タイミング（init 後の待ち時間、連続要求間隔）。現状は `SsmTimeouts` 既定値（応答 500ms＋1バイト 3ms）で、実機で調整が必要。
- 実ECUが `0xA8` で未定義アドレスにどう応答するか（エラー応答の形）。現状は想定外の応答コードを `UNEXPECTED_RESPONSE` として欠測扱い。
- 対応ビット列（capabilities）と定義の `ecubyte/ecubit` の照合は、定義読込（T07）との接続待ち。`SsmInitResponse.capabilityBit()` だけ用意した。
- `SsmEcuSource` は値変換を `SsmParameterAddress.decode` に任せる。定義ファイルの変換式評価器（T07/後続）との接続は未実装。
