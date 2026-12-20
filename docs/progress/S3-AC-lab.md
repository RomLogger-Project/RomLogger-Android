# S3-A / S3-C Lab 実機検証結果（Beam Pro + OpenPort 2.0 / 隔離 HTTPS Server）

- 指示書: [2026-12-20_S3_hardware_parallel.md](../instructions/2026-12-20_S3_hardware_parallel.md)
- 担当: Ubuntu Lab（Remote Control セッション）。実機操作は ADB ロックで排他。
- 実施日: 2026-12-20（UTC 04:20〜05:30）
- 対象外（未実施）: 実車・X10・ECU 接続、アダプターへの送信（transport 未作成）
- 公開方針: IP・シリアル・ID・トークン・CA 指紋・位置は記載しない。件数・型・有無のみ記載。

## 基準
| 項目 | 値 |
| --- | --- |
| Android | main 54a972f（#21 head 887654a と tree 同一を確認） |
| Server | RomRaiderServer main acbdbf6（#78 GNSS/IMU wire を含む） |
| JDK | Temurin 17（CI と同一メジャー） |
| 端末 | Beam Pro（Android 14 / API 34 / arm64）、Wireless ADB（wlan 経由） |
| USB 構成 | Beam Pro ← USB-C マルチアダプター（PD パススルー給電）← OpenPort 2.0 |

## ビルド（Lab, JDK17）
| 対象 | 結果 |
| --- | --- |
| `:core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug`（887654a = 54a972f tree） | PASS（tests 322 / failures 0 / errors 0 / skipped 1、lint Error・Fatal 0） |
| debug APK（main, Lab 鍵） | sha256 `ba2524a2bae0eb09bf81a986fbd4e8ed329a39679bccda3b9957a993da98e414`（初回ビルド `52e2a987…` と内容同一 commit。debug ビルドはバイト非再現） |
| Lab 専用 APK（main + 未コミットの debug-overrides、下記 C-3） | sha256 `a7e3848968916b968acc006f54efacde03aa66cf7984e6824d92202b2621bf97` |

インストールは全て `adb install -r`（アンインストール・データ消去なし）。

## S3-A: OpenPort / USB
| # | 項目 | 結果 |
| --- | --- | --- |
| A-1 | USB host 有効、OpenPort 列挙（読み取りのみ） | PASS |
| A-1 | VID/PID | 0x0403 / 0xCC4D（既存 `usb_device_filter.xml` 1027/52301 と一致 → S3-B への差分なし） |
| A-1 | IF/EP | IF0 CDC Comm (2/2): EP1 IN interrupt 16B / IF1 CDC Data (10): EP2 OUT bulk 64B, EP2 IN bulk 64B |
| A-2 | device_attached handler 登録、USB 権限付与 | PASS（アプリ uid に付与済み） |
| A-2 | 既接続アダプターで launcher cold start | PASS（baseline 扱いで自動開始しない。表示「USB接続（通信未対応）」） |
| A-2 | 抜去→再挿入（アプリ起動済み・許可済み）で自動開始 | PASS（`measurement started by USB attach`） |
| A-2 | 短時間抜去（約6秒）で継続 | PASS（`adapter re-attached within grace; keeping the run`、同一 run 継続） |
| A-2 | 猶予超過（60秒）で停止 | PASS（抜去から60秒後に `adapter not re-attached; stopping the USB-started run`） |
| A-2 | 猶予超過停止後の再挿入 | 自動開始する（仕様どおり: 自動開始を抑止するのはユーザー停止のみ。抜去停止後の再挿入で再開させない要望があれば製品仕様の変更として判断） |
| A-2 | 手動開始の記録は抜去で停止しない | PASS（106秒抜去しても同一 run 継続、停止ログなし） |
| A-2 | 手動停止後の再挿入で再開しない | PASS（即時の抜き差しを2回行い、記録は再開せず） |
| A-2 | force-stop 後（プロセスなし）の attach intent cold start | 条件付き PASS（OS の確認ダイアログ `UsbConfirmActivity`「このアプリで開きますか」を利用者が OK した後、アプリが起動して自動開始。intent は2回届いたが開始は1回） |
| A-2 | OS の USB 確認ダイアログ | 要対応: OpenPort の既定アプリ（「常にこのアプリで開く」）が未設定のため、後半の attach 4回すべてでダイアログが出た（前半の attach 3回では出ていない。条件は未特定）。無操作での自動開始は、利用者が一度「常に」を選んで既定を設定することが前提。運転中に操作を求めないよう、初期設定手順に含めることを提案。「常に」設定後に確認なしで既定アプリが開く OS 標準動作は、利用者が別アプリで確認済みのため RomLogger での再試験は省略 |
| A-3 | transport によるアダプター識別・チャネル初期化 | NOT RUN（S3-B #25 未統合。統合後に固定 commit で実施） |
| A-4 | ADB 維持 | PASS（ADB は wlan 経由のため USB 抜去の影響を受けない構成） |
| A-4 | 充電と OTG の併用 | PASS（PD 給電で充電中に OpenPort を OTG 使用） |
| A-4 | クラッシュ | なし（crash buffer 0 件） |

アプリ #21 のコードに `openDevice/claimInterface/bulkTransfer/controlTransfer` はない（requestPermission のみ）。アダプターへは何も送っていない。

