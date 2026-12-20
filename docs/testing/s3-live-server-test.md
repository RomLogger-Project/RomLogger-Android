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
| 実 Server 結合試験 | 常に skip（環境変数を設定しない） | 任意。§4 | 任意。§3 |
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

## 7. Lab の隔離 HTTPS Server を実機から使う（debug 専用 CA）

Lab の Caddy `tls internal` などローカル CA の証明書を、**debug ビルドだけ**が追加で信頼するための仕組みです（S3-C 所見 1 の未コミット overlay を正式化したもの）。

使い方（Lab のみ）:

1. Lab の CA 証明書（公開鍵側の PEM。秘密鍵は不要で、含まれていればビルドを止めます）を、リポジトリの外の Lab 内パスに置く。例: `~/lab-notes/ca/lab-ca.pem`。
2. Lab の `~/.gradle/gradle.properties` に絶対パスで書く（またはビルド時に `-P` で渡す）。
   ```properties
   romlogger.debugExtraCa=/home/<user>/lab-notes/ca/lab-ca.pem
   ```
   ```bash
   ./gradlew :app:assembleDebug -Promlogger.debugExtraCa=/abs/path/lab-ca.pem
   ```
3. 端末の URL はサーバー証明書の SAN と一致するホスト名/IP で `https://` を指定する（ホスト名検証はそのまま有効）。

動作:

- プロパティがあると、debug variant だけに生成 res（`raw/lab_ca.pem` と `xml/network_security_config_lab.xml`）が追加され、`src/debug/AndroidManifest.xml` がその設定を指す。生成される設定は main の `network_security_config.xml` に `<debug-overrides><trust-anchors><certificates src="@raw/lab_ca"/></trust-anchors></debug-overrides>` を足しただけ。平文の許可範囲（loopback のみ）、system CA、ホスト名検証、認証は変わらない。`debug-overrides` は Android が debuggable なアプリでしか使わない。
- プロパティが無ければ（CI と通常のビルド）debug も main と同じ設定（system CA のみ）で、`lab_ca` を参照しない。
- PEM の検査: 絶対パス・ファイルの存在・`-----BEGIN CERTIFICATE-----` を含むこと・秘密鍵を含まないこと。満たさなければビルドが失敗する。
- release は影響を受けない（生成 res は debug variant にだけ登録、release の manifest は `src/debug` を含まない）。CI の「Lab CA property wiring」ステップが、使い捨て CA で debug だけに入り release に入らないことを毎回確認する。

守ること:

- CA をリポジトリに入れない（`*.pem` と旧 overlay の `app/src/debug/res/raw/`、`app/src/debug/res/xml/network_security_config.xml` は `.gitignore` 済み）。CA の指紋やサーバーの内部 IP も GitHub に書かない。
- 端末のトラストストア（ユーザー証明書のインストール）は変更しない。
- プロパティ付きでビルドした APK は Lab 専用。配布や CI 成果物との取り違えに注意する（APK hash を記録して区別する）。
