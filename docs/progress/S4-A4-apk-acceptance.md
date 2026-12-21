# S4-A4 APK・受入手順の準備（クラウド）

- 指示書: [2026-12-21_S4_cloud_preflight.md](../instructions/2026-12-21_S4_cloud_preflight.md) §3 S4-A4
- branch: `task/s4-a4-apk-acceptance`、基準 `sprint/s4-android-preflight` e437dd5
- 物理端末・ADB 実機・OpenPort・実車・Server には接続していない。CI（GitHub Actions、合成のみ）とエミュレーターだけ。
- 区別: 【CI確認】= CI ログで確認、【ソース確認】= コード/設定を読んで確認、【推測】。

## 1. release / debug の構成（【CI確認】run 50753155685、head d695b22 の `apk-facts`）

| 項目 | debug APK | release APK（未署名） | 備考 |
|---|---|---|---|
| applicationId | io.github.zawa356.romlogger | 同 | |
| versionCode / versionName | 1 / 0.1.0-s1 | 同 | 更新試験では同じ versionCode の `install -r`（ダウングレード扱いにならない） |
| minSdk / targetSdk / compileSdk | 26 / 35 / 36 | 同 | X10 は API 33 想定 |
| ABI | arm64-v8a, armeabi-v7a, x86, x86_64（依存ライブラリの native code） | 同 | どの ABI の端末にも入る。以前の CI 注記「no native code」は誤り |
| debuggable | true | **false** | |
| usesCleartextTraffic | 指定なし（network config に従う） | 同 | |
| network security config | base: system CA のみ・cleartext 禁止（127.0.0.1/localhost のみ許可）＋ `debug-overrides` で src="user" | base のみ。**debug-overrides なし・user CA なし** | release は resource path が短縮される（`res/8G.xml`）ので名前で解決して検査 |
| OpenPortProbeActivity（S3 bench probe） | あり（debug source set） | **なし** | |
| USB_DEVICE_ATTACHED filter | あり（0403:CC4D, 0403:6001） | 同 | 一致で起動するだけ。製品アプリは ECU を UNSUPPORTED のまま（アダプターに送信しない）【ソース確認】 |
| foregroundServiceType | connectedDevice\|location（0x18） | 同 | FGS 権限 CONNECTED_DEVICE / LOCATION 宣言あり |
| 署名 | v2、CN=Android Debug（CI runner の使い捨て debug 鍵） | **未署名**（apksigner: Missing META-INF/MANIFEST.MF） | 正式署名鍵はリポジトリにない。作成・変更していない |
| 実測 GNSS/IMU モード | 選択可（`deviceSensorModeAllowed = BuildConfig.DEBUG`） | 常に MOCK | 【ソース確認】 |
| 実車送信 | 経路なし（製品 AppGraph に SsmEcuSource/OpenPortSession の構築なし） | 同 | S4-A1 のゲート定数は未統合（下記 §2） |

debug の user CA 信頼が release に流れないことは、ソース側 `check-network-security-config.sh`（既存）と、APK 側 `apk-facts.sh`（今回）の二重で確認する。

## 2. 追加・変更したもの

| ファイル | 内容 |
|---|---|
| `docs/testing/scripts/apk-facts.sh`（新規） | APK ごとに head・sha256・署名種別（debug/unsigned/その他）・証明書 SHA-256・debuggable・usesCleartextTraffic・network config（debug-overrides/user CA/system CA/base cleartext）・probe Activity・FGS 種別・ABI を出力し、方針違反で失敗（release が debuggable、user CA、probe 同梱、未署名/debug 以外の署名、等） |
| `docs/testing/scripts/check-vehicle-gate.sh`（新規） | ソースの軽い確認: 製品アプリにアダプター経路（SsmEcuSource/OpenPortSession/AllowlistedSsmTransport の構築）がない、probe は debug からだけ起動、実測モードは debug 限定、ゲート定数（`VEHICLE_GATE_REGEX`）があれば `false` 固定。**S4-A1 のゲート名は未確定のため、未検出は警告のみ**。A1 が製品経路をゲートの後ろに配線した場合は `ALLOW_ADAPTER_PATH_FILES` にファイルを列挙し、その場合はゲート定数 false の検出を必須にする |
| `docs/testing/scripts/adb-lifecycle.sh`、`adb-ui-lib.sh`（新規） | emulator 限定（serial `emulator-NNNN` と `ro.kernel.qemu`/`ro.boot.qemu`=1 を確認、それ以外は拒否）。旧版→候補の `install -r` 更新（firstInstallTime 維持で in-place を確認）、DB（records/runs/segments 件数）と設定（GNSS 送信 OFF）の保持、機内モードでの MOCK 記録、記録中の force-stop → 再起動で記録が残る、ペアリング画面（端末登録・ペアリングコード欄）の表示。送信は一切しない。DB/prefs のコピーは artifact に入れない |
| `.github/workflows/android.yml` | build: ゲート確認、`assembleRelease`（未署名）、6c20fa0 の baseline debug APK を**同一 job**で組み立て（同じ使い捨て鍵）、APK facts を step summary と artifact（`apk-facts.md`、`apk-facts-*.tsv`）に集約、同一鍵の確認、未署名 release APK を別 artifact。emulator-smoke: AVD を 1280x720 @160dpi の横長（X10 相当。**X10 の実パネルは未確認**）、既存 adb-smoke の後に lifecycle を実行 |
| `docs/testing/s4-field-acceptance.md`（新規） | 後半（S4-B）実車受入手順。**手順の作成のみ、全項目 NOT RUN** |

