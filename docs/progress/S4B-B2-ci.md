# S4-B B2: GitHub Actions で実車試験候補 APK を生成・識別・artifact 化

- 指示書: [2026-12-21_S4B_field_apk_preflight.md](../instructions/2026-12-21_S4B_field_apk_preflight.md) §2 安全境界・§3 B2
- branch: `task/s4b-b2-ci`、基準 `8ba1cea`（fieldTest build type と VariantPolicy 追加済み）
- 物理端末・USB・ADB 実機・OpenPort・ECU・本番 Server には接続していない。CI（GitHub Actions、合成のみ）とエミュレーターだけ。
- 署名鍵の作成・Secrets の要求/出力はしていない。既存の通常 CI の検査は変更・緩和していない。
- 所有範囲: `.github/workflows/android.yml`（field job 追加のみ）、`docs/testing/scripts/` の field 用新規スクリプトと `apk-facts.sh` の field 対応、本書。`app/`・`core/` は B1 所有のため変更していない。
- 区別: 【CI確認】= CI ログで確認、【ソース確認】、【ローカル確認】= Android SDK なしのローカルで構文・負例を確認、【推測】。

## 1. 追加したもの

| ファイル | 内容 |
|---|---|
| `.github/workflows/android.yml` | 既存 job（build / emulator-smoke）は無変更。`workflow_dispatch` に入力 `field_ref` を追加。新規 job **`field-apk`**（needs: build）と **`field-emulator-smoke`**（needs: build, field-apk） |
| `docs/testing/scripts/check-field-gate.sh`（新規） | field 専用のソース検査（下記 §2） |
| `docs/testing/scripts/check-field-apk.sh`（新規） | 同一 commit から組んだ field / 通常 debug / 通常 release APK の分離検査（dexdump・aapt2） |
| `docs/testing/scripts/adb-field-smoke.sh`（新規） | API 33 emulator 限定の field smoke（通常版との共存・データ保持・FieldTestActivity の UI） |
| `docs/testing/scripts/apk-facts.sh` | variant `field` を追加。debug/release/baseline の出力・判定は不変 |

### job / step / artifact

`field-apk`（ubuntu-24.04、needs: build ＝同じ trigger の通常テスト・lint・APK policy が先に通っていること）
1. Validate field ref（40桁 SHA 以外は失敗）→ checkout（**PR では merge commit ではなく PR head を直接**）→ Resolve built commit
2. Standard guards（既存 `check-network-security-config.sh` / `check-vehicle-gate.sh` を field commit で再実行）
3. Field gate（`check-field-gate.sh`。stage を出力）
4. Core unit tests（`:core:test`。field の論理は core の単体試験で検証）
5. Lint fieldTest（`:app:lintFieldTest`）
6. Assemble fieldTest + standard debug/release（`:app:assembleFieldTest :app:assembleDebug :app:assembleRelease`）
7. Field APK checks and facts（`apk-facts.sh … field`、`check-field-apk.sh`、facts を job summary と artifact 内 `field-apk-facts.md` に）
8. Upload field APK（`if: success()`）→ artifact:
   - B1 統合後（stage=integrated）: **`romlogger-field-test-apk-<40桁SHA>`**
   - B1 統合前（stage=pre-b1）: `romlogger-field-skeleton-apk-<SHA>`（実車経路なし。実車試験に使わない、と facts に明記）
   - 中身: `romlogger-fieldtest-<SHA7>-debugsigned.apk`、`.sha256`、`field-apk-facts.md`、`apk-facts-field.tsv`、`field-apk-check.tsv`
9. Upload field reports（always）→ `field-reports-<SHA>`

`field-emulator-smoke`（API 33 固定、1280x720 横長 AVD、KVM なし/起動しない場合は NOT RUN 警告）
- field artifact と build job の `romlogger-debug-apk-<github.sha>` をダウンロードし `adb-field-smoke.sh` を実行 → `field-emulator-smoke-api33-<SHA>`

Release 公開・自動配備・Secrets 利用はない。fork PR でも secret を使わないので同じ動作。

## 2. 安全検査（field 専用。通常 CI の検査は変更なし）

`check-field-gate.sh`（ソース）:
1. `LiveEcuGate.BUILD_ENABLED` と `RemoteCommandPolicy.CLAIM_RECONCILE_ENABLED` が所定ファイルに 1 回だけ `const val … = false`、非テスト source set（fieldTest 含む）に `= true` の代入がない（テスト source set は除外：`LiveEcuPathTest` が宣言文字列を正規表現で引用しているため）
2. `FieldTestArming` / `FieldVehicleAuthorization` / `FieldVehicleTransportFactory` / `openSsmTransportForVehicle` / パッケージ `io.github.zawa356.romlogger.field` の参照が `core/src/**`・`app/src/fieldTest`（`testFieldTest`）以外の `app/src/**`（main/debug/standard/release/test/androidTest）に無い
3. VariantPolicy: standard = true/true/false、fieldTest = false/false/true（SERVER_SYNC_ALLOWED / USB_AUTO_START_ALLOWED / FIELD_VEHICLE_PATH）、object は 2 つだけ
4. （integrated）上記 field シンボルが core/src/main に宣言、`FieldTestActivity` と `app/src/fieldTest/AndroidManifest.xml` が存在
5. fieldTest が `OpenPortProbe`（debug 専用 bench probe）や `openForSyntheticTest` を参照しない

