# S6 共有契約・担当分け（統括が決定、2026-12-21 JST）

指示書: `docs/instructions/2026-12-21_S6_product_logger_overnight.md`（#64）。基礎: #63 レビュー対象 `e41b3d21a5f50e5a36b13c831ac2e889fbed62cd`。統合 branch `sprint/s6-product-logger`（instructions/s6-product-logger から作成）。#63 は未 merge のため統合 Draft PR は `sprint/s4b-field-preflight` を base とする stacked PR。

## ビルド種

| build type | applicationId | 内容 |
| --- | --- | --- |
| debug / release（標準） | `io.github.zawa356.romlogger` | 変更なし。実ECU経路なし（`VariantModules.vehicleFeature` = null、check-vehicle-gate.sh 維持） |
| fieldTest（#63） | `…romlogger.fieldtest` | 変更しない（初回停車試験のフォールバック。1〜2項目・2 Hz・単回認可）。`VariantModules` stub のみ追加 |
| **daily（S6 新設）** | `…romlogger.daily` | 日常利用候補。通常 MainActivity / メーター / 設定に実ECU（読取専用）経路。debug 署名（CI run 毎の使い捨て鍵）。src/daily |

## 共有インターフェース（統括が作成済み、変更は統括経由）

- `app/src/main/.../vehicle/VehicleFeature.kt` — 通常 UI ⇔ variant の実ECU機能。`VehicleUi` を UI が描画。標準/fieldTest は null → UI は車両セクションを出さない（未実装機能を見せない）。
- `app/src/{standard,fieldTest}/.../variant/VariantModules.kt` — null を返す stub。daily は S6-C が実装。
- `AppGraph.vehicle` — `VariantModules.vehicleFeature(this)` の lazy。
- `core/.../core/vehicle/product/ProductCatalogContract.kt` — `ProductCatalog` / `ProductCatalogStore` / `DefinitionFiles` / `CatalogItem` / `UnsupportedReason`。S6-B が実装、S6-C が使う。製品の項目IDは標準語彙（`StandardParameters` ecu.*、Server カタログ・遠隔計画と同じ）と、それ以外の項目の `ecu.` + 定義 ID（`ecu.P104`、`ecu.E12`、`ecu.S20`。rc.4 から、[S6-B](S6-B-catalog.md)「定義XMLの全項目」）。アドレスと ROM ID はカタログ外へ出さない。

## 担当と変更ファイル（衝突回避のため所有者以外は触らない）

| 担当 | branch | 所有ファイル |
| --- | --- | --- |
| S6-A UI | `task/s6-a-product-ui` | `app/src/main/.../ui/**`、`MainActivity.kt`、`app/src/main/res/**`、`docs/testing/scripts/adb-smoke.sh`・`adb-ui-lib.sh`・`adb-lifecycle.sh`（UI文言変更に追随）、app/src/test/.../ui/** |
| S6-B 定義/複数項目 | `task/s6-b-catalog` | `core/.../core/definitions/**`、`core/.../core/vehicle/product/**`（契約ファイルは除く）、`core/.../config/profile/BuiltInProfiles.kt`（製品プリセット追加）、core/src/test の対応テスト・合成 fixture |
| S6-C 配線 | `task/s6-c-wiring` | `app/build.gradle.kts`（daily build type）、`app/src/daily/**`、`AppGraph.kt`、`service/**`、`usb/**`、`sync/**`、`core/.../vehicle/daily/**`（新規）、`SsmEcuSource.kt`、`openport/OpenPortTransport.kt`（認可の interface 化のみ）、core/src/test/.../e2e/** |
| S6-D CI/受入（統括） | `sprint/s6-product-logger` 直接 | `.github/workflows/android.yml`、`docs/testing/scripts/check-*.sh`・`apk-facts.sh`・新規 daily smoke、`docs/progress/S6*.md`、`docs/testing/s6-*.md`、`docs/instructions/README.md` |

統括だけがレビュー済みタスクを統合 branch へ取り込む。main へ push/merge しない。#63 branch へ push しない。

## 安全・データの不変条件（全担当）

- 読取専用: SSM 0xBF init と 0xA8 read のみ（rc.4 から短い 0xA0 read も。[transport §3.2](../vehicle/s3-openport-transport.md)）（`AllowlistedSsmTransport`）。書込み・リセット・FW 更新・任意フレーム・アドレス手入力・総当たりなし。OpenPort FW は `FieldVehicleLimits.FIRMWARE_PATTERN` のみ受理、pin16 11.0〜15.5 V 窓、USB 排他（1 リンク）、未知アダプター拒否。
- daily の開始: 所有者の一回限りの安全確認（永続・版付き）＋ 開始毎の自動検査（アダプター識別・FW・電圧・カタログ・項目束縛）。手動開始が基本。USB 自動開始は既定 OFF（受入まで）。再接続は回数上限付き（無限再接続なし）、上限で ECU を ERROR 停止（GNSS/IMU 記録は継続可、ECU 失敗と混同しない）。
- 項目数・周期: `ProfileLimits`（ECU 64 項目上限。rc.3 までは 20）と K-line 容量見積の範囲。超過は黙って間引き/クランプせず理由付き拒否。初回試験の 1〜2 項目制限は fieldTest にのみ残す。
- 実測/合成: OpenPort 経由のみ MEASURED。合成 SSM（`VehicleSourceMode.SYNTHETIC_SSM`）は SYNTHETIC ラベル。合成定義（同梱 fixture、自作）も synthetic 表示。欠測は値なし（ゼロ埋めしない）。
- 遠隔（M3 #147）: 所有者の端末上の遠隔セッションでのみ有効（Server から有効化不可）。ローカル停止・端末 OFF 優先。失敗時は旧設定で記録継続。
- GNSS 送信: daily では既定 OFF（明示許可で ON）。未ACK は設定変更・再登録・再起動で消さない。
- 実車定義XML（logger_METRIC_EN 等）・ROM ID・実車 ID・トークン・実地点を repo/CI に入れない。

## テスト契約

- core: `:core:test` 全 PASS（既存を弱めない）。B は合成定義 fixture で 4/8/12/20 項目のチャンク・周期・実効 Hz を K-line 時間モデル付き模擬 ECU で測定し表を `docs/progress/S6-B-catalog.md` に残す。C は合成 SSM → SessionManager → spool → 隔離 Server ACK と遠隔切替（連続適用・停止/通信断・未知項目・期限切れ）の E2E。
- app: CI の `:app:testDebugUnitTest`・lint・assemble（standard/fieldTest/daily）・API33 emulator smoke。コンテナには Android SDK が無いので app のコンパイルは CI でのみ確認できる（task branch push で CI が走る）。
