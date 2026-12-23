# S6-B 定義カタログ／複数項目／プリセット（進捗・測定）

担当: S6-B（`task/s6-b-catalog`、基点 `sprint/s6-product-logger` a8afb5c）。指示書 §1「S6-B」、契約 `docs/progress/S6-contract.md`。
**すべて仮想 ECU・合成定義での結果。実車・実 ECU・実 OpenPort は未確認（NOT RUN）。**

## 実装（`core/.../core/vehicle/product/`）

| ファイル | 内容 |
| --- | --- |
| `DefinitionCatalogStore.kt` | `ProductCatalogStore` 実装。取込 = サイズ上限 8 MiB → 既存 `LoggerDefinitionParser`（UTF-8 のみ、NUL 拒否、ENTITY 宣言と RomRaider 形式（外部 DTD 参照、または ELEMENT/ATTLIST 宣言だけの内部サブセット）以外の DOCTYPE 拒否、外部実体・外部 DTD・XInclude 無効、式は安全な `ConversionExpression` のみ＝XML からのコード実行なし）→ SSM 項目の有無・標準項目の対応 1 件以上 → `catalog-<sha256>.xml` 書込 → メタ `active_catalog.meta`（コミット点、原子的置換）→ 成功後にのみ active 切替・旧 XML 削除。どの段階の失敗でも旧カタログとファイルは不変。起動時はメタ→XML→sha256 照合→再検証で復元し、破損・不一致は `active()==null`（削除しない、`restoreProblem` に理由）。同梱合成定義と同一バイトは `synthetic=true` を強制。 |
| `DefinitionFilesImpl.kt` | `DirectoryDefinitionFiles`（temp→fsync→ATOMIC_MOVE、ファイル名のみ許可）と `InMemoryDefinitionFiles`。 |
| `ProductSsmVocabulary.kt` | 製品語彙（12 標準 ID）。#63 の `FieldSsmVocabulary` は変更なし。 |
| `DefinitionProductCatalog.kt` | `ProductCatalog` 実装。`items()`（接続前）、追加の `items(init)`（ROM ID・対応ビット反映）、`vocabulary()`、`bind(ids, init)`（標準 ID へ re-key、定義 ID・アドレス・ROM ID は外へ出さない）。 |
| `KLineCapacity.kt` | `KLineSetting`（時間モデル）、`KLineCapacity.estimate` / `refusal`。 |
| `SyntheticSsmEcu.kt` | 合成 SSM ECU（0xBF/0xA8 のみ応答、エコー付き、K-Line 時間モデル・無応答注入）、`SyntheticProductDefinition`（同梱合成定義の読込）、`SyntheticSsmEcu.transportFactory(...)`。 |
| `src/main/resources/.../product/synthetic_product_definition.xml` | 自作の合成定義（ID S*/X*、アドレス 0x0E1xxx、ECU ID `5E5E5E5E5E` はいずれも創作。RomRaider 定義由来ではない）。標準 11 項目＋ECU 固有 1 項目（FBKC）＋充填 12 項目＋計算項目 1。 |
| `config/profile/BuiltInProfiles.kt` | 製品プリセット `PRODUCT`（下表）。既存 `ALL`/`IDS`（standard/engine/driving/logger）は不変。`byId` は ALL の次に PRODUCT を検索（ID 重複なし、既存 ID の結果は不変）。 |

**S6-C への注意:** `SyntheticSsmEcu` 経由のデータは必ず `Provenance.SYNTHETIC`（`SsmEcuSource(provenance = SYNTHETIC)`）。合成定義を取り込んだカタログは `summary.synthetic == true`。

## 標準 ID → 定義項目の対応（1 つの意味に固定）

照合: 定義の項目名から末尾 `*`/`**` と幅表記 ` (1-byte)/(2-byte)/(4-byte)` を除いた名前が正規表現に**全体一致**し、かつ標準単位の変換を持つこと（`SsmDefinitionBinder.unitsMatch`、別単位へ読み替えない）。計算項目（depends）は直接読まない。STANDARD `<parameter>` が一意ならそれを使い、無い場合と、接続した ECU の対応ビットで標準項目が非対応と分かった場合のみ ECU 固有 `<ecuparam>` を候補とし、接続後の ROM ID でアドレスがちょうど 1 件の候補だけ束縛する。候補複数は AMBIGUOUS（推測しない）。名前・単位は所有者の定義（logger_METRIC_EN v370）の命名をローカルで照合して決めた（内容は転載していない）。

