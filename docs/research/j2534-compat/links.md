# ELM327 系アダプターの物理接続（Issue #50 第3スプリント）

- 調査日: 2026-12-25（JST）。公開情報の調査と、それに基づく実装。コードの転載はない。
- **実機では何も試していない。** Bluetooth・USB・Wi-Fi のどのアダプターにも接続していない。
- 対象は「バイト列を運ぶ」部分だけ。ELM327 の言語（AT コマンド、応答の解釈）は `ByteStreamLink` の上の別の層が扱う。
- 関連: [harness.md](harness.md)（ハーネス全体）、[licenses.md](licenses.md)。

## 1. 接続の種類

共通の約束は `stream/ByteStreamLink.kt`。切断は必ず例外で、「データなし」（0）とは区別する。自動再接続はしない。

| 種類 | クラス | 置き場所 | 状態 |
| --- | --- | --- | --- |
| Bluetooth Classic（SPP） | `ClassicSppLink`（`PumpedStreamLink`、`Deadline` を使用） | harness `bt/`、共通部は compat `stream/` | 実装。共通部は JVM 試験済み。実機 NOT RUN |
| BLE（UART 風 GATT サービス） | `BleUartLink` + `GattPort`、Android 側は `AndroidGattPort` | compat `stream/`、harness `bt/` | 実装。手順は偽 GATT で JVM 試験済み。実機 NOT RUN |
| Wi-Fi（TCP） | `TcpStreamLink` | compat `stream/` | 実装。ループバックで試験済み。ハーネスは INTERNET 権限を持たないので**ハーネスでは使えない** |
| USB CDC-ACM | `CdcAcmLink` | compat `stream/`、Android 側は harness `usb/HarnessUsbSerialPort` | 実装。偽 USB で試験済み。使うモードはまだない |
| USB FTDI（FT232R `0403:6001`、FT-X `0403:6015`） | `FtdiLink` | 同上 | 同上。OpenPort（`0403:cc4d`）は対象外として拒否する |
| USB CH340 / PL2303 / CP210x | なし | — | **未実装**（§6） |

## 2. BLE のサービス表

ELM327 系の BLE には標準プロファイルがなく、製品ごとに UUID が違う。`BleUartProfiles` は次の表だけを使い、
**表にないサービスには書き込まない**。上から順に、最初に合ったものを使う。

| id | サービス | 受信（アダプター→端末） | 送信（端末→アダプター） | 確からしさ | 報告されている機種 | 出典 |
| --- | --- | --- | --- | --- | --- | --- |
| `fff0` | FFF0 | FFF1（notify） | FFF2（write / write without response） | メーカー文書（OBDLink CX）。Veepeak については利用者の報告 | OBDLink CX、**Veepeak OBDCheck BLE+** | [1][2] |
| `vgate` | `e7810a71-73ae-499d-8c15-faa9aef0c3f2` | `bef8d6c9-9c21-4c9e-b632-bd58c1009f9f` | 同じ characteristic | 利用者の報告（汎用 BLE ターミナルで読み書きできた） | Vgate iCar Pro BLE | [3] |
| `18f0` | 18F0 | 2AF0（notify） | 2AF1（write） | 報告のみ。書込みは通ったが応答が得られなかったとの記載 | Vgate iCar Pro BLE | [3][4] |
| `ffe0` | FFE0 | FFE1 | FFE1（1 つで兼用） | 報告のみ | HM-10 型モジュール。[2] は Veepeak の別型としても挙げる | [2][4] |

- [1] https://support.obdlink.com/support/solutions/articles/43000746707-obdlink-cx-adapter-notes
- [2] https://github.com/rubenmuehlhans/esphome-obd2-ble （OBDCheck BLE+ を「動作」と記載。UUID の確認方法は書かれておらず、個体差があるので確認せよとある）
- [3] Stack Overflow 質問 61427535 （読んだのは写し: https://kiwix.lema.org/stackoverflow.com_en_all_2023-11/questions/61427535/connecting-to-obd2-bluetooth-le-device-without-developer-guide ）
- [4] https://github.com/october-dev/car-use/issues/3 （一覧のみ。実機試験はしていない）

役割が表と逆の互換品に備え、既知のサービスの中に限って characteristic の属性（notify / write）で送受信を決め直す。
受信できるものと送信できるものがそれぞれ 1 つだけのときに限る。それ以外は「対応サービスなし」とする。

Veepeak（OBDCheck BLE 系）の説明書は、Android では端末の Bluetooth 設定で `VEEPEAK` をペアリングしてからアプリで選ぶ、
iOS では BLE を使いペアリングしない、としている（https://manuals.plus/veepeak/v1-2406-obd-check-ble-manual ）。
このため Android では SPP が第一候補になる。説明書に「Classic」という語はなく、SPP であることは**推定**。

