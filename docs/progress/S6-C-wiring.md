# S6-C 共通記録/通信/遠隔変更の製品配線（daily 候補）

指示書: `docs/instructions/2026-12-21_S6_product_logger_overnight.md` §1 S6-C / 契約: `docs/progress/S6-contract.md`。
branch `task/s6-c-wiring`（基点 `sprint/s6-product-logger` a8afb5c、`task/s6-b-catalog` 6e3709b を merge）。実機・実車・本番 Server には接続していない。

## 実装

| 範囲 | 内容 |
| --- | --- |
| build type `daily` | `app/build.gradle.kts`: `.daily` / `-daily` / `initWith(debug)` / `matchingFallbacks debug` / `BuildConfig.DAILY_VEHICLE=true`（既定 false、FIELD_VEHICLE_TEST は false のまま）。名称「RomLogger 日常候補」（`src/daily/res`）。launcher は通常 MainActivity（main manifest の sensorLandscape、USB attach filter）。`src/debug`（OpenPortProbe）は含まない。debug/release/fieldTest は不変 |
| VariantPolicy (daily) | SERVER_SYNC/USB_AUTO_START/FIELD_VEHICLE_PATH/REMOTE_TEST_SESSION/REMOTE_CONTRACT_M3 = true。根拠は同ファイル KDoc: Server は所有者の登録後のみ、USB 自動開始は利用者スイッチが既定 OFF（`RuntimePrefs(defaultUsbAutoStart=false)`）＋安全確認が必要、遠隔は所有者の端末上セッション内のみ（Server から有効化不可） |
| core `vehicle/daily/` | `DailySafetyAcknowledgement`（版付き・永続、保存失敗は未確認扱い）、`DailyVehicleAccess`（run 毎の認可。手動開始、または USB 自動開始/プロセス再起動は自動開始 ON＋確認済みのときのみ）、`DailyRunAuthorization`（初回 open＋連続再接続 3 回 2/5/10 s、60 s 安定で連続数リセット、run 当たり 10 回の絶対上限、遠隔切替はリンクが読取中のときだけ有効化される単回チケット、旧リンクの再接続は世代で拒否、停止/取外し/run 終了/新 run で失効）、`DailyVehicleTransportFactory`（認可→1 リンク semaphore→USB→identify→`FieldVehicleLimits.isAcceptedFirmware`＋run 初回と同一 FW→`openSsmTransportForVehicle`（pin16 11.0〜15.5 V）→`AllowlistedSsmTransport`。FW/電圧/認可/受け渡しは最終拒否、USB/タイムアウトは予算内で再試行） |
| 認可 interface 化 | `OpenPortTransport.kt` に `VehicleOpenAuthorization { val isRevoked }`。`FieldVehicleAuthorization` が実装、`openSsmTransportForVehicle` と Transport が interface を受ける。field の文言・挙動・テストは不変（FieldVehicleTestTest 20 件 PASS） |
| SsmEcuSource | 後方互換の追加のみ: `rebindAfterInit`（init 応答で ECU 固有項目を束縛、0 件/上限超過は再接続せず ERROR）、`SsmEcuSourceConfig.reconnectDelaysMs`（空=従来の固定遅延）。既存呼出し・テスト不変 |
| app/src/daily | `DailyVehicleFeature`（VehicleFeature 実装）、`DailyCatalogBridge`（S6-B の DefinitionCatalogStore/SyntheticSsmEcu/KLineCapacity を使う唯一の箇所）、`PrefsSafetyAckStore`。定義は `filesDir/definitions`（`DirectoryDefinitionFiles`、temp+fsync+rename）、取込は SAF/ContentResolver で 8 MiB 上限。合成定義は同梱リソース（synthetic 表示）。OPENPORT=MEASURED、SYNTHETIC_SSM=SYNTHETIC（K-line 時間モデル付き、allowlist 経由）。OPENPORT では合成定義を、SYNTHETIC_SSM では所有者定義を拒否（合成アドレスで実 ECU を読まない） |
| 通常開始経路 | MainActivity 開始 → ServiceLoggerControl → MeasurementService（開始契機 MANUAL/USB_ATTACH/PROCESS_RESTART を `AppGraph.runStartTrigger` に設定）→ `activeProfileRevision()`（指紋=`vehicle.definitionFingerprint()`、語彙=`vehicle.catalog()`、daily は `BuiltInProfiles.PRODUCT` のみ・範囲外の保存値は vehicle_basic）→ `sourcesFor()`（ECU=`vehicle.ecuBindings`、GNSS/IMU=端末実測）。`VehicleStartRefused` は開始中止＋通知（`REFUSED_NOTIFICATION_ID`）＋`VehicleUi.message`、合成への黙った代替なし |
| 遠隔 M3 | `RemotePlanRuntime` の translator/revisions が `AppGraph.productVocabulary`（daily=カタログ語彙、他=StandardParameterCatalog）、bindings は `sourcesFor(remoteSwitch=true)` → `ecuBindings(remoteSwitch=true)`。所有者セッション必須（measuredSourcesBound=true）、ローカル停止優先、拒否時は旧プロファイルで記録継続（SessionProfileSwitcher） |
| 取外し/終了 | `usbAttach.state` が NONE へ遷移 → `vehicle.onUsbDetached()`（認可失効→ECU 停止、GNSS/IMU は継続）。stop/起動失敗/onDestroy → `onRunEnded()`。ECU ERROR は `linkLine`/message のみで session は止めない（GNSS/IMU の失敗と混同しない） |
| daily 既定 | USB 自動開始 OFF、GNSS 送信 OFF（既存 GnssUploadGate、明示 ON）、遠隔 OFF（所有者セッションまで）。未ACK 保持の既存機構は変更なし |
| gate | `check-field-gate.sh`: field API を app/src/daily(+testDaily) からも許可、VariantPolicy 3 件（daily=true×5）、`DAILY_VEHICLE` 既定 false/true 1 回、daily の RuntimePrefs 既定 OFF を検査、OpenPortProbe/openForSyntheticTest 禁止を daily にも適用。既存検査はすべて維持。`check-vehicle-gate.sh` は無変更で PASS（app/src/main に adapter 経路なし） |
| CI | `android.yml` build job に `:app:lintDaily :app:assembleDaily` を 1 step 追加（最小）。daily APK の upload / facts / emulator smoke は未追加（統括 S6-D） |

