# J2534互換レイヤー：汎用OBD-IIと他メーカー・他車種への拡張（J2-E）

- 親 Issue: #50。指示書: `docs/instructions/2026-12-21_J2534_S2_multivehicle_readonly.md` §7。作成日: 2026-12-21。
- 対象コード: `experiments/j2534-compat` の `j2534/obd/**`、`j2534/vehicle/**`。rc.7 から `:j2534` として製品の `:app` が使う（[design.md](design.md) §10）。
- **本書の合格はすべて「合成PASS」**（仮想CANバス＋架空の仮想ECU）。実アダプター・実車は **NOT RUN**。特定メーカー・車種で動くことは何も保証しない。
- 書込み・制御・DTC消去・リセット・拡張診断セッション・PID/DID の総当たりは実装していない。追加した要求は SAE J1979 モード01（現在値）だけで、既存の `Obd2ReadOnlyPolicy` は緩めていない。
- 状態の語: 未実装 / 試作 / 合成PASS / アダプターPASS / 実車PASS / NOT RUN / BLOCKED / 未確認。

## 1. 今回作ったもの

| 部品 | ファイル | 役割 | 状態 |
| --- | --- | --- | --- |
| 標準PID表 | `obd/Obd2Pids.kt` | モード01 の 7 PID → 28 PID。PID・名称・単位・データ長・換算式・表現範囲（min/max）・用途メモ。`obd.01.XX` の ID 変換 | 合成PASS |
| 対応判定の根拠 | `obd/Obd2Client.kt`（`supportEvidence`、`supportedPidsOrNull` を追加。既存 API は変更なし） | ビットマップを読む前は `NO_EVIDENCE`、読んだ後はビットに応じ `ECU_DECLARED_SUPPORTED` / `ECU_DECLARED_UNSUPPORTED` | 合成PASS |
| 計測ソース | `obd/Obd2MeasurementSource.kt` | 共通契約 `MeasurementSource` の OBD 実装。1キーにつき `MeasurementSample` を1件返す | 合成PASS |
| 仮想ECUの拡張 | `obd/VirtualObd2Ecu.kt`（`extended`＝29bit、`silentPids` を追加） | 29bit ID の ECU、ビットマップで宣言したのに答えない PID | 合成PASS |
| 架空車両 | `vehicle/synthetic/SyntheticVehicles.kt` | 対応差を表す架空の4車両（§4） | 合成PASS |
| 定義の最小契約 | `vehicle/VehicleDefinition.kt` | メーカー・車種別定義のデータモデルと検証関数、送信可否（既定拒否） | 合成PASS（契約試験） |
| SSM の橋渡し | `vehicle/SsmMeasurementSource.kt` | 公開 API `SsmOverJ2534` の薄いアダプター。SSM と OBD が同じ `MeasurementSample` 形になる | 試作（合成PASS、§6） |

試験（`./gradlew :j2534-compat:test`、JDK 17、クラウド環境）: 211 件・失敗 0（着手時 191 件）。追加 20 件の内訳: `Obd2PidCatalogTest` 3、`SyntheticVehiclesTest` 11、`VehicleDefinitionContractTest` 5、`CombinedLoggerTest` 1。既存の `Obd2ClientTest` は「デコーダーのない PID」の例を 0x0B → 0x1C に差し替えただけ（0x0B にデコーダーが付いたため）。

## 2. 標準PID表（モード01、SAE J1979 / ISO 15031-5）

A・B は応答 `41 <PID>` に続くデータの 1・2 バイト目（符号なし）。範囲は符号化で表せる最小〜最大で、実車の値域ではない。「状態」はすべて仮想ECUに対する結果。

