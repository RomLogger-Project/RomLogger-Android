# J2534互換レイヤー 夜間研究 台帳（Issue #50）

- 指示書: `docs/instructions/2026-12-20_J2534_overnight.md`（branch `instructions/j2534-overnight` @ `c064df0`）
- 基準 main SHA: `1add987`（2026-12-20 23:07 JST 時点）
- 実験基準ブランチ: `experiment/j2534-compat`（= `1add987`、変更しない）
- 実験統合ブランチ: `experiment/j2534-overnight`（最終 Draft PR の head、base は `experiment/j2534-compat`）
- 製品コード（`:core` / `:app`）は変更しない。実験コードは `experiments/j2534-compat`（Gradle `:j2534-compat`、純JVM、`:app` から参照しない）。

## 共通の固定事項（統括）
- API 型: `j2534/api/`（`J2534Constants.kt`、`PassThruApi.kt`、`Backend.kt`）は統括のみ変更。変更が必要なら統括へ。
- パッケージ担当（1ファイル1担当）:
  - J-A 調査: `docs/research/j2534-compat/prior-art.md`、`licenses.md`
  - J-B デバイス/K-Line/SSM2: `j2534/device/`、`j2534/kline/`、`j2534/ssm/` とそのテスト
  - J-C RomRaider interop: `experiments/j2534-romraider-interop/`、`docs/research/j2534-compat/romraider-reuse.md`
  - J-D CAN/ISO-TP/OBD-II: `j2534/can/`、`j2534/obd/` とそのテスト、`docs/research/j2534-compat/can-isotp-obd.md`
  - J-E Lab/ハーネス: `experiments/j2534-harness/`、`docs/research/j2534-compat/lab-results.md`
  - 統括: `design.md`、`compat-matrix.md`、本台帳、CI
- 作業ブランチ `experiment/j2534-task-<x>` → 統括がレビュー後 `experiment/j2534-overnight` へ統合。

## 状況
| 担当 | ブランチ | HEAD | 状況 |
| --- | --- | --- | --- |
| 統括 | experiment/j2534-overnight | (骨格) bde318c | API型・モジュール・CI 作成 |
| J-A 調査 | experiment/j2534-task-a | fda0d2a | 完了: prior-art.md / licenses.md。定数116件を公開実装11件と照合し誤りなし |
| J-B デバイス/K-Line/SSM2 | experiment/j2534-task-b | 492dd1b | 完了: PassThruDevice、仮想K-Line+合成SSM ECU、OpenPortKLineBackend、SsmOverJ2534、Java試験 |
| J-C RomRaider interop | experiment/j2534-task-c | c31418a | 完了: 無改変RomRaider 30ファイルを当API上で実行（opt-in、GPLソース非コミット） |
| J-D CAN/ISO-TP/OBD-II | experiment/j2534-task-d | 5bc8be2 | 完了: 仮想CAN、ISO-TP状態機械、ISO15765、読取専用OBD-II（04禁止） |
| J-E ハーネス | experiment/j2534-task-e | c62c596 | 完了: 別applicationIdハーネス、CI（エミュレーターAPI33で13/13） |
| 独立レビュー | — | fbcd12a 対象 | P0なし。P1: ISO15765 がデバイス層経由で動かない → J-F で修正 |
| J-F レビュー修正 | experiment/j2534-task-f | 0a58928 | 完了: CAN方針提示、ループバック二重解消、ISO15765フィルタ規則、時刻非0、timeout 0 上限1s、TxFlags検査。189件PASS |

## Lab
- 2026-12-20 23:15 JST 読み取り調査（記録は Lab `~/lab-notes/j2534/`）: 端末1台、OpenPort 0403:CC4D 列挙可（IF1 bulk OUT 0x02 / IN 0x82、64B）。ADB ロック空き→取得→解放。
- 別 applicationId のハーネスは USB 権限ダイアログのタップが必要で、利用者就寝中は実アダプター接続 BLOCKED。列挙と ART 上の模擬試験に留める。
- 2026-12-21 00:40 JST ハーネス試験（c62c596、APK sha256 9bb3ebfc…）: synthetic 13/13 PASS（実機 ART API 34）、enumerate FOUND、adapter BLOCKED_NO_PERMISSION。詳細 `docs/research/j2534-compat/lab-results.md`。
