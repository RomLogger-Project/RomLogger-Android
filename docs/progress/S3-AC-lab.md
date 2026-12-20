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

---

# 2回目（2026-12-20 JST 17:29〜）

- 依頼: Sprint 3 Lab 2回目。1回目の担当から ADB ロックを引き継いだ（利用者が判断カードで承認。1回目は完了扱い）。
- 対象外（未実施）: 実車・X10・ECU 接続、`att3`・書込み・ファーム・電圧設定。端末の初期化・アンインストール・データ消去もしていない。
- 公開方針: 1回目と同じ。IP・シリアル・ID・トークン・CA 指紋・位置は書かず、件数・型・有無だけを書く。

## 基準
| 項目 | 値 |
| --- | --- |
| Android | `sprint/s3-android-hardware` 8e555d6（#37/#38 統合済み） |
| Server | RomRaiderServer acbdbf6（1回目の隔離 Compose 環境をそのまま使用。#78 GNSS/IMU wire を含む） |
| JDK | Temurin 17.0.21.1+2 |
| 端末 | Beam Pro（Android 14 / API 34）、Wireless ADB |
| network security config | コミット済みの debug 設定（`debug-overrides` + `src="user"`）。1回目の未コミット overlay は使用していない |

## 1. ビルド（Lab, JDK17）
| 対象 | 結果 |
| --- | --- |
| `:core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` | PASS（tests 383 / failures 0 / errors 0 / skipped 1、lint Error・Fatal 0・Warning 19、4分55秒） |
| debug APK（Lab 鍵） | sha256 `6b5f224e5ac2ca6db685d130c2cffc7d6f532ef7a8a6b77666a4b1541c4161b8` |
| release 相当 APK（`assembleRelease` を Lab の debug 鍵で署名。非 debuggable、`debug-overrides` を含まないことを aapt2 で確認） | sha256 `5f119dcc76534f779b14b8fe98b590facc491010af257d6606ca105fa8657da1` |

インストールはすべて `adb install -r`。debug → release → debug の上書きでも端末のデータは残った。

## 2. A-3 OpenPortProbe（車両未接続を利用者が確認済み）
起動は `adb -s <端末> shell am start -n io.github.zawa356.romlogger/.debug.OpenPortProbeActivity [--ez open_channel true]`（s3-openport-transport.md §5）。記録はアプリを止め、`force-stop` してから実行した。

| 実行 | layout | firmware | pin16 mV | 結果 | 所要時間 |
| --- | --- | --- | --- | --- | --- |
| identify（open_channel=false） | `0403:cc4d` IF0 CDC Comm（81 intr 16）/ IF1 CDC Data（02/82 bulk 64） | 取得できず | 取得できず | STOPPED: `identify: no reply to CloseAll within 2000ms` | 約6秒 |
| open_channel=true | 同上 | 取得できず | 取得できず | STOPPED（同じエラー。チャネルは開いていない） | 約6秒 |
| 抜き差し後の identify | 同上 | 取得できず | 取得できず | STOPPED（同じエラー） | 約6秒 |
| 抜き差し後の open_channel=true | 同上 | 取得できず | 取得できず | STOPPED（同じエラー） | 約6秒 |

- 統括注記: エラーは `CloseAll`（ata）の応答待ち。コード上 identify は `ati` → `atr 16` → `ata` の順で、`ati` が無応答なら Identify のタイムアウトになるため、`ati` には `ari` が返っていた可能性が高い（下の「`ati`・`atr 16` までは進まず」は推測で未確認）。番号付き応答の照合・形の解釈の問題として S3-B で診断情報を出す修正を進める。
- 判定: **BLOCKED**（当初は互換機差を疑ったが、利用者によれば接続中の機材は純正と思われる OpenPort 2.0。原因は下記「A-3 再実行（診断版）」を参照）。USB の列挙と interface の claim まではできたが、最初のコマンド `ata`（全チャネルを閉じる）に応答がなかった。`ati`・`atr 16` までは進まず、`ato3`・`atf3`・`att3` は一度も送っていない。pin16 を読めていないので、チャネルは開いていない（安全側で停止）。
- アプリのクラッシュはなし（crash buffer 0 件）。シリアル番号は読んでいない。
- 指示どおり深追いはしていない。S3-B で切り分けるための候補（いずれも未検証）: 互換機のファームが純正と応答形式・初期化手順が違う（例: 最初の `ata` に応答しない、`ati` を先に要求する）、CDC の line state（DTR/RTS）や line coding の前提の違い。代替は s3-openport-transport.md §6（KKL＋usb-serial-for-android。新規依存は要承認）。
- 付記（A-2 の再確認）: 抜き差しの attach でアプリが起動し、`measurement started by USB attach`（intent は2回届いたが開始は1回）。OS の確認ダイアログ（UsbConfirmActivity）は今回も出て、利用者が OK した後に開始した（1回目の所見と同じ）。この記録は手動で停止してから probe を実行した。

