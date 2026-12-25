# S2 ローカル Linux lab 実機受入手順

作成: 2026-12-20（Sprint 2 / S2-E）。根拠: `docs/instructions/2026-12-20_S2_parallel.md` §3 S2-E、§4。

この文書は**手順の定義のみ**です。Sprint 2 ではクラウドから実機・Linux ホスト・VPS に接続していません。ここに書いた試験の結果はすべて未実施（NOT RUN）であり、CI の emulator 結果で代用しません。

## 0. 範囲と禁止事項

- 対象: debug APK の導入、起動、MOCK 記録、メーター表示、USB 検出・権限、給電併用、ログ収集。後半（X10）のみ停車中の OpenPort/SSM 読取を扱います。
- ECU 書込み、ROM 読み書き、ECU リセット、DTC 消去、学習値リセット、OpenPort firmware 更新は行いません。アプリにもその経路はありません。
- ADB をインターネットに公開しない（ルータのポート開放、公開 IP での `adb tcpip` 待受、トンネル禁止）。lab ホストと端末は同じ家庭内 LAN に限ります。
- 無線デバッグのペアリングコードは端末画面に表示されたものをユーザー本人が確認して入力します。ペアリングコード、Server token、実位置履歴、実定義 XML をログや Git に残しません。
- 走行中に人間へ画面操作を求めません。X10 の試験は停車中・短時間のみです。
- 公開 CI（GitHub Actions）から自宅の端末へは接続しません。APK は CI artifact を手で取得して lab ホストから導入します。

## 1. lab ホストの準備（別セッションの Claude Code で実施）

| 項目 | 内容 |
|---|---|
| OS | 通常 LAN 内の Linux（Ubuntu 22.04/24.04 想定） |
| 必須 | Android SDK platform-tools（`adb`）、`python3`（smoke スクリプトの UI 解析）、`gh`（artifact 取得）、`sha256sum` |
| 任意 | JDK 17＋Android SDK（ローカルで APK をビルドする場合のみ。通常は CI artifact を使う） |
| 置き場所 | 作業用ディレクトリ例 `~/romlogger-lab/`。試験ごとに `runs/<日付>-<端末>/` を作る |

```bash
# platform-tools（Google 公式 zip を使う。apt 版は古いことがある）
adb version                     # 35.x 以上を推奨
python3 --version
gh auth status                  # RomLogger-Project/RomLogger-Android を読めること
```

### 1.1 APK の取得と確認

CI（`.github/workflows/android.yml` の build job）が `romlogger-debug-apk-<SHA>` artifact を作ります。中身は APK と `apk-facts.md`（HEAD、サイズ、SHA256、package/minSdk/targetSdk、ABI、署名証明書の SHA-256、注意書き）です。

```bash
cd ~/romlogger-lab
SHA=<試験対象のcommit SHA>
gh run list -R RomLogger-Project/RomLogger-Android --commit "$SHA" --workflow android
gh run download <run-id> -R RomLogger-Project/RomLogger-Android -n "romlogger-debug-apk-$SHA" -D "apk/$SHA"
cat "apk/$SHA/apk-facts.md"
sha256sum "apk/$SHA"/*.apk       # apk-facts.md の sha256 と一致すること
```

注意（`apk-facts.md` にも記載）:

- debug APK は CI runner ごとの使い捨て debug 鍵で署名されます。別の run の APK で `adb install -r` すると `INSTALL_FAILED_UPDATE_INCOMPATIBLE` になることがあります。
- その場合は先にアンインストールが必要で、**端末内のデータ（未送信・未 ACK の記録を含む）が消えます**。消してよい試験データか確認してから行います。
- 正式署名鍵はありません。配布・Release ではありません。

## 2. 共通の smoke 試験（全端末）

CI の emulator job と同じスクリプト `docs/testing/scripts/adb-smoke.sh` を実機にも使います。adb shell（uiautomator dump、input tap、dumpsys、pm）だけで UI を操作し、計測ライブラリは使いません。すべて MOCK（合成値）です。

```bash
export ANDROID_SERIAL=<adb devices で表示された serial または ip:port>
OUT=runs/$(date +%Y%m%d-%H%M)-$(adb shell getprop ro.product.model | tr -d '\r ' )
# 初回: アンインストールして入れ直す（端末内のアプリデータが消える）
bash docs/testing/scripts/adb-smoke.sh "apk/$SHA"/app-debug.apk "$OUT"
# データを残したまま上書きしたい場合（同じ署名の APK に限る）
SMOKE_REINSTALL=0 bash docs/testing/scripts/adb-smoke.sh "apk/$SHA"/app-debug.apk "$OUT"
cat "$OUT/summary.md"
```

スクリプトが行う手順と合格基準:

| step | 操作 | 合格基準 |
|---|---|---|
| device | getprop | 機種、Android/API、ABI を記録（判定なし） |
| install / launch | `adb install -r`、`am start -W` | install 成功、メーター画面（「設定」ボタン）表示。TotalTime を記録 |
| idle_state | — | 開始前は「未開始」または「停止」 |
| mock_start | 設定 → 記録開始 | 「状態: 記録中」。位置・通知の権限なしでも MOCK 記録が始まる |
| meter_logging / synthetic_badge | メーターに戻り `SMOKE_LOG_SECS` 秒待つ | 「記録中」と「SYNTHETIC / 合成データ」が表示される |
| sample_rate | — | ステータスバーの Hz 表示を記録（スクロール外なら記録のみ） |
| fgs | `dumpsys activity services` | MeasurementService が `isForeground=true` |
| spool_db | `run-as ... ls databases/` | `romlogger.db` が存在（debug APK のみ） |
| rotation | `user_rotation` 1→3→1 | 横向き 90°/270° の切替で同じ pid、記録継続 |
| background / foreground_return | HOME、20 秒後に再表示 | 背景中もサービス継続、復帰後「記録中」 |
| permission_grant | `pm grant` 位置（API33+ は通知も） | 記録継続 |
| permission_revoke | 記録中に位置を `pm revoke` | 記録のみ（Android はプロセスを終了させる。sticky 再起動の有無を観察） |
| relaunch_after_revoke | `am start` | 再起動できる |
| mock_stop / service_stopped | 設定 → 記録停止 | 「状態: 停止」、15 秒以内にサービス終了 |
| resend | — | このスクリプトでは NOT RUN（§2.2 で別途） |
| no_crash | `logcat -b crash` | アプリのクラッシュ 0 件 |

出力（`$OUT/`）: `results.tsv`、`summary.md`、画面写真（合成値のみ）、`logcat-full.txt`、`logcat-crash.txt`、`install.txt`、`launch.txt`、`ui-last.xml`。

### 2.1 手動で確認する項目（スクリプト外）

- 画面の見え方（横長、文字の大きさ、単位、欠測・古い値の表示）。写真は合成値のみ。
- 通知の表示（記録中の常駐通知）と通知権限拒否時の挙動。
- 端末再起動後: アプリが勝手に記録を始めないこと（無条件 boot 起動は無い設計）。

### 2.2 再送試験（任意、ローカル mock server）

アプリの network security config は `127.0.0.1` / `localhost` のみ平文 HTTP を許可しています。lab ホスト上で秘密を含まない試験用 Server を起動し、`adb reverse` で端末の `127.0.0.1` をホストへ転送すれば、本番 Server なしで再送を試せます。

```bash
adb reverse tcp:8080 tcp:8080     # 端末の 127.0.0.1:8080 -> lab ホストの 127.0.0.1:8080
# 端末の設定画面で Server URL = http://127.0.0.1:8080、試験用 device/vehicle ID と試験用 token を入力
# 1) 試験 Server 停止中に MOCK 記録 → 「未送信 N」が増える
# 2) 試験 Server 起動 → 「未送信」が 0 に戻る（ACK）
# 3) 記録中にアプリを強制終了（adb shell am force-stop）→ 再起動後に未送信分が再送される
adb reverse --remove tcp:8080
```

試験用 Server の起動方法と使う契約版（RomRaiderServer の commit）は、実施時に記録します。本番 Server・VPS には接続しません。
使い捨て Server の起動・削除は `docs/testing/scripts/live-server-up.sh` / `live-server-down.sh`（[s3-live-server-test.md](s3-live-server-test.md)）を使えます。CI/Lab の JDK・adb の差と ADB 再接続手順も同文書 §5・§6 にあります。

## 3. 受入順序

### 3.1 第1候補: XREAL Beam Pro

1. 端末の設定で開発者オプション → 無線デバッグを有効化し、「ペア設定コードによるデバイスのペア設定」を表示する。
2. lab ホストで、**ユーザーが端末に表示されたコードを確認して**ペアリングし、接続する。

   ```bash
   adb pair <端末IP>:<ペア用ポート>      # 端末に表示された 6 桁コードを入力
   adb connect <端末IP>:<接続用ポート>
   adb devices -l
   ```

3. 実機情報を記録する: `getprop ro.build.version.release / ro.build.version.sdk / ro.product.cpu.abilist`、`pm list features | grep usb.host`（USB host 対応）。
4. §2 の smoke を実行する。
5. USB 検出・権限（OpenPort を挿すだけ。車両には接続しない）:
   - Beam Pro の片方の USB-C で給電し、もう一方に OTG で OpenPort を接続する。**形状や端子の数だけで合格にしない**。給電しながら OpenPort が列挙されることを確認する。
   - `adb shell dumpsys usb` で `0403:cc4d` が見えるか、アプリの自動起動（USB_DEVICE_ATTACHED）と権限ダイアログ、`logcat -s UsbAttachHandler` の `USB device attached` / `USB permission granted|denied` を確認する。
   - 抜き差しで切断・再接続表示が戻ること。