## 契約変更（追加のみ）

- `VehicleFeature.onStartRefused(message: String) {}`（既定 no-op）: 開始前の拒否（定義なし・プリセット不一致）を UI message に出すため。

## 測定（合成、コンテナ JVM、`DailySyntheticE2ETest` / `LiveDailyProductE2ETest`）

| 項目 | 結果 |
| --- | --- |
| 承認（lease claim）→新 segment 初レコード: 12→4 項目 | 103 ms / 63 ms（2 回の実行） |
| 同: 4→8 項目 | 43 ms / 36 ms |
| 製品プリセット vehicle_engine_state（7 項目、ECU 固有 knock は init 後束縛）開始→初レコード | 243 ms、実効 2.00 Hz（要求 2 Hz、K-line 時間モデル付き SyntheticSsmEcu） |
| 目標 ≤10 s | 達成（合成・fake Server。実 Server/実回線/実 ECU の遅延は含まない） |

遅延は fake command Server（in-process）で、2 s ポーリング間隔は含まない（実運用ではポーリング待ち最大 2 s が加わる）。

## テスト

| テスト | 結果 |
| --- | --- |
| `DailyVehicleAccessTest`（16） | PASS: 版付き確認/保存失敗、自動開始条件、失効、allowlist、pin16 窓、FW 不一致、再接続 3 回+backoff→ERROR（以後 open なし）、USB 失敗の予算内再試行、無応答 ECU、run 上限 10、切替チケット、2 リンク禁止、init 後束縛 |
| `DailySyntheticE2ETest`（3） | PASS: 12 項目合成→spool→通信断（未ACK保持）→復帰 ACK／遠隔: 連続適用・未知項目・期限切れ・読取不能リンクでの拒否（旧プロファイル継続）・切替中の停止（リンク残らず）・2 リンク同時なし／S6-B カタログ+製品プリセット+SyntheticSsmEcu→ACK |
| `LiveDailyProductE2ETest`（隔離実 Server） | PASS 1 回: RomRaiderServer main 98c9f87（#147 merge）、PG16 使い捨て DB、合成 device、vehicle_boost 6 項目 → 21 records 全 ACK、Server recent に保存。env 未設定時は skip |
| 既存 live（同じ隔離 Server、参考） | `LiveServerSyncE2ETest` FAIL（GNSS/IMU が PENDING 44 件。本 branch は core sync/spool 無変更のため既存 test と Server main の差と推定、未調査）、`LiveM3ContractE2ETest`/`LiveRemotePlanLatencyE2ETest` FAIL（Server の measurement CLI 呼び出しが失敗、環境/CLI 差と推定、未調査） |
| `:core:test` 全体 | 最終報告参照 |
| app（Robolectric/lint/assemble daily） | CI のみ（最終報告の run 参照）。daily 用 app unit test は未作成 |

## NOT RUN / 残り

- 実機（X10 Android 13）、実 OpenPort、実車、CarPlay/ACC、実 GNSS 送信: NOT RUN。
- daily APK の emulator smoke・artifact 化・apk-facts: 統括（S6-D）。
- UI（S6-A）への依頼: プロファイル選択肢を daily では `BuiltInProfiles.PRODUCT_IDS` に、遠隔試験トグルの可否を `RemoteCommandPolicy.REMOTE_TEST_SESSION_ALLOWED || VariantPolicy.REMOTE_TEST_SESSION_ALLOWED` に、安全確認/定義取込/合成定義/アダプター確認/モード切替を VehicleFeature の各メソッドへ。