## 3. BLE の動作

順序: 接続 → MTU 要求（247）→ サービス検出 → 選択 → notify 有効化（CCCD）→ 使用。どの待ちにも上限がある。

- 書込みは MTU − 3 バイトごとに分け、1 つの完了を待ってから次を送る。応答付き書込みがあればそれを使う。
  OBDLink CX の文書も、分割と、書込み応答を待つことを求めている [1]。
- Android 14 以降は、最初の MTU 要求が値に関係なく 517 になる（https://developer.android.com/about/versions/14/behavior-changes-all ）。
  対応できないのに受け入れる機器があるとされるため、1 回の書込みは 244 バイトまでに抑える（OBDLink CX の上限 247 に合わせた値）。
- MTU 要求が拒否・無応答でも、既定の 23（1 回 20 バイト）で続ける。
- 書込みの失敗・タイムアウトの後は、そのリンクを使わない。コマンドが途中まで届いた可能性があるため。
- 受信バッファ（64 KiB）があふれたら、そこまでのデータを渡した後に例外にする。黙って捨てない。

## 4. 権限（ハーネス）

minSdk 26、targetSdk 35。根拠は https://developer.android.com/develop/connectivity/bluetooth/bt-permissions 。

| 権限 | 対象 API | 用途 |
| --- | --- | --- |
| `BLUETOOTH`、`BLUETOOTH_ADMIN` | 30 まで | 接続、スキャン（インストール時に付与） |
| `ACCESS_FINE_LOCATION` | 30 まで | BLE スキャンだけに必要。実行時に許可。端末の位置情報もオンにする |
| `BLUETOOTH_CONNECT` | 31 以降 | ペアリング済み一覧、接続。実行時に許可 |
| `BLUETOOTH_SCAN`（`neverForLocation`） | 31 以降 | BLE スキャン。実行時に許可。位置の推定には使わない |

`INTERNET` は引き続き持たない。CI は APK の権限が上の 5 つ以外を含むと失敗する。

## 5. ハーネスのモード

| mode | extra | すること | 主な result |
| --- | --- | --- | --- |
| `bt-grant` | なし | 権限ダイアログを出す（所有者が端末の前にいるとき） | `GRANTED` / `DENIED` / `ALREADY_GRANTED` |
| `bt-list` | `--ei scan_s 1..15`（省略時はスキャンなし） | ペアリング済み一覧と、指定時だけ短い BLE スキャン。接続しない | `FOUND` / `NO_OBD_LIKE` |
| `bt-connect` | `--ei index N`、`--es link auto\|spp\|ble`、`--ez force true` | 接続し、`ATI` と `AT@1` だけを送り、切断する | `IDENTIFIED` / `NO_REPLY` / `NO_UART_SERVICE` / `FAILED` |
| `elm-read` | `--ez vehicle_ok true`（必須）、`--ei index N`、`--ei cycles 1..100`（既定 10）、`--es link`、`--ez force` | 接続し、アダプターを初期化して標準 OBD-II のサービス 01 だけを読み、切断する。**車両への要求が出る。** 手順は [elm327.md](elm327.md) §8.1 | `READ_OK` / `NO_VALUES` / `INIT_FAILED` / `LINK_LOST` / `SESSION_ENDED`（原因は `end_error`） / `STOPPED_TIME_LIMIT` / `REFUSED_NEEDS_VEHICLE_OK` / `NO_UART_SERVICE` / `FAILED` |

共通の result: `NO_BLUETOOTH`、`BLUETOOTH_OFF`、`BLOCKED_NO_PERMISSION`。Bluetooth を自動でオンにはしない。

- `ATI` と `AT@1` はアダプター自身が答える識別コマンドで、車両への要求は出ない。`AT@2`（個体識別子）は送らない。
- 出力に MAC アドレスとデバイス名は含めない。出すのは番号、`id`（インストールごとの乱数を混ぜたハッシュの先頭 6 桁）、
  名前に含まれていた既定語（`veepeak`、`obd` など）、種別（classic / le / dual）、合った BLE サービスの id。
- スキャンで見つけた無関係な機器は件数だけ数える。
- 応答の文字列は、アドレスや製造番号に見える部分を `#` に置き換え、80 文字までにする。
- `elm-read` は `--ez vehicle_ok true` がなければ、Bluetooth の状態も調べずに `REFUSED_NEEDS_VEHICLE_OK` で終わる。
- `index` は**同じプロセスの直前の `bt-list`** の番号。プロセスが終わると `LIST_FIRST` になる。別の機器へつながることを防ぐため。
- OBD らしい手がかりのない機器は `--ez force true` がなければ接続しない。
- `link` の既定値: LE 専用は BLE、ペアリング済みの classic / dual は SPP。SPP はペアリング済みの機器だけに接続し、ペアリングは始めない。

