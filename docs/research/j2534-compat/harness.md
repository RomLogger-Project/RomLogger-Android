# J2534 Lab ハーネス（J-E、Issue #50）

研究用の隔離 Android debug アプリ `:j2534-harness`（`experiments/j2534-harness`）の説明。
目的は 2 つ。

1. 純JVMモジュール `:j2534-compat` が Android ART 上でそのまま動くことを示す（`synthetic`）。
2. 製品アプリに触れずに、Beam Pro に挿してある OpenPort 2.0（0403:CC4D）を列挙する（`enumerate`）。
   権限がすでにある場合に限り、アダプター単体で J2534 API の open/close まで確かめる（`adapter`）。

実車・ECU への接続は、所有者が `--ez vehicle_ok true` を付けて実行する `elm-read` だけ（ELM327 系アダプター、標準 OBD-II サービス 01 のみ、実機 NOT RUN）。
ほかのモードでは、車両宛てのフレームは仮想 transport の中だけで流れる。

## 1. 隔離

| 項目 | 内容 |
| --- | --- |
| applicationId | `io.github.zawa356.romlogger.j2534lab`（製品 `io.github.zawa356.romlogger` とは別）。データも USB 権限も別 |
| USB attach | `USB_DEVICE_ATTACHED` の intent filter と `device_filter.xml` は**置かない**。OpenPort の既定アプリ（製品、2026-12-20 23:16 に「常に許可」）を奪わない |
| 権限 | Bluetooth 関連だけ（`bt-*` と `elm-read` 用。内訳は [links.md](links.md) §4）。INTERNET なし。`usb.host` と Bluetooth は `required=false` |
| ランチャー | なし。adb から明示 component で起動する（`exported=true` はそのため） |
| 製品との関係 | `:app` は harness を参照しない。rc.7 から `:j2534` として製品の `:app` が使う（[design.md](design.md) §10）。harness は `:core` の `UsbBulkIo`・記述子・Clock などを変更せずに使う |
| USB 実装 | 製品の `AndroidUsbBulkIo`（`:app`）は使わず、同等のものを harness 内に書いた（`usb/HarnessUsb.kt`）。`claimInterface(force=true)`（製品と同じ）。Beam Pro などカーネルの cdc_acm が OpenPort に付く端末（`/dev/ttyACM0`）では非強制 claim が必ず失敗するため。強制 claim は他アプリから interface を奪うので、**製品アプリが同じデバイスを使用中のときは adapter モードを実行しない**（先に製品アプリを停止する）。open 失敗時は段階（openDevice / claimInterface など）と理由を report の `open_failure` に残す |
| Gradle | `settings.gradle.kts` で `:app` と同じ「Android SDK がある場合」だけ include。SDK のないクラウドコンテナでは構成に入らない |
| CI ガード | `j2534-experiment.yml` の harness job が、attach filter なし・INTERNET なし・許可した Bluetooth 関連以外の権限なし・res なし・applicationId・`:app` 非参照を毎回確認する |

## 2. モード

起動: `adb shell am start -n io.github.zawa356.romlogger.j2534lab/.HarnessActivity --es mode <mode>`
（`--es mode` を省略すると `synthetic`）。結果は logcat タグ `J2534LAB` と画面に 1 行 1 JSON で出る。
各実行は `{"type":"start",...}` で始まり、最後の行が `{"type":"summary","mode":"<mode>","result":...}`。