6. 合格判定は「導入・起動・MOCK・USB 検出/権限・給電併用」までです。OpenPort 単体の通信確認と実 ECU 通信は別の合格項目で、S2 のアプリは既定 MOCK のままです。

### 3.2 第2候補: Galaxy S8（Android 9 / API 28 の場合）

1. Android 9 には無線デバッグのペアリングが無い。必要なら、ユーザー許可のもと USB ケーブルで一度接続し、LAN 内に限って TCP を開く。

   ```bash
   adb -d tcpip 5555           # USB 接続中に実行（ユーザーが端末の許可ダイアログを承認）
   adb connect <端末のLAN IP>:5555
   # 試験終了後は必ず停止する
   adb -s <端末のLAN IP>:5555 usb
   ```

2. 実機の OS/ABI を実測し（Android 9 でない場合は §3.1 の手順）、§2 の smoke を実行する（API 28 互換、MOCK、FGS の違い）。
3. USB host 確認では OTG に OpenPort を挿すため、**USB デバッグケーブルは使わない**（TCP 接続で操作する）。

### 3.3 最終受入: X10（Android 13）— 最後まで保留

- ACC 電源の長時間 ON によるバッテリー上がりを避けるため、他の端末の受入が終わり、ユーザーが別途許可したときだけ行う。停車中・短時間。バッテリー電圧/状態を監視し、不安があれば即中止する。
- 確認順: OpenPort USB attach → 自動起動 → SSM 読取（読取 allowlist のみ）→ メーター → CarPlay/Android Auto との共存 → 通信断/復旧 → 再送。
- 実車への書込み・ROM 操作は無し。走行中の画面操作は求めない。共存合格は X10 実機でのみ判断する。

## 4. ログ収集

試験ごとに `runs/<日付>-<端末>/` へ保存します。

```bash
adb logcat -d -v threadtime > logcat-full.txt
adb logcat -d -b crash > logcat-crash.txt
adb logcat -d -s MeasurementService UsbAttachHandler AndroidGnssSource AndroidImuSource SyncWorker ServiceLoggerControl > logcat-app.txt
adb shell dumpsys activity services io.github.zawa356.romlogger > dumpsys-services.txt
adb shell dumpsys usb > dumpsys-usb.txt
adb shell dumpsys package io.github.zawa356.romlogger | grep -E "versionName|granted=|signatures" > dumpsys-package.txt
adb exec-out screencap -p > screen.png       # 合成値の画面のみ
```

- アプリのログは token を出さない設計です（例外クラス名のみ）。それでも共有前に `grep -i token` で確認します。
- GNSS を許可した実機ログには位置が出る可能性があります。実位置を含むファイルは Git や Issue に貼らず、lab ホスト内に留めます。

## 5. 切り分け

| 症状 | 確認 | 対処 |
|---|---|---|
| `adb devices` に出ない / `unauthorized` | 端末の USB/無線デバッグ許可ダイアログ | 端末で許可。`adb kill-server` 後に再接続 |
| `adb pair` が失敗 | ペア用ポートと接続用ポートは別。コードは数分で失効 | 端末で新しいコードを表示してやり直す |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 別 run の debug 鍵 | データ消去を了承のうえ `adb uninstall io.github.zawa356.romlogger` |
| `INSTALL_FAILED_OLDER_SDK` | 端末 API < 26 | 対象外端末（minSdk 26） |
| smoke の launch が FAIL | `launch.txt`、`logcat-crash.txt` | 画面ロック解除（`input keyevent KEYCODE_WAKEUP`、`wm dismiss-keyguard`）、言語設定（UI 文字列は日本語固定なので一致するはず） |
| tap が効かない | `ui-last.xml` に目的の文字列があるか | 別ダイアログ（権限、システム更新）が前面にないか確認 |
| fgs が FAIL | `dumpsys-services.txt` | 通知権限・FGS 種別（connectedDevice/location）の制限を確認。API 34+ は FGS 種別の前提権限が必要 |
| 背景で止まる | 端末のバッテリー最適化・メーカー独自の省電力 | 設定値を記録して報告（勝手に例外登録しない） |
| USB が列挙されない | `dumpsys usb`、給電ポートと OTG ポートの組合せ | 別ケーブル/ハブで再試験。形状だけで判断しない |
| 未送信が減らない（§2.2） | Server URL が `http://127.0.0.1:...` か、`adb reverse --list` | 試験 Server のログと端末の「認証エラー」表示を確認 |

## 6. 結果の記録

`docs/progress/` の台帳（統括が管理）に、端末ごとに次を報告します。

- 端末、Android/API、ABI、APK の HEAD と SHA256
- `summary.md` の PASS/FAIL/NOT RUN 一覧と手動確認の結果
- 実施していない項目は NOT RUN と理由（例: 実 ECU 通信は S3 以降）