### A-3 再実行（診断版）
- 基準: `sprint/s3-android-hardware` a9d31d4（#41 診断版 probe）。JDK17 の `:core:test`（299件、失敗0、skip 1）と `:app:assembleDebug` は PASS。debug APK の sha256 `8b4620360c15baccab495c81a23a4dd92aeaa405850449363e001385b2c94acc` を `adb install -r` で導入。
- OBD 側に何もつながっていないことは利用者が確認済み（17:41 JST）。その後、状態は変わっていない。
- 実行は open_channel=false の1回だけ。identify が成功しなかったので、open_channel=true は実行していない（成功したときだけ実行する条件）。

| 項目 | 値 |
| --- | --- |
| failed_step | `identify:ata` |
| firmware | `main code version : 1.15.4340` |
| pin16_mV | -（アプリは読めなかった扱い。ただし下記の未照合応答に `arr 16 283` があり、283 mV 相当で 3,000 mV を大きく下回る） |
| unmatched_replies（全件） | `arr 16 283`、`aro` |
| discarded_bytes | 0 |
| result | STOPPED（チャネルは開いていない。`ato3`・`atf3`・`att3` は送っていない。クラッシュなし） |

読み取れること【推測、実機1回分】:
- `ati` には応答した（ファーム 1.15.4340。bisak の実測は 1.17.4877）。
- `atr 16 <番号>` への応答 `arr 16 283` と、`ata <番号>` への応答 `aro` には、**末尾の番号が付いていない**。そのため transport が番号の不一致として破棄し、ata が2秒でタイムアウトした。1回目・2回目の「no reply to CloseAll」も同じ原因と考えられる。
- 利用者によれば、接続中の機材は純正と思われる OpenPort 2.0（互換機ではない）。したがって互換機差ではなく、**ファーム 1.15 系の応答形式**（番号付きコマンドの応答に番号を返さない）である可能性が高い。ファーム更新は禁止事項なので、transport 側で対応する必要がある。比較のための互換機への差し替えは、必要になったら利用者に依頼する。transport が番号なしの応答を受け入れるかどうか（たとえば同時に1コマンドだけ待つ前提で verb が一致すれば受け入れる）は S3-B の判断事項。`arr` の形を検査する車両未接続判定も、番号なしの形に対応させる必要がある。

### A-3 再々実行（#42、番号なし応答対応版）
- 基準: `sprint/s3-android-hardware` 8c91965（#42 取り込み済み）。JDK17 の `:core:test`（306件、失敗0、skip 1）と `:app:assembleDebug` は PASS。debug APK の sha256 `0053c3925fcba134e03c8c40af4f4877396d7005c696a4e6a504c5892cfbde35` を `adb install -r` で導入。
- 機材は純正と思われる OpenPort 2.0（fw 1.15.4340）。OBD 側に何もつながっていないことは利用者が確認済み。追加したコマンドはなく（`OpenPortProtocol` は応答トークン数の定義を足しただけ）、3,000 mV の上限もそのままであることを差分で確認してから実行した。

| 実行 | failed_step | firmware | pin16_mV | reply_numbers_echoed | stale_replies_dropped | unmatched_replies | channel_opened_and_released | result | 所要時間 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| identify（open_channel=false） | - | main code version : 1.15.4340 | 283 | false | 0 | なし（0件） | false（開閉は要求していない） | PASS | 約0.1秒 |
| open_channel=true | - | 同上 | 304 | false | 0 | なし（0件） | true | PASS | 約0.1秒 |
| 抜き差し後の open_channel=true | - | 同上 | 283 | false | 0 | なし（0件） | true | PASS | 約0.1秒 |