| mode | すること | しないこと | result |
| --- | --- | --- | --- |
| `synthetic` | `SyntheticSuite` を実行。K-Line: PassThruDevice + VirtualKLineBackend + VirtualSsmEcu を SsmOverJ2534 で（SSM init、アドレス読取、無応答/未対応アドレス/長さ不正/ゴミ・分割/切断）、生 PassThru 呼出しで allowlist 拒否（SSM 0xB8/0xB0）。CAN: PassThruDevice + VirtualCanBackend（harness 内で読取専用 OBD-II ポリシーを付与）+ VirtualObd2Ecu を Obd2Client で（mode 01、mode 09 VIN 複数フレーム、未対応PID、mode 04・UDS 0x27 の拒否）。ELM327: 仮想 ELM327 で CAN 11/29bit と K-Line の読取、互換品の癖、送信文字の欠落、壊れた応答。メーカー独自: 仮想 ELM327 で架空の定義の読取と、許可なしの拒否。device: プログラム電圧・周期送信の拒否 | USB・アダプター・車両は一切使わない | `PASS` / `FAIL`（case 行ごとに PASS/FAIL と ms） |
| `enumerate` | `UsbManager.deviceList` から 0403:CC4D を探し、interface/endpoint、bulk pipe の選択結果、`hasPermission` を出す | `requestPermission`・`openDevice`・転送はしない。シリアル番号・製造者名・製品名・デバイスパスは読まない（`"serial":"not_read"`）。他の USB 機器は件数だけ | `FOUND` / `NO_DEVICE` |
| `adapter` | **このアプリに USB 権限がすでにある場合だけ**: 自前 UsbBulkIo で開き、PassThruDevice + OpenPortKLineBackend で PassThruOpen（`ati`/`atr 16`/`ata`）→ READ_VBATT → PassThruReadVersion → PassThruConnect ISO9141 4800 NO_CHECKSUM（製品の pin16 ≤ 3000 mV ガードを通ったときだけ `ato3`/`atf3`）→ PassThruDisconnect（`atc3`/`ata`）→ PassThruClose。close の ACK（`atc3=ACKED ata=ACKED`）を報告 | **WriteMsgs は呼ばない**（`att` なし＝車両向けフレームなし）。権限がなければ要求せずに終了。interface は強制 claim する（cdc_acm 対策。製品アプリ使用中は実行しない） | `PASS` / `STOPPED` / `STOPPED_GUARD` / `BLOCKED_NO_PERMISSION` / `NO_DEVICE` |
| `can-adapter` | **このアプリに USB 権限がすでにあり、車両につながっていない場合だけ**: `OpenPortUsbCanWire`（送信不可モード）で [openport-can.md](openport-can.md) §8 (a) の a1〜a6 と a8 の再 open を行う。識別、CAN／ISO15765（500k）の開閉と同時 open、二重 open の拒否、フィルタの設置と解除、受信なしの確認、ISO15765 設定 5 項目の書込みと読返し。最後に必ず閉じる。項目ごとに `"type":"step"` の行、最後に summary | **送信しない**（`att` は wire と USB 直前の 2 か所で拒否し、件数 `transmit_commands` を出す）。pin 16 が 3,000 mV 超または読めないときはチャネルを開かない（チャネルごとに直前に読み直す）。権限は要求しない。interface は `adapter` と同じく強制 claim する | `PASS` / `FAIL`（違いのあった項目あり）/ `STOPPED` / `STOPPED_VEHICLE_VOLTAGE` / `STOPPED_GUARD` / `BLOCKED_NO_PERMISSION` / `NO_DEVICE` |
| `grant` | 権限ダイアログを出す（`requestPermission`）。**所有者が端末の前にいるときだけ使う** | 自動では使わない。今夜は実行しない | `GRANTED` / `DENIED` / `ALREADY_GRANTED` / `NO_DEVICE` |
| `bt-list` / `bt-connect` / `bt-grant` | ELM327 系 Bluetooth アダプターの一覧、識別（`ATI` / `AT@1` だけ）、権限の要求。詳細は [links.md](links.md) §5 | 車両への要求、ペアリング、Bluetooth の自動オンはしない。MAC アドレスと名前は出力しない | [links.md](links.md) §5 |
| `elm-read` | 選んだ Bluetooth アダプターで標準 OBD-II のサービス 01 を読む（ビットマップと固定 8 PID: 0C 0D 05 0F 04 11 42 10）。`--ez vehicle_ok true` が必須。初期化の結果、プロトコル、PID ごとの値の数・最後の値・欠測理由、周期、samples/s を出す。読み取り 60 秒、全体 120 秒で打ち切り、最後に必ず閉じる。手順は [elm327.md](elm327.md) §8.1 | VIN・故障コード・メーカー独自の要求は送らない。アドレス・名前・ECU の ID は出力しない | [links.md](links.md) §5 |