| PID | 名称 | 単位 | 長さ | 型 | 換算式 | 範囲 | 用途・注意 | 照合 | 状態 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 0x04 | 計算負荷 | % | 1 | uint8 | A×100/255 | 0〜100 | 走行状態の基本信号 | P | 合成PASS |
| 0x05 | 冷却水温 | °C | 1 | uint8 | A−40 | −40〜215 | 暖機状態 | P | 合成PASS |
| 0x06 | 短期燃料トリム B1 | % | 1 | uint8（128中心） | (A−128)×100/128 | −100〜99.2 | 燃料補正 | P | 合成PASS |
| 0x07 | 長期燃料トリム B1 | % | 1 | 同上 | 同上 | 同上 | 学習補正 | P | 合成PASS |
| 0x08 | 短期燃料トリム B2 | % | 1 | 同上 | 同上 | 同上 | V型・水平対向など2バンク | P | 合成PASS |
| 0x09 | 長期燃料トリム B2 | % | 1 | 同上 | 同上 | 同上 | 同上 | P | 合成PASS |
| 0x0A | 燃圧（ゲージ圧） | kPa | 1 | uint8 | 3×A | 0〜765 | 対応車は限られる | P | 合成PASS |
| 0x0B | 吸気管絶対圧（MAP） | kPa | 1 | uint8 | A | 0〜255 | D ジェトロ系の負荷信号、過給圧＝MAP−大気圧 | P | 合成PASS |
| 0x0C | エンジン回転数 | rpm | 2 | uint16 | (256A+B)/4 | 0〜16383.75 | ハイブリッドは走行中も 0 があり得る | P | 合成PASS |
| 0x0D | 車速 | km/h | 1 | uint8 | A | 0〜255 | 分解能 1 km/h | P | 合成PASS |
| 0x0E | 点火進角 | ° | 1 | uint8（128中心） | (A−128)/2 | −64〜63.5 | 上死点前 | P | 合成PASS |
| 0x0F | 吸気温 | °C | 1 | uint8 | A−40 | −40〜215 | | P | 合成PASS |
| 0x10 | 吸入空気量（MAF） | g/s | 2 | uint16 | (256A+B)/100 | 0〜655.35 | MAP のみの車にはない | P | 合成PASS |
| 0x11 | スロットル開度 | % | 1 | uint8 | A×100/255 | 0〜100 | センサー値そのまま。エンジン形式で有無が変わる | P | 合成PASS |
| 0x1F | 始動後経過時間 | s | 2 | uint16 | 256A+B | 0〜65535 | | P | 合成PASS |
| 0x21 | MIL 点灯後の走行距離 | km | 2 | uint16 | 256A+B | 0〜65535 | 状態情報 | P | 合成PASS |
| 0x2F | 燃料残量 | % | 1 | uint8 | A×100/255 | 0〜100 | 対応は車による | P | 合成PASS |
| 0x33 | 大気圧 | kPa | 1 | uint8 | A | 0〜255 | 過給圧の基準 | P | 合成PASS |
| 0x42 | 制御モジュール電圧 | V | 2 | uint16 | (256A+B)/1000 | 0〜65.535 | | P | 合成PASS |
| 0x43 | 絶対負荷 | % | 2 | uint16 | (256A+B)×100/255 | 0〜25700 | 過給で 100 % を超える | P | 合成PASS |
| 0x44 | 指令当量比（λ） | ratio | 2 | uint16 | (256A+B)×2/65536 | 0〜約2 | 目標値であり実測ではない | P※ | 合成PASS |
| 0x45 | 相対スロットル開度 | % | 1 | uint8 | A×100/255 | 0〜100 | | P | 合成PASS |
| 0x46 | 外気温 | °C | 1 | uint8 | A−40 | −40〜215 | | P | 合成PASS |
| 0x49 | アクセルペダル位置 D | % | 1 | uint8 | A×100/255 | 0〜100 | 電子スロットル車の運転者要求 | P | 合成PASS |
| 0x4A | アクセルペダル位置 E | % | 1 | uint8 | A×100/255 | 0〜100 | 第2センサー | P | 合成PASS |
| 0x4C | 指令スロットル開度 | % | 1 | uint8 | A×100/255 | 0〜100 | 目標値 | P | 合成PASS |
| 0x5C | エンジン油温 | °C | 1 | uint8 | A−40 | −40〜215 | 対応は車による | P | 合成PASS |
| 0x5E | 燃料消費率 | L/h | 2 | uint16 | (256A+B)/20 | 0〜3276.75 | 対応は車による | P | 合成PASS |

照合欄 **P** = python-OBD（下表）の `obd/commands.py`・`obd/decoders.py`・`obd/UnitsAndScaling.py` を読んで、PID 番号・データ長・式・単位が一致することを 2026-12-21 に確認した。コードは写していない（事実である式を独自に書き起こした）。