- 判定: **PASS**（車両未接続のアダプター単体での識別と、K-line チャネルの開閉・解放）。`att3`（K-line への送信）はしておらず、ECU との通信は未検証のまま。
- クラッシュ: なし（crash buffer・dropbox の data_app_crash/anr とも 0 件）。discarded_bytes は3回とも 0。
- 抜き差し: attach でアプリが起動し、USB 自動開始で記録が始まった（OS の確認ダイアログあり）。記録を手動で止め、`force-stop` してから probe を実行した。
- fw 1.15.4340 は、番号付きコマンドの応答に番号を付けない（reply_numbers_echoed=false）。番号なしの応答を受け入れる #42 の対応で、識別・開閉とも成功した。

### A-3 互換機
- 目的: 利用者は普段のロギングに互換機を使う予定（純正は別用途）。純正と同じ確認を互換機で行った。
- 基準: 端末の APK は 8c91965 のまま（sha256 `0053c3925fcba134e03c8c40af4f4877396d7005c696a4e6a504c5892cfbde35`）。OBD 側に何もつながっていないことは利用者が確認済み。
- USB 列挙（読み取りのみ）: 純正と同じ `0403:CC4D`、manufacturer/product の表示も「Tactrix / OpenPort 2.0」。IF0 CDC Comm（81 intr 16）/ IF1 CDC Data（02/82 bulk 64）。シリアル番号は読んでいない。

| 実行 | failed_step | firmware | pin16_mV | reply_numbers_echoed | stale_replies_dropped | unmatched_replies | channel_opened_and_released | result | 所要時間 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| identify（open_channel=false） | - | main code version : 1.17.4877 | 326 | true | 0 | なし（0件） | false（開閉は要求していない） | PASS | 約0.1秒 |
| open_channel=true | - | 同上 | 326 | true | 0 | なし（0件） | true | PASS | 約0.1秒 |
| 抜き差し後の open_channel=true | - | 同上 | 326 | true | 0 | なし（0件） | true | PASS | 約0.1秒 |

- 判定: **PASS**（車両未接続のアダプター単体での識別と、K-line チャネルの開閉・解放）。`att3` は送っておらず、ECU との通信は未検証。
- クラッシュ: なし（dropbox の data_app_crash/anr 0 件）。discarded_bytes は3回とも 0。
- 互換機は fw 1.17.4877 を名乗り、応答に番号を付ける（reply_numbers_echoed=true、bisak の実測と同じ形）。純正（fw 1.15.4340、番号なし）とは応答の形が違うが、#42 の transport はどちらでも動いた。
- 抜き差し: attach で USB 自動開始が働き記録が始まった。記録を手動で止め、`force-stop` してから probe を実行した。

## 3. N-1〜N-5（debug 限定の利用者導入 CA）
CA は Lab の Caddy `tls internal` ルート（公開鍵側）。SHA-256 指紋は ~/lab-notes に記録。端末への導入・削除は利用者が手動で行った。

| # | 条件 | 結果 |
| --- | --- | --- |
| N-1 | debug・CA 未導入 | PASS（UI「同期:再試行待ち」、Server API への到達 0 件） |
| N-2 | debug・CA 導入後、正しいホスト名 | PASS（導入前に溜まっていた run が自動で送信され、8,587 件全件 ACK。端末の ACKED 件数と Server の件数が一致、sequence 0..8586 は連続・一意、重複なし） |
| N-3 | debug・CA 導入後、証明書と異なるホスト名 | PASS（Lab の loopback 転送＋`adb reverse` で `https://127.0.0.1:<port>` から同じ Server に接続。TCP 接続は届いたが API 到達 0 件、「同期:再試行待ち」） |
| N-4 | release 相当・CA 導入済み | PASS（トークン設定済みのまま「同期:再試行待ち」、API 到達 0 件。release の設定画面に【debug】スイッチなし。この間の記録は端末に残り、debug ビルドに戻した後で全件 ACK） |
| N-5 | release 相当・公開 CA の正常な HTTPS | NOT RUN（公開 CA 証明書を持つ試験用 Server が Lab にない。本番や外部ホストにトークンを送る試験はしない） |

所見:
- Server URL を変えると端末トークンは「未設定」になる（トークンは Server の origin に紐づく）。元の URL に戻した後もトークンの再入力が必要だった。設計どおりの挙動。
- run は Server URL ではなく端末/車両 ID に紐づく。N-3 中に記録した run は URL を戻した後に同じ Lab Server へ送られた。