## 6. 制限と未実装

- **CH340 / PL2303**: 初期化とボーレート設定の手順について、確認できた詳しい資料が Linux カーネルのドライバー（GPL-2.0）だけだった。
  メーカーの公開文書で裏付けられないため実装しない。CP210x は調査していない。
- **FTDI**: ボーレートの分周は FTDI の文書 AN232B-05
  （https://www.ftdichip.com/old2020/Support/Documents/AppNotes/AN232B-05_BaudRates.pdf ）による。要求番号とパケット先頭の状態 2 バイトは、
  カーネルのヘッダー `ftdi_sio.h` に書かれた仕様の事実を参照した（コードは写していない）。FT2232 / FT232H など別クロック・複数ポートの品種は対象外。
- **USB のボーレート**は既定 38400。アダプターによって違い、自動判定はしない。
- **SPP**: 標準の UUID `00001101-0000-1000-8000-00805f9b34fb` だけを使う。SDP 応答が壊れた互換品のための非公開 API や、insecure 接続への切替えはない。
- **SPP と TCP の書込み**には個別の時間制限がない。止まった場合は別スレッドからの `close()` で終わる。
  ELM327 の層（`Elm327Session`）は、1 回の書込みが 5 秒を超えるとリンクを閉じる。
- **TCP** の時間制限に名前解決は含まれない。IP アドレスで指定する。
- BLE の接続失敗（Android の status 133 など）の自動再試行はしない。もう一度 `bt-connect` を実行する。

## 7. 実機試験の手順（所有者、NOT RUN）

対象は Veepeak などの ELM327 系アダプター。**エンジンは停止、イグニッションはオフ**にする。車両の OBD 端子は常時電源なので、
イグニッションがオフでもアダプターには電源が入る。車外で 12 V を供給できるならそのほうがよい。この手順の `bt-*` モードは車両への要求を出さない（出すのは `elm-read` だけ）。

1. アダプターに電源を入れる。他の OBD アプリは終了する（同時に 1 台しか接続できない製品がある）。
2. 端末の Bluetooth 設定でアダプターをペアリングする。PIN を求められたら製品の説明書に従う。BLE 専用品は不要。
3. ハーネスを起動して権限を許可する。
   ```bash
   A="adb -s $ANDROID_SERIAL shell am start -n io.github.zawa356.romlogger.j2534lab/.HarnessActivity"
   $A --es mode bt-grant
   ```
4. 一覧を出す。画面は点けたままにする（画面オフの間、フィルターなしのスキャンは止まる）。
   ```bash
   $A --es mode bt-list --ei scan_s 8
   adb -s "$ANDROID_SERIAL" logcat -d -v raw -s J2534LAB:I | tail -10
   ```
   `"vendor_hint"` か `"ble_profile"` がある行の `index` を控える。
5. 接続して識別する。両方に対応する機種は `spp` と `ble` を 1 回ずつ試す。
   ```bash
   $A --es mode bt-connect --ei index 0
   $A --es mode bt-connect --ei index 0 --es link ble
   ```
   期待: `"result":"IDENTIFIED"`、`"elm_version_claimed":"1.5"` など、`"vehicle_requests":0`。
6. `NO_UART_SERVICE` のときは `gatt` の内容（UUID と属性だけ）が、サービス表へ追加する材料になる。
7. 車両の値を読む場合は、ここで [elm327.md](elm327.md) §8.1 に進む（別途承認が要る）。
8. アダプターを外し、`adb shell am force-stop io.github.zawa356.romlogger.j2534lab` で終える。

記録するもの: 機種名、Android の版、`radio`、`link`、`ble_profile`、`mtu`、`elm_version_claimed`、result。
MAC アドレス、PIN、製造番号は記録しない。`elm_version_claimed` はアダプターの自己申告で、互換品では実際の機能と合わないことがある。

## 8. 確認していないこと

- 実機での接続、通信、切断の検出、端末ごとの Bluetooth スタックの違い（すべて NOT RUN）。
- Veepeak 各機種の種別（classic / le / dual）と UUID。上の表は第三者の報告による。
- ランダムアドレスを使う BLE 機器へ、スキャン後にアドレスから接続できるか（公開 API の範囲で実装したが未確認）。
- 複数の USB パケットをまとめて受け取るときの FTDI の状態バイトの扱い（偽 USB でのみ確認）。
- Android コードは、この環境に Android SDK がないため、Maven Central の `org.robolectric:android-all`（15 と 16）に対する
  コンパイルで確認した。APK の組立ては CI で行う。