`adb-smoke.sh` は変更していない（#39 対応の安定性を崩さないため。UI ヘルパーは `adb-ui-lib.sh` に複製。P3: 将来まとめてもよい）。`app/build.gradle.kts`・AndroidManifest・network security config は変更していない（確認のみ）。

## 3. CI 結果（d695b22、run [50753155685](https://github.com/zawa356/RomLogger_AndroidApp/actions/runs/50753155685)）

- build: PASS（ネットワーク設定ガード、ゲート確認、core/app unit、lint、assembleDebug、assembleRelease、baseline、APK facts の方針チェック 3 本とも PASS）
- debug APK sha256 `a969c5249776c98b1ceb95d63ad121c6e20958fe260a7c79e68b42b36be3a1d5`（証明書 SHA-256 `164ca8f2…cbd2f`、この run 限りの debug 鍵）
- release（未署名）sha256 `ba2dad3f4266096c2ad7c5a5ef1f4a2342b83a7f5a01457889960181b646987b`
- baseline（6c20fa0）debug APK は候補と**バイト単位で同一**（基準からアプリのコード変更がないため。ビルドは再現可能）。したがって今回の更新試験は「`install -r` の経路と DB/設定保持」の確認で、スキーマ移行は通っていない。統合ブランチ（A1〜A3 の変更入り）で同じ試験が移行を含む形になる。同一の場合は facts と lifecycle に注記が出るようにした
- emulator-smoke（API 33、1280x720 @160dpi）: PASS
  - adb-smoke: install・launch（権限ダイアログ 2 件拒否）・MOCK 開始・メーター・SYNTHETIC・FGS・spool DB・回転・バックグラウンド・権限付与/剥奪後の再起動・停止・クラッシュなし すべて PASS、resend NOT RUN（Server なし）
  - lifecycle: baseline 導入、GNSS 送信 OFF（UI）、MOCK 10 秒記録（records 502、runs 1）、`install -r` 更新（firstInstallTime 維持）、更新後の起動、GNSS OFF の UI/ファイル保持、DB 件数一致（502=502、runs 1=1、user_version 2）、機内モードでの記録（502→1007）、記録中 force-stop 後の再起動（1007→1283、再起動後の状態は「未開始」= INFO、再開方針は S4-A2）、ペアリング画面表示、クラッシュなし すべて PASS
- #39: 今回の run では launch PASS（再発なし）。adb-smoke.sh の修正は不要と判断し、触っていない

## 4. 判断事項・残課題

- 【統合時】S4-A1 のゲート定数名を `check-vehicle-gate.sh` の `VEHICLE_GATE_REGEX` 既定値に合わせる（またはワークフローで env 指定）。A1 が製品 AppGraph に実車経路を（ゲートの後ろで）配線するなら `ALLOW_ADAPTER_PATH_FILES` を設定する。
- 【統合時】`UPGRADE_BASELINE_SHA`（6c20fa0）は main の S4 発行時点。統合ブランチでは候補との差が出るので移行試験として意味を持つ。
- CI debug 鍵は run ごとに異なり、別 run の APK 同士は更新できない（apk-facts の注記・手順書 §3.9 に明記）。実機での同一署名更新は Lab で同じ鍵の 2 版を作る必要がある（NOT RUN）。
- X10 の実解像度・密度は未確認。エミュレーターの 1280x720 @160dpi は仮置き（P-5 で実測して見直す）。
- 正式署名・正式 Release・実機更新: NOT RUN（禁止事項）。