| 標準 ID | 単位 | 名前パターン（全体一致・大小無視） | 主な種別 | 意味・根拠 |
| --- | --- | --- | --- | --- |
| ecu.engine_speed | rpm | `engine speed` | STANDARD | 回転数。"Engine Speed Delta" 等は不一致 |
| ecu.vehicle_speed | km/h | `vehicle speed` | STANDARD | 車速（mph のみの定義は CONVERSION_UNSUPPORTED） |
| ecu.throttle | % | `throttle (opening )?angle` | STANDARD | #63 と同じ。"Throttle Plate Opening Angle"（電制スロットル板）は別物として対象外 |
| ecu.boost | kPa | `manifold relative pressure` | STANDARD | 大気圧基準の吸気管圧。"(Direct)"/"(Corrected)" 等の派生や "kPa relative" 等の別単位表記は不一致 |
| ecu.coolant_temp | C | `coolant temp(erature)?` | STANDARD | 冷却水温（F が主変換でも C 変換を選ぶ） |
| ecu.intake_air_temp | C | `intake air temp(erature)?` | STANDARD | 吸気温。"(combined)" は対象外 |
| ecu.battery_voltage | V | `battery voltage` | STANDARD | |
| ecu.maf | g/s | `mass air ?flow` | STANDARD | "Mass Airflow Sensor Voltage" は不一致 |
| ecu.ignition_timing | deg | `ignition (total )?timing` | STANDARD | 最終点火時期（degrees↔deg は同一視） |
| ecu.iam | multiplier | `iam` | STANDARD 優先 / ECU 固有 | 標準 "IAM" があれば固定アドレス。無い場合、または ECU が標準項目を非対応と答えた場合は "IAM*"・"IAM (n-byte)*" を ROM ID で選択（候補が複数なら選ばない） |
| ecu.knock_correction | deg | `feedback knock correction` | ECU 固有 | **FBKC（即時のノック由来遅角）に固定**。"Knock Correction Advance"（IAM×マップの進角量）や "Fine Learning Knock Correction"（学習値）は意味が異なるので割り当てない。Server の合成 DB も同名を使う |
| ecu.afr | AFR | `a/f sensor #1` | STANDARD | A/F センサー#1 の AFR 変換のみ。"estimated AFR"・lambda のみは不一致 |

### 未対応の分類（`UnsupportedReason`）

| 理由 | いつ | 利用者への表示（detail） |
| --- | --- | --- |
| NOT_IN_DEFINITION | 該当名の項目なし／標準語彙外 | 定義に該当する項目名がありません |
| CONVERSION_UNSUPPORTED | 計算項目のみ・標準単位の変換なし・式/格納型/幅を安全に評価できない | 理由別の文言 |
| ECU_ID_MISMATCH | ECU 固有項目で ECU 未接続、または接続 ECU の ROM ID にアドレスなし | 「ECU 未接続（接続後に ROM ID で判定）」／「接続中の ECU 用のアドレスが定義にありません」 |
| NOT_SUPPORTED_BY_ECU | init の対応ビットが 0 | ECU の対応ビットが未設定です |
| AMBIGUOUS | 同名・同単位の候補が複数（標準、または同一 ROM ID の ECU 固有） | 推測しません |

通信失敗（タイムアウト等）は束縛後の `SsmReadClassifier`（COMMUNICATION_ERROR）で区別。「定義上は読取可能」は常に「実 ECU 未確認」と表示し、MEASURED の読取成功でのみ VERIFIED_READABLE になる（既存挙動）。

`vocabulary()` は「束縛できる可能性がある項目」= STANDARD 対応済み＋候補のある ECU 固有項目。ECU 固有項目が接続 ECU で束縛できない場合は `bind` が理由付き status を返し、取得側は欠測として記録する（ゼロ埋めしない）。

## K-Line 容量見積（`KLineCapacity`）

モデル（2026-12-23 に実車の測定へ合わせた。RomRaider、X270、番地数 2 / 4 / 10 で周期 51.8 / 68.2 / 118.5 ms）: 周期 ms = 35.1 + 8.33 × 番地数。4800 bps 8N1（10 bit/byte）。1 要求 = 要求フレーム（5+2+3n バイト）＋ECU 応答遅延 5 ms＋応答フレーム（5+1+n バイト）＋要求間ギャップ 3 ms（合計 8 ms が測定値、内訳は仮定）。半二重エコーは送信中に受信されるため追加時間なし。チャンク分割は `SsmReader.plan` そのもの（1 要求 84 アドレス上限）。推奨上限 = 推定上限 Hz × 0.9。**このアプリと X10 での周期は未測定。**

`refusal(binding, ids, targetHz)` は次で**拒否**（間引き・クランプなし、日本語理由と収まる周期を提示）: 0 件・重複・64 件超（`ProfileLimits.maxEcuParameters`。rc.3 までは 20）・周期が `ProfileLimits.ecuHz` 外・束縛できる項目が 0・推奨上限超過。一部未束縛は拒否せず欠測として扱う。周期を固定しない指定（`ecu_target_hz` = 0、下記）は周期では拒否しない。

