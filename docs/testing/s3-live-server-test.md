# S3 使い捨て実 Server 結合試験と CI/Lab の差

作成: 2026-12-20（Sprint 3 / S3-D）。根拠: `docs/instructions/2026-12-20_S3_hardware_parallel.md` §2・§3 S3-D。

`core` の `LiveServerSensorContractTest` を、手元で起動した**使い捨ての** RomRaiderServer（product_v1）に対して実行する手順です。合成値のみ（座標は 0°N 0°E 付近の海上）。本番 Server・VPS・実端末には接続しません。

## 1. 何を確認する試験か

- mock ECU＋合成 GNSS/IMU＋「実測扱い」の fake GNSS/IMU → `SessionManager` → `SqliteSpool`（ファイル）→ オフライン 3 回試行（ACK 0）→ プロセス再起動 → `SyncEngine` → 実 Server → 全件 ACK。
- `GET /api/agent/v1/telemetry/recent` で、Server が保存した `sensor_kind`/`source_kind` の組（ecu/gnss/imu × synthetic、gnss/imu × device_sensor）を確認。
- 環境変数 `ROMLOGGER_LIVE_SERVER_URL` / `_TOKEN` / `_DEVICE_ID` / `_VEHICLE_ID` が無い時は **skip**（CI では常に skip）。skip 理由は試験結果 XML に `SKIP: ...` として出ます。

## 2. スクリプト

| スクリプト | 役割 |
|---|---|
| `docs/testing/scripts/live-server-up.sh [SERVER_SHA]` | 指定 SHA（既定 `origin/main`）を一時ディレクトリへ detached worktree で展開し、venv、使い捨て PostgreSQL role/DB（`rl_live_<乱数>`）、migration、Server 同梱 CLI `product_v1.admin` による合成車両・端末・**実行時生成の乱数 token** を作り、uvicorn を `127.0.0.1` で起動する。`env.sh`（権限 600）に export を書く |
| `docs/testing/scripts/live-server-down.sh <state-dir>` | up が state ディレクトリに記録したもの（uvicorn の pid、`rl_live_*` の DB と role、worktree、state ディレクトリ）だけを削除する。名前が `rl_live_` で始まらない DB/role は削除を拒否する |

前提: PostgreSQL（16 で確認）が起動済みで、CREATE ROLE/DATABASE できる管理者で psql を実行できること。既定はローカル socket の peer 認証（root なら `runuser -u postgres -- psql`、それ以外は `sudo -u postgres psql`）。別の方法は `LIVE_PSQL_ADMIN` で psql コマンド全体を指定します。ポートは `LIVE_SERVER_PORT`（既定 18080）、`LIVE_PG_PORT`（既定 5432）。

token・DB パスワードは state ディレクトリ内だけにあり、標準出力には出しません。ログや PR に貼らないでください。

## 3. クラウドコンテナでの実行

```bash
git -C /path/to/RomRaiderServer fetch -q origin main
pg_ctlcluster 16 main start            # コンテナ内の使い捨てクラスタ（未起動なら）
LIVE_SERVER_REPO=/path/to/RomRaiderServer bash docs/testing/scripts/live-server-up.sh origin/main
source /tmp/romlogger-live.XXXXXX/env.sh     # up が表示したパス
./gradlew :core:test --tests '*LiveServer*'
bash docs/testing/scripts/live-server-down.sh /tmp/romlogger-live.XXXXXX
```

結果は `core/build/test-results/test/TEST-*LiveServerSensorContractTest.xml` の `tests/skipped/failures` と、標準出力の `LIVE recent sensor_kind/source_kind pairs: ...` 行で記録します。**skipped=1 は未実施（NOT RUN）であり PASS ではありません。**

### 実行記録

| 日付 | Android HEAD | Server SHA | 結果 |
|---|---|---|---|
| 2026-12-20 | `task/s3-d-live-server-test`（base `2e5311b`） | `a38ec19`（main、#78 GNSS/IMU wire を含む） | PASS（tests=1, skipped=0, failures=0）。組: (ecu,synthetic)(gnss,synthetic)(imu,synthetic)(gnss,device_sensor)(imu,device_sensor)、local 117 件全 ACK。up→試験→down を 2 回実施し、down 後に `rl_live_*` role/DB・worktree・uvicorn が残らないことを確認 |

