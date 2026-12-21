# J2534 第2研究スプリント 台帳（Issue #50、多車種・読み取り専用）

正本。時刻は JST。状態の語: 未実装 / 試作 / 合成PASS / アダプターPASS / 実車PASS / NOT RUN / BLOCKED。

## 1. 固定した基準（着手時点 2026-12-21 10:45 JST）

| 項目 | 値 |
| --- | --- |
| 指示書 | `docs/instructions/2026-12-21_J2534_S2_multivehicle_readonly.md` @ `instructions/j2534-sprint2` `e5c4b88` |
| main | `6c20fa0` |
| 先行 PR #52 HEAD | `ae46109`（`experiment/j2534-overnight`、base `experiment/j2534-compat` = `1add987`、Draft・未マージ） |
| 統合ブランチ | `experiment/j2534-sprint2`（`ae46109` から作成） |
| 基準試験（クラウド、JDK 17） | `:core:test` 311件（skip 1）/ `:j2534-compat:test` 189件、失敗0 |

## 2. 担当とファイル所有（重複編集を避ける）

| タスク | 担当 | ブランチ | 所有範囲 |
| --- | --- | --- | --- |
| J2-A | PR #52 の既存担当スレッド（別） | `experiment/j2534-overnight` | `SsmOverJ2534`、`OpenPortKLineBackend`、harness `AdapterProbe`、`licenses.md`、`compat-matrix.md` の既存行 |
| J2-B | 本スレッド子タスク | `experiment/j2534-s2-b` | 新規 `j2534/openportcan/**`、`docs/research/j2534-compat/openport-can.md` |
| J2-C | 本スレッド子タスク | `experiment/j2534-s2-c` | `j2534/api/**`、`j2534/device/**`、新規 `j2534/client/**`、`api-compat-s2.md` |
| J2-D | 本スレッド子タスク | `experiment/j2534-s2-d` | 新規 `j2534/diag/**`、`diagnostics.md` |
| J2-E | 本スレッド子タスク | `experiment/j2534-s2-e` | `j2534/obd/**`、新規 `j2534/vehicle/**`、`multi-vehicle.md`、`extending.md` |
| J2-F/G | 本スレッド（統括） | `experiment/j2534-sprint2` | `j2534/measure/**`（共通契約）、統合、CI、台帳、`design.md`/`compat-matrix.md`/`licenses.md` への追記 |

共通契約: `j2534/measure/Measurement.kt`（`MeasurementSample`、`MissingReason`、`SupportEvidence`、`DataOrigin`、`MeasurementSource`）。変更は統括のみ。

## 3. 安全境界（指示書 §2 の要約）

製品 `:core` / `:app` 無変更。実機（Beam Pro / X10 / OpenPort / 実車 / USB）へのアクセス・ADB・USB許可要求なし。CAN/ISO-TP/OBD の新実装は仮想バス・fake アダプター・合成 ECU のみで、実 `OpenPortSession` に配線しない。書込み・制御・DTC消去・リセット・周期送信は拒否のまま。

## 4. 結果（2026-12-21 11:09 JST 時点）

| タスク | 担当ブランチ HEAD | 結果 | 文書 |
| --- | --- | --- | --- |
| J2-A | `experiment/j2534-overnight` `228d7b6`（別スレッド。CI run 50709484327 success と報告あり） | P1 2件・P2 2件に対応済みと報告。本ブランチへ取り込み、回帰合格 | PR #52 |
| J2-B | `experiment/j2534-s2-b` `4736466` | wire 境界・fake アダプター・backend 候補は **合成PASS（fake のみ）**。USB コーデックは **BLOCKED**。アダプターPASS／実車PASS は **NOT RUN** | `openport-can.md` |
| J2-C | `experiment/j2534-s2-c` `7f13a9e` | 54項目監査（合成PASS 40／差異 6／未モデル化 7／J2-A 担当 1）、`ReadOnlyLoggerClient` **合成PASS**、`PassThruDevice` の小修正2件 | `api-compat-s2.md` |
| J2-D | `experiment/j2534-s2-d` `70b3ac1` | 分類器・`SupportTracker`・障害注入 **合成PASS**。UI/API 項目は設計案 | `diagnostics.md` |
| J2-E | `experiment/j2534-s2-e` `61bcf51` | 標準 PID 7→28、根拠付き対応判定、架空4車種、定義契約 **合成PASS**。`SsmMeasurementSource` は試作。実メーカー定義 0件 | `multi-vehicle.md`、`extending.md` |
| J2-F/G | `experiment/j2534-sprint2` | 統合、独立レビュー対応、文書（design §9、compat-matrix §6、licenses §8） | 本書 |