既存 `check-vehicle-gate.sh`（app/src/main のみ走査）は変更せず、field job でも再実行（壊れていないことの確認）。【ローカル確認】8ba1cea で PASS。

`check-field-apk.sh`（APK、同一 job・同一 commit）:
- 通常 debug / release: dex に `io/github/zawa356/romlogger/field/` クラスが 0、manifest に FieldTestActivity なし、package が `.fieldtest` でない、versionName が `-fieldtest` でない。core/vehicle/field のクラス数は INFO（core ライブラリには含まれるが app/src/fieldTest なしでは到達しない）
- field: package `io.github.zawa356.romlogger.fieldtest`、versionName `*-fieldtest`、OpenPortProbeActivity なし（manifest・dex）、（integrated）FieldTestActivity が dex にある・ランチャーは FieldTestActivity だけ・**USB_DEVICE_ATTACHED intent-filter がどこにも無い**（USB 自動開始・既定アプリ化なし）、exported コンポーネント一覧と埋め込み SOURCE_SHA は INFO

`apk-facts.sh field`: package / versionName / debug 鍵署名 / network config に debug-overrides と user CA が無い（fieldTest は src/debug の network config を使わない）/ probe なし / USB attach filter なし（pre-b1 のみ注記）。

【ローカル確認】負例（fieldTest VariantPolicy の SERVER_SYNC_ALLOWED=true、app/src/main から FieldTestArming 参照、field ディレクトリだけ作成）で check-field-gate.sh が 3 件 FAIL を出すこと。

## 3. B1 統合後に有効化される検査の切替点

- **自動切替**: `app/src/fieldTest/kotlin/io/github/zawa356/romlogger/field/` または `core/src/main/kotlin/io/github/zawa356/romlogger/core/vehicle/field/` が存在した時点で stage=integrated。以後、B1 シンボル未検出・FieldTestActivity 不在・ランチャー不一致・USB attach filter 残存はすべて FAIL。artifact 名も `romlogger-field-test-apk-<SHA>` に切り替わり、emulator の FieldTestActivity UI 検査（バナー、アダプター確認→「OpenPort が見つかりません」、開始ボタン無効、force-stop 後も無効）が実行される（stage は field APK の manifest からも判定）。
- **B4 で固定**: B1 統合後、`android.yml` の `field-apk.env.FIELD_GATE_REQUIRE_B1` を `"1"` に変更する。ディレクトリ削除で pre-b1 に戻る抜け道を塞ぐ。

## 4. 承認済み SHA の再ビルド導線

- 通常: 対象ブランチ（`sprint/**`・`task/**`）への push / PR の run の `field-apk` が、その commit の artifact を作る。PR では PR head SHA をそのままビルドする（artifact 名の SHA = 実在 commit）。
- 手動: `android.yml` は既定ブランチ main に存在するので `workflow_dispatch` が使える。ただし **入力 `field_ref` と field job は dispatch 先ブランチ側の android.yml にあるものが使われる**（main の android.yml にはまだ無い）ので、dispatch の ref は本変更を含むブランチ（例 `sprint/s4b-field-preflight`）を指定する:
  ```
  gh api -X POST repos/zawa356/RomLogger_AndroidApp/actions/workflows/android.yml/dispatches \
    -f ref=sprint/s4b-field-preflight -f 'inputs[field_ref]=<40桁SHA>'
  ```
  `field_ref` を空にするとブランチ head をビルド。`field_ref` には本 B2 のスクリプトを含む commit を指定する（それ以前の commit には check-field-*.sh が無く失敗する）。build job は常にブランチ head を検査するので、古い `field_ref` の場合の通常テスト結果はその SHA の push/PR run を参照する。
- 同一 SHA でも run ごとに debug 鍵が異なるため、再ビルドした APK は以前の APK と署名・sha256 が一致しない（再現性は「同じ commit から同じ検査を通った」こと。バイト一致ではない）。

## 5. 固定テスト署名鍵（提案のみ。作成・登録はしていない）