### S11: 計測可能項目の同期から AI の計測変更まで

`LiveCapabilitySyncE2ETest` は同じ使い捨て Server で、Server が空の状態から「アプリの同期 → 一覧 → 変更依頼 → 同じ記録内の切替 → 依頼した全項目の観測」を確認します。試験側からは Snapshot を登録しません。

```bash
LIVE_SIMULATED_PLAN_DELIVERY=1 LIVE_SERVER_REPO=/path/to/RomRaiderServer bash docs/testing/scripts/live-server-up.sh origin/main
source /tmp/romlogger-live.XXXXXX/env.sh
ROMLOGGER_LIVE_CONTRACT=m3 ./gradlew :core:test --tests '*LiveCapability*'
```

`$ROMLOGGER_LIVE_MEASURE_CMD list|request|status` は、AI 用 MCP ツール（`list_plannable_parameters` / `apply_measurement_plan` / `get_plan_status`）と同じ Server 関数を呼びます（`docs/testing/scripts/live-measurement.py`）。実際のアプリでの同じ流れは、CI の `product-emulator-smoke` が `docs/testing/scripts/adb-capability-e2e.sh` で確認します（HTTPS、ペアリング登録を含む）。

## 4. Ubuntu Lab での実行

- 手順は §3 と同じ。Server は `~/git/` 配下などに clone し `LIVE_SERVER_REPO` で指定します。PostgreSQL は Lab 内のローカル（loopback/socket）だけを使い、Docker のポート公開や LAN 公開はしません（Docker 未導入でも可）。
- `sudo` にパスワードが要る場合は対話で入力するか、`LIVE_PSQL_ADMIN` で手元の管理方法を指定します。秘密をスクリプトや Git に書かないでください。
- 正式試験は CI と同じ **JDK 17** で行います（§5）。`JAVA_HOME` を明示して `./gradlew --version` で JVM を確認してから実行します。
- 実端末から使い捨て Server へ送る試験（`adb reverse` 経由）は `docs/testing/s2-local-lab.md` §2.2 を参照。端末側 URL は `http://127.0.0.1:<port>` のみ（network security config が平文を許すのは loopback のみ）。

## 5. CI と Lab（とクラウド）の差

| 項目 | CI（`.github/workflows/android.yml`） | Ubuntu Lab | クラウドコンテナ |
|---|---|---|---|
| JDK | Temurin 17（`actions/setup-java`） | 正式試験は JDK 17。JDK 21 が併存してよいが、`JAVA_HOME` で 17 を明示 | 2026-12-20 時点は JDK 21（Gradle の `jvmTarget`/`sourceCompatibility` は 17 固定なので出力 bytecode は同じ。ただし実行時差の最終判定は JDK 17 で行う） |
| Android SDK / adb | runner 同梱 SDK、emulator job は sdkmanager で導入 | 公式 SDK（`~/Android/Sdk`）同梱の platform-tools の `adb` を PATH 先頭に。apt 版 adb と混在させない（`which -a adb`、`adb version`） | SDK・adb なし（`:core:test` のみ） |
| 実 Server 結合試験 | core は常に skip（環境変数を設定しない）。`product-emulator-smoke` だけは runner 内の使い捨て Server とアプリを結合（S11） | 任意。§4 | 任意。§3 |
| 実機 / emulator | API 33 emulator smoke（KVM 無しなら NOT RUN） | 実機（ユーザー許可後）。emulator は導入しない | なし |
| debug 署名 | runner ごとの使い捨て鍵 | Lab の既存 debug 鍵を再利用。CI APK と署名が違えば上書き失敗するので、アンインストールせず報告 | — |
| ネットワーク | 公開 runner。自宅 LAN・実車・秘密に接続しない | 家庭内 LAN のみ。ADB サーバー/端末ポートを外部公開しない | 外部はプロキシ経由。loopback のみ使用 |

## 6. ADB 再接続手順（Lab）

