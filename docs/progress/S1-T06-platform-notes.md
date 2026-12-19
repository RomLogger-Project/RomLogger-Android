# S1 T04/T06 プラットフォーム実装メモ（GPS/IMU・計測サービス・USB・同期）

作成: 2026-12-19（Sprint 1 夜間）。対象ブランチ `task/t06-platform`。
本書の「確認済み」は **Robolectric 単体試験と CI ビルドでの確認** のみを指す。実機（X10 ヘッドユニット、スマホ、OpenPort 互換機）での確認は一切していない（すべて NOT RUN）。

## 1. 実装したクラス

| パッケージ | クラス | 役割 |
|---|---|---|
| sensors | `AndroidGnssSource(context, clock)` | `AcquisitionSource`（GNSS / MEASURED）。`LocationManager.GPS_PROVIDER`、周期は `targetHz`（既定 1 Hz、最短 100 ms） |
| sensors | `AndroidImuSource(context, clock, elapsedRealtimeNanos)` | `AcquisitionSource`（IMU / MEASURED）。加速度計・ジャイロ、既定 20 Hz、センサー別に間引き |
| service | `MeasurementService` | フォアグラウンドサービス（START/STOP、START_STICKY、2 秒周期の低遅延同期ループ） |
| service | `ServiceLoggerControl(context)` | `LoggerControl`。intent でサービスを起動・停止 |
| usb | `UsbAttachHandler(context)` / `UsbAttachState` / `UsbDeviceKey` | USB 接続 intent の処理と権限要求。状態 NONE / PERMISSION_PENDING / PERMISSION_DENIED / ATTACHED_UNSUPPORTED |
| sync | `SyncCoordinator`（`shared`） | プロセス共通の単一実行ゲート（Mutex）。`runCycleIfIdle`（サービス用、実行中なら飛ばす）、`runCycle`（待つ）、`drain(budgetMs)` |
| sync | `SyncWorker` / `SyncScheduler` | WorkManager。15 分周期＋即時1回、どちらも `NetworkType.CONNECTED` 制約の unique work |
| data | `SharedPrefsSettingsRepository(context)` | `SettingsRepository`（StateFlow、private SharedPreferences、壊れた値は既定値へ） |
| data | `KeystoreTokenStore(context, cipher)` / `SecretCipher` / `AndroidKeystoreCipher` | `TokenStore`。AES-256/GCM 鍵は AndroidKeyStore、保存は暗号文＋IV のみ |

## 2. データ規約の扱い

- GNSS: `Location` が持つ値のみ出力（`hasAltitude/hasSpeed/hasBearing/hasAccuracy`）。持たない値は `RawObservation.missing` に `not_provided_by_fix` として列挙し、0 や直前値で埋めない。時刻は `Location.getTime()`（UTC）。
- IMU: 単位は Android のまま（加速度 m/s2・重力込み、角速度 rad/s）。座標系は **端末座標系**（自然な画面向きで X 右、Y 上、Z 画面手前）。車両軸への変換はしない（X10 の取付向きが未確認のため）。時刻は `event.timestamp`（elapsedRealtimeNanos 基準）を壁時計へ換算: `now_wall_ms − (now_elapsed_ns − event_ns)/1e6`。非有限値はその軸だけ省略。
- どちらも `ChannelKind` と `Provenance.MEASURED` を自分で設定。契約上 GNSS/IMU は `LOCAL_ONLY`（Server 送信なし）。
- 例外は呼び出し側に出さない。権限なし → `PERMISSION_DENIED`、プロバイダー/センサーなし → `UNAVAILABLE`。ECU 記録を止めない。
- 200 Hz を超える要求は 200 Hz に制限（`HIGH_SAMPLING_RATE_SENSORS` を前提にしない）。

## 3. OS ライフサイクル上の挙動（設計）

- **開始**: `ServiceLoggerControl.requestStart()` → `ContextCompat.startForegroundService`。`onStartCommand` の最初で必ず `startForeground`（5 秒制限）→ IO スレッドで `graph.activeProfileRevision()` → `graph.session.start(rev, graph.sourcesFor(rev))` → 同期ループ開始。
- **FGS 種別**: API 29+ で `connectedDevice` は常に、`location` は位置権限（FINE か COARSE）がある時だけ付与。API 34+ で `location` 種別が拒否された場合（バックグラウンドからの起動時の while-in-use 制限など、`SecurityException`）は `connectedDevice` のみで再試行し、ECU 記録を優先する（この時 GNSS は止まる可能性あり）。API 28 以下は種別なし。
- **停止**: STOP → 同期ループ停止 → `session.stop()`（flush と logging_stop は T02 の責務）→ `stopForeground(REMOVE)` → `stopSelf`。バックグラウンドで `startService` が拒否された時は `startForegroundService` で送り、サービスは一度昇格してから停止する。
- **START_STICKY**: プロセス強制終了後に null intent で再起動された場合、新プロセスのセッションで **新しい run を開始**（旧 run を再開しない）。
- **onDestroy**: 明示停止なしで破棄された場合は別スレッドで `session.stop()` を試みる（プロセスが先に死ぬ可能性あり）。
- **同期**: サービス稼働中は 2 秒ごとに `SyncCoordinator.shared.runCycleIfIdle { graph.sync }`。WorkManager 側は `drain(8 分)`（WorkManager の 10 分上限未満）。両者は同じ Mutex を通るため同時実行されない。`PROGRESS` で予算切れ → `Result.retry()`、`NOTHING_TO_DO/BACKING_OFF/BLOCKED` → `success()`（バックオフ・認証停止は SyncRunner 側の責務）。
- **USB**: `USB_DEVICE_ATTACHED`（MainActivity の intent filter 経由）を `handleIntent` に渡す。VID/PID だけで識別しシリアル番号は読まない。権限なしなら `UsbManager.requestPermission`（`PendingIntent` は明示パッケージ付き、API 31+ は `FLAG_MUTABLE`。システムが EXTRA を書き込むため）。受信は `RECEIVER_NOT_EXPORTED` の動的レシーバー。S1 では対応アダプターなし → 権限取得後も `ATTACHED_UNSUPPORTED`、**デバイスへは 1 バイトも送らない**。
- 統合前（AppGraph が TODO のまま）の場合、サービスは `NotImplementedError` を捕捉してログを残し停止する。WorkManager は success で終える。

