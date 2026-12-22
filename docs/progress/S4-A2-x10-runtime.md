# S4-A2 X10 実運用準備（センサー・UI・ライフサイクル）— 担当報告

- 指示書: `docs/instructions/2026-12-21_S4_cloud_preflight.md` §3 S4-A2（§2 安全境界）
- 基準SHA: `e437dd5`（sprint/s4-android-preflight） / branch: `task/s4-a2-x10-runtime`
- 試験結果・対象HEAD・CI run は PR 本文が正本。実機（X10/Beam Pro）・実車・実GNSS/IMU は **NOT RUN**。

## 1. 変更

| 項目 | 変更 | 試験 |
|---|---|---|
| #31(1) OFF 保存失敗 | `RuntimePrefs.commitGnssUpload` を最大3回再試行（`commitWithRetry`）。失敗時の UI 文言を方向別に明示: OFF 失敗「今は送信しませんが、このままアプリを再起動すると位置情報の送信が再開します（OFFの間の記録は送信しません）」、ON 失敗「再起動すると前回保存された設定（OFFの可能性があります）に戻ります」（統合時に統括が文言修正、レビュー P3-3） | `RuntimePrefsRetryTest`（JVM）、`RuntimeUiComposeTest.failedGnss*`（Robolectric） |
| #31(2) 確定待ち中の停滞 | OFF 要求後・commit 未反映の間に GNSS だけの候補バッチになった場合、`GnssUploadGate.applyRequestedOff()` が commit と同じ spool 遷移（PENDING GNSS→LOCAL_ONLY、冪等）をロック内で前倒しし、`SyncEngine` はバッチを組み直す。ON 要求済みなら何もしない。永続化は従来どおり commit のみ | `GnssUploadToggleTest.requestedOffNotYetCommittedDoesNotStallOtherChannels`（修正前は FAIL を確認）、`applyRequestedOffDoesNothingOnceOnIsRequested` |
| #23 時計基準 | `AndroidGnssSource` の `captured_at` を `Location.getTime()`（GNSS 時刻）から `Location.getElapsedRealtimeNanos()` → 端末時計換算（IMU の `toWallMs` と同じ規則）へ。stamp 無し(0)・未来値は配信時の端末時計 | `AndroidGnssSourceTest.capturedAt*`、`wallClockJumpShiftsGnssAndImuTogether`（端末時計 +90s ずれ、+1h 段差の決定的試験） |
| 実測モード表示 | 既存実装のまま。試験追加のみ: 実測モードのメーターで SYNTHETIC/合成 が出ない、`実測`・`古い`・`未取得`・`ECU:非対応`・`GNSS:接続中`・`IMU:取得中` | `RuntimeUiComposeTest.measuredModeMeterShowsNoSyntheticBadgeAndMarksStaleAndMissing` |

所有外の変更: `core/sync/GnssUploadGate.kt`・`core/sync/SyncEngine.kt`（A3 所有領域、#31 対応の数行のみ）。AppGraph・MeasurementService・Manifest・Gradle・USB 自動起動・smoke スクリプトは**無変更**。

## 2. 既存試験で確認済みとした範囲（追加なし）