具体的な IP・ポート・ペアリング情報はこの文書に書きません（Lab の `~/lab-notes` 側で管理し、GitHub に出さない）。

1. 指示書 §2 のとおり、**Lab の既存再接続スクリプト**（mDNS で対象端末の接続先を解決 → 既存ペアリングキーで `adb connect`）を使う。無線デバッグの接続ポートは端末の再起動・Wi-Fi 再接続で変わるので、固定値を前提にしない。IP は DHCP 予約を推奨。
2. 接続後は `adb devices -l` で対象を確認し、以後のコマンドは常に `adb -s <serial>`（または `ANDROID_SERIAL`）で対象を明示する。LAN 全体の探索や対象外機器への接続はしない。
3. `unauthorized`/ペアリング失効など、端末画面での操作が要る場合だけユーザーに依頼する（`docs/testing/s2-local-lab.md` §3.1 の `adb pair` 手順、§5 の切り分け表）。
4. Android 9 端末（TCP ADB）の初期接続と終了は `docs/testing/s2-local-lab.md` §3.2。
5. ADB/実機は一度に一担当だけ（Lab の共有ロック）。`adb kill-server` は他の担当の接続も切るので、ロックを持っている時だけ行う。

## 7. 実機から Lab の HTTPS Server へ接続する（debug 限定の私設 CA 信頼）

方針（2026-12-20 ユーザー採用、PR #35 の ChatGPT 技術判断）: Android 標準の Network Security Configuration `debug-overrides` で、検証端末に**利用者が明示的にインストールした CA（`src="user"`）を debug ビルドのみ**追加で信頼する。#27（端末ペアリング登録）の P-E もこの設定を共用する。

- 設定: `app/src/debug/res/xml/network_security_config.xml`（main と同一＋`debug-overrides`、`overridePins="false"`）。release は `app/src/main/res/xml/network_security_config.xml`（system CA のみ、cleartext は loopback 以外禁止）のままで、debug 側のファイルを含まない。`debug-overrides` は `android:debuggable=true` のときだけ有効。
- CI ガード: `docs/testing/scripts/check-network-security-config.sh`（main に user CA・debug-overrides がないこと、debug が main と debug-overrides 以外で一致すること）。
- 注意: debug では端末にある**すべての**ユーザー追加 CA を信頼する。Lab 専用 APK・検証端末・合成データに限る。TrustAll、緩い HostnameVerifier、製品版への例外、CA 秘密鍵のコミットは禁止。リポジトリに CA を入れない。

### CA の導入と削除（Lab、利用者の明示許可の範囲で）
1. Lab の CA 証明書（公開鍵側のみ。例: Caddy `tls internal` のルート証明書）の SHA-256 指紋を Lab 上で記録する: `openssl x509 -in root.crt -noout -fingerprint -sha256`。指紋は ~/lab-notes に残し、GitHub には書かない。
2. 端末へ転送し（`adb -s <端末> push root.crt /sdcard/Download/`）、端末の「設定 → セキュリティ → 暗号化と認証情報 → 証明書のインストール → CA 証明書」から利用者が手動でインストールする（Android 11 以降はアプリや adb から無操作でインストールできない）。
3. 端末の「信頼できる認証情報 → ユーザー」で指紋（または発行者名と有効期限）が 1. と一致することを確認する。
4. 試験後は同じ画面から当該 CA を削除し、削除したことを ~/lab-notes に記録する。

### 最小受入条件
| # | 条件 | 期待 |
| --- | --- | --- |
| N-1 | debug・CA 未導入で Lab HTTPS | 拒否（同期: 再試行待ち、Server 到達 0） |
| N-2 | debug・CA 導入後、正しいホスト名で登録・送信 | 成功・ACK |
| N-3 | debug・CA 導入後、証明書と異なるホスト名 | 拒否 |
| N-4 | release 相当（非 debuggable）・CA 導入済みで Lab HTTPS | 拒否 |
| N-5 | release 相当で公開 CA の正常な HTTPS | 成功 |

release 相当の確認は、debug 鍵で署名した release ビルド（`isDebuggable=false`）を Lab 内だけで使う。既存アプリと署名が異なり上書きできない場合はアンインストールせず報告する。
