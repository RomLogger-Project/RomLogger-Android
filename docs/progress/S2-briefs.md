# Sprint 2 タスク指示（統括が凍結、各担当はこれに従う）

- 指示書: `docs/instructions/2026-12-20_S2_parallel.md`（全文を必ず読む）。AGENTS.md、docs/requirements.md、docs/architecture.md、docs/progress/S1.md、docs/progress/S1-contract.md も読む。
- **基準SHA**: `51e47b6`（PR #12 再レビューP1対応、S1統合branchの最新）。統合branch: `sprint/s2-android-parallel`。
- Server 契約の基準: RomRaiderServer main `acbdbf6`（#78 GPS/IMU、#80 認証検証統合済み）。Server の未統合PR（#71 / #82 / #83 / #84 等）は本番契約とみなさない。Server リポジトリは**読むだけ**で変更しない。
- 各担当は自分の branch（`task/s2-<id>-*`、基準 `51e47b6`）で作業し、`sprint/s2-android-parallel` 向け **Draft PR** を作る。main 向け PR・main への push・force push は禁止。merge は統括が行う。
- PR 本文: 指示書パス、基準SHA、対象HEAD、変更範囲、試験結果（PASS/FAIL/NOT RUN と理由）、残課題、ユーザー判断が必要な事項。
- **共有ファイル**（`app/.../AppGraph.kt`、`app/src/main/AndroidManifest.xml`、`*.gradle.kts`、`gradle/libs.versions.toml`、`core/.../model/` の共通型、`.github/workflows/`（E 以外））の変更は最小限にし、PR 本文の「共有ファイル変更」節に理由を明記する。**新しい外部依存の追加は統括の承認が必要**（ライセンス確認のため）。
- クラウド環境: JDK21・Gradle 8.14.3・Android SDK なし・dl.google.com 不可・KVM なし。ローカルでは `./gradlew :core:test`。Android ビルド/Robolectric/lint/APK は push 時の GitHub Actions（android.yml）で確認し、run を `gh api` で参照する。Maven Central が 429 を返す場合は、コンテナ内だけの `~/.gradle/init.d/mirror.gradle` で Google の Maven Central ミラー `https://maven-central.storage-download.googleapis.com/maven2/` を pluginManagement/dependencyResolutionManagement の repositories に追加すると解消する（統括で確認済み。リポジトリにはコミットしない）。
- 禁止: 実機・実車・本番 Server・VPS への接続、ECU 書込み/ROM/リセット系、正式署名鍵、Release 公開、外部 GPL ソースの転載、実定義XML/実位置履歴/秘密のコミット。合成値は合成と明示。実機が要る項目は NOT RUN として残す。
- ユーザー判断が必要な点は作業を止めずに安全側（無効化・mock）で進め、PR 本文と報告で明示する。

## 所有範囲

| ID | branch | 所有範囲（この外は原則触らない） |
|---|---|---|
| S2-A OpenPort/SSM | `task/s2-a-openport` | `core/vehicle/**`、`app/usb/**` の通信 transport 部分、`docs/research/s2-openport-adoption.md` |
| S2-B GNSS/IMU 送信 | `task/s2-b-sensor-wire` | `core/acquisition/**`、`core/spool/**`、`core/sync/**` の telemetry wire/送信部分、`app/sensors/**` |
| S2-C メーター/ランタイム | `task/s2-c-meter-runtime` | `app/ui/**`、`app/service/**`、`app/usb/**` の attach/permission/自動起動部分、`core/config/display/**` |
| S2-D 遠隔プロファイル | `task/s2-d-remote-profile` | `core/remote/**`、`core/definitions/**`、`core/config/**`（display を除く）、`app/sync/**` の遠隔適用部分 |
| S2-E CI/受入手順 | `task/s2-e-ci-lab` | `.github/workflows/**`、`app/src/androidTest/**`、`docs/testing/**` |

境界をまたぐ必要が出たら、該当担当の PR に依頼を書くか統括へ連絡する（同じ箇所を二重実装しない）。

## 各タスクの完了条件（詳細は指示書 §3）

- **S2-A**: `docs/research/s2-openport-adoption.md`（roffe/libj2534_openport2、brstic/owis-android を固定commitで確認、技術/ライセンス/推奨1案と代替案、必要なユーザー決定）。実装は既存 `VehicleTransport` と読取 allowlist を維持した薄い adapter 境界・mock transport・自作 fixture・USB 検出/接続状態まで。外部ソース/バイナリは製品 branch に入れない。既定 MOCK、未対応は UNSUPPORTED。
- **S2-B**: Server `product_v1/sensors.py`・wire schema・`tests/test_product_v1_sensors.py` と一致する GNSS/IMU 送信（sensor_kind、source_kind=device_sensor/synthetic、parameter ID・unit・許容値、run 内 sequence 一意、センサー別 profile/segment）。#78以前の LOCAL_ONLY 記録は再分類しない。欠測はゼロ補完しない。オフライン→再起動→再送・ACK の試験、scope 保護の非退行。
- **S2-C**: 既存 preset を活かした針＋数値／デジタル表示、欠測・古い値・実測/合成・接続/記録/再送状態の表示。API 26〜35 の位置/通知/USB permission/FGS/起動制限の処理、USB attach 自動起動・切断/再接続。Robolectric/Compose 単体試験。実機項目は NOT RUN。
- **S2-D**: Server main の plan payload・配送可能 action・版/対象/期限・report/reconcile 契約を照合。main に契約がなければ受信/検証/適用インターフェイスと模擬試験のみ、本番フラグ OFF。計測変更→新 profile revision/segment、表示のみ→取得 profile 不変、重複/期限切れ/別端末/不正指示を拒否。`suspend_ai_changes` を維持。
- **S2-E**: 既存 CI を壊さず API33 emulator ジョブ（install/launch→MOCK開始→記録/メーター→停止、可能なら回転/背景復帰/権限）。KVM 可否と所要時間を記録、不可なら NOT RUN。debug APK artifact に HEAD・SHA256・サイズ・ABI/minSdk・署名注意を添える。`docs/testing/s2-local-lab.md`（指示書 §4 の受入順序・コマンド例・合格基準・ログ収集・切り分け）。