目的: run 間で field APK を上書き更新可能にし、field 版のローカル記録を消さずに差し替える。正式リリース鍵とは別物の「field テスト鍵」。
1. オーナーが手元で専用 keystore を作成（例 `keytool -genkeypair -v -keystore romlogger-fieldtest.jks -alias fieldtest -keyalg RSA -keysize 3072 -validity 3650`）。パスワードはパスワードマネージャーに保存し、keystore をオフラインでバックアップ。
2. GitHub の **Environment**（例 `field-signing`、required reviewers = オーナー、deployment branches = `sprint/s4b-*` と main）に Secrets `FIELD_KEYSTORE_B64`・`FIELD_KEYSTORE_PASSWORD`・`FIELD_KEY_ALIAS`・`FIELD_KEY_PASSWORD` を登録。リポジトリ全体の Secret にはしない。
3. 署名は別 job（`environment: field-signing`、`if: github.event_name != 'pull_request'`、push/dispatch のみ）で、`field-apk` の未改変 artifact をダウンロードし、`apksigner sign` で再署名だけ行う。PR の非信頼コード（Gradle スクリプト含む）を secret のある job で実行しない（checkout も Gradle も走らせず、build-tools の apksigner のみ）。
4. 署名後 APK の証明書指紋を facts に出し、keystore・パスワードはログ・artifact に出さない（`::add-mask::`、一時ファイルは job 終了時に削除）。
5. 鍵の差し替え時は field 版のアンインストールが必要（データ消失）であることを facts に記載。

## 6. B1 への提案（`app/build.gradle.kts` は B1 所有のため未変更）

- `SOURCE_SHA` を `System.getenv("ROMLOGGER_SOURCE_SHA") ?: System.getenv("GITHUB_SHA") ?: "local"` にする。field job は `ROMLOGGER_SOURCE_SHA` に実ビルド commit を渡している。現状は GITHUB_SHA を使うため、**PR run では merge commit の SHA がバナーに出る**（push run では一致）。check-field-apk.sh の `field_source_sha` に一致/不一致を INFO 表示。

## 7. CI 結果

| head | run | build | emulator-smoke | field-apk | field-emulator-smoke |
|---|---|---|---|---|---|
| a43e7d1 | [50761355553](https://github.com/zawa356/RomLogger_AndroidApp/actions/runs/50761355553) | success | success | success | success |
| 4c3e540 | [50763666128](https://github.com/zawa356/RomLogger_AndroidApp/actions/runs/50763666128) | success | success | success | success |
| 8c740d2 | [50766386616](https://github.com/zawa356/RomLogger_AndroidApp/actions/runs/50766386616) | success | success | success | success |

【CI確認】4c3e540（stage=pre-b1）:
- artifact `romlogger-field-skeleton-apk-4c3e540d04986984e6c9559310714d6bd6b35c48`（B1 未統合のため skeleton 名。実車経路なし）
- field APK: `io.github.zawa356.romlogger.fieldtest` / `0.1.0-s1-fieldtest` / versionCode 1、sha256 `3e6fa252…d13469`、debug 鍵（CN=Android Debug、v2）、証明書 SHA-256 `19e5f326…6a29b6`（run ごとに変わる）、network config は system CA のみ（debug-overrides・user CA なし）、OpenPortProbeActivity なし、埋め込み SOURCE_SHA = built commit（push run）
- 分離検査: 通常 debug（16879 classes）・release（15775 classes）ともに `io/github/zawa356/romlogger/field/` 0 件・FieldTestActivity なし・package/versionName 正常。field 側の FieldTestActivity・ランチャー・USB attach filter は PENDING_B1（現状は main manifest の MainActivity がランチャーで USB attach filter あり）
- emulator（API 33）: 通常版 install→起動→run-as でマーカー書込み→field 版を共存 install→両パッケージ存在・マーカーと firstInstallTime 不変→通常版再起動・マーカー保持・両パッケージ crash なし = PASS。FieldTestActivity の UI 7 項目は NOT_RUN（pre-b1）。実車/USB は NOT_RUN
- 既存 build / emulator-smoke は従来どおり success（検査の変更なし）

4c3e540 の後、exported コンポーネント一覧の抽出（aapt2 の属性名表記に合わせる）と、facts の「vehicle_send_gate」欄に field gate ではなく既存 check-vehicle-gate.sh の結果を出すよう修正。【CI確認】8c740d2: artifact `romlogger-field-skeleton-apk-8c740d2b4a41a77c4d44d8110242de6731f48d2c`、sha256 `e4f707d0…13c7a3`、証明書 SHA-256 `c58d5a9a…81ee8eec`（4c3e540 の run と異なる = run 間で debug 鍵が変わることを実測）。exported: MainActivity、WorkManager の SystemJobService / DiagnosticsReceiver、ProfileInstallReceiver（後 3 つは AndroidX 既定、権限保護付き）。B1 統合後は MainActivity の exported/ランチャー除去を確認すること。

## 8. 残課題

- 物理端末へのインストール・実車・OpenPort は NOT RUN（本タスク範囲外、禁止）。
- `testFieldTestUnitTest` は回さない（fieldTest に compose テスト用 manifest がないため。field 論理は core 単体試験）。
- field 版の emulator smoke は通常版の MOCK 記録や lifecycle は再実行しない（既存 emulator-smoke が担当）。