※ 0x44: python-OBD は 1 ビットあたり `0.0000305` と書いており、これは 2/65536（= 0.000030517578125）を 3 桁に丸めた値と整合する（差 0.06 %）。本実装は 2/65536 を使う。Wikipedia「OBD-II PIDs」の表記との照合は、この環境から到達できなかったため **未確認**。

出典:

| 資料 | URL | 版 | ライセンス | 使い方 |
| --- | --- | --- | --- | --- |
| python-OBD | https://github.com/brendan-w/python-OBD | master `a378bdd81d58c67d08050e4244173a9a7dbda73d`（2026-12-21 取得） | GPL-2.0（`LICENSE`） | **参照のみ**。PID 表・換算式（事実）の照合。コードの複写・依存・同梱なし |
| Wikipedia「OBD-II PIDs」 | https://en.wikipedia.org/wiki/OBD-II_PIDs | — | CC BY-SA | **未確認**（ネットワーク制限で到達不可）。本書の式の根拠には使っていない |
| SAE J1979 / ISO 15031-5 規格本文 | （有償） | — | — | **未確認**（入手していない） |

方針として、二つ目の独立した公開資料または規格本文での再照合を、実車試験より前に行うことを推奨する（特に 0x44 と範囲の端）。

### 2.1 「値がない」の扱い

- 参照した資料には、これらの PID に「無効値」を表す特別なバイト値の定義がなかった。対応していない項目は、ECU がビットマップのビットを立てないことで示す。そのため本実装は **0xFF を無効値として読み替えない**（例: 0x05 の 0xFF は 215 °C のまま、生バイト付きで返す）。実車で「センサーなしのとき固定値を返す ECU」があるかどうかは **未確認** で、あっても本層では推測しない。
- 応答のデータが足りないときは `DecodeError`（共通契約では `DECODE_FAILED`）。0 にも直前値にもしない。
- 表にない PID（デコーダーなし）は要求せず `NOT_DEFINED`。ECU がビットマップで宣言していても値は作らない。

### 2.2 ビットマップの辿り方

`Obd2Client.supportedPids()` は 0x00 を読み、次のビットマップ PID（0x20、0x40、…、0xE0）のビットが立っている間だけ先へ進む。試験では「0x00 だけで終わる ECU」「0x40 で終わる ECU」「0x60 まで続く ECU」の3通りで、要求した PID 列が `00` / `00 20 40` / `00 20 40 60` になることを確認した。

## 3. 対応判定と欠測の区別

「対応している／いない」は必ず根拠付きで返す（共通契約 `SupportEvidence`）。

| 状況 | 根拠（evidence） | 読んだ結果 | 要求を送るか |
| --- | --- | --- | --- |
| ビットマップ未読 | `NO_EVIDENCE` | 応答があれば値、なければ `TIMEOUT`（**非対応とは言わない**） | 送る |
| ビットが立っている | `ECU_DECLARED_SUPPORTED` | 値（`OBSERVED_RESPONSE`） | 送る |
| ビットが立っているのに無応答 | `ECU_DECLARED_SUPPORTED` のまま | `TIMEOUT` | 送る |
| ビットが落ちている | `ECU_DECLARED_UNSUPPORTED` | `NOT_SUPPORTED_BY_ECU` | **送らない** |
| クライアントにデコーダーがない | ビットマップの内容のまま | `NOT_DEFINED` | 送らない |
| 否定応答 NRC 0x11 / 0x12 / 0x31 | `ECU_DECLARED_UNSUPPORTED` | `NOT_SUPPORTED_BY_ECU`（NRC を detail に記録） | — |
| その他の NRC（0x22 など） | 変えない | `NEGATIVE_RESPONSE` | — |
| データ長不足 | 変えない | `DECODE_FAILED` | — |
| トランスポート失敗（切断など） | 変えない | `LINK_DOWN` | — |
| 読み取り専用方針が拒否 | 変えない | `REFUSED_BY_POLICY` | 送らない |

`Obd2Result → Reading` の対応は `Obd2MeasurementSource.kt` の小さな内部関数 `obd2ResultToReading` に閉じている。リンクの健全性や無応答の繰り返しを踏まえた詳しい分類は J2-D（`j2534/diag`）の担当で、ここでは行わない。