## 4. 実機で NOT RUN の項目

| 項目 | 状態 | 理由 |
|---|---|---|
| USB 権限ダイアログ（attach 起動時の自動許可、`requestPermission` の応答、`RECEIVER_NOT_EXPORTED` での受信） | NOT RUN | 実機・OpenPort 互換機なし。Robolectric では UsbDevice を生成できず状態遷移のみ試験 |
| X10 での FGS 起動・継続（通知表示、メーカー独自の省電力による停止、画面消灯時） | NOT RUN | X10 の API レベル・独自 ROM 未確認 |
| API 34/35 で location 種別拒否時の再試行経路 | NOT RUN | 実機での while-in-use 制限の再現が必要 |
| START_STICKY 再起動時の `startForeground` 可否（API 31+ のバックグラウンド起動制限） | NOT RUN | 失敗時は捕捉して停止する実装だが実挙動未確認 |
| CarPlay（または X10 のミラーリング機能）との共存（USB ポート競合、音声・画面の割込み） | NOT RUN | 機材なし |
| GNSS 実測（初回測位時間、1 Hz 維持、トンネル時の欠測） | NOT RUN | 実機なし。欠測時に値を埋めないことのみ単体試験 |
| IMU 実測（実周波数、端末座標と車両向き、タイムスタンプ基準が elapsedRealtime であること） | NOT RUN | 一部端末で event.timestamp の基準が異なる既知事例あり。要実測 |
| AndroidKeyStore（鍵生成・GCM 復号・端末リセット後の鍵無効化） | NOT RUN | Robolectric では AndroidKeyStore なし。偽暗号で保存形式のみ試験 |
| WorkManager の実周期・Doze 下の実行 | NOT RUN | 実機なし。unique 登録と重複なしのみ試験 |

## 5. 明日の手動確認手順（実機）

前提: CI の debug APK、ダミーの Server 設定（実トークン・実車 ID を使わない）、ECU には接続しない。

1. **インストールと権限**: `adb install -r app-debug.apk`。初回起動で通知・位置権限を許可。`adb shell dumpsys package io.github.zawa356.romlogger | grep -A3 "runtime permissions"` で確認。
2. **FGS 開始/停止**: UI から開始 → 通知「RomLogger 計測中」が出ること。`adb shell dumpsys activity services io.github.zawa356.romlogger | grep -E "isForeground|foregroundServiceType"` で `connectedDevice|location`（位置権限あり時、0x18）を確認。通知の「停止」で通知が消えサービスが終了すること。
3. **位置権限なし**: 設定で位置権限を取り消し → 開始 → 種別が `connectedDevice` のみ（0x10）、GNSS が「権限なし」表示、ECU（模擬）記録は継続すること。
4. **プロセス強制終了**: 記録中に `adb shell am kill io.github.zawa356.romlogger`（またはタスク削除）→ 再起動後に新しい run ID になること（旧 run が再開しないこと）を UI/DB で確認。
5. **バックグラウンド継続**: 画面消灯・他アプリ前面で 10 分放置 → 記録件数が増え続けること。X10 独自の省電力設定があれば記録。
6. **GNSS**: 屋外で開始 → 1 Hz 前後で緯度経度が更新、高度・速度・方位が欠ける場合は「未取得」表示で 0 にならないこと。位置履歴は共有・コミットしない。
7. **IMU**: 端末を静置 → `imu.acc_z` ≈ 9.8 m/s2（画面上向き時）、ジャイロ ≈ 0。20 Hz 前後であること。ジャイロ非搭載端末では加速度だけ継続すること。
8. **USB**: OpenPort 互換機を接続 → アプリ選択ダイアログ → 許可/拒否それぞれで `UsbAttachState` が ATTACHED_UNSUPPORTED / PERMISSION_DENIED になること。`adb logcat -s UsbAttachHandler` に VID:PID のみ出てシリアル番号が出ないこと。**デバイスへの送信は行われない**（S1 は未対応）。
9. **同期**: 機内モード → 記録 → 解除で WorkManager の即時同期が走ること（`adb shell dumpsys jobscheduler | grep romlogger`）。サービス稼働中は 2 秒周期で送信されること。
10. **CarPlay 共存**: X10 で CarPlay（有線/無線）利用中に上記 2・8 を実施し、USB ポート・音声の競合を記録。

結果は「実機で確認」「未確認」を区別して docs/progress に追記する。