## S3-C: 隔離 HTTPS Server と実機結合
### 隔離環境
- 独立 Compose project、使い捨て PG volume、テスト専用 vehicle/device/token（admin CLI で発行）。DB・API は公開ポートなし。
- TLS: Caddy `tls internal`（Lab 専用ローカル CA）を Lab の LAN IP の 1 ポートにのみ bind。外部公開なし。
- 注: IP 直指定は SNI が送られないため Caddy に `default_sni` が必要。

### 結果
| # | 項目 | 結果 |
| --- | --- | --- |
| C-1 | /health（CA 指定）、CA なし→検証失敗、別ホスト名→失敗、認証なし→401、不正 Bearer→401、平文→400 | PASS |
| C-2 | 合成 client: profile 201 / batch 20 件 ACK / 同一 batch 再送（ACK 消失想定）→ inserted 0・duplicate 20 / 他 device_id→403 / ECU profile に device_sensor→422 | PASS |
| C-3 | **実機アプリ → HTTPS → Server → DB の ACK** | PASS（Lab 専用 APK。下記の注意） |
| C-3 | 未信頼証明書の拒否（main APK = system CA のみ） | PASS（API への到達 0 件、UI「同期:再試行待ち」、データは端末に保持→信頼後に送信・ACK） |
| C-3 | 誤トークン | PASS（Server 401、UI「同期:認証失敗」、記録は PENDING で保持。正トークン復元後に全件 ACK） |
| C-3 | Server 設定前に記録した run（device/vehicle 未設定）が後から別設定の Server に送られないこと | PASS（PENDING/LOCAL_ONLY のまま未送信） |
| C-4 | 通信断 約6分（api 停止）中の記録継続・ローカル保存・ADB 維持 | PASS（5.0Hz 継続、UI「同期:再試行待ち」、ADB 維持） |
| C-4 | 復旧後の自動再送・ACK・欠落/重複 | PASS（run 全 17,640 件: 端末 ACKED = Server 件数、record_id 重複 0、quarantine 0、端末 sequence 0..17639 連続・一意） |
| C-5 | 位置権限拒否（`pm revoke`） | PASS（UI「位置権限なし: GNSS未記録（ECU/IMUは継続）」、記録継続）→ 試験後に再付与 |
| C-6 | 実測 GNSS/IMU（source_kind=device_sensor） | **BLOCKED（製品側、下記）** |
| C-6 | 通知・バックグラウンド継続 | PASS（foreground service + 通知、HOME 後も継続、復帰後同一 run） |
| — | GNSS 送信 OFF | NOT RUN（S3-D 統合後） |

Server 側 DB の内訳（MOCK のため全て synthetic）: observation ecu/gnss/imu と agent event。observation の `(run_id, sequence)` は一意。

### 所見（実装担当向け）
1. **C-3 の前提（要判断）**: アプリの `network_security_config` は system CA のみ。Lab の隔離 Server へ実機から HTTPS するため、Lab では **未コミット**の debug ソースセット overlay を使用した:
   `app/src/debug/res/xml/network_security_config.xml` = main と同一 + `<debug-overrides><trust-anchors><certificates src="@raw/lab_ca"/></trust-anchors></debug-overrides>`、CA は `app/src/debug/res/raw/` に Lab 内でのみ配置。
   release の trust/hostname/HTTPS 要件は不変、端末のトラストストア変更なし。リポジトリに CA を入れない形（例: Gradle プロパティでローカルファイルを指定したときのみ debug に同梱）で正式化するかは統括判断。
2. **C-6 BLOCKED**: `SettingsValidator` が MOCK 以外を拒否し UI にも切替がないため、`AndroidGnssSource`/`AndroidImuSource` に到達する経路がない。実測 GNSS/IMU（ECU=UNSUPPORTED）を選べるモード（debug 限定でも可）が必要。
3. **P2 候補（同期の遅延）**: 記録中は MeasurementService が同期を回すが、停止後に残った未送信分は WorkManager 周期ジョブ（15分）待ちになる（Server 復旧直後に記録停止したケースで約 1万件が最大 15 分滞留。アプリ再起動で即時 drain）。データ消失はない。停止時・接続回復時に `SyncScheduler.requestNow` を呼ぶ等で改善可能。
4. **P3 候補（表示）**: MOCK で位置権限なしの場合、警告は「GNSS未記録」だが状態は「GNSS:取得中」で synthetic GNSS が記録・送信される（合成なので位置情報ではない）。表示の整合のみ。
5. Server は event を sequence NULL で保存するため、Server 上で observation の sequence を見ると event 分が欠番に見える（端末側は event を含め連続）。欠落判定は端末 ACK 状態か record 件数で行うこと。

## 未完了・次の作業
- A-3: S3-B（#25）統合後、固定 commit・車両未接続確認の上で識別/初期化/解放のみ。
- C-6: 実測 GNSS/IMU モード追加後に権限許可/拒否・取得/欠測・source_kind/sensor_kind を再試験（室内 fix 不可なら NOT RUN と理由を記録、位置は公開記録に残さない）。
- GNSS 送信 OFF: S3-D 統合後。
- 後片付け（Lab 内）: 試験終了時に Compose project・volume・試験 credential・試験データを削除（グローバル prune なし）。