### 定義XMLの全項目（rc.4）

オーナーの指示（2026-12-23 13:50 JST、14:15 JST）により、項目を 12 個に限ることをやめた。12 個はモック時代の名前の残りで、要件ではなかった。

- 対象: SSM 定義の標準項目、ECU 固有項目、計算項目、スイッチ（値は 0 / 1、単位 `On/Off`）。エンジン ECU と変速機（TCU）の両方。公開の v370 定義では、エンジン側の 501 件すべて（ID は 498 個。フィードバックノック補正の版違い 4 件は 1 つの ID にまとめ、つないだ ECU に合うものを使う）と、変速機側の 120 件を換算できる（開発環境、2026-12-23）。
- ID: 既存の 12 個は変えない。ほかは `ecu.` + 定義 ID。同じ項目を 2 つの ID では出さない。名前は定義の名前、単位は定義の先頭の変換（1 ID に 1 単位）。
- 車が読めるかどうか: 標準項目は対応ビット、ECU 固有項目は ROM ID、計算項目は元の項目すべてで決まる。初めて ECU につなぐまでは分からないので、設定画面では「この車で読める項目だけ」を使えない。つないだ結果は端末に残す。
- Server への報告: 12 個と、つないだ ECU が読める項目だけ。遠隔計画・表示でも同じ ID を使う。
- 選び方: 設定 > 計測プリセット > 「項目を選ぶ」。計測と表示を項目ごとに選ぶ。保存すると計測・表示とも「選んだ項目」になる。組み込みのプリセットは残す。
- 上限: 計測 64 項目（1 回の読み取りの作業量の上限）、表示 12 個（Server との契約）。どちらも黙って減らさず、画面で選べなくする。
- 変速機（`target="2"`。標準 52、スイッチ 68）: K-Line の相手番地 `0x18` へ、読み取り専用の初期化と読み取り（`0xBF`、`0xA8`）を送る。項目名の先頭に「TCU 」を付ける。変速機の項目を選んだ記録でだけ問い合わせ、応答がなければその項目だけ欠測（`tcu_no_response`）にして、エンジン側は連続応答で読み続ける。変速機の項目を読んでいる間は連続応答を使わない。**実車では未確認**（オーナーの車は MT のため確かめられない）。合成データだけで試験した。両方にある項目（`target="3"`）はエンジン側を読む。
- 応答しても使えない値: 型の指定がない変換は、同じ項目のほかの変換の型を使う（目標ブーストの kPa。v370 で該当は 1 件）。2 バイト以上がすべて `FF` の値は未使用の番地とみなし、値にしない。「(16-bit ECU)」「(32-bit ECU)」の組は、つないだ ECU の固有項目の番地から世代を見分け、合わないほうを読まない。この車での測定結果は埋め込まず、どれも定義と応答から決める。
- この車で読めない項目も一覧に残し、理由を付けて後ろに並べる。番地数も出す（多いほど遅い）。
- 含めないもの: 故障コード（計測値ではない）。
- **X10・実車では NOT RUN。**この車で各項目の値が妥当かどうかは X270 で別に測っている。

### 周期を固定しない読み方（rc.4）

- `ecu_target_hz` = 0（`AcquisitionRequest.FASTEST`）は「応答を受けたらすぐ次を要求する」。遠隔計画に周期の指定がないときも同じ。指定があればその値を守る。
- 使えるときは連続応答で読み、全項目を毎回含める（[transport §3.2](../vehicle/s3-openport-transport.md)、周期 ms = 14.8 + 2.08 × 番地数）。使えないときは、次のように 1 回ずつ読む。
- 水温・吸気温・電圧・IAM は毎周期ではなく順番に読む（1 周期に 1 つ、同じ項目は 4 周期以上あけて。最初の周期だけ全項目）。順番でない周期は欠測に数えない（`SsmReadSchedule`）。
- 応答が欠けたら次の要求まで 50 ms あけ、続けば倍にする（上限 800 ms）。20 周期続けて読めたら半分に戻す（`AdaptivePause`）。
- 予想の周期（`KLineCapacity.fastestHz`）は番地数から計算し、設定画面の計測プリセットに「見込み 毎秒 約N回」と出す。記録中の実測はメーター上部の Hz。

## 測定（仮想 ECU、`ProductThroughputTest`）

条件: `SyntheticSsmEcu`（エコーあり）＋`KLineSetting()` 既定値、仮想クロック、既存 `SsmReader`（既定タイムアウト）で 50 周期。4/8/12 は標準項目（エンジン回転 2 byte、MAF 2 byte）、20 は標準 12＋充填 8。