`adapter` の多重防御 `S3CommandGuardIo`: USB に書く前に毎回**書込みバッファ全体**を見て、製品
`OpenPortSession` が S3 で検証済みの手順で書くバイト列と完全に一致するものだけを書く（2026-12-21 PR #52 レビュー P1-1 で強化。
以前は最初の CR LF までしか見ず、後ろに付いたバイトもそのまま転送していた）:
- resync は `\r\n\r\n`（4 バイト）ちょうど
- 通常コマンドは許可行 1 本＋CR LF で、後ろに何もない: `ati`、`atr 16 n`、`ata n`、`ato3 512 4800 0 n`（製品のフラグ
  NO_CHECKSUM=512 のみ）、`atc3 n`
- K-Line 設定は製品が送る 5 本ちょうど（番号なし）: `ats3 7 1`、`ats3 10 1`、`ats3 12 0`、`ats3 32 0`、`ats3 22 0`
  （2026-12-22、PR #83 で製品が送るようになったため追加。別の項目・値は拒否。この変更後の実機確認は NOT RUN）
- `atf3 1 0 1 n` は行＋CR LF＋製品の pass-all payload（mask `00`、pattern `00` の 2 バイト）ちょうど
- 番号 n は製品の範囲 256..65535（先頭ゼロ不可）、全体 32 バイト以下。行内の CR/LF・非 ASCII は拒否
それ以外（`att`、上記以外の `ats`、2 本目のコマンドの追記、filter payload の長さ・値違いなど）は **1 バイトも転送せず**、
書込みは -1 で失敗扱いになり、製品 transport が切断として止めて閉じる（`STOPPED_GUARD`、
`refused_by_guard` に長さと先頭の印字可能部分を記録）。JSON の `sent` は送ったコマンド列（番号なし）。
正常時は `["resync","ati","atr 16","ata","atr 16","ato3","atf3","atc3","ata"]`（JVM 試験で確認）。

## 3. Lab での手順（Ubuntu Lab → Beam Pro、Wireless ADB）

前提: 端末は `adb -s <serial>` で固定する（`<serial>` は Lab の記録を参照。GitHub には書かない）。
ADB ロック `~/lab-notes/locks/beampro-adb.lock` を取ってから操作し、終わったら解放して
`lock_handover.md` に追記する。インストールするのは harness だけ。**他のアプリはアンインストールしない**。
製品アプリの記録（MOCK 等）は止めない。

```bash
# 0) APK: CI artifact "j2534-harness-debug"（sha256 は CI の step summary）を取得
gh run download <run-id> -R zawa356/RomLogger_AndroidApp -n j2534-harness-debug -D ~/lab-notes/j2534/apk
sha256sum ~/lab-notes/j2534/apk/*.apk        # summary の値と一致すること

# 1) ロック取得（既存のロック手順に従う）→ 端末を固定
export ANDROID_SERIAL=<serial>

# 2) harness だけをインストール（製品とは別 applicationId なので製品に影響なし）
adb -s "$ANDROID_SERIAL" install -r ~/lab-notes/j2534/apk/j2534-harness-debug.apk
#   INSTALL_FAILED_UPDATE_INCOMPATIBLE（CI ごとに debug 鍵が違う）が出たときに限り、
#   harness 自身だけを消してよい:  adb -s "$ANDROID_SERIAL" uninstall io.github.zawa356.romlogger.j2534lab
#   製品 io.github.zawa356.romlogger は絶対にアンインストールしない。

# 3) ART 上の模擬試験と列挙
adb -s "$ANDROID_SERIAL" shell am start -n io.github.zawa356.romlogger.j2534lab/.HarnessActivity --es mode synthetic
adb -s "$ANDROID_SERIAL" logcat -d -v raw -s J2534LAB:I | tail -20
adb -s "$ANDROID_SERIAL" shell am start -n io.github.zawa356.romlogger.j2534lab/.HarnessActivity --es mode enumerate
adb -s "$ANDROID_SERIAL" logcat -d -v raw -s J2534LAB:I | tail -5

#   まとめて実行・判定するスクリプト（logcat をクリアせず -T で読む、最後に harness だけ force-stop）:
bash experiments/j2534-harness/scripts/run-modes.sh - ~/lab-notes/j2534/harness-run synthetic enumerate

# 4) adapter（権限がなければ BLOCKED_NO_PERMISSION で即終了。何も開かない）
adb -s "$ANDROID_SERIAL" shell am start -n io.github.zawa356.romlogger.j2534lab/.HarnessActivity --es mode adapter
adb -s "$ANDROID_SERIAL" logcat -d -v raw -s J2534LAB:I | tail -3

# 4b) can-adapter（2026-12-25 追加、実機 NOT RUN。OBD コネクタに何もつながっていないことを目で確認してから）
bash experiments/j2534-harness/scripts/run-modes.sh - ~/lab-notes/j2534/can-adapter can-adapter

# 5) 後片付け: harness を止めるだけ（アンインストール不要）→ ロック解放
adb -s "$ANDROID_SERIAL" shell am force-stop io.github.zawa356.romlogger.j2534lab
```

