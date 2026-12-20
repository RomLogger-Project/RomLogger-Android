# Sprint 1 共通契約（T00）

基準: Android main `65e837faaa62946f8936f1fe42bc2b532c58938f` / Server main `b9f97cd86119f7ddfea97e390b7f7342d09799a5`（2026-12-19 15:20Z 確認、着手時から変化なし）。
指示書: [2026-12-20_S1_overnight.md](../instructions/2026-12-20_S1_overnight.md)。変更要請は統括（このスレッド）に集約する。

## 1. ビルド構成と理由

| 項目 | 値 | 理由 |
|---|---|---|
| モジュール | `:core`（純Kotlin/JVM）＋`:app`（Android） | クラウド開発環境は Android SDK・Google Maven（dl.google.com）に到達できない。ロジック（記録・送信・定義・設定・遠隔操作・SSM組立）を `:core` に置き、SDKなしでローカル試験できるようにした。`:app` は ANDROID_HOME がある場合（CI）のみ include。指示書の「単一app基本」からの逸脱はこの1点のみ。 |
| Gradle | 8.14.3（wrapper） | ローカル配備版と一致、AGP 8.13 対応 |
| AGP | 8.13.0 | AGP 9.x（2026時点最新）は組込みKotlin等の移行が大きく、SDKなし環境で検証できないため実績のある8系最終版を採用。翌スプリントで9系移行を検討（P3）。 |
| Kotlin | 2.2.20（JVM target 17） | AGP 8.13 と互換 |
| compileSdk / targetSdk / minSdk | 36 / 35 / 26 | minSdk は X10 未確認のため暫定（Android 8.0: 通知チャネル・FGS・java.time）。ABI: 自前のネイティブコードはないが、依存ライブラリ（Compose 系）由来の .so が arm64-v8a・armeabi-v7a・x86・x86_64 で同梱される（CI badging で確認）。 |
| 主要依存 | Compose BOM 2025.09.00, activity-compose 1.10.1, core-ktx 1.16.0, lifecycle 2.9.2, WorkManager 2.10.1, OkHttp 4.12.0, kotlinx-serialization 1.9.0, coroutines 1.10.2 | すべて Apache-2.0。試験のみ: JUnit4 (EPL-1.0), Robolectric 4.16 (MIT), sqlite-jdbc 3.46.1.3 (Apache-2.0), mockwebserver |
| DB | プラットフォーム SQLite（`SqlDriver` 抽象） | Room は KSP/Google Maven 依存で `:core` から試験できないため不採用。SQLは `:core` の `SqliteSpool` に集約、Android 側は `AndroidSqlDriver`（android.database.sqlite）、試験は `JdbcSqlDriver`（sqlite-jdbc）。 |

## 2. パッケージと所有

`io.github.zawa356.romlogger.core.*`（:core）

| パッケージ | 所有 | 内容 |
|---|---|---|
| model, util, db, acquisition(型), spool(interface), sync(DTO, AgentApi), config(AppSettings, TokenStore), vehicle(VehicleTransport) | T00/統括 | 共通契約。変更は統括経由 |
| spool(impl), acquisition(impl: SessionManager, Mock sources) | T02 | |
| sync(impl: OkHttpAgentApi, SyncEngine, StatusReporter) | T03 | |
| definitions, config(profile/preset/validation) | T07 | |
| remote | T08 | |
| vehicle(impl) | T09 | |

`io.github.zawa356.romlogger.*`（:app）: `data`(AndroidSqlDriver/T00)、`sensors`(T04)、`ui`(T05)、`service`・`usb`・`sync`(WorkManager)(T06)。`AppGraph.kt`・`AndroidManifest.xml`・Gradle ファイルは統括のみ編集（各タスクは PR 本文で変更依頼）。

## 3. データ規約

- 時刻: epoch ms (UTC)。wire 変換は `rfc3339()`（ミリ秒必須）。ID: 小文字 UUIDv4。
- `ChannelKind` ECU/GNSS/IMU/AGENT と `Provenance` MEASURED/SYNTHETIC は取得源が設定し、以後不変。UI・DB・送信のすべてで保持。
- sequence は run 全体で全 channel・全 kind 共通の単調増加（再起動時は新 run）。
- 欠測は値要素を省略し、必要に応じ `values_missing` event。0/直近値で補完しない。`ParamValue` は非有限値を拒否。
- `SyncEligibility`: 書込時に確定。Server wire v1（b9f97cd）は observation の source_kind が `ecu|synthetic` のみで GNSS/IMU 未規定、Server モデルは `extra="forbid"`。よって **ECU channel のみ SENDABLE**（MEASURED→`ecu`、SYNTHETIC→`synthetic`）。GNSS/IMU は `LOCAL_ONLY`（ローカル保持、Server Issue候補: #78/#79 統合後に対応）。event/gap は `agent`。
- プロファイル: 計測プロファイル（取得項目・周期）と表示プリセット（Standard/Engine/Driving/Logger）は独立。計測プロファイル変更は新しい不変 `ProfileRevision` と新 segment。Server segment は1 profile に固定（SEGMENT_PROFILE_CONFLICT）。
- 送信 profile 定義（PUT profile-revisions）は ECU channel のパラメーターのみを含める。

## 4. Server 契約の照合結果（b9f97cd）

- 実装: `product_v1/api.py` に v1 の全 endpoint（profile-revisions PUT, capability-snapshots PUT, telemetry/batches POST, status POST, telemetry/recent GET, reconcile POST, commands/claim POST, commands/{id}/report POST）が存在。Pydantic `extra="forbid"`。
- 上限: profile parameters ≤200、values ≤200/record、本文 512KiB（batches）。Agent 初期値は 128 records / 256KiB。
- commands: Server が配送するのは `suspend_ai_changes` のみ（`DELIVERABLE_ACTIONS`）、claim は `ROMLOGGER_ENABLE_COMMAND_CLAIM=true` 時のみ。OpenAPI 列挙の `apply_measurement_plan` 等は Server 未配送。→ Android の遠隔プロファイル適用は **模擬のみ**（T08）。表示プリセットの遠隔更新は契約なし（模擬のみ）。
- 未統合 PR #78/#79（GNSS/IMU）・#80 は仕様として扱わない。

## 5. 追補（並列開始前に凍結）

- `StandardParameters`: mock ECU・プリセット・GNSS/IMU の共通パラメーターID。ECU側IDはプロジェクト内の名前で RomRaider 定義IDではない（実定義IDとの対応は後続）。
- `Spool.run()`、`nextBatchCandidates(max, preferNewest, deviceId, vehicleId)`: 送信は run の割当（device/vehicle）が現在設定と一致する run のみ。未割当 run は保持（利用者確認待ち）。
- `MeasurementSession`/`SourceBinding`/`LoggerControl`（acquisition）、`SyncRunner`/`SyncStatus`/`SyncPhase`（sync）、`SettingsRepository`（config）。
- `AppGraph` の interface 型メンバーは統合時に統括が実装へ差し替える。各タスクは AppGraph・Manifest・Gradle を編集しない。
- Manifest に `CHANGE_NETWORK_STATE`（API 34+ connectedDevice FGS の前提条件）を追加。