限界: トランスポート失敗をすべて `LINK_DOWN` にしており、アダプター不在（`ADAPTER_ABSENT`）との区別はしていない。ビットマップは1回読んだ結果を使い続ける（イグニッション OFF/ON 後の再読込は呼び出し側の責任）。機能アドレスで複数 ECU が答える車の扱いは未実装（最初の一致応答を使う）。

## 4. 架空車両による対応差の試験

**以下はすべて架空である。** 名前は実在の製品名ではなく、PID の組み合わせ・値・VIN は作り物で、いかなるメーカー・車種・エンジンの仕様も表さず、保証もしない。目的は「汎用ロガーが出会いそうな種類の差」を試験に持ち込むことだけ。

| 架空車両（コード上の名前） | CAN ID | 表している差 | 仕込んだ異常 |
| --- | --- | --- | --- |
| Fictional Hakobune 1.3 NA（`SMALL_PETROL_NA`） | 11bit 0x7E0→0x7E8 | MAF なし・MAP あり、PID は 0x42 まで | なし |
| Fictional Raijin 2.0 Turbo（`TURBO_PETROL`） | **29bit** 0x18DA10F1→0x18DAF110 | MAF＋MAP＋油温、PID は 0x61 まで（ビットマップが 0x60 に続く） | 0x11 を宣言して無応答、0x5C に NRC 0x22 |
| Fictional Shizuka HV（`HYBRID_LIKE`） | 11bit | 走行中に回転数 0、PID が少ない（0x1F まで） | 0x11 をデータ不足で応答 |
| Fictional Iwao 2.2 D（`DIESEL_LIKE`） | 11bit | スロットル PID なし、MAF・燃料消費率・油温あり | 0x2F に NRC 0x31 |

確認したこと（`SyntheticVehiclesTest`、合成PASS）:

- 同じ PID 0x11 が、車両によって 正常値 / 無応答（`TIMEOUT`、根拠は宣言済みのまま） / 宣言で非対応（要求を送らない） / デコード失敗 になる。
- ビットマップ未読のときの無応答は `TIMEOUT`＋`NO_EVIDENCE` で、非対応とは扱わない。
- 回転数 0・車速 0 は「応答のあった値」であり欠測ではない。欠測は必ず値なし。
- 11bit と 29bit の両方で同じクライアントが読める。29bit のバスには 29bit フレームしか流れない。
- モード09（VIN）は `SYNTH…` で始まる合成識別子だけを読む。試験はログ・ファイルに出力しない。実 VIN はどこにも使っていない。
- モード04・02・08、UDS 0x11 / 0x14 / 0x22、既定のモード03 は全車両・物理／機能アドレスの両方で拒否され、バスに1フレームも出ない。

## 5. 標準OBDとメーカー固有の境界

| 区分 | 例 | 本研究での扱い |
| --- | --- | --- |
| 標準 OBD-II（法規で決まった項目） | モード01 の PID、モード09 の VIN | `DataOrigin.STANDARD_OBD`、ID は `obd.01.XX`。`Obd2ReadOnlyPolicy` の範囲で送信可（仮想環境のみ） |
| メーカー固有（拡張 PID / UDS の DID / 独自プロトコル） | モード 0x21・0x22 の独自 PID、UDS ReadDataByIdentifier、Subaru SSM2 のアドレス | `DataOrigin.MANUFACTURER_SPECIFIC`。**既定で送信不可**。定義には出典が必須で、審査済み allowlist（`ReviewedAllowlist`）に載らない限り `VehicleDefinitions.sendRefusal` が拒否する。標準 OBD の送信方針はモード 0x21/0x22 を通さないので、二重に止まる |
| 合成専用 | 試験用の作り物の項目 | `DataOrigin.SYNTHETIC_FIXTURE`。`synthetic=true` の定義の中でしか有効にならない |