| 項目数 | アドレス数 | 要求/周期 | バイト/周期 | 実測周期 ms（仮想） | 実効 Hz | 推定周期 ms | 推奨上限 Hz (×0.9) | 欠測 | タイムアウト | 周期数 | 備考 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 4 | 5 | 1 | 33 | 76.8 | 13.0 | 76.8 | 11.7 | 0 | 0 | 50 | 正常 |
| 8 | 10 | 1 | 53 | 118.4 | 8.4 | 118.4 | 7.6 | 0 | 0 | 50 | 正常 |
| 12 | 14 | 1 | 69 | 151.8 | 6.6 | 151.8 | 5.9 | 0 | 0 | 50 | 正常 |
| 20 | 22 | 1 | 101 | 218.4 | 4.6 | 218.4 | 4.1 | 0 | 0 | 50 | 正常 |
| 12 | 14 | 1 | 62 | 233.8 | 4.3 | 151.8 | 5.9 | 60 | 5 | 50 | 10 要求ごとに 1 回無応答 |

読み方: 20 項目でも 1 要求に収まる（84 アドレス未満）。周期はバイト数でほぼ線形に伸びる。無応答 1 回は約 0.5 s（既定 `responseMs`）を消費し、その周期の全項目が欠測（値なし）になる。

**限界:** 仮想 ECU。実測周期は時間モデルをそのまま反映するため推定と一致するのは当然で、検証できているのは「分割・エコー除去・復号・欠測計上が既存リーダーで 20 項目まで動くこと」と「タイムアウト時の周期悪化」。実 ECU の応答遅延、OpenPort/USB の往復時間、ECU 側の要求間隔要件は未測定。実車ではまず #63 の 2 Hz・1〜2 項目から段階的に増やす。

### 発見（変更せず報告）

既存 `engine` プリセット（10 項目・8 Hz）は本見積の推奨上限（合成定義の幅で 8 Hz 未満）を超える。`KLineCapacity.refusal` は拒否する。既存 4 プリセットは Server/遠隔/テストが依存するため S6-B では変更していない（統括判断事項）。`standard`（7 項目 5 Hz）、`driving`（4 項目 5 Hz）、`logger`（12 項目 2 Hz）は範囲内。

## 製品プリセット（`BuiltInProfiles.PRODUCT`）

| ID | 項目 | ECU Hz | GNSS | IMU |
| --- | --- | --- | --- | --- |
| vehicle_monitor（既定） | ブースト・A/F・ノック補正・IAM・点火時期・吸気温・回転・スロットル・車速・水温 | 固定なし | 記録 ON 1 Hz | ON 20 Hz |
| vehicle_first | 回転・水温（最初の確認用） | 2 | 同上 | 同上 |
| vehicle_basic | 回転・車速・スロットル・水温 | 固定なし | 記録 ON 1 Hz | ON 20 Hz |
| vehicle_boost | 回転・車速・スロットル・ブースト・MAF・点火時期 | 固定なし | 同上 | 同上 |
| vehicle_engine_state | 回転・IAM・ノック補正(FBKC)・点火時期・水温・吸気温・電圧 | 固定なし | 同上 | 同上 |
| vehicle_fuel | 回転・スロットル・ブースト・MAF・AFR・水温 | 固定なし | 同上 | 同上 |

いずれも `MeasurementProfileValidator`（標準語彙・製品語彙）で有効、合成定義で全項目束縛、容量見積内（全項目 2 byte 幅と仮定しても範囲内）をテストで確認。GNSS は既存プリセットと同じく「記録」ON。**送信**は daily の別ゲート（既定 OFF・明示許可）でありプロファイルの値ではない。プリセットは `ALL`/`IDS` に入れていないため、standard/fieldTest の UI・Server・遠隔計画に見える一覧は不変。daily 側（S6-A/C）が `BuiltInProfiles.PRODUCT` を明示的に列挙・`ProfileRepository` の builtIns に加える。表示プリセット（画面）と計測プリセットは別概念のまま。

## テスト

`core/src/test/.../vehicle/product/`: `ProductCatalogTest`（合成定義で 12 項目、re-key・復号、一意一致・単位・計算項目・危険式・派生名、ECU 固有の ROM ID 一致/不一致/曖昧、標準優先、対応ビット 0）、`DefinitionCatalogStoreTest`（保存・復元・置換・clear、サイズ/空/ENTITY/DOCTYPE/NUL/構文/非 logger/SSM なし/対応なしの拒否で旧カタログ・ファイル不変、メタ書込失敗、破損・指紋不一致・XML 欠落で null かつ非削除、合成ラベル強制、ディレクトリ実装の原子性・名前検査）、`KLineCapacityTest`、`ProductThroughputTest`。実 ROM ID・実定義内容は含まない。