## 4. C-6 端末 GNSS/IMU 実測（設定「【debug】端末のGNSS/IMUを実測で記録」ON）
| 項目 | 結果 |
| --- | --- |
| UI | 「ECU:非対応 / GNSS:利用不可 / IMU:取得中」 |
| IMU 実測 | PASS（Server 上は `source_kind=device_sensor` / `sensor_kind=imu`、加速度・ジャイロとも記録。端末と Server で全件 ACK） |
| ECU | PASS（`source_state` UNSUPPORTED のイベントだけ。ECU の観測は 0 件で、アダプターへの送信なし） |
| GNSS 実測 | NOT RUN（端末の制約。Beam Pro には GPS ハードウェアがない: `android.hardware.location.gps` の feature も GPS provider もない。アプリは `source_state` UNAVAILABLE「no GPS provider」を記録し、GNSS の観測は 0 件。値を補ったり合成で埋めたりはしていない） |
| 位置権限の拒否（`pm revoke`） | PASS（UI「GNSS:権限なし」と「位置権限なし: GNSS未記録（ECU/IMUは継続）」、`source_state` PERMISSION_DENIED、IMU は継続して全件 ACK）。試験後に `pm grant` で権限を戻した |
| 位置権限の許可 | PASS（許可していれば GNSS は provider がないことによる UNAVAILABLE になり、権限エラーにはならない） |

所見: **Beam Pro は GNSS を持たない**。利用者の指摘（Google マップでは位置が出る）を受けて再調査した結果、権限の問題ではないことを確認した: 端末に GNSS の HAL・システムサービスがなく、LocationManager の provider は passive/network/fused だけ（gps なし）。Google マップの位置は network provider（Wi-Fi 測位、精度 十数 m）から来ている。アプリは位置権限ありのとき UNAVAILABLE「no GPS provider」、権限を外したときは PERMISSION_DENIED と区別して記録しており、権限の判定は正しく動いている。Wi-Fi 測位は車内（Wi-Fi なし）では使えない見込み。現状の実装は GPS_PROVIDER のみを使うため、Beam Pro では GNSS が常に UNAVAILABLE になる。利用者の方針で、GNSS 実測は実運用の GPS 付き端末 X10 で S4 に検証する（下記「次の判断」）。

## 5. GNSS 送信 OFF / #38
MOCK（合成 GNSS）で実施。

| 項目 | 結果 |
| --- | --- |
| OFF 中に記録した GNSS 観測 | PASS（端末で LOCAL_ONLY、Server への到達 0 件） |
| OFF 中も ECU/IMU は送る | PASS（ECU/IMU の観測は全件 ACK） |
| 座標を含まない GNSS 関連イベントは送る | PASS（GNSS チャネルの `logging_start`・`segment_start`・`source_state`・`values_missing` が Server に届いた。イベント本文に緯度経度なし） |
| 記録中に ON に戻しても遡及送信しない | PASS（ON にする前の GNSS 87 件は LOCAL_ONLY のまま。Server には ON 後の GNSS だけが届いた。ON 直後 0.4〜1.4 秒の 2 件も LOCAL_ONLY のまま残った。設定確定の非同期による保守側の挙動で、送りすぎにはならない） |
| #38 記録停止後に未送信分を即時同期 | PASS（記録中に API を約2分停止 → 復旧直後に記録停止。即時の drain は停止の約30秒後に開始し、Server が戻っていても同期エンジンのバックオフ中は RETRY となった。停止から約3分半後に送信が始まり、約5分後に未送信 0。3,838 件が全件 ACK、Server の件数と一致、重複なし。以前は最大15分待ちだった） |

所見（P3 候補）: #38 の即時 drain は、同期エンジン内部のバックオフが残っていると WorkManager の再試行（1分・2分）まで送信しない。15分待ちは解消しているので、リリースを阻害しない。