- Subaru SSM2 は従来どおり独立したプロトコル（K-Line、製品側の SSM allowlist）として維持する。OBD 側のコードは SSM を一切送らない。
- `obd.01.` で始まる ID は標準 PID 専用で、メーカー固有・合成の定義が名乗ると検証エラーになる。同じ物理量（例: 回転数）でも `ssm.rpm` と `obd.01.0C` は別の ID のまま記録し、勝手に統合しない。
- メーカー固有項目の実定義は、S3 とその後の追加で、公開情報から 371 件を入れた（すべて実車 NOT RUN、「公開・未確認」または「予測」）。一覧と限界は [manufacturer-data.md](manufacturer-data.md)。下の §8 の表の「未実装・未調査」は S2 時点の記述。

## 6. SSM と OBD を同じ計測レコードにする橋渡し

共通契約 `MeasurementSample`（`key`＝ID・プロトコル・由来・名称・単位、`reading`＝値または欠測理由＋根拠、`capturedAtMs`、`synthetic`）に、両方のプロトコルを載せる。

- OBD: `Obd2MeasurementSource`（§3）。
- SSM: `SsmMeasurementSource`（試作）。`SsmOverJ2534.read()` の結果を写すだけで、独自の要求は足さない。ID は `ssm.<parameterId>`、由来は `MANUFACTURER_SPECIFIC`、根拠は観測前 `DEFINITION_ONLY`・観測後 `OBSERVED_RESPONSE`。
- `CombinedLoggerTest`（合成PASS）: 仮想 K-Line 上の SSM ECU と仮想 CAN 上の架空ディーゼル車を1つのループで読み、同じ形のサンプルになること、由来とプロトコルが混ざらないこと、欠測の根拠の強さが違うこと（SSM の1周期の無応答は `TIMEOUT` のまま、OBD は ECU 宣言の `NOT_SUPPORTED_BY_ECU`。無応答の繰り返しを「非対応の可能性」とするのは `diag/SupportTracker` の役割）を確認。

SSM 側の既知の粗さ（未実装として残す）:

| 点 | 現状 | 必要になること |
| --- | --- | --- |
| 欠測理由 | `SsmOverJ2534` は製品の理由文字列で返すため、`ecu_bad_response` はすべて `MALFORMED_FRAME` に写る | J2-D の分類器、または SSM 側 API で細かい理由を返す |
| 生バイト | 公開 API にないので `Reading.Value.raw` は空 | SSM 側 API の拡張（J2-A の所有範囲） |
| 対応判定 | SSM init 応答の capability bit は見ていない | 定義側に bit 位置を持たせて `ECU_CAPABILITY_BITS` を実装 |
| 時刻 | `poll` に渡された `nowMs` をそのまま使う（SSM の周期内の実時刻ではない） | 周期の開始・終了時刻の扱いを契約で決める |
| 実機 | 仮想 K-Line のみ | 実アダプター・実車は別承認 |

### 6.1 製品レコード・Server wire との対応（調査のみ、変更なし）

製品 `:core`（`core/model/Model.kt`、`core/sync/WireModels.kt`）を読んだ範囲での対応案。Server 側の文書は今回取得していない（**未確認**）。

| 研究層（`MeasurementSample`） | 製品レコード | wire v1（`WireRecord`） | 差・課題 |
| --- | --- | --- | --- |
| `key.id` | `ParamValue.parameterId` | `values[].parameter_id` | `obd.01.0C` / `ssm.…` の名前空間をそのまま使える |
| `reading` = Value | `ParamValue.value`（有限値のみ） | `values[].value` | 一致 |
| `reading` = Missing | `RawObservation.missing`（`MissingValue.reason` 文字列）→ SessionManager が欠測イベント化 | 観測レコードの `values` には載らない | `MissingReason.productCode` が null の理由（`NEGATIVE_RESPONSE`、`NOT_SUPPORTED_BY_ECU`、`REFUSED_BY_POLICY`、`LINK_DOWN` など）は製品に対応する文字列がない |
| `reading.evidence` | 対応なし | 対応なし | 対応根拠を残すなら製品・Server の両方に項目追加が要る |
| `key.origin`（標準／メーカー固有／合成） | 対応なし（`ChannelKind.ECU` のみ） | `source_kind` は `ecu` / `synthetic` | 由来をプロファイル定義側に持たせる案が考えられる |
| `key.name` / `key.unit` | `ParameterDef.name` / `unit` | プロファイルリビジョン | 一致 |
| `synthetic` | `Provenance.SYNTHETIC` | `source_kind=synthetic` | 一致。合成を `ecu` として送らない |
| `capturedAtMs` | `capturedAtMs` | `captured_at` | 一致 |
| `Reading.Value.raw` | 対応なし | 対応なし | 研究層の診断用。送らない |