ログ全文は `~/lab-notes/j2534/` にだけ置く。GitHub に残すのは SHA・件数・分類・PASS/FAIL のみ。

### 期待される出力

- `synthetic`: case 行が 20 件（2026-12-25 に ELM327 とメーカー独自の 6 件を追加。それ以前の APK は 14 件、さらに前は 13 件）、最後に
  `{"type":"summary","mode":"synthetic","result":"PASS","cases":20,"passed":20,"failed":0,...,"runtime":"Dalvik 2.1.0 (API ..)"}`。
  `kline.wrong_length_is_bad_response` は `kline.wrong_length_is_sync_uncertain` に改名（欠測理由が `sync_uncertain` に変わったため）
  （`runtime` が `Dalvik` なら ART 上で実行された証跡）。
- `enumerate`（OpenPort 挿入中、harness 未許可）:
  `{"type":"device",...,"vid_pid":"0403:cc4d","kind":"OPENPORT2","has_permission":false,"serial":"not_read",...,"bulk_pipe":"if1 out=02 in=82 mps=64"}`
  と `{"type":"summary","mode":"enumerate","result":"FOUND",...}`。
  Lab 調査（23:15）の IF1 bulk OUT 0x02 / IN 0x82、64B と一致するはず。
- `adapter`（harness 未許可）: `{"type":"summary","mode":"adapter","result":"BLOCKED_NO_PERMISSION",...}`。
- `adapter`（所有者が `grant` で一度許可した後、車両未接続）: `result":"PASS"`、`pin16_mV` が 3000 以下、
  `channel_opened":true`、`close":"atc3=ACKED ata=ACKED"`、`write_msgs_called":false`、`refused_by_guard":[]`。
  pin16 が 3000 mV を超えたら `STOPPED`（`ato3` は送られない）で、これは正しい安全動作。

## 4. 安全上の限界

- OpenPort 用のモードはアダプター単体のみ。車両・X10・ECU に接続された状態では使わない（pin16 ガードは最後の砦であって前提ではない）。
- `adapter` は WriteMsgs を呼ばない。K-Line フレーム（`att`）は harness からは一切出ない（ガードでも遮断）。
- `synthetic` の CAN・ISO-TP・OBD-II は仮想バスのみ（Mock）。OpenPort の CAN チャネルを開くのは `can-adapter` だけで、
  フレームは送らない。バスにつながっていれば ACK を返し得るので、車両や他の CAN 機器につないだ状態では使わない。
- `adapter` の PASS は「識別・電圧読取・チャネル開閉・解放」の確認であり、ECU ロギングの合格ではない。
- 製品と同じ OpenPort を同時に開かない。harness は `claimInterface(force=true)` で取る（カーネル cdc_acm が
  付く端末では非強制 claim が必ず失敗するため）ので、製品が使用中でも奪ってしまう。adapter 実行前に製品アプリを
  停止し、終わったら harness を force-stop して製品アプリを起動し直す。

## 5. `adapter` に必要な所有者の操作（今夜は BLOCKED）

USB 権限はアプリごと・接続ごとに与えられる。製品アプリに付いた「常に許可」は harness には効かない。
root なしでは adb から付与できないので、`adapter` を通すには所有者が一度だけ次を行う必要がある。