## 2回目の未完了・次の判断
- A-3: #42（番号なし応答の受け入れ）で、純正と思われる OpenPort 2.0（fw 1.15.4340）の識別と K-line チャネルの開閉が PASS（抜き差し後も PASS）。互換機（fw 1.17.4877、番号付き応答）でも同じく PASS。ECU との通信（`att3`）は S4 の許可待ち。
- GNSS: Beam Pro は GPS ハードウェアを持たない。利用者の方針（2026-12-20 JST）: GNSS 実測（C-6 の GNSS 部分）は実運用の GPS 付き端末 X10 で検証する。S3 では X10 接続が対象外のため、S4 の許可後に実施する（未着手）。
- N-5: 公開 CA の試験用 Server を用意するまで NOT RUN。
- P3 候補: #38 の即時 drain が同期エンジンのバックオフに引きずられる（最大で数分）。

## 後片付け
- 2回目で自分が作ったものだけを削除した: Lab の試験用スクリプトと loopback 転送（`~/lab-work/lab2`）、端末の spool コピー、release 相当 APK、`adb reverse`、端末の Download に置いた CA ファイルと UI ダンプ。
- 端末の CA: 利用者の判断で削除を省略し、端末に残した（Lab 専用の検証端末。debug ビルドだけがユーザー CA を信頼し、release は信頼しないことを N-4 で確認済み）。
- 端末の設定: 【debug】実測スイッチ OFF、GNSS 送信 ON、位置権限は許可、Server URL とトークンは1回目と同じ設定に戻した。端末には 8e555d6 の debug APK を入れたまま（アンインストールもデータ消去もしていない）。
- 1回目の隔離 Compose 環境（lab-s3c）と、そこに入った2回目の合成データ・IMU 実測値（位置は含まない）は1回目の担当の資源なので削除していない。削除手順は1回目のメモ（~/lab-notes）にある。
- ADB ロックは解放した。1回目の担当の logcat（読取のみ）は止めていない。

---

# A-3 close 確認（#47 後）（2026-12-20 JST 20:05〜）

- 依頼: ChatGPT 再レビュー P1 を受けて、#47（タイムアウト後は通常コマンドを拒否し、close の ACK 結果を probe に出す）の後で、アダプター単体の識別とチャネルの開閉をもう一度確認する。
- 対象外（未実施）: 実車・X10・ECU への接続、`att3`、書込み・フラッシュ・ファーム更新・消去。端末の初期化・アンインストール・データ消去もしていない。OBD 側は未接続のまま（利用者が確認済みで、その後も変わっていない）。
- 基準: `sprint/s3-android-hardware` 8bf3e40（#47・#48 を統合済み）。JDK 17.0.21.1+2 で `:core:test`（311 件、失敗 0、skip 1）と `:app:assembleDebug` が PASS。
- debug APK（Lab の鍵）: sha256 `f91afd6c672fa86b5c2cadcdc5d39f8823ca457efbca97b319bb6a6aae624022`。`adb install -r` で導入した。
- 8c91965 からの差分で、アダプターに送るコマンドが増えていないことを確認した（close の結果の記録、タイムアウト後の通常コマンドの拒否、probe の出力項目の追加だけ）。

| 機材 | 実行 | firmware | pin16_mV | close | close_confirmed | out_of_sync | channel_opened_and_released | reply_numbers_echoed | unmatched / discarded | result |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 互換機 | open_channel=false | main code version : 1.17.4877 | 326 | `ata=ACKED` | true | false | false（開閉は要求していない） | true | 0 / 0 | PASS |
| 互換機 | open_channel=true | 同上 | 326 | `atc3=ACKED ata=ACKED` | true | false | true | true | 0 / 0 | PASS |
| 純正と思われる OpenPort 2.0 | open_channel=false | main code version : 1.15.4340 | 283 | `ata=ACKED` | true | false | false（開閉は要求していない） | false | 0 / 0 | PASS |
| 純正と思われる OpenPort 2.0 | open_channel=true | 同上 | 283 | `atc3=ACKED ata=ACKED` | true | false | true | false | 0 / 0 | PASS |

- 判定: **PASS**（両方の機材で、identify 成功、チャネルを開いた場合の close は `atc3=ACKED ata=ACKED`、close_confirmed true、out_of_sync false）。failed_step と stale_replies_dropped は4回とも `-` と 0。
- クラッシュ・ANR: なし（crash buffer と dropbox の data_app_crash/anr はどちらも 0 件）。
- 差し替え: 純正に差し替えたとき、attach で USB 自動開始が働き記録が始まった。設定画面の「記録停止」で止め、`force-stop` してから probe を実行した。
- ECU との通信（`att3`）は未検証のまま（S4 の許可待ち）。