### 4.1 試験（すべて合成。クラウドコンテナ、target JVM 17）

| 対象 | コマンド | 結果 |
| --- | --- | --- |
| 着手時の基準（`ae46109`） | `./gradlew --no-daemon -q :core:test :j2534-compat:test` | core 311（skip 1）/ j2534 189、失敗 0 |
| 統合後（J2-A＋B〜E、`0667bea`） | 同上 | core 311（skip 1）/ j2534 287、失敗 0 |
| レビュー対応後 | `./gradlew --no-daemon -q :j2534-compat:test` | j2534 288、失敗 0（core は無変更のため再実行していない） |
| GitHub Actions（JDK 17、harness、エミュレーター API 33） | `j2534-experiment.yml` | PR 本文の CI URL を参照 |
| Ubuntu Lab | — | **NOT RUN**。本スレッドから Lab への接続（MCP）が 502 で確立できなかった。性能比較（指示書 §10 の余力項目）も未実施 |
| 実アダプター・実車・Beam Pro / X10 | — | **NOT RUN**（指示書 §2 により操作禁止。ADB・USB 許可要求もしていない） |

### 4.2 独立レビュー（統合後の差分、P0/P1 なし）

| 指摘 | 対応 |
| --- | --- |
| P2: 無応答の後に届いた Mode 01 の否定応答（PID を含まない）が次の PID の「ECU が非対応と宣言」になり得る | `Obd2MeasurementSource` が未応答の後の否定応答を `AMBIGUOUS_RESPONSE` にする。`Obd2MeasurementSourceAttributionTest` を追加。`diag/OutcomeClassifier` を直接使う経路は呼出し側が同じ配慮を要する（未対応、別 Issue 候補） |
| P2: SSM の1周期の無応答が `POSSIBLY_UNSUPPORTED` になり、繰り返し判定を飛ばす | `SsmMeasurementSource` は `TIMEOUT` を返し、判定は `SupportTracker` に任せる |
| P3: backend 候補のコンストラクタが Java から到達可能、backend 自身が方針を確認しない | コンストラクタを private にし、`transmit` 内でも読み取り専用方針を確認 |
| P3: 「実 OpenPort とは未配線」の表現 | compat-matrix の文言を修正（新規配線なし。既存 K-Line backend 上では製品 allowlist が適用） |
| P3: `ReadOnlyLoggerClient` が ERR_INVALID_MSG をすべて方針拒否と表示する | **未対応**（表示名の問題。別 Issue 候補） |

## 5. 残件（別 Issue 候補）と BLOCKED

- BLOCKED: OpenPort CAN の USB コーデック（出典不一致、licenses.md D1 の判断待ち）。
- NOT RUN: Ubuntu Lab での追加試験・性能比較、実アダプター単体、実車。
- P2: backend 内部の受信キュー溢れが API に通知されない（`api-compat-s2.md` §5）。OBD 経路で不正フレームが `TIMEOUT` にしか見えない（`diagnostics.md`）。
- P3: 仮想 K-Line が接続フラグを解釈しない。`can-isotp-obd.md` の PID 一覧は S1 時点の7件のまま（現行は `multi-vehicle.md`）。
- 標準 PID の式は1出典（python-OBD、参照のみ）での照合。実車利用前に第二の独立出典で確認する。

## 6. オーナー判断が必要な事項

`design.md` §9.3 の S2-D1〜D6 を参照。要点: (1) 逆解析由来資料の参照継続の可否、(2) 車両未接続アダプターの観測と CAN 車両での読み取り試験の可否・対象車両、(3) 欠測理由の細分と対応根拠を製品・Server のレコードに持たせるか、(4) メーカー固有の読み取りサービスを将来検討するか、(5) ELM327 経路の調査、(6) API 細部としきい値。

## 7. 帰宅後の試験案（すべて別途の承認が必要）

1. 安全レビュー済みハーネスへの USB 許可（「常に」なし）と、車両未接続アダプターの識別・開閉・解放の確認（J2-A の P1 修正後の HEAD で。K-Line、新規送信なし）。
2. `openport-can.md` §8 (a): 車両未接続での CAN チャネル観測。USB コーデックが BLOCKED のため、D1 の判断とコーデックの実装・レビューが先。
3. `openport-can.md` §8 (b): CAN 車両での標準 OBD Mode 01 読み取り。BP5 は K-Line のため対象外で、対象車両の選定が要る。新規の車両向け送信は別許可。