製品へ採用するか、Server wire を拡張するかは別 Issue・オーナー判断。

## 7. 法規・世代による違い（慎重に）

この節の年代・法規の記述は一般に流布している内容で、**この環境では一次資料（法令・規格本文）に到達できず未確認**。設計の前提にする前に必ず確認すること。

| 項目 | 内容 | 確度 |
| --- | --- | --- |
| 物理層・プロトコルの種類 | 汎用 OBD-II には SAE J1850 PWM / VPW、ISO 9141-2、ISO 14230-4（KWP2000、5-baud / fast init）、ISO 15765-4（CAN、11bit/29bit × 500k/250k）がある | 【確認】python-OBD `obd/elm327.py` のプロトコル表（ELM327 の 1〜9）に列挙 |
| 米国 | 2008 年式以降は CAN（ISO 15765-4）が必須とされる。それ以前は上記のいずれか | 未確認（一般知識） |
| 欧州（EOBD） | ガソリン車は 2001 年頃、ディーゼル車は 2004 年頃から義務化とされる。CAN への一本化は米国より遅い時期の車もある | 未確認（一般知識） |
| 日本（JOBD） | 国内向けの車は時期により OBD-II 準拠の度合いが異なり、古い国内仕様車は標準 PID に答えない・独自コネクター/プロトコルのことがあるとされる | 未確認（一般知識）。BP5（SSM/K-Line 世代）が汎用 OBD に答えるかも未確認 |
| CAN ID | 11bit は 0x7DF（機能）/ 0x7E0–0x7E7 → 0x7E8–0x7EF、29bit は 0x18DB33F1 / 0x18DAxxF1 → 0x18DAF1xx | 【確認】既存 `can-isotp-obd.md` §4.3 の方針と同じ。29bit を使う車種の分布は未確認 |
| ハイブリッド・EV | エンジン系 PID が 0 や非対応になる。EV は排ガス OBD の対象外で標準 PID にほぼ答えない可能性 | 未確認 |
| ディーゼル | スロットル系・点火進角などガソリン向け PID が非対応になりやすい | 未確認（架空車両ではこの種類の差を表現しただけ） |
| 新しい規格 | UDS ベースの OBD（SAE J1979-2 / OBDonUDS）へ移行する車がある。モード01 が使えない可能性 | 未確認。本実装は非対応（**未実装**） |

本実装が現在扱えるのは ISO 15765-4（CAN、11bit/29bit）のモード01/09 だけで、すべて合成環境。K-Line の汎用 OBD はヘッダー・チェックサムのコーデックのみ（試作、未配線）。J1850 は ELM327 だけで合成PASS（[elm327.md](elm327.md) §4）。以下の表は当初の調査で、後の対応は [rc8-more-vehicles.md](../../progress/rc8-more-vehicles.md)。

## 8. メーカー別の見込みと要検証事項

**全行とも 実車 NOT RUN・アダプター NOT RUN。** 「見込み」は標準 OBD-II の仕組みから言える一般論で、個別メーカーの仕様を調べた結果ではない。どのメーカーも「対応済み」ではない。