| 要件 | 根拠（既存） |
|---|---|
| release は常に MOCK、保存値不正は MOCK | `AcquisitionModePolicyTest`、`SharedPrefsSettingsRepositoryTest`（`NOPE`→MOCK）、`AppGraph.deviceSensorModeAllowed = BuildConfig.DEBUG` |
| debug 実測スイッチは debug のみ表示・説明 | `RuntimeUiComposeTest.deviceSensorSwitch*` |
| 権限許可/拒否、おおよそのみ、通知 API33 | `RuntimePermissionsTest`、`AndroidGnssSourceTest.permissionDenied*` |
| センサー非搭載・ジャイロ欠落 | `AndroidImuSourceTest.noSensors*`、`missingGyro*` |
| GPS 未測位（接続中/利用不可）・欠測を埋めない | `AndroidGnssSourceTest.granted*`、`missingFields*` |
| メーター 未取得/合成/ACK/注意 | `RuntimeUiComposeTest.meterShows*`、`MeterUiStateTest` |
| FGS 種別（connectedDevice/location） | `MeasurementServiceTest` |
| USB 起動/停止/猶予・ユーザー停止後は自動開始しない | `UsbAutoStartControllerTest`、`UsbAttachHandlerTest` |
| GNSS 送信トグル（OFF/ON/競合/bisect） | `GnssUploadToggleTest` 12件、`RuntimeUiComposeTest.gnssUpload*` |
| ペアリング UI | `EnrollmentSectionComposeTest`、`EnrollmentPersistenceFailureTest` |
| 横長回転・バックグラウンド20秒・FGS・権限剥奪→プロセス kill→再起動・停止 | CI `emulator-smoke`（API33、`docs/testing/scripts/adb-smoke.sh`）。スクリプト変更なし |

再起動時の再開（既存設計・変更なし）: `MeasurementService` は START_STICKY。ユーザー停止後は `stopSelf` で再起動されない。プロセス死後の sticky 再起動では**新しい run** を開始し旧 run は再開しない（`docs` S2-C、KDoc）。USB で開始した run は永続フラグにより、アダプター不在なら猶予後に停止。

## 3. #23 判断資料（要オーナー確認）

現行の時刻源（コード確認のみ）:

| channel | captured_at | 基準 |
|---|---|---|
| ECU（SSM） | `SsmReader.poll` 開始時の `clock.nowMs()`（ポーリング開始時刻、項目ごとの時刻ではない） | 端末時計 |
| IMU | `event.timestamp`（elapsedRealtimeNanos）→ `now - (elapsedNow - event)` | 端末時計 |
| GNSS（変更前） | `Location.getTime()` | GNSS/UTC 時刻 |
| GNSS（本PR） | `Location.getElapsedRealtimeNanos()` → IMU と同じ換算 | 端末時計 |
| MOCK 全 channel | ticker の `clock.nowMs()` | 端末時計 |

- wire v1（Server `b2c46fc` `docs/interfaces/server_agent_wire_v1.md` §4.5「`captured_at` は端末上の取得時刻（UTC）…端末時計とGNSS時刻の差補正は対象外」）と整合するため、Issue #23 の提案（前者）を最小実装した。wire の形式・Server は無変更。
- 時計段差（clock jump）: 3 系統とも換算時点の端末時計を使うので、段差は全センサーに同じだけ乗る（センサー間の相対ずれは生じない）。段差前後で captured_at の単調性は保証しない（従来どおり）。順序は sequence が正。
- 失う情報: GNSS 測位時刻（`Location.getTime()`）は記録・送信しなくなる。端末時計と GNSS 時刻の差は、Issue #23 の「時計品質イベント」（未合意の新規 event、Server 合意が必要）で後日扱う。本PRでは新規 event・Server 変更なし。
- 実車・実端末での正確性（X10 の elapsedRealtimeNanos の品質、ECU ポーリング遅延）は証明しない。S4-B で確認。
- オーナー判断事項: (a) 本方針（端末時計に統一）の採用確認、(b) 時計品質イベントの契約を Server と起票するか。

## 4. 対応しなかったもの

- #28（SessionManager collector と stopSources の順序競合）: 再現なし（S3-D で 1600 回超 0 件）、本担当の変更は SessionManager に触れない。A1 統合で影響が出た場合のみ対応。P2 のまま。
- #31 残余: タップから保存処理（単一スレッド executor）までの数 ms にプロセスが kill された場合、再起動後は ON として読まれる（従来から設計 §D-2 で残余として記載）。永続マーカーの別保存（例: spool 側）は A3 所有の spool スキーマ変更になるため見送り。