1. 端末の前で `adb -s <serial> shell am start -n io.github.zawa356.romlogger.j2534lab/.HarnessActivity --es mode grant`
2. 表示された USB 許可ダイアログで「OK」を押す（「常にこのアプリで開く」は**付けない**。付けると製品の既定を奪う）。
3. 続けて `--es mode adapter` を実行する。抜き差しすると権限は消えるので、その場合は 1 からやり直す。

2026-12-20 夜は所有者が就寝中のため、`adapter` の実機実行は **BLOCKED（権限ダイアログ未承認）**。
`synthetic` と `enumerate` は権限なしで実行できる。

## 6. CI

`.github/workflows/j2534-experiment.yml`（`experiment/**` への push で実行）:

- `harness`: `:j2534-harness:testDebugUnitTest`（`SyntheticSuite` 全件、`EnumerateReport`、`AdapterProbe`
  を偽 OpenPort で：権限なし→何も開かない、正常時のコマンド列と close ACK、pin16 超過で `ato3` なし、ガードの拒否。
  PR #52 レビュー後はガードの全バッファ検証（後続ゴミ・2 本目追記・filter payload 違い・埋込み CR/LF・過大長で 0 バイト転送、
  製品 `OpenPortSession` の実手順がガードを無変更で通ること）と、synthetic の `kline.late_reply_not_attributed`（14 ケース目）を含む）
  → `:j2534-harness:assembleDebug` → artifact `j2534-harness-debug`、APK の sha256/size を step summary に。
- `harness-emulator`: API 33 エミュレーター（ART）に APK を入れ、`run-modes.sh` で
  `synthetic`（PASS 必須）・`enumerate`・`adapter`（エミュレーターに OpenPort はないので `NO_DEVICE`）、
  `bt-list` を権限なし（`BLOCKED_NO_PERMISSION`）と権限あり、`bt-connect` を番号なし（拒否される）、`elm-read` を `vehicle_ok` なし（`REFUSED_NEEDS_VEHICLE_OK` 必須）で実行。アダプターには接続しない。
  KVM がない・起動しない場合は NOT RUN（警告のみ）。`can-adapter` は CI では実行しない（JVM 試験 `CanAdapterProbeTest` だけ）。

## 7. CI 結果（2026-12-20、合成データのみ）

| run | head | jvm | harness（unit / assemble / guard） | harness-emulator（API 33, ART） |
| --- | --- | --- | --- | --- |
| [50639529045](https://github.com/zawa356/RomLogger_AndroidApp/actions/runs/50639529045) | `f6e991f` | PASS | unit 8/8 PASS、assemble PASS、guard FAIL（コメント中の語に誤反応） | skipped |
| [50640087969](https://github.com/zawa356/RomLogger_AndroidApp/actions/runs/50640087969) | `30d6710` | PASS | PASS | FAIL：3 モードとも summary 未検出（`logcat -T` の時刻指定で拾えず）→ 実行タグ方式に変更 |
| [50641946175](https://github.com/zawa356/RomLogger_AndroidApp/actions/runs/50641946175) | `036cdf0` | PASS | PASS | FAIL：synthetic 12/13（`can.obd_mode09_vin_multiframe` のみ FAIL、JVM では PASS）、enumerate/adapter は `NO_DEVICE` |
| [50642982155](https://github.com/zawa356/RomLogger_AndroidApp/actions/runs/50642982155) | `bedf086` | PASS | PASS（APK 2,733,352 B、sha256 `ee64d4c5…c741f4`） | **PASS**：synthetic 13/13（`runtime":"Dalvik 2.1.0 (API 33)`、total 154 ms）、enumerate `NO_DEVICE`、adapter `NO_DEVICE` |

- VIN 複数フレームの失敗は、CAN 応答待ち（Obd2Client の P2）を 300 ms → 1,500 ms に延ばした後は再現していない。
  失敗時の case 詳細はジョブログに残っていなかったため、原因は「低速エミュレーターでの初回 ISO-TP 交換の遅れ」と
  **推定**（未確認）。以後は失敗 case の行をジョブログにも出すようにした。再発したらその行を確認する。
- エミュレーターには OpenPort がないので、enumerate/adapter の `NO_DEVICE` は正しい結果。実アダプターの列挙は Lab で行う。