| メーカー群 | 実車 | 標準 OBD（モード01）で期待できそうな範囲 | 実車で確かめる必要があること | メーカー固有項目 |
| --- | --- | --- | --- | --- |
| スバル（BP5 ほか SSM 世代） | NOT RUN（J2534 経路。製品の SSM 経路は別台帳） | 未確認（K-Line 世代が汎用 OBD に答えるか不明） | 汎用 OBD の有無とプロトコル、SSM との併用可否（同じ K-Line を共有） | SSM2（既存、独立プロトコルとして維持） |
| スバル（CAN 世代） | NOT RUN | CAN 車なら §2 の基本項目（回転・車速・水温・負荷など）は見込める | 対応ビットマップ、11/29bit、応答 ECU の数 | SSM over CAN は合成PASS（[ssm-can.md](ssm-can.md)） |
| トヨタ・レクサス | NOT RUN | 同上。ハイブリッドは回転数 0 と少ない PID を想定 | 同上＋ハイブリッドでの PID 構成 | 未実装・未調査 |
| ホンダ | NOT RUN | 同上 | 同上。29bit ID の車がある可能性（未確認） | 未実装・未調査 |
| 日産 | NOT RUN | 同上 | 同上。国内仕様の古い車の準拠度 | 未実装・未調査（独自 K-Line 系は対象外） |
| マツダ | NOT RUN | 同上 | 同上 | 未実装・未調査 |
| 三菱・スズキ・ダイハツほか国内 | NOT RUN | 同上。軽自動車・古い国内仕様は未確認 | 汎用 OBD に答えるか自体 | 未実装・未調査 |
| 欧州車（VW/Audi、BMW、Mercedes ほか） | NOT RUN | EOBD 準拠車なら基本項目は見込める | CAN 以前（K-Line）の車のプロトコル、ゲートウェイ越しの応答 | 未実装・未調査（UDS/KWP 系） |
| 米国車 | NOT RUN | 2008 年式以降の CAN 車なら基本項目は見込める | 古い車は J1850（ELM327 だけ、合成PASS） | 未実装・未調査 |
| ディーゼル全般 | NOT RUN | 回転・車速・水温・MAF 系。スロットル・点火系は非対応を想定 | 実際の PID 構成 | 未実装・未調査 |
| EV | NOT RUN | ほぼ期待できない | 応答の有無 | 対象外 |

実車で最初に確かめる手順の案（別承認が前提。読み取りのみ）: ①アダプター単体の識別・開閉 → ②モード01 PID 0x00 を1回だけ送り応答とプロトコルを確認 → ③ビットマップを辿る → ④宣言された PID だけを低頻度で読む。総当たりはしない。

## 9. 代替手段の比較（余力調査、机上のみ）

| 手段 | 読み取り専用ロガーとして | 利点 | 懸念 | 状態 |
| --- | --- | --- | --- | --- |
| OpenPort 2.0 + 本互換層（CAN） | 本研究の本線 | 1つのアダプターで SSM（K-Line）と CAN。送信方針を自前で強制できる | OpenPort の CAN コマンドは J2-B が調査中。実機未検証 | 合成PASS / アダプター NOT RUN |
| OpenPort 2.0 + K-Line 汎用 OBD（ISO 9141-2 / KWP2000） | 古い車向け | 既存の K-Line 経路を使える可能性 | 5-baud / fast init の実装と検証が必要。SSM と同じ線を共有 | 試作（コーデックのみ、未配線） |
| ELM327 系（Bluetooth / USB / Wi-Fi） | 汎用 OBD の定番 | 安価、プロトコル自動判定、AT コマンドで簡単 | 送信内容の制限をアダプター側で強制できない（アプリ側のみ）。互換品の品質差が大きいとされる。SSM は不可または非標準設定が必要（未確認）。応答が文字列で遅い | 未実装。候補: kotlin-obd-api（Apache-2.0、`can-isotp-obd.md` §6 に記載、版未確認） |
| KKL ケーブル（FTDI 等の K-Line 直結） | 古い K-Line 車 | 単純・安価。現行製品の SSM 経路に近い | CAN 不可。タイミングをホスト側で作る必要 | 製品側の既存経路（本研究の対象外） |

ELM327・KKL の記述は机上の整理で、実機比較はしていない（NOT RUN）。

## 10. やっていないこと・残課題

- 実アダプター・実車での確認（すべて NOT RUN）。
- 2つ目の独立資料または規格本文での PID 表の再照合（§2）。
- 1要求に複数 PID を載せる読み方（方針は 6 個まで許すが、クライアントは 1 PID ずつ）。周期・帯域の測定。
- 複数 ECU（エンジン＋変速機など）が同じ PID に答える車の扱い。
- K-Line 汎用 OBD の配線、J1850、OBDonUDS（すべて未実装）。
- DTC 関連の拡張（今回の対象外。モード04 は恒久的に禁止、モード03 は既存の既定無効のまま）。
- メーカー固有定義の実車確認（0 件）。定義は [manufacturer-data.md](manufacturer-data.md)、追加手順は [extending.md](extending.md)。
