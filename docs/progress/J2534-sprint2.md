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
| J2-E | 本スレッド子タスク | `experiment/j2534-s2-e` | `j2534/obd/**`、新規 `j2534/vehicle/**`、`multi-vehicle.md` |
| J2-F/G | 本スレッド（統括） | `experiment/j2534-sprint2` | `j2534/measure/**`（共通契約）、統合、CI、台帳、`design.md`/`compat-matrix.md`/`licenses.md` への追記、`extending.md` |

共通契約: `j2534/measure/Measurement.kt`（`MeasurementSample`、`MissingReason`、`SupportEvidence`、`DataOrigin`、`MeasurementSource`）。変更は統括のみ。

## 3. 安全境界（指示書 §2 の要約）

製品 `:core` / `:app` 無変更。実機（Beam Pro / X10 / OpenPort / 実車 / USB）へのアクセス・ADB・USB許可要求なし。CAN/ISO-TP/OBD の新実装は仮想バス・fake アダプター・合成 ECU のみで、実 `OpenPortSession` に配線しない。書込み・制御・DTC消去・リセット・周期送信は拒否のまま。
